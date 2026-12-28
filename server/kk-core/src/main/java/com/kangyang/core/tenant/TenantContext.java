package com.kangyang.core.tenant;

import com.kangyang.core.exception.TenantRequiredException;

import java.util.Set;

/**
 * 请求级租户上下文。JwtAuthInterceptor 解析 token 后写入，afterCompletion 必清，避免线程池串租户。
 * perms 是签发时就查好的权限点集合，请求内不再回查数据库。
 *
 * <p>{@code platform=true} 表示这是平台运营通道（token 里 {@code plt=1}、{@code tid=0}）：
 * 只能访问 {@code /api/v1/platform/**}，且不要求租户标识；反过来租户 token 也进不了平台接口。
 * 平台主体的身份来源是 {@code platform_subjects}（{@code user_type=PLATFORM} 的 users + 有效期内授权），
 * 不走 {@code user_roles.org_id=0}——那是租户内全局语境，不是跨租户身份。</p>
 */
public final class TenantContext {

    private TenantContext() {
    }

    public record Principal(Long tenantId, Long userId, String operatorName, String traceId, Set<String> perms,
                            boolean platform) {

        /** 租户通道的常规主体（兼容旧构造口径） */
        public Principal(Long tenantId, Long userId, String operatorName, String traceId, Set<String> perms) {
            this(tenantId, userId, operatorName, traceId, perms, false);
        }

        public boolean hasPerm(String code) {
            return code != null && perms != null && perms.contains(code);
        }
    }

    private static final ThreadLocal<Principal> HOLDER = new ThreadLocal<>();

    public static void set(Principal principal) {
        HOLDER.set(principal);
    }

    public static Principal get() {
        return HOLDER.get();
    }

    /** 取租户 id，没有就抛——宁可 400，也不让"不带租户的查询"落到全表 */
    public static Long requireTenantId() {
        Principal p = HOLDER.get();
        if (p == null || p.tenantId() == null) {
            throw new TenantRequiredException("当前请求没有租户上下文");
        }
        return p.tenantId();
    }

    /** 平台通道下允许为空 */
    public static Long currentTenantIdOrNull() {
        Principal p = HOLDER.get();
        return p == null ? null : p.tenantId();
    }

    public static Long currentUserIdOrZero() {
        Principal p = HOLDER.get();
        return (p == null || p.userId() == null) ? 0L : p.userId();
    }

    /** 当前请求是否持有某权限点；无上下文一律 false（用于服务层做数据范围收窄） */
    public static boolean hasPerm(String code) {
        Principal p = HOLDER.get();
        return p != null && p.hasPerm(code);
    }

    /** 当前请求是否平台运营通道 */
    public static boolean isPlatform() {
        Principal p = HOLDER.get();
        return p != null && p.platform();
    }

    public static String currentTraceId() {
        Principal p = HOLDER.get();
        return p == null ? null : p.traceId();
    }

    public static void clear() {
        HOLDER.remove();
    }
}
