-- =====================================================================
-- V15（v5.80）：收款流水 payments —— §4.92 的 vB
-- ---------------------------------------------------------------------
-- §4.92 把收款拆成三步：vA 出账（v5.79 已落）、vB 收款/冲收款 + SETTLED 判定、
-- vC 汇总拆「已出账／已收」。这一版只开 vB，金句一条：
--   收款是「钱进来了」的事实，不是「账单状态」；账单状态由钱推着走。
--
-- 三条口径（代码、契约、方案 §4.94 同一份）：
--   1. amount 允许负数做「冲回」：与账单负数红冲同构，全项目一套做法，
--      不引入 direction 列（v5.78 待拍点二，用户按首选项批了负数单）。
--   2. voucher_key 是**数据库级去重键**，NOT NULL；voucher_no 只是给人看的回单号、可空。
--      为什么不直接把 voucher_no 塞进唯一索引：R2 规定「唯一索引里的列不得可空」，
--      而 MySQL 的唯一索引遇 NULL 不参与比较 —— 那样的一条「唯一约束」是假防线
--      （现金多笔全是 NULL，全都能进）。所以把去重键显式成一列：
--      有回单号时 = 规范化后的回单号；现金 = 应用层生成的 `CASH-{billId}-{nanoTime}` 占位键。
--   3. 冲回记一张负数单并指向原收款（reversal_of），原收款置 REVERSED。
--      「有效收款」= status=RECORDED 且 reversal_of IS NULL 的金额之和 —— 冲回单只是账面凭证，
--      不参与余额计算，否则「冲回一笔 + 重收一笔」会互相抵扣成 0。
--
-- 不建 deleted_at（R3 禁删表含 payments）；时间列一律 DATETIME(3)（R5）。
-- 业务表 47 → 48，自检 R0 同步。
-- =====================================================================

CREATE TABLE payments (
  id            BIGINT        NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT        NOT NULL,
  bill_id       BIGINT        NOT NULL COMMENT '收款对应的账单；账单必须已出账（ISSUED）',
  amount        DECIMAL(12,2) NOT NULL COMMENT '收款金额（正）；冲回记负数，与原收款相加为 0',
  method        VARCHAR(16)   NOT NULL COMMENT 'CASH现金/BANK银行转账/WECHAT微信/ALIPAY支付宝/OTHER其他',
  voucher_no    VARCHAR(64)   DEFAULT NULL COMMENT '回单号／流水号，给人看；现金可能没有',
  voucher_key   VARCHAR(80)   NOT NULL COMMENT '去重键：有回单号=规范化回单号，现金=CASH-{billId}-{nanoTime}。不带数字人的语义，只用来防重复录入',
  paid_at       DATETIME(3)   NOT NULL COMMENT '收款时间（记账时刻；本版不开放补录过去时间）',
  operator_id   BIGINT        DEFAULT NULL,
  operator_name VARCHAR(64)   DEFAULT NULL,
  status        VARCHAR(16)   NOT NULL DEFAULT 'RECORDED' COMMENT 'RECORDED已记账/REVERSED已冲回（只有原收款会被置 REVERSED）',
  reversal_of   BIGINT        DEFAULT NULL COMMENT '冲回单指向被冲回的原收款 id；原收款为 NULL',
  reversed_at   DATETIME(3)   DEFAULT NULL COMMENT '被冲回的时刻；原收款才有',
  note          VARCHAR(512)  DEFAULT NULL,
  created_at    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_pay_voucher (tenant_id, bill_id, voucher_key),
  KEY idx_pay_bill (tenant_id, bill_id),
  KEY idx_pay_reversal (tenant_id, reversal_of)
) ENGINE=InnoDB COMMENT='收款流水(禁删; 冲回走负数单, 原单 REVERSED)';
