package com.kangyang.start.service;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在住 / 床位按日快照（v4.6）。
 *
 * <p>为什么要有它：趋势的「在住曲线」此前只能靠入住/退院流水反推，与当天真实在住的差事后才用
 * `residentDrift` 对账；档案或流水一被改（软删、改归属），历史会跟着变。这里把「某天某院区的在住与床位」
 * 冻结成 {@code occupancy_snapshots} 的一行，趋势读端优先用它。</p>
 *
 * <p>两种来源，绝不混写：{@code SNAPSHOT} = 当天读真实档案/床位得到的实测值（定时任务或手动点一下）；
 * {@code BACKFILL} = 用历史流水反推补的（只能补**今天之前**、且该日还没有 SNAPSHOT 行的日期）。
 * **BACKFILL 永远不覆盖 SNAPSHOT**——一旦允许，实测就被推测值悄悄顶掉，整张表就没意义了。
 * BACKFILL 行的 `bed_*` 一律 0：床位状态没有历史，推不出来，硬填就是编数。</p>
 *
 * <p>统计口径与 {@link ReportService} 完全一致（床位与档案都归到「最近的 ORG/CAMPUS 节点」，
 * 在住 = 档案 `current_bed_id` 非空），否则快照与报表数对不上，比没有快照更糟。</p>
 */
@Service
public class OccupancySnapshotService {

    /** 「最近的 ORG/CAMPUS 节点」子查询：与报表同口径，不要另写一套 */
    private static final String CAMPUS_OF_BED = "(select o2.id from organizations o2 "
            + "where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
            + "and o2.type in ('ORG', 'CAMPUS') and bx.path like concat(o2.path, '%') "
            + "order by length(o2.path) desc limit 1)";

    private static final String UPSERT = "insert into occupancy_snapshots "
            + "(tenant_id, campus_id, snapshot_date, resident_count, bed_total, bed_idle, bed_occupied, bed_maintenance, source) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?) on duplicate key update "
            + "resident_count = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', resident_count, values(resident_count)), "
            + "bed_total = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', bed_total, values(bed_total)), "
            + "bed_idle = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', bed_idle, values(bed_idle)), "
            + "bed_occupied = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', bed_occupied, values(bed_occupied)), "
            + "bed_maintenance = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', bed_maintenance, values(bed_maintenance)), "
            + "`source` = if(`source` = 'SNAPSHOT' and values(`source`) <> 'SNAPSHOT', `source`, values(`source`))";

    private final JdbcTemplate jdbc;
    private final DataScopeService scopeService;

    public OccupancySnapshotService(JdbcTemplate jdbc, DataScopeService scopeService) {
        this.jdbc = jdbc;
        this.scopeService = scopeService;
    }

    /** 手动记录「今天」：只记调用者数据范围内的院区（院区管理员只能记本院区） */
    public Map<String, Object> recordToday() {
        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> nodes = scopedNodes(tenantId);
        if (nodes.isEmpty()) {
            throw new BizException(ErrorCode.FORBIDDEN, "你的数据范围里没有任何院区，无法记录在住快照");
        }
        return record(tenantId, nodes, LocalDate.now(), "SNAPSHOT");
    }

    /**
     * 状态正常的租户逐个、全节点记当天，返回共写了多少行。
     *
     * <p>两个入口共用这一段：23:55 的定时任务（{@code OccupancySnapshotJob}）与平台手动触发
     * （{@code POST /api/v1/platform/maintenance/snapshot-occupancy}，v5.95）。两者口径必须完全一致——
     * 手动点一下跟夜里自动记，落进 {@code occupancy_snapshots} 的行不该有差别。</p>
     */
    public Map<String, Object> recordAllTenants(LocalDate date) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id from tenants where cast(status as signed) = 1 and deleted_at is null order by id");
        int tenants = 0, written = 0;
        for (Map<String, Object> r : rows) {
            long tenantId = num(r.get("id"));
            List<Map<String, Object>> nodes = allNodes(tenantId);
            if (nodes.isEmpty()) {
                continue;
            }
            tenants++;
            written += (int) record(tenantId, nodes, date, "SNAPSHOT").getOrDefault("written", 0);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("tenants", tenants);
        out.put("written", written);
        return out;
    }

    /**
     * 历史回填：按入住/退院流水反推逐日写 BACKFILL 行。
     * 只允许 `to` **早于今天**（今天还没过完，记进去就是拿半天的数冒充全天）；只补该日还没有 SNAPSHOT 行的日期。
     */
    public Map<String, Object> backfill(String fromRaw, String toRaw) {
        LocalDate from = parseDate(fromRaw, "from");
        LocalDate to = parseDate(toRaw, "to");
        if (from == null || to == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "回填必须同时带 from 与 to（yyyy-MM-dd）");
        }
        if (from.isAfter(to)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "from 不能晚于 to");
        }
        LocalDate today = LocalDate.now();
        if (!to.isBefore(today)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "回填只能补今天之前的日期（今天及以后留给实测）：to 必须早于 " + today);
        }
        long tooMany = java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
        if (tooMany > 120) {
            throw new BizException(ErrorCode.PARAM_INVALID, "区间过长：回填最多 120 天");
        }

        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> nodes = scopedNodes(tenantId);
        if (nodes.isEmpty()) {
            throw new BizException(ErrorCode.FORBIDDEN, "你的数据范围里没有任何院区，无法回填在住快照");
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> n : nodes) {
            ids.add(num(n.get("id")));
        }

        int written = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            Map<Long, Long> derived = derivedResidents(tenantId, d, ids);
            for (Long id : ids) {
                jdbc.update(UPSERT, tenantId, id, Date.valueOf(d),
                        derived.getOrDefault(id, 0L), 0, 0, 0, 0, "BACKFILL");
                written++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("days", (int) tooMany);
        out.put("nodes", ids.size());
        out.put("written", written);
        out.put("note", "已有实测（SNAPSHOT）行的日期不会被覆盖；回填行的床位数记 0（床位状态没有历史）");
        return out;
    }

    // ---------------- 内部 ----------------

    /** 按「当前真实状态」记录某天：每院区一行，重复记录原地更新（BACKFILL 不覆盖 SNAPSHOT） */
    Map<String, Object> record(long tenantId, List<Map<String, Object>> nodes, LocalDate date, String source) {
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> n : nodes) {
            ids.add(num(n.get("id")));
        }
        Map<Long, Map<String, Long>> bedStats = bedStats(tenantId);
        Map<Long, Long> residents = residentStats(tenantId);
        int written = 0;
        for (Long id : ids) {
            Map<String, Long> b = bedStats.getOrDefault(id, Map.of());
            long total = b.getOrDefault("TOTAL", 0L);
            long idle = b.getOrDefault("IDLE", 0L);
            long occupied = b.getOrDefault("OCCUPIED", 0L);
            long maintenance = b.getOrDefault("MAINTENANCE", 0L);
            jdbc.update(UPSERT, tenantId, id, Date.valueOf(date),
                    residents.getOrDefault(id, 0L), total, idle, occupied, maintenance, source);
            written++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("source", source);
        out.put("nodes", ids.size());
        out.put("written", written);
        return out;
    }

    /** 范围内节点：与报表一致，判 `tenantWide || scope.allows(id)` */
    private List<Map<String, Object>> scopedNodes(long tenantId) {
        DataScope scope = scopeService.current();
        boolean tenantWide = scope.tenantWide() || scope.orgIds().isEmpty();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> n : allNodes(tenantId)) {
            if (tenantWide || scope.allows(num(n.get("id")))) {
                out.add(n);
            }
        }
        return out;
    }

    private List<Map<String, Object>> allNodes(long tenantId) {
        return jdbc.queryForList(
                "select c.id as id, c.name as name, c.type as type from organizations c "
                        + "where c.tenant_id = ? and c.deleted_at is null and c.type in ('ORG', 'CAMPUS') "
                        + "order by c.id", tenantId);
    }

    /** 床位按院区 + 状态统计（与 ReportService#bedStats 同一段 SQL 口径） */
    private Map<Long, Map<String, Long>> bedStats(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, t.status as status, count(*) as n from ("
                        + "select " + CAMPUS_OF_BED + " as campus_id, b.status as status "
                        + "from beds b join organizations bx on bx.tenant_id = b.tenant_id and bx.id = b.org_id "
                        + "  and bx.deleted_at is null "
                        + "where b.tenant_id = ? and b.deleted_at is null"
                        + ") t where t.campus_id is not null group by t.campus_id, t.status",
                tenantId);
        Map<Long, Map<String, Long>> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            long campus = num(r.get("campus_id"));
            long n = num(r.get("n"));
            Map<String, Long> m = out.computeIfAbsent(campus, k -> new HashMap<>());
            m.merge("TOTAL", n, Long::sum);
            m.merge(String.valueOf(r.get("status")), n, Long::sum);
        }
        return out;
    }

    /** 在住按院区统计（与 ReportService#residentStats 同口径：档案 current_bed_id 非空） */
    private Map<Long, Long> residentStats(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, count(*) as n from ("
                        + "select " + CAMPUS_OF_BED + " as campus_id "
                        + "from elderly_profiles e "
                        + "join beds b on b.tenant_id = e.tenant_id and b.id = e.current_bed_id and b.deleted_at is null "
                        + "join organizations bx on bx.tenant_id = b.tenant_id and bx.id = b.org_id and bx.deleted_at is null "
                        + "where e.tenant_id = ? and e.deleted_at is null and e.current_bed_id is not null"
                        + ") t where t.campus_id is not null group by t.campus_id",
                tenantId);
        Map<Long, Long> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(num(r.get("campus_id")), num(r.get("n")));
        }
        return out;
    }

    /** 某日末刻某院区的反推在住（ADMISSION − DISCHARGE，`operated_at < d+1 00:00`） */
    private Map<Long, Long> derivedResidents(long tenantId, LocalDate day, List<Long> campusIds) {
        LocalDateTime upper = day.plusDays(1).atStartOfDay();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, sum(t.sign) as n from ("
                        + "select " + CAMPUS_OF_BED + " as campus_id, "
                        + "case when a.type = 'ADMISSION' then 1 else -1 end as sign "
                        + "from admissions a "
                        + "join beds b on b.tenant_id = a.tenant_id and b.deleted_at is null "
                        + "  and b.id = (case when a.type = 'ADMISSION' then a.to_bed_id else a.from_bed_id end) "
                        + "join organizations bx on bx.tenant_id = b.tenant_id and bx.id = b.org_id and bx.deleted_at is null "
                        + "where a.tenant_id = ? and a.deleted_at is null and a.type in ('ADMISSION', 'DISCHARGE') "
                        + "and a.operated_at < ?"
                        + ") t where t.campus_id is not null group by t.campus_id",
                tenantId, upper);
        Map<Long, Long> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(num(r.get("campus_id")), num(r.get("n")));
        }
        return out;
    }

    private static LocalDate parseDate(String v, String field) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(v.trim());
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 必须是 yyyy-MM-dd 格式的日期");
        }
    }

    private static long num(Object o) {
        if (o == null) {
            return 0L;
        }
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
