-- seed_l0_plans.sql : 套餐、功能目录、套餐功能、存量租户订阅兜底（幂等，可重复跑）
--
-- 口径（POC 取舍，见方案 §4.11）：
--   1. feature_catalog.code 与权限点 code 同名，即「功能码 = 权限点码」，省一层映射；
--      真实产品要把「一个功能对应多个权限点」拆开时再建 permission → feature 字典。
--   2. 两档套餐：BASIC（基础版）= 档案 / 床位 / 评估 / 同意 4 项；PRO（专业版）= 全部 8 项。
--      价格都为 0（演示不收费），真实定价进 plans.price_monthly。
--   3. 存量租户兜底：DEMO / T2 / QINGHE_01 一律置 PRO（不改变已有 252 条冒烟的行为），
--      受限演示（BASIC）只由「开通租户」显式选 BASIC 产生。QINGHE_01 的 end_at 跟随 tenants.expire_at。
--   4. 依赖顺序：必须在 seed_l0.sql（会插 plans(id=1 BASIC)、tenants、DEMO 一条订阅）之后执行。

SET NAMES utf8mb4;

-- ---------- 1. 功能目录（8 条 = 8 个权限点） ----------
INSERT INTO feature_catalog (code, name, category)
SELECT 'core.user.manage', '用户管理', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'core.user.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'core.role.manage', '角色与权限', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'core.role.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.elder.manage', '长者档案', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.elder.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.bed.manage', '床位管理', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.bed.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.assess.manage', '能力评估', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.assess.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.consent.manage', '同意台账', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.consent.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.care.manage', '照护计划', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.care.manage' AND f.deleted_at IS NULL);

INSERT INTO feature_catalog (code, name, category)
SELECT 'data.care.execute', '照护执行', 'BUSINESS' FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM feature_catalog f WHERE f.code = 'data.care.execute' AND f.deleted_at IS NULL);

-- ---------- 2. 套餐：BASIC 已在 seed_l0 插入，这里只补 PRO ----------
INSERT INTO plans (code, name, price_monthly, status)
SELECT 'PRO', '专业版', 0.00, 1 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM plans p WHERE p.code = 'PRO' AND p.deleted_at IS NULL);

-- ---------- 3. 套餐包含的功能 ----------
-- PRO = 8 项全含
INSERT INTO plan_features (plan_id, feature_code)
SELECT p.id, x.code
FROM plans p
JOIN (
    SELECT 'core.user.manage'     AS code UNION ALL
    SELECT 'core.role.manage'     UNION ALL
    SELECT 'data.elder.manage'    UNION ALL
    SELECT 'data.bed.manage'      UNION ALL
    SELECT 'data.assess.manage'   UNION ALL
    SELECT 'data.consent.manage'  UNION ALL
    SELECT 'data.care.manage'     UNION ALL
    SELECT 'data.care.execute'
) x ON 1 = 1
WHERE p.code = 'PRO' AND p.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM plan_features pf WHERE pf.plan_id = p.id AND pf.feature_code = x.code);

-- BASIC = 档案 / 床位 / 评估 / 同意（不含用户、角色、照护计划、照护执行）
INSERT INTO plan_features (plan_id, feature_code)
SELECT p.id, x.code
FROM plans p
JOIN (
    SELECT 'data.elder.manage'    AS code UNION ALL
    SELECT 'data.bed.manage'      UNION ALL
    SELECT 'data.assess.manage'   UNION ALL
    SELECT 'data.consent.manage'
) x ON 1 = 1
WHERE p.code = 'BASIC' AND p.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM plan_features pf WHERE pf.plan_id = p.id AND pf.feature_code = x.code);

-- ---------- 4. 存量租户订阅兜底 ----------
-- 4.1 已有活跃订阅的存量租户（DEMO 等）：把套餐改成 PRO，保留原 start_at / end_at
UPDATE tenant_subscriptions s
JOIN tenants t ON t.id = s.tenant_id
JOIN plans p   ON p.code = 'PRO' AND p.deleted_at IS NULL
SET s.plan_id = p.id
WHERE t.code IN ('DEMO', 'T2', 'QINGHE_01')
  AND s.status IN ('ACTIVE', 'GRACE')
  AND s.deleted_at IS NULL;

-- 4.2 还没有活跃订阅的存量租户：补一条 PRO（end_at 跟 tenants.expire_at，未设则为 NULL=长期）
INSERT INTO tenant_subscriptions (tenant_id, plan_id, status, start_at, end_at, auto_renew)
SELECT t.id, p.id, 'ACTIVE', CURRENT_TIMESTAMP(3), t.expire_at, 1
FROM tenants t
JOIN plans p ON p.code = 'PRO' AND p.deleted_at IS NULL
WHERE t.code IN ('DEMO', 'T2', 'QINGHE_01')
  AND t.deleted_at IS NULL
  AND NOT EXISTS (
      SELECT 1 FROM tenant_subscriptions s
      WHERE s.tenant_id = t.id AND s.status IN ('ACTIVE', 'GRACE') AND s.deleted_at IS NULL
  );

-- ---------- 5. 结果自述（便于人看，非断言） ----------
SELECT p.code AS plan_code, p.name AS plan_name, COUNT(pf.feature_code) AS feature_count
FROM plans p
LEFT JOIN plan_features pf ON pf.plan_id = p.id
WHERE p.deleted_at IS NULL
GROUP BY p.id, p.code, p.name
ORDER BY p.id;

SELECT t.code AS tenant_code, s.status AS sub_status, p.code AS plan_code,
       s.start_at, s.end_at
FROM tenant_subscriptions s
JOIN tenants t ON t.id = s.tenant_id
JOIN plans p   ON p.id = s.plan_id
WHERE s.status IN ('ACTIVE', 'GRACE')
ORDER BY s.tenant_id;
