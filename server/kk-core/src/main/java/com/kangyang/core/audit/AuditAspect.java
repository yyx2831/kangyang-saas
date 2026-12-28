package com.kangyang.core.audit;

import com.kangyang.core.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;

/**
 * 审计切面：方法成功记 SUCCESS、抛异常记 ERROR（异常照旧往外抛，不改业务行为）。
 * 审计写库失败只打日志，不影响主流程。
 */
@Aspect
@Component
public class AuditAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditAspect.class);

    private final JdbcTemplate jdbc;
    private final int retainYears;

    public AuditAspect(JdbcTemplate jdbc, @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.jdbc = jdbc;
        this.retainYears = retainYears;
    }

    @Around("@annotation(audit)")
    public Object around(ProceedingJoinPoint pjp, Audit audit) throws Throwable {
        String result = "SUCCESS";
        try {
            return pjp.proceed();
        } catch (Throwable t) {
            result = "ERROR";
            throw t;
        } finally {
            write(pjp, audit, result);
        }
    }

    private void write(ProceedingJoinPoint pjp, Audit audit, String result) {
        if ("ERROR".equals(result) && audit.skipOnError()) {
            // 登录失败（含 429）是攻击者可无限制造的输入：失败不落库，留痕交给「锁定事件」（v5.7）
            return;
        }
        try {
            HttpServletRequest req = currentRequest();
            Long tenantId = TenantContext.currentTenantIdOrNull();
            jdbc.update("""
                    insert into audit_logs
                      (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                       result, ip, user_agent, trace_id, retain_until)
                    values (?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    tenantId == null ? 0L : tenantId,
                    TenantContext.currentUserIdOrZero(),
                    operatorName(),
                    audit.action(),
                    blankToNull(audit.module()),
                    blankToNull(audit.resourceType()),
                    resourceIdOf(pjp, audit),
                    result,
                    req == null ? null : clientIp(req),
                    req == null ? null : truncate(req.getHeader("User-Agent"), 255),
                    TenantContext.currentTraceId(),
                    LocalDate.now().plusYears(retainYears));
        } catch (Exception e) {
            log.warn("审计写入失败 action={} result={}", audit.action(), result, e);
        }
    }

    private String operatorName() {
        TenantContext.Principal p = TenantContext.get();
        if (p == null || p.operatorName() == null || p.operatorName().isBlank()) {
            return null;
        }
        return truncate(p.operatorName(), 64);
    }

    /**
     * 对象 id：按 {@link Audit#resourceIdArg()} 指定的**位置**取实参。
     *
     * <p>只认数字入参（{@code long}/{@code Long}/{@code int}/{@code Number}）；不是数字就落 null——不把
     * 「对象名」「命令对象」误当 id 存进 {@code resource_id}，那一列专门回答「这条记录说的是哪一个对象」，
     * 混进别的值，平台审计页的「死语境」判定就会瞎。</p>
     */
    private static String resourceIdOf(ProceedingJoinPoint pjp, Audit audit) {
        int idx = audit.resourceIdArg();
        if (idx < 0) {
            return null;
        }
        Object[] args = pjp.getArgs();
        if (args == null || idx >= args.length) {
            return null;
        }
        Object v = args[idx];
        if (v instanceof Number n) {
            return String.valueOf(n.longValue());
        }
        return null;
    }

    private static HttpServletRequest currentRequest() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            return attrs.getRequest();
        }
        return null;
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return truncate(xff.split(",")[0].trim(), 64);
        }
        return truncate(req.getRemoteAddr(), 64);
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
