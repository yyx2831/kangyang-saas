package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 月度费用账单（v5.60 / V12）。唯一键 (tenant, elder, period) + 裸键 bill_no，流水禁删。 */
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
    /** DRAFT / ISSUED / SETTLED */
    private String status;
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
    public Long getGeneratedBy() { return generatedBy; } public void setGeneratedBy(Long generatedBy) { this.generatedBy = generatedBy; }
    public LocalDateTime getGeneratedAt() { return generatedAt; } public void setGeneratedAt(LocalDateTime generatedAt) { this.generatedAt = generatedAt; }
    public String getNote() { return note; } public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public List<BillItem> getItems() { return items; } public void setItems(List<BillItem> items) { this.items = items; }
    public String getPriceRule() { return priceRule; } public void setPriceRule(String priceRule) { this.priceRule = priceRule; }
}
