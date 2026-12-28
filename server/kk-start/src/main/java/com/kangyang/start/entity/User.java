package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@TableName("users")
public class User {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String username;
    /** 密码哈希永不进响应 */
    @TableField("password_hash")
    @JsonIgnore
    private String passwordHash;
    private String realName;
    private String phone;
    private String email;
    private String userType;
    private Integer status;
    /** v5.32：班组名（交接班按班组摊开用；null = 未编班组，最长 32 字） */
    private String teamName;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime deletedAt;

    /**
     * v4.0 展示字段（不落库）：这个账号在哪些组织语境里担任角色。
     * 每项 {@code {orgId, orgName}}，{@code orgId=0} 表示租户全局语境、{@code orgName} 为 null。
     * 仅 {@code list}/{@code get} 填充，值来自 {@code user_roles} + {@code organizations}。
     */
    @TableField(exist = false)
    private List<Map<String, Object>> orgBindings;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPasswordHash() { return passwordHash; }
    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; }
    public String getRealName() { return realName; }
    public void setRealName(String realName) { this.realName = realName; }
    public String getPhone() { return phone; }
    public void setPhone(String phone) { this.phone = phone; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
    public String getUserType() { return userType; }
    public void setUserType(String userType) { this.userType = userType; }
    public Integer getStatus() { return status; }
    public void setStatus(Integer status) { this.status = status; }
    public String getTeamName() { return teamName; }
    public void setTeamName(String teamName) { this.teamName = teamName; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; }
    public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
    public List<Map<String, Object>> getOrgBindings() { return orgBindings; }
    public void setOrgBindings(List<Map<String, Object>> orgBindings) { this.orgBindings = orgBindings; }
}
