-- L1e 院区管理员与「床位/报表按院区收窄」演示数据（v3.5，幂等，可重复执行）
-- 目的：床位与报表不再靠「有 data.bed.manage 就全量」，而是按数据范围收窄——
--       机构管理员靠 data_scope_type=ALL 拿全量，院区管理员（ORG）只看本院区。
-- 依赖：V1（roles / users / user_roles / organizations）+ seed_l0 / seed_dev_auth / seed_l1a_perms / seed_l1d_org_scope（二院区）
SET NAMES utf8mb4;

-- 1) 机构管理员：默认 SELF 改成显式 ALL
--    beds / 报表收窄后，「全量」只能来自 data_scope_type=ALL，不再来自 hasPerm(manage)；
--    不改成 ALL 的话，admin（绑一院区 + SELF）会突然只看一院区，老冒烟的「管理侧全量」断言会整体红。
UPDATE roles
   SET data_scope_type = 'ALL'
 WHERE code = 'ORG_ADMIN' AND deleted_at IS NULL AND data_scope_type <> 'ALL';

-- 2) 院区管理员角色（ORG：可见范围 = 绑定的院区本身）
INSERT INTO roles (tenant_id, code, name, data_scope_type)
SELECT 1, 'CAMPUS_ADMIN', '院区管理员', 'ORG'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM roles WHERE tenant_id = 1 AND code = 'CAMPUS_ADMIN' AND deleted_at IS NULL);

-- 3) 院区管理员只给床位/入退住管理（data.bed.manage，permissions.id = 4），报表接口同权限
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code = 'data.bed.manage' AND p.deleted_at IS NULL
 WHERE r.tenant_id = 1 AND r.code = 'CAMPUS_ADMIN' AND r.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id);

-- 4) 二院区管理员账号 campus2（密码同其他开发账号 Kangyang@123）
INSERT INTO users (tenant_id, username, password_hash, real_name, user_type, status)
SELECT 1, 'campus2', '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq', '二院区管理员', 'STAFF', 1
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM users WHERE tenant_id = 1 AND username = 'campus2' AND deleted_at IS NULL);

-- 5) campus2 → CAMPUS_ADMIN，组织语境 = 二院区（这是他「在哪个院区」的唯一落点）
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT u.tenant_id, u.id, r.id, o.id, 'MANUAL'
  FROM users u
  JOIN roles r ON r.tenant_id = u.tenant_id AND r.code = 'CAMPUS_ADMIN' AND r.deleted_at IS NULL
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构-二院区' AND o.deleted_at IS NULL
 WHERE u.tenant_id = 1 AND u.username = 'campus2' AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM user_roles ur
                    WHERE ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                      AND ur.role_id = r.id AND ur.org_id = o.id);
