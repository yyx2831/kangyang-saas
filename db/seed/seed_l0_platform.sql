-- 平台运营账号与主体授权（幂等，可重复执行）
-- 前置：V1 已建表（platform_subjects 在拦截器白名单里，本表无 tenant_id）
-- 说明：平台账号落 users(tenant_id=0, user_type=PLATFORM)，再挂一条 platform_subjects 主体授权；
--       平台通道不走 user_roles.org_id=0 —— 那是租户内全局语境，不是跨租户身份。
SET NAMES utf8mb4;

-- 平台运营账号，密码同开发账号 Kangyang@123（BCrypt cost 10）
INSERT INTO users (tenant_id, username, password_hash, real_name, user_type, status, created_by)
SELECT 0, 'platform', '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq', '平台运营', 'PLATFORM', 1, 0
  FROM DUAL
 WHERE NOT EXISTS (
     SELECT 1 FROM users WHERE tenant_id = 0 AND username = 'platform' AND deleted_at IS NULL
 );

-- 幂等重跑时把密码回写成统一口令（避免上一版 hash 残留）
UPDATE users
   SET password_hash = '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq',
       user_type = 'PLATFORM',
       status = 1
 WHERE tenant_id = 0 AND username = 'platform' AND deleted_at IS NULL;

-- 主体授权：OPERATOR / ACTIVE / 自今日起长期有效（停用一侧只改 status，不删行）
INSERT INTO platform_subjects (user_id, subject_type, status, valid_from, created_by)
SELECT u.id, 'OPERATOR', 'ACTIVE', CURDATE(), 0
  FROM users u
 WHERE u.tenant_id = 0 AND u.username = 'platform' AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM platform_subjects ps WHERE ps.user_id = u.id);
