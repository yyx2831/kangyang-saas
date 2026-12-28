-- V1__l0_core.sql : L0 内核（31 表）
-- 来源：docs/养老康养SaaS全栈技术方案.md §3.2 / §3.4 / §3.2.1（v1.5）
-- 已按 §3.2.1 变换清单内联生成列与活跃唯一键；禁止回填裸键。

CREATE TABLE tenants (
  id            BIGINT       NOT NULL AUTO_INCREMENT,
  code          VARCHAR(64)  NOT NULL COMMENT '租户编码(唯一)',
  name          VARCHAR(128) NOT NULL,
  short_name    VARCHAR(64)  DEFAULT NULL,
  type          VARCHAR(16)  NOT NULL DEFAULT 'ORG' COMMENT 'GROUP集团/ORG机构',
  parent_id     BIGINT       DEFAULT NULL COMMENT '集团指向',
  status        TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0停用/1正常/2过期',
  expire_at     DATETIME(3)     DEFAULT NULL,
  remark        VARCHAR(255) DEFAULT NULL,
  created_by    BIGINT       DEFAULT NULL,
  created_at    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT       DEFAULT NULL,
  updated_at    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3)  DEFAULT NULL,
  active_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_tenant_active (active_code),
  KEY idx_tenant_parent (parent_id),
  KEY idx_tenant_status (status)
) ENGINE=InnoDB COMMENT='租户(客户)';
CREATE TABLE tenant_domains (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  domain        VARCHAR(128) NOT NULL,
  is_primary    TINYINT(1)  NOT NULL DEFAULT 0,
  ssl_status    VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT 'NONE/PENDING/OK/FAILED',
  verified_at   DATETIME(3)    DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_domain VARCHAR(128) GENERATED ALWAYS AS (IF(deleted_at IS NULL, domain, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_domain_active (active_domain),
  KEY idx_domain_tenant (tenant_id)
) ENGINE=InnoDB COMMENT='租户域名(白标入口)';
CREATE TABLE plans (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  code          VARCHAR(64) NOT NULL,
  name          VARCHAR(128) NOT NULL,
  price_monthly DECIMAL(12,2) NOT NULL DEFAULT 0,
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_plan_active (active_code)
) ENGINE=InnoDB COMMENT='套餐';
CREATE TABLE feature_catalog (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  code          VARCHAR(64) NOT NULL COMMENT '如 care-record.write',
  name          VARCHAR(128) NOT NULL,
  category      VARCHAR(32) NOT NULL DEFAULT 'BUSINESS' COMMENT 'PLATFORM/BUSINESS',
  meter_unit    VARCHAR(32) DEFAULT NULL COMMENT '计费单位:次/人/条/月',
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_feature_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_feature_active (active_feature_code)
) ENGINE=InnoDB COMMENT='功能(权益点)目录';
CREATE TABLE plan_features (
  plan_id       BIGINT      NOT NULL,
  feature_code  VARCHAR(64) NOT NULL,
  quota         INT         DEFAULT NULL COMMENT '用量上限, NULL=不限',
  params        JSON        DEFAULT NULL COMMENT '套餐级参数',
  PRIMARY KEY (plan_id, feature_code),
  KEY idx_pf_feature (feature_code)
) ENGINE=InnoDB COMMENT='套餐包含的功能';
CREATE TABLE tenant_subscriptions (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  plan_id       BIGINT      NOT NULL,
  status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/GRACE/EXPIRED/SUSPENDED; 同一租户同时仅一条 ACTIVE 或 GRACE',
  start_at      DATETIME(3)    NOT NULL,
  end_at        DATETIME(3)    DEFAULT NULL,
  grace_until   DATETIME(3)    DEFAULT NULL,
  auto_renew    TINYINT(1)  NOT NULL DEFAULT 1,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT      DEFAULT NULL,
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_sub_key BIGINT GENERATED ALWAYS AS (IF(status IN ('ACTIVE','GRACE'), tenant_id, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_sub_active (active_sub_key),
  KEY idx_sub_tenant (tenant_id, status)
) ENGINE=InnoDB COMMENT='租户订阅';
CREATE TABLE tenant_feature_overrides (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  feature_code  VARCHAR(64) NOT NULL,
  enabled       TINYINT(1)  NOT NULL DEFAULT 1,
  quota         INT         DEFAULT NULL,
  reason        VARCHAR(255) DEFAULT NULL,
  operator_id   BIGINT      DEFAULT NULL,
  expire_at     DATETIME(3)    DEFAULT NULL COMMENT '临时授予到期',
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_feature_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, feature_code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_override_active (tenant_id, active_feature_code),
  KEY idx_override_feature (feature_code)
) ENGINE=InnoDB COMMENT='租户级权益覆盖(临时授予/收敛)';
CREATE TABLE usage_records (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  feature_code  VARCHAR(64) NOT NULL,
  usage_date    DATE        NOT NULL,
  amount        INT         NOT NULL DEFAULT 0,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_usage (tenant_id, feature_code, usage_date),
  KEY idx_usage_date (usage_date)
) ENGINE=InnoDB COMMENT='用量记录(按月聚合前的日粒度)';
CREATE TABLE organizations (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  parent_id     BIGINT      DEFAULT NULL,
  path          VARCHAR(512) NOT NULL COMMENT '物化路径, 如 /1/4/9/',
  name          VARCHAR(128) NOT NULL,
  type          VARCHAR(16) NOT NULL COMMENT 'GROUP/ORG/CAMPUS/FLOOR/ROOM/AREA',
  level         INT         NOT NULL DEFAULT 0,
  sort          INT         NOT NULL DEFAULT 0,
  manager_id    BIGINT      DEFAULT NULL,
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT      DEFAULT NULL,
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  PRIMARY KEY (id),
  KEY idx_org_tenant_parent (tenant_id, parent_id),
  KEY idx_org_path (path(255))
) ENGINE=InnoDB COMMENT='组织树(集团/机构/院区/楼层/房间)';
CREATE TABLE users (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  username      VARCHAR(64) NOT NULL,
  password_hash VARCHAR(128) NOT NULL,
  real_name     VARCHAR(64) NOT NULL,
  phone         VARCHAR(255) DEFAULT NULL COMMENT '加密存储',
  email         VARCHAR(128) DEFAULT NULL,
  avatar        VARCHAR(255) DEFAULT NULL,
  user_type     VARCHAR(16)  NOT NULL DEFAULT 'STAFF' COMMENT 'STAFF员工/FAMILY家属/REGULATOR监管/PLATFORM平台方',
  status        TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0禁用/1正常',
  last_login_at DATETIME(3)     DEFAULT NULL,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT      DEFAULT NULL,
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3)  DEFAULT NULL,
  active_username VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, username, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_user_active (tenant_id, active_username),
  KEY idx_user_tenant (tenant_id)
) ENGINE=InnoDB COMMENT='用户';
CREATE TABLE roles (
  id              BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id       BIGINT      NOT NULL DEFAULT 0 COMMENT '0=平台预定义角色, >0=租户自定义',
  code            VARCHAR(64) NOT NULL,
  name            VARCHAR(64) NOT NULL,
  data_scope_type VARCHAR(16) NOT NULL DEFAULT 'SELF'
                  COMMENT 'ALL全部/UPWARD本级及下级/ORG本机构/CUSTOM自定义/SELF本人',
  is_default      TINYINT(1)  NOT NULL DEFAULT 0,
  status          TINYINT(1)  NOT NULL DEFAULT 1,
  created_by      BIGINT      DEFAULT NULL,
  created_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by      BIGINT      DEFAULT NULL,
  updated_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at      DATETIME(3) DEFAULT NULL,
  active_role_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_role_active (tenant_id, active_role_code)
) ENGINE=InnoDB COMMENT='角色';
CREATE TABLE permissions (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  module_code   VARCHAR(64) NOT NULL COMMENT '所属模块',
  code          VARCHAR(96) NOT NULL COMMENT '如 elder.archive.edit',
  name          VARCHAR(128) NOT NULL,
  type          VARCHAR(16) NOT NULL COMMENT 'MENU/BUTTON/API/DATA/FIELD',
  resource      VARCHAR(255) DEFAULT NULL COMMENT 'API 路径或字段标识',
  parent_id     BIGINT      DEFAULT NULL,
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_perm_code VARCHAR(96) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_perm_active (active_perm_code),
  KEY idx_perm_module (module_code)
) ENGINE=InnoDB COMMENT='权限点目录(模块注册时写入)';
CREATE TABLE user_roles (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  user_id       BIGINT      NOT NULL,
  role_id       BIGINT      NOT NULL,
  org_id        BIGINT      NOT NULL DEFAULT 0 COMMENT '角色生效的组织语境; 0=全局语境',
  grant_source  VARCHAR(16) NOT NULL DEFAULT 'MANUAL' COMMENT 'MANUAL/IMPORT/SYNC',
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_user_role_org (user_id, role_id, org_id),
  KEY idx_ur_tenant_user (tenant_id, user_id)
) ENGINE=InnoDB COMMENT='用户-角色(带组织语境)';
CREATE TABLE role_permissions (
  role_id       BIGINT      NOT NULL,
  permission_id BIGINT      NOT NULL,
  PRIMARY KEY (role_id, permission_id)
) ENGINE=InnoDB COMMENT='角色-权限点';
CREATE TABLE data_scope_details (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  role_id       BIGINT      NOT NULL,
  org_id        BIGINT      NOT NULL COMMENT 'CUSTOM 数据范围下允许的组织集合',
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_scope (role_id, org_id)
) ENGINE=InnoDB COMMENT='自定义数据范围明细';
CREATE TABLE field_auth_overrides (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  subject_type  VARCHAR(16) NOT NULL COMMENT 'ROLE角色/FAMILY_ROLE家属角色/USER用户',
  subject_id    BIGINT      NOT NULL DEFAULT 0 COMMENT '0=该主体类型的默认策略',
  resource_type VARCHAR(32) NOT NULL COMMENT '如 elderly_profiles',
  field_code    VARCHAR(64) NOT NULL COMMENT '字段标识',
  access        VARCHAR(16) NOT NULL COMMENT 'HIDE隐藏/MASK脱敏/READ可读/WRITE可写',
  priority      INT         NOT NULL DEFAULT 100 COMMENT '同主体同字段的层级, 数字小=优先级高',
  reason        VARCHAR(255) DEFAULT NULL,
  valid_from    DATE        NOT NULL,
  valid_until   DATE        DEFAULT NULL,
  granted_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at    DATETIME(3) DEFAULT NULL,
  is_active TINYINT(1) GENERATED ALWAYS AS (IF(deleted_at IS NULL, 1, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_field_override_act (tenant_id, subject_type, subject_id, resource_type, field_code, priority, is_active),
  KEY idx_fao_subject (tenant_id, subject_type, subject_id)
) ENGINE=InnoDB COMMENT='字段级收紧(deny-only): 只能压掉角色的READ/WRITE, 不能放开角色没有的权限';
CREATE TABLE platform_subjects (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  user_id       BIGINT      NOT NULL COMMENT '对应 users.id (user_type=PLATFORM)',
  subject_type  VARCHAR(16) NOT NULL DEFAULT 'OPERATOR' COMMENT 'OPERATOR平台运营/REGULATOR监管',
  status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE/DISABLED',
  valid_from    DATE        NOT NULL,
  valid_until   DATE        DEFAULT NULL,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_platform_user (user_id),
  KEY idx_psub_status (status)
) ENGINE=InnoDB COMMENT='平台主体(跨租户聚合的身份来源, 不复用 org_id=0)';
CREATE TABLE platform_tenant_grants (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  subject_id    BIGINT      NOT NULL COMMENT 'platform_subjects.id',
  target_tenant_id BIGINT   NOT NULL COMMENT '被授权可聚合的租户(故意不叫 tenant_id, 避免被拦截器当归属列)',
  scope_type    VARCHAR(16) NOT NULL DEFAULT 'AGGREGATE' COMMENT 'AGGREGATE聚合/EXPORT导出',
  granted_by    BIGINT      DEFAULT NULL,
  granted_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  valid_until   DATE        DEFAULT NULL,
  revoked_at    DATETIME(3) DEFAULT NULL COMMENT '撤销时间; 撤销=写入本列, 不删行',
  revoked_by    BIGINT      DEFAULT NULL,
  is_active TINYINT(1) GENERATED ALWAYS AS (IF(revoked_at IS NULL, 1, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_ptg_act (subject_id, target_tenant_id, scope_type, is_active),
  KEY idx_ptg_subject (subject_id)
) ENGINE=InnoDB COMMENT='平台主体可跨租户集合授权';
CREATE TABLE modules (
  id              BIGINT      NOT NULL AUTO_INCREMENT,
  code            VARCHAR(64) NOT NULL,
  name            VARCHAR(128) NOT NULL,
  category        VARCHAR(32) DEFAULT NULL,
  description     VARCHAR(512) DEFAULT NULL,
  current_version VARCHAR(32) NOT NULL,
  status          TINYINT(1)  NOT NULL DEFAULT 1,
  requires        JSON        DEFAULT NULL,
  features        JSON        DEFAULT NULL,
  created_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at      DATETIME(3) DEFAULT NULL,
  active_module_code VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, code, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_module_active (active_module_code)
) ENGINE=InnoDB COMMENT='模块注册表';
CREATE TABLE module_versions (
  id              BIGINT      NOT NULL AUTO_INCREMENT,
  module_id       BIGINT      NOT NULL,
  version         VARCHAR(32) NOT NULL,
  manifest        JSON        NOT NULL,
  compatible_core VARCHAR(64) DEFAULT NULL,
  status          VARCHAR(16) NOT NULL DEFAULT 'RELEASED' COMMENT 'DEV/BETA/RELEASED/DEPRECATED',
  released_at     DATETIME(3)    DEFAULT NULL,
  created_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_mv (module_id, version)
) ENGINE=InnoDB COMMENT='模块版本与清单(manifest)';
CREATE TABLE tenant_modules (
  id              BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id       BIGINT      NOT NULL,
  module_id       BIGINT      NOT NULL,
  enabled         TINYINT(1)  NOT NULL DEFAULT 1,
  installed_version VARCHAR(32) NOT NULL,
  config          JSON        DEFAULT NULL,
  granted_by      BIGINT      DEFAULT NULL,
  granted_at      DATETIME(3)    DEFAULT NULL,
  created_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at      DATETIME(3) DEFAULT NULL,
  active_module_id BIGINT GENERATED ALWAYS AS (IF(deleted_at IS NULL, module_id, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_tm_active (tenant_id, active_module_id)
) ENGINE=InnoDB COMMENT='租户开通的模块';
CREATE TABLE feature_flags (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL DEFAULT 0 COMMENT '0=平台默认策略',
  module_code   VARCHAR(64) NOT NULL,
  flag_key      VARCHAR(64) NOT NULL,
  target_type   VARCHAR(16) NOT NULL COMMENT 'TENANT租户/USER用户/PERCENT比例',
  target_value  VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'TENANT留空串; USER=用户ID; PERCENT=启用阈值百分比0-100(散列取模100后小于阈值即命中)',
  enabled       TINYINT(1)  NOT NULL DEFAULT 0,
  start_at      DATETIME(3) DEFAULT NULL,
  end_at        DATETIME(3) DEFAULT NULL,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at    DATETIME(3) DEFAULT NULL,
  is_active TINYINT(1) GENERATED ALWAYS AS (IF(deleted_at IS NULL, 1, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_flag_act (tenant_id, module_code, flag_key, target_type, target_value, is_active),
  KEY idx_flag_module (module_code)
) ENGINE=InnoDB COMMENT='功能灰度开关(租户/用户/比例)';
CREATE TABLE context_policies (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL DEFAULT 0 COMMENT '0=平台默认策略',
  module_code    VARCHAR(64) NOT NULL DEFAULT '' COMMENT '空串=不限模块',
  permission_code VARCHAR(96) NOT NULL DEFAULT '' COMMENT '空串=不限权限点',
  dimension      VARCHAR(16) NOT NULL COMMENT 'TIME时段/TERMINAL终端/REGION地域/RESOURCE_STATE资源状态',
  match_expr     JSON        NOT NULL COMMENT '匹配表达式(结构化, 不可执行脚本)',
  effect         VARCHAR(8)  NOT NULL COMMENT 'ALLOW/DENY',
  priority       INT         NOT NULL DEFAULT 100,
  valid_from     DATE        NOT NULL,
  valid_until    DATE        DEFAULT NULL,
  created_by     BIGINT      DEFAULT NULL,
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  is_active TINYINT(1) GENERATED ALWAYS AS (IF(deleted_at IS NULL, 1, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_ctx_pol_act (tenant_id, module_code, permission_code, dimension, priority, is_active),
  KEY idx_ctx_pol_mod (tenant_id, module_code)
) ENGINE=InnoDB COMMENT='上下文策略(时段/终端/地域/资源状态)';
CREATE TABLE menu_nodes (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  parent_id     BIGINT      DEFAULT NULL,
  menu_key      VARCHAR(64) NOT NULL,
  name          VARCHAR(64) NOT NULL,
  icon          VARCHAR(64) DEFAULT NULL,
  route         VARCHAR(128) DEFAULT NULL,
  permission_code VARCHAR(96) DEFAULT NULL,
  module_code   VARCHAR(64) DEFAULT NULL,
  sort          INT         NOT NULL DEFAULT 0,
  visible       TINYINT(1)  NOT NULL DEFAULT 1,
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_menu_key VARCHAR(64) GENERATED ALWAYS AS (IF(deleted_at IS NULL, menu_key, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_menu_active (active_menu_key),
  KEY idx_menu_parent (parent_id)
) ENGINE=InnoDB COMMENT='菜单树(平台模板)';
CREATE TABLE menu_grants (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  menu_node_id  BIGINT      NOT NULL,
  role_id       BIGINT      NOT NULL DEFAULT 0 COMMENT '0=全部角色, >0=指定角色',
  hidden        TINYINT(1)  NOT NULL DEFAULT 0,
  sort          INT         NOT NULL DEFAULT 0,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_mg (tenant_id, menu_node_id, role_id)
) ENGINE=InnoDB COMMENT='租户-角色级菜单裁剪';
CREATE TABLE ui_pages (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL DEFAULT 0 COMMENT '0=平台默认页, >0=租户覆盖页',
  page_key      VARCHAR(96) NOT NULL,
  title         VARCHAR(128) NOT NULL,
  schema_id     BIGINT      DEFAULT NULL,
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT      DEFAULT NULL,
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_page_key VARCHAR(96) GENERATED ALWAYS AS (IF(deleted_at IS NULL, page_key, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_page_active (tenant_id, active_page_key)
) ENGINE=InnoDB COMMENT='页面注册';
CREATE TABLE ui_schemas (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  page_key      VARCHAR(96) NOT NULL,
  version       INT         NOT NULL,
  `schema`      JSON        NOT NULL COMMENT '表单/列表/仪表盘 schema',
  status        VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_schema (page_key, version)
) ENGINE=InnoDB COMMENT='页面 schema 版本(可降级渲染)';
CREATE TABLE tenant_brands (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  platform_name VARCHAR(128) NOT NULL COMMENT '平台名',
  logo_url      VARCHAR(255) DEFAULT NULL,
  favicon_url   VARCHAR(255) DEFAULT NULL,
  colors        JSON        DEFAULT NULL COMMENT '主色/辅助色/语义色',
  css_vars      JSON        DEFAULT NULL COMMENT '圆角/字号/阴影等',
  login_config  JSON        DEFAULT NULL COMMENT '登录页文案/背景/布局',
  email_footer  JSON        DEFAULT NULL,
  report_header JSON        DEFAULT NULL COMMENT '报表/上报抬头与公章位',
  contrast_passed TINYINT(1) NOT NULL DEFAULT 0 COMMENT '品牌色对比度校验(正文>=4.5:1)是否通过',
  status        TINYINT(1)  NOT NULL DEFAULT 1,
  created_by    BIGINT      DEFAULT NULL,
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_by    BIGINT      DEFAULT NULL,
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_brand_tenant BIGINT GENERATED ALWAYS AS (IF(deleted_at IS NULL, tenant_id, NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_brand_active (active_brand_tenant)
) ENGINE=InnoDB COMMENT='租户品牌(白标)';
CREATE TABLE tenant_terms (
  id            BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id     BIGINT      NOT NULL,
  namespace     VARCHAR(64) NOT NULL DEFAULT 'common',
  term_key      VARCHAR(96) NOT NULL,
  term_value    VARCHAR(128) NOT NULL COMMENT '术语替换, 如 老人->长者',
  created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  deleted_at     DATETIME(3) DEFAULT NULL,
  active_term_ref VARCHAR(160) GENERATED ALWAYS AS (IF(deleted_at IS NULL, CONCAT_WS(0x1f, namespace, term_key), NULL)) STORED COMMENT '活跃分支标记(仅用于唯一约束)',
  PRIMARY KEY (id),
  UNIQUE KEY uniq_term_active (tenant_id, active_term_ref)
) ENGINE=InnoDB COMMENT='租户术语表(i18n/称谓定制)';
CREATE TABLE audit_logs (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL,
  operator_id    BIGINT      DEFAULT NULL,
  operator_name  VARCHAR(64) DEFAULT NULL,
  action         VARCHAR(64) NOT NULL,
  module_code    VARCHAR(64) DEFAULT NULL,
  resource_type  VARCHAR(64) DEFAULT NULL,
  resource_id    VARCHAR(64) DEFAULT NULL,
  before_digest  JSON        DEFAULT NULL COMMENT '变更前差异摘要(SHA-256/脱敏字段), 禁止落敏感原文',
  after_digest   JSON        DEFAULT NULL COMMENT '变更后差异摘要(SHA-256/脱敏字段)',
  retain_until   DATE        NOT NULL COMMENT '留存到期日, 到期归档/清除',
  result         VARCHAR(16) DEFAULT NULL COMMENT 'SUCCESS/DENIED/ERROR',
  ip             VARCHAR(64) DEFAULT NULL,
  user_agent     VARCHAR(255) DEFAULT NULL,
  trace_id       VARCHAR(64) DEFAULT NULL,
  created_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_audit_tenant_time (tenant_id, created_at),
  KEY idx_audit_operator (tenant_id, operator_id, created_at),
  KEY idx_audit_trace (trace_id)
) ENGINE=InnoDB COMMENT='审计日志(只存脱敏摘要/哈希, 禁止敏感原文; 按月分表 audit_logs_yyyyMM)';
CREATE TABLE idempotency_keys (
  id             BIGINT      NOT NULL AUTO_INCREMENT,
  tenant_id      BIGINT      NOT NULL,
  biz_type       VARCHAR(64) NOT NULL COMMENT '如 care_record.create',
  biz_id         VARCHAR(64) DEFAULT NULL,
  request_hash   VARCHAR(64) NOT NULL,
  response_data  JSON        DEFAULT NULL COMMENT '仅引用/摘要, 不含敏感原文',
  expire_at      DATETIME(3)    NOT NULL,
  created_at     DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uniq_idem (tenant_id, biz_type, request_hash),
  KEY idx_idem_expire (expire_at)
) ENGINE=InnoDB COMMENT='幂等键(防重复提交)';