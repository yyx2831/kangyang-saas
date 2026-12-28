package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Role;
import com.kangyang.start.entity.User;
import com.kangyang.start.mapper.RoleMapper;
import com.kangyang.start.mapper.UserMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 账号：建号（BCrypt 存哈希）、改资料/启停、逻辑删除、角色授予。
 * 租户隔离靠 MyBatis-Plus 插件；JdbcTemplate 直接写的语句自己带 tenant_id。
 */
@Service
public class AccountService {

    /** v5.32 班组名上限（与 `users.team_name` 的 VARCHAR(32) 一致） */
    private static final int TEAM_MAX_LEN = 32;

    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_.-]{3,64}$");
    private static final Set<String> USER_TYPES = Set.of("STAFF", "FAMILY", "REGULATOR", "PLATFORM");
    /** v4.0：账号「组织语境」只能落在能承载数据归属的节点，楼层/房间绑了也不会生效范围 */
    private static final Set<String> BINDABLE_NODE_TYPES = Set.of("ORG", "CAMPUS");

    private final UserMapper userMapper;
    private final RoleMapper roleMapper;
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final CampusResolver campusResolver;
    private final RoleService roleService;
    private final com.kangyang.core.auth.TokenVersionService tokenVersionService;
    /** v5.2：权限点现算，写授权后必须让它立刻重算（否则「撤权」要等缓存 TTL / 重登） */
    private final com.kangyang.core.auth.PermService permService;

    public AccountService(UserMapper userMapper, RoleMapper roleMapper, JdbcTemplate jdbc, PasswordEncoder encoder,
                          CampusResolver campusResolver, RoleService roleService,
                          com.kangyang.core.auth.TokenVersionService tokenVersionService,
                          com.kangyang.core.auth.PermService permService) {
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.campusResolver = campusResolver;
        this.roleService = roleService;
        this.tokenVersionService = tokenVersionService;
        this.permService = permService;
    }

    public PageResult<User> list(long page, long size, String keyword) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        Page<User> req = new Page<>(p, s);
        LambdaQueryWrapper<User> w = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            w.and(x -> x.like(User::getUsername, kw).or().like(User::getRealName, kw));
        }
        w.orderByAsc(User::getId);
        userMapper.selectPage(req, w);
        fillOrgBindings(req.getRecords());
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    public User get(long id) {
        User u = userMapper.selectById(id);
        if (u == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "用户不存在：" + id);
        }
        fillOrgBindings(List.of(u));
        return u;
    }

    /**
     * v5.32 班组名的归一：null → null（不改）、空串/纯空白 → null（清空）、其余 trim 后最多 32 字。
     * <p>为什么不给「未编班组」造一个假值（如 `未分组`）：交接班里「这个人没班组」是一等公民的一桶，
     * 造个假名字它就混进班组目录里，读的人分不清「真有个叫未分组的组」还是「没编」。
     */
    private String normalizedTeam(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        if (t.codePointCount(0, t.length()) > TEAM_MAX_LEN) {
            throw new BizException(ErrorCode.PARAM_INVALID, "teamName 最多 " + TEAM_MAX_LEN + " 个字（现在 " + t.codePointCount(0, t.length()) + " 个）");
        }
        return t;
    }

    @Transactional
    public User create(CreateCmd cmd) {
        String username = requireText(cmd.username(), "username", 3, 64);
        if (!USERNAME.matcher(username).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "用户名只能用字母数字和 _.-，3–64 位");
        }
        String password = requireText(cmd.password(), "password", 8, 64);
        String realName = requireText(cmd.realName(), "realName", 1, 64);
        String userType = (cmd.userType() == null || cmd.userType().isBlank()) ? "STAFF" : cmd.userType().trim();
        if (!USER_TYPES.contains(userType)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "userType 只能是 " + USER_TYPES);
        }
        int status = cmd.status() == null ? 1 : checkStatus(cmd.status());

        User u = new User();
        u.setTenantId(TenantContext.requireTenantId());
        u.setUsername(username);
        u.setPasswordHash(encoder.encode(password));
        u.setRealName(realName);
        u.setPhone(cmd.phone());
        u.setEmail(cmd.email());
        u.setUserType(userType);
        u.setStatus(status);
        u.setTeamName(normalizedTeam(cmd.teamName()));
        u.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            userMapper.insert(u);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID, "用户名已存在：" + username);
        }
        if (cmd.roleIds() != null && !cmd.roleIds().isEmpty()) {
            setRoles(u.getId(), cmd.roleIds(), 0L);
        }
        return u;
    }

    @Transactional
    public User update(long id, UpdateCmd cmd) {
        User u = get(id);
        if (cmd.realName() != null) {
            u.setRealName(requireText(cmd.realName(), "realName", 1, 64));
        }
        if (cmd.phone() != null) {
            u.setPhone(cmd.phone());
        }
        if (cmd.email() != null) {
            u.setEmail(cmd.email());
        }
        if (cmd.status() != null) {
            u.setStatus(checkStatus(cmd.status()));
        }
        if (cmd.teamName() != null) {
            u.setTeamName(normalizedTeam(cmd.teamName()));
        }
        userMapper.updateById(u);
        // v3.4：禁用(0)立刻吊销该账号 token；启用(1)不 bump（恢复就该让原会话继续，要强踢走 revoke）
        if (cmd.status() != null) {
            long tenantId = TenantContext.requireTenantId();
            if (u.getStatus() != null && u.getStatus() == 0) {
                tokenVersionService.bumpUser(tenantId, id);
            } else {
                // 启用只清缓存：禁用期间可能有请求把 ok=false 条目写进缓存，不清就「已启用仍 401」
                tokenVersionService.invalidateUser(tenantId, id);
            }
        }
        return u;
    }

    /** 逻辑删除（deleted_at=now）：`active_username` 生成列同时变 NULL，同名可重建 */
    @Transactional
    public void delete(long id) {
        get(id);
        long tenantId = TenantContext.requireTenantId();
        userMapper.deleteById(id);
        jdbc.update("delete from user_roles where tenant_id = ? and user_id = ?", tenantId, id);
        // v3.4：删号后旧 token 即便未过期也必须失效；版本在库里，删除后 check 也会因查不到用户而拒
        tokenVersionService.bumpUser(tenantId, id);
    }

    public List<Map<String, Object>> rolesOf(long userId) {
        get(userId);
        return jdbc.queryForList(
                "select r.id, r.code, r.name, ur.org_id from roles r " +
                        "join user_roles ur on ur.role_id = r.id " +
                        "where ur.tenant_id = ? and ur.user_id = ? order by r.id",
                TenantContext.requireTenantId(), userId);
    }

    /** 覆盖式授权：按 org 语境整体替换，不做增量合并（增量会让"撤销"无从判断） */
    @Transactional
    public List<Long> setRoles(long userId, List<Long> roleIds, Long orgId) {
        return setRoles(userId, roleIds, orgId, null, null);
    }

    /**
     * v4.2：覆盖式授权 + 生效期。{@code effectiveFrom}/{@code effectiveTo} 为 {@code null}/空 = 该端不限
     * （立即可用 / 长期有效），区间左闭右开。成批写入同一个区间——这一批下发的授权是「一起开始、一起结束」，
     * 比逐条设期更贴近运营动作（「给这个人开三个月二院区的护理权限」）。
     */
    @Transactional
    public List<Long> setRoles(long userId, List<Long> roleIds, Long orgId, String effectiveFrom, String effectiveTo) {
        get(userId);
        long tenantId = TenantContext.requireTenantId();
        long org = orgId == null ? 0L : orgId;
        if (org < 0) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "orgId 只能是 0（租户全局语境）或某个机构/院区节点 id，不能为负数：" + org);
        }
        java.time.LocalDateTime from = parsePeriod(effectiveFrom, "effectiveFrom");
        java.time.LocalDateTime to = parsePeriod(effectiveTo, "effectiveTo");
        checkPeriod(from, to);
        List<Long> ids = roleIds == null ? List.of()
                : roleIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (org > 0) {
            // v4.4：纯清空走「可清」校验——组织已删/已停用的语境也允许撤掉；
            // 往语境里**加角色**仍走四道（不许往死语境里塞授权）
            if (ids.isEmpty()) {
                requireClearableOrg(tenantId, userId, org);
            } else {
                requireBindableOrg(tenantId, org);
            }
        }
        if (!ids.isEmpty()) {
            long found = roleMapper.selectCount(new LambdaQueryWrapper<Role>().in(Role::getId, ids));
            if (found != ids.size()) {
                throw new BizException(ErrorCode.PARAM_INVALID, "有角色不属于当前租户或不存在");
            }
        }
        jdbc.update("delete from user_roles where tenant_id = ? and user_id = ? and org_id = ?",
                tenantId, userId, org);
        for (Long rid : new LinkedHashSet<>(ids)) {
            jdbc.update("insert into user_roles (tenant_id, user_id, role_id, org_id, grant_source, "
                            + "effective_from, effective_to) values (?,?,?,?, 'MANUAL', ?, ?)",
                    tenantId, userId, rid, org, from, to);
        }
        // v5.2：授权写完后权限点立刻重算——「授了就像授了」，不等重登
        permService.touch(tenantId, userId);
        return ids;
    }

    /**
     * v4.2：账号授权明细（含来源 / 授予时间 / 生效期 / 当前状态）。
     *
     * <p>为什么要这个只读接口：{@code user_roles} 一行就是「谁在哪个语境担任什么角色」，但页面只显示了
     * 「角色名 + 语境」，运营看不出这一行是**开通时自动建的**还是**有人手工加的**、什么时候加的、
     * 什么时候会失效——改绑前根本判断不了「这条授权能不能动」。来源枚举沿用表注释
     * （{@code MANUAL}/{@code IMPORT}/{@code SYNC}），v4.2 起新增 {@code PROVISION}（平台开通租户时自动创建）。</p>
     */
    public List<Map<String, Object>> roleGrants(long userId) {
        get(userId);
        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select max(ur.id) as grant_id, ur.role_id, r.code as role_code, r.name as role_name, "
                        + "r.data_scope_type as scope_type, "
                        + "ur.org_id, max(o.name) as org_name, max(o.status) as org_status, "
                        + "max(o.deleted_at) as org_deleted_at, ur.grant_source, ur.created_at, "
                        + "ur.effective_from, ur.effective_to "
                        + "from user_roles ur "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = ur.tenant_id and r.deleted_at is null "
                        // v4.4：join 不再排除已删组织——名字必须留着（运营要认得出清的是哪个院区），
                        // 是否「死了」由 orgState 表达，而不是靠名字变成 null 去暗示
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "where ur.tenant_id = ? and ur.user_id = ? "
                        + "group by ur.role_id, r.code, r.name, r.data_scope_type, ur.org_id, ur.grant_source, "
                        + "  ur.created_at, ur.effective_from, ur.effective_to "
                        + "order by ur.org_id, ur.role_id",
                tenantId, userId);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            java.time.LocalDateTime from = timeValue(row.get("effective_from"));
            java.time.LocalDateTime to = timeValue(row.get("effective_to"));
            String state = periodState(from, to, now);
            Map<String, Object> g = new LinkedHashMap<>();
            // v5.0：明细里带上这一行的主键，运营才能「只改这一条」；没有它只能整语境整批改期
            g.put("grantId", num(row.get("grant_id")));
            g.put("roleId", num(row.get("role_id")));
            g.put("roleCode", row.get("role_code"));
            g.put("roleName", row.get("role_name"));
            g.put("scopeType", row.get("scope_type"));
            g.put("orgId", num(row.get("org_id")) == null ? 0L : num(row.get("org_id")));
            g.put("orgName", row.get("org_name"));
            g.put("grantSource", row.get("grant_source"));
            g.put("grantedAt", fmtTime(timeValue(row.get("created_at"))));
            g.put("effectiveFrom", fmtTime(from));
            g.put("effectiveTo", fmtTime(to));
            g.put("orgState", orgState(row.get("org_deleted_at"), row.get("org_status"), row.get("org_name")));
            g.put("state", state);
            out.add(g);
        }
        return out;
    }

    /**
     * v5.0：**只改一条授权行**的生效期（不动同语境的其它行）。
     *
     * <p>为什么不能只靠 v4.3 的整批写：{@code PUT /users/{id}/roles} 的 {@code effectiveFrom}/{@code effectiveTo}
     * 是「整语境一个区间」，遇到「同一个院区里两个人的授权到期日不同」「先给的主授权长期有效、新加的角色只开三个月」
     * 就只能把整个语境重写一遍，顺手把别人已经设好的期冲掉。这里按 {@code user_roles.id} 改单行。</p>
     *
     * <p>三条口径：① 空串/{@code null} ＝ 该端不限（与 v4.2 一致），入库 {@code NULL}；② 校验区间时**另一端用库里现值**
     * 参与比较——只改一端时若与现存另一端矛盾（开始晚于现存结束）必须 400，不能写出「左闭右开为空」的行；
     * ③ 回显一律归一成 {@code yyyy-MM-dd HH:mm:ss}（v4.3 纪律，不许把请求串原样回去）。</p>
     *
     * <p>范围：语境是活着的组织时仍要过 {@link CampusResolver#allowsOrg}（403）——不许给别人的院区改期；
     * 孤儿语境（组织已删/已停用）放行，与 v4.4 的「清空/搬走对死语境开豁免」同一口径（改期只是让一行更早失效，
     * 不构成扩权）。</p>
     *
     * @return 归一化后的单行快照（含 {@code grantId}/{@code roleCode}/{@code roleName}/{@code state}）
     */
    @Transactional
    public Map<String, Object> patchPeriod(long userId, long grantId, String effectiveFrom, String effectiveTo) {
        get(userId);
        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select ur.id, ur.role_id, ur.org_id, ur.effective_from, ur.effective_to, "
                        + "r.code as role_code, r.name as role_name "
                        + "from user_roles ur "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = ur.tenant_id and r.deleted_at is null "
                        + "where ur.tenant_id = ? and ur.user_id = ? and ur.id = ?",
                tenantId, userId, grantId);
        if (rows.isEmpty()) {
            // 行不属于这个账号时同样 404：既有「不存在」的语义，也不给出「这个人有哪些 grantId」的探测面
            throw new BizException(ErrorCode.NOT_FOUND, "授权行不存在：" + grantId);
        }
        Map<String, Object> row = rows.get(0);
        Long orgId = num(row.get("org_id"));
        requirePatchableOrg(tenantId, orgId == null ? 0L : orgId);
        java.time.LocalDateTime dbFrom = timeValue(row.get("effective_from"));
        java.time.LocalDateTime dbTo = timeValue(row.get("effective_to"));
        // 三态语义（v5.0）：null=这次不动该端；""=显式清空该端；有值=按值写。
        // 初版把 null 与 "" 都当「不限」，于是「只给开始、结束留空」会把库里原有的结束一起清掉，
        // 而「开始 2027-01 + 现存结束 2026-12」又会被校验拦成 400（其实用户只想改开始）。
        String rawFrom = effectiveFrom == null ? null : effectiveFrom.trim();
        String rawTo = effectiveTo == null ? null : effectiveTo.trim();
        boolean keepFrom = rawFrom == null;
        boolean keepTo = rawTo == null;
        java.time.LocalDateTime from = keepFrom ? dbFrom : parsePeriod(rawFrom, "effectiveFrom");
        java.time.LocalDateTime to = keepTo ? dbTo : parsePeriod(rawTo, "effectiveTo");
        checkPeriod(from, to);
        jdbc.update("update user_roles set effective_from = ?, effective_to = ? "
                        + "where tenant_id = ? and user_id = ? and id = ?",
                from, to, tenantId, userId, grantId);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("grantId", grantId);
        out.put("userId", userId);
        out.put("roleId", num(row.get("role_id")));
        out.put("roleCode", row.get("role_code"));
        out.put("roleName", row.get("role_name"));
        out.put("orgId", orgId == null ? 0L : orgId);
        out.put("effectiveFrom", fmtTime(from));
        out.put("effectiveTo", fmtTime(to));
        out.put("state", periodState(from, to, now));
        out.put("operatorId", TenantContext.currentUserIdOrZero());
        // v5.2：改期后权限点立刻重算（改成「已过期」= 立刻没权限，而不是「重新登录后没权限」）
        permService.touch(tenantId, userId);
        return out;
    }

    /**
     * 强踢（v5.2）：让这个账号**已经签发**的 token 立刻失效，下一次请求就 401、前端跳登录。
     *
     * <p>为什么需要它：v5.2 把权限点改成「请求时现算」，所以「改授权」本身已经即时生效、不必踢人；
     * 但**「这个人不该再登着」**是另一件事——离职、手机丢了、外包到期，运营要的是「他现在就用不了」，
     * 不是「他下次点东西时正好被拒」。这时只能动版本链：{@code users.token_version + 1}，
     * 旧 token 的 {@code uv} 立刻对不上（拦截器 version 校验）。
     *
     * <p>与「改授权」的区别写清楚：改授权 = 权限变了、人还登着（看得到但点不动）；
     * 踢下线 = 会话没了（连页面都刷新不开）。运营按场景选，别混。
     */
    @Transactional
    public Map<String, Object> revokeTokens(long userId) {
        get(userId);
        long tenantId = TenantContext.requireTenantId();
        long v = tokenVersionService.bumpUser(tenantId, userId);
        // 版本 bump 已清版本缓存；权限点缓存也顺手清掉（下次登录拿最新权限点）
        permService.touch(tenantId, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", userId);
        out.put("tenantId", tenantId);
        out.put("tokenVersion", v);
        out.put("note", "已强制该账号下线：它当前持有的 token 下一次请求就会被拒（401「登录状态已失效」），"
                + "前端会自动跳回登录页。它重新登录后按最新授权拿权限点；要「少给权限但别踢人」，请改授权而不是踢下线。");
        out.put("operatorId", TenantContext.currentUserIdOrZero());
        return out;
    }

    /**
     * 授权到期台账（v5.1）：**只读**。
     *
     * <p>为什么要它：授权行的状态是**派生**的（{@code GrantPeriod.stateOf} 按「现在」算），
     * 过了 {@code effective_to} 那一刻它就不再授权限、也不给数据范围——所以这里**不需要**一个定时任务去
     * 「把过期行改写成 EXPIRED」，那只会多出一个与时间赛跑的冗余状态列。真正缺的是**看得见**：
     * 运营并不知道「谁的那条授权下周就到期了」，等到人不能干活了才回头查。</p>
     *
     * <p>索引里两条：{@code EXPIRED}（已经到点、此刻不授权）+ {@code ACTIVE} 且 {@code effective_to} 落在
     * {@code [now, now+days]}（即将到期）。{@code FUTURE} 且结束日也在窗口内的行单独计数（先给未来一段、
     * 到期日又很近的排班式授权），不计入「即将到期」。</p>
     *
     * <p>口径与账号列表一致：租户级、不做院区收窄（账号列表本身就不收窄）；只统计启用中、未删的账号与角色。
     * 只读：不清任何一行，要清就去授权明细里取消勾选或改期。</p>
     *
     * @param days 提前量（0–365，默认 7）
     */
    public Map<String, Object> expiringGrants(int days) {
        long tenantId = TenantContext.requireTenantId();
        int d = Math.min(Math.max(days, 0), 365);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        java.time.LocalDateTime until = now.plusDays(d);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select ur.id as grant_id, ur.user_id, u.username, u.real_name, "
                        + "ur.role_id, r.code as role_code, r.name as role_name, "
                        + "ur.org_id, o.name as org_name, o.status as org_status, o.deleted_at as org_deleted_at, "
                        + "ur.grant_source, ur.effective_from, ur.effective_to "
                        + "from user_roles ur "
                        + "join users u on u.tenant_id = ur.tenant_id and u.id = ur.user_id "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = ur.tenant_id "
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "where ur.tenant_id = ? and u.status = 1 and u.deleted_at is null and r.deleted_at is null "
                        + "and ur.effective_to is not null and ur.effective_to <= ? "
                        // 即将到期的排前面（按到期日升序），已过期的排后面（按到期日升序）
                        + "order by case when ur.effective_to <= ? then 1 else 0 end, ur.effective_to, ur.id "
                        + "limit 200",
                tenantId, java.sql.Timestamp.valueOf(until), java.sql.Timestamp.valueOf(now));
        int expiredCount = 0;
        int expiringCount = 0;
        int futureCount = 0;
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            java.time.LocalDateTime from = timeValue(row.get("effective_from"));
            java.time.LocalDateTime to = timeValue(row.get("effective_to"));
            String state = periodState(from, to, now);
            if ("EXPIRED".equals(state)) {
                expiredCount++;
            } else if ("FUTURE".equals(state)) {
                futureCount++;
            } else {
                expiringCount++;
            }
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("grantId", num(row.get("grant_id")));
            g.put("userId", num(row.get("user_id")));
            g.put("username", row.get("username"));
            g.put("realName", row.get("real_name"));
            g.put("roleId", num(row.get("role_id")));
            g.put("roleCode", row.get("role_code"));
            g.put("roleName", row.get("role_name"));
            g.put("orgId", num(row.get("org_id")) == null ? 0L : num(row.get("org_id")));
            g.put("orgName", row.get("org_name"));
            g.put("orgState", orgState(row.get("org_deleted_at"), row.get("org_status"), row.get("org_name")));
            g.put("grantSource", row.get("grant_source"));
            g.put("effectiveFrom", fmtTime(from));
            g.put("effectiveTo", fmtTime(to));
            g.put("state", state);
            // 距到期还有几天（负数＝已经过了几天），运营喜欢看这个数
            g.put("daysLeft", java.time.Duration.between(now, to).toDays());
            out.add(g);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("now", fmtTime(now));
        res.put("days", d);
        res.put("windowEnd", fmtTime(until));
        res.put("expiredCount", expiredCount);
        res.put("expiringCount", expiringCount);
        res.put("futureCount", futureCount);
        res.put("total", out.size());
        res.put("truncated", out.size() >= 200);
        res.put("grants", out);
        res.put("note", "已过期 = 结束时间已到，此刻不再授权限、也不给数据范围（授权行仍挂在账号上）；"
                + "即将到期 = 结束时间落在未来 " + d + " 天内。本接口只读：一行都不会替你清，"
                + "要清或要延，请到账号的授权明细里取消勾选、或按单行改期。");
        return res;
    }

    /**
     * v5.0：单条改期的语境校验。与 {@link #setRoles} 的四道有意不同：改期不改变「在哪个组织担任什么角色」，
     * 只收紧或延长这一行的时间窗，所以**不校验组织类型/停用**（往已停用语境改期无害，反而常是清理动作），
     * 只在组织还活着时守住「不在我的数据范围就不许动」这条线。
     */
    private void requirePatchableOrg(long tenantId, long orgId) {
        if (orgId <= 0) {
            return; // 租户全局语境（org 0）：不涉及院区边界
        }
        List<Map<String, Object>> orgs = jdbc.queryForList(
                "select id, name, deleted_at from organizations where tenant_id = ? and id = ?", tenantId, orgId);
        if (orgs.isEmpty() || orgs.get(0).get("deleted_at") != null) {
            return; // 孤儿语境：允许改期（只能让其更早失效，不能扩权）
        }
        if (!campusResolver.allowsOrg(orgId)) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "该语境不在你的数据范围，不能改它的授权生效期：" + orgName(tenantId, orgId) + "（#" + orgId + "）");
        }
    }

    /**
     * 生效期 → 三档状态（{@code FUTURE}/{@code EXPIRED}/{@code ACTIVE}）。
     * v5.1 起委托内核 {@code GrantPeriod#stateOf}：明细、单条改期、换档影响预演共用同一份实现。
     */
    private static String periodState(java.time.LocalDateTime from, java.time.LocalDateTime to,
                                      java.time.LocalDateTime now) {
        return com.kangyang.core.auth.GrantPeriod.stateOf(from, to, now);
    }

    /**
     * v4.3：把请求里的生效期**原值**归一成 {@code yyyy-MM-dd HH:mm:ss}（回显用）。
     *
     * <p>为什么需要：v4.2 的 {@code PUT /users/{id}/roles} 直接把请求串回显给前端，于是前端送 ISO
     * （{@code 2026-12-28T09:00:00}）就收到 ISO 回来，而明细接口拿到的是归一格式——同一个期出现两种
     * 写法，前端/冒烟判断「这条期是不是刚写进去的」就得兼容两种。解析规则与库内落值完全同一份
     * （{@link #parsePeriod}），空串/null 回 null（表示该端不限）。</p>
     */
    public static String normalizedPeriod(String raw, String field) {
        return fmtTime(parsePeriod(raw, field));
    }

    /** 生效期解析：接受 {@code yyyy-MM-dd HH:mm[:ss]} 或带 T 的 ISO；空串/null 表示不限 */
    private static java.time.LocalDateTime parsePeriod(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().replace('T', ' ');
        if (s.endsWith("Z")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        int cut = s.indexOf('.');
        if (cut > 0) {
            s = s.substring(0, cut);
        }
        for (String p : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss.SSS"}) {
            try {
                return java.time.LocalDateTime.parse(s, java.time.format.DateTimeFormatter.ofPattern(p));
            } catch (java.time.format.DateTimeParseException ignored) {
                // 换下一种格式再试
            }
        }
        throw new BizException(ErrorCode.PARAM_INVALID,
                field + " 格式需为 yyyy-MM-dd HH:mm[:ss]（例：2026-12-28 09:00），收到：" + raw);
    }

    private static void checkPeriod(java.time.LocalDateTime from, java.time.LocalDateTime to) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "生效期开始必须早于结束（from=" + from + "，to=" + to + "）");
        }
    }

    private static java.time.LocalDateTime timeValue(Object o) {
        return com.kangyang.core.scope.DataScopeService.timeOf(o);
    }

    private static String fmtTime(java.time.LocalDateTime t) {
        return t == null ? null : t.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * v4.1：跨语境一键「改绑」——把某账号在 {@code fromOrgId} 语境里的角色搬到 {@code toOrgId}，源语境清空。
     *
     * <p>为什么需要它：{@link #setRoles} 是「按语境覆盖」，一次 PUT 只动一个语境。运营把账号从一院区
     * 调到二院区时，得先 {@code PUT roleIds=[]} 清空旧语境、再 {@code PUT} 授新语境——两步之间的中间态
     * 是「这个账号此刻哪儿都不在」，失败一半还会停在中间；而且第二次 PUT 会把用户在目标语境的已有授权
     * 一起覆盖掉。改绑把这两步收进一个事务，并**合并**目标语境原有角色（不丢授权）。</p>
     *
     * <p>校验不对称，是有意的：目标语境走 {@link #requireBindableOrg} 四道（它将成为账号之后的范围来源）；
     * 源语境只要求「在库存在且未删」+ 在自己范围内（403），**不校验 status / 类型**——源语境可能已被停用
     * 或本就是历史脏数据，清理它不该被拦。目标语境已有角色时不覆盖，返回 {@code toOrgRoleIds} 供前端展示。</p>
     *
     * @param roleIds 只搬这些角色；{@code null} 或空 = 搬源语境的全部角色
     */
    @Transactional
    public MoveResult moveRoles(long userId, long fromOrgId, long toOrgId, List<Long> roleIds) {
        get(userId);
        long tenantId = TenantContext.requireTenantId();
        if (fromOrgId < 0 || toOrgId < 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "fromOrgId / toOrgId 不能为负数");
        }
        if (fromOrgId == toOrgId) {
            throw new BizException(ErrorCode.PARAM_INVALID, "源语境与目标语境相同（orgId=" + fromOrgId + "），不需要改绑");
        }
        // 改绑只做「组织归属迁移」。挪到 org 0 等于收回组织归属（账号退化成全院账号），
        // 那是有意的降级动作，必须显式 PUT 清空，不能藏在改绑按钮里——否则 0 → org 的单向不可逆。
        if (toOrgId == 0L) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "目标语境不能是租户全局（org 0）：改绑只做组织归属迁移；"
                            + "要把账号收回为全院账号，请用 PUT /users/{id}/roles 清空该语境");
        }
        requireMovableSource(tenantId, fromOrgId);
        if (toOrgId > 0) {
            requireBindableOrg(tenantId, toOrgId);
        }
        // v4.2：搬移时**保留原授权的生效期与来源**（肩并肩一起搬）。改绑是「换个组织归属」，
        // 不是「重新授权」——重置成「立即生效、长期有效」会让临时的三个月授权在换院区后变成永久。
        List<Map<String, Object>> fromRows = jdbc.queryForList(
                "select role_id, grant_source, effective_from, effective_to from user_roles "
                        + "where tenant_id = ? and user_id = ? and org_id = ? order by role_id",
                tenantId, userId, fromOrgId);
        List<Long> fromRoleIds = new ArrayList<>(fromRows.size());
        Map<Long, Map<String, Object>> fromByRole = new HashMap<>();
        for (Map<String, Object> row : fromRows) {
            Long rid = num(row.get("role_id"));
            if (rid != null) {
                fromRoleIds.add(rid);
                fromByRole.put(rid, row);
            }
        }
        if (fromRoleIds.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "源语境没有任何角色，无需改绑：" + orgName(tenantId, fromOrgId) + "（#" + fromOrgId + "）");
        }
        List<Long> moveIds = (roleIds == null || roleIds.isEmpty())
                ? new ArrayList<>(fromRoleIds)
                : roleIds.stream().filter(Objects::nonNull).distinct().toList();
        for (Long rid : moveIds) {
            if (!fromRoleIds.contains(rid)) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "角色 " + rid + " 不在源语境，不能改绑；只想调整授权请用 PUT /users/{id}/roles");
            }
        }
        List<Long> toRoleIds = jdbc.queryForList(
                "select role_id from user_roles where tenant_id = ? and user_id = ? and org_id = ? order by role_id",
                Long.class, tenantId, userId, toOrgId);
        // 先删源语境里要搬的这几行（只删这几条，其余留在源语境）
        for (Long rid : moveIds) {
            jdbc.update("delete from user_roles where tenant_id = ? and user_id = ? and org_id = ? and role_id = ?",
                    tenantId, userId, fromOrgId, rid);
        }
        // 再并入目标语境（已有角色保留，同一角色已存在则跳过，不靠唯一键冲突报错）
        Set<Long> merged = new LinkedHashSet<>(toRoleIds);
        for (Long rid : moveIds) {
            if (!merged.contains(rid)) {
                Map<String, Object> src = fromByRole.get(rid);
                Object effFrom = src == null ? null : src.get("effective_from");
                Object effTo = src == null ? null : src.get("effective_to");
                String source = src == null || src.get("grant_source") == null
                        ? "MANUAL" : String.valueOf(src.get("grant_source"));
                jdbc.update("insert into user_roles (tenant_id, user_id, role_id, org_id, grant_source, "
                                + "effective_from, effective_to) values (?,?,?,?,?,?,?)",
                        tenantId, userId, rid, toOrgId, source,
                        timeValue(effFrom), timeValue(effTo));
                merged.add(rid);
            }
        }
        // v5.2：改绑会改变账号的数据范围来源（org 变了），权限点也可能随之变，立刻重算
        permService.touch(tenantId, userId);
        return new MoveResult(userId, fromOrgId, toOrgId, moveIds, new ArrayList<>(merged),
                fromRoleIds.size() - moveIds.size());
    }

    /**
     * v4.4：改绑**源语境**的门槛。比 v4.1 宽一点：组织已被逻辑删除（或物理不存在）也算「可搬」。
     *
     * <p>v4.1 要求源语境「在库存在且未删」，于是组织一删，账号在该语境上的授权就既搬不走、也清不掉
     * （{@code PUT} 的四道同样 400），只能改库。源语境的范围校验照旧保留（不许搬别人院区的授权），
     * 但**已删组织必然 `allowsOrg=false`**，所以孤儿语境跳过范围校验——搬走孤儿是收紧动作，而目标语境
     * 仍走四道 + 403，不会变成扩权通道。</p>
     */
    private void requireMovableSource(long tenantId, long fromOrgId) {
        if (fromOrgId == 0L) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "源语境不能是 0（租户全局语境）：org 0 没有需要搬走的组织归属");
        }
        List<Map<String, Object>> orgs = jdbc.queryForList(
                "select id, name, deleted_at from organizations where tenant_id = ? and id = ?", tenantId, fromOrgId);
        if (orgs.isEmpty() || orgs.get(0).get("deleted_at") != null) {
            return; // 孤儿语境（已删/不存在）：允许搬走，目标语境另走四道
        }
        if (!campusResolver.allowsOrg(fromOrgId)) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "源语境不在你的数据范围，不能改绑：" + orgName(tenantId, fromOrgId) + "（#" + fromOrgId + "）");
        }
    }

    /**
     * v4.4：**纯清空**一个语境时的校验（`roleIds` 为空）。
     *
     * <p>为什么不能沿用四道：四道里的「组织不存在或已删除」「组织已停用」正是运营要清的两种状态——
     * 用四道拦住清空，等于把死语境永久钉在账号上。但也不能无条件放行：必须「确实绑过」（防无效写），
     * 组织还活着时仍要过范围 403（不许清别人院区的配置）。</p>
     */
    private void requireClearableOrg(long tenantId, long userId, long orgId) {
        Long rows = jdbc.queryForObject(
                "select count(*) from user_roles where tenant_id = ? and user_id = ? and org_id = ?",
                Long.class, tenantId, userId, orgId);
        if (rows == null || rows == 0L) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "该语境下没有任何授权行，无需清空（orgId=" + orgId + "）");
        }
        List<Map<String, Object>> orgs = jdbc.queryForList(
                "select id, name, deleted_at from organizations where tenant_id = ? and id = ?", tenantId, orgId);
        // 组织已被逻辑删除（表里还有行、`deleted_at` 有值）：孤儿语境，允许清空（收紧权限的方向）。
        // 注意必须看 deleted_at，不能只看「表里有没有这一行」——逻辑删除的行还在。
        if (orgs.isEmpty() || orgs.get(0).get("deleted_at") != null) {
            return;
        }
        if (!campusResolver.allowsOrg(orgId)) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "该语境不在你的数据范围，不能清空它的授权：" + orgName(tenantId, orgId) + "（#" + orgId + "）");
        }
    }

    private String orgName(long tenantId, long orgId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select name from organizations where tenant_id = ? and id = ? and deleted_at is null", tenantId, orgId);
        return rows.isEmpty() || rows.get(0).get("name") == null ? "#" + orgId : String.valueOf(rows.get(0).get("name"));
    }

    /**
     * v4.0：账号「组织语境」绑定前的四道校验。
     *
     * <p>为什么必须校验：{@code user_roles.org_id} 是 {@code DataScopeService} 解析 ORG/SELF/UPWARD
     * 范围的唯一来源。绑一个楼层/房间节点，范围比对时按 id 永远匹配不上院区——账号会「绑了却等于没绑」；
     * 绑一个已停用组织，等于给了个看不见任何数据的空范围。这两类都必须在写入前 400 挡掉，不能留给
     * 运行期去「静默失效」。范围校验（403）是为了不让院区管理员把别人绑到自己看不见的院区——
     * 那等于绕过院区边界给自己人扩权。</p>
     */
    private void requireBindableOrg(long tenantId, long orgId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, name, type, status from organizations where tenant_id = ? and id = ? and deleted_at is null",
                tenantId, orgId);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "组织不存在或已删除，不能作为角色语境（orgId=" + orgId + "）");
        }
        Map<String, Object> org = rows.get(0);
        String name = String.valueOf(org.get("name"));
        // 坑：status 是 tinyint(1)，JDBC 会直接映射成 Boolean，不能只按数字取
        if (statusValue(org.get("status")) != 1) {
            throw new BizException(ErrorCode.PARAM_INVALID, "组织已停用，不能作为角色语境：" + name + "（#" + orgId + "）");
        }
        String type = String.valueOf(org.get("type"));
        if (!BINDABLE_NODE_TYPES.contains(type)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "角色语境只能绑机构（ORG）或院区（CAMPUS）节点，楼层/房间节点绑了也不会生效范围："
                            + name + "(" + type + ")");
        }
        if (!campusResolver.allowsOrg(orgId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "该组织不在你的数据范围，不能给它绑定角色语境：" + name + "（#" + orgId + "）");
        }
    }

    /**
     * 账号可绑的组织语境目录（`ORG`/`CAMPUS` 节点）；与角色「数据范围」共用同一份目录 SQL。
     *
     * <p>v4.4 起**按调用者数据范围过滤**：目录查询仍是 {@link RoleService#orgCandidates} 那一份，
     * 过滤在这里后置——角色「数据范围」对话框必须能看到全院节点（给 CUSTOM 范围挑目标），所以不能
     * 直接改 {@code RoleService}。写入侧的 403 校验照旧保留，过滤只是让下拉不再出现别人的院区。</p>
     */
    public List<Map<String, Object>> orgCandidates() {
        return orgCandidates(null);
    }

    /**
     * v4.4：候选目录 + 该账号已绑、却不在候选里的「孤儿语境」。
     *
     * <p>为什么要把孤儿语境塞回目录：组织被删/停用后，`user_roles` 里还有行，但组织已不在活目录里、
     * `campusOfOrg` 对已删组织返回 null（范围判定必 false），于是它既选不中、也清不掉——「要彻底撤销
     * 请取消勾选后保存」就成了空话。把已绑语境并回下拉并带上 {@code state}，运营才能选中它清空或改绑。</p>
     *
     * @param userId 传了就并入该账号已绑语境；{@code state} = {@code ACTIVE}/{@code STOPPED}/{@code DELETED}/{@code MISSING}
     */
    public List<Map<String, Object>> orgCandidates(Long userId) {
        long tenantId = TenantContext.requireTenantId();
        List<Map<String, Object>> all = roleService.orgCandidates(tenantId);
        List<Map<String, Object>> out = new ArrayList<>(all.size());
        Set<Long> seen = new LinkedHashSet<>();
        for (Map<String, Object> o : all) {
            Long id = num(o.get("id"));
            if (id == null || !campusResolver.allowsOrg(id)) {
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>(o);
            copy.put("state", "ACTIVE");
            copy.put("bound", Boolean.FALSE);
            out.add(copy);
            seen.add(id);
        }
        if (userId == null) {
            return out;
        }
        // 该死语境的名字必须留着（join 不带 deleted_at 条件），否则运营认不出要清的是哪个院区
        List<Map<String, Object>> bound = jdbc.queryForList(
                "select ur.org_id, max(o.name) as org_name, max(o.type) as org_type, "
                        + "max(o.status) as org_status, max(o.deleted_at) as org_deleted_at "
                        + "from user_roles ur "
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "where ur.tenant_id = ? and ur.user_id = ? and ur.org_id > 0 "
                        + "group by ur.org_id order by ur.org_id",
                tenantId, userId);
        for (Map<String, Object> row : bound) {
            Long orgId = num(row.get("org_id"));
            if (orgId == null || orgId == 0L) {
                continue;
            }
            if (seen.contains(orgId)) {
                for (Map<String, Object> item : out) {
                    if (orgId.equals(num(item.get("id")))) {
                        item.put("bound", Boolean.TRUE);
                    }
                }
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", orgId);
            item.put("name", row.get("org_name"));
            item.put("type", row.get("org_type"));
            item.put("path", null);
            item.put("state", orgState(row.get("org_deleted_at"), row.get("org_status"), row.get("org_name")));
            item.put("bound", Boolean.TRUE);
            item.put("orphan", Boolean.TRUE);
            out.add(item);
        }
        return out;
    }

    /**
     * 批量填 {@code orgBindings}：一次查询按本页用户取「在哪些组织语境里担任角色」。
     * 不逐行查（列表页 N+1），也不把 user_roles 展开成多行——展示是「绑在哪」，不是「有哪些角色」。
     */
    private void fillOrgBindings(List<User> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        long tenantId = TenantContext.requireTenantId();
        List<Long> ids = new ArrayList<>();
        for (User u : records) {
            if (u.getId() != null) {
                ids.add(u.getId());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        String in = String.join(",", Collections.nCopies(ids.size(), "?"));
        // 坑：`queryForList(sql, tenantId, ids.toArray())` 会把 Object[] 当一个实参塞进 varargs
        Object[] args = new Object[ids.size() + 1];
        args[0] = tenantId;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select ur.user_id, ur.org_id, max(o.name) as org_name, max(o.status) as org_status, "
                        + "max(o.deleted_at) as org_deleted_at from user_roles ur "
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "where ur.tenant_id = ? and ur.user_id in (" + in + ") "
                        + "group by ur.user_id, ur.org_id order by ur.user_id, ur.org_id",
                args);
        Map<Long, List<Map<String, Object>>> byUser = new HashMap<>();
        for (Map<String, Object> row : rows) {
            Long userId = num(row.get("user_id"));
            Long orgId = num(row.get("org_id"));
            if (userId == null) {
                continue;
            }
            Map<String, Object> bind = new LinkedHashMap<>();
            bind.put("orgId", orgId == null ? 0L : orgId);
            bind.put("orgName", orgId == null || orgId == 0L ? null : row.get("org_name"));
            bind.put("orgState", orgId == null || orgId == 0L
                    ? "GLOBAL" : orgState(row.get("org_deleted_at"), row.get("org_status"), row.get("org_name")));
            byUser.computeIfAbsent(userId, k -> new ArrayList<>()).add(bind);
        }
        for (User u : records) {
            u.setOrgBindings(byUser.getOrDefault(u.getId(), List.of()));
        }
    }

    /**
     * v4.4：语境状态。{@code DELETED}＝组织逻辑删除（行还在、名字还在，但已经不可能再作为语境使用）；
     * {@code STOPPED}＝组织停用（`status != 1`，能清空但不能再往里加角色）；{@code MISSING}＝组织表里
     * 已经没有这一行（历史脏数据）；{@code ACTIVE}＝正常。
     */
    private static String orgState(Object deletedAt, Object status, Object name) {
        if (deletedAt != null) {
            return "DELETED";
        }
        if (name == null) {
            return "MISSING";
        }
        return statusValue(status) == 1 ? "ACTIVE" : "STOPPED";
    }

    private static int statusValue(Object raw) {
        if (raw instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (raw instanceof Number n) {
            return n.intValue();
        }
        return raw == null ? 0 : Integer.parseInt(String.valueOf(raw));
    }

    private static Long num(Object o) {
        if (o == null) {
            return null;
        }
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    private static int checkStatus(Integer status) {
        if (status != 0 && status != 1) {
            throw new BizException(ErrorCode.PARAM_INVALID, "status 只能是 0（禁用）或 1（正常）");
        }
        return status;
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

    public record CreateCmd(String username, String password, String realName, String phone, String email,
                            String userType, Integer status, List<Long> roleIds, String teamName) {
    }

    /** v5.32：`teamName` 为 null = 不改；空串/纯空白 = 清空（落 null） */
    public record UpdateCmd(String realName, String phone, String email, Integer status, String teamName) {
    }

    /** v4.1 改绑结果：{@code remainingFromRoleIds} 是还留在源语境里的角色数（搬了子集时不为 0） */
    public record MoveResult(long userId, long fromOrgId, long toOrgId, List<Long> movedRoleIds,
                             List<Long> toOrgRoleIds, int remainingFromRoles) {
    }
}
