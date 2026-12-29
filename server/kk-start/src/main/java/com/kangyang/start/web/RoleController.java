package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.entity.Role;
import com.kangyang.start.service.RoleService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 角色组接口。全部要求 core.role.manage。
 * 权限点目录（/api/v1/permissions）是平台表，不受租户过滤，单独一个控制器。
 */
@RestController
@RequestMapping("/api/v1/roles")
public class RoleController {

    private final RoleService roleService;

    public RoleController(RoleService roleService) {
        this.roleService = roleService;
    }

    @GetMapping
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.list", module = "core", resourceType = "role", dedupeDaily = true)
    public ApiResult<List<Role>> list() {
        return ApiResult.ok(roleService.list());
    }

    @GetMapping("/{id}")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.get", module = "core", resourceType = "role", dedupeDaily = true)
    public ApiResult<Role> get(@PathVariable long id) {
        return ApiResult.ok(roleService.get(id));
    }

    @PostMapping
    @RequiresPerm("core.role.manage")
    @Idempotent(bizType = "role.create", ttlSeconds = 120)
    @Audit(action = "role.create", module = "core", resourceType = "role")
    public ApiResult<Role> create(@RequestBody RoleService.CreateCmd cmd) {
        return ApiResult.ok(roleService.create(cmd));
    }

    @PatchMapping("/{id}")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.update", module = "core", resourceType = "role")
    public ApiResult<Role> update(@PathVariable long id, @RequestBody RoleService.UpdateCmd cmd) {
        return ApiResult.ok(roleService.update(id, cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.delete", module = "core", resourceType = "role")
    public ApiResult<Void> delete(@PathVariable long id) {
        roleService.delete(id);
        return ApiResult.ok();
    }

    @GetMapping("/{id}/permissions")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.perm.list", module = "core", resourceType = "role_permission", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> permissions(@PathVariable long id) {
        return ApiResult.ok(roleService.permissionsOf(id));
    }

    @PutMapping("/{id}/permissions")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.perm.set", module = "core", resourceType = "role_permission")
    public ApiResult<Map<String, Object>> setPermissions(@PathVariable long id, @RequestBody SetPermsCmd cmd) {
        List<Long> applied = roleService.setPermissions(id, cmd.permissionIds());
        return ApiResult.ok(Map.of("roleId", id, "permissionIds", applied));
    }

    /** 角色数据范围：类型 + CUSTOM 明细组织 + 可选组织目录（v3.7） */
    @GetMapping("/{id}/scope")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.scope.get", module = "core", resourceType = "data_scope_details", dedupeDaily = true)
    public ApiResult<Map<String, Object>> scope(@PathVariable long id) {
        return ApiResult.ok(roleService.scopeOf(id));
    }

    /** 覆盖式设置角色数据范围：CUSTOM 必须带明细，非 CUSTOM 不许带明细 */
    @PutMapping("/{id}/scope")
    @RequiresPerm("core.role.manage")
    @Audit(action = "role.scope.set", module = "core", resourceType = "data_scope_details")
    public ApiResult<Map<String, Object>> setScope(@PathVariable long id, @RequestBody RoleService.ScopeCmd cmd) {
        return ApiResult.ok(roleService.setScope(id, cmd.dataScopeType(), cmd.orgIds()));
    }

    public record SetPermsCmd(List<Long> permissionIds) {
    }
}
