package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 家属授权关系。生成列 is_active（deleted_at 为空且 status=ACTIVE 时为 1）不映射。
 * 撤销时 status=REVOKED 使 is_active 变 NULL，唯一键腾出位置，后续可再授予——留痕且不撞键。
 */
@TableName("elder_family_authorizations")
public class ElderFamilyAuthorization {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long elderId;
    private Long userId;
    private String relation;
    private String authScope;
    private LocalDate validFrom;
    private LocalDate validUntil;
    private String status;
    private Long grantedBy;
    private LocalDateTime grantedAt;
    private LocalDateTime revokedAt;
    private Long operatorId;
    private LocalDateTime createdAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public Long getUserId() { return userId; } public void setUserId(Long userId) { this.userId = userId; }
    public String getRelation() { return relation; } public void setRelation(String relation) { this.relation = relation; }
    public String getAuthScope() { return authScope; } public void setAuthScope(String authScope) { this.authScope = authScope; }
    public LocalDate getValidFrom() { return validFrom; } public void setValidFrom(LocalDate validFrom) { this.validFrom = validFrom; }
    public LocalDate getValidUntil() { return validUntil; } public void setValidUntil(LocalDate validUntil) { this.validUntil = validUntil; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public Long getGrantedBy() { return grantedBy; } public void setGrantedBy(Long grantedBy) { this.grantedBy = grantedBy; }
    public LocalDateTime getGrantedAt() { return grantedAt; } public void setGrantedAt(LocalDateTime grantedAt) { this.grantedAt = grantedAt; }
    public LocalDateTime getRevokedAt() { return revokedAt; } public void setRevokedAt(LocalDateTime revokedAt) { this.revokedAt = revokedAt; }
    public Long getOperatorId() { return operatorId; } public void setOperatorId(Long operatorId) { this.operatorId = operatorId; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
