-- v5.0：历史授权行的来源回填——把「平台开通租户时自动建的初始管理员授权」标成 PROVISION
--
-- 背景：grant_source 这一列从 V1 就在（MANUAL/IMPORT/SYNC），但 v4.2 才引入 PROVISION（平台开通租户
-- 时自动创建）。此前的开通流程与运营手工授予都落在默认值 MANUAL，于是在授权明细里根本区分不出
-- 「这条是系统给的、还是有人手工加的」——而这正是运营判断「这条授权能不能动、该不该撤」的前提。
--
-- 判据（必须同时成立，故意保守：「不可证就不猜」）：
--   1) 该行仍是 MANUAL —— 幂等靠这条：跑第二遍没有任何 MANUAL 行满足，天然不会重复改；
--   2) org_id = 0 —— 开通只写「租户全局语境」，不会写院区；
--   3) 角色 code = ORG_ADMIN 且未软删；
--   4) 该行 user_id 就是本租户**最早创建的用户**（开通事务先建管理员；用 min(id) 而不是 min(created_at)，
--      因为 created_at 可能被测试脚本改过）；
--   5) 该行 created_at 与用户的 created_at 相差 ≤ 2 秒（开通在同一个事务里落这两行；seed 里手工建的
--      DEMO/admin 与它的授权行隔了一个多小时，不会被误标）。
--
-- 明确不改：seed 手工授的 ORG_ADMIN、运营后来 PUT 出来的授权、CARE_STAFF/CAMPUS_ADMIN/FLOAT_NURSE 等
-- 一律保持 MANUAL——它们的来源不可证，猜一个枚举值等于编数据。
--
-- 只更新来源列，不动生效期与组织语境，因此不改变任何权限判定结果。

UPDATE user_roles ur
JOIN users u
  ON u.id = ur.user_id AND u.tenant_id = ur.tenant_id AND u.deleted_at IS NULL
JOIN roles r
  ON r.id = ur.role_id AND r.tenant_id = ur.tenant_id AND r.deleted_at IS NULL
JOIN (
  SELECT tenant_id, MIN(id) AS first_user_id
  FROM users
  WHERE deleted_at IS NULL
  GROUP BY tenant_id
) fu
  ON fu.tenant_id = ur.tenant_id AND fu.first_user_id = ur.user_id
SET ur.grant_source = 'PROVISION'
WHERE ur.grant_source = 'MANUAL'
  AND ur.org_id = 0
  AND r.code = 'ORG_ADMIN'
  AND ABS(TIMESTAMPDIFF(SECOND, u.created_at, ur.created_at)) <= 2;
