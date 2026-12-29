package com.kangyang.core.audit;

import com.kangyang.core.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 带当前登录人的审计写入（v7.16）——给「服务层里循环发生的第 N 次动作」留痕。
 *
 * <p>为什么不能只靠 {@code @Audit}：切面挂在 Spring 代理上，<b>同一个类内部自己调自己不过代理</b>。
 * 批量退款（{@code POST /bills/refunds/batch}）在 {@code batchRefund} 里逐张调用 {@code refund}，
 * 这一路的 {@code refund} 是 {@code this.refund(...)}，所以单张端点上那条 {@code payment.refund} 注解
 * 对批量<b>一次都不会触发</b>——一次退三十笔，账上只有 {@code payment.refund.batch} 一行，
 * 事后查不出这三十笔分别是谁按的、退给谁多少。这个类的存在就是为了补上这三十行。</p>
 *
 * <p>口径与切面同一套，<b>不新造语义</b>：{@code tenant_id}／{@code operator_id}／{@code operator_name}
 * 取当前上下文（未登录按 0，名字为空写 null），{@code ip}／{@code user_agent} 取当前请求头，
 * {@code result} 由调用方给（循环里逐张成功才写，正常都是 {@code SUCCESS}），
 * {@code after_digest} 形状与 {@link SystemAuditWriter#toJson(Map)} 一致。</p>
 *
 * <p><b>不抛出</b>：留痕失败只降级为落 {@link DroppedAuditStore} 的 JSON Lines + error 日志。
 * 钱已经退出去了，审计写不进去不该把退款结果改成失败（那会让人重复退一次）。</p>
 */
@Component
public class AuditTrail {

    private static final Logger log = LoggerFactory.getLogger(AuditTrail.class);

    private final JdbcTemplate jdbc;
    private final DroppedAuditStore dropped;
    /** 与切面、{@link SystemAuditWriter} 同一把尺：配 0 或负数会让 retain_until 落在今天之前 */
    private final int retainYears;

    public AuditTrail(JdbcTemplate jdbc, DroppedAuditStore dropped,
                      @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.jdbc = jdbc;
        this.dropped = dropped;
        this.retainYears = Math.max(1, retainYears);
    }

    /**
     * 记一条「当前登录人」的审计。
     *
     * @param action       动作名（与 {@code @Audit} 同名字符串，如 {@code payment.refund}），落 {@code action}
     * @param moduleCode   模块，如 {@code data}
     * @param resourceType 被操作对象类型，如 {@code payment}
     * @param resourceId   对象标识（这里放账单 id，能直接点回那张单），落 {@code resource_id}
     * @param afterDigest  结果摘要（金额、方式、单号等），落 {@code after_digest}
     */
    public void write(String action, String moduleCode, String resourceType, String resourceId,
                      Map<String, Object> afterDigest) {
        long tenantId = 0L;
        long operatorId = 0L;
        String operatorName = null;
        try {
            tenantId = TenantContext.requireTenantId();
        } catch (Exception ignored) {
            // 没有租户上下文（理论上不会走到）：按未登录 0 记，不因为摘要字段缺失就不写
        }
        try {
            operatorId = TenantContext.currentUserIdOrZero();
            TenantContext.Principal p = TenantContext.get();
            operatorName = p == null ? null : cut(p.operatorName(), 64);
        } catch (Exception ignored) {
            // 同上：上下文取不到就按 0
        }

        HttpServletRequest req = null;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            req = attrs.getRequest();
        }
        String ip = req == null ? null : cut(clientIp(req), 64);
        String userAgent = req == null ? null : cut(req.getHeader("User-Agent"), 255);
        String afterJson = SystemAuditWriter.toJson(afterDigest);
        LocalDate retainUntil = LocalDate.now().plusYears(retainYears);

        try {
            jdbc.update("""
                    insert into audit_logs
                      (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                       result, ip, user_agent, trace_id, retain_until, after_digest)
                    values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    tenantId,
                    operatorId,
                    operatorName,
                    action,
                    blankToNull(moduleCode),
                    blankToNull(resourceType),
                    cut(resourceId, 64),
                    "SUCCESS",
                    ip,
                    userAgent,
                    null,
                    retainUntil,
                    afterJson);
        } catch (Exception e) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", Instant.now().toString());
            row.put("tenantId", tenantId);
            row.put("operatorId", operatorId);
            row.put("operatorName", operatorName);
            row.put("action", action);
            row.put("moduleCode", blankToNull(moduleCode));
            row.put("resourceType", blankToNull(resourceType));
            row.put("resourceId", cut(resourceId, 64));
            row.put("result", "SUCCESS");
            row.put("ip", ip);
            row.put("userAgent", userAgent);
            row.put("traceId", null);
            row.put("afterDigest", afterJson);
            row.put("dbError", e.getClass().getSimpleName() + ": " + cut(e.getMessage(), 200));
            boolean saved = dropped.append(row);
            log.error("服务层审计写库失败 action={} resourceId={} 已落盘={} file={}",
                    action, resourceId, saved, dropped.path(), e);
        }
    }

    /** 与 {@code AuditAspect} 同一条：先认代理头，再退回直连地址 */
    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return req.getRemoteAddr();
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private static String cut(String s, int max) {
        if (s == null || max <= 0) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
