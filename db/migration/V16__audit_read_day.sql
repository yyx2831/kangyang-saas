-- =====================================================================
-- V16（v5.88）：读路径审计按「账号 + 动作 + 天」去重
-- ---------------------------------------------------------------------
-- v5.86 复核的量化结论：审计表 105,010 行里 37.3% 是浏览行为（头名 care.task.list 11,852 行）。
-- v5.87 先撤了五个最高频的读埋点当过渡；这一版给剩下的读端点立一条规矩：
--   同一账号、同一个读动作、同一天，只写一条审计。
--
-- 为什么用一张表而不是在 audit_logs 上 count：审计表十万行、又没有
-- (action, 当天, 账号) 的合适索引，每次读请求都去 count，等于把审计问题换成性能问题。
-- 这张表只干一件事——INSERT IGNORE 成功（affectedRows = 1）才说明「今天是第一次」，
-- 才去写审计行；否则这次浏览不写。
--
-- 唯一键 (tenant_id, operator_id, action, day) 四列全部 NOT NULL，符合 R2
--   （唯一索引里的列不得可空——MySQL 的唯一索引遇 NULL 不参与比较，那样的唯一约束是假防线）。
--
-- 口径边界：
--   1. 只管读（list/get/汇总/目录/导出）；写类动作（create/update/delete/reverse/收款/冲回）
--      一条也不能省，审计的价值就在那里。
--   2. 平台侧读类（platform.audit.list / platform.audit.export / platform.lock.export 等）
--      暂不去重：它们是「管理员看审计」本身的痕迹，量小，且被 platform-smoke 的「+1」断言钉着。
--   3. day 用服务端本地日期（与 audit_logs 的 retain_until 同一口径），不用 UTC。
--
-- 不建 deleted_at（R3 禁删表含 audit_read_day）；时间列用 DATETIME(3)（R5）。
-- 业务表 48 → 49，自检 R0 同步。
-- =====================================================================

CREATE TABLE audit_read_day (
  id          BIGINT       NOT NULL AUTO_INCREMENT,
  tenant_id   BIGINT       NOT NULL COMMENT '租户 id；平台侧记 0',
  operator_id BIGINT       NOT NULL COMMENT '账号 id——同一账号才去重，换个人看要各留一条',
  action      VARCHAR(64)  NOT NULL COMMENT '读动作名，如 bed.list / elder.get / bill.summary.export',
  day         DATE         NOT NULL COMMENT '自然日（服务端本地日期）',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_audit_read_day (tenant_id, operator_id, action, day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4
  COMMENT = '读路径审计的「当天已记过」标记（v5.88）：一行 = 某账号某天某读动作已写过一条审计';
