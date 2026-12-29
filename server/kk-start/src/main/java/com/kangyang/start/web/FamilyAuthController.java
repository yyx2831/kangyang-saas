package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.entity.ElderFamilyAuthorization;
import com.kangyang.start.entity.FamilyAuthScope;
import com.kangyang.start.service.FamilyAuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 家属授权。grant 内含明细（模块/字段/记录类型/时段）；
 * 撤销后 is_active 生成列变 NULL，同一位家属可再授予，历史记录仍在。
 */
@RestController
@RequestMapping("/api/v1/family-auths")
public class FamilyAuthController {

    private final FamilyAuthService familyAuthService;

    public FamilyAuthController(FamilyAuthService familyAuthService) {
        this.familyAuthService = familyAuthService;
    }

    @GetMapping
    @RequiresPerm("data.consent.manage")
    @Audit(action = "family.auth.list", module = "data", resourceType = "elder_family_authorization", dedupeDaily = true)
    public ApiResult<List<ElderFamilyAuthorization>> list(@RequestParam(required = false) Long elderId,
                                                          @RequestParam(required = false) String status) {
        return ApiResult.ok(familyAuthService.list(elderId, status));
    }

    @GetMapping("/{id}/scopes")
    @RequiresPerm("data.consent.manage")
    @Audit(action = "family.auth.scope.list", module = "data", resourceType = "family_auth_scope", dedupeDaily = true)
    public ApiResult<List<FamilyAuthScope>> scopes(@PathVariable long id) {
        return ApiResult.ok(familyAuthService.scopesOf(id));
    }

    @PostMapping
    @RequiresPerm("data.consent.manage")
    @Idempotent(bizType = "family.auth.grant", ttlSeconds = 120)
    @Audit(action = "family.auth.grant", module = "data", resourceType = "elder_family_authorization")
    public ApiResult<Map<String, Object>> grant(@RequestBody FamilyAuthService.GrantCmd cmd) {
        return ApiResult.ok(familyAuthService.grant(cmd));
    }

    @PostMapping("/{id}/revoke")
    @RequiresPerm("data.consent.manage")
    @Audit(action = "family.auth.revoke", module = "data", resourceType = "elder_family_authorization")
    public ApiResult<Map<String, Object>> revoke(@PathVariable long id) {
        return ApiResult.ok(familyAuthService.revoke(id));
    }
}
