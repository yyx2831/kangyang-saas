-- v5.30：交接班第三维「按班组」——班组挂在人身上
-- 只加一列，不改任何既有判定：NULL = 这个人没编班组（按班组摊开时会落进「执行人未编班组」那一桶）。
-- 为什么不建 teams 表：班组目前只是「交班时按谁一组看」的标签，没有独立生命周期（没有组长、没有成员审批、没有跨院区归属），
-- 建表会立刻带出「谁维护、怎么改、删了怎么办」一堆规则，成本远大于收益；等真有排班/绩效口径了再独立成表。
ALTER TABLE users
  ADD COLUMN team_name VARCHAR(32) NULL COMMENT '班组名（v5.30 交接班按班组用；NULL=未编班组）' AFTER status,
  ADD KEY idx_users_team (tenant_id, team_name);
