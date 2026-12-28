package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 家属授权明细（模块/字段/记录类型/时段）。无 deleted_at 列。 */
@TableName("family_auth_scopes")
public class FamilyAuthScope {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long authorizationId;
    private String scopeType;
    private String scopeKey;
    private String permission;
    private LocalDate validFrom;
    private LocalDate validUntil;
    private LocalDateTime createdAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getAuthorizationId() { return authorizationId; } public void setAuthorizationId(Long authorizationId) { this.authorizationId = authorizationId; }
    public String getScopeType() { return scopeType; } public void setScopeType(String scopeType) { this.scopeType = scopeType; }
    public String getScopeKey() { return scopeKey; } public void setScopeKey(String scopeKey) { this.scopeKey = scopeKey; }
    public String getPermission() { return permission; } public void setPermission(String permission) { this.permission = permission; }
    public LocalDate getValidFrom() { return validFrom; } public void setValidFrom(LocalDate validFrom) { this.validFrom = validFrom; }
    public LocalDate getValidUntil() { return validUntil; } public void setValidUntil(LocalDate validUntil) { this.validUntil = validUntil; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
