-- v4.6：在住 / 床位按日快照留档
-- 背景：趋势里的「在住曲线」此前只能由入住/退院流水反推，与当天真实在住的差只能靠 residentDrift 事后对账；
-- 一旦档案或流水被改（软删、改归属），历史会跟着变。本表把「某天某院区的在住与床位」冻结成一行。
--
-- source 语义（读端 residentSource 与之对应）：
--   SNAPSHOT = 当日实测（定时任务或手动记录时读取当时的档案/床位真实状态，行不可再被回填覆盖）
--   BACKFILL = 历史回填（用流水反推生成，只补「今天之前、且没有 SNAPSHOT 行」的日期）
-- 唯一键保证「一租户一院区一天一行」，重复记录原地 update（BACKFILL 不得覆盖 SNAPSHOT）。
CREATE TABLE IF NOT EXISTS occupancy_snapshots (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id BIGINT NOT NULL COMMENT '租户',
  campus_id BIGINT NOT NULL COMMENT '最近的 ORG/CAMPUS 节点 id（与报表 campus_id 同口径）',
  snapshot_date DATE NOT NULL COMMENT '快照归属日（当日末刻口径）',
  resident_count INT NOT NULL DEFAULT 0 COMMENT '在住人数',
  bed_total INT NOT NULL DEFAULT 0 COMMENT '床位总数',
  bed_idle INT NOT NULL DEFAULT 0 COMMENT '空闲床',
  bed_occupied INT NOT NULL DEFAULT 0 COMMENT '占用床',
  bed_maintenance INT NOT NULL DEFAULT 0 COMMENT '维护床',
  source VARCHAR(16) NOT NULL DEFAULT 'SNAPSHOT' COMMENT 'SNAPSHOT=当日实测；BACKFILL=流水反推回填',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uniq_occupancy_snapshot (tenant_id, campus_id, snapshot_date),
  KEY idx_occupancy_date (tenant_id, snapshot_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='在住/床位按日快照（v4.6）';
