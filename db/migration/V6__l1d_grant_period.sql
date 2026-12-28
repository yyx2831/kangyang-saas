-- v4.2：账号授权「来源 · 授予时间 · 生效期」可见
-- user_roles 已有 grant_source（MANUAL/IMPORT/SYNC）与 created_at（授予时间），本迁移只补生效期两列。
-- 语义：effective_from/effective_to 都可空，NULL = 无该端限制；区间为左闭右开（from 含、to 不含）。
-- 存量行两列全 NULL，等价于「立即生效、长期有效」，因此本迁移不改变任何既有权限判定结果。
ALTER TABLE user_roles
  ADD COLUMN effective_from DATETIME(3) NULL COMMENT '生效开始(含)；NULL=立即可用' AFTER grant_source,
  ADD COLUMN effective_to   DATETIME(3) NULL COMMENT '生效结束(不含)；NULL=长期有效' AFTER effective_from;
