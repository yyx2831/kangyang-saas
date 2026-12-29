package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.tenant.TenantIgnore;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.Organization;
import com.kangyang.start.entity.User;
import com.kangyang.start.mapper.OrganizationMapper;
import com.kangyang.start.mapper.UserMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 骨架演示接口，只证明四件事能协同工作：租户过滤、平台通道、统一异常、审计与幂等。
 */
@RestController
@RequestMapping("/api/v1/demo")
public class DemoController {

    private final UserMapper userMapper;
    private final OrganizationMapper organizationMapper;
    private final JdbcTemplate jdbc;

    public DemoController(UserMapper userMapper, OrganizationMapper organizationMapper, JdbcTemplate jdbc) {
        this.userMapper = userMapper;
        this.organizationMapper = organizationMapper;
        this.jdbc = jdbc;
    }

    /** 租户表查询：SQL 由插件自动带 tenant_id 条件；并要求权限点 core.user.manage */
    @GetMapping("/users")
    @RequiresPerm("core.user.manage")
    @Audit(action = "user.list", module = "core", resourceType = "user", dedupeDaily = true)
    public ApiResult<List<User>> users() {
        return ApiResult.ok(userMapper.selectList(null));
    }

    /** 平台通道：不要求租户标识，查平台级表 plans */
    @GetMapping("/plans")
    @TenantIgnore
    @Audit(action = "plan.list", module = "core", resourceType = "plan", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> plans() {
        return ApiResult.ok(jdbc.queryForList("select id, code, name from plans order by id"));
    }

    /** 统一异常：业务异常 → 400 + 业务码 */
    @GetMapping("/boom")
    public ApiResult<Void> boom() {
        throw new BizException(ErrorCode.BIZ_ERROR, "演示：业务异常被统一接管");
    }

    /** 幂等 + 审计：同 key 第二次调用 409 */
    @PostMapping("/orgs")
    @Idempotent(bizType = "org.create", ttlSeconds = 120)
    @Audit(action = "org.create", module = "core", resourceType = "organization")
    public ApiResult<Long> createOrg(@RequestParam String name,
                                     @RequestParam(defaultValue = "ORG") String type) {
        Organization org = new Organization();
        org.setParentId(0L);
        org.setPath("/0/");
        org.setName(name);
        org.setType(type);
        org.setLevel(0);
        org.setSort(0);
        org.setStatus(1);
        organizationMapper.insert(org);
        return ApiResult.ok(org.getId());
    }
}
