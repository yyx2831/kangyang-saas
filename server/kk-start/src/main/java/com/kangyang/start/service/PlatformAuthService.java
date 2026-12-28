package com.kangyang.start.service;

import com.kangyang.core.auth.JwtService;
import com.kangyang.core.auth.LoginGuard;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 平台运营通道登录。
 *
 * <p>身份来源是 {@code platform_subjects}（{@code users.user_type=PLATFORM}、{@code tenant_id=0} 的账号 +
 * 有效期内的主体授权），**不复用** {@code user_roles.org_id=0}——后者是租户内的全局语境，
 * 拿来当跨租户身份会让「谁都可能是平台」。</p>
 *
 * <p>平台主体没有权限点体系：登录成功即代表「可做平台运营动作」，具体能看哪些租户
 * 由 {@code platform_tenant_grants} 决定（本轮只做运营总览，聚合授权后续接）。</p>
 */
@Service
public class PlatformAuthService {

    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final PasswordEncoder encoder;
    private final com.kangyang.core.auth.TokenVersionService tokenVersionService;
    private final LoginGuard loginGuard;

    public PlatformAuthService(JdbcTemplate jdbc, JwtService jwtService, PasswordEncoder encoder,
                               com.kangyang.core.auth.TokenVersionService tokenVersionService,
                               LoginGuard loginGuard) {
        this.jdbc = jdbc;
        this.jwtService = jwtService;
        this.encoder = encoder;
        this.tokenVersionService = tokenVersionService;
        this.loginGuard = loginGuard;
    }

    /**
     * 平台登录。限流与租户通道共用 {@link LoginGuard}，但键前缀不同（平台没有租户编码，用 {@code P}）：
     * 撞租户账号锁不到平台账号，撞平台账号也锁不到任何租户——两条通道各自被人盯。
     */
    public LoginResult login(String username, String rawPassword, String clientIp) {
        if (username == null || username.isBlank() || rawPassword == null || rawPassword.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "平台账号、密码都不能为空");
        }

        // 先判锁、再校验（与租户通道同口径）
        loginGuard.ensureNotLocked(null, username, clientIp);

        List<Map<String, Object>> users = jdbc.queryForList(
                "select id, username, real_name, status = 1 as enabled, password_hash from users "
                        + "where tenant_id = 0 and username = ? and user_type = 'PLATFORM' and deleted_at is null",
                username.trim());
        if (users.isEmpty()) {
            loginGuard.recordFailure(null, username, clientIp, "平台账号不存在");
            throw unauthorized();
        }
        Map<String, Object> u = users.get(0);
        long userId = ((Number) u.get("id")).longValue();
        if (!isEnabled(u.get("enabled"))) {
            throw new BizException(ErrorCode.FORBIDDEN, "平台账号已被禁用");
        }
        if (!encoder.matches(rawPassword, String.valueOf(u.get("password_hash")))) {
            loginGuard.recordFailure(null, username, clientIp, "密码不正确");
            throw unauthorized();
        }
        loginGuard.recordSuccess(null, username, clientIp);

        // 主体授权必须在有效期内：平台账号存在 ≠ 有运营权
        List<Map<String, Object>> subjects = jdbc.queryForList(
                "select id, subject_type, status, valid_from, valid_until from platform_subjects "
                        + "where user_id = ?", userId);
        if (subjects.isEmpty()) {
            throw new BizException(ErrorCode.FORBIDDEN, "该账号没有平台主体授权");
        }
        Map<String, Object> s = subjects.get(0);
        if (!"ACTIVE".equals(String.valueOf(s.get("status")))) {
            throw new BizException(ErrorCode.FORBIDDEN, "平台主体授权已停用");
        }
        LocalDate today = LocalDate.now();
        Object from = s.get("valid_from");
        Object until = s.get("valid_until");
        if (from != null && toLocalDate(from).isAfter(today)) {
            throw new BizException(ErrorCode.FORBIDDEN, "平台主体授权尚未生效");
        }
        if (until != null && toLocalDate(until).isBefore(today)) {
            throw new BizException(ErrorCode.FORBIDDEN, "平台主体授权已过期");
        }

        String realName = (String) u.get("real_name");
        String token = jwtService.issue(null, userId, realName, java.util.Set.of(), true, 0, 0);
        return new LoginResult(token, jwtService.ttlSeconds(), ((Number) s.get("id")).longValue(),
                String.valueOf(s.get("subject_type")), realName);
    }

    /**
     * 平台 token 续期（v3.4）：只接受「仍有效且主体仍 ACTIVE」的平台 token。
     * 权限面由 {@code TokenVersionService#check} 统一判（账号启用 + 主体 ACTIVE + 有效期），
     * 主体被撤销后 refresh 也会 401，不会再签出可用 token。
     */
    public LoginResult refresh(String token) {
        com.kangyang.core.auth.JwtService.Parsed parsed = jwtService.parseFull(token);
        if (!parsed.principal().platform()) {
            throw new BizException(ErrorCode.FORBIDDEN, "租户 token 不能换平台 token");
        }
        tokenVersionService.check(parsed.principal(), 0, 0);
        long userId = parsed.principal().userId();

        List<Map<String, Object>> users = jdbc.queryForList(
                "select real_name from users where id = ? and tenant_id = 0 and user_type = 'PLATFORM' "
                        + "and deleted_at is null", userId);
        List<Map<String, Object>> subjects = jdbc.queryForList(
                "select id, subject_type from platform_subjects where user_id = ?", userId);
        if (users.isEmpty() || subjects.isEmpty()) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "平台主体已失效，请重新登录");
        }
        String realName = (String) users.get(0).get("real_name");
        String fresh = jwtService.issue(null, userId, realName, java.util.Set.of(), true, 0, 0);
        return new LoginResult(fresh, jwtService.ttlSeconds(), ((Number) subjects.get(0).get("id")).longValue(),
                String.valueOf(subjects.get(0).get("subject_type")), realName);
    }

    private BizException unauthorized() {
        return new BizException(ErrorCode.UNAUTHORIZED, "平台账号或密码不正确");
    }

    private static boolean isEnabled(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() == 1;
        }
        return false;
    }

    private static LocalDate toLocalDate(Object v) {
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.util.Date d) {
            return java.time.LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault()).toLocalDate();
        }
        return LocalDate.now();
    }

    public record LoginResult(String token, long expiresInSeconds, long subjectId, String subjectType,
                              String realName) {
    }
}
