package com.kangyang.start.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计到期只读台账（v5.98）：把 {@code audit_logs} 的「保留到什么时候、每年有多少行会到期、现在已经过期多少、
 * 表占多大」摆成一屏，<b>只统计、不删一行</b>。
 *
 * <p>为什么只读：每条审计都带 {@code retain_until = created_at + 6 年}（AGENTS 规则 116），可到期之后怎么处置
 * 一直没人定——删真审计是「会不可挽回」的动作，必须单独立规矩并经用户批准。在那之前，先把事实摆出来：
 * 哪一年开始有行到期、每次会掉多少、现在是否已经有过期未处理的行。没有这一屏，讨论「要不要清理」只能靠猜。</p>
 *
 * <p>数据全部来自库本身（{@code audit_logs} 与 {@code information_schema}），不读文件、不缓存、不落库；
 * 端点也不挂 {@code @Audit}——这一屏会被反复刷新，写审计等于自己制造噪声（同 v5.6 台账、v5.93 总览）。</p>
 */
@Service
public class AuditRetentionService {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 一次聚合拿到总量、已过期、30 天内到期、最早/最晚到期日与最早一条痕的时间。
     *
     * <p>布尔求和写成 {@code sum(case when ... then 1 else 0 end)}：MySQL 的 {@code sum(cond)} 依赖隐式转换，
     * 换个库或严格模式就容易变成一个看不懂的报错。</p>
     */
    private static final String SQL_TOTALS = """
            select count(*) as total,
                   sum(case when retain_until < curdate() then 1 else 0 end) as expired,
                   sum(case when retain_until >= curdate()
                             and retain_until <= date_add(curdate(), interval 30 day) then 1 else 0 end) as exp30,
                   min(retain_until) as firstDay,
                   max(retain_until) as lastDay,
                   min(created_at) as oldestAt,
                   curdate() as today
            from audit_logs
            """;

    private static final String SQL_BY_YEAR = """
            select year(retain_until) as y, count(*) as c
            from audit_logs
            group by year(retain_until)
            order by y
            """;

    private static final String SQL_TABLE_BYTES = """
            select ifnull(data_length, 0) + ifnull(index_length, 0) as bytes
            from information_schema.tables
            where table_schema = database() and table_name = 'audit_logs'
            """;

    private static final String SQL_TOTAL_ROWS = "select count(*) from audit_logs";

    /** 到期行总数与最早到期日（预演口径：{@code retain_until < 今天}）。 */
    private static final String SQL_EXPIRED_TOTAL = """
            select count(*) as c, min(retain_until) as oldest, curdate() as today
            from audit_logs
            where retain_until < curdate()
            """;

    /** 一批的边界：按 id 升序取前 N 条的 id，不搬任何数据。 */
    private static final String SQL_EXPIRED_BATCH = """
            select count(*) as c, ifnull(min(id), 0) as idFrom, ifnull(max(id), 0) as idTo
            from (select id from audit_logs where retain_until < curdate() order by id limit %d) t
            """;

    /** 这一批由哪些动作构成：判断「哪些动作最占到期空间」。 */
    private static final String SQL_EXPIRED_BY_ACTION = """
            select action, count(*) as c
            from (select action from audit_logs where retain_until < curdate() order by id limit %d) t
            group by action
            order by c desc, action
            limit 10
            """;

    private final JdbcTemplate jdbc;
    private final int retainYears;

    public AuditRetentionService(JdbcTemplate jdbc,
                                 @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.jdbc = jdbc;
        this.retainYears = retainYears;
    }

    public Map<String, Object> report() {
        Map<String, Object> totals = jdbc.queryForMap(SQL_TOTALS);
        List<Map<String, Object>> years = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(SQL_BY_YEAR)) {
            Map<String, Object> y = new LinkedHashMap<>();
            y.put("year", r.get("y"));
            y.put("rows", r.get("c"));
            years.add(y);
        }
        long tableBytes = tableBytes();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("today", todayOf(totals));
        m.put("retainYears", retainYears);
        m.put("total", longOf(totals.get("total")));
        m.put("expired", longOf(totals.get("expired")));
        m.put("expiringIn30Days", longOf(totals.get("exp30")));
        m.put("firstRetainUntil", dateOf(totals.get("firstDay")));
        m.put("lastRetainUntil", dateOf(totals.get("lastDay")));
        m.put("oldestTraceAt", timeOf(totals.get("oldestAt")));
        m.put("byYear", years);
        m.put("tableBytes", tableBytes);
        // 口径写进响应：这一屏只统计，不带任何删除入口
        m.put("deletionPolicy", "只读统计；到期删除须单独立规矩并经用户批准（AGENTS 规则 116）");
        return m;
    }

    /**
     * 到期处置的「批次预演」（v6.4）：只算这一批会有多少行、ID 从哪到哪、由哪些动作构成、粗估多大，
     * <b>不写文件、不删一行</b>。
     *
     * <p>为什么先做预演而不是直接做删除：删真审计是「会不可挽回」的动作（AGENTS 规则 116），规矩还没立；
     * 而「规矩」要能落地，第一步必须是「能看清这一批的边界」——不知道会删掉哪 5,000 行、它们都是什么动作，
     * 任何批准都是盲批。所以这版把边界算出来，删除入口继续不存在。</p>
     *
     * <p>三条口径写在响应里（{@code guards}），其中最容易做错的是「批」：**一次只算一批**，
     * 下一批重新调这个端点再算，不在同一件事里连着删——连删等于把「每批都可核对」变成「一删到底」。</p>
     *
     * <p>不挂 {@code @Audit}：同台账，会被反复调（含运维边看边调 maxRows）。</p>
     */
    public Map<String, Object> purgePlan(int maxRows) {
        Map<String, Object> tot = jdbc.queryForMap(SQL_EXPIRED_TOTAL);
        long eligible = longOf(tot.get("c"));
        String oldest = dateOf(tot.get("oldest"));

        Map<String, Object> batch = jdbc.queryForMap(String.format(SQL_EXPIRED_BATCH, maxRows));
        long batchRows = longOf(batch.get("c"));
        long idFrom = longOf(batch.get("idFrom"));
        long idTo = longOf(batch.get("idTo"));

        List<Map<String, Object>> byAction = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(String.format(SQL_EXPIRED_BY_ACTION, maxRows))) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("action", r.get("action"));
            a.put("rows", longOf(r.get("c")));
            byAction.add(a);
        }

        // 粗估占用：按「表均字节 × 本批行数」算，不是精确值——只用来判断「这一批值不值得单独归档」
        long total = 0L;
        try {
            Long c = jdbc.queryForObject(SQL_TOTAL_ROWS, Long.class);
            total = c == null ? 0L : c;
        } catch (RuntimeException e) {
            total = 0L;
        }
        long tableBytes = tableBytes();
        long estBytes = total > 0 ? Math.round((double) tableBytes * batchRows / total) : 0L;

        List<String> guards = List.of(
                "只取 retain_until < 今天 的行；今天及以后到期的一律不动",
                "一次只算一批（maxRows 默认 5000、上限 50000）；下一批重新预演再算，不在同一件事里连删",
                "先归档成文件并校验通过（行数相等、每条 id 都落在归档里）才允许删；归档失败就不删；"
                        + "idFrom／idTo 只是这一批的外包区间（中间夹着未到期或不在本批的行），删除只许按本批 id 清单逐条，禁止按区间（between）删",
                "删除须平台 token + 显式批次号确认；接口不接受「删除全部」这类无边界请求",
                "删除动作本身写 platform.audit.purge 痕，带批次号、ID 区间与行数——删了证据也要留下「谁删的」");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("today", todayOf(tot));
        m.put("maxRows", maxRows);
        m.put("eligibleRows", eligible);
        m.put("batchRows", batchRows);
        m.put("idFrom", batchRows > 0 ? idFrom : null);
        m.put("idTo", batchRows > 0 ? idTo : null);
        m.put("oldestExpiredRetainUntil", oldest);
        m.put("byAction", byAction);
        m.put("estBytes", estBytes);
        m.put("executable", false);
        m.put("guards", guards);
        m.put("note", "本端点只预演：不写文件、不删一行（v6.4）");
        m.put("deletionPolicy", "到期删除须先立规矩并单独批准；本版只到预演（AGENTS 规则 116 / 132）");
        return m;
    }

    /** 表占用字节（`data_length + index_length`）；取不到回 0，不让整屏 500——大小只是参考，不是判据。 */
    private long tableBytes() {
        try {
            Number b = jdbc.queryForObject(SQL_TABLE_BYTES, Number.class);
            return b == null ? 0L : b.longValue();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /**
     * 「今天」取库的 {@code curdate()}，不取 JVM 的 {@code LocalDate.now()}（v7.17）：
     * 「已过期多少行」是 SQL 用 {@code curdate()} 算的，回显若用应用时钟，两边跨日或多实例时区不同就会出现
     * 「today 写 12-30、过期数是按 12-29 算的」。查不到时退回 JVM 日期，不让整屏 500。
     */
    private static String todayOf(Map<String, Object> row) {
        String db = row == null ? null : dateOf(row.get("today"));
        return db != null ? db : LocalDate.now().toString();
    }

    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static String dateOf(Object o) {
        if (o instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (o instanceof LocalDate d) {
            return d.toString();
        }
        return null;
    }

    private static String timeOf(Object o) {
        if (o instanceof Timestamp ts) {
            LocalDateTime t = ts.toLocalDateTime();
            return t.format(FMT);
        }
        if (o instanceof LocalDateTime t) {
            return t.format(FMT);
        }
        return null;
    }
}
