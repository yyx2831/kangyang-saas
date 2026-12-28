-- L1c 护理员执行侧：权限点 + 角色 + 演示账号（幂等，可重复执行）
-- 权限分层：data.care.manage=管理侧（建计划/派单/改删），data.care.execute=执行侧（看自己任务/接单/完成/跳过）
SET NAMES utf8mb4;

-- 1) 权限点 data.care.execute
INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.care.execute', '照护任务执行（护理员）', 'BUTTON', '/api/v1/care-tasks'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.care.execute' AND deleted_at IS NULL);

-- 2) 每个租户一个 CARE_STAFF（护理员）角色，数据范围 SELF
INSERT INTO roles (tenant_id, code, name, data_scope_type)
SELECT t.id, 'CARE_STAFF', '护理员', 'SELF'
  FROM tenants t
 WHERE t.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM roles r
                    WHERE r.tenant_id = t.id AND r.code = 'CARE_STAFF' AND r.deleted_at IS NULL);

-- 3) CARE_STAFF 授予 data.care.execute
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code = 'data.care.execute' AND p.deleted_at IS NULL
 WHERE r.code = 'CARE_STAFF'
   AND r.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM role_permissions rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id);

-- 4) DEMO 租户护理员账号 staff1（密码与其他开发账号一致 Kangyang@123）
INSERT INTO users (tenant_id, username, password_hash, real_name, user_type, status)
SELECT 1, 'staff1', '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq', '王护理', 'STAFF', 1
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM users
                    WHERE tenant_id = 1 AND username = 'staff1' AND deleted_at IS NULL);

-- 5) staff1 → CARE_STAFF
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT u.tenant_id, u.id, r.id, 0, 'MANUAL'
  FROM users u
  JOIN roles r ON r.tenant_id = u.tenant_id AND r.code = 'CARE_STAFF' AND r.deleted_at IS NULL
 WHERE u.tenant_id = 1
   AND u.username = 'staff1'
   AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM user_roles ur
                    WHERE ur.tenant_id = u.tenant_id AND ur.user_id = u.id AND ur.role_id = r.id);
SET NAMES utf8mb4;

-- 6) 班组归属（v5.30）：交接班按班组摊开要读 users.team_name，这里给演示账号编好班组（幂等）
--    早班组 = 王护理(staff1)、晚班组 = 李护理(staff2)、机动组 = 机动护理员(nurse2)；管理员不编班组（故意留一个「未编班组」样本）
UPDATE users SET team_name = '早班组' WHERE tenant_id = 1 AND username = 'staff1' AND deleted_at IS NULL;
UPDATE users SET team_name = '晚班组' WHERE tenant_id = 1 AND username = 'staff2' AND deleted_at IS NULL;
UPDATE users SET team_name = '机动组' WHERE tenant_id = 1 AND username = 'nurse2' AND deleted_at IS NULL;
