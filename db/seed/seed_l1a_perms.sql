-- L1a 模块权限点注册（幂等）
-- 数据侧四个权限点：档案/床位/评估/合规（同意台账 + 家属授权）
-- 授予所有租户的 ORG_ADMIN —— 否则数据侧接口一律 403
SET NAMES utf8mb4;

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.elder.manage', '长者档案与联系人管理', 'BUTTON', '/api/v1/elders'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.elder.manage' AND deleted_at IS NULL);

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.bed.manage', '床位与入退住管理', 'BUTTON', '/api/v1/beds'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.bed.manage' AND deleted_at IS NULL);

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.assess.manage', '能力风险评估管理', 'BUTTON', '/api/v1/elders/{id}/assessments'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.assess.manage' AND deleted_at IS NULL);

INSERT INTO permissions (module_code, code, name, type, resource)
SELECT 'data', 'data.consent.manage', '同意台账与家属授权', 'BUTTON', '/api/v1/consents'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE code = 'data.consent.manage' AND deleted_at IS NULL);

INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code IN ('data.elder.manage', 'data.bed.manage', 'data.assess.manage', 'data.consent.manage')
                     AND p.deleted_at IS NULL
 WHERE r.code = 'ORG_ADMIN'
   AND NOT EXISTS (
       SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
   );
