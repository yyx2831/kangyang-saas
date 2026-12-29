-- 自检脚本：对应 Flyway V1 (L0) + V2 (L1a) + V3 (L1b)，共 49 张业务表
-- 依据：docs/养老康养SaaS全栈技术方案.md §3.5
-- 用法：mysql -u<user> -p <db> < selfcheck_l0_l1a.sql
-- 判定：R1/R2/R3/R5/R6 只要有任何一行输出即为失败；R0/R7/R8/R9 是断言行，比对 val 与 expected。
-- 说明：§3.5 规则 4（日志明文出口）是代码扫描，不在本 SQL 内；flyway 自身的元数据表不计入 R0/R5。

SET @db = DATABASE();

-- R0：表数量断言（L0 31 + L1a 8 + L1b 4 + L1e 1 + v5.3 cache_epochs 1 + v4.6 occupancy_snapshots 1 + v5.60 fee_bills/bill_items 2 + v5.80 payments 1 + v5.88 audit_read_day 1 = 49，不含 flyway_schema_history）
SELECT 'R0_table_count' AS rule, COUNT(*) AS val, 49 AS expected
FROM information_schema.tables
WHERE table_schema = @db AND table_type = 'BASE TABLE'
  AND table_name <> 'flyway_schema_history';

-- R1：含 deleted_at 且存在业务唯一键的表，唯一索引必须引用生成列活跃分支
--     永久唯一白名单（care_plans / care_tasks / fee_bills / ltc_assessments）不在本批，仍列出以保持一致
SELECT 'R1_uniq_without_gen_active' AS rule, t.table_name AS violator
FROM information_schema.tables t
WHERE t.table_schema = @db AND t.table_type = 'BASE TABLE'
  AND EXISTS (SELECT 1 FROM information_schema.columns c
              WHERE c.table_schema = t.table_schema AND c.table_name = t.table_name
                AND c.column_name = 'deleted_at')
  AND EXISTS (SELECT 1 FROM information_schema.statistics s
              WHERE s.table_schema = t.table_schema AND s.table_name = t.table_name
                AND s.non_unique = 0 AND s.index_name <> 'PRIMARY')
  AND NOT EXISTS (
        SELECT 1 FROM information_schema.statistics s2
          JOIN information_schema.columns c2
            ON c2.table_schema = s2.table_schema AND c2.table_name = s2.table_name
           AND c2.column_name = s2.column_name
        WHERE s2.table_schema = t.table_schema AND s2.table_name = t.table_name
          AND s2.non_unique = 0 AND s2.index_name <> 'PRIMARY'
          AND c2.extra LIKE '%GENERATED%')
  AND t.table_name NOT IN ('care_plans','care_tasks','fee_bills','ltc_assessments');

-- R2：唯一索引里的列不得可空（生成列除外——它的 NULL 是活跃分支的设计）
SELECT 'R2_nullable_uniq_col' AS rule, s.table_name, s.index_name, s.column_name AS violator
FROM information_schema.statistics s
  JOIN information_schema.columns c
    ON c.table_schema = s.table_schema AND c.table_name = s.table_name
   AND c.column_name = s.column_name
WHERE s.table_schema = @db AND s.non_unique = 0 AND s.index_name <> 'PRIMARY'
  AND c.is_nullable = 'YES' AND c.extra NOT LIKE '%GENERATED%';

-- R3：禁删表不得有 deleted_at
SELECT 'R3_banned_has_deleted_at' AS rule, c.table_name AS violator
FROM information_schema.columns c
WHERE c.table_schema = @db AND c.column_name = 'deleted_at'
  AND c.table_name IN ('assessments','care_records','payments','ltc_declarations',
                       'ltc_settlements','audit_logs','idempotency_keys',
                       'integration_logs','report_snapshots');

-- R5：所有时间列精度必须为 (3)
SELECT 'R5_datetime_precision_not3' AS rule, c.table_name, c.column_name, c.datetime_precision AS violator
FROM information_schema.columns c
WHERE c.table_schema = @db AND c.data_type IN ('datetime','timestamp')
  AND c.table_name <> 'flyway_schema_history'
  AND c.datetime_precision <> 3;

-- R6：生成列不得引用非确定性函数
SELECT 'R6_nondeterministic_gen' AS rule, c.table_name, c.column_name AS violator
FROM information_schema.columns c
WHERE c.table_schema = @db AND c.extra LIKE '%GENERATED%'
  AND UPPER(c.generation_expression) REGEXP 'CURDATE|CURTIME|NOW\\(|CURRENT_TIMESTAMP|RAND\\(|UUID\\(';

-- R7：订阅单活跃约束断言（found 应为 1，expr 应含 ACTIVE/GRACE）
SELECT 'R7_sub_active' AS rule,
       (SELECT COUNT(*) FROM information_schema.statistics
         WHERE table_schema = @db AND table_name = 'tenant_subscriptions'
           AND index_name = 'uniq_sub_active') AS found,
       1 AS expected,
       (SELECT c.generation_expression FROM information_schema.columns c
         WHERE c.table_schema = @db AND c.table_name = 'tenant_subscriptions'
           AND c.column_name = 'active_sub_key') AS expr;

-- R8：平台授权撤销留痕断言（revoke_cols 应为 2，gen_in_uniq 应为 1）
SELECT 'R8_ptg_revoke' AS rule,
       (SELECT COUNT(*) FROM information_schema.columns
         WHERE table_schema = @db AND table_name = 'platform_tenant_grants'
           AND column_name IN ('revoked_at','revoked_by')) AS revoke_cols,
       2 AS expected_revoke_cols,
       (SELECT COUNT(DISTINCT s.column_name) FROM information_schema.statistics s
          JOIN information_schema.columns c
            ON c.table_schema = s.table_schema AND c.table_name = s.table_name
           AND c.column_name = s.column_name
        WHERE s.table_schema = @db AND s.table_name = 'platform_tenant_grants'
          AND s.index_name = 'uniq_ptg_act' AND c.extra LIKE '%GENERATED%') AS gen_in_uniq,
       1 AS expected_gen_in_uniq;

-- R9：L1b 唯一键断言（照护计划 plan_no / 任务 idempotency_key / 记录 record_no 必须是裸键）
--     §3.2.1 永久唯一白名单：不允许加生成列（编号永久不可复用，删后不许重建同号）。
SELECT 'R9_l1b_bare_keys' AS rule,
       (SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
         WHERE table_schema = @db
           AND table_name IN ('care_plans','care_tasks','care_records')
           AND non_unique = 0
           AND index_name IN ('uniq_plan_no','uniq_task_idem','uniq_record_no')) AS bare_keys,
       3 AS expected_bare_keys,
       (SELECT COUNT(DISTINCT s.index_name) FROM information_schema.statistics s
          JOIN information_schema.columns c
            ON c.table_schema = s.table_schema AND c.table_name = s.table_name
           AND c.column_name = s.column_name
        WHERE s.table_schema = @db
          AND s.table_name IN ('care_plans','care_tasks','care_records')
          AND s.non_unique = 0
          AND s.index_name IN ('uniq_plan_no','uniq_task_idem','uniq_record_no')
          AND c.extra LIKE '%GENERATED%') AS gen_in_keys,
       0 AS expected_gen_in_keys;
