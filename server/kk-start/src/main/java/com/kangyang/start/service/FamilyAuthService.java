package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.databind.ObjectMapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.ElderFamilyAuthorization;
import com.kangyang.start.entity.FamilyAuthScope;
import com.kangyang.start.entity.User;
import com.kangyang.start.mapper.ElderFamilyAuthorizationMapper;
import com.kangyang.start.mapper.FamilyAuthScopeMapper;
import com.kangyang.start.mapper.UserMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 家属授权：谁（家属账号）能看/录哪位老人、哪些模块与字段、什么时段。
 * 唯一键 (tenant, elder, user, is_active) 保证"一位家属对一位老人只有一条生效授权"；
 * 撤销把 status 改成 REVOKED（is_active 生成列随之变 NULL），历史留痕且下次能再授予。
 */
@Service
public class FamilyAuthService {

    private static final Set<String> SCOPE_TYPES = Set.of("MODULE", "FIELD", "RECORD", "TIME");
    private static final Set<String> PERMISSIONS = Set.of("READ", "WRITE");

    private final ElderFamilyAuthorizationMapper authMapper;
    private final FamilyAuthScopeMapper scopeMapper;
    private final UserMapper userMapper;
    private final ElderService elderService;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public FamilyAuthService(ElderFamilyAuthorizationMapper authMapper, FamilyAuthScopeMapper scopeMapper,
                             UserMapper userMapper, ElderService elderService, ObjectMapper json, JdbcTemplate jdbc) {
        this.authMapper = authMapper;
        this.scopeMapper = scopeMapper;
        this.userMapper = userMapper;
        this.elderService = elderService;
        this.json = json;
        this.jdbc = jdbc;
    }

    public List<ElderFamilyAuthorization> list(Long elderId, String status) {
        LambdaQueryWrapper<ElderFamilyAuthorization> w = new LambdaQueryWrapper<>();
        if (elderId != null && elderId > 0) {
            w.eq(ElderFamilyAuthorization::getElderId, elderId);
        }
        if (status != null && !status.isBlank()) {
            w.eq(ElderFamilyAuthorization::getStatus, status.trim());
        }
        w.orderByDesc(ElderFamilyAuthorization::getGrantedAt).orderByDesc(ElderFamilyAuthorization::getId);
        return authMapper.selectList(w);
    }

    public List<FamilyAuthScope> scopesOf(long authorizationId) {
        return scopeMapper.selectList(new LambdaQueryWrapper<FamilyAuthScope>()
                .eq(FamilyAuthScope::getAuthorizationId, authorizationId)
                .orderByAsc(FamilyAuthScope::getScopeType)
                .orderByAsc(FamilyAuthScope::getScopeKey));
    }

    @Transactional
    public Map<String, Object> grant(GrantCmd cmd) {
        if (cmd.elderId() == null || cmd.elderId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "elderId 不能为空");
        }
        if (cmd.userId() == null || cmd.userId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "userId 不能为空");
        }
        elderService.requireElder(cmd.elderId());
        User u = userMapper.selectById(cmd.userId());
        if (u == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "家属账号不存在：" + cmd.userId());
        }
        if (!"FAMILY".equals(u.getUserType())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "只有 FAMILY 类型的账号能做家属授权，当前是 " + u.getUserType());
        }
        LocalDate from = cmd.validFrom() == null ? LocalDate.now() : cmd.validFrom();
        if (cmd.validUntil() != null && cmd.validUntil().isBefore(from)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "validUntil 不能早于 validFrom");
        }

        ElderFamilyAuthorization a = new ElderFamilyAuthorization();
        a.setTenantId(TenantContext.requireTenantId());
        a.setElderId(cmd.elderId());
        a.setUserId(cmd.userId());
        a.setRelation(cmd.relation());
        a.setAuthScope(jsonText(cmd.authScope() == null ? List.of() : cmd.authScope()));
        a.setValidFrom(from);
        a.setValidUntil(cmd.validUntil());
        a.setStatus("ACTIVE");
        a.setGrantedBy(TenantContext.currentUserIdOrZero());
        a.setGrantedAt(LocalDateTime.now());
        a.setOperatorId(TenantContext.currentUserIdOrZero());
        try {
            authMapper.insert(a);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该家属对该老人已有生效授权，先撤销再重新授予");
        }

        List<Long> scopeIds = writeScopes(a.getId(), from, cmd.validUntil(), cmd.scopes());
        return Map.of("authorizationId", a.getId(), "scopeIds", scopeIds);
    }

    @Transactional
    public Map<String, Object> revoke(long id) {
        ElderFamilyAuthorization a = authMapper.selectById(id);
        if (a == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "家属授权不存在：" + id);
        }
        if ("REVOKED".equals(a.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该授权已撤销于 " + a.getRevokedAt());
        }
        jdbc.update("update elder_family_authorizations set status = 'REVOKED', revoked_at = now(3) " +
                        "where tenant_id = ? and id = ?",
                TenantContext.requireTenantId(), id);
        return Map.of("authorizationId", id, "status", "REVOKED");
    }

    private List<Long> writeScopes(long authId, LocalDate from, LocalDate until, List<ScopeCmd> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return List.of();
        }
        return scopes.stream().map(s -> {
            String type = checkEnum(s.scopeType(), SCOPE_TYPES, "scopeType");
            String key = requireText(s.scopeKey(), "scopeKey", 1, 128);
            String perm = checkEnum(s.permission() == null ? "READ" : s.permission(), PERMISSIONS, "permission");
            FamilyAuthScope sc = new FamilyAuthScope();
            sc.setTenantId(TenantContext.requireTenantId());
            sc.setAuthorizationId(authId);
            sc.setScopeType(type);
            sc.setScopeKey(key);
            sc.setPermission(perm);
            sc.setValidFrom(s.validFrom() == null ? from : s.validFrom());
            sc.setValidUntil(s.validUntil() == null ? until : s.validUntil());
            scopeMapper.insert(sc);
            return sc.getId();
        }).toList();
    }

    private String jsonText(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "authScope 不是可序列化的 JSON 值");
        }
    }

    private static String checkEnum(String v, Set<String> allowed, String field) {
        if (v == null || v.isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空，只能是 " + allowed);
        }
        String t = v.trim();
        if (!allowed.contains(t)) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 只能是 " + allowed);
        }
        return t;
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

    public record GrantCmd(Long elderId, Long userId, String relation, Object authScope,
                           LocalDate validFrom, LocalDate validUntil, List<ScopeCmd> scopes) {
    }

    public record ScopeCmd(String scopeType, String scopeKey, String permission,
                           LocalDate validFrom, LocalDate validUntil) {
    }
}
