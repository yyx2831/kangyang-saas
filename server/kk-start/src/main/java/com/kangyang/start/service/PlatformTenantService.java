package com.kangyang.start.service;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.auth.PermService;
import com.kangyang.core.auth.TokenVersionService;
import com.kangyang.core.cache.CacheEpochService;
import com.kangyang.core.scope.EntitlementService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 平台运营侧租户管理：总览、启停、开通。
 *
 * <p>{@code tenants} 是平台表（无 {@code tenant_id} 列），查询直接用 JdbcTemplate，不走租户行级过滤；
 * 访问控制由拦截器保证：只有 {@code plt=1} 的平台 token 能到 {@code /api/v1/platform/**}。</p>
 *
 * <p>状态口径与 {@code users.status} 不同：{@code tenants.status} 是 0 停用 / 1 正常 / 2 过期，
 * 三者都会影响租户侧登录（见 {@code AuthService#login}）。</p>
 *
 * <p>开通租户是一次事务内的六步：租户行 → 顶层组织 → 机构管理员角色 → 授权权限点 → 管理员账号 →
 * 用户-角色绑定。任何一步失败整体回滚——半开的租户（有账号但没权限点）比开不出来更难排查。</p>
 */
@Service
public class PlatformTenantService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final Pattern TENANT_CODE = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_.-]{3,64}$");
    private static final Set<String> TENANT_TYPES = Set.of("GROUP", "ORG");
    private static final String ADMIN_ROLE_CODE = "ORG_ADMIN";
    private static final String ADMIN_ROLE_NAME = "机构管理员";
    /**
     * 开通时默认套餐：PRO（8 项全含）。选它是因为「开通 → 建档 → 评估 → 派单 → 护理员执行」这条主线
     * 要能立刻跑通；BASIC（4 项，不含用户/角色/照护）留给受限演示和降配场景。
     */
    private static final String DEFAULT_PLAN_CODE = "PRO";
    /**
     * 机构管理员开通时默认拿到的 7 个管理面权限点。
     * 与 DEMO/T2 的 ORG_ADMIN 授权一致，不含护理员执行权限 {@code data.care.execute}（那是给 CARE_STAFF 的）。
     */
    private static final List<String> ADMIN_PERM_CODES = List.of(
            "core.user.manage", "core.role.manage", "data.elder.manage", "data.bed.manage",
            "data.assess.manage", "data.consent.manage", "data.care.manage");
    /** 初始密码字符集：去掉 0/O/1/l/I 这类易混字符，运营要口头/短信转述时不至于出错 */    private static final char[] PWD_ALPHABET =
            "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final EntitlementService entitlementService;
    private final TokenVersionService tokenVersionService;
    private final PermService permService;
    private final CacheEpochService cacheEpochs;

    public PlatformTenantService(JdbcTemplate jdbc, PasswordEncoder encoder, EntitlementService entitlementService,
                                 TokenVersionService tokenVersionService, PermService permService,
                                 CacheEpochService cacheEpochs) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.entitlementService = entitlementService;
        this.tokenVersionService = tokenVersionService;
        this.permService = permService;
        this.cacheEpochs = cacheEpochs;
    }

    public PageResult<Map<String, Object>> list(long page, long size, String keyword, Integer status) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        StringBuilder where = new StringBuilder(" where t.deleted_at is null");
        List<Object> args = new ArrayList<>();
        if (keyword != null && !keyword.isBlank()) {
            where.append(" and (t.code like ? or t.name like ?)");
            args.add("%" + keyword.trim() + "%");
            args.add("%" + keyword.trim() + "%");
        }
        if (status != null) {
            where.append(" and t.status = ?");
            args.add(status);
        }
        // 订阅左连：同一租户 ACTIVE/GRACE 至多一条（uniq_sub_active 保证），不会放大行数
        String join = " from tenants t"
                + " left join tenant_subscriptions s on s.tenant_id = t.id"
                + "   and s.status in ('ACTIVE','GRACE') and s.deleted_at is null"
                + " left join plans pl on pl.id = s.plan_id and pl.deleted_at is null";
        Long total = jdbc.queryForObject("select count(*) from tenants t" + where,
                Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                // status 是 tinyint(1)，Connector/J 会映射成 Boolean；在 SQL 里转成整数，别让 0/2 变成 false/true
                "select t.id, t.code, t.name, t.short_name, t.type, cast(t.status as signed) as status, "
                        + "t.expire_at, t.remark, t.created_at, t.updated_at, "
                        + "s.id as sub_id, s.status as sub_status, s.start_at as sub_start_at, s.end_at as sub_end_at, "
                        + "pl.code as plan_code, pl.name as plan_name" + join + where
                        + " order by t.id limit ? offset ?",
                pageArgs.toArray());
        return new PageResult<>(total == null ? 0 : total, p, s, rows.stream().map(PlatformTenantService::toVo).toList());
    }

    public Map<String, Object> get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select t.id, t.code, t.name, t.short_name, t.type, cast(t.status as signed) as status, "
                        + "t.expire_at, t.remark, t.created_at, t.updated_at, "
                        + "s.id as sub_id, s.status as sub_status, s.start_at as sub_start_at, s.end_at as sub_end_at, "
                        + "pl.code as plan_code, pl.name as plan_name"
                        + " from tenants t"
                        + " left join tenant_subscriptions s on s.tenant_id = t.id"
                        + "   and s.status in ('ACTIVE','GRACE') and s.deleted_at is null"
                        + " left join plans pl on pl.id = s.plan_id and pl.deleted_at is null"
                        + " where t.id = ? and t.deleted_at is null", id);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND, "租户不存在：" + id);
        }
        return toVo(rows.get(0));
    }

    /**
     * 套餐目录（平台开通表单用）：只返回启用的套餐，附带功能数与功能名称，运营能一眼看出两档差在哪。
     */
    public List<Map<String, Object>> listPlans() {
        List<Map<String, Object>> plans = jdbc.queryForList(
                "select p.id, p.code, p.name, p.price_monthly from plans p"
                        + " where p.deleted_at is null and p.status = 1 order by p.id");
        List<Map<String, Object>> out = new ArrayList<>(plans.size());
        for (Map<String, Object> plan : plans) {
            long planId = ((Number) plan.get("id")).longValue();
            List<Map<String, Object>> features = jdbc.queryForList(
                    "select pf.feature_code as code, coalesce(f.name, pf.feature_code) as name"
                            + " from plan_features pf left join feature_catalog f"
                            + "   on f.code = pf.feature_code and f.deleted_at is null"
                            + " where pf.plan_id = ? order by pf.feature_code",
                    planId);
            Map<String, Object> vo = new LinkedHashMap<>();
            vo.put("code", plan.get("code"));
            vo.put("name", plan.get("name"));
            vo.put("priceMonthly", plan.get("price_monthly"));
            vo.put("featureCount", features.size());
            vo.put("features", features);
            out.add(vo);
        }
        return out;
    }

    /**
     * 功能目录：权益覆盖表单的功能下拉数据源。
     * 与套餐目录分开：套餐是「整档」，这里是「单项」，运营给某家多开一项时选的是后者。
     */
    public List<Map<String, Object>> listFeatures() {
        return jdbc.queryForList(
                "select code, name, category from feature_catalog "
                        + "where deleted_at is null and status = 1 order by id");
    }

    /** 启停/置过期：0 停用 / 1 正常 / 2 过期。停用后该租户侧所有账号登录一律 403。 */
    /**
     * 列表与导出共用同一份筛选（v4.8）：抽出来之后，页面上的「共 N 条」和导出文件里的行数只有一份口径，
     * 不会出现「页面 96 条、导出 120 条」这种对不上账的情况。
     */
    private record Cond(String where, List<Object> args) {
    }

    private static Cond auditCond(String action, String result, String from, String to, Boolean targetDead) {
        StringBuilder where = new StringBuilder(" where tenant_id = 0");
        List<Object> args = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            where.append(" and action like ?");
            args.add("%" + action.trim() + "%");
        }
        if (result != null && !result.isBlank()) {
            where.append(" and result = ?");
            args.add(result.trim().toUpperCase());
        }
        LocalDate fromDate = parseDay(from);
        LocalDate toDate = parseDay(to);
        if (fromDate != null) {
            where.append(" and created_at >= ?");
            args.add(Timestamp.valueOf(fromDate.atStartOfDay()));
        }
        if (toDate != null) {
            where.append(" and created_at < ?");
            args.add(Timestamp.valueOf(toDate.plusDays(1).atStartOfDay()));
        }
        if (Boolean.TRUE.equals(targetDead)) {
            where.append(" and ").append(DEAD_TARGET_COND);
        }
        return new Cond(where.toString(), args);
    }

    /**
     * 平台通道的审计日志：只查 {@code tenant_id = 0} 的行——平台操作写进去的就是这个值，
     * 租户侧操作（tenant_id 为真实租户）不在平台台面上出现，运营看不到别人机构内部的操作明细。
     *
     * <p>时间区间按「天」给：{@code to} 当天包含（内部按次日 0 点开区间），避免运营填了今天却查不到今天的记录。</p>
     */
    public PageResult<Map<String, Object>> auditLogs(long page, long size, String action, String result,
                                                     String from, String to, Boolean targetDead) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        Cond c = auditCond(action, result, from, to, targetDead);
        String where = c.where;
        List<Object> args = c.args;

        Long total = jdbc.queryForObject("select count(*) from audit_logs" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, action, module_code, resource_type, resource_id, operator_name, result, ip, trace_id,"
                        + " after_digest, created_at"
                        + " from audit_logs" + where + " order by id desc limit ? offset ?",
                pageArgs.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        List<Long> targetIds = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Long tid = tenantTargetOf(r.get("resource_type"), r.get("resource_id"));
            if (tid != null) {
                targetIds.add(tid);
            }
        }
        Map<Long, Map<String, Object>> tenants = loadTenantStates(targetIds);
        for (Map<String, Object> r : rows) {
            Map<String, Object> vo = new LinkedHashMap<>();
            vo.put("id", r.get("id"));
            vo.put("action", r.get("action"));
            vo.put("moduleCode", r.get("module_code"));
            vo.put("resourceType", r.get("resource_type"));
            vo.put("resourceId", r.get("resource_id"));
            vo.put("operatorName", r.get("operator_name"));
            vo.put("result", r.get("result"));
            vo.put("ip", r.get("ip"));
            vo.put("traceId", r.get("trace_id"));
            // 明细（v5.7）：目前只有登录锁定事件（auth.login.lock）往 after_digest 写结构化摘要，
            // 其余动作没有差异摘要 → 返回 null，页面按「—」显示。导出 CSV 不加这一列（12 列口径不变）。
            // 明细（v5.7）：目前只有登录锁定事件（auth.login.lock）往 after_digest 写结构化摘要，
            // 其余动作没有差异摘要 → 返回 null，页面按「—」显示。导出 CSV 不加这一列（12 列口径不变）。
            vo.put("detail", detailOf(r.get("after_digest")));
            vo.put("createdAt", format(r.get("created_at"), TS));
            Long tid = tenantTargetOf(r.get("resource_type"), r.get("resource_id"));
            if (tid != null) {
                Map<String, Object> t = tenants.get(tid);
                Map<String, Object> target = new LinkedHashMap<>();
                target.put("tenantId", tid);
                target.put("code", t == null ? null : t.get("code"));
                target.put("name", t == null ? null : t.get("name"));
                target.put("state", stateOf(t));
                vo.put("target", target);
            }
            out.add(vo);
        }
        return new PageResult<>(total == null ? 0 : total, p, s, out);
    }

    /**
     * 死语境判定（v4.7）：只认**持久状态**——已删除、或状态不是 1（停用 0 / 过期 2），
     * 外加「记录指向的租户已经不存在」。
     *
     * <p>刻意不把「{@code expire_at} 已过但 status 还是 1」算进来：那是**时间流逝**造成的失效，
     * 同一条记录今天查是死语境、明天整理过期后又被算成「另一个死法」，运营每次都看到不一样的集合，
     * 反而查不清「这家机构是怎么被停掉的」。到期清扫会把它落成 status=2，届时自然进这个集合。</p>
     */
    private static final String DEAD_TARGET_COND =
            "resource_type = 'tenant' and resource_id is not null and ("
                    + "resource_id in (select cast(t.id as char) from tenants t"
                    + "   where t.deleted_at is not null or cast(t.status as signed) <> 1)"
                    + " or resource_id not in (select cast(t2.id as char) from tenants t2))";

    /**
     * 审计明细（v5.7）：把 {@code after_digest} 的<b>原文</b>透给页面（字符串，不是对象）。
     *
     * <p>为什么给字符串而不在这里解析成对象：本模块没有 JSON 库依赖（{@code kk-core} 也没有），
     * 而前端本来就要 {@code JSON.parse}。后端只负责「这一行有没有明细」，把「明细怎么显示」留给页面——
     * 少一个依赖，也少一处「后端解析失败就静默变 null」的分歧点。</p>
     */
    private static String detailOf(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = raw instanceof byte[] bytes ? new String(bytes) : String.valueOf(raw);
        return text.isBlank() ? null : text;
    }

    /** 一条审计行指向的租户 id：只有 {@code resource_type='tenant'} 且 id 是纯数字才算，其余返回 null。 */
    private static Long tenantTargetOf(Object resourceType, Object resourceId) {
        if (resourceType == null || resourceId == null
                || !"tenant".equalsIgnoreCase(String.valueOf(resourceType).trim())) {
            return null;
        }
        String raw = String.valueOf(resourceId).trim();
        if (raw.isEmpty() || raw.length() > 18 || !raw.chars().allMatch(Character::isDigit)) {
            return null;
        }
        return Long.valueOf(raw);
    }

    /** 批量取租户当前状态：一次 {@code in} 查询，不许逐行查（列表一页 200 行就是 200 次）。 */
    private Map<Long, Map<String, Object>> loadTenantStates(List<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        StringBuilder sql = new StringBuilder(
                "select id, code, name, cast(status as signed) as status, deleted_at from tenants where id in (");
        for (int i = 0; i < ids.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(")");
        for (Map<String, Object> r : jdbc.queryForList(sql.toString(), ids.toArray())) {
            out.put(((Number) r.get("id")).longValue(), r);
        }
        return out;
    }

    /** 状态四档：已删除 → 已停用 → 已过期 → 正常；查不到租户行 = 已不存在（MISSING）。 */
    private static String stateOf(Map<String, Object> tenant) {
        if (tenant == null) {
            return "MISSING";
        }
        if (tenant.get("deleted_at") != null) {
            return "DELETED";
        }
        Object st = tenant.get("status");
        int status = st instanceof Number n ? n.intValue() : 1;
        if (status == 0) {
            return "DISABLED";
        }
        return status == 2 ? "EXPIRED" : "NORMAL";
    }

    /** 单份导出最多多少行（v4.8）：审计表是全平台留 6 年的记录，不设上限一次能把内存和 Excel 一起拖死 */
    private static final int EXPORT_MAX = 2000;

    /**
     * 审计导出 CSV（v4.8）：与页面同一份筛选（action / result / from / to / targetDead），
     * 一行 = 一条审计记录，按 id 倒序（最近的在最上面），单次最多 {@link #EXPORT_MAX} 条。
     *
     * <p>特意**不分页**：交给同事或留档时要的是一份能直接用 Excel 打开、能按「对象机构」排序过滤的表，
     * 分十几页点下载拼起来没有意义。超过上限时尾注写明「已截断，请缩小日期区间」，而不是静默截断。</p>
     */
    public String auditLogsCsv(String action, String result, String from, String to, Boolean targetDead) {
        Cond c = auditCond(action, result, from, to, targetDead);
        Long total = jdbc.queryForObject("select count(*) from audit_logs" + c.where, Long.class, c.args.toArray());
        Object[] args = new Object[c.args.size() + 1];
        for (int i = 0; i < c.args.size(); i++) {
            args[i] = c.args.get(i);
        }
        args[args.length - 1] = EXPORT_MAX;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, action, module_code, resource_type, resource_id, operator_name, result, ip, trace_id, created_at"
                        + " from audit_logs" + c.where + " order by id desc limit ?", args);
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Long tid = tenantTargetOf(r.get("resource_type"), r.get("resource_id"));
            if (tid != null) {
                ids.add(tid);
            }
        }
        Map<Long, Map<String, Object>> tenants = loadTenantStates(ids);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("ID,时间,动作,结果,操作人,对象机构ID,对象机构编码,对象机构名称,对象状态,IP,链路号,模块\n");
        for (Map<String, Object> r : rows) {
            Long tid = tenantTargetOf(r.get("resource_type"), r.get("resource_id"));
            Map<String, Object> t = tid == null ? null : tenants.get(tid);
            sb.append(csvCell(r.get("id"))).append(',')
                    .append(csvCell(format(r.get("created_at"), TS))).append(',')
                    .append(csvCell(r.get("action"))).append(',')
                    .append(csvCell(r.get("result"))).append(',')
                    .append(csvCell(r.get("operator_name"))).append(',')
                    .append(csvCell(tid)).append(',')
                    .append(csvCell(t == null ? null : t.get("code"))).append(',')
                    .append(csvCell(t == null ? null : t.get("name"))).append(',')
                    .append(csvCell(tid == null ? null : stateOf(t))).append(',')
                    .append(csvCell(r.get("ip"))).append(',')
                    .append(csvCell(r.get("trace_id"))).append(',')
                    .append(csvCell(r.get("module_code"))).append('\n');
        }
        long n = total == null ? 0 : total;
        sb.append("# 筛选：").append(describeAuditFilter(action, result, from, to, targetDead)).append('\n');
        sb.append("# 匹配共 ").append(n).append(" 条，按 id 倒序导出前 ").append(rows.size()).append(" 条");
        if (n > rows.size()) {
            sb.append("（**已截断**：单次最多 ").append(EXPORT_MAX).append(" 条，请把日期区间缩窄后分批导出）");
        }
        sb.append('\n');
        sb.append("# 对象状态五档：NORMAL 正常 / DISABLED 已停用 / EXPIRED 已过期 / DELETED 已删除 / MISSING 记录指向的机构已不存在\n");
        sb.append("# v4.7 之前的旧记录没有对象 id，对象三列为空——这是历史缺口，不是漏查\n");
        return sb.toString();
    }

    /** 导出文件名：带区间与「只看失效」标记，便于多份并存 */
    public String auditExportFileName(String from, String to, Boolean targetDead) {
        LocalDate fromDate = parseDay(from);
        LocalDate toDate = parseDay(to);
        String span = fromDate == null && toDate == null
                ? "all"
                : (fromDate == null ? "start" : fromDate.format(DAY)) + "-" + (toDate == null ? "now" : toDate.format(DAY));
        return "platform-audit-" + span + (Boolean.TRUE.equals(targetDead) ? "-dead" : "") + ".csv";
    }

    /** 筛选条件的人话描述：写进 CSV 尾注，让拿到文件的人知道这是一份筛过的表，不是全量 */
    private static String describeAuditFilter(String action, String result, String from, String to,
                                              Boolean targetDead) {
        List<String> parts = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            parts.add("动作含「" + action.trim() + "」");
        }
        if (result != null && !result.isBlank()) {
            parts.add("结果 = " + result.trim().toUpperCase());
        }
        String f = parseDay(from) == null ? "不限" : from.trim();
        String t = parseDay(to) == null ? "不限" : to.trim();
        parts.add("日期 " + f + " 至 " + t);
        if (Boolean.TRUE.equals(targetDead)) {
            parts.add("只看对象机构已失效");
        }
        return String.join("、", parts);
    }

    /** CSV 单元格：含逗号 / 双引号 / 换行时用双引号包裹并把内部引号翻倍（动作名与机构名都要能安全通过） */
    private static String csvCell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /**
     * 死语境汇总（v4.7）：审计台上还有多少条记录指向已失效的机构、分别是哪几家。
     *
     * <p>只扫**平台通道**（{@code tenant_id = 0}）里带对象 id 的租户类动作；{@code platform.login} 这类
     * 对象是平台主体的行不掺进来。{@code limit} 限制「列出来的机构数」，{@code deadRows} 是总数，
     * 两者不相等说明还有更多死语境机构没列出来。</p>
     */
    public Map<String, Object> auditDeadSummary(int limit) {
        int cap = Math.min(Math.max(limit, 1), 200);
        Long deadRows = jdbc.queryForObject(
                "select count(*) from audit_logs where tenant_id = 0 and " + DEAD_TARGET_COND, Long.class);
        List<Map<String, Object>> groups = jdbc.queryForList(
                "select resource_id as rid, count(*) as cnt, max(created_at) as last_at from audit_logs"
                        + " where tenant_id = 0 and " + DEAD_TARGET_COND
                        + " group by resource_id order by max(created_at) desc limit ?", cap);
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> g : groups) {
            Long id = tenantTargetOf("tenant", g.get("rid"));
            if (id != null) {
                ids.add(id);
            }
        }
        Map<Long, Map<String, Object>> tenants = loadTenantStates(ids);
        List<Map<String, Object>> targets = new ArrayList<>(groups.size());
        for (Map<String, Object> g : groups) {
            Long id = tenantTargetOf("tenant", g.get("rid"));
            if (id == null) {
                continue;
            }
            Map<String, Object> t = tenants.get(id);
            Map<String, Object> vo = new LinkedHashMap<>();
            vo.put("tenantId", id);
            vo.put("code", t == null ? null : t.get("code"));
            vo.put("name", t == null ? null : t.get("name"));
            vo.put("state", stateOf(t));
            vo.put("auditCount", g.get("cnt"));
            vo.put("lastAuditAt", format(g.get("last_at"), TS));
            targets.add(vo);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deadRows", deadRows == null ? 0L : deadRows);
        out.put("deadTargetCount", targets.size());
        out.put("targetsTruncated", groups.size() >= cap);
        out.put("limit", cap);
        out.put("targets", targets);
        out.put("scannedAt", LocalDateTime.now().format(TS));
        return out;
    }

    public Map<String, Object> updateStatus(long id, int status, String remark) {
        if (status != 0 && status != 1 && status != 2) {
            throw new BizException(ErrorCode.PARAM_INVALID, "status 只能是 0 停用 / 1 正常 / 2 过期");
        }
        Map<String, Object> tenant = get(id);
        int old = ((Number) tenant.get("status")).intValue();
        jdbc.update("update tenants set status = ?, remark = coalesce(?, remark), updated_by = ?, "
                        + "updated_at = current_timestamp(3) where id = ? and deleted_at is null",
                status, remark, TenantContext.currentUserIdOrZero(), id);
        // v3.4：停用/置过期立刻吊销该租户全部 token，否则「平台把人停了、手上 token 还能用 2 小时」。
        // 恢复(1)不 bump：恢复语义就是让原会话接着用；要强制重登用 revoke-tokens。
        if (status == 0 || status == 2) {
            tokenVersionService.bumpTenant(id);
        }
        // 三种状态都要清缓存：停用期间会有请求把 ok=false 条目写进缓存（TTL 60s），
        // 恢复后不清就会「已恢复但仍 401」——冒烟里恢复 T2 后立刻登录就撞上了这个窗口。
        tokenVersionService.invalidateTenant(id);
        Map<String, Object> now = get(id);
        now.put("previousStatus", old);
        return now;
    }

    /**
     * 手动吊销一个租户的全部 token（v3.4）：状态不变、只作废已签发的 JWT。
     * 适用「怀疑 token 泄露 / 权限点被调整 / 交接要清场」，比改状态更轻。
     */
    public Map<String, Object> revokeTokens(long id) {
        get(id); // 不存在直接 404，避免对脏 id +1
        long version = tokenVersionService.bumpTenant(id);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("tenantId", id);
        out.put("tokenVersion", version);
        out.put("revoked", true);
        return out;
    }

    /**
     * 换套餐 / 续约：只改订阅，不动租户状态。
     *
     * <p>换套餐是<b>原地改 {@code plan_id}</b>而不是「关旧开新」：{@code uniq_sub_active} 只允许同一租户
     * 一条 ACTIVE/GRACE 订阅，关旧开新会在同一事务里出现「先是零条」的窗口，也会把「什么时候换的档」
     * 打散到多条记录。这里保留一行、改字段，变更时间落 {@code updated_at}；要完整换档历史以后单开
     * {@code subscription_change_log} 更干净。</p>
     *
     * <p>续约（{@code extendTo}）同时写 {@code tenants.expire_at}：租户侧登录读的是 tenants 的到期日，
     * 只延长 {@code subscription.end_at} 会出现「订阅续了但登录仍报『服务已到期』」。</p>
     *
     * <p>缩短到期日不走这里：要提前结束服务用 {@code PATCH status=2}，语义清楚，不会被当成「续约」的反向操作误用。</p>
     */
    @Transactional
    public Map<String, Object> updateSubscription(long id, SubscriptionCmd cmd) {
        Map<String, Object> tenant = get(id);
        String planCode = cmd.planCode() == null || cmd.planCode().isBlank()
                ? null : cmd.planCode().trim().toUpperCase();
        LocalDateTime extendTo = parseExpireAt(cmd.extendTo());
        if (planCode == null && extendTo == null) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "planCode 与 extendTo 至少给一个：换套餐给 planCode，续约给 extendTo");
        }
        List<Map<String, Object>> subs = jdbc.queryForList(
                "select id, plan_id, end_at from tenant_subscriptions "
                        + "where tenant_id = ? and status in ('ACTIVE','GRACE') and deleted_at is null order by id", id);
        if (subs.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "该租户没有有效订阅，无法换套餐或续约（请先补订阅或重新开通）");
        }
        Map<String, Object> sub = subs.get(0);
        long subId = ((Number) sub.get("id")).longValue();
        long planId = ((Number) sub.get("plan_id")).longValue();
        if (planCode != null) {
            // v5.1：套餐校验抽成 requirePlan，与换档预演共用同一句话术
            planId = ((Number) requirePlan(planCode).get("id")).longValue();
        }
        LocalDateTime currentEnd = toLocalDateTime(sub.get("end_at"));
        if (extendTo != null) {
            if (currentEnd == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "当前订阅未设到期日（长期有效），无需续约");
            }
            if (!extendTo.isAfter(currentEnd)) {
                throw new BizException(ErrorCode.PARAM_INVALID, "extendTo 必须晚于当前到期日（"
                        + currentEnd.format(TS) + "）；提前结束服务请用 PATCH status=2");
            }
        }
        // v5.1：换档前先算一份影响画像（此刻库里还是旧档，所以拿到的是「换之前」的差集）。
        // 只算不做——授权行一条都不动：降档只让功能失效，不替运营决定「谁该被清掉」。
        Map<String, Object> impact = planCode == null || planCode.equals(tenant.get("planCode"))
                ? null : planImpact(id, planCode);
        long operatorId = TenantContext.currentUserIdOrZero();
        jdbc.update("update tenant_subscriptions set plan_id = ?, end_at = coalesce(?, end_at), "
                        + "updated_by = ?, updated_at = current_timestamp(3) where id = ?",
                planId, extendTo == null ? null : java.sql.Timestamp.valueOf(extendTo), operatorId, subId);
        if (extendTo != null) {
            jdbc.update("update tenants set expire_at = ?, updated_by = ?, updated_at = current_timestamp(3) "
                            + "where id = ? and deleted_at is null",
                    java.sql.Timestamp.valueOf(extendTo), operatorId, id);
        }
        // 换档/续约即失效：本线程随后要读新快照，且在 afterCommit 再清一次，防止并发读者把旧值缓存住
        entitlementService.invalidate(id);
        entitlementService.invalidateAfterCommit(id);
        Map<String, Object> out = new LinkedHashMap<>(get(id));
        out.put("subscription", subscriptionOf(id));
        out.put("previousPlanCode", tenant.get("planCode"));
        if (impact != null) {
            out.put("impact", impact);
        }
        return out;
    }

    /**
     * 权益快照：套餐功能 ∪ 授予项 − 收敛项，附覆盖明细。
     * 与拦截器用的是同一个 {@code EntitlementService#featuresOf}，不另算一套，免得展示和实际生效对不上。
     */
    public Map<String, Object> entitlements(long id) {
        get(id);
        // 先观察「打开弹窗之前」的缓存状态，再取快照（snapshot 会把落后的条目重算并回填，
        // 顺序反过来就只能看到「刚刚算过」，观测本身失真）。
        Map<String, Object> cache = cacheBlock(id);
        Map<String, Object> snap = entitlementService.snapshot(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", id);
        out.put("planCode", snap.get("planCode"));
        out.put("planName", snap.get("planName"));
        out.put("subscriptionStatus", snap.get("subscriptionStatus"));
        out.put("startAt", format(snap.get("startAt"), TS));
        out.put("endAt", format(snap.get("endAt"), TS));
        Map<String, Object> sub = subscriptionOf(id);
        out.put("graceUntil", sub == null ? null : sub.get("graceUntil"));
        List<Map<String, Object>> features = new ArrayList<>();
        for (Object codeObj : (List<?>) snap.get("features")) {
            String code = String.valueOf(codeObj);
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("code", code);
            f.put("name", jdbc.queryForList(
                    "select name from feature_catalog where code = ? and deleted_at is null limit 1",
                    String.class, code).stream().findFirst().orElse(code));
            features.add(f);
        }
        out.put("featureCount", features.size());
        out.put("features", features);
        out.put("overrides", overridesOf(id));
        out.put("cache", cache);
        return out;
    }

    /**
     * 缓存观测块（v5.4）：只读、不刷新。
     *
     * <p>四个 scope 的代际号 + 三处缓存各自「本实例还剩多少、有没有落后」。
     * 用途是排障：运营看到「刚点了换档、功能怎么还没变」时，这里能立刻分出是「缓存落后（下一个请求会重算）」
     * 还是「订阅/覆盖本身没写成功」。{@code platform} 是平台通道主体（tenant_id=0），全局一份。</p>
     */
    private Map<String, Object> cacheBlock(long tenantId) {
        Map<String, Object> epochs = new LinkedHashMap<>();
        epochs.put(CacheEpochService.PERM, cacheEpochs.epochOf(tenantId, CacheEpochService.PERM));
        epochs.put(CacheEpochService.ENTITLEMENT, cacheEpochs.epochOf(tenantId, CacheEpochService.ENTITLEMENT));
        epochs.put(CacheEpochService.VERSION, cacheEpochs.epochOf(tenantId, CacheEpochService.VERSION));
        epochs.put(CacheEpochService.PLATFORM,
                cacheEpochs.epochOf(CacheEpochService.NO_TENANT, CacheEpochService.PLATFORM));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("epochs", epochs);
        out.put("entitlement", entitlementService.cacheInspect(tenantId));
        out.put("perm", permService.cacheStats(tenantId));
        out.put("version", tokenVersionService.cacheStats(tenantId));
        return out;
    }

    /** 换档影响的一句话结论：预演与换档响应共用，避免「预演说掉 4 个、真换完提示掉 3 个」。 */
    private static String impactDirection(int lost, int gained) {
        if (lost == 0 && gained == 0) {
            return "SAME";
        }
        if (lost == 0) {
            return "UPGRADE";
        }
        return gained == 0 ? "DOWNGRADE" : "MIXED";
    }

    /**
     * 换档影响预演（v5.1）：<b>只算不做</b>。
     *
     * <p>降档不是「改一下 planCode 就完事」。功能码掉了以后拦截器按新套餐判定、接口开始回
     * 40301「套餐未包含该功能」，但 {@code user_roles} 里一条授权行也不会少——那些「本来靠这个功能干活」的人
     * 还挂在账号上。运营做决定之前需要看到：这次会掉哪几个功能、哪些账号的哪一条授权行落在这几个功能上、
     * 其中多少行此刻本来就已过期或还没开始。</p>
     *
     * <p>三条口径：① 功能集与拦截器<b>同一份</b>——现状取 {@link EntitlementService#featuresOf}（同一份缓存、同一条 SQL），
     * 假设态取 {@link EntitlementService#featuresWithPlan}（同一份「套餐 ∪ 授予 − 收敛」，只换套餐那一半）；
     * ② 只统计<b>启用中</b>的账号（{@code users.status=1} 且未删）——停用账号不构成「此刻不能干活」；
     * ③ <b>只读</b>：不写库、不动任何授权行的生效期、不 bump token。</p>
     */
    public Map<String, Object> planImpact(long tenantId, String targetPlanCode) {
        Map<String, Object> tenant = get(tenantId);
        String targetCode = requireText(targetPlanCode, "planCode", 2, 64).toUpperCase();
        Map<String, Object> targetPlan = requirePlan(targetCode);
        List<Map<String, Object>> subs = jdbc.queryForList(
                "select s.id, s.plan_id, p.code as plan_code, p.name as plan_name "
                        + "from tenant_subscriptions s left join plans p on p.id = s.plan_id and p.deleted_at is null "
                        + "where s.tenant_id = ? and s.status in ('ACTIVE','GRACE') and s.deleted_at is null order by s.id",
                tenantId);
        if (subs.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "该租户没有有效订阅，无法预演换档（请先补订阅或重新开通）");
        }
        Map<String, Object> sub = subs.get(0);
        String currentCode = sub.get("plan_code") == null ? null : String.valueOf(sub.get("plan_code"));
        String currentName = sub.get("plan_name") == null ? null : String.valueOf(sub.get("plan_name"));
        String targetName = String.valueOf(targetPlan.get("name"));
        long targetPlanId = ((Number) targetPlan.get("id")).longValue();

        Set<String> currentFeatures = new LinkedHashSet<>(entitlementService.featuresOf(tenantId));
        Set<String> targetFeatures = new LinkedHashSet<>(entitlementService.featuresWithPlan(tenantId, targetPlanId));
        java.util.TreeSet<String> lost = new java.util.TreeSet<>(currentFeatures);
        lost.removeAll(targetFeatures);
        java.util.TreeSet<String> gained = new java.util.TreeSet<>(targetFeatures);
        gained.removeAll(currentFeatures);

        Map<String, String> names = featureNames(lost, gained);
        List<Map<String, Object>> affected = affectedGrantsOf(tenantId, lost);
        String direction = impactDirection(lost.size(), gained.size());

        List<Map<String, Object>> lostVo = new ArrayList<>();
        for (String code : lost) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("code", code);
            f.put("name", names.getOrDefault(code, code));
            lostVo.add(f);
        }
        List<Map<String, Object>> gainedVo = new ArrayList<>();
        for (String code : gained) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("code", code);
            f.put("name", names.getOrDefault(code, code));
            gainedVo.add(f);
        }

        Set<Long> users = new LinkedHashSet<>();
        Set<Long> roles = new LinkedHashSet<>();
        Map<String, Integer> grantCountOfFeature = new LinkedHashMap<>();
        Map<String, Set<Long>> usersOfFeature = new LinkedHashMap<>();
        Map<String, java.util.TreeSet<String>> roleCodesOfFeature = new LinkedHashMap<>();
        Map<String, Integer> byState = new LinkedHashMap<>();
        byState.put("ACTIVE", 0);
        byState.put("FUTURE", 0);
        byState.put("EXPIRED", 0);
        for (Map<String, Object> g : affected) {
            String code = String.valueOf(g.get("featureCode"));
            users.add(((Number) g.get("userId")).longValue());
            roles.add(((Number) g.get("roleId")).longValue());
            grantCountOfFeature.merge(code, 1, Integer::sum);
            usersOfFeature.computeIfAbsent(code, k -> new LinkedHashSet<>())
                    .add(((Number) g.get("userId")).longValue());
            roleCodesOfFeature.computeIfAbsent(code, k -> new java.util.TreeSet<>())
                    .add(String.valueOf(g.get("roleCode")));
            byState.merge(String.valueOf(g.get("state")), 1, Integer::sum);
        }
        for (Map<String, Object> f : lostVo) {
            String code = String.valueOf(f.get("code"));
            f.put("grantCount", grantCountOfFeature.getOrDefault(code, 0));
            f.put("userCount", usersOfFeature.getOrDefault(code, Set.of()).size());
            f.put("roleCodes", new ArrayList<>(roleCodesOfFeature.getOrDefault(code, new java.util.TreeSet<>())));
        }
        // 受影响授权行按「功能码 → 语境 → 角色 → 人」排序（查询里已排好），便于运营逐条对着看
        List<Map<String, Object>> affectedVo = new ArrayList<>(affected);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("lostFeatureCount", lost.size());
        summary.put("gainedFeatureCount", gained.size());
        summary.put("affectedGrantCount", affectedVo.size());
        summary.put("affectedUserCount", users.size());
        summary.put("affectedRoleCount", roles.size());
        summary.put("byState", byState);

        String note;
        switch (direction) {
            case "DOWNGRADE" -> note = "这次从「" + currentName + "（" + currentCode + "）」换到「" + targetName + "（"
                    + targetCode + "）」，会有 " + lost.size() + " 个功能失效（" + String.join("、", lost)
                    + "）：换档提交那一刻起按新套餐判定，用到这些功能的接口会回 40301「套餐未包含该功能」。"
                    + "上面 " + affectedVo.size() + " 条授权行一条都不会被改动——生效期、来源、语境全部保留，"
                    + "它们仍在账号上，只是不再有对应的功能可用。要不要清、先清谁，由运营按「此刻状态」自己决定。"
                    + "本接口只读：点多少次都不会改任何数据。";
            case "MIXED" -> note = "这次从「" + currentName + "（" + currentCode + "）」换到「" + targetName + "（"
                    + targetCode + "）」，掉 " + lost.size() + " 个功能（" + String.join("、", lost) + "）、新增 "
                    + gained.size() + " 个（" + String.join("、", gained) + "）。掉的那部分同上："
                    + "上面这些授权行一条都不动，只是对应功能不再可用。本接口只读。";
            case "UPGRADE" -> note = "这次从「" + currentName + "（" + currentCode + "）」换到「" + targetName + "（"
                    + targetCode + "）」，新增 " + gained.size() + " 个功能（" + String.join("、", gained)
                    + "），不会让任何现有授权行失效。本接口只读。";
            default -> note = "目标档与当前档的功能集完全一致，换档不会掉也不会加任何功能。本接口只读。";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenantId);
        out.put("tenantCode", tenant.get("code"));
        out.put("tenantName", tenant.get("name"));
        out.put("currentPlanCode", currentCode);
        out.put("currentPlanName", currentName);
        out.put("currentFeatureCount", currentFeatures.size());
        out.put("targetPlanCode", targetCode);
        out.put("targetPlanName", targetName);
        out.put("targetFeatureCount", targetFeatures.size());
        out.put("direction", direction);
        out.put("lostFeatures", lostVo);
        out.put("gainedFeatures", gainedVo);
        out.put("affectedGrants", affectedVo);
        out.put("summary", summary);
        out.put("note", note);
        return out;
    }

    /** 套餐存在性校验：换档写入与预演共用同一句话术，避免两处文案漂移。 */
    private Map<String, Object> requirePlan(String planCode) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, code, name from plans where code = ? and status = 1 and deleted_at is null", planCode);
        if (rows.isEmpty()) {
            List<String> available = jdbc.queryForList(
                    "select code from plans where status = 1 and deleted_at is null order by id", String.class);
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "套餐不存在或已停用：" + planCode + "，可选：" + String.join(" / ", available));
        }
        return rows.get(0);
    }

    private Map<String, String> featureNames(Set<String> lost, Set<String> gained) {
        Set<String> all = new LinkedHashSet<>(lost);
        all.addAll(gained);
        Map<String, String> out = new LinkedHashMap<>();
        for (String code : all) {
            out.put(code, jdbc.queryForList(
                    "select name from feature_catalog where code = ? and deleted_at is null limit 1",
                    String.class, code).stream().findFirst().orElse(code));
        }
        return out;
    }

    /**
     * 落在「即将失效的功能」上的授权行（启用中的账号，未删的角色与权限点）。
     * 一个账号在多个语境持同一权限点就会出现多行——那本来就是多条授权行，不是重复。
     */
    private List<Map<String, Object>> affectedGrantsOf(long tenantId, Set<String> featureCodes) {
        if (featureCodes.isEmpty()) {
            return new ArrayList<>();
        }
        String in = String.join(",", featureCodes.stream().map(c -> "?").toList());
        Object[] args = new Object[featureCodes.size() + 1];
        args[0] = tenantId;
        int i = 1;
        for (String c : featureCodes) {
            args[i++] = c;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select ur.id as grant_id, ur.user_id, u.username, u.real_name, "
                        + "ur.role_id, r.code as role_code, r.name as role_name, "
                        + "ur.org_id, o.name as org_name, ur.effective_from, ur.effective_to, "
                        + "p.code as feature_code "
                        + "from user_roles ur "
                        + "join users u on u.tenant_id = ur.tenant_id and u.id = ur.user_id "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = ur.tenant_id "
                        + "join role_permissions rp on rp.role_id = r.id "
                        + "join permissions p on p.id = rp.permission_id "
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "where ur.tenant_id = ? and u.status = 1 and u.deleted_at is null "
                        + "and r.deleted_at is null and p.deleted_at is null "
                        + "and p.code in (" + in + ") "
                        + "order by p.code, ur.org_id, r.code, ur.user_id",
                args);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            java.time.LocalDateTime from = toLocalDateTime(r.get("effective_from"));
            java.time.LocalDateTime to = toLocalDateTime(r.get("effective_to"));
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("grantId", ((Number) r.get("grant_id")).longValue());
            g.put("userId", ((Number) r.get("user_id")).longValue());
            g.put("username", r.get("username"));
            g.put("realName", r.get("real_name"));
            g.put("roleId", ((Number) r.get("role_id")).longValue());
            g.put("roleCode", r.get("role_code"));
            g.put("roleName", r.get("role_name"));
            g.put("orgId", r.get("org_id") == null ? 0L : ((Number) r.get("org_id")).longValue());
            g.put("orgName", r.get("org_name"));
            g.put("featureCode", r.get("feature_code"));
            g.put("effectiveFrom", format(from, TS));
            g.put("effectiveTo", format(to, TS));
            g.put("state", com.kangyang.core.auth.GrantPeriod.stateOf(from, to, now));
            out.add(g);
        }
        return out;
    }

    /**
     * 租户级权益微调：同一功能原地覆盖（唯一键只允许一条未删除记录）。
     * 只允许「多给一项」或「关掉一项」，不做整档替代。
     */
    @Transactional
    public Map<String, Object> upsertOverride(long tenantId, OverrideCmd cmd) {
        get(tenantId);
        String code = requireText(cmd.featureCode(), "featureCode", 2, 64);
        if (jdbc.queryForList("select id from feature_catalog where code = ? and status = 1 and deleted_at is null",
                code).isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "功能不存在或已停用：" + code);
        }
        boolean enabled = cmd.enabled() == null || cmd.enabled();
        LocalDateTime expireAt = parseExpireAt(cmd.expireAt());
        if (expireAt != null && expireAt.isBefore(LocalDateTime.now())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "expireAt 不能早于当前时间");
        }
        String reason = optionalText(cmd.reason(), "reason", 255);
        long operatorId = TenantContext.currentUserIdOrZero();
        Object expireTs = expireAt == null ? null : java.sql.Timestamp.valueOf(expireAt);
        Long existing = jdbc.queryForList(
                        "select id from tenant_feature_overrides where tenant_id = ? and feature_code = ? "
                                + "and deleted_at is null", Long.class, tenantId, code)
                .stream().findFirst().orElse(null);
        if (existing == null) {
            jdbc.update("insert into tenant_feature_overrides "
                            + "(tenant_id, feature_code, enabled, expire_at, reason, operator_id) values (?,?,?,?,?,?)",
                    tenantId, code, enabled ? 1 : 0, expireTs, reason, operatorId);
        } else {
            jdbc.update("update tenant_feature_overrides set enabled = ?, expire_at = ?, reason = ?, "
                            + "operator_id = ?, updated_at = current_timestamp(3) where id = ?",
                    enabled ? 1 : 0, expireTs, reason, operatorId, existing);
        }
        // 覆盖新增/修改即失效（同 updateSubscription：立即 + afterCommit）
        entitlementService.invalidate(tenantId);
        entitlementService.invalidateAfterCommit(tenantId);
        Map<String, Object> out = entitlements(tenantId);
        out.put("tenantId", tenantId);
        return out;
    }

    /** 撤销覆盖：软删。撤销后权益回落套餐本身（不是回落到「另一套」）。 */
    public Map<String, Object> deleteOverride(long tenantId, long overrideId) {
        get(tenantId);
        Long owner = jdbc.queryForList(
                        "select tenant_id from tenant_feature_overrides where id = ? and deleted_at is null",
                        Long.class, overrideId)
                .stream().findFirst().orElse(null);
        if (owner == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "覆盖记录不存在或已撤销：" + overrideId);
        }
        if (owner != tenantId) {
            throw new BizException(ErrorCode.NOT_FOUND, "覆盖记录不属于该租户：" + overrideId);
        }
        jdbc.update("update tenant_feature_overrides set deleted_at = current_timestamp(3) where id = ?", overrideId);
        // 撤销即失效：撤销后该功能回到「套餐本身的状态」，缓存里的旧集合必须立刻丢
        entitlementService.invalidate(tenantId);
        entitlementService.invalidateAfterCommit(tenantId);
        Map<String, Object> out = entitlements(tenantId);
        out.put("deletedId", overrideId);
        return out;
    }

    private Map<String, Object> subscriptionOf(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select s.id, s.plan_id, s.status, s.start_at, s.end_at, s.grace_until, "
                        + "p.code as plan_code, p.name as plan_name "
                        + "from tenant_subscriptions s left join plans p on p.id = s.plan_id and p.deleted_at is null "
                        + "where s.tenant_id = ? and s.status in ('ACTIVE','GRACE') and s.deleted_at is null "
                        + "order by s.id desc limit 1", tenantId);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", row.get("id"));
        vo.put("planCode", row.get("plan_code"));
        vo.put("planName", row.get("plan_name"));
        vo.put("featureCount", jdbc.queryForObject(
                "select count(*) from plan_features where plan_id = ?", Long.class, row.get("plan_id")));
        vo.put("status", row.get("status"));
        vo.put("startAt", format(row.get("start_at"), TS));
        vo.put("endAt", format(row.get("end_at"), TS));
        // 宽限期：GRACE 时「还能用到哪天」看的是它，不是 endAt
        vo.put("graceUntil", format(row.get("grace_until"), TS));
        return vo;
    }

    private List<Map<String, Object>> overridesOf(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select o.id, o.feature_code, o.enabled, o.quota, o.expire_at, o.reason, o.created_at, "
                        + "coalesce(f.name, o.feature_code) as feature_name "
                        + "from tenant_feature_overrides o left join feature_catalog f "
                        + "  on f.code = o.feature_code and f.deleted_at is null "
                        + "where o.tenant_id = ? and o.deleted_at is null order by o.id", tenantId);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> vo = new LinkedHashMap<>();
            vo.put("id", r.get("id"));
            vo.put("featureCode", r.get("feature_code"));
            vo.put("featureName", r.get("feature_name"));
            Object enabled = r.get("enabled");
            boolean grant = enabled instanceof Boolean b ? b : (enabled instanceof Number n && n.intValue() == 1);
            vo.put("enabled", grant);
            vo.put("quota", r.get("quota"));
            vo.put("expireAt", format(r.get("expire_at"), TS));
            LocalDateTime expire = toLocalDateTime(r.get("expire_at"));
            vo.put("active", expire == null || expire.isAfter(LocalDateTime.now()));
            vo.put("reason", r.get("reason"));
            vo.put("createdAt", format(r.get("created_at"), TS));
            out.add(vo);
        }
        return out;
    }

    private static LocalDateTime toLocalDateTime(Object v) {
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (v instanceof LocalDateTime ldt) {
            return ldt;
        }
        if (v instanceof java.util.Date d) {
            return LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault());
        }
        return null;
    }

    /**
     * 开通租户：落到「能登录、能干活」的最小完整集。
     *
     * <p>只建租户不建角色权限，新管理员登录进去什么按钮都是 403——那是半成品，
     * 所以这里连管理员账号和 7 个管理面权限点一起初始化。床位、院区、订阅计费不在开通范围内，
     * 由租户自己建或后续平台侧补。</p>
     */
    @Transactional
    public Map<String, Object> create(CreateCmd cmd) {
        String code = requireText(cmd.code(), "code", 2, 64);
        if (!TENANT_CODE.matcher(code).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "code 只能用大写字母、数字和下划线，以字母开头，2–64 位（例：XINAN_01）");
        }
        String name = requireText(cmd.name(), "name", 1, 128);
        String shortName = optionalText(cmd.shortName(), "shortName", 64);
        String type = cmd.type() == null || cmd.type().isBlank() ? "ORG" : cmd.type().trim().toUpperCase();
        if (!TENANT_TYPES.contains(type)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "type 只能是 GROUP 或 ORG");
        }
        String remark = optionalText(cmd.remark(), "remark", 255);
        LocalDateTime expireAt = parseExpireAt(cmd.expireAt());
        if (expireAt != null && expireAt.isBefore(LocalDateTime.now())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "expireAt 不能早于当前时间");
        }

        String adminUsername = cmd.adminUsername() == null || cmd.adminUsername().isBlank()
                ? "admin" : cmd.adminUsername().trim();
        if (!USERNAME.matcher(adminUsername).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "adminUsername 只能用字母数字和 _.-，3–64 位");
        }
        String adminRealName = cmd.adminRealName() == null || cmd.adminRealName().isBlank()
                ? ADMIN_ROLE_NAME : requireText(cmd.adminRealName(), "adminRealName", 1, 64);
        String givenPassword = cmd.adminPassword() == null || cmd.adminPassword().isBlank()
                ? null : requireText(cmd.adminPassword(), "adminPassword", 8, 64);
        // 自动生成的密码只在本次响应里出现一次，库里只存 BCrypt 哈希
        boolean passwordGenerated = givenPassword == null;
        String initialPassword = passwordGenerated ? randomPassword(12) : givenPassword;

        String planCode = cmd.planCode() == null || cmd.planCode().isBlank()
                ? DEFAULT_PLAN_CODE : cmd.planCode().trim().toUpperCase();
        List<Map<String, Object>> planRows = jdbc.queryForList(
                "select id, code, name from plans where code = ? and status = 1 and deleted_at is null", planCode);
        if (planRows.isEmpty()) {
            List<String> available = jdbc.queryForList(
                    "select code from plans where status = 1 and deleted_at is null order by id", String.class);
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "套餐不存在或已停用：" + planCode + "，可选：" + String.join(" / ", available));
        }
        long planId = ((Number) planRows.get(0).get("id")).longValue();
        String planName = String.valueOf(planRows.get(0).get("name"));

        long operatorId = TenantContext.currentUserIdOrZero();
        long dup = jdbc.queryForObject(
                "select count(*) from tenants where code = ? and deleted_at is null", Long.class, code);
        if (dup > 0) {
            throw new BizException(ErrorCode.IDEMPOTENT_REPLAY, "租户编码已存在：" + code);
        }

        // 1) 租户行
        jdbc.update("insert into tenants (code, name, short_name, type, status, expire_at, remark, created_by) "
                        + "values (?,?,?,?, 1, ?, ?, ?)",
                code, name, shortName, type,
                expireAt == null ? null : java.sql.Timestamp.valueOf(expireAt), remark, operatorId);
        long tenantId = jdbc.queryForObject(
                "select id from tenants where code = ? and deleted_at is null", Long.class, code);

        // 2) 顶层组织：path 是物化路径且 NOT NULL，先占位再回写成 /{orgId}/（根节点没有 parent_id）
        String orgType = "GROUP".equals(type) ? "GROUP" : "ORG";
        jdbc.update("insert into organizations (tenant_id, parent_id, path, name, type, level, sort, status, created_by) "
                        + "values (?, NULL, '/', ?, ?, 0, 0, 1, ?)",
                tenantId, name, orgType, operatorId);
        long orgId = jdbc.queryForObject(
                "select id from organizations where tenant_id = ? and parent_id is null and deleted_at is null "
                        + "order by id desc limit 1", Long.class, tenantId);
        jdbc.update("update organizations set path = ? where id = ?", "/" + orgId + "/", orgId);

        // 3) 机构管理员角色（data_scope_type 沿用 DEMO 现有 ORG_ADMIN 的 SELF 口径，不在这里另立语义）
        jdbc.update("insert into roles (tenant_id, code, name, data_scope_type, is_default, status, created_by) "
                        + "values (?,?,?, 'SELF', 1, 1, ?)",
                tenantId, ADMIN_ROLE_CODE, ADMIN_ROLE_NAME, operatorId);
        long adminRoleId = jdbc.queryForObject(
                "select id from roles where tenant_id = ? and code = ? and deleted_at is null",
                Long.class, tenantId, ADMIN_ROLE_CODE);

        // 4) 权限点：按 code 授权而不是硬编码 id，权限点目录若缺失就整体失败并说清缺什么
        List<Object> args = new ArrayList<>(ADMIN_PERM_CODES);
        List<Long> permIds = jdbc.queryForList(
                "select id from permissions where deleted_at is null and code in ("
                        + String.join(",", ADMIN_PERM_CODES.stream().map(c -> "?").toList()) + ") order by id",
                Long.class, args.toArray());
        if (permIds.size() != ADMIN_PERM_CODES.size()) {
            throw new BizException(ErrorCode.BIZ_ERROR, "权限点目录不完整：期望 " + ADMIN_PERM_CODES.size()
                    + " 个管理面权限点，实际找到 " + permIds.size() + " 个，请先跑 seed_core_perms / seed_l1a_perms / seed_l1b_perms");
        }
        for (Long permId : permIds) {
            jdbc.update("insert into role_permissions (role_id, permission_id) values (?,?)", adminRoleId, permId);
        }

        // 5) 管理员账号
        long adminUserId;
        try {
            jdbc.update("insert into users (tenant_id, username, password_hash, real_name, user_type, status, created_by) "
                            + "values (?,?,?,?, 'STAFF', 1, ?)",
                    tenantId, adminUsername, encoder.encode(initialPassword), adminRealName, operatorId);
            adminUserId = jdbc.queryForObject(
                    "select id from users where tenant_id = ? and username = ? and deleted_at is null",
                    Long.class, tenantId, adminUsername);
        } catch (DuplicateKeyException dupUser) {
            throw new BizException(ErrorCode.IDEMPOTENT_REPLAY, "该租户下用户名已存在：" + adminUsername);
        }

        // 6) 用户-角色绑定：org_id=0 是「该租户全局语境」，机构管理员管全租户而不是某个院区
        //    v4.2：来源记 PROVISION（平台开通租户时自动创建），与运营手工授的 MANUAL 区分开——
        //    页面上的「来源」就是为了回答「这条授权是谁给的、能不能随手改绑」
        jdbc.update("insert into user_roles (tenant_id, user_id, role_id, org_id, grant_source) "
                        + "values (?,?,?, 0, 'PROVISION')", tenantId, adminUserId, adminRoleId);

        // 7) 订阅：开通即开套餐。没有订阅的租户所有需要功能码的接口都会 40301（套餐未包含该功能），
        //    所以「开得出租户却开不出套餐」等于开出来也用不了。end_at 与 tenants.expire_at 对齐，
        //    套餐和租户同到期，避免两个到期日各说各话。
        jdbc.update("insert into tenant_subscriptions "
                        + "(tenant_id, plan_id, status, start_at, end_at, auto_renew, created_by) "
                        + "values (?,?, 'ACTIVE', current_timestamp(3), ?, 1, ?)",
                tenantId, planId,
                expireAt == null ? null : java.sql.Timestamp.valueOf(expireAt), operatorId);

        // 开通前可能有请求已把这个新租户的「无订阅 = 空集」缓存住，提交前先清（afterCommit 再清一次）
        entitlementService.invalidate(tenantId);
        entitlementService.invalidateAfterCommit(tenantId);

        Map<String, Object> tenant = get(tenantId);
        Map<String, Object> org = new LinkedHashMap<>();
        org.put("id", orgId);
        org.put("name", name);
        org.put("type", orgType);
        org.put("path", "/" + orgId + "/");
        org.put("level", 0);

        Map<String, Object> role = new LinkedHashMap<>();
        role.put("id", adminRoleId);
        role.put("code", ADMIN_ROLE_CODE);
        role.put("name", ADMIN_ROLE_NAME);
        role.put("dataScopeType", "SELF");
        role.put("permissionCount", permIds.size());

        Map<String, Object> admin = new LinkedHashMap<>();
        admin.put("userId", adminUserId);
        admin.put("username", adminUsername);
        admin.put("realName", adminRealName);
        admin.put("userType", "STAFF");
        admin.put("initialPassword", initialPassword);
        admin.put("passwordGenerated", passwordGenerated);

        Map<String, Object> subscription = subscriptionOf(tenantId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenant);
        out.put("organization", org);
        out.put("role", role);
        out.put("admin", admin);
        out.put("subscription", subscription);
        return out;
    }

    private static LocalDate parseDay(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), DAY);
        } catch (DateTimeParseException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "日期格式应为 yyyy-MM-dd：" + raw);
        }
    }

    private static LocalDateTime parseExpireAt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim();
        try {
            // 只给日期时按当天 23:59:59 算，避免「写了 2027-12-31 结果当天 0 点就过期」
            if (t.length() == 10) {
                return LocalDate.parse(t, DAY).atTime(23, 59, 59);
            }
            return LocalDateTime.parse(t, TS);
        } catch (DateTimeParseException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "expireAt 格式需为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss");
        }
    }

    private static String randomPassword(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(PWD_ALPHABET[RANDOM.nextInt(PWD_ALPHABET.length)]);
        }
        // 前三位固定各类一个，省得个别租户系统对接时因「密码太简单」被拒
        sb.setCharAt(0, (char) ('A' + RANDOM.nextInt(26)));
        sb.setCharAt(1, (char) ('a' + RANDOM.nextInt(26)));
        sb.setCharAt(2, (char) ('2' + RANDOM.nextInt(7)));
        return sb.toString();
    }

    private static String requireText(String v, String field, int min, int max) {
        if (v == null || v.isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
        }
        String t = v.trim();
        if (t.length() < min || t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 长度需在 " + min + "–" + max);
        }
        return t;
    }

    private static String optionalText(String v, String field, int max) {
        if (v == null || v.isBlank()) {
            return null;
        }
        String t = v.trim();
        if (t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 长度不能超过 " + max);
        }
        return t;
    }

    private static Map<String, Object> toVo(Map<String, Object> row) {
        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("id", row.get("id"));
        vo.put("code", row.get("code"));
        vo.put("name", row.get("name"));
        vo.put("shortName", row.get("short_name"));
        vo.put("type", row.get("type"));
        vo.put("status", row.get("status"));
        vo.put("statusText", statusText(row.get("status")));
        vo.put("expireAt", format(row.get("expire_at"), TS));
        vo.put("remark", row.get("remark"));
        vo.put("createdAt", format(row.get("created_at"), TS));
        vo.put("updatedAt", format(row.get("updated_at"), TS));
        // 套餐：无订阅时三项都为 null，前端显示「未开通套餐」——这种情况所有需要功能码的接口都会 40301
        vo.put("planCode", row.get("plan_code"));
        vo.put("planName", row.get("plan_name"));
        vo.put("subscriptionStatus", row.get("sub_status"));
        vo.put("subscriptionEndAt", format(row.get("sub_end_at"), TS));
        return vo;
    }

    private static String statusText(Object status) {
        int s = status instanceof Number n ? n.intValue() : 1;
        return switch (s) {
            case 0 -> "停用";
            case 2 -> "过期";
            default -> "正常";
        };
    }

    private static String format(Object v, DateTimeFormatter f) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime().format(f);
        }
        if (v instanceof LocalDateTime ldt) {
            return ldt.format(f);
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate().format(f);
        }
        if (v instanceof java.util.Date d) {
            return LocalDateTime.ofInstant(d.toInstant(), java.time.ZoneId.systemDefault()).format(f);
        }
        return String.valueOf(v);
    }

    public record CreateCmd(String code, String name, String shortName, String type, String expireAt,
                            String adminUsername, String adminRealName, String adminPassword,
                            String remark, String planCode) {
    }

    /** 换套餐 / 续约入参：两个都可选，但至少给一个。{@code extendTo} 接受 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss。 */
    public record SubscriptionCmd(String planCode, String extendTo) {
    }

    /** 权益覆盖入参：{@code enabled=true} 额外授予、{@code false} 显式收敛；{@code expireAt} 为空即长期。 */
    public record OverrideCmd(String featureCode, Boolean enabled, String expireAt, String reason) {
    }
}
