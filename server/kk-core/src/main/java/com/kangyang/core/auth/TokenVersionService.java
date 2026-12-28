package com.kangyang.core.auth;

import com.kangyang.core.cache.CacheEpochService;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * token 版本戳校验（v3.4）：JWT 本身无状态，签发后直到 exp 都有效，停租户 / 禁账号
 * 过去只能等 2 小时自然过期。这里把「租户版本 + 账号版本」写进 claims，拦截器逐请求比对：
 * 吊销 = 版本 +1，旧 token 的 claim 立刻对不上 → 401。
 *
 * <p>缓存纪律与 v3.2 权益缓存一致：按「租户:账号」缓存一次查询结果，TTL 默认 60 秒
 * （{@code kangyang.auth.version-cache.ttl-seconds}），给「绕过接口直改库」兜底；
 * 所有写路径 bump 后立刻 {@link #invalidateTenant}/{@link #invalidateUser}，
 * 同进程内后续请求立即读到新版本，不用等 TTL。</p>
 *
 * <p>为什么不用「内存吊销名单」：进程重启后名单清零，已吊销 token 会复活；版本在库里，
 * 重启后照样对不上。为什么不在每个请求查库：版本是低频变更数据，60 秒缓存足够。</p>
 *
 * <p><b>多实例（v5.3）</b>：缓存条目记下算它时的代际号（{@link CacheEpochService#VERSION} /
 * {@link CacheEpochService#PLATFORM}），命中前先比库里的值，不一致就重算。于是「停租户 / 踢一个人」
 * 在 A 实例执行后，B 实例的下一次请求就回 401，不用等 60 秒；TTL 只兜「绕过接口直改库」。</p>
 */
@Component
public class TokenVersionService {

    private static final Logger log = LoggerFactory.getLogger(TokenVersionService.class);
    private static final int MAX_CACHE_ENTRIES = 5000;

    private final JdbcTemplate jdbc;
    private final CacheEpochService epochs;
    private final long ttlNanos;
    /** key: {@code t{tenantId}:u{userId}}（租户通道）/ {@code p{userId}}（平台通道） */
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public TokenVersionService(JdbcTemplate jdbc, CacheEpochService epochs,
                               @Value("${kangyang.auth.version-cache.ttl-seconds:60}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.epochs = epochs;
        this.ttlNanos = Math.max(1, ttlSeconds) * 1000L * 1000L * 1000L;
    }

    /** 缓存条目：租户通道带租户/账号两个版本与状态；平台通道版本恒为 0；epoch 是算它时的代际号（v5.3）。 */
    private record Entry(long tenantVersion, long userVersion, boolean ok, long expireAtNanos, long epoch) {
    }

    /**
     * 校验 token 是否仍然「活着」：租户/账号未停用未过期、版本与 claims 一致。
     * 不通过一律 401——前端据此提示重新登录，而不是把它当 403（权限问题）处理。
     */
    public void check(TenantContext.Principal p, long tokenTenantVersion, long tokenUserVersion) {
        if (p.platform()) {
            Entry e = platformEntry(p.userId());
            if (!e.ok()) {
                throw new BizException(ErrorCode.UNAUTHORIZED, "平台登录状态已失效，请重新登录");
            }
            return;
        }
        Entry e = tenantEntry(p.tenantId(), p.userId());
        if (!e.ok()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "登录状态已失效（租户或账号不可用），请重新登录");
        }
        if (e.tenantVersion() != tokenTenantVersion || e.userVersion() != tokenUserVersion) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "登录状态已失效（已被吊销），请重新登录");
        }
    }

    /** 当前版本，供签发 token 时写 claims（login / refresh 共用）。 */
    public long tenantVersionOf(long tenantId, long userId) {
        return tenantEntry(tenantId, userId).tenantVersion();
    }

    public long userVersionOf(long tenantId, long userId) {
        return tenantEntry(tenantId, userId).userVersion();
    }

    /** 吊销一个租户下的全部 token（停租户 / 转过期 / 手动踢线）。 */
    public long bumpTenant(long tenantId) {
        jdbc.update("update tenants set token_version = token_version + 1 where id = ?", tenantId);
        invalidateTenant(tenantId);
        long v = queryLong("select coalesce(max(token_version), 0) from tenants where id = ?", tenantId);
        log.info("租户 token 版本已 +1：tenantId={} tokenVersion={}", tenantId, v);
        return v;
    }

    /** 吊销单个账号的 token（禁用 / 删除账号 / 重置密码）。 */
    public long bumpUser(long tenantId, long userId) {
        jdbc.update("update users set token_version = token_version + 1 where id = ?", userId);
        invalidateUser(tenantId, userId);
        long v = queryLong("select coalesce(max(token_version), 0) from users where id = ?", userId);
        log.info("账号 token 版本已 +1：tenantId={} userId={} tokenVersion={}", tenantId, userId, v);
        return v;
    }

    /** 吊销平台主体的 token（主体撤销 / 平台账号安全问题）。 */
    public long bumpPlatformSubject(long userId) {
        jdbc.update("update platform_subjects set token_version = token_version + 1 where user_id = ?", userId);
        cache.remove("p" + userId);
        epochs.bump(CacheEpochService.NO_TENANT, CacheEpochService.PLATFORM);
        long v = queryLong("select coalesce(max(token_version), 0) from platform_subjects where user_id = ?", userId);
        log.info("平台主体 token 版本已 +1：userId={} tokenVersion={}", userId, v);
        return v;
    }

    public void invalidateTenant(long tenantId) {
        cache.keySet().removeIf(k -> k.startsWith("t" + tenantId + ":"));
        epochs.bump(tenantId, CacheEpochService.VERSION);
    }

    /**
     * 事务内 bump 时的补刀：提交前 invalidate 有「并发读者回填旧版本」的窗口
     * （和权益缓存 v3.2 同一个坑），提交后再清一次，才能保证「停租户立即生效」。
     */
    public void invalidateTenantAfterCommit(long tenantId) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            invalidateTenant(tenantId);
                        }
                    });
        }
    }

    public void invalidateUser(long tenantId, long userId) {
        cache.keySet().removeIf(k -> k.endsWith(":u" + userId) || k.equals("p" + userId));
        epochs.bump(tenantId, CacheEpochService.VERSION);
    }

    /** 本进程缓存的 TTL（秒），给平台侧观测「最多等多久」用。 */
    public long ttlSeconds() {
        return ttlNanos / 1000L / 1000L / 1000L;
    }

    /**
     * 缓存观测（v5.4）：只数条目、不改缓存。租户通道按 {@code t{tenantId}:} 聚合，平台通道按 {@code p} 前缀全局聚合
     * （平台条目不分租户，弹窗里显示「全局 N 条」）。{@code stale} 是「未过期但代际号落后」的条数，大于 0 意味着下一个请求就会重算。
     */
    public Map<String, Object> cacheStats(long tenantId) {
        long tenantEpoch = epochs.epochOf(tenantId, CacheEpochService.VERSION);
        long platformEpoch = epochs.epochOf(CacheEpochService.NO_TENANT, CacheEpochService.PLATFORM);
        String prefix = "t" + tenantId + ":";
        int tenantEntries = 0;
        int tenantLive = 0;
        int tenantStale = 0;
        int platformEntries = 0;
        int platformLive = 0;
        int platformStale = 0;
        long now = System.nanoTime();
        for (Map.Entry<String, Entry> en : cache.entrySet()) {
            Entry e = en.getValue();
            boolean live = now < e.expireAtNanos();
            if (en.getKey().startsWith(prefix)) {
                tenantEntries++;
                if (!live) {
                    continue;
                }
                tenantLive++;
                if (e.epoch() != tenantEpoch) {
                    tenantStale++;
                }
            } else if (en.getKey().startsWith("p")) {
                platformEntries++;
                if (!live) {
                    continue;
                }
                platformLive++;
                if (e.epoch() != platformEpoch) {
                    platformStale++;
                }
            }
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("scope", CacheEpochService.VERSION);
        out.put("entries", tenantEntries);
        out.put("live", tenantLive);
        out.put("stale", tenantStale);
        out.put("dbEpoch", tenantEpoch);
        out.put("ttlSeconds", ttlSeconds());
        out.put("platformEntries", platformEntries);
        out.put("platformLive", platformLive);
        out.put("platformStale", platformStale);
        out.put("platformEpoch", platformEpoch);
        return out;
    }

    private Entry tenantEntry(long tenantId, long userId) {
        String key = "t" + tenantId + ":u" + userId;
        long epoch = epochs.epochOf(tenantId, CacheEpochService.VERSION);
        Entry hit = fresh(key);
        if (hit != null && hit.epoch() == epoch) {
            return hit;
        }
        // 一次查询拿齐「租户状态 + 租户版本 + 账号状态 + 账号版本」；tinyint(1) 必须 cast 成整数（坑 29）
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap(
                    "select cast(t.status as signed) as tenant_status, t.expire_at, t.token_version as tenant_version, "
                            + "cast(u.status as signed) as user_status, u.deleted_at, u.token_version as user_version "
                            + "from tenants t join users u on u.tenant_id = t.id and u.id = ? "
                            + "where t.id = ? and t.deleted_at is null", userId, tenantId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            // 租户或账号已被逻辑删除：给一个 ok=false 的条目（版本 -1 与任何 claims 都不等）
            return put(key, new Entry(-1, -1, false, System.nanoTime() + ttlNanos, epoch));
        }
        int tenantStatus = toInt(row.get("tenant_status"), 0);
        int userStatus = toInt(row.get("user_status"), 0);
        // 与 AuthService#login 同口径：停用(0)/过期(2)/expire_at 已过 都不再放行，防止清扫没跑到时 token 继续用
        boolean ok = tenantStatus == 1 && userStatus == 1 && row.get("deleted_at") == null
                && !isExpired(row.get("expire_at"));
        Entry entry = new Entry(toLong(row.get("tenant_version")), toLong(row.get("user_version")), ok,
                System.nanoTime() + ttlNanos, epoch);
        return put(key, entry);
    }

    private Entry platformEntry(long userId) {
        String key = "p" + userId;
        long epoch = epochs.epochOf(CacheEpochService.NO_TENANT, CacheEpochService.PLATFORM);
        Entry hit = fresh(key);
        if (hit != null && hit.epoch() == epoch) {
            return hit;
        }
        Map<String, Object> row;
        try {
            // 平台通道没有租户版本；ok = 账号启用 + 存在有效期内 ACTIVE 主体
            row = jdbc.queryForMap(
                    "select cast(u.status as signed) as user_status, u.deleted_at, "
                            + "(select count(*) from platform_subjects s where s.user_id = u.id and s.status = 'ACTIVE' "
                            + " and (s.valid_from is null or s.valid_from <= curdate()) "
                            + " and (s.valid_until is null or s.valid_until >= curdate())) as active_subjects "
                            + "from users u where u.id = ? and u.tenant_id = 0", userId);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return put(key, new Entry(0, -1, false, System.nanoTime() + ttlNanos, epoch));
        }
        int userStatus = toInt(row.get("user_status"), 0);
        boolean ok = userStatus == 1 && row.get("deleted_at") == null && toLong(row.get("active_subjects")) > 0;
        return put(key, new Entry(0, 0, ok, System.nanoTime() + ttlNanos, epoch));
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
            log.warn("token 版本缓存条目数达到上限 {}，已整体清空", MAX_CACHE_ENTRIES);
        }
        cache.put(key, entry);
        return entry;
    }

    private long queryLong(String sql, Object... args) {
        try {
            Number n = jdbc.queryForObject(sql, Number.class, args);
            return n == null ? 0L : n.longValue();
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return 0L;
        }
    }

    private static long toLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof Boolean b) {
            return b ? 1L : 0L;
        }
        return 0L;
    }

    private static int toInt(Object v, int dft) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return dft;
    }

    /** expire_at 为 DATETIME(3)，驱动可能给 Timestamp / LocalDateTime，两种都认；null 视为不限期。 */
    private static boolean isExpired(Object v) {
        if (v == null) {
            return false;
        }
        java.time.LocalDateTime at;
        if (v instanceof java.sql.Timestamp ts) {
            at = ts.toLocalDateTime();
        } else if (v instanceof java.time.LocalDateTime ldt) {
            at = ldt;
        } else if (v instanceof java.util.Date d) {
            at = java.time.LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault());
        } else {
            return false;
        }
        return at.isBefore(java.time.LocalDateTime.now());
    }
}
