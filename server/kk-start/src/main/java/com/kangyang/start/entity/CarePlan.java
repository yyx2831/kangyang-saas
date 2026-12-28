package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 照护计划。plan_no 属永久唯一白名单：裸唯一键，删后不许重建同号。items 存 JSON 文本。 */
@TableName("care_plans")
public class CarePlan {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long elderId;
    private String planNo;
    private String careLevel;
    private String items;
    private LocalDate effectiveFrom;
    private LocalDate effectiveTo;
    private Long reviewerId;
    private String status;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long updatedBy;
    private LocalDateTime updatedAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public String getPlanNo() { return planNo; } public void setPlanNo(String planNo) { this.planNo = planNo; }
    public String getCareLevel() { return careLevel; } public void setCareLevel(String careLevel) { this.careLevel = careLevel; }
    public String getItems() { return items; } public void setItems(String items) { this.items = items; }
    public LocalDate getEffectiveFrom() { return effectiveFrom; } public void setEffectiveFrom(LocalDate effectiveFrom) { this.effectiveFrom = effectiveFrom; }
    public LocalDate getEffectiveTo() { return effectiveTo; } public void setEffectiveTo(LocalDate effectiveTo) { this.effectiveTo = effectiveTo; }
    public Long getReviewerId() { return reviewerId; } public void setReviewerId(Long reviewerId) { this.reviewerId = reviewerId; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUpdatedBy() { return updatedBy; } public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
