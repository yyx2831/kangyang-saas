-- =====================================================================
-- V12（v5.60）：L2 结算的第一张纸 —— fee_bills / bill_items
-- ---------------------------------------------------------------------
-- 方案 §3.4 把 L2 结算（fee_bills / bill_items / payments / report_snapshots）
-- 排在「费用模块开工前」。这一版只开工两件事：月度账单 + 账单明细。
-- payments（收款流水）与 report_snapshots 仍不建 —— 没有在线支付、也没有上报需求，
-- 建了就是「有表无链路」，与 v5.58/v5.59 反复强调的「不给空壳」相违背。
--
-- 口径（演示，界面上原样写出来）：
--   一张账单 = 一位老人 + 一个自然月（period = YYYY-MM）
--   明细三项：床位费 1200 / 护理费按档案护理等级 / 餐饮费 900
--
-- 不建 deleted_at：账单是流水，纠错走「新增更正账单」，不走删（与 assessments 同构）。
-- 因此唯一键都是裸键、列全 NOT NULL，自检 R1/R2 不触发。
-- 自检 R0 的表数断言同步 45 → 47。
-- =====================================================================

CREATE TABLE fee_bills (
  id            BIGINT        NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT        NOT NULL,
  elder_id      BIGINT        NOT NULL,
  bill_no       VARCHAR(64)   NOT NULL COMMENT '账单号：FY{YYYYMM}-E{elderId}，永久不可复用',
  period        VARCHAR(7)    NOT NULL COMMENT '账期 YYYY-MM（一个老人一个账期一张账单）',
  period_start  DATE          NOT NULL,
  period_end    DATE          NOT NULL,
  care_level    VARCHAR(16)   DEFAULT NULL COMMENT '出账时的档案护理等级快照（账单不再跟着档案改）',
  amount        DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '合计金额，= 明细金额之和',
  status        VARCHAR(16)   NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT草稿/ISSUED已出账/SETTLED已结清',
  generated_by  BIGINT        DEFAULT NULL,
  generated_at  DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  note          VARCHAR(512)  DEFAULT NULL,
  created_at    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_bill_no (tenant_id, bill_no),
  UNIQUE KEY uniq_bill_period (tenant_id, elder_id, period),
  KEY idx_bill_period (tenant_id, period)
) ENGINE=InnoDB COMMENT='月度费用账单(流水, 禁删; 纠错走新增更正账单)';

CREATE TABLE bill_items (
  id          BIGINT        NOT NULL AUTO_INCREMENT,
  tenant_id   BIGINT        NOT NULL,
  bill_id     BIGINT        NOT NULL,
  item_code   VARCHAR(32)   NOT NULL COMMENT 'BED床位费/CARE护理费/MEAL餐饮费',
  item_name   VARCHAR(64)   NOT NULL,
  unit        VARCHAR(16)   DEFAULT NULL COMMENT '月/天/次',
  quantity    DECIMAL(10,2) NOT NULL DEFAULT 1.00,
  unit_price  DECIMAL(12,2) NOT NULL DEFAULT 0.00,
  amount      DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '= quantity × unit_price',
  remark      VARCHAR(128)  DEFAULT NULL COMMENT '这一项按什么算的（护理等级、演示价目等）',
  created_at  DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_bill_item (tenant_id, bill_id, item_code),
  KEY idx_item_bill (tenant_id, bill_id)
) ENGINE=InnoDB COMMENT='账单明细(流水, 禁删)';
