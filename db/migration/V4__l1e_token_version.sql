-- V4__l1e_token_version.sql : L0 鉴权加固（token 版本戳，只加列、不新增表，表数仍 43）
-- 用途：JWT 无状态，签发后 2 小时内天然有效；停租户 / 停用账号 / 安全事件需要「立即踢线」，
--       所以给主体加版本戳：签发时把版本写进 claims，拦截器比对，吊销 = 版本 +1。
-- 版本在库（重启不复位），拦截器侧 60s 缓存 + 写后立即失效，口径与 v3.2 权益缓存一致。
-- 幂等：dev-up 会对已存在的库重复执行本文件，MySQL 8 无 ADD COLUMN IF NOT EXISTS，用 information_schema 守卫。

SET @ddl := (SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'tenants' AND column_name = 'token_version') = 0,
  'ALTER TABLE tenants ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT ''token 版本戳，吊销该租户全部 token 时 +1''',
  'SELECT 1'));
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl := (SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'token_version') = 0,
  'ALTER TABLE users ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT ''token 版本戳，吊销该账号 token 时 +1''',
  'SELECT 1'));
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl := (SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'platform_subjects' AND column_name = 'token_version') = 0,
  'ALTER TABLE platform_subjects ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT ''token 版本戳，吊销该平台主体 token 时 +1''',
  'SELECT 1'));
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
