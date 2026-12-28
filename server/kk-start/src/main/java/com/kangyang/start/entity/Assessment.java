package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/** 能力/风险评估。唯一键 (tenant, elder, type, scaleCode, scaleVersion, versionNo)，历史不可变。 */
@TableName("assessments")
public class Assessment {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long elderId;
    private String assessmentType;
    private String scaleCode;
    private String scaleVersion;
    private String purpose;
    private Integer versionNo;
    private Long assessorId;
    private LocalDateTime assessedAt;
    private BigDecimal score;
    private String level;
    /** v5.59（V11 列）：AUTO=按总分分档自动判定 / MANUAL=人工填写 / NULL=V11 之前的历史记录 */
    private String levelSource;
    private String riskItems;
    private String conclusion;
    private LocalDate validUntil;
    private String source;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long updatedBy;
    private LocalDateTime updatedAt;

    /**
     * v5.59 瞬态字段（不入库）：这次请求的等级是不是由总分分档规则算出来的。
     * 新建时 {@code true} = 自动判定；列表里历史行为 {@code false} = 只是建议、没落库；{@code null} = 人工填过，不做解释。
     */
    @TableField(exist = false)
    private Boolean levelAuto;

    /** v5.59 瞬态字段（不入库）：分档规则原文或“该量表未定义自动分档”的说明。 */
    @TableField(exist = false)
    private String levelRule;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public String getAssessmentType() { return assessmentType; } public void setAssessmentType(String assessmentType) { this.assessmentType = assessmentType; }
    public String getScaleCode() { return scaleCode; } public void setScaleCode(String scaleCode) { this.scaleCode = scaleCode; }
    public String getScaleVersion() { return scaleVersion; } public void setScaleVersion(String scaleVersion) { this.scaleVersion = scaleVersion; }
    public String getPurpose() { return purpose; } public void setPurpose(String purpose) { this.purpose = purpose; }
    public Integer getVersionNo() { return versionNo; } public void setVersionNo(Integer versionNo) { this.versionNo = versionNo; }
    public Long getAssessorId() { return assessorId; } public void setAssessorId(Long assessorId) { this.assessorId = assessorId; }
    public LocalDateTime getAssessedAt() { return assessedAt; } public void setAssessedAt(LocalDateTime assessedAt) { this.assessedAt = assessedAt; }
    public BigDecimal getScore() { return score; } public void setScore(BigDecimal score) { this.score = score; }
    public String getLevel() { return level; } public void setLevel(String level) { this.level = level; }
    public String getLevelSource() { return levelSource; } public void setLevelSource(String levelSource) { this.levelSource = levelSource; }
    public String getRiskItems() { return riskItems; } public void setRiskItems(String riskItems) { this.riskItems = riskItems; }
    public String getConclusion() { return conclusion; } public void setConclusion(String conclusion) { this.conclusion = conclusion; }
    public LocalDate getValidUntil() { return validUntil; } public void setValidUntil(LocalDate validUntil) { this.validUntil = validUntil; }
    public String getSource() { return source; } public void setSource(String source) { this.source = source; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUpdatedBy() { return updatedBy; } public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Boolean getLevelAuto() { return levelAuto; } public void setLevelAuto(Boolean levelAuto) { this.levelAuto = levelAuto; }
    public String getLevelRule() { return levelRule; } public void setLevelRule(String levelRule) { this.levelRule = levelRule; }
}
