package com.kangyang.start.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 维护任务总览（v5.93 / v5.94）：把三个定时任务的开关、周期、判据、「上次真的跑没跑」与「下次该几点跑」摆在一个只读视图里。
 *
 * <p>为什么要它：v5.89–v5.92 三个 cron 都变成了「单活 + 留痕」，可这些信息还散在 {@code application.yml}
 * 和环境变量里——想知道「今晚快照是谁记的、开没开」还得登服务器看配置文件。运维和面试演示都需要一个
 * 不用登机器就能回答的地方。</p>
 *
 * <p><b>数据来源只有两处</b>：启动时读到的配置（开关、cron）+ {@code audit_logs} 里该任务的最近一条痕。
 * 这里不缓存、不落库、不猜「上次执行时间」——痕没有就是没有（{@code lastRun=null}），不拿「任务本该几点跑」倒推。</p>
 *
 * <p>v5.94 补两个派生字段，仍守着同一条纪律：</p>
 * <ul>
 *   <li>{@code nextExpected}：由 cron 算出「下次预计触发」，与 {@code lastRun} <b>分开两个字段</b>——
 *       预计是预测、痕迹是事实，混进一个字段就等于允许用预测冒充事实。</li>
 *   <li>{@code stale}：只在「该有痕」的任务上判（{@code every-run}），且必须真有痕才判；无痕回 {@code null}
 *       （可能刚部署、还没到点），{@code on-change} 任务恒 {@code null}（没改动本来就没痕）。
 *       阈值放宽到 <b>两个周期</b>：错过一轮刚过点就红是误报，连续错过两轮才值得人来看。</li>
 * </ul>
 *
 * <p>v5.97 让「上次跑了什么」对准人真正关心的那次：v5.95 给三个任务都补了平台手动入口，可总览只查 cron 痕，运维刚按完按钮、回到总览，看到的仍是昨晚 cron 那条（或 null）——手动那一趟等于白跑。<b>最近一次改为「cron 痕与手动痕里取最新一条」</b>，并标 {@code trigger}（{@code cron} / {@code manual}）说明这次是谁触发的；另一条相关口径跟着改：{@code stale}（该跑而没跑）也按这条最新痕判——人手动补跑过就算跑过，不算「该跑没跑」。</p>

 * <p>v5.99 补 {@code staleHours}：{@code stale} 只说「该跑没跑」，可看到红点的人不知道是晚了 3 小时还是三天。
 * 补一个「距上次痕几小时」（一位小数），<b>只在 {@code stale=true} 时给值</b>——{@code false} 回 0 会被读成「刚好赶上」，
 * {@code null} 回 -1 会被当成一个真数值用，两种都等于把「不知道」写成「知道」。</p>
 *
 * <p>v6.0 把三行先收成一句：补顶层 {@code summary}——{@code jobs} / {@code enabled} / {@code staleCount} /
 * {@code unknownCount} / {@code oldestRunAt}。{@code staleCount=0} 不等于「都正常」：{@code unknownCount}
 * 是「说不清」的项数（{@code on-change} 或没有痕），必须单列——把「不知道」并进「正常」，正是这套口径一直在防的事。</p>
 *
 * <p>只读：不写库、不挂 {@code @Audit}（同 v5.6 台账的理由——这一屏会被反复刷新，写审计等于自己制造噪声）。</p>
 */
@Service
public class MaintenanceJobOverviewService {

    /** 三个任务的痕动作名，与各自 job 里的常量保持一致（这里手写一遍是有意的：改常量名时这里会编译不过，改字符串不会）。 */
    private static final String ACTION_SUBS = "platform.maintenance.autoSweepSubscriptions";
    private static final String ACTION_OCC = "platform.maintenance.autoOccupancySnapshot";
    private static final String ACTION_PURGE = "platform.maintenance.autoPurgeReadDay";

    /** 同一任务的手动入口痕（三个任务都有，v3.3 / v5.89 / v5.95）；「最近一次」在 cron 痕与手动痕里取最新。 */
    private static final String MANUAL_SUBS = "platform.maintenance.sweep";
    private static final String MANUAL_OCC = "platform.maintenance.snapshotOccupancy";
    private static final String MANUAL_PURGE = "platform.maintenance.purgeReadDay";

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** stale 的宽限＝两个周期：hour → 2 小时，day → 48 小时。 */
    private static final Duration GRACE_HOUR = Duration.ofHours(2);
    private static final Duration GRACE_DAY = Duration.ofHours(48);

    private static final String SQL_LATEST_RUN = """
            select created_at, resource_id, result, after_digest, action
            from audit_logs
            where action in (?, ?)
            order by id desc
            limit 1
            """;

    private final JdbcTemplate jdbc;
    private final boolean subsEnabled;
    private final String subsCron;
    private final boolean occEnabled;
    private final String occCron;
    private final boolean purgeEnabled;
    private final String purgeCron;
    private final int retainDays;

    public MaintenanceJobOverviewService(
            JdbcTemplate jdbc,
            @Value("${kangyang.subscription.sweep-enabled:true}") boolean subsEnabled,
            @Value("${kangyang.subscription.sweep-cron:0 5 * * * *}") String subsCron,
            @Value("${kangyang.report.occupancy-enabled:true}") boolean occEnabled,
            @Value("${kangyang.report.occupancy-cron:0 55 23 * * *}") String occCron,
            @Value("${kangyang.audit.read-day-purge-enabled:true}") boolean purgeEnabled,
            @Value("${kangyang.audit.read-day-purge-cron:0 10 3 * * *}") String purgeCron,
            @Value("${kangyang.audit.read-day-retain-days:30}") int retainDays) {
        this.jdbc = jdbc;
        this.subsEnabled = subsEnabled;
        this.subsCron = subsCron;
        this.occEnabled = occEnabled;
        this.occCron = occCron;
        this.purgeEnabled = purgeEnabled;
        this.purgeCron = purgeCron;
        this.retainDays = retainDays;
    }

    /** 三个任务的只读快照 + 一句汇总头：{@code jobs} 顺序固定（订阅清扫 → 在住快照 → 标记清扫），前端照这个顺序排；{@code summary} 见 {@link #summarize}。 */
    public Map<String, Object> overview() {
        // 「现在」取库时间：两实例主机时钟可能差几分钟，而这个判断要和痕里的 created_at 用同一把尺子。
        LocalDateTime dbNow = dbNow();
        List<Map<String, Object>> jobs = new ArrayList<>(3);
        jobs.add(job("subscription-sweep", "订阅到期清扫", "hour", subsEnabled, subsCron,
                ACTION_SUBS, MANUAL_SUBS, "on-change", "只在有改动时留痕", null, dbNow));
        jobs.add(job("occupancy-snapshot", "在住快照", "day", occEnabled, occCron,
                ACTION_OCC, MANUAL_OCC, "every-run", "每轮留痕（快照要连续）", null, dbNow));
        jobs.add(job("audit-read-day-purge", "读路径标记清扫", "day", purgeEnabled, purgeCron,
                ACTION_PURGE, MANUAL_PURGE, "every-run", "每轮留痕，默认留 " + retainDays + " 天标记", retainDays, dbNow));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobs", jobs);
        out.put("summary", summarize(jobs));
        return out;
    }

    /**
     * 三行的汇总头（v6.0）：{@code jobs} / {@code enabled} / {@code staleCount} / {@code unknownCount} / {@code oldestRunAt}。
     *
     * <p>两个计数分开：{@code staleCount} 只数 {@code stale=true}，{@code unknownCount} 数 {@code stale=null}
     * （{@code on-change} 或没有痕，<b>本来就不该判</b>）。所以 {@code staleCount=0} 不等于「都正常」——
     * 把「不知道」并进「正常」，正是 v5.94 定 {@code stale} 三态时一直在防的事，这里不能在汇总层再犯一遍。</p>
     *
     * <p>{@code oldestRunAt} 取三行 {@code at} 里最早那个：同格式定长字符串（{@code yyyy-MM-dd HH:mm:ss}），
     * 字典序即时间序，不必再解析成时间；三行都没痕时回 {@code null}。</p>
     */
    private Map<String, Object> summarize(List<Map<String, Object>> jobs) {
        int enabled = 0;
        int staleCount = 0;
        int unknownCount = 0;
        String oldestRunAt = null;
        for (Map<String, Object> j : jobs) {
            if (Boolean.TRUE.equals(j.get("enabled"))) {
                enabled++;
            }
            Object st = j.get("stale");
            if (Boolean.TRUE.equals(st)) {
                staleCount++;
            } else if (st == null) {
                unknownCount++;
            }
            Object lrObj = j.get("lastRun");
            if (lrObj instanceof Map<?, ?> lr) {
                Object atObj = lr.get("at");
                if (atObj instanceof String at && (oldestRunAt == null || at.compareTo(oldestRunAt) < 0)) {
                    oldestRunAt = at;
                }
            }
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("jobs", jobs.size());
        sum.put("enabled", enabled);
        sum.put("staleCount", staleCount);
        sum.put("unknownCount", unknownCount);
        sum.put("oldestRunAt", oldestRunAt);
        return sum;
    }

    private Map<String, Object> job(String code, String name, String period, boolean enabled, String cron,
                                    String traceAction, String manualAction, String traceMode, String note,
                                    Integer retainDaysParam, LocalDateTime dbNow) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("enabled", enabled);
        m.put("cron", cron);
        m.put("period", period);
        m.put("traceAction", traceAction);
        m.put("manualAction", manualAction);
        m.put("traceMode", traceMode);
        m.put("note", note);
        if (retainDaysParam != null) {
            m.put("retainDays", retainDaysParam);
        }

        List<Map<String, Object>> rows = jdbc.queryForList(SQL_LATEST_RUN, traceAction, manualAction);
        LocalDateTime lastAt = null;
        Map<String, Object> lastRun = null;
        if (!rows.isEmpty()) {
            Map<String, Object> r = rows.get(0);
            lastAt = toLocalDateTime(r.get("created_at"));
            lastRun = new LinkedHashMap<>();
            lastRun.put("at", lastAt == null ? null : lastAt.format(FMT));
            // 触发方式由这条痕的 action 判定：auto* 是 cron 写的，其余是该任务的手动入口
            lastRun.put("trigger", traceAction.equals(r.get("action")) ? "cron" : "manual");
            // 手动入口的痕不打实例号（resource_id 为 null），如实回 null，不编一个
            lastRun.put("instance", r.get("resource_id"));
            lastRun.put("result", r.get("result"));
            lastRun.put("detail", r.get("after_digest"));
        }
        m.put("lastRun", lastRun);
        m.put("nextExpected", nextExpected(cron, dbNow));
        Boolean staleVal = stale(period, traceMode, lastAt, dbNow);
        m.put("stale", staleVal);
        m.put("staleHours", staleHours(lastAt, dbNow, staleVal));
        return m;
    }

    /**
     * 下次预计触发（按当前生效的 cron 算）。
     *
     * <p>算不出来（cron 写错、为空、已无后续触发）就回 {@code null}，<b>不让整屏 500</b>：
     * 一个任务把 cron 配错了，运维更需要看到其余两项和这一项的 {@code cron} 原文，而不是一个报错页。</p>
     */
    private String nextExpected(String cron, LocalDateTime dbNow) {
        if (cron == null || cron.isBlank() || dbNow == null) {
            return null;
        }
        try {
            CronExpression expr = CronExpression.parse(cron.trim());
            ZonedDateTime next = expr.next(dbNow.atZone(ZoneId.systemDefault()));
            return next == null ? null : next.toLocalDateTime().format(FMT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 是否「该跑而没跑」。
     *
     * <p>三种情况都不判：{@code on-change} 任务（没改动本来就没痕）、无痕的任务（可能刚部署还没到点）、
     * 以及痕还在两个周期以内。判只有一种：<b>痕在，但已经旧过两个周期</b>。</p>
     */
    private Boolean stale(String period, String traceMode, LocalDateTime lastAt, LocalDateTime dbNow) {
        if (!"every-run".equals(traceMode) || lastAt == null || dbNow == null) {
            return null;
        }
        Duration grace = "hour".equals(period) ? GRACE_HOUR : GRACE_DAY;
        return Duration.between(lastAt, dbNow).compareTo(grace) > 0;
    }

    /**
     * 「晚了几个小时」：只在 {@code stale=true} 时有值，且用与判定同一对 {@code lastAt} / {@code dbNow} 重算——
     * 不另取一次 {@code now()}，否则会出现「stale 说该跑了，算出来的小时数却小于阈值」这种自相矛盾的输出。
     *
     * <p>保留一位小数：分钟级抖动没人关心，但「48.6」和「96.2」的差别能告诉运维是刚错过一轮、还是欠了三趟。</p>
     */
    private Double staleHours(LocalDateTime lastAt, LocalDateTime dbNow, Boolean staleVal) {
        if (!Boolean.TRUE.equals(staleVal) || lastAt == null || dbNow == null) {
            return null;
        }
        long minutes = Duration.between(lastAt, dbNow).toMinutes();
        return Math.round(minutes / 6.0) / 10.0;
    }

    private LocalDateTime dbNow() {
        Timestamp ts = jdbc.queryForObject("select now()", Timestamp.class);
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static LocalDateTime toLocalDateTime(Object o) {
        if (o instanceof Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (o instanceof LocalDateTime ldt) {
            return ldt;
        }
        return null;
    }
}
