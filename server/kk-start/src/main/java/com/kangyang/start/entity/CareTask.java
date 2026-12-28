package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 照护任务。idempotency_key 属永久唯一白名单：裸唯一键，防重复生成。 */
@TableName("care_tasks")
public class CareTask {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long planId;
    private Long elderId;
    private Long executorId;
    private Long orgId;
    private LocalDate shiftDate;
    private String timeSlot;
    private String content;
    private String status;
    private LocalDateTime doneAt;
    private Long recordId;
    private String idempotencyKey;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long updatedBy;
    private LocalDateTime updatedAt;
    private LocalDateTime deletedAt;

    /** 展示字段，不落库：任务所属院区名称（由 org_id 回查组织表补齐） */
    @TableField(exist = false)
    private String orgName;

    /** 展示字段，不落库：执行人姓名（跨院区任务不在派单目录里，靠这里兜住姓名） */
    @TableField(exist = false)
    private String executorName;

    /**
     * 展示字段，不落库：逾期天数（今天 - 班次日期）。
     * 只有「状态仍是 PENDING 且班次日期早于今天」才有值，其余一律 null——
     * 口径与列表的 `overdue=true` 完全一致，由服务端算，前端不自己减日期（时区 / 时钟不同就会各说一套）。
     */
    @TableField(exist = false)
    private Long overdueDays;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getPlanId() { return planId; } public void setPlanId(Long planId) { this.planId = planId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public Long getExecutorId() { return executorId; } public void setExecutorId(Long executorId) { this.executorId = executorId; }
    public Long getOrgId() { return orgId; } public void setOrgId(Long orgId) { this.orgId = orgId; }
    public LocalDate getShiftDate() { return shiftDate; } public void setShiftDate(LocalDate shiftDate) { this.shiftDate = shiftDate; }
    public String getTimeSlot() { return timeSlot; } public void setTimeSlot(String timeSlot) { this.timeSlot = timeSlot; }
    public String getContent() { return content; } public void setContent(String content) { this.content = content; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public LocalDateTime getDoneAt() { return doneAt; } public void setDoneAt(LocalDateTime doneAt) { this.doneAt = doneAt; }
    public Long getRecordId() { return recordId; } public void setRecordId(Long recordId) { this.recordId = recordId; }
    public String getIdempotencyKey() { return idempotencyKey; } public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUpdatedBy() { return updatedBy; } public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
    public String getOrgName() { return orgName; } public void setOrgName(String orgName) { this.orgName = orgName; }
    public String getExecutorName() { return executorName; } public void setExecutorName(String executorName) { this.executorName = executorName; }
    public Long getOverdueDays() { return overdueDays; } public void setOverdueDays(Long overdueDays) { this.overdueDays = overdueDays; }
}
