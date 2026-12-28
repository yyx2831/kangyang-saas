package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/** 敏感个人信息单独同意台账（个保法留痕）。scope 是 JSON 字符串。 */
@TableName("consent_records")
public class ConsentRecord {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String subjectType;
    private Long subjectId;
    private Long elderId;
    private String consentType;
    private String purpose;
    private String scope;
    private String consentVersion;
    private String consentTextHash;
    private String consentTextSnapshot;
    private LocalDateTime consentedAt;
    private String channel;
    private LocalDateTime revokedAt;
    private Long operatorId;
    private String evidencePath;
    private LocalDateTime createdAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getSubjectType() { return subjectType; } public void setSubjectType(String subjectType) { this.subjectType = subjectType; }
    public Long getSubjectId() { return subjectId; } public void setSubjectId(Long subjectId) { this.subjectId = subjectId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public String getConsentType() { return consentType; } public void setConsentType(String consentType) { this.consentType = consentType; }
    public String getPurpose() { return purpose; } public void setPurpose(String purpose) { this.purpose = purpose; }
    public String getScope() { return scope; } public void setScope(String scope) { this.scope = scope; }
    public String getConsentVersion() { return consentVersion; } public void setConsentVersion(String consentVersion) { this.consentVersion = consentVersion; }
    public String getConsentTextHash() { return consentTextHash; } public void setConsentTextHash(String consentTextHash) { this.consentTextHash = consentTextHash; }
    public String getConsentTextSnapshot() { return consentTextSnapshot; } public void setConsentTextSnapshot(String consentTextSnapshot) { this.consentTextSnapshot = consentTextSnapshot; }
    public LocalDateTime getConsentedAt() { return consentedAt; } public void setConsentedAt(LocalDateTime consentedAt) { this.consentedAt = consentedAt; }
    public String getChannel() { return channel; } public void setChannel(String channel) { this.channel = channel; }
    public LocalDateTime getRevokedAt() { return revokedAt; } public void setRevokedAt(LocalDateTime revokedAt) { this.revokedAt = revokedAt; }
    public Long getOperatorId() { return operatorId; } public void setOperatorId(Long operatorId) { this.operatorId = operatorId; }
    public String getEvidencePath() { return evidencePath; } public void setEvidencePath(String evidencePath) { this.evidencePath = evidencePath; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
