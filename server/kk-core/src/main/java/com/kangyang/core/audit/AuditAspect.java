package com.kangyang.core.audit;

import com.kangyang.core.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 审计切面：方法成功记 SUCCESS、抛异常记 ERROR（异常照旧往外抛，不改业务行为）。
 *
 * <p>写库失败（v5.71 起）：<b>先落盘再打日志</b>——这条记录追加进 {@link DroppedAuditStore} 的 JSON Lines，
 * 平台侧 {@code GET /api/v1/platform/audit-dropped} 能看到条数与原文。审计的价值是「事后能查」，
 * 而写库失败偏偏发生在最需要审计的时刻（库被锁、DDL 在跑、连接断了），只打日志等于随日志轮转一起丢掉。</p>
 */
@Aspect
@Component
public class AuditAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditAspect.class);

    private final JdbcTemplate jdbc;
    private final DroppedAuditStore dropped;
    private final int retainYears;

    /**
     * SpEL 表达式缓存（v5.96）：注解里的表达式是编译期常量，同一个 {@link Expression} 可以反复求值。
     * 解析一次、缓存住，免得每次请求都重编译——审计埋点遍布 109 个端点，解析开销要省。
     */
    private static final SpelExpressionParser SPEL = new SpelExpressionParser();
    private final Map<String, Expression> exprCache = new ConcurrentHashMap<>();

    /** 摘要序列化后的长度上限：超过就整个丢弃（宁可空着，也不往 6 年不改的审计里塞长文）。 */
    private static final int DIGEST_MAX_CHARS = 800;

    public AuditAspect(JdbcTemplate jdbc, DroppedAuditStore dropped,
                       @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.jdbc = jdbc;
        this.dropped = dropped;
        this.retainYears = retainYears;
    }

    @Around("@annotation(audit)")
    public Object around(ProceedingJoinPoint pjp, Audit audit) throws Throwable {
        String result = "SUCCESS";
        Object ret = null;
        try {
            ret = pjp.proceed();
            return ret;
        } catch (Throwable t) {
            result = "ERROR";
            throw t;
        } finally {
            // 摘要只在成功时有意义：失败时没有返回值，注入一个「失败时也有的摘要」等于给 ERROR 行编故事
            write(pjp, audit, result, ret);
        }
    }

    private void write(ProceedingJoinPoint pjp, Audit audit, String result, Object ret) {
        if ("ERROR".equals(result) && audit.skipOnError()) {
            // 登录失败（含 429）是攻击者可无限制造的输入：失败不落库，留痕交给「锁定事件」（v5.7）
            return;
        }
        if ("SUCCESS".equals(result) && audit.dedupeDaily()) {
            // 读路径按「账号 + 动作 + 天」去重（v5.88）：今天这个账号已经记过这个读动作就整条跳过。
            // 只对 SUCCESS 生效——失败要一次不落地记下来，读失败往往是权限或数据问题的线索。
            Long tid = TenantContext.currentTenantIdOrNull();
            long uid = TenantContext.currentUserIdOrZero();
            if (!markDailyOnce(tid == null ? 0L : tid, uid, audit.action())) {
                return;
            }
        }
        // 先把字段都算出来：写库失败时同一份值要落到 JSON 里，不能到了 catch 才知道缺哪个
        HttpServletRequest req = currentRequest();
        Long tenantId = TenantContext.currentTenantIdOrNull();
        long operatorId = TenantContext.currentUserIdOrZero();
        String opName = operatorName();
        String resourceId = resourceIdOf(pjp, audit);
        String ip = req == null ? null : clientIp(req);
        String userAgent = req == null ? null : truncate(req.getHeader("User-Agent"), 255);
        String traceId = TenantContext.currentTraceId();
        String afterJson = "SUCCESS".equals(result) ? digestOf(audit, ret) : null;
        try {
            jdbc.update("""
                    insert into audit_logs
                      (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                       result, ip, user_agent, trace_id, retain_until, after_digest)
                    values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    tenantId == null ? 0L : tenantId,
                    operatorId,
                    opName,
                    audit.action(),
                    blankToNull(audit.module()),
                    blankToNull(audit.resourceType()),
                    resourceId,
                    result,
                    ip,
                    userAgent,
                    traceId,
                    LocalDate.now().plusYears(retainYears),
                    afterJson);
        } catch (Exception e) {
            // 落盘兜底：字段与表里那套同名，补回库时不用再猜语义（v5.71）
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", Instant.now().toString());
            row.put("tenantId", tenantId == null ? 0L : tenantId);
            row.put("operatorId", operatorId);
            row.put("operatorName", opName);
            row.put("action", audit.action());
            row.put("moduleCode", blankToNull(audit.module()));
            row.put("resourceType", blankToNull(audit.resourceType()));
            row.put("resourceId", resourceId);
            row.put("result", result);
            row.put("ip", ip);
            row.put("userAgent", userAgent);
            row.put("traceId", traceId);
            row.put("afterDigest", afterJson);
            row.put("dbError", e.getClass().getSimpleName() + ": " + truncate(e.getMessage(), 200));
            boolean saved = dropped.append(row);
            log.error("审计写库失败 action={} result={} 已落盘={} file={}",
                    audit.action(), result, saved, dropped.path(), e);
        }
    }

    /**
     * 摘要求值（v5.96）：{@link Audit#after()} 为空、返回值为空、表达式求不出、类型不认识、序列化后超长，
     * 一律返回 {@code null}（这一行照样写，只是没有摘要）。
     *
     * <p><b>任何异常都吞掉</b>：审计只是留痕，不能因为它把一件已经成功的业务反过来打成 500。
     * 求值失败打 warn 日志（带 action 与表达式原文），排查时有据可查。</p>
     *
     * <p>为什么只认 {@link Map} 和 record：摘要的形状要可预期（一个扁平的键值对象），落进 {@code after_digest}
     * 才能被查询侧当 JSON 读。放任意 POJO 进来，等于把「哪天给字段加个懒加载 getter」变成一次审计写入失败。</p>
     */
    private String digestOf(Audit audit, Object ret) {
        String expr = audit.after();
        if (expr == null || expr.isBlank() || ret == null) {
            return null;
        }
        try {
            Expression e = exprCache.computeIfAbsent(expr, SPEL::parseExpression);
            StandardEvaluationContext ctx = new StandardEvaluationContext();
            ctx.setVariable("result", ret);
            Map<String, Object> flat = flatten(e.getValue(ctx));
            if (flat == null || flat.isEmpty()) {
                return null;
            }
            String json = SystemAuditWriter.toJson(flat);
            if (json.length() > DIGEST_MAX_CHARS) {
                log.warn("审计摘要超长已丢弃 action={} chars={}", audit.action(), json.length());
                return null;
            }
            return json;
        } catch (Exception ex) {
            log.warn("审计摘要求值失败 action={} expr={} : {}", audit.action(), expr, ex.toString());
            return null;
        }
    }

    /**
     * 把摘要值摊平成 {@link SystemAuditWriter#toJson(Map)} 认的形状：值只留数字、字符串、null。
     *
     * <p>日期时间单独接住（{@link java.time.temporal.Temporal} 与 {@link java.util.Date} 统一转 ISO 字符串）：
     * 维护动作的摘要里「保留到哪一天、删到哪一天」就是它，跳过这一天等于摘要缺一半。
     * 布尔与嵌套对象仍不留——{@code toJson} 会把它们变成 {@code "true"} / {@code "{a=1}"} 这类
     * 「看着像值其实没法用」的字符串，那比空着更误导。</p>
     */
    private static Map<String, Object> flatten(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> en : m.entrySet()) {
                if (en.getKey() == null) {
                    continue;
                }
                putIfUsable(out, String.valueOf(en.getKey()), en.getValue());
            }
            return out;
        }
        if (v != null && v.getClass().isRecord()) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (RecordComponent rc : v.getClass().getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(v);
                    putIfUsable(out, rc.getName(), val);
                } catch (ReflectiveOperationException ignored) {
                    // 单个组件取不到就跳过，不影响其它字段
                }
            }
            return out;
        }
        return null;
    }

    private static void putIfUsable(Map<String, Object> out, String key, Object val) {
        if (val == null) {
            out.put(key, null);
        } else if (val instanceof Number) {
            out.put(key, val);
        } else if (val instanceof Boolean) {
            out.put(key, val);
        } else if (val instanceof CharSequence) {
            out.put(key, val.toString());
        } else if (val instanceof java.time.temporal.Temporal t) {
            out.put(key, t.toString());
        } else if (val instanceof java.util.Date d) {
            out.put(key, d.toInstant().toString());
        }
    }

    /**
     * 读路径去重：靠 {@code audit_read_day} 的唯一键 (租户, 账号, 动作, 天) + {@code INSERT IGNORE}。
     *
     * <p>返回 {@code true} = 今天第一次（affectedRows = 1），该写审计；{@code false} = 已经记过，跳过。
     * <b>插入失败也返回 true</b>：去重表写不进去（库被锁、DDL 在跑）时宁可多写一条审计，也不能因为
     * 「去重表坏了」把审计整个吞掉——审计的价值是「事后能查」，多一条不影响查，少一条就查不到。</p>
     */
    private boolean markDailyOnce(long tenantId, long operatorId, String action) {
        try {
            int n = jdbc.update("""
                    insert ignore into audit_read_day (tenant_id, operator_id, action, day)
                    values (?,?,?,?)
                    """, tenantId, operatorId, action, LocalDate.now());
            return n == 1;
        } catch (Exception e) {
            log.warn("读路径去重表写入失败，本条审计照常落库 action={} : {}", action, e.toString());
            return true;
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
