# 养老康养 SaaS · 项目规则

多租户养老机构 SaaS：租户 = 签约边界，组织 = 运营层级，长者档案与照护执行是主线。
技术栈：Java 17 + Spring Boot 4.2 / MySQL 8.0.19 / Flyway / Vue 3 + Vite / uni-app。
当前批次：L0 + L1a + L1b + L1c + L1d + 平台平面，49 张业务表已落地（`V1__l0_core.sql` 31 表、`V2__l1a_profile.sql` 8 表、`V3__l1b_care.sql` 4 表、`V7__l1e_occupancy_snapshot.sql` 1 表、`V9__core_cache_epochs.sql` 1 表、`V12__l2_fee.sql` 2 表、`V15__l2_payments.sql` 1 表、`V16__audit_read_day.sql` 1 表；`flyway_schema_history` 不计）；L1c 加权限分层与移动端执行侧、L1d 加院区数据范围（v2.6 任务侧 + v2.7 档案读路径）、v2.8 加平台平面（平台独立登录 + 租户启停）、v2.9 加开通租户（一次事务建租户 + 顶层组织 + 管理员角色权限点 + 管理员账号）、v3.0 加套餐权益（`EntitlementService` + 拦截器第二道 40301 + 开通即开订阅）、v3.1 加权益运营化（换档续约 `PUT /subscription` + `tenant_feature_overrides` 进判定，权益 = 套餐 ∪ 授予 − 收敛）、v3.2 加权益缓存（按 tenant 缓存整份快照，TTL 60s + 与订阅窗口对齐 + 写入「立即 + afterCommit」双失效）、v3.3 加到期清扫与审计日志（`SubscriptionSweeper` 事务内 ACTIVE→GRACE→EXPIRED 并同步 `tenants.status`/`expire_at`，定时 Job + 手动幂等触发；`GET /platform/audit-logs` 固定 `tenant_id=0` + `/platform/audit` 页）、v3.4 加 token 吊销与续期（`V4__l1e_token_version.sql` 只加列 → `tenants`/`users`/`platform_subjects.token_version`，`TokenVersionService` 逐请求比对 + 缓存 60s；`POST /auth/refresh` 与 `/platform/auth/refresh`；前端 401 自动续一次再重放）、v3.5 加床位与报表的院区范围（`CampusResolver` + `BedService` 重写 + `GET /reports/campus-overview`，`ORG_ADMIN` 改 `ALL`、新增 `CAMPUS_ADMIN`/`campus2`）、v3.6 加入住写路径范围与报表区间/导出（`AdmissionService` 补 `ensureElderInScope` + 目标床位 `ensureBedInScope` → 跨院区转床默认禁止；`GET /reports/campus-overview?from=&to=` 只给任务与入住/退院加区间、床位与在住仍是当前快照；新增 `GET .../campus-overview/export` 复用同一份聚合输出 CSV）、v3.7 加自定义数据范围明细（`data_scope_details` 从「有表有解析、没入口没数据」变成可配可验：**CUSTOM 范围＝明细本身、不并入账号绑定组织、明细为空＝空范围（只剩公共池）**，新增 `GET/PUT /api/v1/roles/{id}/scope` + 角色页「数据范围」对话框 + `seed_l1f_scope_detail.sql` 的 `FLOAT_NURSE`/`nurse2`）、v3.8 加档案归属列（`V5__l1d_elder_org.sql` 给 `elderly_profiles` 加 `org_id` + 索引 + 按床位院区回填，表数仍 43；口径改为「**`org_id` 优先、床位推导兜底、都空即公共池**」，入住/转床让归属跟随床位、**退院保留归属**，建档/编辑可指定院区（`0` = 显式公共池），在住档案改冲突院区 400；顺手补了档案 `update`/`delete` 漏掉的 `ensureInScope`）、v3.9 加报表趋势（新增 `GET /api/v1/reports/campus-trend?from&to&groupBy&orgId`：`DAY`/`WEEK` 分桶、桶数上限 120、可钉院区；**在住曲线由入住/退院流水反推**并与当前快照对账（`residentDrift`），桶内 0 任务完成率记 `null`；前端 `/reports` 加趋势区），v4.0 加账号「组织语境」绑定（`PUT /users/{id}/roles` 的 `orgId` 补四道校验——非负 / 组织存在且未删 / `status=1` / 类型只 `ORG`|`CAMPUS`，越界经 `CampusResolver.allowsOrg` 403；新增 `GET /api/v1/users/org-candidates`，与角色「数据范围」共用 `RoleService.orgCandidates` 一份目录 SQL 且**目录不过滤范围**；`User.orgBindings` 一条 join 批量填；语义仍是「按 org 覆盖」，一次 PUT 只动当前语境）、v4.1 加跨语境一键改绑（新增 `POST /api/v1/users/{id}/roles/move`：一个事务里「删源语境 + 并入目标语境」，目标语境**取并集不覆盖**；校验不对称——目标走 v4.0 四道 + 403、源只校验「在库存在 + 在自己范围内」（源语境可能已停用或为历史脏数据），任一端 `org 0`、源＝目标、源无角色一律 400；前端账号页弹窗加「改绑」块，冒烟并入 `account-org-smoke`（v4.1 时 63 条））、v4.2 加授权来源与生效期（`V6__l1d_grant_period.sql` 给 `user_roles` 加 `effective_from`/`effective_to`（左闭右开、可空，存量全 NULL 故判定结果不变）；来源沿用 `grant_source` 并新增 `PROVISION`（平台开通租户自动建的初始管理员），授予时间取 `created_at`；生效期接管三处判定——`AuthService.permsOf` 加时间窗、`DataScopeService.resolve` 改「查全行 + Java 内过滤」（**不许把时间窗写进 `where`**，否则「全部过期」会退化成整租户可见）、派单执行人目录同加时间窗；`PUT /users/{id}/roles` 带可选 `effectiveFrom`/`effectiveTo`，`moveRoles` 保留原期与来源；新增 `GET /users/{id}/role-grants` 明细接口；前端账号弹窗加「授权明细」块；冒烟 `account-org-smoke` 82 条、全链 628 条）、v4.3 加授权生效期在弹窗内可编辑（`/users` 弹窗插 `.ky-period-box`：两个 `生效期开始（含）`/`生效期结束（不含）` 输入 + `清空生效期（改成立即生效 · 长期有效）`，预填取当前语境第一条授权，保存走 `PUT /users/{id}/roles` 带两期（空串送 `null`）；前端只拦「开始晚于结束 / 两端完全相同」，格式细节交后端 400；同时后端新增 `AccountService.normalizedPeriod(raw, field)` 让 `PUT /{id}/roles` 回显统一 `yyyy-MM-dd HH:mm:ss`，不再原样回 ISO 串；冒烟 `account-org-smoke` 86 条、全链 632 条）、v4.4 加候选目录按范围过滤与死语境可清可搬（`AccountService.orgCandidates(Long userId)` 逐项 `allowsOrg` 过滤 + 可选 `userId` 并孤儿语境（`state`/`bound`/`orphan`）、`orgState`、`requireClearableOrg`/`requireMovableSource` 取代 `requireExistingOrg`、`roleGrants`/`fillOrgBindings` 的 join 保留已删组织；`GET /users/org-candidates` 加可选 `userId`；前端 `UsersView.vue` 加 `orgStateText`/`orgLabelWithState`/`activeCandidates`/`deadOrgCount` + 死语境提示行；冒烟 `account-org-smoke` 99 条、全链 645 条）、v4.5 加趋势按院区并列与趋势 CSV 导出（`ReportService` 抽 `aggregateTrend`（合计与各院区共用同一段 SQL）、`campusTrend` 输出 `campuses[]`（上限 12，超了 `range.seriesTruncated=true`）、新增 `GET /reports/campus-trend/export` 竖表 CSV（一行 = 一个桶 × 一个范围）；前端报表页加「导出趋势 CSV」与按院区并列块；冒烟 `report-trend-smoke` 64 条、全链 667 条）、v4.6 加在住按日快照留档（`V7__l1e_occupancy_snapshot.sql` 建 `occupancy_snapshots`（**表数 43→44**，唯一键 `tenant_id+campus_id+snapshot_date`、索引 `idx_occupancy_date`）：`OccupancySnapshotService` 记今天（`source=SNAPSHOT`）与回填历史（`source=BACKFILL`，只补今天之前、`bed_*` 一律 0），upsert 逐列保护「**回填永不覆盖实测**」；`OccupancySnapshotJob` 每天 23:55 自动记（cron 可配、可关）；新增 `POST /reports/occupancy-snapshot` 与 `/occupancy-snapshot/backfill` 两个写端点（`data.bed.manage` + 审计）；趋势每桶带 `residentSource` 四档（`SNAPSHOT`/`BACKFILL`/`MIXED`/`DERIVED`），`totals` 加 `residentSource` + `snapshotBuckets`；前端报表页加「记录今日在住」「回填区间在住」与「在住来源」列；冒烟 `report-trend-smoke` 93 条、全链 696 条），v4.7 加平台审计死语境视图（`@Audit` 加 `resourceIdArg`（按**参数位置**取实参、只认 `Number`），`AuditAspect` 多写 `resource_id`；`GET /platform/audit-logs` 加 `targetDead` 与每行 `target`，新增 `/platform/audit-logs/dead-summary`（`{deadRows,deadTargetCount,targetsTruncated,limit,targets[],scannedAt}`，**不写审计**）；状态五档 `DELETED/DISABLED/EXPIRED/NORMAL/MISSING` 判**当前**状态、不把「`expire_at` 已过仍 status=1」算失效；顺手把路径不存在的 `GET /api/v1/audit-logs` 从 500 修成 404 + `40400`；前端审计页加勾选框「只看对象已失效的机构（已停用 / 已过期 / 已删除 / 已不存在）」+ 死语境汇总行 + 「对象」列；冒烟 `platform-smoke` 129 条、全链 712 条）、v4.8 加平台审计导出 CSV（筛选条件抽共用 `Cond`/`auditCond`，新增 `GET /platform/audit-logs/export`：12 列、上限 2000 行、UTF-8 BOM、4 条 `#` 尾注，**导出本身写审计** `platform.audit.export`，前端审计页「导出 CSV」；冒烟 `platform-smoke` 146 条、全链 729 条），v4.9 加档案批量导出与批量置回公共池（列表条件抽成 `ElderService.elderCond` 与导出共用，新增 `GET /api/v1/elders/export`（12 列、上限 2000 行、UTF-8 BOM、4 条 `#` 尾注、**不含身份证与手机号**、权限收紧到 `data.elder.manage`、审计 `elder.export`）与 `POST /api/v1/elders/bulk-public-pool`（上限 200 条、先全量校验再写、在住 400 复用 `MSG_STAY_LOCKED`、已在公共池计 `skipped`、审计 `elder.bulk.public-pool`），前端档案页加 12 列表缓冲多选列 + 「导出 CSV」「置回公共池（N 条）」两个按钮；冒烟 `l1a-smoke` 71 条、全链 749 条，v2.8–v4.5 的迭代一律不改表或只加列、**v4.7 / v4.8 / v4.9 也不改表**，**v4.6 是这批里唯一新建表的一版**。
方案正文：`../docs/养老康养SaaS全栈技术方案.md`（v7.17）。

## 目录

```
db/migration/    Flyway 脚本（V1 L0 31 表、V2 L1a 8 表、V3 L1b 4 表、V4 token_version 三列、V5 elderly_profiles.org_id 一列 + 索引 + 回填，表数仍 44、V6 user_roles 两列生效期、V7 occupancy_snapshots 新表一处，表数 43→44）
db/selfcheck/    §3.5 自检，任一违规行即失败
db/seed/         seed_l0 / seed_dev_auth（开发账号）/ seed_core_perms / seed_l1a_perms / seed_l1b_perms / seed_l1c_care_staff（权限点与护理员角色）/ seed_l1d_org_scope（二院区与账号绑院区）/ seed_l1e_campus_admin（v3.5：ORG_ADMIN→ALL + CAMPUS_ADMIN + campus2）/ seed_l1f_scope_detail（v3.7：FLOAT_NURSE 自定义范围 + nurse2）/ seed_l0_platform（平台运营账号与主体授权）/ seed_l0_plans（功能目录 + 两档套餐 + 存量租户订阅兜底）
db/tools/        gen_from_doc.ps1，文档 → SQL，可复现
deploy/          docker-compose（mysql 8.0.19 + redis 7.2）
scripts/         dev-up / dev-down / verify / build / auth-smoke / account-smoke / account-org-smoke / l1a-smoke / l1b-smoke / l1c-smoke / l1d-scope-smoke / l1d-elder-scope-smoke / l1d-elder-org-smoke / report-scope-smoke / report-trend-smoke / admission-scope-smoke / scope-detail-smoke / all-smoke / platform-smoke / bills-smoke / audit-dropped-smoke / brand-smoke / multi-instance-smoke
server/          kk-core（内核，含 scope 包与平台/租户双通道鉴权）+ kk-start（启动器）
frontend-web/    Vue3 + Vite + TS + Pinia + Element Plus（含 /m 护理员移动端与 /platform 平台运营台）
docs/            00-context.md、contracts/、version-matrix.md、agents/prompts/
```

## 命令

```bash
pwsh scripts/dev-up.ps1      # 起库（等 healthy）+ V1–V8 + 十一个 seed；不跑自检
pwsh scripts/verify.ps1      # 自检（R1-R6 违规行 + R0/R7/R8/R9 断言）+ 后端构建 + 前端 typecheck/build（默认连库 kangyang_poc，与 application.yml 一致；容器里另有一份 V12 之前的副本库 kangyang，连错必 R0 假红）
pwsh scripts/auth-smoke.ps1  # 应用起着时：鉴权 11 条
pwsh scripts/account-smoke.ps1 # 应用起着时：账号/角色 23 条
pwsh scripts/account-org-smoke.ps1 # 应用起着时：账号组织语境绑定 + 跨语境改绑 + 授权来源与生效期 + 语境状态与孤儿清空/搬移 117 条（既有 99 条 + C68–C80 单条改期与审计 14（含 C71b「只给结束」的合并反例）+ C81–C84 回填与幂等 4：造两个临时租户验「同秒+最早+ORG_ADMIN 变 PROVISION、另三种反例不动、再跑一遍不变」）
pwsh scripts/l1a-smoke.ps1   # 应用起着时：档案/床位/评估/同意/授权 + v4.9 批量导出与批量置公共池 71 条（51 + 导出 10 + 批量 9 + 收尾 1）
pwsh scripts/l1b-smoke.ps1   # 应用起着时：计划/任务/记录/附件 42 条
pwsh scripts/l1c-smoke.ps1   # 应用起着时：权限分层/抢单池/接单/执行 31 条
pwsh scripts/l1d-scope-smoke.ps1 # 应用起着时：任务侧院区数据范围 24 条
pwsh scripts/l1d-elder-scope-smoke.ps1 # 应用起着时：档案读路径院区范围 30 条
pwsh scripts/report-scope-smoke.ps1 # 应用起着时：床位/报表院区范围 + 报表区间与 CSV 导出 57 条（跨院区 403、ALL 全量、非法日期 400、导出头部/BOM/行数结构、报表与列表对账）
pwsh scripts/admission-scope-smoke.ps1 # 应用起着时：入住写路径院区范围 35 条（跨院区暂离/退院/转床 403 且数据未动、本院区转床再复原、公共池老人入住本院区；会真实转床两次，流水只增不删）
pwsh scripts/scope-detail-smoke.ps1 # 应用起着时：自定义数据范围明细 47 条（范围读写/候选目录/403/401/404、三条任务可见性对照、改明细实时收窄、五类 400、PATCH 改类型清明细、SQL 造「CUSTOM+空明细」不回退成全量、收尾复原 [1,4]；会真实建/删三条任务，软删行保留）
pwsh scripts/report-trend-smoke.ps1 # 应用起着时：报表趋势 + v4.5 按院区并列与趋势 CSV + v4.6 在住快照 93 条（参数 7、按日 8、按周 3、与总览对齐 3、钉院区 6、造数进桶 9、v4.5 并列/CSV 22、v4.6 快照 29；会建一条派给 staff1 的任务、完成后软删，并清掉今天/昨天的快照行再复原）
pwsh scripts/l1d-elder-org-smoke.ps1 # 应用起着时：档案归属 org_id 40 条（迁移一致性 4、建档归属 11、入住跟随与退院保留 6、改归属校验 4、org_id 优先于床位 2、收尾；会真实入住/退院各 2 次并直改库验证列优先，推高累计计数）
# scripts\_smoke-common.ps1    # 冒烟脚本公用：Show-GroupFails（失败组回显 FAIL 行 + 日志路径），被 all-smoke 点源；单测见 work\tmp\test_smoke_common.ps1
pwsh scripts/all-smoke.ps1   # 十七组按序串联 1349 条，逐组日志 work\tmp\chain_v53_<组>.log（注意是项目根 work\tmp），末行 GROUPS=17 TOTAL_BY_SUMMARY=1349 FAIL_GROUPS=0；失败组会在末行后回显 FAIL 行与日志路径（v5.85）
pwsh scripts/platform-smoke.ps1 # 应用起着时：平台登录/通道互斥/租户启停/开通租户/套餐权益/换档续约/权益覆盖/权益缓存/到期清扫/审计日志/token 吊销与续期 + v4.7 审计对象 id 与死语境视图 + v4.8 审计导出 CSV + v5.1 换档预演 + v5.4 缓存观测 + v5.5 登录限流 + v5.6 登录锁定台账 + v5.7–v5.14 锁定事件审计/跨实例汇总/筛选/CSV 导出/按实例拆包/明细分页，共 207 条（v5.60 由 284 条按 `docs/contracts/platform.yaml` 与真机探测重建：原脚本曾被一次 `Set-Content -NoNewline` 写行数组压成单行注释、无备份可还原。会临时停用 T2、临时开通 SMK_XXXX(PRO)/SMK_BXXXX(BASIC)/SMK_SWP(PRO)，其中若干条绕过接口直改库验证缓存命中与过期清扫，并 SQL 清理 8 张表，放最后跑）
pwsh scripts/bills-smoke.ps1 # 应用起着时：L2 月度账单、收款与收款流水 234 条（v5.84 加 9 条按院区合计：公共池一桶／各桶金额相加=已收、笔数相加=有效笔数／没有孤儿桶／桶名与明细一致／orgId 过滤后为空／导出「按院区合计」块且排在明细表头之前；v5.83 加 32 条收款流水：三种 kind 都列／已收与汇总同一判据／byMethod 金额与笔数相加自洽／冲回单为负且配对／按时间倒序／公共池标注／孤儿 0／orgId 过滤 0 条／未来月全 0／越界 400／403／401／导出 BOM+文件名+X-Report-Rows=list 条数／13 列／无千分位／导出不改账；v5.82 加 21 条汇总导出：BOM／文件名／X-Report-Rows=1+分组行／合计行与 API 一致／每行自洽（应收−已收=未收）／按院区应收之和=合计／护理档已收之和=合计／无千分位／孤儿行张数／导出不改账单／400／403／401；v5.81 加 12 条汇总三数：应收−已收=未收自洽／byOrg 与 byCareLevel 各自已收相加=顶层／statusNote 三数口径／收 2000 后 +2000／冲回后回基线；v5.80 加 37 条收款：401／金额 0 与负数 400／非法方式 400／现金可多笔／超额 400 带四数／收满转 SETTLED 且 issuedAt 不变／同号同额 200 repeat=true／同号不同额 400／SETTLED 再收 400／冲回记负数单／冲回单再冲 400／有收款时冲正账单 400／冲完再冲账 200／DRAFT 与 CANCELLED 400／t1staff 403／收尾清 payments；v5.79 加 11 条出账：401／DRAFT 出账 200 repeat=false／ISSUED 且 issuedAt 有值／不改金额／二出 repeat=true 同 id／二出不改写 issuedAt／GET 持久化／账单不存在 404／跨老人 404／CANCELLED 400／t1staff 403；（出账/同月幂等/护理等级快照/范围 403/非法账期/明细求和/跨实例幂等——38081 不在线时该条自动跳过；v5.61 加 34 条汇总用例：缺省账期/账期起止/两组自洽等于顶层合计/六档固定顺序/公共池最后/未来月 200 且合计 0/连续两次不变/孤儿账单单独计数不进合计；v5.66 加 20 条冲正（负数单 + CANCELLED + 二次冲正 400 + 差额断言）；v5.69 加「RB- 未软删 0 张」；v5.70 加 13 条重出（冲正后新建 -C{version} 正单、幂等只认有效正单））
pwsh scripts/brand-smoke.ps1 # 应用起着时：白标换肤纵切 54 条（8 组 B0–B53：匿名 bootstrap 防枚举四态同构 / 缺参与非法编码同 40001 / 限流 42900 与 Retry-After / 租户侧 GET /brand（含伪造租户参数）/ 平台 GET+PUT+preview / 对比度不达标回退 / 跨租户负向与通道隔离 / 直改库等价 / finally 还原）。B7 打 80 次 burst 会把固定 60s 限流窗口打满，脚本自带 62s 等待，别删；`Sql` 必须用 `docker.exe exec -e 'MYSQL_PWD=root' … -D <库> -e "<sql>"` 直传，`$q | cmd /c docker exec -i` 在本仓库拿不到 stdin（返回把参数对象 ToString 的字符串）
pwsh scripts/dev-down.ps1    # 停容器，保留 volume
cd frontend-web && npm run dev    # 前端 5173，/api 代理到 38080
```

## 硬规则

> 规则排列约定：本文件规则按**编号递增**排列（1 → 92），新增规则在下一条编号末尾追加；编号只做引用
> （如「`AGENTS.md` 规则 92」），不保证行号连续。历史上 70–89 段曾按「新在上」倒序插入，v5.63 已统一为递增。

1. **契约先行**：先 OpenAPI / Flyway / `module-manifest.yml`，再写实现。禁止先聊实现后补契约。
2. **表结构只加新版本**：`V1__l0_core.sql`、`V2__l1a_profile.sql`、`V3__l1b_care.sql`、`V4__l1e_token_version.sql`、`V5__l1d_elder_org.sql`、`V6__l1d_grant_period.sql`、`V7__l1e_occupancy_snapshot.sql` 已执行，不得修改；改动一律新增 `V8__xxx.sql`。新增迁移若只加列/加索引（没有 `create table`），`dev-up.ps1` 的「已建表就跳过」判定不会生效，必须自己写成幂等（`information_schema` 守卫 + `PREPARE`），并在 CI 里连跑两遍验证。
3. **不手改库**：任何 DDL/DML 都落脚本；客户端手改会导致另一台机器和 CI 对不上。
4. **闸门**（缺一不算完成）：`mvnw -q verify` / `flyway validate` / `selfcheck` 零违规 / 前端 `typecheck + build` / 权限·金额·迁移三类改动人工读 diff / 应用起后跑对应冒烟（动过内核或权限则 auth+account+account-org+l1a+l1b+l1c+l1d-scope+l1d-elder-scope+report-scope+report-trend+admission-scope+l1d-elder-org+scope-detail+platform+bills+audit-dropped+brand 全跑，共 1308 条；十七组串联用 `all-smoke.ps1`）。`admission-scope-smoke` 会真实转床两次并在公共池档案上入住/退院一次后删档案，`l1d-elder-org-smoke` 会真实入住/退院各 2 次并直改库验证「列优先于床位」，两者流水只增不删、重跑会推高累计入住/退院；`scope-detail-smoke` 会建三条任务（含一条 `org_id` 置 NULL）并软删、把 `FLOAT_NURSE` 明细改两轮后复原为 `[1,4]`，跑完按实测值更新文档口径；`account-org-smoke` 会建 2 个临时角色 + 2 个临时账号并用 SQL 造 `FLOOR` 节点与 `status=0` 组织，收尾全清（`user_roles` 残留复核 0），**不推高床位/任务/出入院基线**，可反复重跑。第 16 组 `audit-dropped-smoke.ps1`（v5.71/v5.75/v5.76/v5.77，29 条，会把 `audit_logs` 临时改名再改回，跑的时候不要有别的进程同时清审计）、第 17 组 `brand-smoke.ps1`（v5.62，54 条）。
5. **红线**（必须人工确认后手改）：§5.2 裁决顺序、计费与长护险公式、租户过滤与字段授权、数据范围解析规则、已发布 Flyway、`git commit`/`push`、删数据或重建库。
6. **双机同步**：代码只走 git remote，不拷工作区；`.env.local` 不入库，凭证各机自配。
7. **待确认项不写死**：§9 的 Q3（数据权限粒度）、Q5（费用与上报口径）没答案前，不要给 `fee_bills`/`ltc_*` 加列、不要启用字段级授权链路。
8. **权限点必须显式**：`@RequiresPerm` 要么 `value`、要么 `anyOf`，两者都不写等于配置错误（拦截器直接拒绝）；数据范围收窄写在 service 层，不要指望客户端传参。数据范围的裁决顺序固定为「先权限 → 再院区 → 再归属」，改顺序视同改权限模型。判定一律按组织 id 精确比对（`DataScope.allows(orgId)`），**禁止用 `organizations.path` 前缀判定范围**（绑机构根的账号会放行其下所有子院区）；数据挂在楼层/房间节点时，在业务侧向上归到最近 `ORG`/`CAMPUS`。长者档案的归属**就是 `elderly_profiles.org_id` 这一列**（v3.8，`V5` 加列）：列优先、列空才按 `current_bed_id` 兜底、都空即租户公共池，判定只走 `ElderService#orgIdOf`，不许在别处另写一套推导（旧规则「档案不加 `org_id`、只认 `current_bed_id`」已废止）。
9. **平台/租户双通道**：平台身份只认 `users(tenant_id=0, user_type='PLATFORM')` + `platform_subjects`，**禁止用 `user_roles.org_id=0` 判平台身份**（那是租户内全局语境，会让「谁都可能是平台」）。`/api/v1/platform/**` 只接平台 token、其余接口只接租户 token，越界一律 403，由 `JwtAuthInterceptor` 按路径前缀统一判，不要靠各接口自行加注解。平台接口不加 `@RequiresPerm`。改租户启停必须同时确认租户侧登录会读 `tenants.status`/`expire_at`——只做停用是假停用；v3.4 起还要走 token 版本链（`status=0|2` bump、任何方向都 invalidate，见规则 14），否则已登录的人照常翻页。读 `tenants.status` 一律在 SQL 里 `cast(status as signed)`，tinyint(1) 直读会变 `Boolean`。
10. **开通租户（v2.9 / v3.0）**：`POST /api/v1/platform/tenants` 必须在一个事务里落七件事——`tenants` 行 → 顶层 `organizations`（`path` 先占位 `/` 再回写 `/{orgId}/`，`AUTO_INCREMENT` 值插入后才可见）→ `roles.ORG_ADMIN` → 7 个管理面权限点（**按 `code` 授权，数量不为 7 就整体失败**，不许开权限缺失的半成品）→ 管理员 `users` → `user_roles(org_id=0)` → **`tenant_subscriptions`（v3.0：`planCode` 默认 `PRO`、非法 400，`status=ACTIVE`、`start_at=now`、`end_at=expire_at`、`auto_renew=1`）**。初始密码只在响应里返回一次明文，库里只存 BCrypt；`code` 开通后不可改（它是登录凭据的一部分）。
11. **套餐权益（v3.0 / v3.1）**：`JwtAuthInterceptor#preHandle` 的裁决顺序固定为「**先 `@RequiresPerm`（40300）→ 再 `EntitlementService.allows`（40301）**」，反了会把手误报成没人买；平台通道跳过权益判定。功能码目前与权限点 `code` 同名（POC 1:1）。权益 = **套餐功能（`plan_features`）∪ 授予项（`tenant_feature_overrides.enabled=1`）− 收敛项（`enabled=0`）**，覆盖行要求未软删、`expire_at` 未过，先加后减；唯一键 `uniq_override_active(tenant_id, active_feature_code)` 保证同一功能只有一条活跃覆盖，重复提交必须原地 update。`featuresOf` 是拦截器与 `GET /entitlements` 的唯一口径，**禁止前端/第二个服务各算一套**。**开权益校验必须与存量租户补订阅同批交付**：没有有效订阅的租户取到空集，所有带功能码的接口一起 40301，老冒烟会「整体突然全红」而非逐条报错。**缓存（v3.2）三条必须同时成立**：按 tenant 缓存整份快照（不许只缓 features，否则 `planCode` 与 `features` 会互相矛盾）、条目到期 = min(now + TTL, 订阅 `end_at`/`grace_until`)、写订阅/覆盖后「先 `invalidate` 再注册 `afterCommit` 再清一次」——只做一半会出现「`POST /overrides` 返回旧集合」或「并发读者把旧值永久缓存」。单实例同进程失效即够，多实例要广播变更事件（缺口）。**「仍在有效期」（v3.3）按状态分开**：GRACE 看 `grace_until`（为空退 `end_at`），ACTIVE 才用 `end_at` 卡；缓存条目的 `windowEnd` 也必须按同口径取，否则条目每次落在 `<=now` 的点、缓存永不命中（表面上「加了缓存还是每请求查库」）。
12. **换套餐/续约（v3.1）**：`PUT /api/v1/platform/tenants/{id}/subscription` 只做**原地改**（`update tenant_subscriptions set plan_id=?, end_at=coalesce(?, end_at)`），**禁止「先置旧行 EXPIRED 再写新行」**——`uniq_sub_active` 会在同一事务里造出「一条有效订阅都没有」的窗口。`extendTo` 必须晚于当前 `end_at`，且**必须同时更新 `tenants.expire_at`**（租户侧登录读的是它，只延订阅会出现「续了约但登录仍报已到期」）。缩期不做反向操作，提前结束服务用 `PATCH status=2`。要换档历史另开 `subscription_change_log`，不靠多行订阅凑。
13. **到期清扫（v3.3）**：状态推进只走 `SubscriptionSweeper#sweep`（定时 Job 与 `POST /platform/maintenance/sweep-subscriptions` 共用），**禁止在别的服务里各写一套「改 status」逻辑**。三条约束：① 转 EXPIRED 时 `update tenants set status=2 ... where id=? and status=1`——**只动原本正常的行**，运营手动停用的 0 不许被覆盖；② 转 GRACE 必须同时把 `tenants.expire_at` 顺延到 `grace_until`（不作这一步，宽限期内一重登就撞「服务已到期」，宽限期等于没做），转 EXPIRED 时落回 `coalesce(end_at, grace_until, now)`；③ 权益缓存按 `Report.tenantIds` 逐个 `invalidateAfterCommit`，**不许在事务内清**（并发读者会把未提交旧值缓存住）。清扫必须幂等：没有可迁移的订阅返回 `changed=false` 而不是报错。审计查询一律 `where tenant_id=0`（平台通道），不许把租户业务动作混进平台审计页。
14. **token 吊销与续期（v3.4）**：JWT 无状态，吊销靠**库里的版本号**，禁止用内存黑名单（重启即复活、多实例不共享）。签名 claims 带 `tv`（`tenants.token_version`）/ `uv`（`users.token_version`），`TokenVersionService` 逐请求比对、条目 TTL 60 秒（`kangyang.auth.version-cache.ttl-seconds`），**版本 +1 之后必须同时 `invalidate`（立即）并在事务提交后 `afterCommit` 再清一次**——和权益缓存同一条纪律。拦截器顺序固定「验签 → 通道互斥 → **版本校验 401** → `X-Tenant-Id` → `@RequiresPerm` 403 → 权益 40301」，版本校验必须在权限点之前（否则被停用的人会看到误导性的「缺少权限点」）。**吊销只加不减**：停用/过期/禁用/删号一律 +1；**恢复(status=1)/启用(status=1) 只清缓存不 +1**（恢复是让原会话继续，要强踢走手动 revoke）。平台 token 不带版本戳，改判「`users.status=1` + 存在有效期内 ACTIVE 的 `platform_subjects`」，所以撤销主体改库即可在 60 秒内生效。续期 `POST /api/v1/auth/refresh` 与 `/api/v1/platform/auth/refresh` 只做「当前有效 token 换新 token + 权限点重查」，**不建 refresh 表、不做过期容忍**——被吊销的 token 来续期也必须 401，否则吊销被窗口期打穿。新增任何「让主体立即失效」的动作，必须在这条链上（bump 或 invalidate），不许各自写 token 处理。
15. **床位与报表范围（v3.5）**：床位**不再**按「有 `data.bed.manage` 就全量」豁免——全量只来自 `roles.data_scope_type='ALL'`（`ORG_ADMIN` 已在 seed 里显式写 `ALL`，别改回默认值）。所有「这床位/这档案/这任务属于哪个院区」的判定一律走 `CampusResolver`（沿 `organizations.path` 取最近 `ORG`/`CAMPUS`，`order by length(o2.path) desc limit 1`），再按 **org id 精确比对**，禁止 `path` 前缀放行。`DataScope.allows(null)` 恒为 true（公共池语义），所以「归不到院区」必须先判 `campus == null` 再 403，**别让挂件异常的组织树默默全放行**。报表聚合必须先在子查询里把 `campus_of_bed` 算出来再 `group by`（一床挂多个上级组织，直接 `join organizations` 会重复计数）；公共池任务用 `totals.taskUnassigned` 单独报出，保证「院区行之和 + 公共池 = 总数」。报表复用 `data.bed.manage`，**不新增功能码**（新增会连带改套餐 8→9 项与多处文档）。口径变更要同批改冒烟断言：`ORG_ADMIN=ALL` 之后 `l1d-scope-smoke` 的「派单目录不含 staff2」已改判为「ALL 含两个院区」，别把它当回归。

16. **入住写路径范围 + 报表区间与导出（v3.6）**：入住四条动作（`admit`/`transfer`/`leave`/`discharge`）**必须**做双向范围判定——老人按 `current_bed_id → campusOfBed` 归院区（`tenantWide` 放行、`campus == null` 即公共池放行、否则 403「该长者档案属于其他院区，不在你的数据范围」），目标床位一律 `BedService.ensureBedInScope`（跨院区 403「该床位属于其他院区」）→ **跨院区转床默认禁止**。**入住写路径禁止沿用档案读路径「有 `data.elder.manage` 就豁免」的口径**：那等于给了档案权限就能跨院区搬人；这里只认 scope。校验顺序固定「存在 404 → 老人范围 403 → 业务前置 → 目标床位范围 403 → 床位空闲 400」，先判归属再判业务，别用业务错误码掩盖范围问题。报表时间区间只作用于**能按时间算**的字段（任务 `created_at`、入住/退院 `operated_at`，ADMISSION 归 `to_bed_id`、DISCHARGE 归 `from_bed_id`，TRANSFER/LEAVE 不计）；床位四态与在住在没有历史表，**只能是当前快照**，响应必须带 `range.scope` 说清，不许假装成历史。`to` 当天含要用 `to+1 天 atStartOfDay` 做上界，**禁止 `date(col)` 包列**（索引会废）。CSV 导出必须复用 `campusOverview` 的同一份聚合（`campusOverviewCsv` 只做序列化），禁止另写一套 SQL；输出带 UTF-8 BOM、固定 15 列表头、院区行 + 合计行 + `# ` 注释行，并写 `report.campus.export` 审计。时间条件函数要收「列名」参数（`timeCond("t.created_at", from, to)`），**禁止绑死查询别名**（一换别名就 500 `Unknown column`）。

17. **自定义数据范围（v3.7）**：`data_scope_details` 是**纯角色级配置**（`role_id/org_id`，**无 `tenant_id`、无 `deleted_at`**），只能覆盖式写（先 `delete` 再逐条 `insert`），不许在上面加租户列或软删列来「修一修」。口径三条不许改：① **`CUSTOM` 的可见集就是明细本身**，禁止再把 `user_roles.org_id`（账号绑定组织）并进去——并进去等于明细只能放大不能收窄，「绑一院区的机动护理员」会永远看得见一院区；② **`CUSTOM` 明细为空＝空范围**（只剩 `org_id IS NULL` 的租户公共池），禁止退化成租户级——「配了 CUSTOM 忘选组织」必须是「什么都看不到」，不是「全都看得见」；③ 明细只允许落 `ORG`/`CAMPUS` 节点，楼层/房间在范围比对里按 id 精确匹配、永远对不上院区，所以要在写入口就 400 挡掉。空范围落到 SQL 必须显式 `org_id IS NULL`，**禁止把空集合传给 `in()`**（拼装结果随实现漂移，实测会表现为公共池不可见或过滤整体失效）。`PATCH /roles/{id}` 改类型必须联动：离开 `CUSTOM` 清明细（否则改回来静默复活旧组织），改成 `CUSTOM` 而明细为空直接 400。范围**每请求重算、不做缓存**；若将来加缓存，必须和权限点/权益一样配「bump + afterCommit 双失效」，否则「改完范围要等下次登录」会变成新的信息侧信道。新增 CUSTOM 角色必须同批落明细（seed 或接口），只改类型不落明细等于这个角色什么都看不到。

18. **档案归属（v3.8）**：归属真相是 `elderly_profiles.org_id`（`BIGINT`，`NULL` = 租户公共池），判定入口唯一：`ElderService#orgIdOf`（**列优先 → 床位推导兜底 → 都空即公共池**），`AdmissionService` 也调它，**禁止第二套归属判断**。写入三条：① 建档 `resolveCreateOrg`——`orgId=0` 是**显式公共池**（写 `NULL`）、`>0` 必须过 `requireOrgInScope`（不存在/停用 400、不在范围 403）并归并到 `ORG`/`CAMPUS` 节点、**不传** 时 tenantWide 账号留 `NULL`（不替你猜院区，保住「admin 建档落公共池」的既有语义），非 tenantWide 取主组织归并；② `PATCH /elders/{id}` 改归属用 `applyOrgChange`，**在住档案的目标院区 ≠ 床位院区一律 400「该档案在住，归属随床位走：请先转床或退院再改归属」**（不许出现「档案归 A、床位在 B」）；③ 入住/转床成功后 `followCampus` 把归属跟随到目标床位院区（解析不到就保持原值，**不许抹成公共池**），**退院保留 `org_id`**（人离院但档案归原院区，能查历史与报表）——这条是对「无床位＝公共池」旧语义的有意变更。范围 SQL 牢记 JSqlParser 5.0 的限制：床位判定先用 `JdbcTemplate` 算成 id 集合（`bedsInScope`，不经 JSqlParser 重写），再拼 `in (bedIds)`，条件结构只留「括号 OR 组由 AND 连接」两层，**禁止在 `CASE WHEN` 里塞带 `ORDER BY`/`LIMIT` 的标量子查询**（会 500 `ParseException: Encountered unexpected token "ORDER"`）。`update`/`delete` 这类写路径必须做 `ensureInScope`，别再漏。

19. **报表趋势（v3.9）**：`GET /api/v1/reports/campus-trend` 的 `from`/`to` **必填**（缺一个 400），`groupBy` 只认 `DAY`/`WEEK`，桶数上限 120（超了 400），`orgId` 必须走 `CampusResolver` 归并后判「不存在 400 / 超范围 403」。口径四条不许换：① 在住曲线**只能由 `ADMISSION − DISCHARGE` 流水反推**（`residentStart` 取区间前净额、逐桶累加 `netChange`），同时回 `residentSnapshot` 并把差额暴露成 `residentDrift`——**禁止拿当前快照回填历史**（那是编数），差额为 0 才算对账通过；② `WEEK` 固定「自 `from` 起每 7 天一个桶、末桶可不足 7 天」，**禁止改成 ISO 自然周**（历史口径会断）；③ 桶内 0 任务时 `taskDoneRate` 必须是 `null`（页面「—」），禁止用 0% 或租户均值凑，分母永远含 `SKIPPED`；④ 公共池任务（`org_id` 空/0）不进任何桶，只走 `totals.taskUnassigned`。趋势聚合走 `JdbcTemplate` 原生 SQL，按院区过滤时**子查询里必须把 `campus_id` 算出来再在外层按 `t.campus_id` 过滤**，并且**必须用非 tenantWide 账号（如 `campus2`）复跑**——tenantWide 会把范围条件拼成空串，漏列缺陷会被完美遮住（v3.9 实踩，坑 42）。报表口径不变部分（`data.bed.manage` 复用、不新增功能码）同样适用于本端点。

20. **账号组织语境（v4.0）**：`user_roles.org_id` 是「这个账号在哪个组织语境里担任这些角色」，`0` 只表示租户全局，**不许拿它当平台身份**。`PUT /api/v1/users/{id}/roles` 的 `orgId` 必须**写库前**过四道：非负（400）、组织存在且未删（400「组织不存在或已删除」）、`status=1`（400「组织已停用」；`tinyint(1)` 经 JDBC 会变 `Boolean`，判定一律走 `AccountService.statusValue`）、类型只 `ORG`/`CAMPUS`（400「角色语境只能绑机构（ORG）或院区（CAMPUS）节点」，FLOOR/ROOM 绑了永远匹配不上院区）；最后 `CampusResolver.allowsOrg` 不过 → 403「该组织不在你的数据范围」。候选目录只走 `RoleService.orgCandidates(tenantId)`（`deleted_at is null` + `status=1` + `type in (ORG,CAMPUS)` + `order by path,id`），账号页与角色「数据范围」**共用这一份，禁止两处各写一套 SQL**（这份 SQL 只出「全租户活节点」，**范围过滤在 `AccountService.orgCandidates` 做**，v4.4 起逐个 `CampusResolver.allowsOrg` 过一遍，并可选传 `userId` 把该账号已绑的孤儿语境并进来带 `state`/`bound`/`orphan`——角色页那份目录仍要全院节点，别在 `RoleService` 里加过滤）；过滤只是「省心」，**写入的四道校验 + 403 仍是安全边界**，不许因为目录过滤了就省掉写库前的校验。语义永远是**按 org 覆盖**：`delete … where user_id=? and org_id=?` 再逐条 insert（`grant_source='MANUAL'`），**一次 PUT 不许动别的语境**；`roleIds` 空数组＝清空该语境。`User.orgBindings` 由 `fillOrgBindings` 一条 `left join + group by user_id, org_id` 批量填，**禁止逐行查（N+1）**。改这块冒烟必须显式写「先清旧语境、再授新语境」——覆盖式接口不会顺手清（v4.0 实踩，坑 43）。
21. **跨语境改绑（v4.1）**：「账号换院区」只能走 `POST /api/v1/users/{id}/roles/move`，**禁止**让前端用两次 PUT 拼「清空再授权」（中间态账号哪儿都不在，第二步 400 就停在半路，且第二步是覆盖式会冲掉目标语境已有授权）。它必须 `@Transactional`，语义是「删源语境里要搬的这几行 + 并入目标语境」，目标语境**取并集、绝不覆盖**（`LinkedHashSet` 跳过已存在，不要指望唯一键报冲突兜底）。校验**不对称是设计**：`toOrgId` 走 `requireBindableOrg` 四道 + `allowsOrg` 403（它将成为账号之后的范围来源）；`fromOrgId` 只校验「`organizations` 里存在且未删」（400）+ 在自己范围内（403「源语境不在你的数据范围」，否则等于允许跨院区窥探并搬走别人的授权）——源语境允许已停用，别给它加 `status` 检查。`from == to`、任一端 `org 0`、源语境无角色 → 400。**`toOrgId = 0` 必须拒绝**：挪到 org 0 等于收回组织归属（`0 → org` 不可逆，只能手工两次 PUT 恢复），要收回就显式 PUT 清空。`roleIds` 省略/空＝搬全部；显式给出时逐个校验「在源语境」（400，提示改用 PUT）。响应带 `movedRoleIds` / `toOrgRoleIds`（改绑后目标完整集）/ `remainingFromRoles`。不 bump token（与授权一致，重新登录后生效）。前端文案改动是给盲人用户的**可读性资产**：改绑块标题 `改绑（把整个语境的角色挪到另一个机构/院区）`、按钮 `一键改绑（搬走原语境全部角色）`、toast `已改绑：X → Y，搬走 N 个角色（重新登录后生效）`，改文案要同步三份文档（方案 §4.18 / README / 00-context）。
22. **授权生效期只收紧、不放开（v4.2）**：`user_roles.effective_from`/`effective_to` 语义写死「**左闭右开**（`from` 含、`to` 不含），NULL ＝ 该端不限」，判定统一用 `DataScopeService.activeAt`（不要各写一套时间比较）。**数据范围解析绝不能把时间窗下推到 SQL 的 `where`**：`resolve` 的兼容口径是「查不到授权行 → 退化成租户级可见」，把过期行从 SQL 里滤掉就等于「全部过期 → 一行都没有 → 整租户可见」，权限被放大；正确做法是「一次查全行（带 `effective_from`/`effective_to`）+ Java 内过滤」，并且**显式区分两种空**——原行本身为空（账号从来没授权过）→ 仍退化租户级；原行非空但都不在生效期 → **空范围** `DataScope(Set.of(), Set.of(), false)`（只剩租户公共池）。`permsOf`/`orgsOfUser`/`primaryOrgOfUser`/`CareTaskService.executors` 可以直接用 SQL 时间窗（它们的空结果不放大）。`moveRoles` 搬移必须**原样带过 `grant_source` 与两列生效期**——换语境不是重新授权，否则临时授权搬到新院区会变永久。写入 `PUT /users/{id}/roles` 的 `effectiveFrom`/`effectiveTo` 必须校格式（`yyyy-MM-dd HH:mm[:ss]` 或 ISO）与先后（`from < to`），400 话术要回显可接受格式。`GET /users/{id}/role-grants` 必须**返回不在生效期的行**（`state` = `ACTIVE`/`FUTURE`/`EXPIRED`），不许把它们过滤掉——看得见才撤得掉。前端「授权明细」文案是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 / README / 00-context）。
23. **回显必须走同一份解析（v4.3）**：凡是「入参要解析 + 存库要格式化」的时间字段，**响应里不许再原样回请求串**——v4.2 的 `PUT /users/{id}/roles` 把 `effectiveFrom`/`effectiveTo` 照抄回显，于是 ISO 进 ISO 出，与明细接口的 `yyyy-MM-dd HH:mm:ss` 成两套写法，前端展示和冒烟断言各自踩坑（v4.3 实踩：`ConvertFrom-Json` 把 `2026-12-28T09:00:00` 显示成 `12/28/2026 09:00:00`，看着像后端出错）。新增/改回显字段一律复用同一个入口（现为 `AccountService.normalizedPeriod(raw, field)` ＝ `parsePeriod` + `fmtTime`），不许各写一份 `toString`/`substring`。同时：**前端校验不许比后端严**——只拦「业务上必然错」的输入（如开始晚于结束、两端完全相同），格式白名单留在后端 400，否则会出现「前端拦掉后端本来能收的值」。前端生效期块文案（`生效期（保存当前语境时写入）`、两句说明、两个 placeholder、`清空生效期（改成立即生效 · 长期有效）`）同样是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 / README / 00-context）。

24. **死语境可清可搬、不可再授（v4.4）**：组织被逻辑删除或停用后，账号上的 `user_roles` 行仍然在——`roleGrants`/`fillOrgBindings` 的 join **不许**带 `deleted_at is null`（名字要留着），判「组织是否已删」**只能看 `deleted_at` 与 `status`，不能只看表里有没有这行**：逻辑删除的行还在，`rows.isEmpty()` 会把已删组织当活组织送进 `allowsOrg`（`campusOfOrg` 对已删组织返回 null → 必 false → 误 403，v4.4 冒烟首跑 4 条红就是这个）。清空（`roleIds` 空且 `orgId>0`）走 `requireClearableOrg`：**必须确实有行**（`count(*)=0` → 400「该语境下没有任何授权行，无需清空」）、组织行不存在或 `deleted_at` 非空 → **放行**、否则仍过 `allowsOrg`（403「该语境不在你的数据范围，不能清空它的授权」）；搬移的源走 `requireMovableSource`（取代 v4.1 的「源语境必须存在」）：`from=0` 400、组织行不存在或已删 → **放行**、否则 403。**豁免只覆盖清理、不覆盖授权**：往已删/停用语境**加角色**永远 400「组织不存在或已删除」。前端必须把状态说出来——账号列表「绑定组织」列与明细行 `（已删除）/（已停用）`、明细块下方 `有 N 个语境已被删除或停用…` 提示行、语境下拉带后缀（否则死语境选不中清不掉）、而**改绑目标只列活组织**（`activeCandidates()`，孤儿只能清空或当搬走源）；这些文案是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。
25. **趋势序列必须与合计同源（v4.5）**：按院区并列（`campuses[]`）**只许**调 `ReportService.aggregateTrend(tenantId, campusCond, from, to, step, starts)`——合计与各院区共用同一段 SQL 与同一套入桶规则，冒出「Σ各院区任务 + 公共池 = 合计」「Σ各院区期末在住 = 合计期末」这条守恒断言就靠它，**禁止为院区另写一份聚合**（两份 SQL 迟早漂移，守恒断言会先红）。series 的 `totals` **不许带 `taskUnassigned`**：公共池任务（`org_id` 空/0）不进任何院区，带上前端会误读成「这院区也有公共池」。序列上限 `MAX_TREND_SERIES = 12`，超了只给前 12 条并置 `range.seriesTruncated=true`（`range.scope` 里要有对应人话），**不许悄悄截断**。趋势 CSV（`GET /reports/campus-trend/export`）必须复用同一份 `campusTrend` 结果（`campusTrendCsv` 只做序列化），**禁止导出时另算一遍**；固定 14 列表头、UTF-8 BOM、合计行在首、末尾两条 `#` 注释，文件名带 `{from}-{to}-{group}` 与钉死的 `-org{id}`。前端「导出趋势 CSV」与「按院区并列块」的文案是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。

26. **快照优先、回填永不覆盖实测（v4.6）**：每桶「期末在住」只在「该范围**每个**节点在桶末日都有留档行」时才取快照合计，缺一行就退回流水反推并标 `DERIVED`——**不许拿部分覆盖冒充全量实测**（只有二院区记了却把合计标成 `SNAPSHOT` 就是编数，冒烟专造这个场景断言退回 `DERIVED`）。`source` 语义写死：`SNAPSHOT` = 当天实测、`BACKFILL` = 流水反推补的历史；upsert **只能用 `values(source)` 逐列判定**（`if(source='SNAPSHOT' and values(source)<>'SNAPSHOT', 旧值, 新值)`），回填撞上实测行整行原样保留；**禁止「先 select 再 if 再 update」**（并发下会丢行）。回填只许补**今天之前**（`to` 不早于今天 → 400「回填只能补今天之前的日期（今天及以后留给实测）」、区间 ≤120 天），`bed_*` 对回填一律 0——床位状态没有历史，硬填就是编数。趋势 CSV 列数**不许跟着来源变**（14 列不动，来源只写页面「在住来源」列与 `residentSource` 字段）。`snapshotBuckets` 的语义是「区间内有留档行（含回填）的桶数」，不是「实测桶数」，改名要连带改契约、方案与前端文案。前端「在住来源」列把四档写成中文（实测/回填/混合/反推）而不是靠颜色，这是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。

27. **审计对象 id 与死语境判定（v4.7）**：`@Audit.resourceIdArg` 取的是**实参下标**（`AuditAspect.resourceIdOf` 只认 `Number`，否则落 null），带 `{id}` 的平台接口必须标它，否则审计行没有 `resource_id`、死语境视图永远查不到；**禁止靠参数名取**（未开编译期 `-parameters`，也不许为了它去开——改了签名本来就应该编译失败提醒）。死语境判定只认 `PlatformTenantService.DEAD_TARGET_COND` 一份 SQL：`resource_type='tenant'` + `resource_id` 非空 + 「指向 `deleted_at` 非空或 `status<>1` 的租户」或「指向已不存在的租户」；状态五档 `DELETED`/`DISABLED`/`EXPIRED`/`NORMAL`/`MISSING` 判的是**当前**状态（机构恢复后它的历史行回 `NORMAL`），**不许把「`expire_at` 已过但 status 仍 1」算失效**（集合会随日期漂移，到期该由清扫去落 status=2）。`GET /platform/audit-logs/dead-summary` **不许加 `@Audit`**：它只是翻页辅助，写进审计会把真正要追溯的动作挤出第一页；状态查询走 `loadTenantStates(ids)` 一次 `in`（禁 N+1）。路径不存在必须返 404 + `40400`「接口不存在：{resourcePath}」——`NoResourceFoundException` **不是 `ErrorResponseException` 的子类**，父类 handler 接不住，必须单独 `@ExceptionHandler`（v4.7 实踩：只接父类那次实测仍 500），否则又落回 `50000/500`。审计页「对象」列（`租户 #N 名称` + 状态中文，失效红字、旧记录 `—（旧记录未带对象）`）与死语境汇总行文案是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。

28. **审计导出与列表同源、导出必留痕（v4.8）**：`GET /api/v1/platform/audit-logs/export` **只许**走 `PlatformTenantService.auditCond`，与列表共用同一份筛选条件（`targetDead` 复用 `DEAD_TARGET_COND`，**不许存第二份 where**）——两边各拼一次迟早出现「页面 96 条、导出 120 条」。导出**必须挂 `@Audit(action="platform.audit.export", module="platform", resourceType="audit_log")`**：把审计台数据导走这件事本身要被追溯，缺了它「谁把审计数据搬走了」就查不到。`EXPORT_MAX=2000` 是硬上限：先 `count` 出 total，再 `order by id desc limit ?` 取行，超了**截断并在尾注写明「请把日期区间缩窄后分批导出」**，不许静默截断、也不许返回全量（几十万行会把库和浏览器一起拖死），暂不做分页续传。CSV 单元格必须过 `csvCell`（含逗号/双引号/换行时双引号包裹并把内部引号翻倍），**禁止直接字符串拼接**；表头固定 12 列 `ID,时间,动作,结果,操作人,对象机构ID,对象机构编码,对象机构名称,对象状态,IP,链路号,模块`，尾注固定 4 条 `#`（筛选条件 / 匹配总数与实导条数 / 对象状态五档 / v4.7 前旧记录无对象 id 的缺口），**列数与尾注条数不许跟着数据变**。「导出行数与列表 total 对账」这类断言必须现查现算，**不许写死数字**（库里审计行每次跑都在长）；冒烟里 `Invoke-WebRequest` 对 `text/csv` 的 `Content` 是**字符串**不是 `byte[]`（对它调 `UTF8.GetString` 会报 MethodException，BOM 已是首字符 U+FEFF）。前端「导出 CSV」按钮与 toast 文案（`已按当前筛选导出 CSV，最多 2000 条，文件末尾写明了筛选条件与是否截断`，勾死语框时插 `（只含对象已失效的记录）`）是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。

29. **档案导出与列表同源、批量与单条同话术（v4.9）**：`GET /api/v1/elders/export` **只许**走 `ElderService.elderCond(keyword, status)`——keyword/status/范围条件与列表共用同一份构造，导出再叠 `orderByDesc(id)` + `last("limit 2000")`；**`limit` 不许回灌到列表的 wrapper**，`count` 与取行必须用**两个独立的 wrapper 对象**（一个加了 `limit` 的 wrapper 拿去 count 会得到错误的「匹配总数」，尾注那句「匹配 N 条、实导 M 条」就成假数据）。导出权限**只给** `data.elder.manage`（列表是 `anyOf(data.elder.manage, data.care.execute)`，导出不是——列表是逐页翻、导出是一次性拿走整表，护理员执行侧不做全表导出）。导出**永不包含**身份证与手机号：敏感字段只做页面掩码，导出只出 `ID,院内编号,姓名,性别,出生日期,年龄,状态,护理等级,归属院区,当前床位ID,入住时间,建档时间` 12 列，资质与证件不随报表扩散（这条是边界不是偏好，改它要先问）。`POST /api/v1/elders/bulk-public-pool` 的「在住」判据**只认 `current_bed_id != null`**（与单条 `PATCH /elders/{id}` 的 `applyOrgChange` 同一套；库里存在 `status='IN_CARE'` 但无床位的样本，按状态判会误放行），且必须**先全量校验再写库**（整批全或无：一条在住整批 400，不许「先清前几条再报错」），400 话术复用 `MSG_STAY_LOCKED` 同一个常量、前缀带 `档案 #id（姓名）`，已在公共池的计 `skipped` 并回显「其中 N 条本来就在公共池」。归属唯一写口仍是 `clearToPool(id)`（`org_id = null`），单条 `orgId=0` 与批量共用，**不许在批量里另写 update**。前端两个按钮（`导出 CSV`、`置回公共池（N 条）`）、确认框正文与两种 toast（`已把 N 条档案置回公共池（其中 M 条本来就在公共池）` / 整批退回时原样显示后端话术）是给盲人用户的**可读性资产**，改文案要同步三份文档（方案 §4.19 续段 / README / 00-context）。

30. **单条改期必须三态、必须与明细同一份判定（v5.0）**：`PATCH /api/v1/users/{id}/role-grants/{grantId}` 是当前**唯一**能按行改授权期的入口，`AccountService.patchPeriod` 的 `null/缺省` **只能**表示「这次不动这一端」、`""` 表示「把该端清成 NULL」——**禁止**把两者都当「不限」（初版这么干，实测「只给开始、结束留空」顺手清掉了库里原有的结束；而「开始 2027-01 + 现存结束 2026-12」又被 400 拦住，两种都是运营真会做的事）。区间校验与写库**只许**用**合并后**的两端（未传端取库里现值），`checkPeriod` 只在两端都有值且「开始不早于结束」时拒绝；状态**只许**走静态 `periodState(from, to, now)`（明细 `roleGrants` 与改期共用同一份 ACTIVE/FUTURE/EXPIRED 判定，复制一份必然漂移）；回显时间一律 `fmtTime` 归一成 `yyyy-MM-dd HH:mm:ss`。范围：语境是**活组织**时必须过 `campusResolver.allowsOrg`（403 `该语境不在你的数据范围，不能改它的授权生效期：名字（#id）`），孤儿语境（组织不存在或 `deleted_at` 非空）**放行**（与 v4.4「清空/搬走对死语境开豁免」同口径：改期只能让一行更早失效或更晚开始，不构成扩权）；改期不改变「在哪个组织担任什么角色」，所以**不重跑** v4.0 那四道 org 校验（否则「给已停用院区的历史授权提前失效」会被 400 拦住）。`grantId` 不属于该账号时**只许** 404 `授权行不存在：{id}`（与「真不存在」同一句话术：既不泄漏「这个人有哪些 grantId」，也不给探测面；403 等于确认「这行存在但不是你的」）。审计 `user.role.grant.period`（`resourceType=user_role`、`resourceIdArg=0`），不 bump token。前端提**只许**原样传字符串（两个输入框预填库里现值，空串就是清空）——`normTime(...) || undefined` 会把「清空」变成「不动」，用户就永远清不掉生效期；三态语义的「只给一端」必须单独有用例（C71b）。`V8__l1d_grant_source_backfill.sql` 的回填判据**只准收紧不许放宽**：本租户最早用户认 `min(id)` **不认** `min(created_at)`（测试脚本改过它），时间差 `<= 2 秒`、角色码 `ORG_ADMIN`、`org_id=0`、`grant_source='MANUAL'` 五项同时成立才改 `PROVISION`，宁可在库内留 `MANUAL` 也不猜错来源；幂等靠 `= 'MANUAL'` 天然成立，**不许**加「该租户没有 PROVISION 行」这类自我引用的子查询（MySQL 1093）。
31. **只读预演不算改动、到期不做定时清扫（v5.1）**：`GET /api/v1/platform/tenants/{id}/plan-impact` 与 `GET /api/v1/users/role-grants/expiring` 是**只读**端点——**禁止**在这两个方法里写任何表（包括「顺手把过期行标成 EXPIRED」），冒烟必须有一条「调用前后 `user_roles` 行数与 `effective_to` 都没变」的断言（不是看返回，是查库）。降档预演的功能集**只许**走 `EntitlementService.featuresWithPlan(tenantId, planId)`——它**不读也不写缓存**：缓存条目的语义是「此刻这家机构有哪些功能」，预演要答的是「假如换成那一档」，拿缓存答会答错（尤其刚换过档、缓存里还是上一档的那 60 秒）；`featuresWithPlan` 内部只许 `applyOverrides(tenantId, planFeatures(planId))` 这么拼，**不许**再写第二份「套餐 ∪ 覆盖 − 收敛」的循环。预演与换档写入**必须共用同一段逻辑**：套餐校验走 `requirePlan`（同一句「套餐不存在或已停用：X，可选：…」），影响算的是同一个 `planImpact`（换档 `updateSubscription` 写库**前**算、写库**后**放进响应 `impact`）；`planCode == null || planCode.equals(当前档)` 时 `impact = null`——纯续约不产生代价，**不许**为了「字段总有值」硬塞一个空壳对象。`featuresWithPlan` 的 `planId` 从 JDBC 出来是 `Number`，**必须** `((Number) x).longValue()` 再传给 `planFeatures(long)`（直接传 `Object` 编译不过）。**「降档不许自动改人的授权期」**是设计决定，不是待办：换档改的是「功能可用性」，授权行的 `effective_from/to`、`grant_source`、`org_id` 一个都不许动（自动清会把「降档试用三个月」变成「全员授权被抹」，也把运营的判断权换成一个不敢改的默认值）；要清人走 v5.0 的单行改期或整语境覆盖。**「授权到期不做定时写库清扫」**同样是设计决定：到期是**派生量**（`effective_to` 与「现在」比，过期即不授权、也不给数据范围），再加一个定时改写状态的列只会多一个「与时间赛跑」的冗余状态，还要处理「任务没跑/跑晚了/跑重了」。台账只负责「让人看得见」。三档状态判定**只许**走 `GrantPeriod.stateOf(from, to, now)`（`AccountService.periodState` 已经改成委托它，保留私有壳让调用点不动）；明细、改期、台账、预演的 `affectedGrants[].state` 必须是同一份实现——复制一份必然出现「一个入口说生效中、另一个说已过期」。台账 `days` **夹取**（`min(max(days,0),365)`）而不是 400：参数错不该把账号页打红；`total = expired + expiring + future` **恒等**，这条等号本身就是一条冒烟断言；`limit 200` 且满 200 必须标 `truncated`，页面要提示「台账只列前 200 条」而不是假装全量。前端：影响预览与台账**都是只读**，按钮文案必须带「（只读）」「（一条都不会被改动）」这类限定，**禁止**把预览做成「点了就顺手保存」；台账接口失败在账号页**静默**（它只是提醒，不能把账号页本身的加载拖红）。
32. **权限点请求时现算、但「踢人」只走版本链（v5.2）**：`TenantContext.Principal` 的 `perms` 在**租户通道**里**只许**来自 `PermService.permsOf(tenantId, userId)` 的现算结果，**不许**再读 JWT claim 里那份签发快照（`JwtAuthInterceptor` 每请求重算并重建 `Principal`）。`PermService` 的 SQL 与 `AuthService` 原来的 `permsOf` **必须逐字一致**（两处口径不同一定会出现「登录页说有权限、执行页说没有」这种最难查的 bug）；`AuthService` 已经改成委托，**禁止**在 `AuthService` 里再长出第二份权限点查询。`permsOf` 的 10 秒条目缓存**只**兜「绕过接口直改库」这一种情况（运维手工 SQL / 灰度脚本），**不是**写路径的生效机制。凡改动「谁能做什么」的写路径，**必须**主动失效，不许等 TTL：`AccountService.setRoles`/`patchPeriod`/`moveRoles` 末尾 `permService.touch(tenantId, userId)`；`RoleService.setPermissions` 末尾 `permService.invalidateRole(tenantId, roleId)`；`RoleService.delete` **必须在删 `user_roles` 行之前** `invalidateRole`（先删就查不到持有人，等于漏失效，这个顺序不许调）。`invalidate*` 一律走 `invalidate` + `registerSynchronization(afterCommit)`（提交前清一次、提交后再清一次）——这是第三次踩「提交前清、并发读者把旧值回填回来」（前两次是权益缓存 v3.2、版本缓存 v3.4），不许只清一次。`invalidateRole` 取持有人时**不按生效期过滤**（已过期/未开始的行也挂着，将来生效同样要按新权限集算）。**「改授权」与「踢下线」是两个意图，不许合并**：改授权＝权限变了、人还登着（即时生效、**不踢人**）；踢下线＝这个会话不该留着（离职/丢手机/外包到期），**只许**动 `users.token_version + 1`（走 `tokenVersionService.bumpUser`），**禁止**把「bump 版本」顺手挂到所有授权写操作上——那会把「降档试用三个月」「临时加一周权限」变成全员被踢，正在手机上做任务的护理员直接掉线，而即时重算已经满足「撤权立刻生效」。强踢端点 `POST /users/{id}/revoke-tokens` 必须带 `@RequiresPerm("core.user.manage")` 与 `@Audit(action="user.tokens.revoke", module="core", resourceType="user", resourceIdArg=0)`，响应 `note` 必须同时说清三件事：下一次请求就 401、授权一条不动、要「少给权限别踢人」请改授权。冒烟**只许**用「同一个 token」证明即时生效（换了 token 就证明不了「不用重登」，那样的用例即使全绿也没意义），且必须包含一条「改角色权限也即时」（临时摘掉 `ORG_ADMIN` 的 `core.user.manage` → admin 自己的 token 立刻 40300 → **原样恢复**并回读权限点个数）。`PermService` 是**进程内缓存 + 库内代际号**（v5.3）：条目里记 `epoch`，命中前先比 `cache_epochs` 里同租户同 scope 的值，对不上就重算；**v5.3 起支持多实例**，因为真相在库、不靠广播。但「支持多实例」的前提是**同一个库 + 同一个 JWT secret**，且写路径必须在**同一个事务里** bump 代际号——绕过这两条再说「已支持多实例」就是错的。
33. **跨实例一致性只走库内代际号、不加 Redis 不靠广播（v5.3）**：`cache_epochs(tenant_id, scope, epoch)` 是唯一跨实例同步手段，scope 只许 `perm` / `entitlement` / `version` / `platform` / `brand` 五个（`brand` 是 T1.1 起进白名单的品牌包代际号，写路径由 T1.2 的 `BrandService` 与业务写入同事务 bump；`cache_epochs.scope` 是 `VARCHAR(16)`，加 `brand` 无需新迁移）。**读路径**命中任何进程内缓存前必须比一次代际号（`CacheEpochService.epochOf`），对不上就重算，不许只看 `expireAt`。**写路径**（`PermService.invalidate` / `invalidateRole` / `invalidateTenant`、`EntitlementService.invalidate` / `invalidateAfterCommit`、`TokenVersionService.invalidateTenant` / `invalidateUser` / `bumpPlatformSubject`）必须在**业务写入的同一个事务里** `bump`，因为「epoch +1 与业务写入同事务」才保证提交前别人读旧号配旧数据、提交后读新号重算、回滚一起回滚；**禁止**在 `afterCommit` 里再补一次 bump（那不是补刀，是让 epoch 白涨一倍）。**TTL 必须保留**（权限点 10s、权益 60s、版本 60s）：代际号只覆盖「别人改了」，授权 `effective_from` 到点、订阅 `end_at` 到期是「时间自己走到」，库里没有行被写、epoch 不会变，只能靠 TTL 与到期点对齐兜。**不许退回广播方案**（Redis pub/sub 或事件表轮询）：POC 只有一个 MySQL 容器，pub/sub 是尽力送达（丢一条就退化成本地 TTL）、事件表轮询有 1 秒延迟且会无限增长；代际号代价只是每读路径多一次单行主键查询，这个代价必须接受。直改库造数据（冒烟 / 排障）**必须**记得 bump 对应 scope，否则本实例会吃一个 TTL 的旧缓存；两个实例必须同库同 secret，`mvn package` 前两个实例都要停（jar 被占用会报 `Unable to rename …jar.original`）。

34. **观测必须只读、且「先记状态再取快照」（v5.4）**：`GET /api/v1/platform/tenants/{id}/entitlements` 里的 `cache` 块答的是「**这次请求进服务端时**缓存长什么样」，所以 `PlatformTenantService#entitlements` **必须**先 `cacheBlock(id)`、再 `snapshot(id)`。顺序一颠倒，`snapshot` 会把条目重算回填，采出来的永远是 `HIT`——面板会被自己的读操作修好，什么问题都看不见（冒烟会看起来全绿而实际失效，这是本版最容易踩且最难发现的一条）。观测**禁止**有刷新副作用：`EntitlementService#cacheInspect` 只读 `cache.get(tenantId)`，**唯一**允许的副作用是 `EXPIRED` 分支顺手 `cache.remove`（那条已经没用了）；`PermService` / `TokenVersionService#cacheStats` **只许**按键前缀做计数，**禁止**调用 `fresh()`、**禁止**为了统计去动 TTL。四态语义固定：`HIT`＝条目在且 `entryEpoch == dbEpoch` 且未过 TTL；`STALE`＝条目在、未过 TTL，但 `entryEpoch != dbEpoch`（**下一个请求就会重算，不用等 TTL**）；`EXPIRED`＝条目还在但 TTL 到点；`MISS`＝本实例没算过这个租户。`entryEpoch == -1` 表示无条目，**只许**在 UI 上显示破折号，`-1` 本身不许出现在文案里。三处缓存的口径不许混：`entries` 含「已过期但还没被清掉」的条目（`fresh()` 只在真读时才清，所以 `entries` 与 `live` 天然可能不等，前端两个数都要讲）；平台通道的 `platformEntries` / `platformLive` / `platformStale` / `platformEpoch` 走 `p` 前缀、**不按租户**，**禁止**与租户的 `entries` 相加或混算（一个是全局、一个是 `t{id}:`）。前端文案三条硬约束：TTL 余量写「剩余约 X 秒」（一位小数，不写毫秒，读屏念「931 毫秒」是一串数字）；条目摘要写「N 条（有效 X，已过期 Y，落后 Z）」，**禁止**写「未过期 N」这类需要二次解释的说法；状态句必须能直接解释「现在是什么、下一步会怎样」（`落后（库里的代际号更新了，打开时已重算）`）。多实例部署时**同租户在两个实例上的 `cache` 本来就不同**（各自进程内存），这是面板存在的理由，**不许**为了「看着一致」去在观测层做跨实例聚合（那会引入新的跨实例一致性问题）。端点仍走平台通道隔离：租户 token 403、无 token 401，冒烟最后两条必须守着。

35. **登录失败限流只在内存、先判锁再校验、且键用输入的原文（v5.5）**：`kk-core/auth/LoginGuard` 是登录失败计数的**唯一**入口。① **判锁顺序是硬约束**：`ensureNotLocked(tenant, user, ip)` **必须**是两个登录 service（`AuthService#login` / `PlatformAuthService#login`）的**第一行**（参数非空校验之后、任何 SQL 与 BCrypt 之前）。锁定期间**禁止**再校验密码——撞库是 CPU 攻击（一次 `matches` 就是一次哈希），而且「锁着还能从 429/200 的差别判断密码对不对」会把锁变成提示器。② **键必须用用户输入的原文**（`a|租户编码大写|用户名小写`，平台通道 tenantCode 传 null → `P`），**禁止**改成「先查库、再按查到的 `userId` 计数」：只对存在的账号计数，会让「被限流」本身变成账号枚举的旁路（比 401 统一话术泄露得更多）。三种失败（租户不存在 / 账号不存在 / 密码错）**必须**落同一个键、同一句 401 话术。③ **只有凭据类失败计数**：账号禁用、租户停用/到期、平台主体停用/未生效/过期**禁止**计数——那是运营动作，不是在撞库，计进去会把同 IP 的同事也锁了。④ **锁释放时 `failures` 必须归零**（`bump` 里「锁刚释放」与「窗口过期」两种重置分开处理），否则解封后再错一次立刻再锁，等于永久锁定。⑤ **成功登录即清零账号键与来源键**（`recordSuccess`）：真实用户打错一次再登对不该留尾巴，同时这也是本地反复跑冒烟不会累积 IP 失败的原因（每组开头的成功登录就是一次解毒）。⑥ **阈值与窗口只许走配置**（`kangyang.auth.login-guard{enabled,max-failures=5,window-seconds=300,lock-seconds=300,ip-max-failures=40}`），不允许在代码里写死魔数；来源维度阈值**必须**明显高于账号维度（默认 40 vs 5），因为同一 NAT 后面的真实用户会互相连累。⑦ **429 的响应必须同时给两处**：`Retry-After` 头（HTTP 标准，网关/脚本读）与 body `data.retryAfterSeconds`（前端按钮读）；**禁止**只在其中一处给，也**禁止**把秒数塞进话术让前端正则抠。**禁止**给 429 加 `@Audit`——审计写库，攻击者正好拿它做写放大；失败的登录也不进审计表（v5.7 更正：租户通道本来就干净，平台通道原本**每次失败都在写**——`PlatformController#login` 挂着 `@Audit`、`AuditAspect` 在 `finally` 写库，实测 226 行 `platform.login ERROR`；v5.7 用 `skipOnError` 关掉了，见规则 37）。⑧ **话术不许暴露进度**：固定「登录尝试次数过多，已临时锁定，请 N 秒后再试」，**禁止**写「还剩 N 次」或任何能反推阈值的文案。⑨ **平台与租户必须分键前缀**（平台 `P`）：共用同一个 `LoginGuard` 实例但键不同，否则撞租户账号会把平台账号一起锁住，运营在最需要登录的时候进不来。⑩ **冒烟禁止用真实账号撞阈值**：探针**必须**是随机生成的不存在账号（如 `lg_probe_<随机>`），真实账号被锁 5 分钟会把后面十几组全带红；IP 键的累积靠「成功登录清零」消化，真要清就重启实例（内存态）。⑪ **`ClientIp` 只取 `X-Forwarded-For` 第一段**，其次 `X-Real-IP`，最后 `getRemoteAddr()`；上反向代理前必须确认代理**覆盖**而不是追加这两个头，否则来源维度可被伪造绕过（账号维度仍拦得住）。⑫ **多实例下每实例各算一份**是写在明处的已知边界，**不许**为了「全局一致」把计数搬到库里或 Redis——撞库计数是「本进程正在挨打」的短期状态，失败写库等于给攻击者一个免费的写放大；真要跨实例协同，那是网关层的事，不在应用层做。

36. **登录锁定台账只读、只列锁定中、IP 只在服务端打码、平台通道不判不计来源锁（v5.6）**：`GET /api/v1/platform/auth/login-locks` 是 `LoginGuard` 内存态的**唯一**出海口。① **只读是硬约束**：`snapshot()` 禁清桶、禁写库、**禁加 `@Audit`**——观测不改变任何东西，运营在事故里高频刷新，写审计等于给审计表灌水；② **只列锁定中的桶**（`lockLeftSeconds <= 0` 一律跳过），「错几次还没到阈值」是风声不是事故；`entries`（全部桶数）与 `locks.length` **天生不等**（实测 38 vs 3），前端两个数都要讲，否则会被读成「38 个账号被锁」；③ **IP 打码必须在服务端**：`maskIp` 只回 `127.0.*.*` 这类形态（IPv4 留前两段、非 IPv4 截前 6 字符加 `***`、空/`-` 写「未知来源」），**禁止**把完整 IP 交给前端——前端拿不到它不该拿到的东西；④ **平台通道不判、不计、不清来源锁**：`isPlatform(tenantCode)`（null/blank）为真时，`ensureNotLocked` 不 `probe(ipKey)`、`recordFailure` 不计 IP、`recordSuccess` 不 `remove(ipKey)`、`lockLeftSeconds` 只回账号锁——来源锁对同一出口 IP 连坐，而运营常与撞库者同一办公网，判了就会「租户被打满 40 次 = 运营进不去看台账」，而台账的存在前提正是最需要时进得来；⑤ 清单按 `lockLeftSeconds` **降序**（刚锁、等最久的在前），账号键拆解用 `split("\\|", 3)`（用户名含竖线时 limit 缺省会错位）；⑥ 冒烟**禁止**真打满 40 次来源阈值（打满后本机 5 分钟内所有租户登录含 `admin` 全 429，后面十几组全红），真验来源维度只能用临时实例 + `--kangyang.auth.login-guard.ip-max-failures=1`，并断言「同实例租户 429 / 平台 200」；⑦ 前端**不做自动轮询**（事故里人自己刷新，自动刷新会把 5 分钟窗口变成动画，盲读的秒数也一直变）。

37. **锁定事件审计只在「锁上的那一刻」写、带每分钟上限、`tenant_id` 固定 0、IP 先打码（v5.7）**：`kk-core/auth/LoginLockAuditor` 是锁定事件（`auth.login.lock`）的**唯一**写入点。① **只在 `bump` 返回 true 时写**（`LoginGuard#recordFailure` 的 `if (accountLocked || ipLocked)` 分支），**禁止**改成「每次失败写一行」——那正是 v5.7 之前平台通道的真实写放大；② **每分钟上限 20 条**（`kangyang.auth.login-guard.audit-max-per-minute`，配置不许写死），超出**丢弃但计数**（`dropped()` → `snapshot().droppedAudits`，台账显示「超频丢弃 N 条」）：宁可少一条证据，也不能让安全机制自己变成 DoS 入口，但丢弃量必须可见；③ **`tenant_id` 固定 0**：登录发生在租户上下文之前，平台审计页的口径就是 `where tenant_id = 0`，写真实 tenantId 会让这条证据在页面上查不到；④ **IP 一律先 `maskIp` 再入库**，与台账页同口径；⑤ **`result` 用 `DENIED`**（`FAIL` 是「抛了异常」、`DENIED` 是「被规则拒了」，排查路径不同），`module_code='auth'`、`resource_type='login_lock'`；⑥ **明细只放脱敏摘要**（维度/租户/用户名/打码 IP/失败次数/锁秒数/原因），**禁止**塞 before/after 原文或任何可识别个人的扩展字段；⑦ **两个 pom 都没有 `jackson-databind`**（`jjwt-jackson` 是 JWT 的传递依赖），所以这里**手写 JSON + `esc()`**（`"`、`\\`、`\\n\\r\\t`、0x00–0x1F → `\\u%04x`）——**禁止**引入 `ObjectMapper`（编译直接过不去）；平台通道 `tenantCode` 输出裸 `null`；⑧ **`@Audit.skipOnError` 只许标在 `PlatformController#login`**（默认 false，标到别处会静默吞掉业务异常的证据）；`AuditAspect#write` 的跳过必须是**首行**且在写库之前；⑨ **审计列表的 `detail` 是 `after_digest` 原文字符串**（不是对象）：各 action 形状不同，硬塞联合 schema 只会让契约失真，前端各解析自己的形状；⑩ **冒烟造锁必须真实失败，来源维度阈值 40**：每轮失败次数压在 20 左右（连跑两轮 ≈ 40，第三轮前等 5 分钟），**禁止**再写「25 把锁 × 5 次」这类用例——v5.7 第一版就这么干，把本机 IP 锁了 5 分钟，后面十来个登录用例连片 429；判定「平台通道」用 `after_digest->>'$.tenantCode' = 'null'`（MySQL 对 JSON `null` 的 `->>` 返回字符串 `'null'`，**不是** SQL NULL）；判「完整 IPv4」用 `length(ip) - length(replace(ip, 0x2E, 0x20)) = 3`，别用 `regexp`（三连单引号会把 PS/Python 字符串截断）；⑪ 收尾**按 `id` 区间**清理本段造的审计行（脚本开头记 `select coalesce(max(id),0)`），不碰任何历史行。

38. **实例标识只写进 `after_digest`、汇总端点只读且三个分布必须自洽、旧行一律归「(未标注)」（v5.8）**：`kangyang.instance.id`（空则 `pid@主机名`）是 `auth.login.lock` 明细里 `instance` 的唯一来源，由 `LoginLockAuditor` 统一写。① **不加 `instance_id` 列、不新增迁移**：明细本来就是 JSON，加字段零成本；真要按实例做索引再另议（现在数据量级是「一天几十行」）。② **`GET /api/v1/platform/auth/lock-events` 只读**：禁写库、**禁加 `@Audit`**（同 v5.6 台账的理由——事故里会反复刷新）；租户 token 必须 403、无 token 401。③ **`minutes` / `limit` 越界只许夹不许报 400**（1..1440 / 1..100），且响应**必须回显夹后值**——前端照回显显示，否则用户选了 999 却看到「最近 20 条」会以为服务端吞了参数。④ **`total` 与三份分布必须同一份 where**：`instances` / `dimensions` / `tenants` 三个 count 之和都要等于 `total`，冒烟里有三条专门断言这一点——分开写 where 就会漂（多一个 `tenant_id=0` 少一个 `action=` 都能让和不齐）。⑤ **JSON 取值一律 `coalesce(nullif(after_digest->>'$.x', 'null'), 标签)`**：MySQL 对 JSON `null` 的 `->>` 返回字符串 `'null'`，不归一化「平台通道」就会变成一个叫 `null` 的租户；键不存在（v5.7 之前的行）归 `(未标注)`，**禁止按时间反推**实例名。⑥ **时间字段必须在服务端格式化成 `yyyy-MM-dd HH:mm:ss`**：`Timestamp` 默认序列化成带 `T` 的 ISO 串，前端按「月-日 时:分」截取会切出 `12-27T06:43`。⑦ **明细必须是平铺 VO**，不许把 `after_digest` 原文甩给前端再 parse（v5.7 的审计列表可以，因为它是「证据」页；这一屏是「态势」页，字段要能直接落到表格）。⑧ **汇总窗口上限 24 小时**：更长的历史归审计页按日期查，别把这一屏做成「万能查询」。⑨ 前端不给这个端点上自动轮询；591px 视口只放两列，实例并进事件文案末尾（`· pid@主机名`）。⑩ **冒烟造锁前后各做一次成功租户登录**把来源维度计数清零（v5.7 段每轮已用 ~15 次，不清理就撞 40 阈值）。
39. **筛选与分面分开查、导出与汇总共用同一份 where、导出必须写审计（v5.9）**：`PlatformLockEventService#cond(minutes, now, instance, dimension, tenantCode)` 是 `auth.login.lock` 查询条件**唯一**来源，总数、三份分布、明细、CSV 都必须走它。① **筛选只做等值**（`instance` / `dimension` / `tenantCode`），不引入模糊 / 多选 / 区间：要模糊去审计页按日期查，别把这一屏做成万能查询。② **筛选右值必须参数绑定**（`coalesce(nullif(after_digest->>'$.<key>','null'), ?) = ?`）：`(未标注)` / `(平台通道)` 是服务端归一的标签、**不是库里的值**，硬编码进 SQL 会筛出 0 行。③ **`facets` 必须用未筛选条件再查一遍**（`cond(m, now, null, null, null)`）：跟着筛选算就会出现「筛完 ACCOUNT，实例下拉里 IP 那一路消失」，用户再切不回去。④ **`filters` 回显入参**（null = 未筛），前端照回显写 `筛选：…`，不许自己再猜。⑤ **导出与汇总同一份 where，`total` 与 `X-Report-Rows` 必须对账**；超 `CSV_MAX=2000` 只截断 + 尾注写明，**不自动分卷**。⑥ **导出必须写审计 `platform.lock.export`**（`resourceType=login_lock`）：把安全事件的证据导走要被追溯；但**汇总查询仍不许加 `@Audit`**（事故里会反复刷新）。⑦ CSV 一律 UTF-8 BOM + `csvCell` 转义（逗号 / 引号 / 换行），文件名 `platform-lock-events-<N>m[-filtered].csv`。⑧ **冒烟收尾按 id 区间清理本段写的导出审计行**，不碰历史行。⑨ 打包与 `verify.ps1` 必须在同一 PowerShell 调用里先 `$env:JAVA_HOME` 切到 JDK 17（本机默认 JDK 8 会让 `instanceof` 模式匹配编译失败）。

40. **筛选状态是 URL 的唯一来源、复制链接只带条件不带凭据、`?t=` 必须被丢弃（v5.10）**：`PlatformLoginLocksView.vue` 里 `minutes` / `instance` / `dimension` / `tenantCode` 一律走「URL → 状态 → URL」单向环：进页面 `readQuery()` 读，变更 `syncUrl()` 写（`router.replace`、只写非默认值，60 分钟与空筛选不进 query）；禁止只改内存不回写，否则「发出去的链接」与屏幕上的视图会漂。`minutes` 只认 15/60/360，非法值归一到 60 且不写回；`copyLink` 必须带 3 秒超时与「手动选中那一行」兜底（剪贴板权限可能永不 settle）；链接里不得出现 token / 租户凭据。

41. **时间口径只有 `Window` 一个来源、自定义区间四道闸不许放松、失败不许写地址栏（v5.11）**：`auth.login.lock` 的查询时间只能是 `PlatformLockEventService.Window`——预设档走 `window(minutes)`、自定义走 `customWindow(from, to)`，控制器一律先 `windowOf(minutes, from, to)`，禁止在 `cond` / `csv` 里另算 `now`。① **四道闸不许松**：`from` 必填（禁止「只给 to」）、`to` 缺省＝现在且晚于现在夹到现在、`to` 必须晚于 `from`、跨度 ≤ 1440 分钟；违规一律 400 且话术带原值。② **上界必须 `to+1s`**：`created_at` 是 `datetime(3)`，秒截断会漏行。③ **导出与汇总同一份 `Window`**，文件名自定义时带 `custom-<起>-<止>`。④ **前端失败不许写 URL**：`applyFilter` 必须 `if (await loadSummary()) await syncUrl()`，否则会把一条 400 链接发出去。⑤ 时间入参认 `T` 与空格两种分隔的四种写法，禁止新增第五种。

42. **两个上限别混、快捷档只填值、打包前必须停 java（v5.12）**：`PlatformLockEventService` 里 `MAX_PRESET_MINUTES = 1440`（`clampMinutes`，预设档「近 N 分钟」）与 `MAX_CUSTOM_MINUTES = 10080`（`customWindow`，自定义 7 天）是**两个**上限，改只许动对应的那一个——把预设档放到 7 天会让 `minutes=10080` 这种写法变成合法，把自定义压回 1440 又会挡住「按周对账」；前端 `setRange` 只负责算起止、写进两个输入框，**不许自己发请求或写 URL**（必须走 `applyFilter()`，否则 v5.11 立下的「成功才写地址栏」被绕开、坏链接会重新出现）；`mvn package` 前先 `Stop-Process java`，否则 repackage 的 `rename … jar to … jar.original` 必失败（jar 被实例占着）。

43. **拆包只加「装法」不加「数据」、实例名进文件名必须安全化、审计仍只写一行（v5.13）**：`GET /platform/auth/lock-events/export` 的 `splitBy` **只认 `instance`**，其它值一律 400，禁止静默降级成「不拆」；`exportZip` 必须复用 `cond(...)` **同一份 where、同一批行**（`CSV_MAX=2000` 不变，拆包不改总量）；单份 `csv()` 与拆包每份正文必须共用 `csvText(...)`，`csvText` 的尾注文案一字不许改（改它就是在新版本之外换了口径）；zip 条目名只能由 `safeName()` 产出（`(未标注)` → `unlabeled`），禁止把页面标签直接塞进文件名；`SPLIT_MAX_FILES = 200` 是硬上限；拆包分支**不许**返回 `X-Report-Rows`（改用 `X-Export-Files` / `X-Export-Rows`），审计**只写 1 行** `platform.lock.export`；冒烟里取这两个头必须 `[int](@($hdr)[0])`（`-OutFile -PassThru` 会给 `String[]`）。

44. **分页只切明细、导出仍取全量、老签名必须留委托（v5.14）**：`PlatformLockEventService#summary` 里 `offset` 只作用在 `events(..., limit, offset)` 这一步，`total` / `instances` / `dimensions` / `tenants` / `facets` 一律按整个窗口算（翻页是「看」，不是「另算一遍」）；`offset` 负数当 0 并回显，超过 `total` 回空列表 + `hasMore=false`，不许 400；`csv()` / `exportZip()` 必须显式传 `CSV_MAX, 0`（导出不许跟着分页被切）；`summary(int minutes, ...)` / `summary(Window, ...)` 老签名各留一行委托，别让控制器以外的老调用点编译红；前端换窗口 / 换筛选一律回第 1 页（`applyFilterReset`），URL 只在 `offset > 0` 时写 `offset`，`goPage` 失败必须回滚原页。

45. **工作台不许新造口径、排序留在 list、首页对执行侧只给范围内数字（v5.15）**：`DashboardService.overview()` 只做「拼」不做「算」——床位 / 在住 / 入住 / 退院必须调 `ReportService.campusOverview(...)`（原样返回 `report` 整块，连 `range.scope` 文案都不许改写），今日任务四数必须调 `CareTaskService.countByStatus` / `countOverdue`（它们与 `list` 共用同一个私有 `wrapper(...)`），**禁止**在 Dashboard 里另写 `jdbc` / `selectCount` 或另立一套 where——一旦两处口径分叉，就是「工作台说 12、任务页说 9」这种最难解释的问题。① `wrapper(...)` 只造条件，**排序与分页留在 `list`**：`selectCount` 会把构造器里的 `order by` 一起拼（坑 58）。② `GET /api/v1/dashboard/overview` **不加 `@RequiresPerm`**，沿用「登录 + 数据范围」；无 `data.bed.manage` 的执行侧账号看到的是「我名下 + 本院区抢单池」的任务数与范围内院区床位（`staff1` 实测 188 床 vs admin 303），**不许**为了让首页好看而放开范围。③ 逾期口径固定 `shift_date < 今天 且 status = PENDING`，不许改成「今天创建未完成」。④ 窗口固定 7 天（含今天），要全量累计去报表页；`orgCount = 0` 时必须写明「账号没绑院区」，不许静默显示 0。⑤ 契约 `dashboard.yaml` 的 `report` 块直接引用 `l1e-report.yaml` 的字段口径，改报表字段时两处一起看。

46. **逾期口径固定、筛选互斥、假选中必清（v5.16）**：`GET /care-tasks` 的 `overdue=true` 只允许表达「班次日期早于今天 且 PENDING」，与 `shiftDate` / `status` 互斥——同时给出必须 400（40001，话术不许改），禁止「静默忽略其中一个」；逾期条件只能长在 `CareTaskService.wrapper(...)` 的第 5 参数里，`list` / `countByStatus` / `countOverdue` / 清单必须共用，任何一处另写 where 都会让工作台和清单各说一套。前端进逾期模式且 URL 没带 `elderId` 时，必须 `nextTick` 后清掉 `el-select` 的「假选中第一个档案」（否则列表被静默收窄、界面显示「暂无数据」且不报错）。

47. **执行端逾期只读不新造口径、拆数在前端、别用 `@()` 包单值（v5.17）**：移动端 `/m/tasks` 的「逾期」模式只能复用`overdue=true`（后端与契约不许加新参数），摘要数字必须取同一条 `overdue=true&size=1` 的 `total`；执行侧 where 已忽略入参 `executorId`（只给自己 + 未指派 PENDING），因此「我名下 / 没人认领 / 他人名下」只能按返回的 `executorId` 在前端分类，禁止为了让执行端能筛而放开 `executorId`；逾期模式下必须把状态段控禁用、不许叠 `status`（后端会 400）。写冒烟断言时，取单个值不要包 `@()`——`@(x | Select-Object -First 1)` 是单元素数组，与整数比较会得到数组而不是布尔，断言会误判。

48. **提醒只做「看得见」，不写库、不推送；断言必须翻页取全（v5.18）**：移动端逾期提醒（蓝带）只允许在前端按 `overdue=true` 的 `total` 判断，不许为此新增表 / 字段 / 推送通道；关闭状态只在页面会话内（不写 localStorage，换班要重新看见）。详情页的「逾期」判定只能读 `status` 与 `shiftDate`，与后端 `overdue` 同条件，不许另立口径。写冒烟断言时凡涉及「列表里有没有某类数据」，一律按 `total` 翻页取全量（上限 5 页），并顺手加一条「取到数 = min(total, 上限)」的元断言——单看第一页 `size=200` 会在数据累积后误判（坑 61 就是这么踩的）。

49. **逾期天数由服务端算、前端不许自己减日期（v5.19）**：`CareTask.overdueDays` 是 `@TableField(exist = false)` 的展示字段，只在 `CareTaskService.fillDisplayNames` 里填（`PENDING` + 班次日期早于今天 → `ChronoUnit.DAYS.between`），其余 null；口径必须与 `overdue=true` 同一套条件，**不许**把 `overdueDays` 拿去做 where / 排序 / 分页条件。前端（`CareView` 逾期列、`MyTasksView` 卡片、`TaskDetailView` 橙块）以服务端值为准，本地算只能作为缺失时的回退——手机时区/时钟一偏就会和列表日期打架。管理侧那一列必须 `v-if="overdueOnly"`，非逾期模式不渲染空列。

50. **排序只动 order、不动 where；只在逾期模式生效且非法必 400（v5.20）**：`overdueSort` 只允许改 `list` 里的 `orderBy` 分支（`oldest` = `shiftDate`/`timeSlot`/`id` 升序，`newest` = 三者一起降序），**不许**把它拼进 `wrapper(...)` 的 where，也不许让它影响 `total` / `countOverdue` / 工作台数字；非 `overdue=true` 带 `overdueSort` 一律 400（消息：`overdueSort 只在 overdue=true 时可用（按天视图没有排序选项，顺序固定为班次日期升序）`），取值非法 400（`overdueSort 只接受 oldest 或 newest`）。前端切换排序只写 URL + 重载清单，不持久化到 localStorage；管理侧段控必须 `v-if="overdueOnly"`。

51. **截止日只换逾期阈值，三条 400 不许省（v5.21）**：`beforeDate` 只允许在 `overdue=true` 下生效，实现上就是把 `wrapper(...)` 里的 `lt(shiftDate, …)` 阈值从「今天」换成给定日期——**不许**新增第二个 where 条件、不许影响 `overdueSort` 分支；非逾期带上 → 400（`beforeDate 只在 overdue=true 时可用（按天视图的日期是班次日期本身，不是逾期截止日）`）、晚于今天 → 400（`beforeDate 不能晚于今天（逾期口径是「班次日期早于 beforeDate」，今天及以后的任务不算逾期）`）、非 `YYYY-MM-DD` → 400（`beforeDate 只接受 YYYY-MM-DD 格式的日期`）。前端给日期框时，管理侧必须 `:disabled-date` 挡未来、移动端提示块必须写「摘要格与工作台仍按「早于今天」统计」，空态文案必须带截止日（不许写「都清完了」）。

52. **导出必须复用列表的校验与 where，不许另写一套（v5.22）**：新增导出端点时，参数校验走 `resolveOverdue(...)` 这类共用函数（400 文案只有一处），查询复用同一个 `wrapper(...)` 与排序分支，只允许把分页换成 `limit EXPORT_MAX`；截断必须在尾注里写明（不许静默砍）。导出必须 `@Audit` 留痕（`care.task.export`），权限与对应列表同档，响应头固定 `X-Export-Files` + `X-Report-Rows`，`Content-Disposition` 文件名带维度（`care-tasks-overdue-<截止日>.csv`）。列里的姓名不许空着——查不到写 `#<id>`。

53. **院区筛选用两条路：范围内给数据，范围外给 403（v5.23）**：能按院区筛，但**不许静默空集**——范围外组织要 `CampusResolver#ensureOrgInScope` 抛 403（话术带业务含义），空表会让运营把「看不到」当成「这个院区没活」照着实报。`orgId` 的三档语义固定：不传=不过滤、`0`=公共池（`org_id is null`）、正数=`eq(org_id)`；负数 400。筛选条件只能**叠加在数据范围之上**（`wrapper` 里放在执行侧分支之前），不许替换数据范围；目录端点（`/care-tasks/orgs`）也只吐范围内组织，别把范围外的塞进下拉里当死选项。

54. **统计类端点只借口径，不许复刻 where（v5.24）**：凡是「按维度分布」的数字，必须复用同一个 `wrapper(...)` 与同一份参数校验（`resolveOverdue` 这类），
   只允许在它上面 `select/groupBy` 或加一层 `orgFilter`——**另写一套 where 就等于造了第二份口径**，分布之和与列表 `total` 对不上时没人查得出来。
   分布必须把范围内但计数为 0 的维度也列出来（否则被读成「不在统计里」），排序必须固定。前端可点的标签**不许**依赖进场动画（`el-tag` 要加 `disable-transitions`），
   也不许和 `flex` 工具栏抢同一行（窄屏会被压成 0 宽、点不到）。

55. **一个读端喂两个页面，辅助块失败不许带红主数字（v5.25）**：同一份统计（如「各院区逾期」）出现在首页与业务页时，**不许各写一套请求或各算一遍**——调同一个 API，必要时共用一个渲染件（`OrgOverdueStrip` 的 `home` / `page` 两模式），把「选中态 / 标红规则 / 窄屏处理」收在一处。辅助块（分布、提示、缓存状态）拉不到时整段降级并给一句人话（403 = 没权限、其余 = 拉取失败），**主数字与主清单不受影响、不弹 toast**；能对账的地方就把差额直接写在页面上（「两处本该同一口径，先把这个问题查掉」），别让人肉比对。跨页数字与列表不一致时，先修口径，别改文案。

56. **执行侧的「只看我自己」要单独开参数，别复用 executorId（v5.26）**：执行侧（无 `data.care.manage`）的 where 是服务端拼的「我名下 OR 待执行且无人认领」，所以 `executorId` 对护理员**无效**——想加「只看我名下」必须新增一个参数（`mine=true`），并在原 OR 之后 AND 一个 `executor_id = 我`：加在前面会被 `or` 吃掉，加在后面才只剩自己。同时给 `mine` 与 `executorId` 要 **400**，不许二义。加参数时记住三件事：① 列表与导出必须同一份校验（CSV 尾注把新增的筛选写出来）；② 旧的 public 方法签名保留成委托重载，内部聚合点（工作台计数、分布）不该被这个筛选污染；③ 空态要说清「还有 N 条不在你名下」，否则「只看我」一开就像活全没了。

57. **「一天怎么过的」只做一次聚合，不建表（v5.27）**：交接班这类小结必须是**只读聚合**——每个格子走同一个 `wrapper(...)` 再加一个维度条件（`eq` / `isNull`），
   不许为了「看着方便」另写 where，也不许落一张小结表。维度要允许为空（`timeSlot` 可能没填）：空桶有数据就补一行（`slot=null` → 显示「未定」）而不是丢掉，
   否则「清单 N 条、小结 N-1 条」这种账没人查得出来。参数面只认 `mine`、**不认 `executorId`**：Spring 对不认识的 query 参数是静默忽略，静默忽略等于给出错数字，所以传了就 400。
   同一屏出现两个不同来源的数字时，把差额原因直接写在文案里（摘要格只数当前页 100 条 vs 小结是整天数），别指望别人自己推。

58. **换维度只换条件，不换口径，也不许「只列有数据的维度」（v5.28）**：同一份统计要按另一个维度摊开时（班次 → 院区），
   不许新写 where、也不许新开端点——把该维度的过滤条件当参数交给同一个 `wrapper`（`orgFilter` 换 id 就是全部改动），
   「所有行合计 = 明细 total」这条恒等式必须在新维度下照样成立，并各钉一条断言。维度取值要**取全**（范围内的全部院区 + 公共池），
   0 条也出一行，否则「没有这行」会被读成「不在这份统计里」；排序固定、公共池固定最后。维度开关**不改人**：`mine` 照旧生效、
   `executorId` 照旧 400，非法维度值 400 并回显实际维度。

59. **同一块信息在多端出现，口径文案要跟着端一起落地；页面上一屏两个数字，就得说清谁筛过谁没筛（v5.29）**：
   把一块统计搬到第二个页面时，不许「照抄模板、只改壳」——该说明的口径必须写进页面（「全天台账，不跟上面的老人 / 状态筛选走」），
   因为同一屏上「清单 total」是筛过的、「小结共 N」是没筛的，不说清就被当成 bug。附带一条：**查询参数类型不对是客户端的错，不是 500**，
   用全局 `MethodArgumentTypeMismatchException` 接成 400 并指出「哪个参数、什么值、该写成什么样」，不许只丢 traceId。

60. **同一偏好在不同端各存各的 key，读的时候只认一个合法值，写不进就静默降级（v5.30）**：
   同一块界面的「看哪个维度」这类**视角偏好**，PC 与移动端必须分 key（共用就会被互相踩），
   而且只记视角、不记业务筛选（日期 / 院区 / 老人继续走 URL，别把「今天」记住）；
   读端一律「等于唯一合法值才认，其余回默认」，`localStorage` 读写都包 `try/catch`，隐私模式下写不进要静默降级，
   不弹错、不阻塞；组件初值就取记忆值，别先按默认拉一次再重拉。
   另外：接口对「参数给了但是空串」要按「没给」处理（归一为默认值），不能因为空串就 400。

61. **「挂在人身上的标签」先加一列，别先建表；多维度切法必须用兜底桶守住「行合计 = 清单 total」（v5.31）**：
    班组、小组这类归属先只做 `users` 上的一个可空列——它的实际用法往往只有「统计时按谁一组看」，
    没有组长、没有成员审批、没有跨院区归属时，建表只会带出「谁维护 / 离职怎么办 / 能否兼两组」的规则债；
    等真出现「组长要看本组全部任务」再独立成表，旧列正好是迁数据来源。
    换维度时**行的并集必须覆盖全部数据**：不属于任何分组的行（未派给人的、派给了没编组的人）要单列兜底桶，
    否则 `sum(rows.total) != 清单 total`，而这条恒等式一破，页面上的数字就再也对不上账。
    兜底桶的标签写成行标签直出（如 `未派单（人还没派）`），别指望前端自己拼。

62. **「可空标签列」的写入口要三态写死，清空就落 NULL，别造「未分组」假值（v5.32）**：
   这类字段（`users.team_name`、分组、标签）在接口上必须区分「没给」（不改）、「给了空」（清空）、「给了值」（trim 后限制长度，超了 400 点名字段）；
   清空一律落 `NULL` 而不是空串或 `未分组` 这类假值——假值会混进目录，读的人分不清「真有一个叫这个名字的组」还是「没编组」，
   而统计侧的「未编组」兜底桶本来就是单独一桶，两者不能混。
   校验长度按 **code point** 计（`codePointCount`），跟 `VARCHAR(32)` 的字符语义对齐；
   这个字段若是别的统计口径的数据源（如交接班按班组），改完只应让「行名」变，行数、条数与合计必须纹丝不动。

63. **「筛选项的下拉」走独立目录端点，目录外给 400 不给空清单；筛选只叠一层 where（v5.33）**：
   下拉不能从统计块（交接班五行）反推——那里必有「未派单」「未编组」这类兜底桶，混进下拉就筛出空表还说不清原因；
   单独开一个只回名字、不回人数的只读目录端点，让「有哪些合法值」只有一个来源。
   目录里查不到的名字一律 400 并说明去哪个页面维护，**不要回空清单**：空清单与「这个组今天真没活」在页面上完全一样，是误读的温床；
   空串／纯空白要当「不筛」处理，别顺手 400（同规则 60 的空串归一）。
   筛选参数只能往既有 where 上**叠一层**（放在 `mine`/`org` 之后，别插进它们前面被 OR 吃掉），
   并断言「单独筛这一维的 total = 统计块对应行的 total」，这样口径才不会分家。
   前端「点行即筛」只对真分组成员行生效，兜底桶行不给 `clickable`；进 URL 可回填，且 `onMounted` 要显式清掉空值防 `el-select` 假选中。
   最后一条最贵：**「控件在、数据请求没发」冒烟打不到**——目录端点要在真机上看一眼网络请求，别只看元素在不在。

64. **同一个筛选参数接第二个端时，只收窄「明细」，别顺手把「汇总」也收窄（v5.34）**：
   筛选落到第二种端（先是 PC，再是手机）时，只把参数加在列表请求上；摘要格、交班小结这类**汇总块保持全天口径**，
   并在界面上用一句小字点明「摘要与交班仍是全天」。否则护理员看到「待执行 0」会读成「今天没活」，
   而且再也回答不出「本组之外还剩多少」。
   控件形态跟端走：PC 用宽一点的下拉，手机用窄下拉 + 一行说明，别硬塞进已有两排段控里（挤到断行）。
   空表必须给路口（「已按班组 X 筛；清空可看全部」），并把这个「怎么退出筛选」写在空态里而不是只写在控件上。
   最后一件事：目录类请求要当硬检查项——**进页面时网络里必须真的出现那条请求**，控件的存在不等于数据来了。

## 任务卡

`../work/tickets/` 下的本地 Markdown，`Status:` 行写状态；不建远端 issue。

## 会话约定

开头读：本文件 → `docs/00-context.md` → 当前 ticket。不读整份方案（2000+ 行）。
结束写 handoff。一次会话只推进一张卡，改动超过 5 个文件就拆卡。


65. **移动端可点的行必须有「凭什么可点」的数据依据（v5.35）**：
   `/m/tasks` 交班块只让 `handoverGroup === 'team' && r.team` 的行可点；兜底两行靠 `team` 为 null 天然不响应，
   不要另写一份「哪些行不许点」的名单——同一个判断存两份，迟早漂。
   可点行一律加 10 px 上下内边距（行高 ≥40 px 才避开拇指误触）、`cursor:pointer`、`role=button` / `tabindex=0` / `Enter` 同效、
   选中态给底色；点一次只重拉清单，交班块与摘要格保持全天口径。真机上要按「点中 → 请求参数 → 再点清回 → 兜底行零请求」四步逐字读。
66. **「记住上次选的」必须在服务端目录里核过再回填，顺序也要对（v5.36）**：
   存储里的筛选值（班组、院区、班次……）不是稳定键——会改名、会消失。直接拿去发第一批请求就是 400，用户读成「页面坏了」。
   统一走 `resolveTeamFilter` 那套：读存储 → 拿目录核 → 核不上丢弃并清 key；**目录拉失败（空数组）时不要动存储**，否则一次网络抖动就把记忆永久清掉。
   顺序是全部技术含量：先 `await` 目录、再回填、最后 `load()`；PC 端回填要放在「假选中清理」之后、「首个清单请求」之前。顺序错了不报错，只表现为「记忆没生效」或「第一批 400」。
   有 URL 参数时 URL 优先，且不覆盖记忆；两个端（PC / 手机）各一个 key，互不覆盖。
67. **「系统替你做的选择」必须在界面上说出来，并给一个能撤回的按钮（v5.37）**：
   记忆回填、默认值、上次状态这类「你没主动选但它生效了」的东西，要有一条可见的说明 + 一键撤回；否则用户第一反应是「谁改了我的筛选」。
   「是不是它带来的」要单独一个布尔标志（`teamFromMemo`），不能靠「有值就当记忆」——手选也有值。
   撤回按钮必须一次做全三件事：清界面状态、清本机存储、重拉数据；只清界面不清存储，下次进来又回来，用户会觉得「关不掉」。
   文案只讲事实（「本机记住的，不是你这次选的」），不讲机制、不提 localStorage。
68. **同一个「记忆」口子只开一条提示，不要并排堆（v5.38）**：
   第二项筛选也记忆之后，v5.37 的单句提示条会变成两条并排——比不提示更吵。改成一条合并文案（`memoText` computed 按实际回填项拼句子，空串整条不渲染）+ 一个「清回全部筛选」按钮。
   清回按钮这时要一次清掉所有记忆项（多个 key + 多个 URL 参数）并只重拉一次；分两次调用会多发一轮请求，还会「提示条闪一下又回来」。
   派生名（如 `orgLabel`）复用已有 computed，别为提示条另写一套「院区 #id」回退，否则提示条与灰字行说的不是同一件事。
   失效键的更严处理：班组是名字（过目录即可），院区是 `id`（停用/改名就烂）——存储值一律过目录裁决，核不上丢弃并清 key。
69. **同一筛选补第二端时，加姊妹 key 而不是复用；口径分离要跟着写清（v5.39）**：
   记忆 key 一端一个（`ky_org_filter_pc` / `ky_org_filter_m`），复用会让「PC 选了二院区，手机也跟着变」，用户不会认为这是同一个选择。
   补第二端时把三件事一起做：目录也拉（`GET /care-tasks/orgs`）、回填放在目录之后、清单请求与摘要/交班口径分开（摘要仍全天，否则同一屏两个数字各说一套）。
   「不跟筛选走」的那几处请求要在注释里点名（`size=1&overdue=true`、交班），否则下一个人优化时顺手带上参数就把口径改了。
70. **「看得见摸不着」的行要点一下即筛，但先分清「值是 0」和「没有值」（v5.40）**：
   页面已经按某个维度分组显示数字，就别让人再去下拉里自己找同一维度——行可点即筛，手势统一（同值再点清回）。
   可点判定按**真值**：`r.orgId !== undefined && r.orgId !== null`；写 `!!r.orgId` 会把 `0` 判成假，公共池那行就点不动。
   「兜底桶」与「值是 0」是两回事：`team` 为 `null` 的两行没有可筛的值所以不可点；`orgId=0` 是合法筛选值所以要可点。
   点行属于主动选择：写记忆但不弹「记忆回填」提示条。

71. **先核对再动手：「我记得没做」不等于没做（v5.41）**：
   一个方向被记为「缺」时，先 grep 代码 + 真机点一下否证它，再决定改什么；本轮「把 PC 交班按院区行点即筛补上」一核就发现 v5.33 早已做过，真正缺口在另一端的分布条。
   同一块界面要上第二端时，先看有没有可复用的渲染件（`OrgOverdueStrip` 的 `mode='home'|'page'`），别复制第二份样式与文案。
   辅助信息条只在它有意义的口径下存在（`dateMode === 'overdue'` 才拉、切走就清空），否则会留一条过期数字在屏上。
72. **把「要点一下才看得见」的数据提到概览区，但别同一屏说两遍（v5.42）**：
   一条数据被锁在「必须点某个按钮」后面时，先问它是不是「一眼就该看到」的；是就提到概览区（首页 / 摘要下面）。
   提到概览区就要给出现条件：`overdueCount > 0 && 不在该模式` —— 0 条不渲染（「合计 0 条」是噪音），进了那个模式让位给筛选用那一条。
   概览区里的点击语义是「带你去看」（切模式 + 筛它），不是「再点清回」；清回只在筛选用那一条上有。
   概览条要跟着动作重拉（接单/完成/跳过、切回非逾期模式），否则补做完的活还挂在分布上。
73. **「看得见点不动」的数字要么给它一个身份，要么别画出来（v5.43）**：
   兜底桶（未派单 / 执行人未编班组）不是维度值，塞进维度的下拉只会筛出空表；给它们**独立字段**（`bucket`）+ **独立筛选参数**（`assignee`），别让前端靠文案认行。
   新增筛选参数时，凡是「与既有参数语义互斥」的，一律 400 点名原因，不做静默覆盖——静默覆盖会让人以为筛选生效了。
   页面上某个数字点进去的清单条数必须与那个数字同源（共用目录、共用 where），两套口径就是下一个 bug。
   契约里承诺过的东西（CSV 尾注写 `班组=…`）要么实现要么改契约，别留着当装饰。
74. **批量操作要么全成、要么一条都不动，并点名卡住的那一条（v5.44）**：
   - 「全或无」只有写成事务才算数。前端弹窗里那句承诺只是话术，真正的保证是「服务端先把 N 条全部校验完，再一次写入，整个方法 `@Transactional`」。
   - 批量失败必须点名。只说「批量派单失败」等于让管理员去翻 N 条自己找：「任务 #1357（照护冒烟老人）已经有执行人（王护理）」这种话才叫报错。
   - 批量不做幂等，重复派就等于错。单条派单可以靠幂等键吞掉重复，批量派单重复执行等于「把人派两次」，必须 400 说清，不能静默覆盖。
   - 批量写顺带的副作用要写进响应，别让它默默发生：批量派单会把「没院区的任务」跟着执行人落院区，那就必须回 `orgMoved` 条数、并在提示里说出来。

75. **明知会 400 的操作，先在前端把按钮关掉（v5.45）**：
   - 服务端拦得住不等于前端可以不拦。用户点下去、等一个请求、再读一条报错，这中间的时间是白花的——能预判的错，就挡在按钮上（置灰 + 红字说清为什么）。
   - 前端拦住 ≠ 信任前端。同一个判断在服务端再算一遍，两处都要有：前端负责少发无谓请求，服务端负责不能信任的都重算。
   - 「全选」要按能不能做来选，不能按「这一页有什么」来选。表格自带的全页全选会把不能操作的（已完成 / 已跳过 / 已有执行人）一起勾上；批量操作的全选必须只勾「这一页里做得动的」。
   - 批量条别用默认 `nowrap`。控件一多、窗口一窄，flex 会把下拉压成几十像素，值都读不全；至少要 `flex-wrap` + 给关键控件 `min-width`。
76. **记忆类偏好只记 id，回来让目录裁决（v5.46）**：
   - 本地只存「一个合法标识」（id / 单个枚举值），不存展示文本。名字、标题这类会变的东西一律用当前目录现拼，否则改名之后界面挂着旧名。
   - 回填前必须拿服务端目录核一遍：核不上就丢弃并清 key。目录是空数组（这次没拉到）时**不动**记忆值——那不是「没了」，是「没问到」。
   - 自动填的东西必须可见：预填了下拉就在旁边给一行灰字说清「已沿用上次：X」，用户改选后换成「上次派给：X」。悄悄填是事故，不是贴心。
   - 只在操作**成功**后写记忆。失败也写，等于把一次被拒的尝试变成下次的默认。
   - 记忆只省「重复输入」，不省「确认」。整批全或无的操作，快一步可以，跳过确认不行。
77. **记忆按语境分桶，别让一个值跨语境互相覆盖（v5.47）**：
   - 同一个界面有多个「语境」（院区、班组、角色）时，记忆要按语境分桶存（`{bucket: value}`），不许一个全局值打天下——否则在 A 语境设的值会在 B 语境被当成默认。
   - 桶 key 直接用当前筛选值（`all` / `0` / 具体 id），不另造一套编码；一个桶只留最后一次成功的那一个，不做「多个常用候选」。
   - 分桶之后界面文案要带语境（「（本院区）」），否则用户分不清这个默认是全局的还是本院的。
   - 老格式（单值）读出来按默认桶（`all`）迁移，别丢也别猜；清理也按桶粒度做，一个桶的人没了只清那个桶。

78. **目录里能多带一个字段，就别让前端去拼（v5.48）**：
   - 下拉要按「院区」「班组」这类维度分组时，先把维度值放进目录响应（`teamName` 就是这么来的），别让前端从展示文案里反解——文案一改，分组就散。
   - 展示用的字段要写明「只展示、不校验」：`teamName` 不参与派单校验，谁也别拿它当权限或路由依据。
   - 分组要有稳定顺序：本院区 → 其他院区按 id → 未绑定最后；组内「有班组」在前、「没编班组」垫底、同班组按 id。顺序不定，用户每次看到的不一样。
   - 一处文案只能有一个来源：下拉选项、「上次派给」的灰字/按钮/toast 共用同一个 `execLabel()`，否则同一个人的称呼会同时出现两三种写法。
   - 同一个下拉在两个地方出现（批量条、新建任务），就用同一份分组 computed，不要各自维护一份模板。

79. **勾选是动作，不能自己冒出来（v5.49）**：
   - 靠「点一下某行」触发的批量勾选，只认这一次点击：置一次性标志、用掉即清；下拉选择、URL 回填、刷新、换筛选一律不自动勾。
   - 勾选前先 `await nextTick()`：清单刚换数据时表格还没渲染完，`toggleRowSelection` 会勾到上一页的行上。
   - 只勾「派得动」的行（待执行 + 未派人），别把已完成 / 已跳过 / 已有执行人一起勾上，否则整批必 400。
   - 空集要说话：一条都勾不到时给文字提示（可能被筛选或条数上限挡住），不要静默。
   - 清回筛选、请求失败都要把标志一起清掉；省掉的是「勾选」，不是「确认弹窗」。
80. **两个数字对不上，先查口径、别改数字（v5.50）**：
   - 交班小结是全天台账、全租户口径，**不跟**老人 / 状态筛选走；任务清单叠着全部筛选。两处同名的「待执行」本来就不是一回事。
   - 界面上必须把「还在生效的筛选」点名（老人 / 院区 / 状态 / 日期），否则用户只会看到「数字对不上」。
   - 说明口径的文案只解释、不改筛选、不动数字；要真看全量，让用户自己清筛选。
   - 这类说明行允许换行（`flex:1` + `line-height` + `word-break`），别在窄屏上挤成一条竖线。
81. **「自动带上」的东西要说来源、要能原样还原（v5.51）**：
   - 点某个行会顺手改另一个筛选（如状态置「待执行」）时，先记住改之前的值；离开该行时没被用户动过就还原。
   - 「还原」要先比对现值：用户中间自己改过，就别把他的手改覆盖掉。
   - 在后端已固定口径的模式下（如逾期模式状态恒为待执行、控件禁用）不要再改那个筛选，改了无效还会跟还原打架。
   - 自动改的筛选必须在小标签 / toast 里点名来源（「随「未派单」自动带上，清回会还原」），否则用户以为筛选自己变了。
82. **「本页做完」不等于「全做完」（v5.52）**：
   - 单页有上限（这里 100 行）时，批量勾选要跟「桶里的总数」对一下，少勾了就在提示里报出总数与本页条数。
   - 只在两边口径一致时说这个数：交班是全租户口径，一旦有老人 / 院区 / 状态收窄，就别拿它的数字跟被筛小的清单相减。
   - 相等、或总数取不到，都不加这句——不制造无意义的噪音。
83. **别让用户替系统记状态（v5.53）**：
   - 提示里出现「再点一次那个开关继续」时，先看看能不能让清单原地不动、直接把他该点的那个按钮点名出来。
   - 开关类控件（点了就清回）不能被当成「下一步」的入口；接力要落在「不改筛选」上。
   - 提示里的数字必须是重载之后的真实值，跟按钮文案里的数字对得上。
84. **记忆只记视角，不记副作用（v5.54）**：
   - 记住「看哪个维度」可以，记住「点了之后顺带发生了什么」不行：回填不是点击，勾选、跳转、自动带上的筛选都不许回放。
   - 记忆回填必须能说出来并一键清回（与班组 / 院区共用同一条提示条，多条会打架）。
   - 记住的值要能核：没有服务端目录可核就用白名单，认不上就丢弃并清 key，别让脏值每次刷新都读一遍。
   - 与别的维度互斥时，记住的那一方优先，另一方本次让位（不是把它的记忆删掉）。
85. **单页上限要在每一端都报数（v5.55）**：
   - 哪一端有单页上限（这里 PC 100 行、移动端 100 条、逾期 200 条），就要在那一端把「本页几条 / 这一桶共几条」写出来，别只在 PC 说。
   - 报数不等于替人翻页：只写「先做完这一页、刷新一下再看下一批」；自动接力 / 自动刷新 / 清筛选这些动作，哪个端有入口就在哪个端做。
   - 提示要点名哪几个数字「只数这一页」（摘要格那类局部小计数），否则同一屏两个数字各说一套会被当成 bug。
   - 分页口径是常态信息，别借用告警色（浅蓝中性，橙色留给逾期）。
86. **同一个数字只许有一种说法（v5.56）**：
   - 同一屏里两处都在报同一件事（比如「逾期多少条」），一处写本页、一处写全量，就是在制造 bug 报告；要么统一，要么把「本页 / 全部」写出来。
   - 报数的提示与讲口径的提示分色分工：口径用告警色，条数用中性浅蓝；别让两类信息共用一种颜色。
   - 之前定过「这一端不叠这条提示」的硬约束，如果要改，就在新版本里明写「这是有意修订、改的是哪一句」，别悄悄改。
   - 上限是每端各自的（PC 100 行、移动端 200 条），报数文案里的上限也要跟着换，别抄别端。
87. **首页报总数、清单只给一页时，两头都要说清同一件事（v5.57）**：
   - 概览写全量、点进去只给一页，是最容易漏的一处：用户看到 207，进去只有 100，中间那截没人解释。首页这块也要报「点进去只看到前 N 行、共几条、什么顺序」。
   - **「刷新看下一批」是假话，别写**。列表固定 `page=1` 时，刷新只会回到同一段前 N 条；能让人看到后面的唯一机制是「补完即退出该口径」（逾期 = 待执行），所以只说「补完一条就少一条，刷新后后面的会顶上来」。
   - 首页数字必须和清单 `total` 同口径同值；换成别的统计（含跳过、含已删、含别的租户）就会出现「首页 207、清单 206」，那是 bug 报告。
   - 上限提示要跟着端换：PC「前 100 行」、移动端「前 200 条」，别抄另一端。
88. **提示里的「下一步动作」必须跟当前交互一致，过时的写法算残留 bug（v5.58）**：
   - 交互一改（比如「再点这一行」从「继续」变成「清回」），所有指向旧动作的引导文案要一起改，否则提示会把人往反方向推。
   - 判断标准很简单：照提示做完那一步，结果是「继续」还是「清回」？不一致就改，或者删掉那半句。
   - 触发条件（谁才会看到这条提示）不要跟着文案一起改；只改「怎么做」这半句。
89. **「谁定的」要落库，瞬态字段只能答「这一次」（v5.59）**：
   - 派生值一旦写成业务列（等级、风险档、结论），来源就必须同列落库：`level` 与 `level_source`（`AUTO`/`MANUAL`/`NULL`＝老记录）一起写，否则列表里那行自动算出来的数字后面永远只能显示「人工填写」。
   - 瞬态字段（`@TableField(exist=false)`）只许回答「刚发生的那一次」（比如 `levelAuto` 给创建响应回显），不许拿来判断历史行——历史行是重新查库拿到的，瞬态早没了。
   - 「没标记来源」的老数据要单独一态写出来（本项目写「未标记来源（V11 之前的历史记录）」），**不许猜**它是算的还是人填的，也不许回填写库。
   - 自动判定必须让路给人：人工填了就不覆盖、也不把它算成 `AUTO`。
   - 派生值跨表同步（如评估等级 → 档案 `care_level`）在口径没说清之前一律不做——两个口径混用会悄悄改掉别人的照护计划。
90. **金额类流水表：唯一键裸键、无 `deleted_at`、状态机只写第一态（v5.60）**：
   - 账单/收款这类表天生是流水，纠错只能「新增更正记录」，所以**不建 `deleted_at`**；不建 `deleted_at` 也就没有生成列活跃分支，唯一键直接写业务列裸键（本项目 `fee_bills` 的白名单在 §3.5 里）。
   - 唯一键列必须 `NOT NULL`（`R2` 会逐列扫）；时间列一律 `DATETIME(3)`（`R5`）；建完表当轮就把自检 `R0` 的表数断言 + 合计注释与 README/方案/00-context 的「当前表数」一起改，别留两套数字。
   - 账期/单号这类「人对账用」的键要做成**人能读的固定格式**（本项目 `FY{YYYYMM}-E{elderId}`），并且同维度重复请求返回**既有那条 + 一个 `repeat` 标志**，不许 409、也不许静默重插。
   - 金额只能由服务端按明细求和写入（`amount` = Σ `items.amount`），界面只显示、不算账；价目口径写在常量里并**原样回给界面**（`priceRule`），机构确认后换表再改。
   - 金额类写端点**不复用**「有某个权限点就豁免范围」的老分支：范围一律按 `DataScope.allows` 判，跨院区的钱不许看见。

91. **汇总端点与列表共用一份 where 与一份范围判定，范围别写进 SQL（v5.61）**：
   - 「这个月出了多少」这种汇总，最容易图省事把 `DataScope` 拼进 SQL 的 `where`——那就会多出第二套范围口径，迟早出现「列表看不见、汇总算进去」。做法固定：SQL 只按业务维度（账期）捞本租户的行，逐条过 Java 的 `DataScope.allows`，与列表 / 详情同一份判定。
   - 未来的账期能查、结果是 0（200 + 空分组）：**查不等于出账**，不要用「未来月份 400」把查询也一起挡掉；要拦的是出账口子那边「晚于当前月」。
   - 归属判不了的行（档案已删、账还在）单独计数（本项目 `orphanBills`），**不进合计、也不进任何分组**。少算一张，比把这张账摊到别的院区去便宜。
   - 金额统一 `setScale(2, HALF_UP)` 后再回 JSON 数字；分组排序定死（主维度金额倒序、兜底桶永远最后），前端不再二次排。
   - 前端接入这类汇总一律「拉不到就整条不出」：403 与网络失败都只降级一句，不把首页主数字带红。

92. **白标包只有一条出海口，版本号只认 `cache_epochs`，判状态别用 `instanceof Number`（v5.62）**：
   - `themeVersion` 不是新字段、也不是自增主键：它就是 `CacheEpochService.epochOf(tenantId, "brand")` 的代际号，`PUT` 与业务写入**同事务 bump**。想加「某个配置生效了没有」的观测，读这个号，别再建一张版本表。
   - 匿名 `GET /brand/bootstrap` 与登录后 `GET /brand` **必须回同一个包、同一个版本**——两套白标是这类纵切最容易出的错，冒烟 B10/B45 就是钉这条的。
   - 判「租户是否启用」这类布尔位，**不要用 `instanceof Number`**：`tenants.status` 是 `tinyint(1)`，MySQL JDBC 默认映射成 `Boolean`，`instanceof Number` 恒 false（本项目真踩过：所有合法租户都被判停用、bootstrap 永远回默认包）。统一走 `truthy(Object)`（Boolean / Number 都认）。
   - 匿名端点一律「四态同构」：不存在 / 已停用 / 已删 / 编码非法都给**同一个**错误码与同一段文案，不许让攻击者用响应差异枚举租户。
   - 主题注入只做「枚举 → 值」的映射（`themeTokens.ts`），色阶、对比度、语义色**一律服务端算**；前端不复算第二套。
   - 颜色类 token 必须成套给：只给 `--ky-brand` 不够，卡片 / 底 / 字 / 阴影要各自有 token（本项目 `--ky-card` 就是漏了这一格，暗色模式白卡浅字几乎读不出）。
   - 限流窗口是固定 60s 而不是滑动：脚本打 burst 后必须等一整窗（62s）再验匿名用例，否则后面的用例只能拿到 429——既会假红，也会让「两侧都 429」的用例假绿。

93. **默认品牌色是「三处同步」的常量，不是一处（v5.64）**：
   - 改默认主色必须同时改三处：`BrandService.DEFAULT_PRIMARY`（服务端算对比度与色阶）、`main.css :root` 的 `--ky-brand`（首屏 / 离线兜底）、`brand-smoke.ps1` 的 `-DefaultPrimary`（B 组 54 条断言按它写）。改两处漏一处，冒烟必红或出现「兜底色与接口色两套」。
   - 语义色（`SEMANTIC_BASE` 的 success / warning / danger / **info**）不是品牌色，换品牌时**不动**；平台平面的紫色 `#7a5af8` 是平台 / 租户身份区分，也不是遗留。
   - 品牌包缓存 **TTL 60s**：改完立刻刷新会看到「侧栏已换、主体旧底」的混合态（`--ky-bg` 已是新值、`body` 背景仍按旧值渲染一版），等 ≤60s 或再刷一次即一致——别当渲染 bug 查。
   - 暗色只能改品牌包 `darkMode` + 刷新（并等缓存过期）来验：手改 `dataset.theme` 不会让 `themeTokens.ts` 重算（dark 分支只在取包时算）。

94. **表格观感先做全局 CSS 规范，不先换库（v5.65）**：
   - 「表格不好看」先量三件事：行高（主表 44 / 表头 48）、表头底色与字重（暖浅底 + 600）、行内按钮个数。这三件事决定八成观感，与组件库无关。
   - 统一样式只写一处（`frontend-web/src/styles/main.css` 末尾），靠 `--ky-*` 令牌取值，暗色只换值不换规则；**不要**在各页 `.vue` 里复制 `::v-deep` 的表格样式。
   - 斑马纹要压 Element Plus 的 `--el-fill-color-lighter`（它比 `--el-table-row-hover-bg-color` 更早生效），用 `!important` 并注明原因。
   - `size="small"` 必须单独降档（34 / 40），否则抽屉子表会跟主表一样高。
   - 换表格库（`vxe-table` 等）是最后手段：20+ 页面的插槽与 `fixed` 要逐页改，还会引入第二套组件依赖；先 CSS 后评估。
   - 全局覆盖上线后，模板层改动落地时要补一次全链 + 真机三页回归（自定义行样式、合计条、固定列最容易被踩）。

95. **账单纠错走「负数红冲单」，唯一键必须把 version 纳入（v5.66）**：
   - 同一账期要保持「1 张正单 + N 张冲正单」，MySQL 没有部分唯一索引 → 唯一键只能是 `(tenant_id, elder_id, period, version)`；只留 `(tenant_id, elder_id, period)` 等于钉死「一期一张」，冲正单插不进去。
   - `CANCELLED` 只由冲正产生，**不开放草稿作废**：作废却不补负数单，合计会虚高；`SETTLED` 因无收款回款流程不开放转移。
   - 出账幂等的 `findOne` 必须带 `version = 1` 过滤，否则会命中同账期的冲正单，把幂等判成「已出过账」。
   - 无 body 的 POST 别用 `@RequestBody(required=false)`：客户端带 `application/x-www-form-urlencoded` 时照样抛 `HttpMediaTypeNotSupportedException` → **500**；用 `@RequestParam(required=false)` 走 query。
   - 冒烟断言不能写「某档合计归 0」——库里有一张残留同档账单就永远红；写成「该档合计比冲正前少被冲金额」这类差额断言，才不依赖库的残留状态。

96. **只读聚合不写审计，写操作才留痕（v5.67）**：
   - `@Audit` 只留给会改动数据的端点。列表、汇总、报表这类只读动作挂在 `@Audit` 上，用户每刷新一次就落一行，等于用浏览行为淹没审计表（实测 v5.61–v5.66 攒了 118 行 `bill.summary`）。
   - 三条判据：数据能否由业务表复算核对（能 → 不审）、埋点是否会被刷新／轮询触发（会 → 不审）、是否承担「谁改了什么」的留痕职责（不承担 → 不审）。
   - **例外是导出**（v4.8 / v4.9 的 CSV 导出写审计）：导出把数据带出系统，属「数据外流」，保留。
   - 确需追踪「谁看了什么」，按 (账号, 天, 目标) 去重后再写一行，别原样每调一行。

97. **迁移清单必须覆盖到最新版，判「已生效」用探针而不是「跑过没」（v5.68）**：
   - `dev-up.ps1` 的迁移清单漏版本，只会在「已有库」上一切正常、在「新机器从零建库」时炸；冒烟连的是已有库，测不出这类缺口。加迁移必须同步清单。
   - MySQL 8 没有 `ADD COLUMN IF NOT EXISTS`：给每份迁移配探针——`col:表.列`（加列）、`tab:表`（建表）、`data:<SQL>`（回填）、`auto`（纯 `CREATE TABLE` 全存在）。探针答的是「是否已生效」，对历史库和新库同时成立。
   - 回填类迁移自己必须幂等（V8 靠 `WHERE grant_source='MANUAL'` 收敛），探针只是省一次执行。
   - seed 用固定 id/code 插入，对已有数据的库重跑必撞主键：`Duplicate entry` 记 skip 继续，其他错误必须抛；只补迁移时用 `-SkipSeeds`。
   - 验收口径：建同名空库跑一趟（`MYSQL_DATABASE=<new>`），再与主库比 `information_schema` 的 (表,列) 与 (表,索引) 集合，差异必须为 0。

98. **「库里有脏数据」先分清软删与残留；命名类改名别在视图批次里插一脚（v5.69）**：
   - `beds` / `elderly_profiles` 这类表 `DELETE` 走软删（`deleted_at` 置值、行留着）。查「残留」必须带 `deleted_at is null`，否则会把所有历史删过的行都当成没清干净——v5.68 那一轮就是这么误判了 20 张 `RB-` 床位。
   - 冒烟收尾的清理断言写成「未软删 0 张」，不要写成「表里没有 `RB-` 行」。
   - 命名类改名（`snapshotBuckets` → `coveredBuckets`）在视图文件被另一 agent 改的时候不要动：一次改名要同批改契约、`types.ts`、`.vue` 模板与冒烟断言，收益只是名字。
   - Flyway 保持关闭，迁移唯一入口是 `dev-up.ps1`（v5.68 已能幂等建到 V13）。接回要先给空 `flyway_schema_history` 的老库做 baseline，单开一版做，不夹带。

99. **幂等查询别写死版本号：认「当前有效的那张」，不认「第 1 张」（v5.70）**：
   - 一张单据被作废（`CANCELLED`）后，行还在、版本号也没变。如果幂等查询按 `version = 1` 命中，就会把已作废的那张当结果返回——用户连点两次「出账」，第二次拿到的是废单。
   - 正确写法：`correction_of` 为空 + 状态不是 `CANCELLED` + `order by version desc limit 1`，即「该账期当前有效的那张正单」。
   - 重出的新版本沿用同一唯一键的多版本设计（`(tenant, elder, period, version)`），单号用后缀区分种类：正单重出 `-C{version}`、负数冲正 `-R{version}`，第 1 版不动历史格式。
   - 冒烟必须覆盖整条链：出账 → 冲正 → 重出 → 再点一次（幂等）→ 再冲正。只测「冲正后返回 400」发现不了这个缺陷。

100. **兜底要落在「能被查」的地方，日志不算（v5.71）**：
   - 审计写库失败只 `log.warn` 等于没兜底：日志会轮转，而写库失败恰恰发生在最需要审计的时刻（库被锁、DDL 在跑、连接断）。
   - 正确做法：先落盘（append-only 文件，一行一条 JSON，字段与目标表列同名 + `at` + `dbError`），再打日志；落盘也失败才 `log.error` 并写明「这条将丢失」。
   - 读取端点直接读文件、不读库——库不可用时这个窗口必须还能用；且它自己不写审计，否则会反复触发同一条失败路径。
   - 兜底文件只追加、不自动回灌：回灌会抹掉「库里原本没有这条」这件事，且没有幂等键，重放就是重复。
   - 造「写库失败」的冒烟手法：临时 `RENAME TABLE`，`finally` 改回来，并在脚本开头做自愈（上一次崩在中间不会把表名留在改过的状态）。
101. **「当前视图」的计数一律改，历史记录一律不动（v5.72）**：
   - 工具说明、命令速查、本文件里的脚本清单与闸门条款属当前视图——它回答「现在怎么跑、该看到多少条」。数字错了，下一个人会按错的数字判断「是不是漏跑了」。
   - 版本条目、README 各版落地说明、`docs/维护日志.md` 里的数字是当时的实测值，属历史记录，保留原样，不回头改。
   - 判断依据：这句话是描述「现在怎么跑」，还是记录「那次跑出了什么」。
   - 加冒烟组/加用例的同一批里，把上面这些当前视图的条数与组号一起改掉，别留到下一版；组号会因「插在中间」而整体后移（`audit-dropped` 插进 bills 与 brand 之间，brand 就从第 16 变成第 17）。

102. **表格观感只改 `main.css`，斑马纹不靠模板 `stripe`（v5.73）**：
   - 页面写了 `stripe` 的表走 EP 的 `el-table__row--striped`；没写的走 `main.css` 里 `tr:nth-child(even)` 的兜底。两条并列才全站一致，别再要求模板逐页加属性。
   - 验「有没有斑马纹」必须读 `td.el-table__cell` 的 `background-color`（应为 `rgb(253,251,248)`）；`tr` 的背景永远是卡片白，读它必然误判「没有」。
   - 行高不受 CSS 控制的部分来自内容换行：操作列按钮一多就撑高整行（档案页 4 个按钮 → 67，当日任务 3 个 → 49）。要压行高只能收按钮或加宽列，属模板改动，归 UI 批次。
   - 固定列 / 树形 / 展开行的表不适用行序兜底，必须显式 `stripe`。

103. **班组是「人的属性」，别急着给它建表（v5.74）**：
   - 现状：`users.team_name`（V10，`VARCHAR(32)`，null = 未编班组）；目录＝执行侧账号去重；筛选＝`resolveTeam` → `executor_id in (...)`。它不参与权限与数据范围判定。
   - 判定口径：班组没有「独立身份」，只在报表与派单时给人分组用。建独立表要 V14 + 目录端点 + 账号页 + 存量回填，收益只有「改名改一处」——**已裁决不建**，代价是重命名要逐人改。
   - 跨班组接手＝改派，不引入「交接确认单」；未接走的任务留在原执行人名下并进逾期清单。这是口径，不是缺陷。
   - 「摘要/小结跟不跟筛选」一律**不跟**：筛选只收窄清单，全天口径的数字不能因为换筛选变小。移动端 v5.34 已按此落地。

104. **会变红的指标别塞进健康默认组，用独立只读端点（v5.75）**：Spring Boot 4 的 `/actuator/health` 默认组是「所有 contributor 的并集」，`management.endpoint.health.group.default.exclude: <指标>` 配了不生效（38090 临时实例实测仍 503）。任何「自身会 DOWN」的指标（审计落盘条数这类）只要注册进健康体系，就会把整体健康拖成 503、连累所有以 health 判就绪的脚本与探针，而它 DOWN 并不代表服务不可用。做法:用 `@Component` + `@Endpoint(id="audit-dropped")` + 单个 `@ReadOperation` 返回 `WebEndpointResponse`（干净 200 / 有事 503），`management.endpoints.web.exposure.include` 加 `audit-dropped` 暴露；`/actuator/health` 只反映真正的就绪状态。端点免登录，body 只回文件名（`fileName`）不回绝对路径，并给 `lastAt`（v5.76）。另记一个坑：actuator 端点回的 `Content-Type` 不带 charset，PowerShell 的 `Invoke-WebRequest.Content` 是 `byte[]`，脚本里 `ConvertFrom-Json` 前要先按 UTF-8 解码。

105. **落盘审计靠人回灌，判据是 `(trace_id, action)`（v5.77）**：`logs/audit-dropped.jsonl` 的行没有唯一键（`audit_logs.id` 是库里自增的，写不进去那一刻还没生成），自动重放会造重复审计，所以回灌只由人触发：`POST /api/v1/platform/audit-dropped/replay?dryRun=false`（平台通道，审计动作 `platform.audit.replay`）。幂等判据 `select count(*) from audit_logs where trace_id = ? and action = ?`：已有 → 跳过并归档；**没有 `traceId` 的行一律不回灌、留在文件里等人工判**，不要为了「把文件清干净」硬塞一个 trace。处理掉的行必须从主文件移出并追加进 `<主文件>.replayed.jsonl`（按同键去重）——不移出的话 `lines > 0` 会让 `/actuator/audit-dropped` 永远 503，库已补全而告警报缺口。`created_at` 用落盘行的 `at`（UTC→本地时区）而不是回灌时刻，`retain_until` 同 `kangyang.audit.retain-years`。另：本项目**不带 Jackson**（Boot 4 的 JSON 栈与旧包名不兼容），新代码禁止 `import com.fasterxml.jackson.*`，要解析就手写。

106. **账单要「出账」才发现它发出去了，出账不推 `SETTLED`（v5.79）**：`generate` 只算价、写 `DRAFT`；`ISSUED` 由 `POST /api/v1/elders/{id}/bills/{billId}/issue` 写入，同时记 `fee_bills.issued_at`（V14）。不要拿 `generated_at` 当出账时间，也不要在 `generate` 里顺手置 `ISSUED`——两个动作是给两种业务场景的（先算后发）。幂等靠状态而不是 `@Idempotent`：`ISSUED` 再点回同一张 + `repeat=true` 且**不改写 `issued_at`**；`CANCELLED`／`SETTLED` → 400（要改就重新出账成下一版）。`SETTLED` 只能由 vB 的收款动作推进，出账不许一步到头；汇总 `statusNote` 在 vC 才换措辞。审计动作名是 `elder.bill.issue`（跟资源，不跟 §4.92 草稿里的 `bill.issue`）。

107. **收款要「先认重复、再判状态」，有效收款不带冲回单（v5.80）**：`payments` 的去重键是 `voucher_key`（`V:{回单号}`／`CASH-{billId}-{nanoTime}`），不是可空的 `voucher_no`——自检 R2 禁止唯一索引里放可空列，可空列进唯一索引是假防线。判「这笔请求是不是同一笔钱」必须排在状态判据**之前**：同号同额 → `repeat=true` 回原记录（哪怕账单已 `SETTLED`），否则收满那一刻的重复点击会收到「已结清」。判「有效收款」一律带 `status='RECORDED' and reversal_of is null`，冲回单（负数）不许进合计，否则「冲回一笔 + 重收一笔」互相抵成 0。钱够 → 账单自动 `SETTLED`；冲回后掉下 → 退回 `ISSUED` 且**不改写 `issued_at`**（出账时刻是历史事实）。冲正账单前必须先冲钱（`FeeService.reverse()` 的门），账单不许出现「已欠 0 却还收着钱」。汇总拆「已出账／已收」两数是 vC，不许提前假装拆了。
108. **汇总要回三个数，已收只算「有效收款」，未收由后端算（v5.81）**：`GET /bills/summary` 的 `amount` 是**应收**，别当已收用；`receivedAmount` 的口径必须与 `PaymentService#receivedOf` 一字不差（`status='RECORDED' and reversal_of is null`），冲回单不许进合计；`outstandingAmount` 由后端算好再回，**界面不许自己拿应收减已收**——两处各减一次早晚分叉。分组行（`byOrg`／`byCareLevel`）也必须各带 `received` 且相加等于顶层，只拆顶层不拆分组等于让人自己猜哪个桶收了钱。孤儿账单（档案已删、账还在）的钱既不进应收也不进已收，`statusNote` 必须写明——它会让已收比银行流水少，不能让人拿它直接当收银对账单。
109. **导出必须复用同一个计算，不许另写一套聚合（v5.82）**：`GET /bills/summary/export` 直接调 `summary()` 再摊平。导出另写聚合的结局是「页面 3900、文件 3900.01」，一旦发生这张表就没人信了。金额一律两位小数、**不加千分位**（带千分位的会被 Excel 当文本，求和全变 0），负数原样带负号。表头区必须把口径／范围／孤儿张数带进文件——文件离开页面就没人提醒了，只拿到 CSV 的人也该知道孤儿账单的钱既不在应收也不在已收。审计划线：只读查询不写审计，**导出写**（`bill.summary.export`），线划在「带走」上。

110. **一张单三种样子要都列出来，已收的口径只有一条 SQL（v5.83）**：收款流水里 `kind` 三态——`有效收款`（`RECORDED` 且 `reversal_of` 为空，**只有它算已收**）、`已冲回`（原单 `REVERSED`，钱已退回）、`冲回单`（`reversal_of` 指向原单的负数凭证，把原单置成已冲回、自己不参与已收）。**不许再写「净收 = 已收 − 冲回单」这类二次相减**：被冲回的原单早已退出有效收款，再减一次冲回单就是把同一笔退款减两遍（本版第一稿实测输出 −2000、汇总 0，已删该字段）。`byMethod` 只算有效收款；孤儿账单上的钱单列 `orphanCount`／`orphanAmount` 不进任何合计；明细超上限只截 `list`，**合计永远按全量算**。导出复用同一个 `flow()`，不另写聚合；审计划线仍是「只读不写、导出写」。

111. **分组合计必须自己会核对（各桶相加等于顶层）（v5.84）**：`Flow#byOrg` 的各桶只累加有效收款，`orgId` 为空的一桶是租户公共池、排最后，其余按金额倒序、同额按名称定序（与汇总 `byOrg` 同一套排法，两处不许各排一套）。**各桶 `amount` 相加必须等于 `recordedAmount`、`count` 相加等于 `recordedCount`**——这是能写进冒烟的恒等式，不是「应该差不多」。孤儿账单上的钱不进这个分组（已在 `orphanCount`），否则同一笔钱报两次、且它没有院区可归。另：删掉一个字段时**连注释里的公式一起删**（v5.83 删了 `netAmount`、javadoc 却留到 v5.84 才发现，下一个人照着注释改就会把错误改回来）。

112. **跑红的那一条要当场说出来，日志目录别记错（v5.85）**：`all-smoke.ps1` 每组输出本来就落盘到**项目根**的 `work\tmp\chain_v53_<组>.log`（不是 `kangyang-saas\work\tmp`）——找日志先确认目录，别把「没找到」当成「没落盘」。某组跑红时必须在汇总行后回显该组 FAIL 行（最多 8 条，余下提示看日志）与日志路径；该组没有 FAIL 行（进程崩了）就回显末三行并明说「没有 FAIL 行可回显」，不许装成有失败用例、也不许输出一片空白。回显逻辑放 `scripts\_smoke-common.ps1` 并被单测点源验证——**为了能测把逻辑复制进测试，测的就不是真代码**。同名日志会被下一次全链覆盖，所以偶发红必须当场留住证据。

150. **一个导出函数顺手调错入口，等于静默少给数据（v7.12）**：给已带分页的只读台账写／改导出时守四条：① **「全量」要自己说明从哪来**——`flowCsv` 一直调 `flow(2 参)`，而 2 参委托到 4 参、4 参会把 `list` 裁到 `DEFAULT_FLOW_PAGE`（200）：分页前是隐性截断、分页后更隐蔽，5 行的小样本永远测不出来，真到 300 行才有人发现文件少了三分之一；导出必须直取不过滤分页的全量入口（`buildFlow`），不是「顺手最近的那个」；② **给 record 加字段，同步所有构造调用**——`Flow` 加 `operator`／`byOperator` 后，分页重组与 `flowCsv` 里每一处 `new Flow(...)` 都得按新顺序补齐，漏一处编译就红（v7.10 已栽过一次）；③ **孪生端点的桶名要对齐**——收款侧 `byOperator` 与退款侧同名同义，不另起 `operators` 之类；前端两个页面共用一套展示逻辑，名字不一致就得写两套；④ **老签名保留并委托，不删入口**——`flow(2 参)`／`flow(4 参)` 留着逐级委托到新的 5 参，别处调用照旧编译，加参数不等于换入口。

151. **给汇总再加一维分组，先问它能不能加回顶层那个数（v7.13）**：`/bills/summary` 加 `byOperator` 时守五条：① **分组不许换判据**——分组的钱必须与顶层同一批凭证（`RECORDED` 且 `reversal_of` 为空），换了判据就是第四份统计，Σ 分组 ≠ 顶层，两个数当面对不上；② **「净额」与「收了多少」是两个数**——顶层 `receivedAmount` 是净额（含退款负数单），只算正数收款会让 Σ 多出退款那一截；要让人看懂「收了多少」，就单列 `refunded`（正数），`amount + refunded` 才是这个人实际收到的；③ **负向用例必须造「冲回一对」**——原单 `REVERSED` + 负数单且 `reversal_of` 非空，两条都不能进桶；只造正常收款永远测不出「把冲回单当新凭证算进去」；④ **拆 SQL 判据时别建两套**——`receivedByBill` 的 `group by` 拆成 `payLinesByBill`（取明细）+ 内存求和，原方法改为调它，一条判据两处用；顺手把「范围内」的账单 id 收进一个集合，分组只在这个集合上累加，孤儿与范围外一分不进；⑤ **直插造样本先看表的唯一键**——`fee_bills` 有 `uniq_bill_period_version`（tenant+elder+period+version），同一账期第二张单要换 `version`，否则 `ERROR 1062 Duplicate entry`（v7.13 首跑就栽在这里，还误以为是 SQL 拼错）。

153. **筛选维度在账上还是在钱上，决定它收窄哪一半（v7.15）**：v7.14 的「按人筛」只收窄钱（账单不认人），v7.15 的「按院区筛」正好相反（`org_id` 是账单上的属性），同两个端点、同一套分组，一处是「账不动、钱动」，一处是「账和钱一起动」——所以加筛选前先问一句「这个维度长在账单上还是长在钱上」，答案决定 `amount`／`billCount`／`elderCount` 要不要跟着变，别把上一版的写法顺手复用到下一版。附带四条：① **叠加筛选要能叠加到底层明细**——先院区再经手人时，「按经手人」只能算该院区凭证，否则人的钱偷偷回到全院区；② **筛不到的维度也要回显**——范围外／不存在的院区整表回 0 行、HTTP 200（对齐 `PaymentService.flow` 的 `orgFilter` 跳过写法），`orgId`／`orgName` 仍是传进来的那个，「筛错了」和「真没账」必须能分清；③ **筛后可能要单独查一次名**——筛出来的院区可能不在任何账单里，循环里收集到的名字集合不够用，`orgNamesFor(List.of(id))` 单独查；④ **补丁脚本不许在 Python 非 raw 字符串里写 PowerShell 转义**——`-split "\r?\n"` 的 `\r`／`\n` 会被 Python 先解释成真换行写进 `.ps1`，脚本断了行、断言一红一绿还查不出为什么；本仓 CSV 行尾是 `\n`，直接用 `-split [char]10`。

154. **同一类内部调用不过代理，注解就一个字都不会记（v7.16）**：给「循环里逐条发生的动作」补审计时守四条：① **先判这条路径经不经过代理**——`@Audit` 挂在代理方法上，`batchRefund` 里 `this.refund(...)` 是同类自调，切面根本不在链上；写在控制器上的注解只能保住「从 HTTP 直接进来」那一条路，批量、定时、内部编排都要另写；② **服务层补写要新造一个写作器**——不要给 `refund()` 加注解再把 Bean 自注入自己（单张退款会一次落两行，现有断言全要改）；`AuditTrail` 按当前登录人写、**不抛出**、失败落 `DroppedAuditStore`：钱已经退出去了，留痕失败不能让这一张变成 failed（那会让人重复退一次）；③ **断言要用水位法，不许用绝对值**——`count(*) -ge 4` 是拿存量护一个按批变化量，退 30 张只写 1 行照样绿；改成段前记 `max(id)`、段后断「新增行数 == 本批成功张数」，再补两条形状断言（各行单号互不相同、`resource_id` 点得回对象）——只测行数会把「同一张写 N 遍」也放过；④ **权限注解漏一个方法，等于只验 token**——拦截器对「方法上没有注解」的处理没有 else 分支、连套餐权益都跳过，于是那条端点的 403 只是纸上的；新端点逐个扫注解，补的时候顺手在冒烟加一条「低权账号 → 403」的回归，别只改代码。
52. **筛人和筛账是两回事：账单不认人，钱才认人（v7.14）**：给已经带合计的汇总加「按人筛」时守五条：① **先问这个维度在账上还是钱上**——`fee_bills` 没有经手人，筛选只能收窄收款侧（`receivedAmount`／各分组的 `received`／`byOperator`）；应收、账单张数、人数仍是范围内全量，`outstandingAmount` 随之变成「全部应收 − 此人收款」，语义变了就必须写进 `statusNote`（界面上「这人还差多少补齐」和「这人欠了多少」是两句话，混了会被当成催收名单）；② **同一份明细筛一次、多处共用**——明细先过 `filterByOperator` 再分发到「每张单净收款 / 顶层已收 / 各分组 / 按人分组」，才能保住「各处相加 = 顶层」；不筛时直接返回原 map、不复制，省一次全量拷贝也不埋「改返回值又改原始」的坑；③ **哨兵值和「不筛」必须两个值**——`__none__` 专指「没记操作人」那一桶，空串／纯空白才是「不筛」；回显里 `__none__` 原样回（前端可能拿它当 key），只有 CSV 才翻成「未记录（接口直调）」；④ **筛选在统计之前、导出跟随、`X-Report-Rows` 跟着变**——JSON 与 CSV 同一份计算，否则「页面三笔、文件五笔」；⑤ **改已有样本的账期，绝对不许全文件字符串替换**——账龄段靠 `2026-11` 造「已逾期」样本（0–30 天那张与 44 天那张），一次 `replace('2026-11','2027-01')` 把它们改成未来单，逾期桶空、催收清单空，八条断言连锁红；只能按样本名定向替换整段字面量（`'smoke-aging-D030','2026-11',...`），改一行不动一行。v7.14 真栽过。

155. **并发要锁住的不是「看一眼」，是「读回来的那一行」（v7.17）**：给「同一行可能被两个人同时改」的路径补并发保护时守四条：① **写在锁之前的那次校验只是快速失败**——真正生效的那次必须在拿到行锁之后再做一遍；② **锁后不要再 `selectById` 一次**——REPEATABLE READ 下普通 SELECT 读事务快照，同一条语句第二次调用还会被 MyBatis 一级缓存直接返回第一份对象，两种都看不见前一个事务刚提交的新状态，必须用锁定读（`select … for update`）拿最新已提交版本；③ **锁「不存在」的行不许用 `queryForObject`**——它会抛 `EmptyResultDataAccessException`，把本该 404 的分支变成 500，用 `queryForList` 后自己判空；④ **`max+1` 算出来的版本号必须能重试**——并发下两个请求会算出同一个号撞唯一键，捕获 `DuplicateKeyException` 重算再试（重算值没变就自己 +1 越过），别把并发暴露成 500。并发用例的判据要「改前必红、改后必绿」：断「恰好一路成功」+「副作用行恰好 1 条」，而不是断「有没有撞上」——撞不上这条也成立，不会变成假红。

149. **筛选要和合计一起动，不然等于没筛（v7.11）**：给已经带分桶／合计的只读台账加「按某个维度筛」时守四条：① **筛选放在统计之前**——合计、孤儿与各分桶一律按筛后范围算；只筛明细会让「点了一个人、总额没变」，读的人先怀疑筛选坏了；② **「不筛」与「某一桶」必须用两个不同的值**——空串留给「不筛」，代表「没记录」的那一桶另给固定串（`__none__`），否则前端清空筛选框时会意外落到「未记录」那一桶；③ **不存在的值回 200 + 0 笔**——筛选值是用户点出来的，点了个已无数据的名字不该 400；④ **导出必须跟随筛选**——JSON 与 CSV 走同一份计算，否则「页面 3 笔、文件 5 笔」，且导出表头要写明当前筛的是什么。
148. **同一类毛病修完一处，另一处也得修（v7.10）**：把一条规矩从一个端点搬到它的「孪生端点」时守四条：① **规矩原样搬，别顺手改**——参数名、默认值、400 文案、`hasMore` 判据一个字不改，两处各定一套等于给前端留两套记忆，出问题先怀疑默认值不一致；② **多出来的合计要一列一列列清**——孪生端点往往有更多分项（收款流水比退款多「已冲回／冲回单／净额」），漏一个就会「翻页后这个数变了」；③ **对外承诺的恒等式优先**——`receivedAmount` 必须等于汇总的已收，它跟着页码走就等于自己把对账关系打断；④ **冒烟用独立数据域隔离**——两边共用同一账期会把行数搅乱，新段自己开一个账期、段前断言 0 行，才数得清。

147. **分页只裁列表，合计不许跟着翻（v7.9）**：给一个已经摊平的台账／列表加分页时守四条：① **只裁列表**——`refundCount`／`refundAmount`／孤儿数与各分桶一律全量，翻页是呈现层的事、口径不能动（否则翻到第 2 页看到合计只剩两笔，人第一反应是「总额怎么变了」）；② **`hasMore` 别用 `list.size()==pageSize`**——整除时最后满页必然误报还有下一页，要按「已取到全量的哪个位置 + 本页实际给了几条」判；③ **参数非法回 400、翻过末尾回 200 空列表**——前者是错、后者是正常操作，报错等于让前端自己去猜边界；④ **导出不分页**——导出件要么全、要么不给半截；老入口改成委托到新方法，内部调用与导出不必改签名。

146. **责任账上不许有编出来的人（v7.8）**：给「谁干的」加一维分组时守四条：① **空值单列、不伪造**——`operator_name` 为空的退款自成一桶、值为 `null`、排最后；给它取名「未知用户」就等于在责任账上多出一个不存在的经手人，查账的人会真去查这个人；② **跟已有的桶共用一次遍历**——`byOperator` 与 `byOrg`、`byMethod` 同循环同口径，各桶相加 = 总额，别让「按人 28 笔、按院区 30 笔」这种自相矛盾出现在同一张报表里；③ **顺序要能省力**——按金额倒序（大头在前）、同额按名字定序（刷新不乱跳）、异常桶沉底；④ **展示层别补词**——CSV 明细里空操作人就留空，占位文写在说明段（「未记录（接口直调）」），不写进数据列。

145. **导出的东西是给外人看的：同一份计算、抬头写全、敏感字段不进（v7.7）**：给「看屏幕的东西」补一个「带出去的文件」时守五条：① **别另算一套**——导出方法先调读端点用的同一个方法（`billCsv` → `getOfElder`），两套计算迟早出现「页面 3900、文件 3800」，归属校验与范围过滤一起继承；② **抬头写全**——谁、哪个院区、哪个账期、状态用中文（草稿写「草稿（还没出账，不算应收）」）、钱怎么算出来的（价目原文），纸面要能自己解释，不能只留一个数字；③ **敏感字段一律不带**——身份证、手机号不进导出件（导出件会被转发、打印、拍照）；④ **不一致就在纸上承认**——明细之和与应收不符时明写「别拿它当对账依据」，别替它圆；⑤ **导出写审计、查询不写**——「这张单被带走」要能追溯，与 `/summary`、`/refunds` 同一条线。

144. **批量操作别套一个大事务，逐条退、把失败留在那一条上（v7.6）**：给「一次处理一批」补入口时守五条：① **先问这张单自己能不能独立成立**——退款是一张单一条负数收款单、一条审计、一次状态推进，跨单没有事务意义；硬套大事务＝「一张状态不对整批白退」，和更正记录的意图相反；② **失败写在行上**——`items[].error` 说清原因（「没有多收」≠「账单不存在」），不要一个「部分失败」把五十张里的两张藏起来；③ **先拦数量再动手**——超过上限直接 400，别退到一半停下留下「退了一半」的现场；④ **必填的字段不许猜**——一次退几十笔，钱怎么出去只能靠 `method` 这一栏，让它默认等于把事后对账交给运气；⑤ **「没东西可退」不是错**——空清单回 200 + 0，手滑点第二次不该报错。
143. **同一个数不要在两处各算一遍（v7.5）**：把一个「派生值」填到读端对象上时守五条：① **先找已有的算法**——净收/多收这件事 `receivedByBill` 已经在算（账龄、汇总都在用），新端点直接拿它，别在自己方法里 `sum(amount)` 再写一遍；三处各算等于三处各错；② **要加字段先看实体有没有「瞬态」的口子**——`@TableField(exist = false)` 能加字段不改表、不改 JSON 形状，老断言与前端都不动；换成新 DTO 包一层，等于让下游全部改一遍；③ **零值要显式填，别留 null**——「0 元」与「不知道」在界面上长得一样，但含义完全不同；map 里查不到就 `getOrDefault(ZERO)`，别指望前端替你把 null 当 0；④ **只有「看」的端点回填，写端别回填**——收款/退款结果体里余额本来就在（`received`/`overpaidRemaining`），再往回填一份就是两个来源；契约里写明「写端为 null」，别让前端全站读它；⑤ **加了字段要断言「条数没变」**——只加字段的版本最容易顺手造出新单（退款、冲正都可能），一条「列表条数 = 段前 + 造的单数」能把这类副作用当场抓住。
142. **同一笔钱有两种看法，就得有两张表（v7.4）**：给「已经出去的钱」单独建台账时守五条：① **别指望总表能兼任**——收款流水按账期组织、一行讲一张单这一次，分组合计只算「进账」；「这个月退出去多少」在总表里要自己加，所以单独一张表，别把两种视角硬塞进一个 record；② **金额在一个地方只留一个方向**——库里退款单是负数（要减已收），台账展示一律正数，要转就写死在构造那一行（`abs()` 或 `-amount`），别让同一个数在页面和 CSV 里一正一负；③ **两种过滤维度要能分开说**——账期是账单的、日期是钱动的时间，`period` 与 `from`/`to` 各管一头；跨月退款（11 月的单 12 月退）只在 11 月账期里，但按日期区间必须能捞到，两者都别偷懒合成一个；④ **默认看全，不要默认当前月**——台账是「已经发生的事」，不是「本期报表」，`period` 不传就别偷偷补当前月；⑤ **新表的分组要跟老表口径相反才算对**——流水 `byOrg`/`byMethod` 只算进账，台账就只算出账，各自「各桶相加 = 自己那条合计」；顺手把负数塞进流水那套分组，等于把两条恒等式一起打破。
141. **只给清单不给入口，等于把要退的钱记在纸上（v7.3）**：给「要退的钱」补写路径时守五条：① **别把退款当冲回**——冲回是「这笔收错了」（原单置 `REVERSED`、负数单 `reversal_of` 指向原单），退款是「收多了退给家属」（原单不动、负数单 `reversal_of` 为空）；混成一件事，账面净额会错，对账时「退了一笔」和「冲了一笔」再也分不开；② **能靠既有判据就别加列**——退款单天然落进「有效收款 = `RECORDED` 且 `reversal_of` 空」的合计，负数自动把已收减下来，于是多收归零、账龄清单自己少一行；加「已退」列等于给同一件事记两处状态；③ **上限要挡在写路径上**——只能退「多收」那部分（缺省全退、超退 400 并带五个数），否则退款会变成「预收退回」的后门，「没有多收的单」也要单独挡一句；④ **钱动了，状态两个方向都要推**——退到应收之下退回 `ISSUED`、退成刚好相等推 `SETTLED`；第一版只写了前一个方向，实测多收单（库里是 `ISSUED`）退完仍挂着、继续被当欠款扫（状态只由钱推，不是只往一个方向推）；⑤ **新账种要同时进流水与导出**——`kind` 加第四态、`Flow` 加笔数金额与净额、CSV 加段，三处一次改完；`byOrg`／`byMethod` 这类「只算有效收款」的分组不要顺手把负数塞进去，否则老恒等式（各桶相加 = 有效收款）当场破；净额另起一栏，写成「有效收款 − 退款」。
140. **汇总数旁边要有一份能照着办事的明细，明细的辅助维度得从明细自己的键去查（v7.2）**：`overpaid` 只报总数不够用时，补 `overpaidBills` 守四条：① **只收能落地的行**——没有档案（`elderId` 为空）的单进不了清单，就别硬塞一行「未知老人」，把它留在汇总计数里并在 `statusNote` 写明；② **清单一律不截断、不受 `topN`**——汇总 N 张、明细就 N 行（差额必须能解释，例如「没档案」），退钱漏一个就是漏一个；③ **辅助维度只按主分组查会退化成兜底串**——多收单不进 `byOrg`，院区名原来只按 `byOrg.keySet()` 查，实测把「示范养老机构-二院区」写成「院区 #4」；凡补 `orgName` 这类字段，查名集合要把**所有会产生该行的来源**并进来（去重、滤掉 null）；④ 明细进 CSV 时 `rows` 与 `X-Report-Rows` 在同一处加，空态那行不计行数——否则行数公式与文件差 1。
139. **同一份名单里补的字段，兜底写法必须与已有那张表一致（v7.1）**：给 `worstOffenders`／`dueSoon` 补 `orgId`／`orgName` 时守四条：① **兜底只有一套**——公共池固定「公共池（未指定院区）」、查不到兜「院区 #id」，与 `byOrg.name` 逐字一致，别在第二处发明第三种写法；② **能复用扫描结果就别另查库**——院区在同一轮 `orgOfElder` 里已经拿到，再加一次 `select org` 只是给自己多一个可能不同步的来源；③ **`orgId` 可空就写 `null` 不写 0**——0 是「全院」的语义，公共池不是全院；④ 列名一变要**同时改断言**：CSV 两段列名与「每行 N 个字段」必须一次改完，否则列塌陷只会在导出的文件里被人发现。
138. **交叉表要能被人拿去做决定，不是把同一批数摊得更开（v7.0）**：给「院区 × 桶」时守五条：① **单元复用已有类型**（直接塞 `AgingBucket`），桶代码/标签/顺序只有一套，界面不用学第二套、也不会出现「顶层七桶」与「交叉表七桶」对不上；② **0 也要写出来**——「我这院区 90 天以上 0 张」是结论，空单元留空白会被读成「没算」；③ **行序跟着上一张表走**（与 `byOrg` 同序、公共池最后），两张表能并排看；④ **恒等式必须能验**：每行 cells 相加 = 该行 `byOrg` 合计、所有行相加 = 七桶之和，两条都进冒烟，否则交叉表会自己造数；⑤ 交叉表是**全量聚合**，别让它受 `topN` 影响——截断只属于「清单」，不属于「切面」。另：导出时交叉行沿用同一张汇总表 8 列（`桶`=代码、`名称`=院区名），行数恒为「院区数 × 7」，`X-Report-Rows` 同一次改完。
137. **两个方向相反的清单不要共用一套截断与字段（v6.9）**：账龄里「催收清单」按逾期天数降序、取前 `topN`；「到期提醒」按剩余天数升序、**不截断**。四条：① 字段语义反向就别合一个 record（`daysPastDue` 越大越急、`daysUntilDue` 越大越不急），宁可多一个类型，否则界面上迟早读反；② **截断与否要按「漏掉的代价」定**——欠最久的 20 个够打电话，7 天内到期的截断等于漏人，`topN=1` 时清单 1 条、提醒仍全量，两边各写一条断言压住；③ 「不截断」要写进 CSV 段头，文件转出去之后段头就是那句话的载体；④ 两个清单要能证明互不重叠（同一次扫描里靠桶判定分流），`offenderBills` 不因加提醒而变。另：本版顺手修掉 v6.8 漏改的 `buckets` `minItems/maxItems`（5 → 7）——拆档改数量时，契约里的数量约束和 enum 必须同一次改完。
136. **分档线要能被数据压死，别只在小数上想当然（v6.8）**：把一档拆成几档（未到期拆 7 天内／8–30／31+），每一条边界都要有真实样本压住——剩 7 天进第一档、剩 8 天进第二档、剩 30 天仍在第二档、剩 31 天才进第三档，四个数字缺一个就等于没验证。同时守住两条分身：① **「分档」不等于「该催」**——到期日当天算逾期第 0 天、要进 0–30 档，但仍不进催收清单（付款期限是到期日当天结束），两个概念各写各的断言；② **算不出值的单不要硬塞进「近」的那一档**（没有到期日的单放「30 天以上」，宁可它不出现在该催的名单，也不要让它冒充「下周就到期」）。拆档只改分档不改口径，`Σ各档 = totals + 多收` 这条等式必须继续成立。

135. **导出与页面必须是同一份计算，不要把导出当第二个视图来做（v6.7）**：账龄、汇总、收款流水三处导出都调同一个 service 方法再摊平，绝不另写一套聚合——两张表算出两个数，催收时打电话的人和表上的人就不是同一批。摊平时守五条：① **零值也要打出来**（0 张的桶照打，「31–60 天 0 张」本身就是结论，少一档会让人以为漏了）；② **人数这类不可相加的量宁可留空**——五桶的老人数各自去重，相加不等于全租户，写一个错数比留空有害；③ **截断要带总数**（段头写「共 N 张，显示前 M 张」），文件被转发出去时段头就是那句话的载体；④ **不该进这个口径的钱单列一段**（多收是待退，别混进欠款）；⑤ 金额两位小数纯数字、不加千分位，否则 Excel 求和全变 0。另：导出写审计、读端点不写——「名单被导走」要能追溯，「页面刷了十次」不该进审计。

134. **清单要能直接拿去办事：谁欠得最久、欠多少、叫什么，缺一项就等于没给（v6.6）**：账龄桶只回答「0–30 天里欠了 12,000」，不能回答「去催谁」。加 `worstOffenders` 时守四条：① **只列过了到期日还欠着的**——未到期与到期日当天都不进清单，「还没到日子」不该出现在催收名单里；② **排序要定死到最后一层**（天数降序 → 未收降序 → `elderId` 定序），否则同天同额的单每次刷新换位置，界面看起来在跳；③ **截断必须报总数**（`offenderBills` = 截断前张数），只给 20 条不说总数，等于让人以为只有 20 个人欠钱；④ **清单里每一行都要能直接办事**——老人 id、姓名（查不到回 `null`，不编「未知老人」）、单号、账期、到期日、未收、逾期天数一个不能少。另：`topN` 给 0 是「要空表」、给 101 是「要全表」，两种都 400，别静默取默认。

133. **「欠多久」只认已出账，多收的钱不是「有人欠得更久」（v6.5）**：账龄要回答「先催谁」，三个口径必须先定死，否则表会被读歪：① **只认 `ISSUED`**——草稿还没出账、谈不上逾期；`CANCELLED` 的原单已被负数冲正单抵掉，再算一次应收就是重复（负数单冲正后是 `DRAFT`，重出成 `ISSUED` 时才进表）；② **桶里只含仍有未收余额的单**——已结清的单没有账龄意义，进桶等于让「已付清」的人排进催收名单，只留在 `totals` 计数；③ **单张「已收 > 应收」不进桶、单独计 `overpaid`**——多收是待退的钱，摊进「谁欠多久」会让一张 20 元多收单顶着「欠 90 天」的红标；④ 由此得到可自动断言的恒等式 `Σbuckets.outstanding = totals.outstanding + overpaid.amount`，「欠多久」的总数只有这一种算法。另：到期日取 `periodEnd`（账期最后一天）而不是出账日——出账日只是内部动作，谁先出账谁就该先被催，那不是账龄。**提案先查现状**：本轮原本要「汇总加 byCareLevel」，`FeeService.Summary` 里它 v5.61 就在，重复造是被现状否掉的，不是被需求否掉的。

132. **要删之前先做「只读预演」：把这一批的边界算出来，规矩写成响应、不写进文档就完（v6.4）**：审计到期处置想做删除，第一版做的是只读预演——`GET /platform/audit-retention/purge-plan` 给出这一批的行数、ID 区间、按 action 分布、粗估占用，`executable` 恒 `false`。四条纪律：① **批准删除的前提是能看见边界**——「会删掉哪 5,000 行、它们都是什么动作」答不出来，任何批准都是盲批；② **假动作与一把删光都要挡在参数上**——`maxRows` 给 0（删 0 行的假动作）或 100 万（一把删光）一律 400，让人把边界写清楚，不要静默取默认；③ **空集回 null，不回 0**——`idFrom/idTo` 在没有到期行时必须是 `null`，0 号 id 会被下游读成「从 0 开始删」；④ **规矩要写进接口本身**（`guards` 五条：只取已到期、一次一批不连删、先归档校验再删、须显式批次号、删除本身写 `platform.audit.purge` 痕）——文档会烂、响应不会。另：本版**不做删除入口**，删真审计仍须用户批准（规则 116），别把「预演做完了」讲成「删的功能做完了」。
131. **要加唯一键之前先数重复：真实历史本来就是「同键多条」时，upsert 这条路是错的（v6.3）**：计划把冒烟造样本从「先删后插」改成 `insert … on duplicate key update`，先 `show index` 才发现 `audit_logs` 只有 `PRIMARY(id)` 与三个普通索引，没有 `(tenant_id, action, resource_id)` 唯一键——`on duplicate key update` 无处触发。再数真实数据：同 `action` + 同 `resource_id` 的分组 **1,255 组、9,530 行**（重复按按钮、重复导出、反复登录失败都是真实事件）。三条纪律：① **唯一键是业务承诺，不是「让 SQL 好写」的开关**——审计这类「同键多条本身就是事实」的表，加唯一键等于决定丢历史，必须先把重复数数出来摆给人看；② **能省的只有「时点不冲突」的**——`action` 不同的三条痕可以并成一次取回（各取各自最新一条不会串），同一个 action 的「请求前／请求后」不能并；③ **没落地的方案不许当收益写**——预估省 2.5 秒、实测 1.0 秒，差的这 1.5 秒要如实归到「方案有一半没走通」，别写成「实现得不够好」。
130. **合并 SQL 只并「中间没有请求」的那种，别把两个时点压成一个（v6.2）**：`platform-smoke` 的 45 次 `docker exec` 里，能安全合掉 12 次——造样本的 `delete`+`insert`、清场的 `delete`+回读、同表同条件的 `count`+`max(id)`、不同 where 的双 `count`（合成 `count(case when … then 1 end)`）、`min`+`max`、以及同一条 count 在断言与详情里各查一遍。三条纪律：① **夹着 HTTP 的一律不并**——「造痕 → 请求 → 查痕」「请求前后各取一次库计数」合并后只剩一个时点，断言要证明的「这个端点不写库」被自己的优化弄丢，这类省下来的时间是用证据换的；② **多语句只读最后一行、两列按 tab 拆**——`mysql -N -B` 不输出 DML 结果行，所以「先删后插再查」不会错位，但顺序必须写死，别在中间插别的 select；③ **同一毫秒的重复查询属于去重，不属于合并**——同一条 `count(*)` 写两遍（断言一次、详情一次）就是自己重复付 0.77 秒，先把这个改掉再谈合并。另：优化后要报「省了多少毫秒」，没有数字的优化等于没验证。
129. **要拆之前先量：把「慢」摊到具体动作上，别拿条数当理由（v6.1）**：`platform-smoke` 252 条跑 52 秒，看着像「太大该拆」，量完才知道 45 次 `docker exec` 吃掉 34.7 秒（67%，单次 772 ms），断言本身只有约 7 秒。三条纪律：① **计时放进脚本，不靠肉眼估**——记「距上一条用例的毫秒」（含本条自己的准备与断言计算），别只记函数自身耗时，因为慢经常慢在准备（造数、查库），只测函数会把大头记成空气；② **拆之前先算「固定成本会不会重复」**——每份拆出来的脚本都要重新登录、重新造前置，这些成本不因拆而消失、只会翻倍；判断标准是「拆完总时长降还是升」，不是「单组看起来轻了」；③ **优化要打在占比最大的那项上**——这里最大的不是断言数量而是进程启动，换传参（`-e` vs stdin）不省（709 vs 789 ms），起常驻会话才省，但 `docker exec` 的 stdout 是块缓冲（不关 stdin 读不到回显），这条路在本机走不通，所以停在「合并 SQL 次数」这一层。另：改冒烟输出时，`all-smoke` 依赖的汇总行（`GROUPS=… FAIL_GROUPS=…` / `N 条，FAIL M 条` / `ALL GREEN`）不许动，新信息一律另起一行。
128. **汇总是给人扫的，就别把人必须分开判的东西揉成一个数（v6.0）**：三行任务加 `summary` 时，`staleCount` 只数 `true`，`unknownCount` 单独数 `null`（`on-change` 或没有痕，本来就不该判）。**`staleCount=0` 不等于「都正常」**——只给一个计数的汇总，等于把 v5.94 定三态时防的那个错（把「不知道」写成「知道」）在更高一层又犯一次。两条配套：① 「取最早/最晚」这类操作，如果格式定长（如 `yyyy-MM-dd HH:mm:ss`），字符串字典序就是时间序，别再解析一次；② 汇总的每个数都要有一条「与明细逐项对得上」的用例，否则它会慢慢和明细漂开而没人发现。

127. **布尔不够用时，加一把「只在需要时存在」的带小数尺子（v5.99）**：`stale=true` 只回答「该跑没跑」，看到红点的人还得自己拿 `now` 去减 `lastRun.at` 才知道晚了多久。补 `staleHours`（一位小数，`minutes/60` 保留一位）时守三条：① **只在 `true` 时给值**——`false` 回 0 会被读成「刚好赶上」，`null` 回 -1 会被当成真数值用，两种都把「不知道」写成「知道」；② 与布尔用**同一对** `lastAt`/`dbNow` 重算，不另取一次 `now()`，否则会输出「该跑了但只晚 1 小时」这种和阈值自相矛盾的结果；③ 验证要造**带半小数**的间隔（如 50.5 小时），整数小时证明不了「一位小数」真的生效。

126. **会不可挽回的事，先做只读观测、把口径写进接口（v5.98）**：`audit_logs` 每行都带 6 年 `retain_until`，可「到期怎么处置」一直没定、也没观测——这种时候**不要顺手加一个 DELETE 端点**，先做只读台账：总量／已过期／30 天内到期／最早最晚到期日／按年分布／表大小，让人拿着数字讨论。三条细节：① 口径写进响应体（`deletionPolicy`），文档里写一句挡不住后来的人以为「只差一个 DELETE」；② 用来判断「过期」的时间取**库时间**（`curdate()`），不取 JVM 钟——两实例主机时钟可能差几分钟；③ 布尔求和写 `sum(case when … then 1 else 0 end)`，`sum(cond)` 靠隐式转换、换严格模式就变成一个看不懂的报错。冒烟要能证明「它真的没写库」：请求前后各取一次库计数、必须相等。

125. **「最近一次」要算上人手动做的那次，没有的东西就回 null（v5.97）**：总览的 `lastRun` 原来只查 cron 痕（`auto*`），v5.95 补了手动入口之后，人按完按钮回头看到的还是昨晚那条或 `null`——手动那趟白跑。改法：任务多带一条 `manualAction`，`where action in (?, ?)` 取最新，回 `trigger` 说明是谁触发的。两条纪律跟着定：① **没有的值就回 null，不编一个**——手动痕不打实例号，`instance` 就如实 `null`（契约字段放宽成 `['string','null']`），编个 `node-a` 比空值更坏；② **口径改了一处，就要回头查所有依赖它的断言**——`stale` 改成按最新痕判之后，两条老冒烟（「`detail` 必须非空」「清掉造痕后 `lastRun=null`」）立刻必红，因为它们描述的那个状态已经不存在了；断言要写「现在什么条件下必须是什么」，而不是「我以前见过什么」。

124. **新加的用例自己会写库，就得自己收尾（v5.96）**：清场只写在旧的那一段，等于没覆盖新段。v5.95 的快照用例开头记 `max(id)`、末尾删回并比对行数；v5.96 的摘要用例又按了一次同一个端点（不按就没痕可验），却只复用了「按一次」的写法、没复用清场——跑完全链库里当天多出 5 行（`id=1467–1471`），下一轮 `report-trend` 的「当天 0 行」类断言立刻有假红风险。做法：段开头同时记**前置行数**与 `max(id)`，段尾按 `id > 前置max` 连同日期条件删回，再比一次行数（不一致只 warn 不红，那不是用例要证明的事）。判断标准就一句：这个用例**按下去了会不会写库**；会，就在同一段里收。

123. **「成没成」之外还要留「做出了什么」，但摘要必须是白名单而不是随手序列化（v5.96）**：`@Audit` 加 `after`（SpEL，`#result` 是返回值，**只在成功返回后求值**）后，平台三个维护写端点的痕终于带上了 `{"written":5,"tenants":3}` 这类数字。三条纪律：① **摘要形状固定**——只收 `Map` 与 Java record 组件，值只留数字/字符串/布尔/null，日期转 ISO，列表与嵌套对象一律跳过（`toJson` 会把它们写成 `"{a=1}"`，看着像值、其实谁也用不了）；② **求值失败不许外溢**——表达式错、类型不认识、序列化超 800 字符都只是「这条痕没有摘要」，业务已经成功了不能因此变 500（超长必须丢弃，不能截断，截断的 JSON 不是 JSON）；③ **别给所有端点都标**——读类的产出就是响应体本身，写类多数只关心「改了没改」，往 6 年不改的审计里塞这些纯属噪声；判断标准是「光有 SUCCESS 一行，事后答不答得出问题」。另：record 上的方法不进摘要（订阅清扫的 `changed()` 就不是组件），派生值请让读的人自己算，别为了摘要去改 record 的形态。最后一条来自本轮踩坑：**冒烟断言不许写「差 = 报数」而不分当天有没有既有行**——upsert 在已有行时原地更新、差值为 0，那条断言只在「当天为空」时成立。

122. **「单活」是给定时任务的，不是给按钮的（v5.95）**：手动触发在住快照不接 `JobLease`、也不查「今天有没有痕」。那两层是给 cron 防两台机器重复劳动的，搬到手动入口就变成「今天跑过就不许再点」——运维刚补完床位、正需要重算这一刻，按钮却灰着，比没这个入口更气人。手动的语义是「现在再记一次」，重复点击的安全性不该靠拦，该靠**幂等**：`occupancy_snapshots` 的唯一键是 `(tenant_id, campus_id, snapshot_date)`，`on duplicate key update` 让同日同院区只原地更新，与 23:55 的 cron 撞上也只是把同一份真实状态重算一遍。**手动和定时争的不是「谁写」，而是「写的都是同一份事实」**——所以两者共用同一个服务方法（`recordAllTenants`），不许为手动另写一套（另写一套就等于允许两个入口落不同形状的行）。另记一条现状：`@Audit` 只带 `action/module/resourceType/resourceIdArg/skipOnError/dedupeDaily`，切面**不写入参与返回值摘要**，平台写类动作的 `after_digest` 因此一律 `null`；要让审计答得出「这次记了几个租户几行」，得像 `SystemAuditWriter` 那样在服务层自己写摘要，不能指望注解。

121. **预测别和事实挤进同一个字段，也不要用「过点即红」判健康（v5.94）**：`nextExpected`（cron 算出来的下次）与 `lastRun`（真痕）必须并排两个字段，合成一个「正常/待跑/超期」状态看着好读，但预测一旦盖住事实，「它到底跑过没有」就永远说不清——这是 v5.93 那条纪律的另一面。判 `stale` 时三条都不判：`on-change` 任务（没改动本来没痕）、无痕任务（可能刚部署）、痕在宽限内；**「不知道」回 `null`/`false`，不写 `false`/`true`**，把「不确定」写成「正常」是最容易骗过自己的一步。宽限给**两个周期**（hour→2h、day→48h），不是「过点即红」：刚过点那几十秒任务可能正在跑、也可能被单活锁挡住，单次错过不是异常，连续错过两轮才值得人来看。另一条：cron 解析失败只让该项回 `null`，`cron` 原文照显——一个任务配错了，运维要看得见是哪个错，不是一个 500 页。

120. **只读视图也是最容易造假的地方：没有数据就回 null，别用「本该如此」填（v5.93）**：维护任务总览的 `lastRun` 只取 `audit_logs` 里该任务真正的痕，没痕就是 `null`。想让它好看，最省事的做法是按 cron 算「现在几点、上次该在几点」，然后回一个漂亮时间——这一填，就把两种完全不同的状态涂成一个：订阅清扫「跑过但 `changed=false` 没留痕」与「任务压根没注册」。前者的处置是「机制在转，别动」，后者是「查配置、看实例起没起」，方向相反。所以凡是「最近一次真的发生过吗」这类字段，**宁可空着，也不许用规则推算补一个**；要展示「预计下次跑」，就另起一个名字（`nextExpected`）分开摆，别混进 `lastRun`。同类：`GET /maintenance/jobs` 这种被反复刷新的只读屏一律不挂 `@Audit`，否则审计表里全是「谁又看了一眼」。

119. **同一套单活机制，留痕密度要按「没产出时有没有信息」分别定（v5.92）**：三个 cron 都接了 `JobLease`，但订阅清扫（每小时）只加锁、痕只在 `changed=true` 时写；在住快照（每天）锁 + 今日痕、**每轮都写**。理由：订阅清扫的产出直接体现在订阅状态上，没改动本来没话要说——给它每小时留一行「无事发生」只是噪声；快照的价值是连续，缺一天趋势要退回流水反推，所以「今晚到底记没记」必须能查。**别为了「口径统一」把两者写成一个样子**：统一的是机制（锁 + 周期键 + system-job 迹），不是密度。另：订阅清扫没有「今日痕」这一层是因为它没痕可查，不要在它的 `run()` 里补一个「查无痕就跳过」的判断——那会把它变成永远只跑一次。

118. **「单活」得锁 + 痕两层，且锁不许等（v5.91）**：`JobLease` 的 `GET_LOCK(..., 0)` 一律 0 秒等待——等锁等于让第二个实例在第一个跑完后再做一遍，比不做还糟（多一次写、还多一条痕）。锁只挡「同秒并发」；「时钟差几秒、上一台已跑完放锁」这一层必须靠痕（`audit_logs` 今天有没有 SUCCESS）兜。另：周期键和「今天」都取**库的** `curdate()`，两实例主机时间可能差几分钟，「今天」该由库回答；锁名必须带日期，某条连接泄漏没释放锁时只挡那一天，第二天换名自动脱困——光靠 `finally` 里的 release 覆盖不到「连接还回池、锁还挂着」。这套是 MySQL 专用（换 PG 要改 advisory lock），选它是因为零迁移。

117. **系统任务写「system-job」，不许冒名真人（v5.90）**：cron 任务的审计由 `SystemAuditWriter` 写，`operator_id` 固定 0、`operator_name` 固定 `system-job`、`user_agent="cron"`，`ip`/`trace_id` 留 null。原因不是洁癖：系统动作如果借某个账号的 id 落库，事后查审计时第一眼就会怀疑那个人，查完了才知道「其实是定时任务」，中间这段时间已经有人被冤枉了。同理，**「每轮都写、包括删 0 行」不是浪费**——只在有产出时留痕，表里就只剩出过事的那几天，任务连续一个月没跑也看不出来；这类痕的价值是「证明活着」，不是「记录成果」。另：配置键是 `kangyang.instance.id`，写 `kangyang.instance-id` 会静默无效并回落 `pid@主机名`（v5.8 起就如此，双实例断言照样绿，只有痕里才看得出名字不对）。

116. **「顺手清理」只清自己那张表，别夹带真审计（v5.89）**：`AuditReadDayPurgeJob` 只删 `audit_read_day` 的老行，`audit_logs` 一行不动。原因不是技术，是责任：标记表删错了顶多当晚多写几条审计，看得见、可回滚；真审计删错了是合规事故，且没有第二份（`audit-dropped.jsonl` 只兜落盘失败，不兜「删过」）。要删 `audit_logs` 就单独立规矩、单独一版、单独一句「谁批准的、保留几年」。同理，任何清扫脚本的保留天数配成 0 时都要钳到 1——「0 天」等于关掉功能，不该由配置一键做到。

115. **去重键只放能回答「有没有记过」的列，别把业务参数塞进去（v5.88）**：`audit_read_day` 的唯一键是 `(tenant_id, operator_id, action, day)`，没有 `resource_id`。理由不是省事，是口径：这版要回答的是「这个账号今天看过这类东西没有」，把 `resource_id` 放进去就变成「看过这一条没有」，行数会跟着对象数量涨，去重挡不住量。真要按对象去重，那是另一张表、另一套口径，别在一张表里两头讨好。同理，写进去的列必须全 NOT NULL——唯一索引里有一列可空，MySQL 就不拿 NULL 参与比较，唯一约束等于没有。

113. **读路径写不写审计，是产品口径不是技术细节（v5.86）**：审计表记的是「改了什么」，不是「谁点开了页面」。判一个端点该不该挂 `@Audit`，先问「这条痕将来有人查吗」——查「谁导出过台账、谁冲正过哪张单」要留，查「谁刷新了任务清单」不用留。现状是账单汇总侧按这个原则治过（v5.67），`care.task.*`/`elder.*`/`bed.*`/`report.campus.trend` 等 53 个读类埋点仍在「点一次写一行」（实测 `audit_logs` 105,010 行里读类占 37.3%，头名 `care.task.list` 11,852 行）；**要动就单独一版并跑全链**，因为会改审计台账内容与多条断言。去重口径是 `(账号, 天, 资源)`，不是按请求号。

114. **撤埋点要看时间戳，不是看断言绿（v5.87）**：删一处 `@Audit` 后，`FAIL_GROUPS=0` 只证明「没有断言依赖它」，证明不了「它真的不写了」。做法是跑一整圈后查 `max(created_at)`：全链 1349 条跑完，被撤的五个 action 时间仍停在撤前、行数一行没加，才算撤成功（v5.87 实测 `care.task.list`/`elder.get`/`elder.list`/`report.campus.trend`/`platform.tenant.entitlements` 停在 20:59–21:03）。同类：删日志、删缓存、删定时任务都比照这办法。顺带记住现网审计断言的落点——`audit-dropped` 用 `elder.create/delete`、`account-org` 用 `user.role.grant.period`、`brand` 用品牌更新，改读类埋点碰不到它们。
