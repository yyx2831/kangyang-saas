package com.kangyang.start.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 收款流水（v5.80 / V15）：一笔钱进来了，记一条；冲回就记一条负数单并把原单置 REVERSED。
 *
 * <p>唯一键 `(tenant, bill_id, voucher_key)`：`voucherKey` 是数据库级去重键（NOT NULL），
 * `voucherNo` 只是给人看的回单号、可为 NULL。为什么不直接拿 `voucherNo` 建唯一索引：
 * MySQL 的唯一索引遇 NULL 不参与比较，现金多笔全是 NULL，那样等于没约束（自检 R2 也禁止唯一索引含可空列）。</p>
 */
@TableName("payments")
public class Payment {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long billId;
    /** 收款金额（正）；冲回单是负数，与原收款相加为 0 */
    private BigDecimal amount;
    /** CASH / BANK / WECHAT / ALIPAY / OTHER */
    private String method;
    /** 回单号／流水号，给人看；现金可能没有 */
    private String voucherNo;
    /** 去重键：有回单号=规范化回单号，现金=CASH-{billId}-{nanoTime}。不面向上展示 */
    private String voucherKey;
    private LocalDateTime paidAt;
    private Long operatorId;
    private String operatorName;
    /** RECORDED 已记账 / REVERSED 已冲回（只有原收款会被置 REVERSED） */
    private String status;
    /** 冲回单指向被冲回的原收款 id；原收款为 NULL */
    private Long reversalOf;
    private LocalDateTime reversedAt;
    private String note;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; } public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; } public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getBillId() { return billId; } public void setBillId(Long billId) { this.billId = billId; }
    public BigDecimal getAmount() { return amount; } public void setAmount(BigDecimal amount) { this.amount = amount; }
    public String getMethod() { return method; } public void setMethod(String method) { this.method = method; }
    public String getVoucherNo() { return voucherNo; } public void setVoucherNo(String voucherNo) { this.voucherNo = voucherNo; }
    public String getVoucherKey() { return voucherKey; } public void setVoucherKey(String voucherKey) { this.voucherKey = voucherKey; }
    public LocalDateTime getPaidAt() { return paidAt; } public void setPaidAt(LocalDateTime paidAt) { this.paidAt = paidAt; }
    public Long getOperatorId() { return operatorId; } public void setOperatorId(Long operatorId) { this.operatorId = operatorId; }
    public String getOperatorName() { return operatorName; } public void setOperatorName(String operatorName) { this.operatorName = operatorName; }
    public String getStatus() { return status; } public void setStatus(String status) { this.status = status; }
    public Long getReversalOf() { return reversalOf; } public void setReversalOf(Long reversalOf) { this.reversalOf = reversalOf; }
    public LocalDateTime getReversedAt() { return reversedAt; } public void setReversedAt(LocalDateTime reversedAt) { this.reversedAt = reversedAt; }
    public String getNote() { return note; } public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; } public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; } public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
