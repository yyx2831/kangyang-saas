-- 开发账号与角色授权（幂等，可重复执行）
-- 前置：V1/V2 已建表、seed_l0.sql 已跑（tenants 1=DEMO / 2=T2，users 1/2/3）
-- 注意：mysql 客户端默认 latin1，必须先 SET NAMES
SET NAMES utf8mb4;

-- 三个开发账号统一密码 Kangyang@123（BCrypt cost 10，$2a 前缀，Spring BCryptPasswordEncoder 可直接校验）
UPDATE users
   SET password_hash = '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq'
 WHERE id IN (1, 2, 3);

-- 租户 2 的角色（租户 1 的 ORG_ADMIN 在 seed_l0 里已有）
INSERT INTO roles (tenant_id, code, name)
SELECT 2, 'ORG_ADMIN', '机构管理员'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM roles WHERE tenant_id = 2 AND code = 'ORG_ADMIN');

-- 两个租户的 ORG_ADMIN 都授予 core.user.manage（permissions.id = 1）
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, 1
  FROM roles r
 WHERE r.code = 'ORG_ADMIN'
   AND NOT EXISTS (
       SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = 1
   );

-- admin(tenant1) → ORG_ADMIN；t2admin(tenant2) → ORG_ADMIN。t1staff 故意不给角色，用来验证 403
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT 1, 1, r.id, 0, 'MANUAL'
  FROM roles r
 WHERE r.tenant_id = 1 AND r.code = 'ORG_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM user_roles ur WHERE ur.tenant_id = 1 AND ur.user_id = 1 AND ur.role_id = r.id);

INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT 2, 2, r.id, 0, 'MANUAL'
  FROM roles r
 WHERE r.tenant_id = 2 AND r.code = 'ORG_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM user_roles ur WHERE ur.tenant_id = 2 AND ur.user_id = 2 AND ur.role_id = r.id);
