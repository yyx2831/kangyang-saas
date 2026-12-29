-- =====================================================================
-- V13（v5.66）：L2 冲正 —— 同账期可多张，靠 version 区分；纠错走负数红冲
-- ---------------------------------------------------------------------
-- V12 的 uniq_bill_period(tenant, elder, period) 钉死了「同老人同账期一张」，
-- 但 COMMENT 里承诺的「纠错走新增更正账单」在物理上做不到。
-- 本迁移把唯一键放开到含 version：
--   正单 version = 1（bill_no = FY{YYYYMM}-E{elderId}）
--   冲正单 version = 原最大 + 1（bill_no = FY{YYYYMM}-E{elderId}-R{version}）
-- 只动 V12 已发布表的结构（新迁移里 ADD/MODIFY/DROP INDEX），不修订 V12 文件本身。
--
-- 三条口径（与代码、契约、方案一致）：
--   1. 冲正是负数单：金额与三项明细全部取负，正单置 CANCELLED，两者相加 = 0；
--   2. CANCELLED 只由冲正产生——不开放「草稿直接作废」，否则作废但无负数单会让合计虚高；
--   3. 冲正单本身不能再冲正（correction_of 非空的单拒绝），要改回来就重新出账（version 继续递增）。
--
-- 表数不变（仍是 47），自检 R0 不需改。
-- =====================================================================

ALTER TABLE fee_bills
  ADD COLUMN version       INT          NOT NULL DEFAULT 1  COMMENT '同账期第几张：1=正单，2+=冲正单' AFTER status,
  ADD COLUMN correction_of BIGINT       DEFAULT NULL        COMMENT '冲正单指向被冲正的原单 id；正单为 NULL' AFTER version,
  MODIFY COLUMN status VARCHAR(16) NOT NULL DEFAULT 'DRAFT'
    COMMENT 'DRAFT草稿/ISSUED已出账/SETTLED已结清/CANCELLED已作废(仅由冲正产生，必有对应负数冲正单)',
  DROP INDEX uniq_bill_period,
  ADD UNIQUE KEY uniq_bill_period_version (tenant_id, elder_id, period, version),
  ADD KEY idx_bill_correction (tenant_id, correction_of);
