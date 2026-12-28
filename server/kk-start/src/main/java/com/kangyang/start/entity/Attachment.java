package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/** 附件元数据。PoC 只登记元信息，不同步文件本体（对象存储接入后再补上传通道）。 */
@TableName("attachments")
public class Attachment {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String bizType;
    private Long bizId;
    private String fileName;
    private String filePath;
    private String mime;
    private Long sizeBytes;
    private Long uploaderId;
    private LocalDateTime createdAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getBizType() { return bizType; } public void setBizType(String bizType) { this.bizType = bizType; }
    public Long getBizId() { return bizId; } public void setBizId(Long bizId) { this.bizId = bizId; }
    public String getFileName() { return fileName; } public void setFileName(String fileName) { this.fileName = fileName; }
    public String getFilePath() { return filePath; } public void setFilePath(String filePath) { this.filePath = filePath; }
    public String getMime() { return mime; } public void setMime(String mime) { this.mime = mime; }
    public Long getSizeBytes() { return sizeBytes; } public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }
    public Long getUploaderId() { return uploaderId; } public void setUploaderId(Long uploaderId) { this.uploaderId = uploaderId; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
