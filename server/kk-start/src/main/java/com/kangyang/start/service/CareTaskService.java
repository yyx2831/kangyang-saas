package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CareRecord;
import com.kangyang.start.entity.CareTask;
import com.kangyang.start.mapper.CarePlanMapper;
import com.kangyang.start.mapper.CareTaskMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 照护任务。idempotency_key 是永久唯一白名单列：裸唯一键、NOT NULL，
 * 同一「计划 + 老人 + 日期 + 时段 + 内容」重复提交只会有一条。
 * 任务完成时生成一条护理记录并回填 record_id，记录本身只增不改。
 *
 * 权限分两层：data.care.manage（管理侧：建计划、派单、改删）与 data.care.execute（执行侧：看自己的任务、
 * 接单、完成、跳过）。手上没有 manage 的账号一律被收窄到 executor_id = 自己，且不能碰别人的任务。
 */
@Service
public class CareTaskService {

    private static final String P_MANAGE = "data.care.manage";
    private static final Set<String> STATUSES = Set.of("PENDING", "DONE", "SKIPPED");
    private static final Set<String> SLOTS = Set.of("早", "中", "晚", "夜间");
    /** v5.27 交接班小结要按班次从上到下排，Set 会乱序，这里给一份固定顺序 */
    private static final List<String> SLOT_ORDER = List.of("早", "中", "晚", "夜间");
    private static final Set<String> SOURCES = Set.of("APP", "WEB", "IMPORT");
    /** v5.30 按班组摊开时，为了「行合计 = 清单 total」不被打破而必须有的两个兜底桶（文案即行标签） */
    private static final String TEAM_NONE_ASSIGNEE = "未派单（人还没派）";
    private static final String TEAM_NO_TEAM = "执行人未编班组";

    private final CareTaskMapper mapper;
    private final CarePlanMapper planMapper;
    private final CareRecordService recordService;
    private final ElderService elderService;
    private final DataScopeService dataScope;
    private final JdbcTemplate jdbc;
    private final CampusResolver campusResolver;

    public CareTaskService(CareTaskMapper mapper, CarePlanMapper planMapper,
                           CareRecordService recordService, ElderService elderService,
                           DataScopeService dataScope, JdbcTemplate jdbc,
                           CampusResolver campusResolver) {
        this.mapper = mapper;
        this.planMapper = planMapper;
        this.recordService = recordService;
        this.elderService = elderService;
        this.dataScope = dataScope;
        this.jdbc = jdbc;
        this.campusResolver = campusResolver;
    }

    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status) {
        return list(page, size, shiftDate, elderId, executorId, status, null, null, null, null);
    }

    /**
     * v5.16 加 `overdue`：工作台那张「逾期未做 N」变成可点进去的清单，必须与它同一口径。
     * 逾期口径固定为「班次日期早于今天 **且** 仍待执行」，与 `shiftDate` / `status` 互斥——
     * 同时给出直接 400，不做「悄悄忽略其中一个」，否则前端传了 `status=DONE` 却拿回一堆 PENDING，
     * 排查起来只能靠猜。
     */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, null, null, null);
    }

    /**
     * v5.20 加 `overdueSort`：逾期清单以前固定按班次日期升序（最久在前），但**页面没写这个口径**，
     * 运营看不出「为什么这条在最上面」。现在把它变成一个显式开关：`oldest`（默认，原班次日期升序）
     * / `newest`（降序，最近欠的在前）。它只在逾期模式有意义——非逾期时按天看，排序没得选，
     * 带上就 400（与 v5.16 的互斥风格一致，不做「悄悄忽略」）。
     */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, overdueSort, null, null);
    }

    /**
     * v5.21 加 `beforeDate`（逾期截止日）：v5.16 起的逾期口径把「今天」写死了，运营想核对
     * 「本周内欠的活」没有入口。现在可以带一个日期，只列「班次日期早于它」的待执行任务；
     * 不传 = 今天（老行为一个字不改）。三条边界：① 只在 `overdue=true` 时可用（非逾期视图的
     * 日期参数是「班次日期本身」，含义不同，混用只会静默出空表）；② 不能晚于今天（晚于今天的
     * 任务不算逾期）；③ 只认 `YYYY-MM-DD`，解析失败 400，不让 Spring 兜一个笼统 400。
     * 注意：它只改**这张清单的集合**；工作台与移动端摘要格仍按「早于今天」统计，
     * 那两个数字是「今天欠了多少」的提醒，不该被一次临时核对改动。
     */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort, String beforeDate) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, overdueSort, beforeDate, null);
    }

    /**
     * v5.23 加 `orgId`（院区筛选）：任务表一直有「院区」列但没有筛选口——机构一多，
     * 运营想「只看二院区今天派了哪些活、欠了哪些」只能肉眼翻。语义三条：
     * ① `orgId > 0` → 只看该组织名下的任务，**必须在你自己的数据范围内**（不在 → 403，
     *    不是说「看不见就给你空表」——空表会让人以为「这个院区今天真没活」）；
     * ② `orgId = 0` → 只看「未指定院区」的公共池任务（页面上「院区」列显示「公共池」）；
     * ③ 不传 → 不过滤（老行为）。负数直接 400，避免「0/负数」两种写法语义打架。
     * 注意：这个过滤叠加在数据范围**之上**，执行侧「我名下 + 本院区抢单池」照样先收窄再筛院区。
     */
    /** 十参版保留给不带「只看我名下」的老调用点，等价于 `mine=null` */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort, String beforeDate, Long orgId) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, overdueSort,
                beforeDate, orgId, null);
    }

    /**
     * v5.26 加 `mine`（只看我名下）：护理员在手机上打开逾期清单，看到的是「我名下 + 本院区抢单池」，
     * 顶上那个数字也是两者之和。想「只清自己的活」没有入口——执行侧传 `executorId` 是被忽略的
     * （服务端把它拼成「我 + 抢单池」）。`mine=true` 在这一层再收一次：只留 `executor_id = 当前账号`，
     * 叠加在数据范围 / 逾期 / 院区之上（抢单池因此被摘掉）；与 `executorId` 同时给 → 400（两个都点名，
     * 不知道该听谁）。管理侧同样可用：`mine=true` 就是「我自己名下的」。
     */
    /** 十一参版保留给不带「班组筛选」的老调用点，等价于 `teamName = null` */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort, String beforeDate, Long orgId, Boolean mine) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, overdueSort,
                beforeDate, orgId, mine, null);
    }

    /**
     * v5.33 加 `teamName`（班组筛选）：交接班按班组那几行以前只是「看」，看到
     * 「晚班组 待执行 52」想直接跳过去还得自己回上面手挑。现在点行就把这个筛选带进清单，
     * 语义是「执行人 ∈ 这个班组的人」（与 `mine` 同轴：`mine` 是「执行人 = 我」，两个都给就 AND）。
     * 三条边界：① null / 空串 = 不筛（与其它筛选一致，空串一律当没给）；
     * ② 本租户目录里没有这个班组 → 400 点名，而不是给一张空清单（空清单会让人以为
     * 「这个班组今天真没活」）；③ 「未派单」「执行人未编班组」两行是兜底桶，不在目录里，
     * 因此天然不能当筛选值——它们本来就不是一个班组。
     */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort, String beforeDate, Long orgId, Boolean mine,
                                     String teamName) {
        return list(page, size, shiftDate, elderId, executorId, status, overdue, overdueSort,
                beforeDate, orgId, mine, teamName, null);
    }

    /**
     * v5.43 加 `assignee`（派单维度筛选）：交接班「按班组」那两行兜底桶（未派单 / 执行人未编班组）
     * 以前只能看不能点——它们不是班组，`teamName` 收不了它们。这一版把「没派人」和「派了人但没编班组」
     * 提成两个合法筛选值（`none` / `teamless`），让「派单进度」也能一行下钻。
     * 两条边界：① 与 `mine` 互斥（`mine` 是「执行人 = 我」，`none` 是「没有执行人」，同时给等于要空集）；
     * ② 与 `teamName` 互斥（`teamless` 的定义就是「不在任何班组」，两个一起给没有意义）。
     */
    public PageResult<CareTask> list(long page, long size, LocalDate shiftDate,
                                     Long elderId, Long executorId, String status, Boolean overdue,
                                     String overdueSort, String beforeDate, Long orgId, Boolean mine,
                                     String teamName, String assignee) {
        OverdueSpec spec = resolveOverdue(shiftDate, status, overdue, overdueSort, beforeDate);
        LocalDate overdueBefore = spec.before();
        String sort = spec.sort();
        Long orgFilter = resolveOrgFilter(orgId);
        Long mineFilter = resolveMine(mine, executorId);
        List<Long> teamFilter = resolveTeam(teamName);
        String assigneeFilter = resolveAssignee(assignee, mineFilter != null, teamFilter != null);
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        LambdaQueryWrapper<CareTask> w = wrapper(shiftDate, elderId, executorId, status, overdueBefore, orgFilter,
                mineFilter, teamFilter);
        applyAssignee(w, assigneeFilter);
        if (overdueBefore != null && "newest".equals(sort)) {
            // 最近欠的排前面；时段与 id 一起降序，保证同一页内顺序稳定（分页不会前后颠倒）
            w.orderByDesc(CareTask::getShiftDate).orderByDesc(CareTask::getTimeSlot).orderByDesc(CareTask::getId);
        } else {
            w.orderByAsc(CareTask::getShiftDate).orderByAsc(CareTask::getTimeSlot).orderByAsc(CareTask::getId);
        }
        Page<CareTask> req = new Page<>(p, s);
        mapper.selectPage(req, w);
        fillDisplayNames(req.getRecords());
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    /** 逾期模式解析出的两个值：`before` = 截止日（今天或更早），`sort` = 排序口径 */
    private record OverdueSpec(LocalDate before, String sort) {}

    /**
     * v5.22 把 `list` 的那四条校验抽成一处：列表与导出必须**同一份口径**，
     * 两边各写一遍 400 文案迟早会漂移（导出报错与列表不一致，运营只会以为「导出坏了」）。
     */
    private OverdueSpec resolveOverdue(LocalDate shiftDate, String status, Boolean overdue,
                                       String overdueSort, String beforeDate) {
        LocalDate today = LocalDate.now();
        LocalDate before = null;
        if (Boolean.TRUE.equals(overdue)) {
            if (shiftDate != null || (status != null && !status.isBlank())) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "overdue=true 时不要再带 shiftDate / status（逾期口径已固定为「班次日期早于今天且待执行」）");
            }
            before = today;
        } else {
            if (overdueSort != null && !overdueSort.isBlank()) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "overdueSort 只在 overdue=true 时可用（按天视图没有排序选项，顺序固定为班次日期升序）");
            }
            if (beforeDate != null && !beforeDate.isBlank()) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "beforeDate 只在 overdue=true 时可用（按天视图的日期是班次日期本身，不是逾期截止日）");
            }
        }
        if (Boolean.TRUE.equals(overdue) && beforeDate != null && !beforeDate.isBlank()) {
            try {
                before = LocalDate.parse(beforeDate.trim(),
                        java.time.format.DateTimeFormatter.ISO_DATE);
            } catch (java.time.format.DateTimeParseException e) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "beforeDate 只接受 YYYY-MM-DD 格式的日期");
            }
            if (before.isAfter(today)) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "beforeDate 不能晚于今天（逾期口径是「班次日期早于 beforeDate」，今天及以后的任务不算逾期）");
            }
        }
        String sort = overdueSort == null || overdueSort.isBlank() ? "oldest" : overdueSort.trim();
        if (!"oldest".equals(sort) && !"newest".equals(sort)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "overdueSort 只接受 oldest 或 newest");
        }
        return new OverdueSpec(before, sort);
    }

    /**
     * v5.23 院区筛选值的归一：null = 不过滤；0 = 公共池；正数 = 该组织（须在数据范围内，否则 403）。
     * 负数 400——`0` 已经有明确含义，允许负数只会让调用方各自解释。
     */
    private Long resolveOrgFilter(Long orgId) {
        if (orgId == null) {
            return null;
        }
        if (orgId < 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "orgId 不能为负数（0 = 未指定院区的公共池，正整数 = 院区）");
        }
        if (orgId == 0) {
            return 0L;
        }
        campusResolver.ensureOrgInScope(orgId, "该院区不在你的数据范围内，不能按它筛任务");
        return orgId;
    }

    /**
     * v5.26 「只看我名下」的值归一：`mine` 不传/false → null（不过滤）；true → 当前登录账号 id
     * （0 说明拿不到账号，按「不过滤」处理，不把用户静默变成空表）。与 `executorId` 互斥——
     * 两个都点名等于两个都想筛，语义打架，直接 400。
     */
    private Long resolveMine(Boolean mine, Long executorId) {
        if (!Boolean.TRUE.equals(mine)) {
            return null;
        }
        if (executorId != null && executorId > 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "mine=true 时不要再带 executorId（mine 就是「我自己名下的」，两个一起给不知道该筛谁）");
        }
        long me = TenantContext.currentUserIdOrZero();
        return me > 0 ? me : null;
    }

    /**
     * v5.23 院区下拉目录：只给「你数据范围内」的组织 + 一个「公共池（未指定院区）」。
     * 不给范围外的院区，前端就不会出现「选了却 403」这种死选项。
     */
    public List<Map<String, Object>> orgs() {
        Long tenantId = TenantContext.requireTenantId();
        DataScope scope = dataScope.current();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, name, parent_id, type from organizations where tenant_id = ? and deleted_at is null order by id",
                tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long id = num(r.get("id"));
            if (id <= 0) {
                continue;
            }
            long parent = num(r.get("parent_id"));
            boolean campusType = "CAMPUS".equals(String.valueOf(r.get("type")));
            // 组织→院区：CAMPUS 自己就是院区；挂了父节点的算父节点院区；顶层 ORG 就是院区本身
            long campus = campusType ? id : (parent > 0 ? parent : id);
            if (!scope.tenantWide() && !scope.allows(campus)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", r.get("name"));
            m.put("campus", campusType);
            out.add(m);
        }
        Map<String, Object> pool = new LinkedHashMap<>();
        pool.put("id", 0);
        pool.put("name", "公共池（未指定院区）");
        pool.put("campus", false);
        out.add(pool);
        return out;
    }

    /**
     * v5.22 逾期 / 任务清单导出 CSV：筛选条件与 `list` **同一份**（连 where 都是同一个 `wrapper`），
     * 只换分页为「上限 2000 行」。列里带 `逾期天数`，逾期清单一导出就是可直接交上去的台账。
     * 上限截断在尾注里写明，不做静默截断——运营拿它报数时得知道少了几条。
     */
    public CsvSheet careTasksCsv(LocalDate shiftDate, Long elderId, Long executorId, String status,
                                 Boolean overdue, String overdueSort, String beforeDate, Long orgId,
                                 Boolean mine) {
        return careTasksCsv(shiftDate, elderId, executorId, status, overdue, overdueSort, beforeDate, orgId,
                mine, null);
    }

    /** v5.33 带班组筛选的导出：与 `list` 同一份 `wrapper`，只多一个 `teamName` */
    public CsvSheet careTasksCsv(LocalDate shiftDate, Long elderId, Long executorId, String status,
                                 Boolean overdue, String overdueSort, String beforeDate, Long orgId,
                                 Boolean mine, String teamName) {
        return careTasksCsv(shiftDate, elderId, executorId, status, overdue, overdueSort, beforeDate, orgId,
                mine, teamName, null);
    }

    /** v5.43 带派单维度筛选的导出（`assignee` 与列表同一份校验） */
    public CsvSheet careTasksCsv(LocalDate shiftDate, Long elderId, Long executorId, String status,
                                 Boolean overdue, String overdueSort, String beforeDate, Long orgId,
                                 Boolean mine, String teamName, String assignee) {
        OverdueSpec spec = resolveOverdue(shiftDate, status, overdue, overdueSort, beforeDate);
        Long orgFilter = resolveOrgFilter(orgId);
        Long mineFilter = resolveMine(mine, executorId);
        List<Long> teamFilter = resolveTeam(teamName);
        String assigneeFilter = resolveAssignee(assignee, mineFilter != null, teamFilter != null);
        LambdaQueryWrapper<CareTask> w = wrapper(shiftDate, elderId, executorId, status, spec.before(),
                orgFilter, mineFilter, teamFilter);
        applyAssignee(w, assigneeFilter);
        if (spec.before() != null && "newest".equals(spec.sort())) {
            w.orderByDesc(CareTask::getShiftDate).orderByDesc(CareTask::getTimeSlot).orderByDesc(CareTask::getId);
        } else {
            w.orderByAsc(CareTask::getShiftDate).orderByAsc(CareTask::getTimeSlot).orderByAsc(CareTask::getId);
        }
        w.last("limit " + EXPORT_MAX);
        List<CareTask> records = mapper.selectList(w);
        fillDisplayNames(records);
        // 老人姓名：CareTask 实体没有这个字段（列表页是前端按档案目录拼的），导出要给人看，这里按 id 补一次
        Map<Long, String> elderNames = new HashMap<>();
        Set<Long> elderIds = new HashSet<>();
        for (CareTask t : records) {
            if (t.getElderId() != null) {
                elderIds.add(t.getElderId());
            }
        }
        Long tenantId = TenantContext.currentTenantIdOrNull();
        if (tenantId != null && !elderIds.isEmpty()) {
            for (Long id : elderIds) {
                List<String> names = jdbc.queryForList(
                        "select name from elderly_profiles where tenant_id = ? and id = ? and deleted_at is null",
                        String.class, tenantId, id);
                if (!names.isEmpty()) {
                    elderNames.put(id, names.get(0));
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("ID,老人,班次日期,时段,院区,执行人,任务内容,状态,来源计划,逾期天数\n");
        for (CareTask t : records) {
            sb.append(csvCell(t.getId())).append(',')
                    .append(csvCell(elderNames.getOrDefault(t.getElderId(), "#" + t.getElderId()))).append(',')
                    .append(csvCell(t.getShiftDate() == null ? "" : t.getShiftDate().toString())).append(',')
                    .append(csvCell(t.getTimeSlot())).append(',')
                    .append(csvCell(t.getOrgName() == null ? "" : t.getOrgName())).append(',')
                    .append(csvCell(t.getExecutorName() == null ? "" : t.getExecutorName())).append(',')
                    .append(csvCell(t.getContent())).append(',')
                    .append(csvCell(t.getStatus())).append(',')
                    .append(csvCell(t.getPlanId() == null ? "" : ("#" + t.getPlanId()))).append(',')
                    .append(csvCell(t.getOverdueDays() == null ? "" : String.valueOf(t.getOverdueDays()))).append('\n');
        }
        sb.append("# 筛选：")
                .append(spec.before() == null
                        ? ("班次日期=" + (shiftDate == null ? "全部" : shiftDate) + "；状态=" + (status == null || status.isBlank() ? "全部" : status))
                        : ("逾期：班次日期早于 " + spec.before() + "、状态=待执行；排序=" + spec.sort()))
                .append("；院区=").append(orgFilter == null ? "全部"
                        : (orgFilter == 0L ? "公共池（未指定院区）" : String.valueOf(orgFilter)))
                .append("；可见范围=").append(dataScope.current().tenantWide() ? "全租户" : "本院区")
                .append("；执行人=").append(mineFilter != null ? "只看我名下"
                        : (executorId == null ? "全部" : ("#" + executorId)))
                .append("；班组=").append(teamFilter == null ? "全部"
                        : (teamName + "（" + teamFilter.size() + " 人）"))
                .append("；派单=").append(assigneeFilter == null ? "全部"
                        : (ASSIGNEE_NONE.equals(assigneeFilter) ? "未派单" : "执行人未编班组"))
                .append('\n');
        sb.append("# 条数：").append(records.size()).append("（单次导出上限 ").append(EXPORT_MAX).append(" 行，超出请按截止日分批）\n");
        sb.append("# 逾期天数按「今天 - 班次日期」算，与页面一致；只对「待执行且班次日期早于今天」的行有值\n");
        return new CsvSheet(sb.toString(), records.size());
    }

    /** 导出文件名：逾期模式带截止日，按天模式带班次日期（或 all），同一屏重复导出不会互相覆盖成怪名字 */
    public String exportFileName(LocalDate shiftDate, Boolean overdue, String beforeDate) {
        if (Boolean.TRUE.equals(overdue)) {
            LocalDate b = LocalDate.now();
            if (beforeDate != null && !beforeDate.isBlank()) {
                try {
                    b = LocalDate.parse(beforeDate.trim(), java.time.format.DateTimeFormatter.ISO_DATE);
                } catch (java.time.format.DateTimeParseException ignore) {
                    b = LocalDate.now();
                }
            }
            return "care-tasks-overdue-" + b + ".csv";
        }
        return "care-tasks-" + (shiftDate == null ? "all" : shiftDate) + ".csv";
    }

    private static final int EXPORT_MAX = 2000;
    /** v5.44 批量派单一次最多几条：上限存在是为了让「整批全或无」在事务里可控 */
    private static final int BULK_ASSIGN_MAX = 200;

    /** CSV 单元格：含逗号/引号/换行才加引号，引号内部双写 */
    private static String csvCell(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    /** 导出结果：正文（不含 BOM）+ 数据行数 */
    public record CsvSheet(String text, int rows) {}

    /**
     * v5.15：工作台的三个「今日」数字（待办 / 已完成 / 已跳过）必须是**任务页同口径**——
     * 所以抽的是同一份 where（含执行侧「我名下 + 本院区抢单池」的收窄），只是不排序、不分页、不回显名字。
     * 两个页面数字对不上是运营最不能接受的一种「各说一套」。
     */
    public long countByStatus(LocalDate shiftDate, String status) {
        Long n = mapper.selectCount(wrapper(shiftDate, null, null, status, null, null));
        return n == null ? 0L : n;
    }

    /** 逾期未执行：班次日期早于今天、仍是 PENDING（执行侧同样只看自己名下的与本院区抢单池） */
    public long countOverdue(LocalDate today) {
        Long n = mapper.selectCount(wrapper(null, null, null, null, today, null));
        return n == null ? 0L : n;
    }

    /**
     * v5.27 交接班小结：把「某一天」的任务摊开，每行给 已完成 / 待执行 / 已跳过，另附「该日之前仍欠多少」。
     * <p>v5.28 多一个维度：`groupBy=slot`（默认，早 / 中 / 晚 / 夜间，另有任务没填时段时补一行「未定」）
     * 或 `groupBy=org`（按院区一行，范围内的院区一个不少，公共池固定排最后）。
     * <p>v5.30 第三个维度 `groupBy=team`：班组挂在人身上（`users.team_name`，V10 加列），行 = 执行侧账号去重后的班组名；
     * 另有「未派单（人还没派）」（`executor_id` 为空）与「执行人未编班组」（`executor_id` 非空但那人没班组）两行兜底。
     * 这三类互斥且并集覆盖全部任务——不多这两行，恒等式就断在「没人派」的那批上。
     * <p>三条口径不变：① 每个格子都复用同一个 `wrapper`——数据范围、执行侧「我名下 + 抢单池」、`mine` 全部沿用，
     * 所以「所有行合计」恒等于同日任务清单 total；② 维度值可能为空（`timeSlot` 没填），空了不能丢——有就补一行，
     * 否则出现「清单 60 条、小结 59 条」这种对不上的账；③ 「欠」用的是 `wrapper(..., today, ...)`，
     * 即班次日期早于今天且仍待执行，与工作台、逾期清单同一个数。
     */
    public Map<String, Object> handover(LocalDate shiftDate, Boolean mine, String groupBy) {
        LocalDate date = shiftDate == null ? LocalDate.now() : shiftDate;
        Long mineFilter = resolveMine(mine, null);
        String group = groupBy == null || groupBy.isBlank() ? "slot" : groupBy.trim();
        if (!"slot".equals(group) && !"org".equals(group) && !"team".equals(group)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "groupBy 只支持 slot（按班次）、org（按院区）或 team（按班组）");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        if ("org".equals(group)) {
            for (Map<String, Object> org : orgs()) {
                long orgId = ((Number) org.get("id")).longValue();
                Map<String, Object> row = groupRow(date, "org", orgId, mineFilter);
                row.put("orgId", orgId);
                row.put("orgName", org.get("name"));
                rows.add(row);
            }
        } else if ("team".equals(group)) {
            Map<String, List<Long>> byTeam = teamUsers();
            Set<Long> known = new HashSet<>();
            for (Map.Entry<String, List<Long>> e : byTeam.entrySet()) {
                List<Long> ids = e.getValue();
                known.addAll(ids);
                rows.add(teamRow(date, e.getKey(), e.getKey(), mineFilter,
                        w -> w.in(CareTask::getExecutorId, ids)));
            }
            // 兜底一：还没派给人的（抢单池）。v5.43 带 `bucket=none`，前端据此把这一行做成可筛
            Map<String, Object> noneRow = teamRow(date, null, TEAM_NONE_ASSIGNEE, mineFilter,
                    w -> w.isNull(CareTask::getExecutorId));
            noneRow.put("bucket", ASSIGNEE_NONE);
            rows.add(noneRow);
            // 兜底二：派给了人、但这个人没编班组（比如管理员自己领了活）。v5.43 带 `bucket=teamless`
            Map<String, Object> teamlessRow = known.isEmpty()
                    ? teamRow(date, null, TEAM_NO_TEAM, mineFilter, w -> w.isNotNull(CareTask::getExecutorId))
                    : teamRow(date, null, TEAM_NO_TEAM, mineFilter,
                            w -> w.isNotNull(CareTask::getExecutorId).notIn(CareTask::getExecutorId, known));
            teamlessRow.put("bucket", ASSIGNEE_TEAM_LESS);
            rows.add(teamlessRow);
        } else {
            for (String slot : SLOT_ORDER) {
                rows.add(groupRow(date, "slot", slot, mineFilter));
            }
            Map<String, Object> 未定 = groupRow(date, "slot", null, mineFilter);
            if (((Number) 未定.get("total")).longValue() > 0) {
                // 只有真有「没填时段」的任务时才补这一行，正常数据下不会出现在页面上
                rows.add(未定);
            }
        }
        Long overdue = mapper.selectCount(wrapper(null, null, null, null, date, null, mineFilter));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("overdue", overdue == null ? 0L : overdue);
        out.put("mine", mineFilter != null);
        out.put("groupBy", group);
        out.put("rows", rows);
        return out;
    }

    /**
     * v5.30 班组目录：本租户「执行侧」账号（同 `executors()` 那套生效期判定）去重后的 `team_name`，
     * 按班组名升序、同班组按账号 id 升序。返回「班组 → 执行人 id 列表」，顺序稳定，页面才不会每次不一样。
     * <p>目录取全（不按数据范围过滤）：范围只收窄每一行的条数，不影响「有哪些班组」——否则范围外的班组会整行消失。
     */
    private Map<String, List<Long>> teamUsers() {
        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select u.id, u.team_name from users u "
                        + "join user_roles ur on ur.tenant_id = u.tenant_id and ur.user_id = u.id "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = u.tenant_id and r.deleted_at is null "
                        + "join role_permissions rp on rp.role_id = r.id "
                        + "join permissions p on p.id = rp.permission_id and p.deleted_at is null "
                        + "where u.tenant_id = ? and u.deleted_at is null and u.status = 1 "
                        + "and p.code = 'data.care.execute' and u.team_name is not null "
                        + "and (ur.effective_from is null or ur.effective_from <= now(3)) "
                        + "and (ur.effective_to is null or ur.effective_to > now(3)) "
                        + "group by u.id, u.team_name order by u.team_name, u.id",
                tenantId);
        Map<String, List<Long>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String team = String.valueOf(r.get("team_name"));
            out.computeIfAbsent(team, k -> new ArrayList<>()).add(num(r.get("id")));
        }
        return out;
    }

    /**
     * 班组下拉目录（v5.33）：本租户「执行侧」班组名，去重后按名字升序（顺序来自 `teamUsers()` 的 SQL 排序）。
     * 只给名字不给人数——人数会随筛选变，下拉里写数字反而误导。一个班组都没有就给空数组。
     */
    public List<String> teams() {
        return new ArrayList<>(teamUsers().keySet());
    }

    /**
     * v5.33 把 `teamName` 解析成「该班组执行人的 id 集合」。null / 空串 / 纯空白 → null（不筛）。
     * 超过 32 字 → 400（与账号接口同一句文案，两处口径不漂移）；目录里没有这个班组 → 400，
     * 不做「给你一张空清单」——空清单会让人以为「这个班组今天真没活」，与「这个班组不存在」混成一件。
     */
    private List<Long> resolveTeam(String teamName) {
        if (teamName == null || teamName.isBlank()) {
            return null;
        }
        String t = teamName.trim();
        if (t.codePointCount(0, t.length()) > 32) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "teamName 最多 32 个字（现在 " + t.codePointCount(0, t.length()) + " 个）");
        }
        List<Long> ids = teamUsers().get(t);
        if (ids == null || ids.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "本租户没有叫「" + t + "」的执行侧班组（班组在账号页维护，先确认这个班组里有人在岗）");
        }
        return ids;
    }

    /** v5.43 派单维度筛选的两个合法值；空 = 不筛 */
    private static final String ASSIGNEE_NONE = "none";
    private static final String ASSIGNEE_TEAM_LESS = "teamless";

    /**
     * v5.43 把 `assignee` 归一成合法值。null / 空串 / 纯空白 → null（不筛）；
     * 只认 `none` 与 `teamless`，其它一律 400 点名（给一张空表会让人以为「这个地方真没活」）。
     */
    private String resolveAssignee(String assignee, boolean hasMine, boolean hasTeam) {
        if (assignee == null || assignee.isBlank()) {
            return null;
        }
        String a = assignee.trim();
        if (!ASSIGNEE_NONE.equals(a) && !ASSIGNEE_TEAM_LESS.equals(a)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "assignee 只支持 none（还没派人）或 teamless（派了人但没编班组）");
        }
        if (hasMine) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "assignee 与 mine 不能同时传：mine 是「执行人 = 我」，assignee=none 是「没有执行人」");
        }
        if (hasTeam) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "assignee 与 teamName 不能同时传：teamless 就是「不在任何班组」，两个一起给没有意义");
        }
        return a;
    }

    /**
     * v5.43 把派单维度落到 where 上。`none` = 执行人为空（抢单池里那些没人接的）；
     * `teamless` = 有执行人、但那个人不在任何「执行侧班组」里（目录为空时退化成「只要有执行人」）。
     * 与交接班那两行兜底桶同一口径——同一个「未派单 / 未编班组」在页面上和清单里必须数得一样。
     */
    private void applyAssignee(LambdaQueryWrapper<CareTask> w, String assignee) {
        if (assignee == null) {
            return;
        }
        if (ASSIGNEE_NONE.equals(assignee)) {
            w.isNull(CareTask::getExecutorId);
            return;
        }
        Set<Long> known = new HashSet<>();
        for (List<Long> ids : teamUsers().values()) {
            known.addAll(ids);
        }
        if (known.isEmpty()) {
            w.isNotNull(CareTask::getExecutorId);
        } else {
            w.isNotNull(CareTask::getExecutorId).notIn(CareTask::getExecutorId, known);
        }
    }

    /**
     * 一行四位数 + `team` / `teamLabel`；`extra` 是这个桶的附加条件（某班组的人 / 没派 / 没编班组） */
    private Map<String, Object> teamRow(LocalDate date, String team, String label, Long mineFilter,
                                       Consumer<LambdaQueryWrapper<CareTask>> extra) {
        long done = countTeam(date, "DONE", mineFilter, extra);
        long pending = countTeam(date, "PENDING", mineFilter, extra);
        long skipped = countTeam(date, "SKIPPED", mineFilter, extra);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("team", team);
        row.put("teamLabel", label);
        row.put("total", done + pending + skipped);
        row.put("done", done);
        row.put("pending", pending);
        row.put("skipped", skipped);
        return row;
    }

    private long countTeam(LocalDate date, String status, Long mineFilter,
                           Consumer<LambdaQueryWrapper<CareTask>> extra) {
        LambdaQueryWrapper<CareTask> w = wrapper(date, null, null, status, null, null, mineFilter);
        if (extra != null) {
            extra.accept(w);
        }
        Long n = mapper.selectCount(w);
        return n == null ? 0L : n;
    }

    /** 一行四位数：`dim=slot` 时 `key` 是班次（null = 没填时段那桶）；`dim=org` 时 `key` 是院区 id（0 = 公共池） */
    private Map<String, Object> groupRow(LocalDate date, String dim, Object key, Long mineFilter) {
        long done = countGroup(date, dim, key, "DONE", mineFilter);
        long pending = countGroup(date, dim, key, "PENDING", mineFilter);
        long skipped = countGroup(date, dim, key, "SKIPPED", mineFilter);
        Map<String, Object> row = new LinkedHashMap<>();
        if ("org".equals(dim)) {
            // orgId / orgName 由调用方补，这里只放四个数
            row.put("total", done + pending + skipped);
            row.put("done", done);
            row.put("pending", pending);
            row.put("skipped", skipped);
            return row;
        }
        row.put("slot", key);
        row.put("total", done + pending + skipped);
        row.put("done", done);
        row.put("pending", pending);
        row.put("skipped", skipped);
        return row;
    }

    private long countGroup(LocalDate date, String dim, Object key, String status, Long mineFilter) {
        Long orgFilter = "org".equals(dim) ? ((Number) key).longValue() : null;
        LambdaQueryWrapper<CareTask> w = wrapper(date, null, null, status, null, orgFilter, mineFilter);
        if ("slot".equals(dim)) {
            if (key == null) {
                w.isNull(CareTask::getTimeSlot);
            } else {
                w.eq(CareTask::getTimeSlot, key);
            }
        }
        Long n = mapper.selectCount(w);
        return n == null ? 0L : n;
    }

    /**
     * v5.24 逾期按院区分布：给逾期清单上方那一行「各院区逾期」用。
     * <p>口径与逾期清单**同源**：同一份 `wrapper(null, null, null, null, before, null)` 先按数据范围收窄，
     * 只换成分组——`select org_id` + `group by org_id` 拿「有逾期的院区」，再逐院区用同一个 wrapper
     * 加 `orgFilter` 数精确条数（院区个数是个位数，几次 count 比在内存里聚合稳）。
     * <p>输出**以目录为底**（`orgs()` 的范围组织 + 公共池），所以「二院区 0 条」也会出现——
     * 这一行的用意见是比较「哪个院区欠得多」，只列非零的话，0 的那个院区会直接消失。
     * 排序：条数降序，同数按 id 升序；「公共池」永远排最后（与下拉一致）。
     */
    public List<Map<String, Object>> overdueByOrg(String beforeDate) {
        OverdueSpec spec = resolveOverdue(null, null, Boolean.TRUE, null, beforeDate);
        LocalDate before = spec.before();
        LambdaQueryWrapper<CareTask> g = wrapper(null, null, null, null, before, null);
        g.select(CareTask::getOrgId);
        g.groupBy(CareTask::getOrgId);
        List<CareTask> groups = mapper.selectList(g);
        Map<Long, Long> counts = new HashMap<>();
        for (CareTask t : groups) {
            Long key = t.getOrgId() == null ? 0L : t.getOrgId();
            Long n = mapper.selectCount(wrapper(null, null, null, null, before, key));
            counts.put(key, n == null ? 0L : n);
        }
        List<Map<String, Object>> base = orgs();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> pool = null;
        for (Map<String, Object> o : base) {
            long id = num(o.get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", o.get("name"));
            m.put("count", counts.getOrDefault(id, 0L));
            if (id == 0L) {
                pool = m;
            } else {
                out.add(m);
            }
        }
        out.sort((a, b) -> {
            long ca = num(a.get("count"));
            long cb = num(b.get("count"));
            if (ca != cb) {
                return Long.compare(cb, ca);
            }
            return Long.compare(num(a.get("id")), num(b.get("id")));
        });
        if (pool != null) {
            out.add(pool);
        }
        return out;
    }

    /** 任务列表的唯一 where 来源：`list` / 两个 count / v5.16 的逾期清单共用，改口径只改这一处 */
    private LambdaQueryWrapper<CareTask> wrapper(LocalDate shiftDate, Long elderId,
                                                 Long executorId, String status,
                                                 LocalDate overdueBefore, Long orgFilter) {
        return wrapper(shiftDate, elderId, executorId, status, overdueBefore, orgFilter, null);
    }

    /**
     * 六参版保留给「内部聚合」（工作台计数、按院区分布）：它们只借逾期口径，不需要「只看我名下」。
     */
    private LambdaQueryWrapper<CareTask> wrapper(LocalDate shiftDate, Long elderId,
                                                 Long executorId, String status,
                                                 LocalDate overdueBefore, Long orgFilter,
                                                 Long mineFilter) {
        return wrapper(shiftDate, elderId, executorId, status, overdueBefore, orgFilter, mineFilter, null);
    }

    /**
     * v5.33 八参版：加 `teamFilter`（某个班组的执行人 id 集合，null = 不筛班组）。
     * 语义是「执行人 ∈ 这个班组的人」，与 `mineFilter`（执行人 = 我）同轴，两个都给就 AND。
     * 传空集合等于不筛：`in(..., 空集)` 的拼装结果随实现漂移（历史坑），这里显式挡掉。
     */
    private LambdaQueryWrapper<CareTask> wrapper(LocalDate shiftDate, Long elderId,
                                                 Long executorId, String status,
                                                 LocalDate overdueBefore, Long orgFilter,
                                                 Long mineFilter, List<Long> teamFilter) {
        LambdaQueryWrapper<CareTask> w = new LambdaQueryWrapper<>();
        if (overdueBefore != null) {
            // 逾期分支：日期只留「早于今天」这一条，状态固定 PENDING（调用方已保证没带互斥参数）
            w.lt(CareTask::getShiftDate, overdueBefore).eq(CareTask::getStatus, "PENDING");
        } else {
            if (shiftDate != null) {
                w.eq(CareTask::getShiftDate, shiftDate);
            }
        }
        if (elderId != null && elderId > 0) {
            w.eq(CareTask::getElderId, elderId);
        }
        // v5.23 院区筛选：0 表示「未指定院区的公共池」，正数按 org_id 精确匹配
        if (orgFilter != null) {
            if (orgFilter == 0L) {
                w.isNull(CareTask::getOrgId);
            } else {
                w.eq(CareTask::getOrgId, orgFilter);
            }
        }
        if (canManage()) {
            if (executorId != null && executorId > 0) {
                w.eq(CareTask::getExecutorId, executorId);
            }
        } else {
            // 执行侧：客户端传什么 executorId 都不算；返回「我名下的」+「待执行且没人认领的」（抢单池）
            // 抢单池只放 PENDING：已跳过/已完成的未指派任务对护理员没有意义
            // 抢单池再按数据范围收窄：只放「本院区」与「未指定院区（org_id 为空）的租户公共池」，
            // 跨院区的任务既看不到、也抢不到（否则机构一多就变成"全院的活都能抢"）
            long me = TenantContext.currentUserIdOrZero();
            DataScope scope = dataScope.current();
            Set<Long> poolOrgs = scope.tenantWide() ? Set.of() : scope.orgIds();
            w.and(x -> x.eq(CareTask::getExecutorId, me)
                    .or(y -> {
                        y.isNull(CareTask::getExecutorId).eq(CareTask::getStatus, "PENDING");
                        if (!scope.tenantWide()) {
                            if (poolOrgs.isEmpty()) {
                                // 空范围（如 CUSTOM 明细漏配）：只剩租户公共池。
                                // 不能走 `in(orgId, 空集合)`——那会让 MP 拼出坏条件或整个忽略过滤，
                                // 结果是"范围空了反而看得更多"或 500，两种都不是我们想要的。
                                y.isNull(CareTask::getOrgId);
                            } else {
                                y.and(z -> z.isNull(CareTask::getOrgId)
                                        .or(z2 -> z2.in(CareTask::getOrgId, poolOrgs)));
                            }
                        }
                    }));
        }
        // 逾期分支已在上面固定 PENDING，这里只在非逾期分支接 status
        if (overdueBefore == null && status != null && !status.isBlank()) {
            w.eq(CareTask::getStatus, status.trim());
        }
        if (mineFilter != null) {
            // v5.26 只看我名下：放在「范围 + 抢单池」的 OR 之后收口，AND 上去就只剩「执行人 = 当前账号」
            w.eq(CareTask::getExecutorId, mineFilter);
        }
        if (teamFilter != null && !teamFilter.isEmpty()) {
            // v5.33 班组筛选：同样收在 OR 之后，AND 上去就只剩「执行人属于这个班组」的那几条
            w.in(CareTask::getExecutorId, teamFilter);
        }
        return w;
    }

    /**
     * 本租户可执行人员目录（派单下拉用）：持有 data.care.execute 且启用的账号。
     * 派单目录同样受数据范围约束——跨院区的护理员不会出现在你的下拉里（除非你的范围是整租户）。
     */
    public List<Map<String, Object>> executors() {
        long tenantId = TenantContext.requireTenantId();
        DataScope scope = dataScope.current();
        List<Map<String, Object>> rows = jdbc.queryForList(
                // v5.48 带上班组名：派单下拉要按院区分组、并把班组写进选项文案（只读展示，不参与派单校验）
                "select u.id, u.username, u.real_name, u.team_name as team_name, ur.org_id as org_id from users u "
                        + "join user_roles ur on ur.tenant_id = u.tenant_id and ur.user_id = u.id "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = u.tenant_id and r.deleted_at is null "
                        + "join role_permissions rp on rp.role_id = r.id "
                        + "join permissions p on p.id = rp.permission_id and p.deleted_at is null "
                        + "where u.tenant_id = ? and u.deleted_at is null and u.status = 1 "
                        + "and p.code = 'data.care.execute' "
                        // v4.2：只有「此刻在生效期」的授权才算执行资格；过期授权不再出现在派单下拉里
                        + "and (ur.effective_from is null or ur.effective_from <= now(3)) "
                        + "and (ur.effective_to is null or ur.effective_to > now(3)) "
                        + "group by u.id, u.username, u.real_name, u.team_name, ur.org_id order by u.id",
                tenantId);

        Map<Long, Map<String, Object>> users = new LinkedHashMap<>();
        Map<Long, Set<Long>> userOrgs = new HashMap<>();
        for (Map<String, Object> row : rows) {
            long uid = num(row.get("id"));
            Map<String, Object> info = new HashMap<>();
            info.put("id", uid);
            info.put("username", row.get("username"));
            info.put("real_name", row.get("real_name"));
            // v5.48：班组名（users.team_name），空串按 null 处理——「没编班组」要能被前端与「有班组」区分开
            Object teamRaw = row.get("team_name");
            String team = teamRaw == null ? null : String.valueOf(teamRaw).trim();
            info.put("teamName", (team == null || team.isEmpty()) ? null : team);
            users.putIfAbsent(uid, info);
            Long orgId = num(row.get("org_id"));
            userOrgs.computeIfAbsent(uid, k -> new HashSet<>()).add(orgId == null ? 0L : orgId);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Object>> e : users.entrySet()) {
            Set<Long> orgs = userOrgs.getOrDefault(e.getKey(), Set.of());
            List<Long> visible = orgs.stream()
                    .filter(o -> o > 0 && scope.allows(o))
                    .sorted()
                    .toList();
            boolean unbound = orgs.stream().allMatch(o -> o <= 0);
            if (!scope.tenantWide() && visible.isEmpty() && !unbound) {
                continue; // 该护理员在别的院区，不给你派
            }
            Long orgId = visible.isEmpty() ? null : visible.get(0);
            Map<String, Object> item = new LinkedHashMap<>(e.getValue());
            item.put("orgId", orgId);
            item.put("orgName", orgId == null ? null : orgName(tenantId, orgId));
            out.add(item);
        }
        return out;
    }

    /**
     * 批量派单（v5.44）：把「未派单」的待执行任务整批派给一个人。
     * 只做「把抢单池里的活分下去」：已有执行人 / 已完成 / 已跳过一律 400 点名，不做「从别人手里夺活」，
     * 也不静默跳过任何一条——先全量校验再写，整批全或无。
     * 派单同时把「没挂院区」的任务落成执行人所在院区（响应里的 `orgMoved` 就是这批里被落院区的条数）。
     * 执行人必须与派单下拉（`GET /care-tasks/executors`）同一份目录算出：本租户、启用、持执行权限、
     * 授权此刻生效、且在你的数据范围内——目录里没有的人，这里也派不出去。
     */
    @Transactional
    public Map<String, Object> bulkAssign(BulkAssignCmd cmd) {
        List<Long> rawIds = cmd == null ? null : cmd.ids();
        if (rawIds == null || rawIds.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "ids 不能为空（一次最多 " + BULK_ASSIGN_MAX + " 条）");
        }
        if (rawIds.size() > BULK_ASSIGN_MAX) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "一次最多派 " + BULK_ASSIGN_MAX + " 条（当前 " + rawIds.size() + " 条）");
        }
        LinkedHashSet<Long> idSet = new LinkedHashSet<>();
        for (Long id : rawIds) {
            if (id == null || id <= 0) {
                throw new BizException(ErrorCode.PARAM_INVALID, "ids 含非法值（" + id + "），整批未派");
            }
            idSet.add(id);
        }
        Long executorId = cmd.executorId();
        if (executorId == null || executorId <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "executorId 不能为空（要派给谁先说清）");
        }
        Map<String, Object> exec = null;
        for (Map<String, Object> e : executors()) {
            if (Long.valueOf(num(e.get("id"))).equals(executorId)) {
                exec = e;
                break;
            }
        }
        if (exec == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "执行人 #" + executorId
                    + " 不在你的派单范围（未启用 / 没有执行权限 / 授权不在生效期 / 在别的院区）");
        }
        String executorName = exec.get("real_name") == null ? ("#" + executorId) : String.valueOf(exec.get("real_name"));
        Long execOrg = exec.get("orgId") == null ? null : num(exec.get("orgId"));

        long tenantId = TenantContext.requireTenantId();
        long me = TenantContext.currentUserIdOrZero();
        DataScope scope = dataScope.current();

        // 先全量校验（一行不合格整批不写），把原因点名到「任务 #id（老人）」
        List<CareTask> targets = new ArrayList<>();
        int orgMoved = 0;
        for (Long id : idSet) {
            CareTask t = mapper.selectById(id);
            if (t == null || t.getDeletedAt() != null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "任务 #" + id + " 不存在，整批未派（要么删掉它，要么重新选）");
            }
            if (!scope.allows(t.getOrgId())) {
                throw new BizException(ErrorCode.FORBIDDEN, "任务 #" + id + " 属于其他院区，不在你的数据范围");
            }
            if (!"PENDING".equals(t.getStatus())) {
                throw new BizException(ErrorCode.PARAM_INVALID, "任务 #" + id + "（" + elderName(tenantId, t.getElderId())
                        + "）状态是「" + statusText(t.getStatus()) + "」，只有「待执行」的能派");
            }
            if (t.getExecutorId() != null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "任务 #" + id + "（" + elderName(tenantId, t.getElderId())
                        + "）已经有执行人（" + userName(tenantId, t.getExecutorId())
                        + "），不能直接夺活；要改派就让原执行人先跳过，或删掉重建");
            }
            if (t.getOrgId() != null && execOrg != null && !t.getOrgId().equals(execOrg)) {
                throw new BizException(ErrorCode.PARAM_INVALID, "任务 #" + id + "（" + elderName(tenantId, t.getElderId())
                        + "）属于院区「" + orgName(tenantId, t.getOrgId()) + "」，执行人在院区「" + orgName(tenantId, execOrg)
                        + "」，跨院区不能直接派（先把任务归到该院区再派）");
            }
            if (t.getOrgId() == null && execOrg != null) {
                orgMoved++;
            }
            targets.add(t);
        }
        for (CareTask t : targets) {
            LambdaUpdateWrapper<CareTask> u = new LambdaUpdateWrapper<CareTask>().eq(CareTask::getId, t.getId())
                    .set(CareTask::getExecutorId, executorId)
                    .set(CareTask::getUpdatedBy, me);
            if (t.getOrgId() == null && execOrg != null) {
                u.set(CareTask::getOrgId, execOrg);
            }
            mapper.update(null, u);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", idSet.size());
        out.put("assigned", targets.size());
        out.put("executorId", executorId);
        out.put("executorName", executorName);
        out.put("orgMoved", orgMoved);
        return out;
    }

    private String userName(long tenantId, long userId) {
        List<String> names = jdbc.queryForList(
                "select real_name from users where tenant_id = ? and id = ? and deleted_at is null",
                String.class, tenantId, userId);
        return names.isEmpty() ? ("#" + userId) : names.get(0);
    }

    private String elderName(long tenantId, long elderId) {
        List<String> names = jdbc.queryForList(
                "select name from elderly_profiles where tenant_id = ? and id = ?",
                String.class, tenantId, elderId);
        return names.isEmpty() ? ("老人 #" + elderId) : names.get(0);
    }

    private static String statusText(String status) {
        if ("DONE".equals(status)) {
            return "已完成";
        }
        if ("SKIPPED".equals(status)) {
            return "已跳过";
        }
        return status;
    }

    public CareTask get(long id) {
        CareTask t = requireTask(id);
        ensureInScope(t);
        fillDisplayNames(List.of(t));
        return t;
    }

    @Transactional
    public CareTask create(Cmd cmd) {
        if (cmd.elderId() == null || cmd.elderId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "elderId 不能为空");
        }
        elderService.requireElder(cmd.elderId());
        if (cmd.shiftDate() == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "shiftDate 不能为空");
        }
        String content = requireText(cmd.content(), "content", 1, 255);
        String slot = cmd.timeSlot() == null || cmd.timeSlot().isBlank() ? null
                : checkEnum(cmd.timeSlot(), SLOTS, "timeSlot", null);
        if (cmd.planId() != null && cmd.planId() > 0) {
            if (planMapper.selectById(cmd.planId()) == null) {
                throw new BizException(ErrorCode.NOT_FOUND, "照护计划不存在");
            }
        }

        CareTask t = new CareTask();
        long tenantId = TenantContext.requireTenantId();
        t.setTenantId(tenantId);
        t.setPlanId(cmd.planId());
        t.setElderId(cmd.elderId());
        t.setExecutorId(cmd.executorId());
        t.setOrgId(resolveOrgId(tenantId, cmd.executorId(), cmd.orgId()));
        t.setShiftDate(cmd.shiftDate());
        t.setTimeSlot(slot);
        t.setContent(content);
        t.setStatus("PENDING");
        t.setIdempotencyKey(cmd.idempotencyKey() == null || cmd.idempotencyKey().isBlank()
                ? deriveKey(cmd.planId(), cmd.elderId(), cmd.shiftDate(), slot, content)
                : requireText(cmd.idempotencyKey(), "idempotencyKey", 1, 64));
        t.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            mapper.insert(t);
        } catch (DuplicateKeyException e) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "任务已存在（同一计划/老人/日期/时段/内容的幂等键重复）");
        }
        fillDisplayNames(List.of(t));
        return t;
    }

    /** 接单：无人执行的任务认领到自己。CAS 更新，两人同时点只有一个成功。 */
    @Transactional
    public CareTask claim(long id) {
        CareTask t = requireTask(id);
        if (!dataScope.current().allows(t.getOrgId())) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "该任务属于其他院区，不在你的数据范围（orgId=" + t.getOrgId() + "）");
        }
        if (!"PENDING".equals(t.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有待执行任务可以接单，当前状态：" + t.getStatus());
        }
        long me = TenantContext.currentUserIdOrZero();
        if (t.getExecutorId() != null) {
            if (t.getExecutorId() == me) {
                return t;
            }
            throw new BizException(ErrorCode.FORBIDDEN, "该任务已由他人接单（执行人 id=" + t.getExecutorId() + "）");
        }
        if (me <= 0) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "当前请求没有登录用户");
        }
        // isNull 是并发防线：同时两人接单，只有一条 update 生效
        LambdaUpdateWrapper<CareTask> u = new LambdaUpdateWrapper<CareTask>().eq(CareTask::getId, id)
                .isNull(CareTask::getExecutorId)
                .set(CareTask::getExecutorId, me)
                .set(CareTask::getUpdatedBy, me);
        int n = mapper.update(null, u);
        if (n == 0) {
            throw new BizException(ErrorCode.FORBIDDEN, "该任务刚被他人接单");
        }
        CareTask claimed = mapper.selectById(id);
        fillDisplayNames(List.of(claimed));
        return claimed;
    }

    /** 完成任务：生成护理记录 + 回填 record_id / done_at / status=DONE，同一事务。 */
    @Transactional
    public CareTask done(long id, DoneCmd cmd) {
        CareTask t = requireTask(id);
        ensureMyTask(t);
        if (!"PENDING".equals(t.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有待执行任务可以完成，当前状态：" + t.getStatus());
        }
        StringBuilder content = new StringBuilder(t.getContent());
        if (cmd != null && cmd.note() != null && !cmd.note().isBlank()) {
            content.append("；").append(cmd.note().trim());
        }
        String source = cmd == null || cmd.source() == null || cmd.source().isBlank()
                ? "WEB" : checkEnum(cmd.source(), SOURCES, "source", "WEB");
        CareRecord r = recordService.create(new CareRecordService.Cmd(
                t.getElderId(), t.getId(), TenantContext.currentUserIdOrZero(), t.getOrgId(),
                t.getShiftDate(), cmd == null ? null : cmd.category(), content.toString(),
                cmd == null ? null : cmd.attachments(), source));

        LambdaUpdateWrapper<CareTask> u = new LambdaUpdateWrapper<CareTask>().eq(CareTask::getId, id)
                .set(CareTask::getStatus, "DONE")
                .set(CareTask::getDoneAt, LocalDateTime.now())
                .set(CareTask::getRecordId, r.getId())
                .set(CareTask::getUpdatedBy, TenantContext.currentUserIdOrZero());
        mapper.update(null, u);
        CareTask out = mapper.selectById(id);
        fillDisplayNames(List.of(out));
        return out;
    }

    @Transactional
    public CareTask skip(long id) {
        CareTask t = requireTask(id);
        ensureMyTask(t);
        if (!"PENDING".equals(t.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有待执行任务可以跳过，当前状态：" + t.getStatus());
        }
        LambdaUpdateWrapper<CareTask> u = new LambdaUpdateWrapper<CareTask>().eq(CareTask::getId, id)
                .set(CareTask::getStatus, "SKIPPED")
                .set(CareTask::getUpdatedBy, TenantContext.currentUserIdOrZero());
        mapper.update(null, u);
        return mapper.selectById(id);
    }

    @Transactional
    public void delete(long id) {
        requireTask(id);
        mapper.deleteById(id);
    }

    public CareTask requireTask(long id) {
        CareTask t = mapper.selectById(id);
        if (t == null || t.getDeletedAt() != null) {
            throw new BizException(ErrorCode.NOT_FOUND, "照护任务不存在");
        }
        return t;
    }

    /**
     * 任务归属院区：显式指定 > 执行人绑定的组织 > 建单人绑定的组织 > 留空（租户公共池）。
     * 落地到这里而不是让前端传，避免前端漏传把任务落成"全院可见"。
     */
    private Long resolveOrgId(long tenantId, Long executorId, Long explicitOrgId) {
        if (explicitOrgId != null && explicitOrgId > 0) {
            return explicitOrgId;
        }
        if (executorId != null && executorId > 0) {
            Long org = dataScope.primaryOrgOfUser(tenantId, executorId);
            if (org != null) {
                return org;
            }
        }
        long me = TenantContext.currentUserIdOrZero();
        return me > 0 ? dataScope.primaryOrgOfUser(tenantId, me) : null;
    }

    /** 补齐展示字段：院区名称（org_id 为空则留空，表示租户公共池）与执行人姓名 */
    private void fillDisplayNames(List<CareTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        Long tenantId = TenantContext.currentTenantIdOrNull();
        if (tenantId == null) {
            return;
        }
        Set<Long> orgIds = new HashSet<>();
        Set<Long> executorIds = new HashSet<>();
        for (CareTask t : tasks) {
            if (t.getOrgId() != null) {
                orgIds.add(t.getOrgId());
            }
            if (t.getExecutorId() != null && t.getExecutorId() > 0) {
                executorIds.add(t.getExecutorId());
            }
        }
        Map<Long, String> orgNames = new HashMap<>();
        for (Long id : orgIds) {
            String name = orgName(tenantId, id);
            if (name != null) {
                orgNames.put(id, name);
            }
        }
        Map<Long, String> userNames = new HashMap<>();
        for (Long id : executorIds) {
            List<String> names = jdbc.queryForList(
                    "select real_name from users where tenant_id = ? and id = ? and deleted_at is null",
                    String.class, tenantId, id);
            if (!names.isEmpty()) {
                userNames.put(id, names.get(0));
            }
        }
        LocalDate today = LocalDate.now();
        for (CareTask t : tasks) {
            if (t.getOrgId() != null) {
                t.setOrgName(orgNames.get(t.getOrgId()));
            }
            if (t.getExecutorId() != null) {
                t.setExecutorName(userNames.get(t.getExecutorId()));
            }
            // v5.19：逾期天数由服务端算（口径与 overdue=true 一致：PENDING 且班次日期早于今天）。
            // 前端只拿来显示「逾期 3 天」，不自己减日期——否则手机时区、系统时钟一变，列表与卡片就对不上。
            if ("PENDING".equals(t.getStatus()) && t.getShiftDate() != null && t.getShiftDate().isBefore(today)) {
                t.setOverdueDays(java.time.temporal.ChronoUnit.DAYS.between(t.getShiftDate(), today));
            }
        }
    }

    private String orgName(long tenantId, long orgId) {
        List<String> names = jdbc.queryForList(
                "select name from organizations where tenant_id = ? and id = ? and deleted_at is null",
                String.class, tenantId, orgId);
        return names.isEmpty() ? null : names.get(0);
    }

    private static long num(Object o) {
        if (o == null) {
            return 0L;
        }
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static boolean canManage() {
        return TenantContext.hasPerm(P_MANAGE);
    }

    /** 读可见：先看院区，再看是不是别人已接的单；未指派的可看（属于抢单池，点进去才能接单） */
    private void ensureInScope(CareTask t) {
        if (canManage()) {
            return;
        }
        if (!dataScope.current().allows(t.getOrgId())) {
            throw new BizException(ErrorCode.FORBIDDEN, "该任务属于其他院区，不在你的数据范围");
        }
        long me = TenantContext.currentUserIdOrZero();
        if (t.getExecutorId() != null && t.getExecutorId() != me) {
            throw new BizException(ErrorCode.FORBIDDEN, "该任务由他人执行，不在你的范围");
        }
    }

    /** 写执行：必须是自己名下；未指派要先接单 */
    private static void ensureMyTask(CareTask t) {
        if (canManage()) {
            return;
        }
        long me = TenantContext.currentUserIdOrZero();
        if (t.getExecutorId() == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "这条任务还没人执行，请先接单");
        }
        if (t.getExecutorId() != me) {
            throw new BizException(ErrorCode.FORBIDDEN, "该任务不在你的执行范围（由他人执行）");
        }
    }

    private static String deriveKey(Long planId, Long elderId, LocalDate date, String slot, String content) {
        String raw = (planId == null ? "-" : planId) + "|" + elderId + "|" + date + "|"
                + (slot == null ? "-" : slot) + "|" + content;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return "T-" + HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8))).substring(0, 40);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL, "幂等键生成失败");
        }
    }

    private static String checkEnum(String v, Set<String> allowed, String field, String dft) {
        if (v == null || v.isBlank()) {
            if (dft == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
            }
            return dft;
        }
        String t = v.trim();
        if (!allowed.contains(t)) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 取值非法：" + t);
        }
        return t;
    }

    private static String requireText(String v, String field, int min, int max) {
        if (v == null || v.trim().length() < min) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
        }
        String t = v.trim();
        if (t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 超长（最多 " + max + "）");
        }
        return t;
    }

    public record Cmd(Long planId, Long elderId, Long executorId, Long orgId, LocalDate shiftDate,
                      String timeSlot, String content, String idempotencyKey) {
    }

    public record DoneCmd(String note, String category, Object attachments, String source) {
    }

    /** v5.44 批量派单：ids 是任务 id 列表（重复 id 会去重），executorId 是派给谁 */
    public record BulkAssignCmd(List<Long> ids, Long executorId) {
    }
}
