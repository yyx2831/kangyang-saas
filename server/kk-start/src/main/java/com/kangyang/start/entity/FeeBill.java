package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 月度费用账单（v5.60 / V12；v5.66 / V13 加 version 与 correction_of）。
 * 唯一键 (tenant, elder, period, version) + 裸键 bill_no，流水禁删；纠错走「负数红冲单 + 原单 CANCELLED」。
 */
@TableName("fee_bills")
public class FeeBill {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long elderId;
    /** FY{YYYYMM}-E{elderId}，永久不可复用 */
    private String billNo;
    /** 账期 YYYY-MM */
    private String period;
    private LocalDate periodStart;
    private LocalDate periodEnd;
    /** 出账时的档案护理等级快照——账单不再跟着档案改 */
    private String careLevel;
    private BigDecimal amount;
    /** DRAFT / ISSUED / SETTLED / CANCELLED（CANCELLED 只由冲正产生，必有对应负数冲正单） */
    private String status;
    /** 出账时间（v5.79 / V14）：DRAFT 为 NULL，ISSUED/SETTLED 有值；与 generatedAt 不是同一件事 */
    private LocalDateTime issuedAt;
    /** 同账期第几张：1 = 正单，2+ = 冲正单（唯一键含此列） */
    private Integer version;
    /** 冲正单指向被冲正的原单 id；正单为 NULL */
    private Long correctionOf;
    private Long generatedBy;
    private LocalDateTime generatedAt;
    private String note;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 瞬态：读端填明细，不落库 */
    @TableField(exist = false)
    private List<BillItem> items;

    /** 瞬态：价目口径原文，直接给界面，不藏在代码注释里 */
    @TableField(exist = false)
    private String priceRule;

    /** 瞬态（v7.5）：这张单累计已退（正数，所有退款单合计）；不落库 */
    @TableField(exist = false)
    private BigDecimal refunded;

    /** 瞬态（v7.5）：剩余多收 = 有效收款净额 − 应收（小于 0 记 0）；不落库，与账龄 overpaid 同算法 */
    @TableField(exist = false)
    private BigDecimal overpaid;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getElderId() { return elderId; } public void setElderId(Long elderId) { this.elderId = elderId; }
    public String getBillNo() { return billNo; } public void setBillNo(String billNo) { this.billNo = billNo; }
    public String getPeriod() { return period; } public void setPeriod(String period) { this.period = period; }
    public LocalDate getPeriodStart() { return periodStart; } public void setPeriodStart(LocalDate periodStart) { this.periodStart = periodStart; }
    public LocalDate getPeriodEnd() { return periodEnd; } public void setPeriodEnd(LocalDate periodEnd) { this.periodEnd = periodEnd; }
    public String getCareLevel() { return careLevel; } public void setCareLevel(String careLevel) { this.careLevel = careLevel; }
    public BigDecimal getAmount() { return amount; } public void setAmount(BigDecimal amount) { this.amount = amount; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public LocalDateTime getIssuedAt() { return issuedAt; } public void setIssuedAt(LocalDateTime issuedAt) { this.issuedAt = issuedAt; }
    public Integer getVersion() { return version; } public void setVersion(Integer version) { this.version = version; }
    public Long getCorrectionOf() { return correctionOf; } public void setCorrectionOf(Long correctionOf) { this.correctionOf = correctionOf; }
    public Long getGeneratedBy() { return generatedBy; } public void setGeneratedBy(Long generatedBy) { this.generatedBy = generatedBy; }
    public LocalDateTime getGeneratedAt() { return generatedAt; } public void setGeneratedAt(LocalDateTime generatedAt) { this.generatedAt = generatedAt; }
    public String getNote() { return note; } public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public List<BillItem> getItems() { return items; } public void setItems(List<BillItem> items) { this.items = items; }
    public String getPriceRule() { return priceRule; } public void setPriceRule(String priceRule) { this.priceRule = priceRule; }
    public BigDecimal getRefunded() { return refunded; } public void setRefunded(BigDecimal refunded) { this.refunded = refunded; }
    public BigDecimal getOverpaid() { return overpaid; } public void setOverpaid(BigDecimal overpaid) { this.overpaid = overpaid; }
}
