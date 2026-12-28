-- V3__l1b_care.sql : L1b 照护执行纵切（4 表：照护计划 / 照护任务 / 护理记录 / 附件）
-- care_plans.plan_no 与 care_tasks.idempotency_key 属 §3.2.1 永久唯一白名单：保持裸键，不加生成列。
-- care_records 是禁删表（无 deleted_at，纠错走新增记录）。

CREATE TABLE attachments (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  biz_type      VARCHAR(64) NOT NULL,
  biz_id        BIGINT      DEFAULT NULL,
  file_name     VARCHAR(255) NOT NULL,
  file_path     VARCHAR(512) NOT NULL,
  mime          VARCHAR(64) DEFAULT NULL,
  size_bytes    BIGINT      DEFAULT NULL,
  uploader_id   BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  KEY idx_att_biz (biz_type, biz_id),
  KEY idx_att_tenant (tenant_id)
) ENGINE=InnoDB COMMENT='附件';
CREATE TABLE care_plans (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL,
  elder_id       BIGINT      NOT NULL,
  plan_no        VARCHAR(64) NOT NULL,
  care_level     VARCHAR(16) DEFAULT NULL,
  items          JSON        DEFAULT NULL COMMENT '服务项目/频次/注意事项',
  effective_from DATE        NOT NULL,
  effective_to   DATE        DEFAULT NULL,
  reviewer_id    BIGINT      DEFAULT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_by     BIGINT      DEFAULT NULL,
  created_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by     BIGINT      DEFAULT NULL,
  updated_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uniq_plan_no (tenant_id, plan_no),
  KEY idx_plan_elder (tenant_id, elder_id, status)
) ENGINE=InnoDB COMMENT='照护计划';
CREATE TABLE care_tasks (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL,
  plan_id        BIGINT      DEFAULT NULL,
  elder_id       BIGINT      NOT NULL,
  executor_id    BIGINT      DEFAULT NULL,
  org_id         BIGINT      DEFAULT NULL,
  shift_date     DATE        NOT NULL,
  time_slot      VARCHAR(16) DEFAULT NULL COMMENT '早/中/晚/夜间',
  content        VARCHAR(255) NOT NULL,
  status         VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/DONE/SKIPPED',
  done_at        DATETIME(3)    DEFAULT NULL,
  record_id      BIGINT      DEFAULT NULL,
  idempotency_key VARCHAR(64) NOT NULL COMMENT '服务端必填, 防重复生成',
  created_by     BIGINT      DEFAULT NULL,
  created_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by     BIGINT      DEFAULT NULL,
  updated_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uniq_task_idem (tenant_id, idempotency_key),
  KEY idx_task_executor_date (tenant_id, executor_id, shift_date),
  KEY idx_task_elder (tenant_id, elder_id, shift_date)
) ENGINE=InnoDB COMMENT='照护任务(排班产生)';
CREATE TABLE care_records (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL,
  record_no      VARCHAR(64) NOT NULL COMMENT '业务流水号',
  elder_id       BIGINT      NOT NULL,
  task_id        BIGINT      DEFAULT NULL,
  executor_id    BIGINT      NOT NULL,
  org_id         BIGINT      DEFAULT NULL,
  shift_date     DATE        NOT NULL,
  category       VARCHAR(32) DEFAULT NULL COMMENT '生活照料/护理/安全/文娱',
  content        TEXT        NOT NULL,
  attachments    JSON        DEFAULT NULL,
  source         VARCHAR(16) NOT NULL DEFAULT 'APP' COMMENT 'APP/WEB/IMPORT',
  created_by     BIGINT      DEFAULT NULL,
  created_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_record_no (tenant_id, record_no),
  KEY idx_record_elder_date (tenant_id, elder_id, shift_date),
  KEY idx_record_executor (tenant_id, executor_id, created_at)
) ENGINE=InnoDB COMMENT='护理记录(只增不改, 纠错用新记录)';