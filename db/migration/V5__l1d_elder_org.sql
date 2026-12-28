-- V5__l1d_elder_org.sql : 长者档案加归属列 org_id（只加列 + 回填，不新增表，表数仍 43）
-- 背景：v2.7 起档案归属只按 current_bed_id 推导，于是「没床位的档案」永远落租户公共池
--       （建档未入住、退院、以及历史脏数据）。机构一多，院区管理员就看不到本院的预登记档案，
--       也无法把档案挂到院区做报表。V5 给档案加一份显式归属。
-- 口径：org_id 指向 ORG/CAMPUS 节点（与 beds.org_id 同域，但档案统一写「归并后的院区节点」）；
--       为空 = 租户公共池。读写优先级：org_id > 按 current_bed_id 推导（存量未回填的兜底）。
-- 幂等：dev-up 会对已存在的库重复执行本文件；MySQL 8 无 ADD COLUMN IF NOT EXISTS，用 information_schema 守卫。
-- 回填可重跑：只补 org_id is null 且 current_bed_id 非空的行，第二次执行无变化。

SET @ddl := (SELECT IF(
  (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'elderly_profiles' AND column_name = 'org_id') = 0,
  'ALTER TABLE elderly_profiles ADD COLUMN org_id BIGINT DEFAULT NULL COMMENT ''档案归属的组织节点(ORG/CAMPUS)；空=租户公共池''',
  'SELECT 1'));
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl := (SELECT IF(
  (SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'elderly_profiles' AND index_name = 'idx_elder_org') = 0,
  'ALTER TABLE elderly_profiles ADD KEY idx_elder_org (tenant_id, org_id)',
  'SELECT 1'));
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 回填：在住且有床位的档案，按其床位归到最近的 ORG/CAMPUS 节点（与 CampusResolver#campusOfBed 同口径）
UPDATE elderly_profiles p
SET p.org_id = (
  SELECT (
    SELECT o2.id FROM organizations o2
    WHERE o2.tenant_id = b.tenant_id AND o2.deleted_at IS NULL
      AND o2.type IN ('ORG', 'CAMPUS') AND ob.path LIKE CONCAT(o2.path, '%')
    ORDER BY LENGTH(o2.path) DESC LIMIT 1
  )
  FROM beds b
  JOIN organizations ob ON ob.tenant_id = b.tenant_id AND ob.id = b.org_id
  WHERE b.tenant_id = p.tenant_id AND b.id = p.current_bed_id AND b.deleted_at IS NULL
)
WHERE p.org_id IS NULL AND p.current_bed_id IS NOT NULL AND p.deleted_at IS NULL;
