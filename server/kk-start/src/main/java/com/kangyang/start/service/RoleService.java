package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.Permission;
import com.kangyang.start.entity.Role;
import com.kangyang.start.mapper.PermissionMapper;
import com.kangyang.start.mapper.RoleMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 角色：编码/名称/数据范围；权限点分配是覆盖式，撤销必须显式删关系（不靠"少传就算撤销"的隐式语义）。
 */
@Service
public class RoleService {

    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Set<String> SCOPE_TYPES = Set.of("ALL", "UPWARD", "ORG", "CUSTOM", "SELF");
    /** CUSTOM 明细只能落到「能承载数据归属的节点」：楼层/房间 node 在 DataScope 里永远匹配不上院区 id */
    private static final Set<String> SCOPE_NODE_TYPES = Set.of("ORG", "CAMPUS");

    private final RoleMapper roleMapper;
    private final PermissionMapper permissionMapper;
    private final JdbcTemplate jdbc;
    /** v5.2：改角色的权限点要立刻传给「持有这个角色的所有人」，不等他们的 token 重登 */
    private final com.kangyang.core.auth.PermService permService;

    public RoleService(RoleMapper roleMapper, PermissionMapper permissionMapper, JdbcTemplate jdbc,
                       com.kangyang.core.auth.PermService permService) {
        this.roleMapper = roleMapper;
        this.permissionMapper = permissionMapper;
        this.jdbc = jdbc;
        this.permService = permService;
    }

    public List<Role> list() {
        return roleMapper.selectList(new LambdaQueryWrapper<Role>().orderByAsc(Role::getId));
    }

    public Role get(long id) {
        Role r = roleMapper.selectById(id);
        if (r == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "角色不存在：" + id);
        }
        return r;
    }

    @Transactional
    public Role create(CreateCmd cmd) {
        String code = requireText(cmd.code(), "code");
        if (!CODE.matcher(code).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "角色编码必须大写字母开头，只含大写/数字/下划线，2–64 位");
        }
        String name = requireText(cmd.name(), "name");
        String scope = checkScope(cmd.dataScopeType());

        Role r = new Role();
        r.setTenantId(TenantContext.requireTenantId());
        r.setCode(code);
        r.setName(name);
        r.setDataScopeType(scope);
        r.setIsDefault(0);
        r.setStatus(1);
        try {
            roleMapper.insert(r);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID, "角色编码已存在：" + code);
        }
        if (cmd.permissionIds() != null && !cmd.permissionIds().isEmpty()) {
            setPermissions(r.getId(), cmd.permissionIds());
        }
        return r;
    }

    @Transactional
    public Role update(long id, UpdateCmd cmd) {
        Role r = get(id);
        if (cmd.name() != null) {
            r.setName(requireText(cmd.name(), "name"));
        }
        if (cmd.dataScopeType() != null) {
            String scope = checkScope(cmd.dataScopeType());
            if ("CUSTOM".equals(scope)) {
                // 只改类型不带明细 → 会得到一个「什么都看不到」的空范围，不如在这里挡住
                long details = jdbc.queryForObject(
                        "select count(*) from data_scope_details where role_id = ?", Long.class, r.getId());
                if (details == 0) {
                    throw new BizException(ErrorCode.PARAM_INVALID,
                            "改成 CUSTOM 前要先在「数据范围」里选组织明细；空明细等于这个角色什么都看不到");
                }
            } else {
                // 离开 CUSTOM 就把明细清掉，否则下次改回 CUSTOM 会静默复活一批旧组织
                jdbc.update("delete from data_scope_details where role_id = ?", r.getId());
            }
            r.setDataScopeType(scope);
        }
        if (cmd.status() != null) {
            if (cmd.status() != 0 && cmd.status() != 1) {
                throw new BizException(ErrorCode.PARAM_INVALID, "status 只能是 0 或 1");
            }
            r.setStatus(cmd.status());
        }
        roleMapper.updateById(r);
        return r;
    }

    /** 删角色：逻辑删行 + 清掉角色-权限与用户-角色关系，避免"删了角色还留着授权" */
    @Transactional
    public void delete(long id) {
        get(id);
        long tenantId = TenantContext.requireTenantId();
        // 必须在删授权行**之前**取「持有该角色的账号」——删完就查不到了
        permService.invalidateRole(tenantId, id);
        roleMapper.deleteById(id);
        jdbc.update("delete from role_permissions where role_id = ?", id);
        jdbc.update("delete from user_roles where role_id = ? and tenant_id = ?",
                id, TenantContext.requireTenantId());
    }

    public List<Map<String, Object>> permissionsOf(long roleId) {
        get(roleId);
        return jdbc.queryForList(
                "select p.id, p.code, p.name, p.type, p.module_code from permissions p " +
                        "join role_permissions rp on rp.permission_id = p.id " +
                        "where rp.role_id = ? and p.deleted_at is null order by p.id", roleId);
    }

    @Transactional
    public List<Long> setPermissions(long roleId, List<Long> permissionIds) {
        get(roleId);
        List<Long> ids = permissionIds == null ? List.of()
                : permissionIds.stream().filter(Objects::nonNull).distinct().toList();
        if (!ids.isEmpty()) {
            long found = permissionMapper.selectCount(new LambdaQueryWrapper<Permission>().in(Permission::getId, ids));
            if (found != ids.size()) {
                throw new BizException(ErrorCode.PARAM_INVALID, "有权限点不存在或已失效");
            }
        }
        jdbc.update("delete from role_permissions where role_id = ?", roleId);
        for (Long pid : ids) {
            jdbc.update("insert into role_permissions (role_id, permission_id) values (?,?)", roleId, pid);
        }
        // v5.2：改的是「这个角色能做什么」，持有它的人下一次请求就该按新权限判定
        permService.invalidateRole(TenantContext.requireTenantId(), roleId);
        return ids;
    }

    private static String checkScope(String scope) {
        String s = (scope == null || scope.isBlank()) ? "SELF" : scope.trim().toUpperCase();
        if (!SCOPE_TYPES.contains(s)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "dataScopeType 只能是 " + SCOPE_TYPES);
        }
        return s;
    }

    private static String requireText(String v, String field) {
        if (v == null || v.isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
        }
        return v.trim();
    }

    /**
     * 角色的数据范围（v3.7）：类型 + CUSTOM 明细组织 + 可选组织目录（机构/院区节点）。
     * 目录随响应一起给，前端配范围时不用再掉一个组织接口。
     */
    public Map<String, Object> scopeOf(long roleId) {
        Role r = get(roleId);
        List<Long> orgIds = jdbc.queryForList(
                "select org_id from data_scope_details where role_id = ? order by org_id", Long.class, roleId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("roleId", roleId);
        out.put("dataScopeType", r.getDataScopeType());
        out.put("orgIds", orgIds);
        out.put("candidates", orgCandidates(TenantContext.requireTenantId()));
        return out;
    }

    /**
     * 设置角色数据范围（覆盖式）：类型 + 明细组织集合。
     *
     * <p>口径：{@code CUSTOM} 必须至少选一个组织（漏配明细在 {@code DataScopeService} 里是空范围，
     * 等于账号什么都看不到，这里提前挡住）；非 {@code CUSTOM} 的明细没有语义，一并清空，
     * 避免「类型改了明细还留着」被下一次读成 CUSTOM。明细只能是 {@code ORG}/{@code CAMPUS} 节点。</p>
     */
    @Transactional
    public Map<String, Object> setScope(long roleId, String dataScopeType, List<Long> orgIds) {
        Role r = get(roleId);
        String scope = checkScope(dataScopeType);
        long tenantId = TenantContext.requireTenantId();
        List<Long> ids = orgIds == null ? List.of()
                : orgIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
        if ("CUSTOM".equals(scope) && ids.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "CUSTOM 至少要选一个组织；漏配明细等于这个角色什么都看不到");
        }
        if (!"CUSTOM".equals(scope) && !ids.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有 CUSTOM 才需要组织明细；" + scope + " 的范围由账号绑定组织决定");
        }
        if (!ids.isEmpty()) {
            String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            // 坑：`queryForList(sql, tenantId, ids.toArray())` 会把 Object[] 当成一个实参塞进 varargs，
            // 第二个占位符就绑到一个数组上，查出来 0 行（表现为「组织不存在」）。必须自己拼成一维参数数组。
            Object[] args = new Object[ids.size() + 1];
            args[0] = tenantId;
            for (int i = 0; i < ids.size(); i++) {
                args[i + 1] = ids.get(i);
            }
            List<Map<String, Object>> found = jdbc.queryForList(
                    "select id, name, type from organizations where tenant_id = ? and deleted_at is null "
                            + "and status = 1 and id in (" + in + ")",
                    args);
            if (found.size() != ids.size()) {
                throw new BizException(ErrorCode.PARAM_INVALID, "有组织不存在、已停用或不属于本租户：" + ids);
            }
            for (Map<String, Object> org : found) {
                String type = String.valueOf(org.get("type"));
                if (!SCOPE_NODE_TYPES.contains(type)) {
                    throw new BizException(ErrorCode.PARAM_INVALID,
                            "明细只能选机构（ORG）或院区（CAMPUS）节点，楼层/房间节点在数据范围里匹配不上："
                                    + org.get("name") + "(" + type + ")");
                }
            }
        }
        jdbc.update("delete from data_scope_details where role_id = ?", roleId);
        for (Long orgId : ids) {
            jdbc.update("insert into data_scope_details (role_id, org_id) values (?,?)", roleId, orgId);
        }
        r.setDataScopeType(scope);
        roleMapper.updateById(r);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("roleId", roleId);
        out.put("dataScopeType", scope);
        out.put("orgIds", ids);
        return out;
    }

    /**
     * 可承载数据归属的组织目录（`ORG`/`CAMPUS` 节点，按 path 排序）。
     * v4.0 起账号「组织语境」也复用这一份目录，避免角色范围与账号绑定两处各写一条 SQL、口径漂移。
     */
    public List<Map<String, Object>> orgCandidates(long tenantId) {
        return jdbc.queryForList(
                "select id, name, type, path from organizations where tenant_id = ? and deleted_at is null "
                        + "and status = 1 and type in ('ORG','CAMPUS') order by path, id",
                tenantId);
    }

    public record CreateCmd(String code, String name, String dataScopeType, List<Long> permissionIds) {
    }

    public record UpdateCmd(String name, String dataScopeType, Integer status) {
    }

    public record ScopeCmd(String dataScopeType, List<Long> orgIds) {
    }
}
