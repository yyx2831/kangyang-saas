package com.kangyang.core.auth;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 登录：按租户编码定位租户 → 校验账号密码 → 查角色权限点 → 签发 token。
 * 失败一律回 401 且话术统一，不区分"租户不存在 / 账号不存在 / 密码错"，避免枚举。
 */
@Service
public class AuthService {

    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final PasswordEncoder encoder;
    private final TokenVersionService tokenVersionService;
    private final PermService permService;
    private final LoginGuard loginGuard;

    public AuthService(JdbcTemplate jdbc, JwtService jwtService, PasswordEncoder encoder,
                       TokenVersionService tokenVersionService, PermService permService, LoginGuard loginGuard) {
        this.jdbc = jdbc;
        this.jwtService = jwtService;
        this.encoder = encoder;
        this.tokenVersionService = tokenVersionService;
        this.permService = permService;
        this.loginGuard = loginGuard;
    }

    /**
     * 登录。{@code clientIp} 只用于「来源维度」的失败计数（v5.5 限流），不落库、不进 token。
     */
    public LoginResult login(String tenantCode, String username, String rawPassword, String clientIp) {
        if (tenantCode == null || tenantCode.isBlank() || username == null || username.isBlank()
                || rawPassword == null || rawPassword.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "租户编码、账号、密码都不能为空");
        }

        // 先判锁、再校验：锁定期间连 BCrypt 都不跑（撞库是 CPU 攻击），也不给「锁着试正确密码」留探测面
        loginGuard.ensureNotLocked(tenantCode, username, clientIp);

        // status 是 tinyint(1)，Connector/J 默认按 Boolean 读：0→false、1→true，而 2 也会变成 true！
        // 必须让 SQL 直接给整数，否则「过期(2)」会被当成「正常(1)」，清扫落下的过期状态在登录侧完全失效。
        List<Map<String, Object>> tenants = jdbc.queryForList(
                "select id, code, name, cast(status as signed) as status, expire_at from tenants where code = ? and deleted_at is null", tenantCode.trim());
        if (tenants.isEmpty()) {
            loginGuard.recordFailure(tenantCode, username, clientIp, "租户不存在");
            throw unauthorized();
        }
        long tenantId = ((Number) tenants.get(0).get("id")).longValue();

        // 租户状态由平台平面维护：0 停用 / 1 正常 / 2 过期。停用或过期时连登录都不给，
        // 否则「平台把租户停了、租户里的人还能接着用」等于没停。
        int tenantStatus = toInt(tenants.get(0).get("status"), 1);
        if (tenantStatus == 0) {
            throw new BizException(ErrorCode.FORBIDDEN, "该租户已停用，请联系平台运营");
        }
        if (tenantStatus == 2 || isExpired(tenants.get(0).get("expire_at"))) {
            throw new BizException(ErrorCode.FORBIDDEN, "该租户服务已到期，请联系平台运营续约");
        }

        // status 是 tinyint(1)，Connector/J 会映射成 Boolean，所以这里在 SQL 里就转成布尔别名，别直接强转 Number
        List<Map<String, Object>> users = jdbc.queryForList(
                "select id, username, real_name, status = 1 as enabled, password_hash from users " +
                        "where tenant_id = ? and username = ? and deleted_at is null",
                tenantId, username.trim());
        if (users.isEmpty()) {
            loginGuard.recordFailure(tenantCode, username, clientIp, "账号不存在");
            throw unauthorized();
        }
        Map<String, Object> row = users.get(0);
        long userId = ((Number) row.get("id")).longValue();
        if (!isEnabled(row.get("enabled"))) {
            // 账号禁用是运营动作，不是爆破，不计数（否则运营停一个人的号，反倒把同 IP 的同事锁了）
            throw new BizException(ErrorCode.FORBIDDEN, "账号已被禁用");
        }
        String hash = String.valueOf(row.get("password_hash"));
        if (!encoder.matches(rawPassword, hash)) {
            loginGuard.recordFailure(tenantCode, username, clientIp, "密码不正确");
            throw unauthorized();
        }
        loginGuard.recordSuccess(tenantCode, username, clientIp);

        String realName = (String) row.get("real_name");
        Set<String> perms = permsOf(tenantId, userId);

        String token = jwtService.issue(tenantId, userId, realName, perms, false,
                tokenVersionService.tenantVersionOf(tenantId, userId),
                tokenVersionService.userVersionOf(tenantId, userId));
        return new LoginResult(token, jwtService.ttlSeconds(), tenantId, userId, realName, List.copyOf(perms));
    }

    /**
     * 换新 token（v3.4）：入参是「仍在有效期内且未被吊销」的 token。
     * 不做「过期后容忍」——过期就该重新登录，否则吊销语义会被「窗口期」打穿。
     * 权限点重新查一遍：refresh 恰好是甩掉旧权限快照的时机。
     */
    public LoginResult refresh(String token) {
        JwtService.Parsed parsed = jwtService.parseFull(token);
        TenantContext.Principal p = parsed.principal();
        if (p.platform()) {
            throw new BizException(ErrorCode.FORBIDDEN, "平台 token 不能换租户 token");
        }
        tokenVersionService.check(p, parsed.tenantVersion(), parsed.userVersion());
        Set<String> perms = permsOf(p.tenantId(), p.userId());
        String fresh = jwtService.issue(p.tenantId(), p.userId(), p.operatorName(), perms, false,
                tokenVersionService.tenantVersionOf(p.tenantId(), p.userId()),
                tokenVersionService.userVersionOf(p.tenantId(), p.userId()));
        return new LoginResult(fresh, jwtService.ttlSeconds(), p.tenantId(), p.userId(), p.operatorName(),
                List.copyOf(perms));
    }

    /**
     * 权限点口径集中在 {@link PermService}（v5.2）：登录/续期与拦截器**共用同一份实现**，
     * 所以「登录拿到的权限点」与「每个请求实际判定的权限点」永远不会是两套 SQL。
     */
    private Set<String> permsOf(long tenantId, long userId) {
        return permService.permsOf(tenantId, userId);
    }

    private BizException unauthorized() {
        return new BizException(ErrorCode.UNAUTHORIZED, "租户或账号密码不正确");
    }

    /** tinyint(1) 的布尔表达式，驱动可能给 Boolean 也可能给 Integer，两种都认。 */
    private static boolean isEnabled(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() == 1;
        }
        return false;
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

    /** expire_at 为 DATETIME(3)，驱动可能给 Timestamp / LocalDateTime，两种都认；前者精度到毫秒。 */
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

    public record LoginResult(String token, long expiresInSeconds, long tenantId, long userId,
                              String realName, List<String> perms) {
    }
}
