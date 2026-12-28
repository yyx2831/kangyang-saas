-- L1f 自定义数据范围（data_scope_details）演示数据（v3.7，幂等，可重复执行）
-- 目的：把 CUSTOM 从「有表、有解析、没入口、没数据」变成可配可验。
--       角色 FLOAT_NURSE（机动护理员）data_scope_type=CUSTOM，明细 = 一院区 + 二院区；
--       账号 nurse2 只绑一院区，但因为明细是一组院区，他既能看到、也能抢到二院区的待执行任务。
--       这就是 CUSTOM 与 ORG 的差别：ORG 只看自己绑的那一个院区，CUSTOM 看明细里那一组。
-- 依赖：V1（roles / permissions / role_permissions / users / user_roles / organizations / data_scope_details）
--       + seed_l0（租户 1 与两个院区）+ seed_l1c_care_staff（data.care.execute 权限点）
SET NAMES utf8mb4;

-- 1) 机动护理员角色：CUSTOM
INSERT INTO roles (tenant_id, code, name, data_scope_type)
SELECT 1, 'FLOAT_NURSE', '机动护理员（跨院区）', 'CUSTOM'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM roles WHERE tenant_id = 1 AND code = 'FLOAT_NURSE' AND deleted_at IS NULL);

-- 2) 只给执行侧权限点 data.care.execute（不碰档案/床位/报表）
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id
  FROM roles r
  JOIN permissions p ON p.code = 'data.care.execute' AND p.deleted_at IS NULL
 WHERE r.tenant_id = 1 AND r.code = 'FLOAT_NURSE' AND r.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id);

-- 3) CUSTOM 明细：一院区 + 二院区（按名字取，两库 org id 不同也能跑）
INSERT INTO data_scope_details (role_id, org_id)
SELECT r.id, o.id
  FROM roles r
  JOIN organizations o ON o.tenant_id = r.tenant_id
   AND o.deleted_at IS NULL AND o.status = 1 AND o.type IN ('ORG', 'CAMPUS')
   AND o.name IN ('示范养老机构', '示范养老机构-二院区')
 WHERE r.tenant_id = 1 AND r.code = 'FLOAT_NURSE' AND r.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM data_scope_details d WHERE d.role_id = r.id AND d.org_id = o.id);

-- 4) 账号 nurse2（密码同其他开发账号 Kangyang@123）
INSERT INTO users (tenant_id, username, password_hash, real_name, user_type, status)
SELECT 1, 'nurse2', '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq', '机动护理员', 'STAFF', 1
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM users WHERE tenant_id = 1 AND username = 'nurse2' AND deleted_at IS NULL);

-- 5) nurse2 → FLOAT_NURSE，组织语境 = 一院区（他「人在一院区」，范围靠 CUSTOM 明细放大到两个院区）
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT u.tenant_id, u.id, r.id, o.id, 'MANUAL'
  FROM users u
  JOIN roles r ON r.tenant_id = u.tenant_id AND r.code = 'FLOAT_NURSE' AND r.deleted_at IS NULL
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构' AND o.deleted_at IS NULL
 WHERE u.tenant_id = 1 AND u.username = 'nurse2' AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM user_roles ur
                    WHERE ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                      AND ur.role_id = r.id AND ur.org_id = o.id);
