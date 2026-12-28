package com.kangyang.start.service;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 院区报表（v3.5 起）。只读聚合，不写库。
 *
 * <p>口径：**一切按数据范围**。整租户（ALL）看所有院区；院区管理员只看本院区。
 * 床位/任务都先归到最近的 ORG/CAMPUS 节点再分组（与 {@link CampusResolver} 同一口径），
 * 所以床位挂楼层、任务挂院区都能算到正确的院区里。</p>
 *
 * <p>无院区归属的数据（`care_tasks.org_id` 为空 = 租户公共池）不进任何院区行，
 * 单独用 `taskUnassigned` 报出来，总数能被核对，不会凭空少一块。</p>
 *
 * <p>v3.6 加**时间维度**，但只加在能真正按时间算的东西上：床位/在住是**当前快照**，
 * 时间段对它没意义；任务按 `created_at`（这段时间新开的活）、入住/退院按 `operated_at`
 * 计数。响应里的 `range` 把这件事说清楚，避免「选了区间就以为床位数也变了」。
 * 导出走同一份聚合结果，CSV 与页面永远同数。</p>
 */
@Service
public class ReportService {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final JdbcTemplate jdbc;
    private final DataScopeService scopeService;
    private final CampusResolver campusResolver;

    public ReportService(JdbcTemplate jdbc, DataScopeService scopeService, CampusResolver campusResolver) {
        this.jdbc = jdbc;
        this.scopeService = scopeService;
        this.campusResolver = campusResolver;
    }

    /** 院区总览：每个院区一行 + 合计。from/to 为空表示不带时间维度 */
    public Map<String, Object> campusOverview(String fromRaw, String toRaw) {
        LocalDate from = parseDate(fromRaw, "from");
        LocalDate to = parseDate(toRaw, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "from 不能晚于 to");
        }
        boolean ranged = from != null || to != null;

        long tenantId = TenantContext.requireTenantId();
        DataScope scope = scopeService.current();
        boolean tenantWide = scope.tenantWide() || scope.orgIds().isEmpty();

        List<Long> campusIds = new ArrayList<>();
        for (Long id : scope.orgIds()) {
            if (id != null && id > 0) {
                campusIds.add(id);
            }
        }
        String idFilter = tenantWide ? "" : " and c.id in (" + joinIds(campusIds) + ")";
        if (!tenantWide && campusIds.isEmpty()) {
            idFilter = " and 1 = 0";
        }

        List<Map<String, Object>> campuses = jdbc.queryForList(
                "select c.id as org_id, c.name as org_name, c.type as org_type from organizations c "
                        + "where c.tenant_id = ? and c.deleted_at is null and c.type in ('ORG', 'CAMPUS')"
                        + idFilter + " order by c.id",
                tenantId);

        Map<Long, Map<String, Long>> bedStats = bedStats(tenantId);
        Map<Long, Long> residentStats = residentStats(tenantId);
        Map<Long, Map<String, Long>> taskStats = taskStats(tenantId, from, to);
        Map<Long, Map<String, Long>> admissionStats = admissionStats(tenantId, from, to);

        List<Map<String, Object>> rows = new ArrayList<>();
        long totalBeds = 0, totalIdle = 0, totalOccupied = 0, totalMaintenance = 0, totalResidents = 0;
        long totalTasks = 0, totalPending = 0, totalDone = 0, totalSkipped = 0;
        long totalIn = 0, totalOut = 0;
        for (Map<String, Object> c : campuses) {
            long orgId = num(c.get("org_id"));
            Map<String, Long> beds = bedStats.getOrDefault(orgId, Map.of());
            long bedTotal = beds.getOrDefault("TOTAL", 0L);
            long idle = beds.getOrDefault("IDLE", 0L);
            long occupied = beds.getOrDefault("OCCUPIED", 0L);
            long maintenance = beds.getOrDefault("MAINTENANCE", 0L);
            long residents = residentStats.getOrDefault(orgId, 0L);
            Map<String, Long> tasks = taskStats.getOrDefault(orgId, Map.of());
            long taskTotal = tasks.getOrDefault("TOTAL", 0L);
            long pending = tasks.getOrDefault("PENDING", 0L);
            long done = tasks.getOrDefault("DONE", 0L);
            long skipped = tasks.getOrDefault("SKIPPED", 0L);
            Map<String, Long> stays = admissionStats.getOrDefault(orgId, Map.of());
            long admitted = stays.getOrDefault("ADMISSION", 0L);
            long discharged = stays.getOrDefault("DISCHARGE", 0L);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("orgId", orgId);
            row.put("orgName", c.get("org_name"));
            row.put("orgType", c.get("org_type"));
            row.put("bedTotal", bedTotal);
            row.put("bedIdle", idle);
            row.put("bedOccupied", occupied);
            row.put("bedMaintenance", maintenance);
            row.put("bedUsageRate", bedTotal == 0 ? 0 : Math.round(occupied * 1000.0 / bedTotal) / 10.0);
            row.put("residentCount", residents);
            row.put("taskTotal", taskTotal);
            row.put("taskPending", pending);
            row.put("taskDone", done);
            row.put("taskSkipped", skipped);
            row.put("admissionCount", admitted);
            row.put("dischargeCount", discharged);
            rows.add(row);

            totalBeds += bedTotal;
            totalIdle += idle;
            totalOccupied += occupied;
            totalMaintenance += maintenance;
            totalResidents += residents;
            totalTasks += taskTotal;
            totalPending += pending;
            totalDone += done;
            totalSkipped += skipped;
            totalIn += admitted;
            totalOut += discharged;
        }

        long unassignedTasks = num(jdbc.queryForList(
                "select count(*) as n from care_tasks t where t.tenant_id = ? and t.deleted_at is null "
                        + "and (t.org_id is null or t.org_id = 0)"
                        + timeCond("t.created_at", from, to),
                timeArgs(tenantId, from, to)).get(0).get("n"));

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("orgCount", rows.size());
        totals.put("bedTotal", totalBeds);
        totals.put("bedIdle", totalIdle);
        totals.put("bedOccupied", totalOccupied);
        totals.put("bedMaintenance", totalMaintenance);
        totals.put("bedUsageRate", totalBeds == 0 ? 0 : Math.round(totalOccupied * 1000.0 / totalBeds) / 10.0);
        totals.put("residentCount", totalResidents);
        totals.put("taskTotal", totalTasks);
        totals.put("taskPending", totalPending);
        totals.put("taskDone", totalDone);
        totals.put("taskSkipped", totalSkipped);
        totals.put("taskUnassigned", unassignedTasks);
        totals.put("admissionCount", totalIn);
        totals.put("dischargeCount", totalOut);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantWide", tenantWide);
        List<Long> scopeIds = new ArrayList<>();
        for (Long id : scope.orgIds()) {
            if (id != null && id > 0) {
                scopeIds.add(id);
            }
        }
        out.put("scopeOrgIds", scopeIds);
        out.put("orgs", rows);
        out.put("totals", totals);
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("from", from == null ? null : from.toString());
        range.put("to", to == null ? null : to.toString());
        range.put("applied", ranged);
        range.put("scope", ranged
                ? "任务按创建时间、入住/退院按办理时间落在区间内计数；床位与在住是当前快照，不受区间影响"
                : "未带时间区间：任务与入住/退院均为全量累计");
        out.put("range", range);
        return out;
    }

    /**
     * 院区趋势（v3.9）：按日/周分桶，看「新开任务 + 完成率」与「入住/退院 + 在住曲线」。
     *
     * <p>与 {@link #campusOverview} 的分工：总览回答「现在有多少」，趋势回答「这几十天怎么变的」。
     * 所以趋势**必须带区间**（from/to 都要，YYYY-MM-DD，to 当天含），不接受「全量累计」——
     * 趋势没有区间就不是趋势。`groupBy` 只有 `DAY`（默认）与 `WEEK`（自 from 起每 7 天为一桶，
     * 末桶可能不足 7 天）；桶数上限 {@value #MAX_BUCKETS}，超了直接 400，避免一次扫出上千行。</p>
     *
     * <p>口径沿用 v3.6：任务按 `created_at`、入住/退院按 `operated_at` 入桶；床位与在住是当前快照，
     * 不参与分桶。**在住曲线由入住/退院流水反推**（ADMISSION − DISCHARGE 的累计净额），
     * 不含无流水的历史造数；`totals.residentSnapshot` 给出按档案当前床位算的真实在住，
     * 两者差额就是 `residentDrift`——流水与快照的差，不藏着。</p>
     *
     * <p>范围：默认统计「你数据范围内所有院区」，也可用 `orgId` 钉死某一个院区（越权 403、不存在 400）。
     * 公共池任务（`org_id` 为空/0）不进任何桶，单独用 `totals.taskUnassigned` 报出。</p>
     */
    public Map<String, Object> campusTrend(String fromRaw, String toRaw, String groupByRaw, Long orgId) {
        LocalDate from = parseDate(fromRaw, "from");
        LocalDate to = parseDate(toRaw, "to");
        if (from == null || to == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "趋势查询必须同时带 from 与 to（yyyy-MM-dd）");
        }
        if (from.isAfter(to)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "from 不能晚于 to");
        }
        String groupBy = (groupByRaw == null || groupByRaw.isBlank()) ? "DAY" : groupByRaw.trim().toUpperCase();
        if (!"DAY".equals(groupBy) && !"WEEK".equals(groupBy)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "groupBy 只支持 DAY / WEEK");
        }
        int step = "WEEK".equals(groupBy) ? 7 : 1;
        List<LocalDate> starts = bucketStarts(from, to, step);
        if (starts.size() > MAX_BUCKETS) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "区间过长：最多 " + MAX_BUCKETS + " 个桶，请缩小区间或改按周分组");
        }

        long tenantId = TenantContext.requireTenantId();
        DataScope scope = scopeService.current();
        boolean tenantWide = scope.tenantWide() || scope.orgIds().isEmpty();
        List<Long> scopeIds = new ArrayList<>();
        for (Long id : scope.orgIds()) {
            if (id != null && id > 0) {
                scopeIds.add(id);
            }
        }

        Long campusFilter = null;
        String orgName = null;
        if (orgId != null) {
            if (orgId <= 0) {
                throw new BizException(ErrorCode.PARAM_INVALID, "orgId 必须是 ORG / CAMPUS 节点 id");
            }
            campusFilter = campusResolver.campusOfOrg(tenantId, orgId);
            if (campusFilter == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "院区不存在或已停用：" + orgId);
            }
            if (!scope.allows(campusFilter)) {
                throw new BizException(ErrorCode.FORBIDDEN, "该院区不在你的数据范围：" + orgId);
            }
            List<Map<String, Object>> found = jdbc.queryForList(
                    "select name from organizations where tenant_id = ? and id = ? and deleted_at is null",
                    tenantId, campusFilter);
            orgName = found.isEmpty() ? null : String.valueOf(found.get(0).get("name"));
        }

        // t.campus_id 是子查询算好的「最近 ORG/CAMPUS 节点」，条件一律拼在这层，子查询保持原样
        String campusCond;
        if (campusFilter != null) {
            campusCond = " and t.campus_id = " + campusFilter;
        } else if (!tenantWide) {
            campusCond = scopeIds.isEmpty() ? " and 1 = 0" : " and t.campus_id in (" + joinIds(scopeIds) + ")";
        } else {
            campusCond = "";
        }

        long unassignedTasks = num(jdbc.queryForList(
                "select count(*) as n from care_tasks t where t.tenant_id = ? and t.deleted_at is null "
                        + "and (t.org_id is null or t.org_id = 0)"
                        + timeCond("t.created_at", from, to),
                timeArgs(tenantId, from, to)).get(0).get("n"));

        // v4.6：范围内的 ORG/CAMPUS 节点先算出来——合计的快照覆盖判据要用「全部节点」，
        // 按院区并列的 12 条截断只影响返回条数，不该让合计退回流水口径。
        List<Map<String, Object>> nodes = trendCampusNodes(tenantId, scope, tenantWide, campusFilter, scopeIds);
        List<Long> snapNodes = new ArrayList<>();
        for (Map<String, Object> node : nodes) {
            snapNodes.add(num(node.get("org_id")));
        }
        Map<String, Object> agg = aggregateTrend(tenantId, campusCond, from, to, step, starts, snapNodes);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) agg.get("buckets");
        @SuppressWarnings("unchecked")
        Map<String, Object> totals = (Map<String, Object>) agg.get("totals");
        totals.put("taskUnassigned", unassignedTasks);

        // v4.5 按院区并列：钉了院区就只有这一条（与合计等价），没钉就按范围内每个 ORG/CAMPUS 节点各算一条。
        // 与「合计」共用 aggregateTrend 与同一套入桶规则，所以各院区任务数相加必然等于合计；
        // 公共池任务（org_id 为空）不进任何院区，只在合计的 taskUnassigned 里报出来。
        List<Map<String, Object>> series = new ArrayList<>();
        boolean seriesTruncated = nodes.size() > MAX_TREND_SERIES;
        for (int i = 0; i < nodes.size() && i < MAX_TREND_SERIES; i++) {
            Map<String, Object> node = nodes.get(i);
            long sid = num(node.get("org_id"));
            Map<String, Object> sAgg = aggregateTrend(tenantId, " and t.campus_id = " + sid, from, to, step, starts,
                    List.of(sid));
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("orgId", sid);
            s.put("orgName", node.get("org_name"));
            s.put("orgType", node.get("org_type"));
            s.put("buckets", sAgg.get("buckets"));
            s.put("totals", sAgg.get("totals"));
            series.add(s);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantWide", tenantWide);
        out.put("scopeOrgIds", scopeIds);
        out.put("orgId", campusFilter);
        out.put("orgName", orgName);
        out.put("groupBy", groupBy);
        out.put("buckets", buckets);
        out.put("totals", totals);
        out.put("campuses", series);

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("from", from.toString());
        range.put("to", to.toString());
        range.put("applied", true);
        range.put("groupBy", groupBy);
        range.put("seriesTruncated", seriesTruncated);
        range.put("scope", "任务按创建时间入桶、入住/退院按办理时间入桶；在住曲线每桶优先取当日快照"
                + "（桶末日、该范围各院区都有快照行才算覆盖），没有覆盖就由入住/退院流水反推，"
                + "每桶的 residentSource 说清来源（SNAPSHOT 当日实测 / BACKFILL 历史回填 / MIXED 两者混合 / DERIVED 流水反推），"
                + "与当前快照的差额见 totals.residentDrift"
                + "；campuses 是每个院区各一条同样的桶序列，各院区任务数之和 + 公共池 = 合计"
                + (seriesTruncated ? "；院区数超过 " + MAX_TREND_SERIES + " 个，按院区只给了前 " + MAX_TREND_SERIES + " 条" : "")
                + ("WEEK".equals(groupBy) ? "；按周为自 from 起每 7 天一个桶，末桶可能不足 7 天" : ""));
        out.put("range", range);
        return out;
    }

    /** 按院区并列的曲线条数上限（v4.5）：机构院区再多，也不该一次刷出几十条序列 */
    private static final int MAX_TREND_SERIES = 12;

    /**
     * 趋势聚合（v4.5 抽出）：给定 `campusCond`（`" and t.campus_id = X"`、范围条件或空串），
     * 算出一条「桶序列 + 合计」并返回 `{buckets, totals}`。`campusTrend` 用它算合计，
     * 再对每个院区算一条 series——合计与按院区共用这一段 SQL 与同一套入桶规则，
     * 不会出现「合计一套算法、院区另一套」的漂移。
     *
     * <p>v4.6：`snapNodes` 是这条序列对应的院区节点集合（合计=范围内全部节点，单院区=[它自己]）。
     * 每个桶的「期末在住」优先取 {@code occupancy_snapshots} 里该桶末日、且**这批节点全部都有行**时的
     * 快照合计，并把来源标进 `residentSource`（`SNAPSHOT`/`BACKFILL`/`MIXED`）；缺任何一行就退回流水反推，
     * 标 `DERIVED`——**部分覆盖不许冒充全量实测**，宁可退回反推。</p>
     */
    private Map<String, Object> aggregateTrend(long tenantId, String campusCond,
                                               LocalDate from, LocalDate to, int step, List<LocalDate> starts,
                                               List<Long> snapNodes) {
        long[] taskTotal = new long[starts.size()];
        long[] taskDone = new long[starts.size()];
        long[] taskPending = new long[starts.size()];
        long[] taskSkipped = new long[starts.size()];
        long[] admission = new long[starts.size()];
        long[] discharge = new long[starts.size()];

        List<Map<String, Object>> taskRows = jdbc.queryForList(
                "select t.d as d, t.status as status, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = ct.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ox.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, "
                        + "date_format(ct.created_at, '%Y-%m-%d') as d, ct.status as status "
                        + "from care_tasks ct "
                        + "join organizations ox on ox.tenant_id = ct.tenant_id and ox.id = ct.org_id "
                        + "  and ox.deleted_at is null "
                        + "where ct.tenant_id = ? and ct.deleted_at is null "
                        + "and ct.org_id is not null and ct.org_id > 0"
                        + timeCond("ct.created_at", from, to)
                        + ") t where t.campus_id is not null" + campusCond + " group by t.d, t.status",
                timeArgs(tenantId, from, to));
        for (Map<String, Object> r : taskRows) {
            int idx = bucketIndex(from, String.valueOf(r.get("d")), step, starts.size());
            if (idx < 0) {
                continue;
            }
            long n = num(r.get("n"));
            taskTotal[idx] += n;
            String status = String.valueOf(r.get("status"));
            if ("DONE".equals(status)) {
                taskDone[idx] += n;
            } else if ("PENDING".equals(status)) {
                taskPending[idx] += n;
            } else if ("SKIPPED".equals(status)) {
                taskSkipped[idx] += n;
            }
        }

        List<Map<String, Object>> stayRows = jdbc.queryForList(
                "select t.d as d, t.type as type, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ox.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, "
                        + "date_format(a.operated_at, '%Y-%m-%d') as d, a.type as type "
                        + "from admissions a "
                        + "join beds b on b.tenant_id = a.tenant_id and b.deleted_at is null "
                        + "  and b.id = (case when a.type = 'ADMISSION' then a.to_bed_id else a.from_bed_id end) "
                        + "join organizations ox on ox.tenant_id = b.tenant_id and ox.id = b.org_id "
                        + "  and ox.deleted_at is null "
                        + "where a.tenant_id = ? and a.deleted_at is null and a.type in ('ADMISSION', 'DISCHARGE')"
                        + timeCond("a.operated_at", from, to)
                        + ") t where t.campus_id is not null" + campusCond + " group by t.d, t.type",
                timeArgs(tenantId, from, to));
        for (Map<String, Object> r : stayRows) {
            int idx = bucketIndex(from, String.valueOf(r.get("d")), step, starts.size());
            if (idx < 0) {
                continue;
            }
            long n = num(r.get("n"));
            if ("ADMISSION".equals(String.valueOf(r.get("type"))) ) {
                admission[idx] += n;
            } else {
                discharge[idx] += n;
            }
        }

        // 区间起点之前的净在住（ADMISSION − DISCHARGE），趋势的起始水位
        long residentStart = 0;
        List<Map<String, Object>> startRows = jdbc.queryForList(
                "select t.type as type, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ox.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, a.type as type "
                        + "from admissions a "
                        + "join beds b on b.tenant_id = a.tenant_id and b.deleted_at is null "
                        + "  and b.id = (case when a.type = 'ADMISSION' then a.to_bed_id else a.from_bed_id end) "
                        + "join organizations ox on ox.tenant_id = b.tenant_id and ox.id = b.org_id "
                        + "  and ox.deleted_at is null "
                        + "where a.tenant_id = ? and a.deleted_at is null "
                        + "and a.type in ('ADMISSION', 'DISCHARGE') and a.operated_at < ?"
                        + ") t where t.campus_id is not null" + campusCond + " group by t.type",
                tenantId, lowerBound(from));
        for (Map<String, Object> r : startRows) {
            long n = num(r.get("n"));
            if ("ADMISSION".equals(String.valueOf(r.get("type"))) ) {
                residentStart += n;
            } else {
                residentStart -= n;
            }
        }

        long residentSnapshot = num(jdbc.queryForList(
                "select count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and bx.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id "
                        + "from elderly_profiles e "
                        + "join beds b on b.tenant_id = e.tenant_id and b.id = e.current_bed_id and b.deleted_at is null "
                        + "join organizations bx on bx.tenant_id = b.tenant_id and bx.id = b.org_id and bx.deleted_at is null "
                        + "where e.tenant_id = ? and e.deleted_at is null and e.current_bed_id is not null"
                        + ") t where t.campus_id is not null" + campusCond,
                tenantId).get(0).get("n"));

        // v4.6 快照：按「桶末日」批量取一次，判覆盖（命中行数 == 节点数）与来源（全实测 / 全回填 / 混合）。
        // 只取「一租户一院区一天一行」的唯一键行，命中数就是覆盖到的院区个数。
        Map<LocalDate, Long> snapSum = new HashMap<>();
        Map<LocalDate, String> snapSource = new HashMap<>();
        if (!snapNodes.isEmpty()) {
            LocalDate firstBucketTo = starts.get(0).plusDays(step - 1);
            if (firstBucketTo.isAfter(to)) {
                firstBucketTo = to;
            }
            List<Map<String, Object>> snapRows = jdbc.queryForList(
                    "select o.snapshot_date as d, sum(o.resident_count) as n, count(*) as rows_, "
                            + "sum(case when o.source = 'SNAPSHOT' then 1 else 0 end) as snaps "
                            + "from occupancy_snapshots o where o.tenant_id = ? "
                            + "and o.snapshot_date >= ? and o.snapshot_date <= ? "
                            + "and o.campus_id in (" + joinIds(snapNodes) + ") group by o.snapshot_date",
                    tenantId, firstBucketTo, to);
            for (Map<String, Object> r : snapRows) {
                long hits = num(r.get("rows_"));
                if (hits != snapNodes.size()) {
                    continue;
                }
                LocalDate d = LocalDate.parse(String.valueOf(r.get("d")));
                snapSum.put(d, num(r.get("n")));
                long snaps = num(r.get("snaps"));
                snapSource.put(d, snaps == hits ? "SNAPSHOT" : (snaps == 0 ? "BACKFILL" : "MIXED"));
            }
        }

        List<Map<String, Object>> buckets = new ArrayList<>();
        long residentEnd = residentStart;
        int snapshotBuckets = 0;
        String lastSource = "DERIVED";
        long totalTasks = 0, totalDone = 0, totalIn = 0, totalOut = 0;
        for (int i = 0; i < starts.size(); i++) {
            LocalDate bFrom = starts.get(i);
            LocalDate bTo = i + 1 < starts.size() ? starts.get(i + 1).minusDays(1) : to;
            long net = admission[i] - discharge[i];
            residentEnd += net;
            Long snapshotValue = snapSum.get(bTo);
            String residentSource = "DERIVED";
            if (snapshotValue != null) {
                residentEnd = snapshotValue;
                residentSource = snapSource.get(bTo);
                snapshotBuckets++;
            }
            lastSource = residentSource;
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("label", bFrom.toString());
            b.put("from", bFrom.toString());
            b.put("to", bTo.toString());
            b.put("taskTotal", taskTotal[i]);
            b.put("taskDone", taskDone[i]);
            b.put("taskPending", taskPending[i]);
            b.put("taskSkipped", taskSkipped[i]);
            b.put("taskDoneRate", taskTotal[i] == 0
                    ? null
                    : Math.round(taskDone[i] * 1000.0 / taskTotal[i]) / 10.0);
            b.put("admissionCount", admission[i]);
            b.put("dischargeCount", discharge[i]);
            b.put("netChange", net);
            b.put("residentEnd", residentEnd);
            b.put("residentSource", residentSource);
            buckets.add(b);

            totalTasks += taskTotal[i];
            totalDone += taskDone[i];
            totalIn += admission[i];
            totalOut += discharge[i];
        }

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("bucketCount", buckets.size());
        totals.put("taskTotal", totalTasks);
        totals.put("taskDone", totalDone);
        totals.put("taskDoneRate", totalTasks == 0 ? null : Math.round(totalDone * 1000.0 / totalTasks) / 10.0);
        totals.put("admissionCount", totalIn);
        totals.put("dischargeCount", totalOut);
        totals.put("residentStart", residentStart);
        totals.put("residentEnd", residentEnd);
        totals.put("residentSnapshot", residentSnapshot);
        totals.put("residentDrift", residentSnapshot - residentEnd);
        totals.put("residentSource", lastSource);
        totals.put("snapshotBuckets", snapshotBuckets);

        Map<String, Object> aggOut = new LinkedHashMap<>();
        aggOut.put("buckets", buckets);
        aggOut.put("totals", totals);
        return aggOut;
    }

    /**
     * 按院区并列用的节点表：钉了院区只返回它自己；否则返回数据范围内的每个 ORG/CAMPUS 节点。
     * 与 {@link #campusOverview} 的 `orgs` 行同一口径（campus_id 就是「最近的 ORG/CAMPUS 节点」）。
     */
    private List<Map<String, Object>> trendCampusNodes(long tenantId, DataScope scope, boolean tenantWide,
                                                       Long campusFilter, List<Long> scopeIds) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select c.id as org_id, c.name as org_name, c.type as org_type from organizations c "
                        + "where c.tenant_id = ? and c.deleted_at is null and c.type in ('ORG', 'CAMPUS') "
                        + "order by c.id", tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = num(r.get("org_id"));
            if (campusFilter != null) {
                if (id == campusFilter) {
                    out.add(r);
                }
                continue;
            }
            if (tenantWide || scope.allows(id) || scopeIds.contains(id)) {
                out.add(r);
            }
        }
        return out;
    }

    /** 趋势桶上限：按日 120 天 / 按周 120 周，够看季度，又不至于一次拉几千行 */
    private static final int MAX_BUCKETS = 120;

    /** 桶起始日序列：从 from 起每 step 天一个桶（step=1 按日、7 按周） */
    private static List<LocalDate> bucketStarts(LocalDate from, LocalDate to, int step) {
        List<LocalDate> starts = new ArrayList<>();
        LocalDate d = from;
        while (!d.isAfter(to)) {
            starts.add(d);
            d = d.plusDays(step);
        }
        return starts;
    }

    /** 某天落在第几个桶；返回 -1 表示越界（理论上不会，防御 SQL 里冒出区间外的日期） */
    private static int bucketIndex(LocalDate from, String day, int step, int size) {
        LocalDate d;
        try {
            d = LocalDate.parse(day);
        } catch (Exception e) {
            return -1;
        }
        if (d.isBefore(from)) {
            return -1;
        }
        int idx = (int) (java.time.temporal.ChronoUnit.DAYS.between(from, d) / step);
        return idx >= size ? -1 : idx;
    }

    /** 导出 CSV（UTF-8 带 BOM，Excel 直接打开不乱码）。与页面同一份聚合，不会出现两个数 */
    public String campusOverviewCsv(String fromRaw, String toRaw) {
        Map<String, Object> data = campusOverview(fromRaw, toRaw);
        String rangeText = describeRange(data);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("院区ID,院区,类型,床位,空闲,占用,维护,使用率(%),在住,任务,待完成,已完成,已跳过,区间入住,区间退院\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data.get("orgs");
        for (Map<String, Object> r : rows) {
            sb.append(csvRow(r));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> totals = (Map<String, Object>) data.get("totals");
        Map<String, Object> sum = new LinkedHashMap<>(totals);
        sum.put("orgId", "");
        sum.put("orgName", "合计");
        sum.put("orgType", "");
        sb.append(csvRow(sum));
        sb.append("# ").append(rangeText).append("\n# 公共池（未挂院区）任务 ").append(totals.get("taskUnassigned"))
                .append(" 条，未计入任何院区行\n");
        return sb.toString();
    }

    /**
     * 趋势 CSV（v4.5）：竖表，一行 = 一个桶 × 一个范围。合计行（院区列写「全部院区」）在最前，
     * 之后每个院区一组，便于 Excel 里按「院区」列透视或画多条线。与页面的 `campuses` 是同一份数。
     */
    public String campusTrendCsv(String fromRaw, String toRaw, String groupByRaw, Long orgId) {
        Map<String, Object> data = campusTrend(fromRaw, toRaw, groupByRaw, orgId);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("范围,院区ID,院区,桶起始,桶结束,新开任务,已完成,待完成,已跳过,完成率(%),入住,退院,净变化,期末在住\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) data.get("buckets");
        appendTrendRows(sb, "合计", "", "全部院区", buckets);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> series = (List<Map<String, Object>>) data.get("campuses");
        for (Map<String, Object> s : series) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> sb2 = (List<Map<String, Object>>) s.get("buckets");
            appendTrendRows(sb, "院区", String.valueOf(s.get("orgId")), String.valueOf(s.get("orgName")), sb2);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> range = (Map<String, Object>) data.get("range");
        @SuppressWarnings("unchecked")
        Map<String, Object> totals = (Map<String, Object>) data.get("totals");
        sb.append("# 统计口径：").append(range.get("scope")).append('\n');
        sb.append("# 在住列不带来源后缀：每个桶的来源见页面的「在住来源」，实测与回填的差别不藏在这一列里\n");
        sb.append("# 公共池（未挂院区）任务 ").append(totals.get("taskUnassigned"))
                .append(" 条，未计入任何院区行；合计行已含它们之外的所有任务\n");
        return sb.toString();
    }

    private static void appendTrendRows(StringBuilder sb, String scopeLabel, String orgId, String orgName,
                                        List<Map<String, Object>> buckets) {
        for (Map<String, Object> b : buckets) {
            sb.append(cell(scopeLabel)).append(',');
            sb.append(cell(orgId)).append(',');
            sb.append(cell(orgName)).append(',');
            sb.append(cell(b.get("from"))).append(',');
            sb.append(cell(b.get("to"))).append(',');
            sb.append(cell(b.get("taskTotal"))).append(',');
            sb.append(cell(b.get("taskDone"))).append(',');
            sb.append(cell(b.get("taskPending"))).append(',');
            sb.append(cell(b.get("taskSkipped"))).append(',');
            sb.append(cell(b.get("taskDoneRate"))).append(',');
            sb.append(cell(b.get("admissionCount"))).append(',');
            sb.append(cell(b.get("dischargeCount"))).append(',');
            sb.append(cell(b.get("netChange"))).append(',');
            sb.append(cell(b.get("residentEnd"))).append('\n');
        }
    }

    /** 趋势导出文件名：区间 + 组 + 可选钉死的院区，便于多份并存 */
    public String trendExportFileName(String fromRaw, String toRaw, String groupByRaw, Long orgId) {
        LocalDate from = parseDate(fromRaw, "from");
        LocalDate to = parseDate(toRaw, "to");
        String group = (groupByRaw == null || groupByRaw.isBlank()) ? "DAY" : groupByRaw.trim().toUpperCase();
        String span = (from == null ? "start" : from.format(FILE_TS)) + "-" + (to == null ? "now" : to.format(FILE_TS));
        return "campus-trend-" + TenantContext.requireTenantId() + "-" + span + "-" + group
                + (orgId == null ? "" : "-org" + orgId) + ".csv";
    }

    /** 导出文件名：带区间与租户，便于多份并存 */
    public String exportFileName(String fromRaw, String toRaw) {
        LocalDate from = parseDate(fromRaw, "from");
        LocalDate to = parseDate(toRaw, "to");
        String span = from == null && to == null
                ? "all"
                : (from == null ? "start" : from.format(FILE_TS)) + "-" + (to == null ? "now" : to.format(FILE_TS));
        return "campus-report-" + TenantContext.requireTenantId() + "-" + span + ".csv";
    }

    private static String csvRow(Map<String, Object> r) {
        StringBuilder sb = new StringBuilder();
        sb.append(cell(r.get("orgId"))).append(',');
        sb.append(cell(r.get("orgName"))).append(',');
        sb.append(cell(r.get("orgType"))).append(',');
        sb.append(cell(r.get("bedTotal"))).append(',');
        sb.append(cell(r.get("bedIdle"))).append(',');
        sb.append(cell(r.get("bedOccupied"))).append(',');
        sb.append(cell(r.get("bedMaintenance"))).append(',');
        sb.append(cell(r.get("bedUsageRate"))).append(',');
        sb.append(cell(r.get("residentCount"))).append(',');
        sb.append(cell(r.get("taskTotal"))).append(',');
        sb.append(cell(r.get("taskPending"))).append(',');
        sb.append(cell(r.get("taskDone"))).append(',');
        sb.append(cell(r.get("taskSkipped"))).append(',');
        sb.append(cell(r.get("admissionCount"))).append(',');
        sb.append(cell(r.get("dischargeCount"))).append('\n');
        return sb.toString();
    }

    /** CSV 单元格：值里有逗号/引号/换行才需要引号，引号内再套引号要加倍 */
    private static String cell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        if (s.indexOf(',') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 && s.indexOf('\r') < 0) {
            return s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String describeRange(Map<String, Object> data) {
        @SuppressWarnings("unchecked")
        Map<String, Object> range = (Map<String, Object>) data.get("range");
        if (!Boolean.TRUE.equals(range.get("applied"))) {
            return "统计口径：未带时间区间，任务与入住/退院为全量累计，床位与在住为当前快照";
        }
        return "统计口径：区间 " + range.get("from") + " 至 " + range.get("to")
                + "，任务按创建时间、入住/退院按办理时间；床位与在住为当前快照";
    }

    /** 床位按「归到院区」分组统计：campus_id → {TOTAL, IDLE, OCCUPIED, MAINTENANCE} */
    private Map<Long, Map<String, Long>> bedStats(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, t.status as status, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and bx.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, b.status as status "
                        + "from beds b join organizations bx on bx.tenant_id = b.tenant_id and bx.id = b.org_id "
                        + "  and bx.deleted_at is null "
                        + "where b.tenant_id = ? and b.deleted_at is null"
                        + ") t where t.campus_id is not null group by t.campus_id, t.status",
                tenantId);
        return mergeByStatus(rows);
    }

    /** 在住人数：档案当前床位归到哪个院区（床位为空/退院的档案不计） */
    private Map<Long, Long> residentStats(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and bx.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id "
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

    /** 任务按所属院区归并（org_id 为空的是租户公共池，不进院区行） */
    private Map<Long, Map<String, Long>> taskStats(long tenantId, LocalDate from, LocalDate to) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, t.status as status, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = ct.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ox.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, ct.status as status "
                        + "from care_tasks ct "
                        + "join organizations ox on ox.tenant_id = ct.tenant_id and ox.id = ct.org_id "
                        + "  and ox.deleted_at is null "
                        + "where ct.tenant_id = ? and ct.deleted_at is null and ct.org_id is not null and ct.org_id > 0"
                        + timeCondTask(from, to)
                        + ") t where t.campus_id is not null group by t.campus_id, t.status",
                timeArgs(tenantId, from, to));
        return mergeByStatus(rows);
    }

    /**
     * 入住/退院次数按院区分组：ADMISSION 归「住进去的那张床」的院区、DISCHARGE 归「退掉的那张床」。
     * TRANSFER / LEAVE 不计——转床不产生新的在住，暂离仍占床。
     */
    private Map<Long, Map<String, Long>> admissionStats(long tenantId, LocalDate from, LocalDate to) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.campus_id as campus_id, t.type as type, count(*) as n from ("
                        + "select (select o2.id from organizations o2 "
                        + "  where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ox.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id, a.type as type "
                        + "from admissions a "
                        + "join beds b on b.tenant_id = a.tenant_id and b.deleted_at is null "
                        + "  and b.id = (case when a.type = 'ADMISSION' then a.to_bed_id else a.from_bed_id end) "
                        + "join organizations ox on ox.tenant_id = b.tenant_id and ox.id = b.org_id and ox.deleted_at is null "
                        + "where a.tenant_id = ? and a.deleted_at is null and a.type in ('ADMISSION', 'DISCHARGE')"
                        + timeCondStay(from, to)
                        + ") t where t.campus_id is not null group by t.campus_id, t.type",
                timeArgs(tenantId, from, to));
        return mergeByStatus(rows);
    }

    private Map<Long, Map<String, Long>> mergeByStatus(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Long>> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            long campus = num(r.get("campus_id"));
            long n = num(r.get("n"));
            Map<String, Long> m = out.computeIfAbsent(campus, k -> new HashMap<>());
            m.merge("TOTAL", n, Long::sum);
            m.merge(String.valueOf(r.get("status") != null ? r.get("status") : r.get("type")), n, Long::sum);
        }
        return out;
    }

    // ---------------- 时间区间（v3.6） ----------------

    /** 区间下界：当天 00:00；上界：to+1 天 00:00（to 当天含），避免 date() 函数破坏索引 */
    private static LocalDateTime lowerBound(LocalDate from) {
        return from == null ? null : from.atStartOfDay();
    }

    private static LocalDateTime upperBound(LocalDate to) {
        return to == null ? null : to.plusDays(1).atStartOfDay();
    }

    private static String timeCondTask(LocalDate from, LocalDate to) {
        return timeCond("ct.created_at", from, to);
    }

    private static String timeCondStay(LocalDate from, LocalDate to) {
        return timeCond("a.operated_at", from, to);
    }

    private static String timeCond(String col, LocalDate from, LocalDate to) {
        StringBuilder sb = new StringBuilder();
        if (from != null) {
            sb.append(" and ").append(col).append(" >= ?");
        }
        if (to != null) {
            sb.append(" and ").append(col).append(" < ?");
        }
        return sb.toString();
    }

    private static Object[] timeArgs(long tenantId, LocalDate from, LocalDate to) {
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        LocalDateTime lo = lowerBound(from);
        LocalDateTime hi = upperBound(to);
        if (lo != null) {
            args.add(lo);
        }
        if (hi != null) {
            args.add(hi);
        }
        return args.toArray();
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

    private static String joinIds(List<Long> ids) {
        if (ids.isEmpty()) {
            return "-1";
        }
        return ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    private static long num(Object o) {
        if (o == null) {
            return 0L;
        }
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
