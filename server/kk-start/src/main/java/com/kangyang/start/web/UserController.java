package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.User;
import com.kangyang.start.service.AccountService;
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
 * 账号组接口。全部要求 core.user.manage；写操作都落审计。
 * 租户由 token 决定，路径里不出现 tenantId——跨租户访问在拦截器层就被 403。
 */
@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    private final AccountService accountService;

    public UserController(AccountService accountService) {
        this.accountService = accountService;
    }

    @GetMapping
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.list", module = "core", resourceType = "user", dedupeDaily = true)
    public ApiResult<PageResult<User>> list(@RequestParam(defaultValue = "1") long page,
                                           @RequestParam(defaultValue = "20") long size,
                                           @RequestParam(required = false) String keyword) {
        return ApiResult.ok(accountService.list(page, size, keyword));
    }

    /**
     * v4.4：账号「组织语境」候选目录。
     *
     * <p>两个变化：① 目录按**调用者数据范围**过滤（v4.0 时刻意不过滤，靠写入 403 兜底；机构一多，
     * 运营在别人的院区里选语境既无意义也容易误点）；② 传 {@code userId} 时，把**该账号已绑、但已不在
     * 候选里**的语境（组织已删/已停用/在自己范围外）追加到末尾并带 {@code state}，否则这些「死语境」
     * 在页面上根本选不中，也就永远清不掉。</p>
     */
    @GetMapping("/org-candidates")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.org.candidates", module = "core", resourceType = "organization", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> orgCandidates(@RequestParam(required = false) Long userId) {
        return ApiResult.ok(accountService.orgCandidates(userId));
    }

    @GetMapping("/{id}")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.get", module = "core", resourceType = "user", dedupeDaily = true)
    public ApiResult<User> get(@PathVariable long id) {
        return ApiResult.ok(accountService.get(id));
    }

    @PostMapping
    @RequiresPerm("core.user.manage")
    @Idempotent(bizType = "user.create", ttlSeconds = 120)
    @Audit(action = "user.create", module = "core", resourceType = "user")
    public ApiResult<User> create(@RequestBody AccountService.CreateCmd cmd) {
        return ApiResult.ok(accountService.create(cmd));
    }

    @PatchMapping("/{id}")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.update", module = "core", resourceType = "user")
    public ApiResult<User> update(@PathVariable long id, @RequestBody AccountService.UpdateCmd cmd) {
        return ApiResult.ok(accountService.update(id, cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.delete", module = "core", resourceType = "user")
    public ApiResult<Void> delete(@PathVariable long id) {
        accountService.delete(id);
        return ApiResult.ok();
    }

    @GetMapping("/{id}/roles")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.list", module = "core", resourceType = "user_role", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> roles(@PathVariable long id) {
        return ApiResult.ok(accountService.rolesOf(id));
    }

    /** v4.2：授权明细（来源 / 授予时间 / 生效期 / 当前状态），用于判断「这条授权能不能动」 */
    @GetMapping("/{id}/role-grants")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.grant.list", module = "core", resourceType = "user_role", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> roleGrants(@PathVariable long id) {
        return ApiResult.ok(accountService.roleGrants(id));
    }

    /**
     * v5.1：授权到期台账（只读）：已过期 + {@code days} 天内即将到期的授权行。
     * 状态是派生量，不靠定时任务改写；这里只负责「让人看得见」。
     */
    @GetMapping("/role-grants/expiring")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.grant.expiring", module = "core", resourceType = "user_role", dedupeDaily = true)
    public ApiResult<Map<String, Object>> expiringGrants(@RequestParam(defaultValue = "7") int days) {
        return ApiResult.ok(accountService.expiringGrants(days));
    }

    /**
     * v5.0：按单条授权行改期（{@code grantId} = {@code user_roles.id}，由 {@code GET /role-grants} 回）。
     * 只改这一行，同语境的其它授权行不受影响；{@code effectiveFrom}/{@code effectiveTo} 空串 = 该端不限。
     */
    @PatchMapping("/{id}/role-grants/{grantId}")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.grant.period", module = "core", resourceType = "user_role", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> patchGrantPeriod(@PathVariable long id, @PathVariable long grantId,
                                                          @RequestBody PatchPeriodCmd cmd) {
        return ApiResult.ok(accountService.patchPeriod(id, grantId, cmd.effectiveFrom(), cmd.effectiveTo()));
    }

    @PutMapping("/{id}/roles")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.set", module = "core", resourceType = "user_role")
    public ApiResult<Map<String, Object>> setRoles(@PathVariable long id, @RequestBody SetRolesCmd cmd) {
        List<Long> applied = accountService.setRoles(id, cmd.roleIds(), cmd.orgId(),
                cmd.effectiveFrom(), cmd.effectiveTo());
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("userId", id);
        data.put("orgId", cmd.orgId() == null ? 0L : cmd.orgId());
        data.put("roleIds", applied);
        // v4.3：回显归一成 yyyy-MM-dd HH:mm:ss（此前原样回请求串，ISO 输入就会回 ISO，与明细接口两套写法）
        data.put("effectiveFrom", AccountService.normalizedPeriod(cmd.effectiveFrom(), "effectiveFrom"));
        data.put("effectiveTo", AccountService.normalizedPeriod(cmd.effectiveTo(), "effectiveTo"));
        data.put("operatorId", TenantContext.currentUserIdOrZero());
        return ApiResult.ok(data);
    }

    @PostMapping("/{id}/roles/move")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.role.move", module = "core", resourceType = "user_role")
    public ApiResult<Map<String, Object>> moveRoles(@PathVariable long id, @RequestBody MoveRolesCmd cmd) {
        AccountService.MoveResult r = accountService.moveRoles(id, cmd.fromOrgId(), cmd.toOrgId(), cmd.roleIds());
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("userId", id);
        data.put("fromOrgId", r.fromOrgId());
        data.put("toOrgId", r.toOrgId());
        data.put("movedRoleIds", r.movedRoleIds());
        data.put("toOrgRoleIds", r.toOrgRoleIds());
        data.put("remainingFromRoles", r.remainingFromRoles());
        data.put("operatorId", TenantContext.currentUserIdOrZero());
        return ApiResult.ok(data);
    }

    /**
     * v5.2：强踢这个账号（让已签发的 token 立刻失效）。
     * 与「改授权」分工：改授权即时生效但不踢人；这里踢人但不改授权。
     */
    @PostMapping("/{id}/revoke-tokens")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.tokens.revoke", module = "core", resourceType = "user", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> revokeTokens(@PathVariable long id) {
        return ApiResult.ok(accountService.revokeTokens(id));
    }

    /** v4.2：{@code effectiveFrom}/{@code effectiveTo} 可空（null/空串＝该端不限），区间左闭右开 */
    public record SetRolesCmd(List<Long> roleIds, Long orgId, String effectiveFrom, String effectiveTo) {
    }

    /** v5.0：单条改期命令；两端都可空（空串/null ＝ 该端不限，区间左闭右开） */
    public record PatchPeriodCmd(String effectiveFrom, String effectiveTo) {
    }

    public record MoveRolesCmd(long fromOrgId, long toOrgId, List<Long> roleIds) {
    }
}
