package com.kangyang.core.auth;

import com.kangyang.core.cache.CacheEpochService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 权限点「请求时现算」（v5.2）：{@code perms} 曾经只写进 JWT，于是「撤掉一个人的授权 / 改他的生效期」要等他重登才生效
 * ——运营看着页面写着「（重新登录后生效）」，实际是「不知道什么时候生效」。
 *
 * <p>权限点本来就是**派生量**（{@code user_roles} × 生效期 × {@code role_permissions}），
 * 冻结在 token 里等于给一个会变的事实拍快照。这里改成：拦截器每个请求按 {@code tenantId + userId} 现算，
 * 结果按条目缓存 {@code kangyang.auth.perm-cache.ttl-seconds}（默认 10 秒，只给「绕过接口直改库」兜底）；
 * 所有写授权的路径（改角色 / 改绑语境 / 单条改期 / 改角色的权限点 / 删角色）写完后
 * 立刻 {@link #invalidate} 并在事务提交后再清一次（和权益缓存 v3.2、版本缓存 v3.4 同一个坑：
 * 提交前清，并发读者可能拿着未提交的旧数据回填）。</p>
 *
 * <p>为什么用 10 秒而不是 60 秒：权限点的变化是运营的**即时动作**（撤一个人的权要马上生效），
 * 而查询本身是一条小 SQL；缓存只是防止同一请求链里重复查（拦截器 + 业务二次判定）。
 * 为什么要缓存而不是每请求必查：{@code hasPerm} 在业务层还会被再问一次（如档案范围的
 * 「有 manage 就豁免」），同一请求里不该重复查两遍库。</p>
 *
 * <p><b>多实例（v5.3）</b>：缓存条目记下「算它时的代际号」，命中前先读 {@code cache_epochs} 里的代际号比对
 * （{@link CacheEpochService#PERM}）。一致性由库里的代际号保证，其它实例改授权后本实例下一次请求就重算，
 * 不依赖广播也不依赖 TTL；TTL 只兜「时间自己走到」（{@code effective_from} 到点生效）这类不改变代际号的变化。</p>
 */
@Component
public class PermService {

    private static final Logger log = LoggerFactory.getLogger(PermService.class);
    private static final int MAX_CACHE_ENTRIES = 5000;

    private final JdbcTemplate jdbc;
    private final CacheEpochService epochs;
    private final long ttlNanos;
    /** key: {@code t{tenantId}:u{userId}} */
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public PermService(JdbcTemplate jdbc, CacheEpochService epochs,
                       @Value("${kangyang.auth.perm-cache.ttl-seconds:10}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.epochs = epochs;
        this.ttlNanos = Math.max(1, ttlSeconds) * 1000L * 1000L * 1000L;
    }

    /** epoch：算这份权限点时代际号是多少；比对不上就说明别的实例（或直改库）动过授权。 */
    private record Entry(Set<String> perms, long epoch, long expireAtNanos) {
    }

    /**
     * 这个人此刻有哪些权限点。口径与 v4.2 起的登录口径**完全一致**：只算「当前处于生效期」的授权行
     * （{@code effective_from}/{@code effective_to} 可空，左闭右开），权限点为空就是没权限。
     */
    public Set<String> permsOf(long tenantId, long userId) {
        String key = key(tenantId, userId);
        long epoch = epochs.epochOf(tenantId, CacheEpochService.PERM);
        Entry hit = fresh(key);
        if (hit != null && hit.epoch() == epoch) {
            return hit.perms();
        }
        Set<String> perms = new LinkedHashSet<>(jdbc.queryForList(
                "select distinct p.code from permissions p "
                        + "join role_permissions rp on rp.permission_id = p.id "
                        + "join user_roles ur on ur.role_id = rp.role_id "
                        + "where ur.tenant_id = ? and ur.user_id = ? and p.deleted_at is null "
                        + "and (ur.effective_from is null or ur.effective_from <= now(3)) "
                        + "and (ur.effective_to is null or ur.effective_to > now(3))",
                String.class, tenantId, userId));
        return put(key, new Entry(Set.copyOf(perms), epoch, System.nanoTime() + ttlNanos)).perms();
    }

    /**
     * 清掉单个账号的条目（写授权 / 改期 / 改绑后立刻调一次），并把这个租户的代际号 +1
     * ——本进程清缓存只是省一次重算，真正让**其它实例**下一次请求就重算的是代际号。
     */
    public void invalidate(long tenantId, long userId) {
        cache.remove(key(tenantId, userId));
        epochs.bump(tenantId, CacheEpochService.PERM);
    }

    /**
     * 事务内写完授权后的补刀：提交前清过一次，但并发读者可能在提交前读到旧行并回填缓存，
     * 所以提交后再清一次，「撤权立即生效」才站得住。
     */
    public void invalidateAfterCommit(long tenantId, long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidate(tenantId, userId);
                }
            });
        }
    }

    /** 写授权后调用：立刻清 + 提交后再清。 */
    public void touch(long tenantId, long userId) {
        invalidate(tenantId, userId);
        invalidateAfterCommit(tenantId, userId);
    }

    /**
     * 角色的权限点 / 角色本身被改动：持有这个角色的所有账号都要重算。
     * 这里**不按生效期过滤**——撤掉一个角色的权限，连「还没开始生效」的授权行也必须跟着失效。
     */
    public void invalidateRole(long tenantId, long roleId) {
        List<Long> userIds = jdbc.queryForList(
                "select distinct user_id from user_roles where tenant_id = ? and role_id = ?",
                Long.class, tenantId, roleId);
        for (Long uid : userIds) {
            if (uid == null) {
                continue;
            }
            touch(tenantId, uid);
        }
    }

    /** 租户级变更（极少用）：清掉这个租户下所有账号的条目，并 +1 代际号。 */
    public void invalidateTenant(long tenantId) {
        cache.keySet().removeIf(k -> k.startsWith("t" + tenantId + ":"));
        epochs.bump(tenantId, CacheEpochService.PERM);
    }

    private static String key(long tenantId, long userId) {
        return "t" + tenantId + ":u" + userId;
    }

    /** 本进程缓存的 TTL（秒），给平台侧观测「最多等多久」用。 */
    public long ttlSeconds() {
        return ttlNanos / 1000L / 1000L / 1000L;
    }

    /**
     * 缓存观测（v5.4）：只数条目、不改缓存。按 {@code t{tenantId}:} 前缀聚合本租户的条目，
     * 分别给「条目数 / 未过期数 / 代际号落后的条数」——后者大于 0 意味着下一个请求就会重算。
     */
    public Map<String, Object> cacheStats(long tenantId) {
        long dbEpoch = epochs.epochOf(tenantId, CacheEpochService.PERM);
        String prefix = "t" + tenantId + ":";
        int entries = 0;
        int live = 0;
        int stale = 0;
        long minTtlLeftMs = -1;
        long now = System.nanoTime();
        for (Map.Entry<String, Entry> en : cache.entrySet()) {
            if (!en.getKey().startsWith(prefix)) {
                continue;
            }
            entries++;
            Entry e = en.getValue();
            if (now >= e.expireAtNanos()) {
                continue;
            }
            live++;
            if (e.epoch() != dbEpoch) {
                stale++;
                continue;
            }
            long leftMs = (e.expireAtNanos() - now) / 1_000_000L;
            minTtlLeftMs = minTtlLeftMs < 0 ? leftMs : Math.min(minTtlLeftMs, leftMs);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("scope", CacheEpochService.PERM);
        out.put("entries", entries);
        out.put("live", live);
        out.put("stale", stale);
        out.put("dbEpoch", dbEpoch);
        out.put("ttlSeconds", ttlSeconds());
        out.put("minTtlLeftMs", minTtlLeftMs);
        return out;
    }

    private Entry fresh(String key) {
        Entry cached = cache.get(key);
        if (cached == null) {
            return null;
        }
        if (System.nanoTime() < cached.expireAtNanos()) {
            return cached;
        }
        cache.remove(key, cached);
        return null;
    }

    private Entry put(String key, Entry entry) {
        if (cache.size() >= MAX_CACHE_ENTRIES && !cache.containsKey(key)) {
            cache.clear();
            log.warn("权限点缓存条目数达到上限 {}，已整体清空", MAX_CACHE_ENTRIES);
        }
        cache.put(key, entry);
        return entry;
    }
}
