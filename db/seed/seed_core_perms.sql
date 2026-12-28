-- core 模块权限点注册（幂等）
-- 现有：core.user.manage（seed_l0 里已有）
-- 本文件补 core.role.manage，并授予两租户的 ORG_ADMIN —— 否则角色组接口一律 403
SET NAMES utf8mb4;

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'core', 'core.role.manage', '角色与权限点管理', 'BUTTON', '/api/v1/roles'
  FROM DUAL
 WHERE NOT EXISTS (
     SELECT 1 FROM permissions WHERE code = 'core.role.manage' AND deleted_at IS NULL
 );

INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code = 'core.role.manage' AND p.deleted_at IS NULL
 WHERE r.code = 'ORG_ADMIN'
   AND NOT EXISTS (
       SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
   );
