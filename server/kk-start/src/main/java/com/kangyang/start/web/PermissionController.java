package com.kangyang.start.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.entity.Permission;
import com.kangyang.start.mapper.PermissionMapper;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 权限点目录：平台级只读接口，给前端角色授权面板选点用 */
@RestController
@RequestMapping("/api/v1/permissions")
public class PermissionController {

    private final PermissionMapper permissionMapper;

    public PermissionController(PermissionMapper permissionMapper) {
        this.permissionMapper = permissionMapper;
    }

    @GetMapping
    @RequiresPerm("core.role.manage")
    @Audit(action = "perm.list", module = "core", resourceType = "permission", dedupeDaily = true)
    public ApiResult<List<Permission>> list(@RequestParam(required = false) String module) {
        LambdaQueryWrapper<Permission> w = new LambdaQueryWrapper<Permission>()
                .eq(Permission::getStatus, 1)
                .orderByAsc(Permission::getId);
        if (module != null && !module.isBlank()) {
            w.eq(Permission::getModuleCode, module.trim());
        }
        return ApiResult.ok(permissionMapper.selectList(w));
    }
}
