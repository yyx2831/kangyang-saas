package com.kangyang.core.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统任务的审计写入（v5.90）——给「没有登录账号的那条路径」留痕。
 *
 * <p>切面 {@link AuditAspect} 靠 {@code @Audit} 注解工作，而定时任务没有请求上下文、没有 {@code @Audit}，
 * 于是 cron 触发的事（清扫、回填、到期落状态）在 {@code audit_logs} 里<b>一行都没有</b>，只有 stdout 的
 * log——换台机器、过一周，就再没人能回答「昨晚 03:10 那个任务到底跑没跑、删了几行」。这里补的就是这一行。</p>
 *
 * <p>口径（故意写死、不接受调用方传）：{@code tenant_id = 0}、{@code operator_id = 0}、
 * {@code operator_name = "system-job"}、{@code user_agent = "cron"}、{@code ip = null}。
 * 「0」与切面里未登录时的取值一致，查询侧不用再引入新语义；{@code operator_name} 负责让人一眼认出这不是人干的。
 * <b>不要</b>拿某个真实账号的 id 冒名顶替</p>——系统任务写成人，出事时翻审计会先怀疑那个人。</p>
 *
 * <p>写库失败沿用切面的兜底：落 {@link DroppedAuditStore} 的 JSON Lines（字段同名，回灌脚本不用猜语义）。</p>
 */
@Component
public class SystemAuditWriter {

    private static final Logger log = LoggerFactory.getLogger(SystemAuditWriter.class);

    /** 系统任务的账号标识：与「未登录」共用 0，不新造语义。 */
    public static final long SYSTEM_OPERATOR_ID = 0L;
    /** 系统任务的账号名：审计页「操作人」列上唯一能认出来的标记。 */
    public static final String SYSTEM_OPERATOR_NAME = "system-job";

    private final JdbcTemplate jdbc;
    private final DroppedAuditStore dropped;
    private final int retainYears;

    public SystemAuditWriter(JdbcTemplate jdbc, DroppedAuditStore dropped,
                             @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.jdbc = jdbc;
        this.dropped = dropped;
        // 与切面同一把尺：保留年限配 0 或负数会让 retain_until 落在今天之前，等于写一条「已过期」的审计
        this.retainYears = Math.max(1, retainYears);
    }

    /**
     * 记一条系统任务审计。**不抛出**：任务本身的成败由调用方处理，留痕失败只降级为落盘 + error 日志。
     *
     * @param action       动作名，统一 {@code platform.maintenance.*} 前缀
     * @param moduleCode   模块，平台侧任务写 {@code platform}
     * @param resourceType 被操作的对象类型（如 {@code audit_read_day}）
     * @param resourceId   对象标识；定时任务这里放**实例名**，一眼看出「哪个实例跑的」
     * @param result       {@code SUCCESS} / {@code ERROR}
     * @param afterDigest  结果摘要（行数、保留天数、边界日期等），落 {@code after_digest}
     */
    public void write(String action, String moduleCode, String resourceType, String resourceId,
                      String result, Map<String, Object> afterDigest) {
        LocalDate retainUntil = LocalDate.now().plusYears(retainYears);
        String afterJson = toJson(afterDigest);
        try {
            jdbc.update("""
                    insert into audit_logs
                      (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                       result, ip, user_agent, trace_id, retain_until, after_digest)
                    values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    0L,
                    SYSTEM_OPERATOR_ID,
                    SYSTEM_OPERATOR_NAME,
                    action,
                    moduleCode,
                    resourceType,
                    resourceId,
                    result,
                    null,
                    "cron",
                    null,
                    retainUntil,
                    afterJson);
        } catch (Exception e) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", Instant.now().toString());
            row.put("tenantId", 0L);
            row.put("operatorId", SYSTEM_OPERATOR_ID);
            row.put("operatorName", SYSTEM_OPERATOR_NAME);
            row.put("action", action);
            row.put("moduleCode", moduleCode);
            row.put("resourceType", resourceType);
            row.put("resourceId", resourceId);
            row.put("result", result);
            row.put("ip", null);
            row.put("userAgent", "cron");
            row.put("traceId", null);
            row.put("afterDigest", afterJson);
            row.put("dbError", e.getClass().getSimpleName() + ": " + cut(e.getMessage(), 200));
            boolean saved = dropped.append(row);
            log.error("系统任务审计写库失败 action={} result={} 已落盘={} file={}",
                    action, result, saved, dropped.path(), e);
        }
    }

    /**
     * 「今天这个动作已经成功记过一次了吗」——给定时任务做周期去重用（v5.91）。
     *
     * <p>判据取 {@code created_at >= curdate()}（库的日期，不用应用时钟）：同一天里已有 SUCCESS 痕，
     * 说明这一轮已经有人（哪个实例都算）跑过了。查不出来时返回 {@code false}——宁可多跑一次幂等任务，
     * 也不能因为一次查询失败就把整天的任务跳过去。</p>
     */
    public boolean recordedToday(String action) {
        try {
            Integer n = jdbc.queryForObject("""
                    select count(*) from audit_logs
                    where action = ? and result = 'SUCCESS' and created_at >= curdate()
                    """, Integer.class, action);
            return n != null && n > 0;
        } catch (Exception e) {
            log.warn("查「今天已记过」失败，按未记过处理 action={} : {}", action, e.toString());
            return false;
        }
    }

    /**
     * 极简 JSON：只接受 {@link Number} / {@link String} / {@link Boolean} / {@code null}。
     *
     * <p>不为一行摘要引入序列化器——项目里曾经因为把一个通用序列化器搬进 core 引发过循环依赖与
     * 「非预期字段外泄」，这种固定形状的小对象手拼更可控。字符串只做最小转义（反斜杠、引号、换行、回车、制表）。</p>
     */
    static String toJson(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder(64).append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : values.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(escape(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v == null) {
                sb.append("null");
            } else if (v instanceof Number) {
                sb.append(v);
            } else if (v instanceof Boolean b) {
                sb.append(b);
            } else {
                sb.append('"').append(escape(String.valueOf(v))).append('"');
            }
        }
        return sb.append('}').toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
