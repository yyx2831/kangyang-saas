-- L1d 数据范围（院区）演示数据 + 历史任务院区回填（幂等，可重复执行）
-- 目的：让「抢单池」按院区收窄能被真实验证——两个院区、两个护理员、各自只看/只抢本院区的活。
-- 依赖：V1（organizations / user_roles / care_tasks）+ seed_l1c_care_staff.sql（CARE_STAFF 角色与 staff1）
SET NAMES utf8mb4;

-- 1) DEMO 租户第二个院区（物料路径先占位、建完再按 id 回写，避免自增 id 未知）
INSERT INTO organizations (tenant_id, parent_id, path, name, type, level, sort)
SELECT 1, 1, '/tmp-l1d/', '示范养老机构-二院区', 'CAMPUS', 1, 10
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM organizations
                    WHERE tenant_id = 1 AND name = '示范养老机构-二院区' AND deleted_at IS NULL);

UPDATE organizations
   SET path = CONCAT('/1/', id, '/')
 WHERE tenant_id = 1 AND name = '示范养老机构-二院区' AND path = '/tmp-l1d/';

-- 2) 二院区护理员账号 staff2（密码同其他开发账号 Kangyang@123）
INSERT INTO users (tenant_id, username, password_hash, real_name, user_type, status)
SELECT 1, 'staff2', '$2a$10$M91TwjGGvwaAW6ANCZP.quSLvL6ybW905llX0KoWNPd9NN2gvoUsq', '李护理', 'STAFF', 1
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM users
                    WHERE tenant_id = 1 AND username = 'staff2' AND deleted_at IS NULL);

-- 3) staff2 → CARE_STAFF，组织语境 = 二院区（这是"他在哪个院区"的唯一落点）
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT u.tenant_id, u.id, r.id, o.id, 'MANUAL'
  FROM users u
  JOIN roles r ON r.tenant_id = u.tenant_id AND r.code = 'CARE_STAFF' AND r.deleted_at IS NULL
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构-二院区' AND o.deleted_at IS NULL
 WHERE u.tenant_id = 1 AND u.username = 'staff2' AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM user_roles ur
                    WHERE ur.tenant_id = u.tenant_id AND ur.user_id = u.id
                      AND ur.role_id = r.id AND ur.org_id = o.id);

-- 4) staff1 的 CARE_STAFF 从「全局语境(org_id=0)」改成「一院区语境」，绑定才生效
UPDATE user_roles ur
  JOIN users u ON u.id = ur.user_id AND u.tenant_id = ur.tenant_id
  JOIN roles r ON r.id = ur.role_id AND r.tenant_id = ur.tenant_id
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构' AND o.deleted_at IS NULL
   SET ur.org_id = o.id
 WHERE u.tenant_id = 1 AND u.username = 'staff1' AND u.deleted_at IS NULL
   AND r.code = 'CARE_STAFF' AND r.deleted_at IS NULL
   AND ur.org_id = 0;

-- 4b) 若 staff1 的绑定行还不存在（空库直接跑本脚本时），补一行到一院区
INSERT INTO user_roles (tenant_id, user_id, role_id, org_id, grant_source)
SELECT u.tenant_id, u.id, r.id, o.id, 'MANUAL'
  FROM users u
  JOIN roles r ON r.tenant_id = u.tenant_id AND r.code = 'CARE_STAFF' AND r.deleted_at IS NULL
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构' AND o.deleted_at IS NULL
 WHERE u.tenant_id = 1 AND u.username = 'staff1' AND u.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM user_roles ur
                    WHERE ur.tenant_id = u.tenant_id AND ur.user_id = u.id AND ur.role_id = r.id);

-- 4c) admin 的 ORG_ADMIN 也从全局语境落到一院区：管理侧建单默认就带院区，
--     派单下拉也只会出现本院区的护理员（跨院区代派要显式传 orgId，属于例外不是默认）
UPDATE user_roles ur
  JOIN users u ON u.id = ur.user_id AND u.tenant_id = ur.tenant_id
  JOIN roles r ON r.id = ur.role_id AND r.tenant_id = ur.tenant_id
  JOIN organizations o ON o.tenant_id = u.tenant_id AND o.name = '示范养老机构' AND o.deleted_at IS NULL
   SET ur.org_id = o.id
 WHERE u.tenant_id = 1 AND u.username = 'admin' AND u.deleted_at IS NULL
   AND r.code = 'ORG_ADMIN' AND r.deleted_at IS NULL
   AND ur.org_id = 0;

-- 5) 历史任务回填 org_id（只填空值，不动已有值；没有可定位的组织就保持 NULL = 租户公共池）
--    5a. 已指派的任务：跟随执行人所在组织
UPDATE care_tasks ct
   SET ct.org_id = (SELECT MIN(ur.org_id) FROM user_roles ur
                     WHERE ur.tenant_id = ct.tenant_id AND ur.user_id = ct.executor_id AND ur.org_id > 0)
 WHERE ct.org_id IS NULL AND ct.executor_id IS NOT NULL AND ct.executor_id > 0
   AND EXISTS (SELECT 1 FROM user_roles ur
                WHERE ur.tenant_id = ct.tenant_id AND ur.user_id = ct.executor_id AND ur.org_id > 0);

--    5b. 未指派的任务：跟随建单人所在组织
UPDATE care_tasks ct
   SET ct.org_id = (SELECT MIN(ur.org_id) FROM user_roles ur
                     WHERE ur.tenant_id = ct.tenant_id AND ur.user_id = ct.created_by AND ur.org_id > 0)
 WHERE ct.org_id IS NULL AND (ct.executor_id IS NULL OR ct.executor_id = 0)
   AND ct.created_by IS NOT NULL AND ct.created_by > 0
   AND EXISTS (SELECT 1 FROM user_roles ur
                WHERE ur.tenant_id = ct.tenant_id AND ur.user_id = ct.created_by AND ur.org_id > 0);
