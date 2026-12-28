-- L1b 模块权限点注册（幂等）
-- 照护执行一个权限点覆盖：计划 / 任务 / 记录 / 附件
-- 授予所有租户的 ORG_ADMIN —— 否则对照护侧接口一律 403
SET NAMES utf8mb4;

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.care.manage', '照护计划/任务/记录管理', 'BUTTON', '/api/v1/care-tasks'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.care.manage' AND deleted_at IS NULL);

INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code = 'data.care.manage' AND p.deleted_at IS NULL
 WHERE r.code = 'ORG_ADMIN'
   AND NOT EXISTS (
       SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
   );
