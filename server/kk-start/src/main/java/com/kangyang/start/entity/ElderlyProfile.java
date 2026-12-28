package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 老人档案（L1a）。JSON 列按字符串存取（Service 侧校验合法性），生成列 active_elder_no 不映射。
 * id_card / phone 存密文，id_card_mask 存脱敏值，响应里从不出现明文。
 */
@TableName("elderly_profiles")
public class ElderlyProfile {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private String elderNo;
    private String name;
    private String gender;
    private LocalDate birthDate;
    private String idCard;
    private String idCardMask;
    private String phone;
    private String address;
    private String bloodType;
    private String allergies;
    private String medicalHistory;
    private String chronicDiseases;
    private String status;
    private Long currentBedId;
    /** 归属组织节点（ORG/CAMPUS，v3.8/V5 新增）；为空 = 租户公共池。读写口径：org_id 优先，床位推导只做兜底 */
    private Long orgId;
    private String careLevel;
    private LocalDateTime admittedAt;
    private LocalDateTime dischargedAt;
    private String remark;
    private Long createdBy;
    private LocalDateTime createdAt;
    private Long updatedBy;
    private LocalDateTime updatedAt;
    private LocalDateTime deletedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getElderNo() { return elderNo; } public void setElderNo(String elderNo) { this.elderNo = elderNo; }
    public String getName() { return name; } public void setName(String name) { this.name = name; }
    public String getGender() { return gender; } public void setGender(String gender) { this.gender = gender; }
    public LocalDate getBirthDate() { return birthDate; } public void setBirthDate(LocalDate birthDate) { this.birthDate = birthDate; }
    public String getIdCard() { return idCard; } public void setIdCard(String idCard) { this.idCard = idCard; }
    public String getIdCardMask() { return idCardMask; } public void setIdCardMask(String idCardMask) { this.idCardMask = idCardMask; }
    public String getPhone() { return phone; } public void setPhone(String phone) { this.phone = phone; }
    public String getAddress() { return address; } public void setAddress(String address) { this.address = address; }
    public String getBloodType() { return bloodType; } public void setBloodType(String bloodType) { this.bloodType = bloodType; }
    public String getAllergies() { return allergies; } public void setAllergies(String allergies) { this.allergies = allergies; }
    public String getMedicalHistory() { return medicalHistory; } public void setMedicalHistory(String medicalHistory) { this.medicalHistory = medicalHistory; }
    public String getChronicDiseases() { return chronicDiseases; } public void setChronicDiseases(String chronicDiseases) { this.chronicDiseases = chronicDiseases; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public Long getCurrentBedId() { return currentBedId; } public void setCurrentBedId(Long currentBedId) { this.currentBedId = currentBedId; }
    public Long getOrgId() { return orgId; } public void setOrgId(Long orgId) { this.orgId = orgId; }
    public String getCareLevel() { return careLevel; } public void setCareLevel(String careLevel) { this.careLevel = careLevel; }
    public LocalDateTime getAdmittedAt() { return admittedAt; } public void setAdmittedAt(LocalDateTime admittedAt) { this.admittedAt = admittedAt; }
    public LocalDateTime getDischargedAt() { return dischargedAt; } public void setDischargedAt(LocalDateTime dischargedAt) { this.dischargedAt = dischargedAt; }
    public String getRemark() { return remark; } public void setRemark(String remark) { this.remark = remark; }
    public Long getCreatedBy() { return createdBy; } public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public Long getUpdatedBy() { return updatedBy; } public void setUpdatedBy(Long updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public LocalDateTime getDeletedAt() { return deletedAt; } public void setDeletedAt(LocalDateTime deletedAt) { this.deletedAt = deletedAt; }
}
