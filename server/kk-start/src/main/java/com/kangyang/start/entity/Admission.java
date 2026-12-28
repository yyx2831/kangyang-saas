package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/** 入住流水（ADMISSION 入住 / TRANSFER 转床 / LEAVE 暂离 / DISCHARGE 退院）。只记事件，不改档。 */
@TableName("admissions")
public class Admission {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long elderId;
    private String type;
    private Long fromBedId;
    private Long toBedId;
    private String reason;
    private String status;
    private Long operatorId;
    private LocalDateTime operatedAt;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long updatedBy;
    private LocalDateTime updatedAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public String getType() { return type; } public void setType(String type) { this.type = type; }
    public Long getFromBedId() { return fromBedId; } public void setFromBedId(Long fromBedId) { this.fromBedId = fromBedId; }
    public Long getToBedId() { return toBedId; } public void setToBedId(Long toBedId) { this.toBedId = toBedId; }
    public String getReason() { return reason; } public void setReason(String reason) { this.reason = reason; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public Long getOperatorId() { return operatorId; } public void setOperatorId(Long operatorId) { this.operatorId = operatorId; }
    public LocalDateTime getOperatedAt() { return operatedAt; } public void setOperatedAt(LocalDateTime operatedAt) { this.operatedAt = operatedAt; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUpdatedBy() { return updatedBy; } public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
