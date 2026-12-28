package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/** 护理记录。禁删表：无 deleted_at，服务层不提供 update/delete，纠错请新增更正记录。 */
@TableName("care_records")
public class CareRecord {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String recordNo;
    private Long elderId;
    private Long taskId;
    private Long executorId;
    private Long orgId;
    private LocalDate shiftDate;
    private String category;
    private String content;
    private String attachments;
    private String source;
    private Long createdBy;
    private LocalDateTime createdAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getRecordNo() { return recordNo; } public void setRecordNo(String recordNo) { this.recordNo = recordNo; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public Long getTaskId() { return taskId; } public void setTaskId(Long taskId) { this.taskId = taskId; }
    public Long getExecutorId() { return executorId; } public void setExecutorId(Long executorId) { this.executorId = executorId; }
    public Long getOrgId() { return orgId; } public void setOrgId(Long orgId) { this.orgId = orgId; }
    public LocalDate getShiftDate() { return shiftDate; } public void setShiftDate(LocalDate shiftDate) { this.shiftDate = shiftDate; }
    public String getCategory() { return category; } public void setCategory(String category) { this.category = category; }
    public String getContent() { return content; } public void setContent(String content) { this.content = content; }
    public String getAttachments() { return attachments; } public void setAttachments(String attachments) { this.attachments = attachments; }
    public String getSource() { return source; } public void setSource(String source) { this.source = source; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
