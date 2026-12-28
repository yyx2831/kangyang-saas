package com.kangyang.core.scope;

import com.kangyang.core.cache.CacheEpochService;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.web.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 权益解析：租户「买了什么功能」。
 *
 * <p>与权限点（{@code @RequiresPerm}，回答「这个人能做什么」）是两层，顺序固定为
 * **先权限点、后权益**：没权限是 403「缺少权限点」，有权限但套餐没买是 40301「套餐未包含该功能」。
 * 反过来判会变成「没买套餐的人连『无权限』都看不到」，信息量错位。</p>
 *
 * <p>功能码（{@code feature_catalog.code}）在本项目里与权限点 code 同名（如 {@code data.care.manage}），
 * 少一层映射表；真实产品要拆细（一个功能可能对应多个权限点）时再建 {@code permission → feature} 的字典。</p>
 *
 * <p>口径：有效订阅 = {@code status IN ('ACTIVE','GRACE')} 且（{@code end_at} 为空或未过）
 * 且（GRACE 时 {@code grace_until} 为空或未过）。库层 {@code active_sub_key} 保证至多一条，
 * 若历史脏数据仍出现多条有效订阅，**fail-fast 报错**——权益判错等于把客户的功能算错，不能任选一条。</p>
 *
 * <p><b>权益口径（v3.1）</b>：<b>套餐功能 ∪ 授予项 − 收敛项</b>。{@code tenant_feature_overrides} 是租户级微调，
 * 只允许「在套餐之上额外给一项」（{@code enabled=1}）或「显式关掉一项」（{@code enabled=0}），
 * 不能凭空造出套餐外的整套功能——所以它是增量与收敛，不是第二份套餐。{@code expire_at} 过了即失效，
 * 判定当下是否在窗口内，不改行（历史留痕）。先加后减，顺序不影响结果。</p>
 *
 * <p><b>缓存（v3.2）</b>：按 tenant 缓存整份快照（含 {@code features}），命中即不查库。三条约束：</p>
 * <ol>
 *   <li><b>TTL</b>：默认 60 秒（{@code kangyang.entitlement.cache.ttl-seconds}），给「绕过接口直改库」兜底；</li>
 *   <li><b>与订阅窗口对齐</b>：条目到期时间取「now + TTL」与「订阅 end_at/grace_until」的较早者，
 *       所以到期那一刻缓存自动不再命中，不会出现「订阅过期了还多放行一分钟」；</li>
 *   <li><b>写入即失效</b>：平台侧改订阅/改覆盖后立刻 {@link #invalidate}（本线程随后的快照要读到新值），
 *       并在事务 <b>afterCommit</b> 再失效一次（否则并发读者可能把「提交前的旧值」重新缓存住，且永不刷新）。</li>
 * </ol>
 *
 * <p><b>多实例（v5.3）</b>：上面第 3 条「写入即失效」只作用于本进程。跨实例一致由 {@code cache_epochs}
 * 的代际号（{@link CacheEpochService#ENTITLEMENT}）保证：缓存条目记下算它时的代际号，命中前先比库里的值，
 * 不一致就重算。平台侧换套餐 / 改覆盖把代际号 +1，另一个实例的下一次请求立刻按新套餐判——「降套餐立即生效」
 * 不再等 60 秒 TTL。TTL 仍然保留，因为它还肩负第 2 条「与订阅窗口对齐」的职责：{@code end_at} 到点这一刻
 * 不改变代际号，只能靠到期点兜住。</p>
 */
@Service
public class EntitlementService {

    private static final Logger log = LoggerFactory.getLogger(EntitlementService.class);

    /** 缓存条目上限：正常租户量远小于此值，超过说明有租户 id 泄漏（内部运营场景），整表清空即可。 */
    private static final int MAX_CACHE_ENTRIES = 5000;

    private final JdbcTemplate jdbc;
    private final CacheEpochService epochs;
    private final long ttlNanos;
    private final Map<Long, Entry> cache = new ConcurrentHashMap<>();

    public EntitlementService(JdbcTemplate jdbc, CacheEpochService epochs,
                              @Value("${kangyang.entitlement.cache.ttl-seconds:60}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.epochs = epochs;
        this.ttlNanos = Math.max(1, ttlSeconds) * 1000L * 1000L * 1000L;
    }

    /**
     * 该租户当前可用的功能码集合；没有有效订阅 = 空集（= 所有需要功能码的接口都拒绝）。
     * 返回的是不可变集合，调用方可放心持有。
     */
    public Set<String> featuresOf(long tenantId) {
        return entryOf(tenantId).features;
    }

    /** 有效权益快照：套餐功能、有效覆盖、最终集合一次给全，平台侧展示与排障都用这一份口径。 */
    public Map<String, Object> snapshot(long tenantId) {
        Entry e = entryOf(tenantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planCode", e.planCode);
        out.put("planName", e.planName);
        out.put("subscriptionStatus", e.status);
        out.put("startAt", e.startAt);
        out.put("endAt", e.endAt);
        out.put("features", new ArrayList<>(e.features));
        return out;
    }

    public boolean allows(long tenantId, String featureCode) {
        return featureCode != null && !featureCode.isBlank() && featuresOf(tenantId).contains(featureCode);
    }

    /** 本进程缓存的 TTL（秒），给平台侧观测「最多等多久」用。 */
    public long ttlSeconds() {
        return ttlNanos / 1000L / 1000L / 1000L;
    }

    /**
     * 缓存观测（v5.4）：<b>只观察、不刷新</b>——必须在 {@link #snapshot} 之前调用，否则读到的是「刚刚被重算过」的条目。
     *
     * <p>四个状态：{@code HIT}（条目在且代际号与库一致）、{@code STALE}（条目在但代际号落后——下一个请求就会重算）、
     * {@code EXPIRED}（条目还在但 TTL 到点）、{@code MISS}（这个租户压根没算过）。</p>
     */
    public Map<String, Object> cacheInspect(long tenantId) {
        long dbEpoch = epochs.epochOf(tenantId, CacheEpochService.ENTITLEMENT);
        Entry cached = cache.get(tenantId);
        long now = System.nanoTime();
        String state;
        long entryEpoch = -1;
        long ttlLeftMs = 0;
        if (cached == null) {
            state = "MISS";
        } else if (now >= cached.expireAtNanos) {
            state = "EXPIRED";
            entryEpoch = cached.epoch;
            cache.remove(tenantId, cached);
        } else if (cached.epoch != dbEpoch) {
            state = "STALE";
            entryEpoch = cached.epoch;
            ttlLeftMs = (cached.expireAtNanos - now) / 1_000_000L;
        } else {
            state = "HIT";
            entryEpoch = cached.epoch;
            ttlLeftMs = (cached.expireAtNanos - now) / 1_000_000L;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", CacheEpochService.ENTITLEMENT);
        out.put("state", state);
        out.put("entryEpoch", entryEpoch);
        out.put("dbEpoch", dbEpoch);
        out.put("stale", "STALE".equals(state));
        out.put("ttlSeconds", ttlSeconds());
        out.put("ttlLeftMs", ttlLeftMs);
        return out;
    }

    /** 立即失效该租户的权益缓存（写操作后调用，保证同一线程随后的快照读到新值），并 +1 代际号。 */
    public void invalidate(long tenantId) {
        if (cache.remove(tenantId) != null) {
            log.debug("权益缓存失效 tenantId={}", tenantId);
        }
        epochs.bump(tenantId, CacheEpochService.ENTITLEMENT);
    }

    /**
     * 事务提交后再失效一次：并发读者可能在事务未提交时重新加载并缓存了旧值，
     * 只在事务内失效会把「旧值」永久留在缓存里。无事务时等价于立即失效。
     */
    public void invalidateAfterCommit(long tenantId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            invalidate(tenantId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                invalidate(tenantId);
            }
        });
    }

    private Entry entryOf(long tenantId) {
        long epoch = epochs.epochOf(tenantId, CacheEpochService.ENTITLEMENT);
        Entry cached = cache.get(tenantId);
        if (cached != null && cached.epoch == epoch && System.nanoTime() < cached.expireAtNanos) {
            return cached;
        }
        if (cached != null) {
            cache.remove(tenantId, cached);
        }
        return load(tenantId, epoch);
    }

    private Entry load(long tenantId, long epoch) {
        List<Map<String, Object>> subs = jdbc.queryForList(
                "select s.id, s.plan_id, s.status, s.start_at, s.end_at, s.grace_until, "
                        + "p.code as plan_code, p.name as plan_name "
                        + "from tenant_subscriptions s left join plans p on p.id = s.plan_id and p.deleted_at is null "
                        + "where s.tenant_id = ? and s.status in ('ACTIVE','GRACE') and s.deleted_at is null order by s.id",
                tenantId);
        List<Map<String, Object>> valid = subs.stream().filter(EntitlementService::inWindow).toList();
        LocalDateTime now = LocalDateTime.now();
        long nowNanos = System.nanoTime();
        if (valid.isEmpty()) {
            // 无有效订阅：空集也要缓存（否则每个请求都去打库），TTL 到点自然重算
            return put(tenantId, new Entry(null, null, null, null, null, Set.of(), nowNanos + ttlNanos, epoch));
        }
        if (valid.size() > 1) {
            throw new BizException(ErrorCode.BIZ_ERROR, "租户存在多条有效订阅，权益无法判定（tenantId=" + tenantId + "）");
        }
        Map<String, Object> sub = valid.get(0);
        Object planId = sub.get("plan_id");
        Set<String> features = applyOverrides(tenantId, planFeatures(((Number) planId).longValue()));
        // 缓存到期点 = min(now + TTL, 这条订阅真正失效的时刻)。
        // GRACE 看 grace_until（end_at 已过，拿它算会得到 <= now 的值，缓存等于每次都失效）；其余取较早者。
        LocalDateTime windowEnd = "GRACE".equals(asString(sub.get("status")))
                ? toTime(sub.get("grace_until"))
                : earlier(toTime(sub.get("end_at")), toTime(sub.get("grace_until")));
        long expireAtNanos = nowNanos + ttlNanos;
        if (windowEnd != null) {
            long windowNanos = Duration.between(now, windowEnd).toNanos();
            expireAtNanos = nowNanos + Math.max(0L, Math.min(ttlNanos, windowNanos));
        }
        return put(tenantId, new Entry(
                asString(sub.get("plan_code")),
                asString(sub.get("plan_name")),
                asString(sub.get("status")),
                toTime(sub.get("start_at")),
                toTime(sub.get("end_at")),
                Collections.unmodifiableSet(features),
                expireAtNanos,
                epoch));
    }

    /** 套餐自带的功能码（不含租户级覆盖）——与 {@link #load} 同一句 SQL，只有这一份。 */
    private Set<String> planFeatures(long planId) {
        return new LinkedHashSet<>(jdbc.queryForList(
                "select feature_code from plan_features where plan_id = ? order by feature_code",
                String.class, planId));
    }

    /**
     * 套上租户级覆盖：{@code enabled=1} 额外授予、{@code enabled=0} 显式收敛，{@code expire_at} 过了即视为不存在。
     * 先加后减；同一功能只有一条活跃覆盖（唯一键保证），所以顺序不影响结果。
     */
    private Set<String> applyOverrides(long tenantId, Set<String> features) {
        for (Map<String, Object> ov : jdbc.queryForList(
                "select feature_code, enabled, expire_at from tenant_feature_overrides "
                        + "where tenant_id = ? and deleted_at is null order by id", tenantId)) {
            String code = String.valueOf(ov.get("feature_code"));
            if (code.isBlank() || expired(ov.get("expire_at"))) {
                continue;
            }
            if (truthy(ov.get("enabled"))) {
                features.add(code);
            } else {
                features.remove(code);
            }
        }
        return features;
    }

    /**
     * 「如果把套餐换成 {@code planId}」会得到的功能集（v5.1）：仍是「套餐 ∪ 授予 − 收敛」同一份口径，
     * 只把套餐那一半换掉，<b>不读缓存也不写缓存</b>——它回答的是「假设」，不是「现状」。
     *
     * <p>降档预演与换档响应共用这一个方法：预演说「会掉 4 个功能」和真换档后拦截器回 40301，
     * 必须是同一个数。</p>
     */
    public Set<String> featuresWithPlan(long tenantId, long planId) {
        return applyOverrides(tenantId, planFeatures(planId));
    }

    private Entry put(long tenantId, Entry entry) {
        if (cache.size() >= MAX_CACHE_ENTRIES && !cache.containsKey(tenantId)) {
            cache.clear();
            log.warn("权益缓存条目数达到上限 {}，已整体清空（正常租户量应远小于该值）", MAX_CACHE_ENTRIES);
        }
        cache.put(tenantId, entry);
        return entry;
    }

    private static LocalDateTime earlier(LocalDateTime a, LocalDateTime b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isBefore(b) ? a : b;
    }

    private static String asString(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static boolean expired(Object expireAt) {
        LocalDateTime expire = toTime(expireAt);
        return expire != null && expire.isBefore(LocalDateTime.now());
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() == 1;
        }
        return false;
    }

    private static boolean inWindow(Map<String, Object> sub) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime end = toTime(sub.get("end_at"));
        LocalDateTime graceUntil = toTime(sub.get("grace_until"));
        // GRACE 的语义就是「end_at 已经过了、但宽限期还没过」：此时不能再拿 end_at 卡它，
        // 否则清扫任务把订阅落成 GRACE 后权益立刻掉零，宽限期成了摆设。
        if ("GRACE".equals(asString(sub.get("status")))) {
            LocalDateTime grace = graceUntil != null ? graceUntil : end;
            return grace == null || !grace.isBefore(now);
        }
        if (end != null && end.isBefore(now)) {
            return false;
        }
        return graceUntil == null || !graceUntil.isBefore(now);
    }

    private static LocalDateTime toTime(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof LocalDateTime ldt) {
            return ldt;
        }
        if (v instanceof java.util.Date d) {
            return LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault());
        }
        return null;
    }

    /** 缓存条目：一份权益快照 + 它的到期时刻（monotonic 纳秒）+ 算它时的代际号（v5.3，跨实例一致）。 */
    private static final class Entry {
        final String planCode;
        final String planName;
        final String status;
        final LocalDateTime startAt;
        final LocalDateTime endAt;
        final Set<String> features;
        final long expireAtNanos;
        final long epoch;

        Entry(String planCode, String planName, String status, LocalDateTime startAt, LocalDateTime endAt,
              Set<String> features, long expireAtNanos, long epoch) {
            this.planCode = planCode;
            this.planName = planName;
            this.status = status;
            this.startAt = startAt;
            this.endAt = endAt;
            this.features = features;
            this.expireAtNanos = expireAtNanos;
            this.epoch = epoch;
        }
    }
}
