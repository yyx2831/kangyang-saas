# 养老康养 SaaS · 数据库迁移（L0 + L1a + L1b + L1c + L1d + 平台平面 + L2 账单与汇总 + 冲正重出 + 审计落盘与告警出口 + 白标换肤与审计人工回灌 + 账单出账动作 + 收款流水与结清 + 汇总拆三个数 + 汇总导出 + 收款流水（含按院区合计） + 读审计按天去重 + 标记保留清扫 + 定时任务留痕与全量单活 + 维护任务总览 + 手动触发在住快照 + 审计摘要 + 手动痕进总览 + 审计到期台账 + 滞后小时 + 汇总头 + 冒烟计时 + SQL 合并 + 摘要三查合一 + 到期处置预演 + 应收账龄七桶、催收清单、导出、到期提醒、院区交叉、名单带院区、多收待退清单、多收退款、退款台账与账单行带已退、批量退款与单张账单导出与退款按经手人 · 退款台账分页 · 收款流水分页 · 退款台账按经手人筛 · 收款流水按经手人筛 · 月度汇总按经手人 · 月度汇总按经手人筛 · 月度汇总按院区筛 · 账龄名单补权限点与批量退款逐张审计 · 并发冲回与冲正行锁 · v7.17）

本目录是从 `docs/养老康养SaaS全栈技术方案.md`（v5.12）拆出的**可执行**建库脚本，覆盖 §3.4 的 L0 / L1a / L1b 三个批次（v5.60 起 L2 的账单两表也已落地），共 49 张业务表（v5.3 加 `cache_epochs`、v5.60 加 `fee_bills`/`bill_items`、v5.80 加 `payments`、v5.88 加 `audit_read_day`）；`report_snapshots` 仍未建，也不含 L3。另外带一个已跑通的后端骨架（`server/`：租户隔离 + 审计 + 幂等 + 鉴权（token 版本戳吊销 + 续期）+ 平台/租户双通道 + 账号/角色（含自定义数据范围明细维护、账号「组织语境」绑定与候选目录、跨语境一键改绑、授权来源与生效期（明细接口 + 生效期接管权限点与数据范围 + v4.3 弹窗内可编辑 + v4.4 候选目录按范围过滤与死语境可清可搬））+ 档案（含归属院区列）+ 照护管理/执行双层 + 院区数据范围（任务 + 档案本体归属与读 + 床位 + 报表 + 入住写路径归属跟随 + CUSTOM 明细）+ 平台开通/启停租户 + 套餐权益（第二道 403）+ 换档续约与按机构微调权益 + 权益缓存 + 订阅到期清扫 + 平台审计日志）与前端（`frontend-web/`：Web 后台（角色页含「数据范围」对话框、账号页含「组织语境」授权与「绑定组织」列（v4.4 起带 `（已删除）/（已停用）` 状态与死语境提示）、档案页含「归属院区」下拉）+ `/m` 护理员移动端 + 平台运营台含审计页 + 院区报表页含时间区间、CSV 导出、按日/周趋势、按院区并列的多条曲线与「在住来源」快照标注（v4.5 / v4.6 记录今日、回填区间））。v4.7 起审计页能看出每条记录指向的机构现在是什么状态（死语境筛选 + 汇总，`resource_id` 落地，路径不存在也不再 500 而是 404）；v4.8 起审计台能整段带走（「导出 CSV」按当前筛选导出，12 列、上限 2000 行、文件末尾写明筛选条件与是否截断，导出动作本身也写一条 `platform.audit.export` 审计）；v4.9 起档案页能批量带走、批量收拾（「导出 CSV」按当前筛选导出 12 列、上限 2000 条、不含身份证与手机号；表格多选 +「置回公共池（N 条）」，整批全或无，在住档案归属随床位走、后端整批退回）；v5.0 起授权明细能**按行**改期（`PATCH /users/{id}/role-grants/{grantId}`，三态语义：缺省＝不动、空串＝清空、有值＝按值写；同语境其它行不受影响），并用 `V8` 迁移把「平台开通租户时自动建的那一行」按保守判据回填成 `PROVISION`。v5.1 再补两处**只读**：平台「套餐与权益」对话框里可以先「先看影响（只读）」——降档会不会掉功能、会掉哪几个、谁的授权行落在那上面（受影响授权行表带语境与生效期，一条都不改）；账号页顶部会主动提示「有 X 条已过期、Y 条 7 天内到期」并可「看清单」，台账逐行给出到期时间、「还剩 n 天」与「去处理」入口。降档只提示、到期不清扫，两条都是「把信息摆到人面前，判断留给人」。v5.9 起台账页的「跨实例汇总」能筛也能交出去：实例 / 维度 / 租户三个等值筛选 + facet 分面（筛完不会把自己选没）、一键导出 10 列 CSV（带 BOM、上限 2000 条、文件末尾写明筛选条件），导出动作本身也写一条 `platform.lock.export` 审计。

- 来源批次：§3.4（L0 = Flyway V1，L1a = Flyway V2，L1b = Flyway V3）
- 变换依据：§3.2.1 的七类样板 + 14 行逐表变换清单
- 自检依据：§3.5（规则 1 / 2 / 3 / 5）

## 文件

```
db/
  migration/
    V1__l0_core.sql        # L0 内核，31 张表
    V2__l1a_profile.sql    # L1a 档案+评估纵切，8 张表
    V3__l1b_care.sql       # L1b 照护执行，4 张表
    V4__l1e_token_version.sql # v3.4 鉴权加固：tenants/users/platform_subjects 各加 token_version（只加列，表数仍 44，幂等）
    V5__l1d_elder_org.sql  # v3.8 档案归属：elderly_profiles 加 org_id + idx_elder_org + 按床位院区回填（只加列，表数仍 44，幂等）
    V6__l1d_grant_period.sql # v4.2 授权生效期：user_roles 加 effective_from/effective_to（只加列，两端可空，存量全 NULL 故判定结果不变）
    V7__l1e_occupancy_snapshot.sql # v4.6 在住按日快照：新建 occupancy_snapshots（表数 43→44），唯一键 tenant_id+campus_id+snapshot_date，幂等（已有表则 skip）
  selfcheck/
    selfcheck_l0_l1a.sql   # R0–R9 结构自检（文件名沿用早期命名，内容覆盖 V1+V2+V3）
    check_selfcheck.py     # 判定器：违规行 + val/expected 成对比较（CI 用）
  seed/
    seed_l0.sql            # 最小种子
    seed_dev_auth.sql      # 开发账号密码(BCrypt) + 角色授权，幂等可重跑
    seed_core_perms.sql    # core 模块权限点注册（core.role.manage）+ ORG_ADMIN 授权，幂等
    seed_l1a_perms.sql     # L1a 四个 data.* 权限点 + ORG_ADMIN 授权，幂等
    seed_l1b_perms.sql     # data.care.manage + ORG_ADMIN 授权，幂等
    seed_l1c_care_staff.sql# data.care.execute + 每租户 CARE_STAFF(SELF) + DEMO/staff1，幂等
    seed_l1d_org_scope.sql # 二院区 + staff2 + 账号绑院区 + 历史任务 org 回填，幂等
    seed_l1e_campus_admin.sql # v3.5 院区管理员：ORG_ADMIN→ALL + CAMPUS_ADMIN(ORG) + DEMO/campus2 绑二院区，幂等
    seed_l1f_scope_detail.sql # v3.7 自定义数据范围：FLOAT_NURSE(CUSTOM，明细=一院区+二院区，只授 data.care.execute) + DEMO/nurse2 绑一院区，幂等
    seed_l0_platform.sql   # 平台运营账号(tenant_id=0/PLATFORM) + platform_subjects 主体授权，幂等
    seed_l0_plans.sql      # 套餐/功能目录/套餐功能 + 存量租户订阅兜底（DEMO/T2/QINGHE_01 → PRO），幂等
scripts/
  dev-up.ps1 / dev-down.ps1 / verify.ps1 / build.ps1
  auth-smoke.ps1            # 鉴权冒烟：24 条用例（v5.5 加 13 条登录限流），全绿 exit 0
  account-smoke.ps1         # 账号/角色组冒烟：23 条用例，全绿 exit 0
  account-org-smoke.ps1     # v5.2 账号组织语境绑定 + 跨语境改绑 + 授权来源与生效期 + 语境状态与孤儿清空/搬移 + 单条授权改期 + `grant_source` 回填 + 授权到期台账 + **权限点即时生效与强踢（同一 token 加权/撤权/改期/角色改权限/踢下线）** + **跨实例等价证明（直改库 + 代际号，C114–C126）**：159 条用例，全绿 exit 0（v5.0 的 117 条 + v5.1 新增 C85–C95 11 条：days 缺省 7 / 负数夹 0 / 9999 夹 365 / 三档计数自洽 / note 两句话术 / 护理员 40300 / 无 token 401 / 造「已过期」与「5 天后到期」两行分别验 state 与 daysLeft / 查询前后库里的到期值不变 / 收尾清回 NULL）
  l1a-smoke.ps1             # L1a 档案/床位/评估/同意/授权 + v4.9 档案导出与批量置公共池：71 条用例，全绿 exit 0（51 + v4.9 新增 20：导出 10 + 批量 9 + 收尾 1）
  l1b-smoke.ps1             # L1b 计划/任务/记录/附件：42 条用例，全绿 exit 0
  l1c-smoke.ps1             # L1c 权限分层/抢单池/接单/执行：31 条用例，全绿 exit 0
  l1d-scope-smoke.ps1       # L1d 任务侧院区范围收窄：24 条用例，全绿 exit 0
  l1d-elder-scope-smoke.ps1 # L1d 档案读路径院区范围：30 条用例，全绿 exit 0
  l1d-elder-org-smoke.ps1   # v3.8 档案归属 org_id：40 条用例，全绿 exit 0（迁移一致性 4 + 建档归属 11 + 入住跟随与退院保留 6 + 改归属校验 4 + org_id 优先于床位 2 + 收尾）
  report-scope-smoke.ps1    # L1e 床位/报表院区范围 + 报表区间与 CSV 导出：57 条用例，全绿 exit 0（campus2 只看本院区、跨院区 403、ALL 全量、报表与列表对账、非法日期 400、导出头部与 BOM 与行数结构）
  report-trend-smoke.ps1    # v3.9 报表趋势 + v4.5 按院区并列与趋势 CSV + v4.6 在住快照：93 条用例，全绿 exit 0（参数 7 + 按日 8 + 按周 3 + 与总览对齐 3 + v4.5 并列/CSV 22 + 钉院区 6 + 造数进桶 9 + v4.6 快照 29）
  admission-scope-smoke.ps1 # v3.6 入住写路径院区范围：35 条用例，全绿 exit 0（跨院区暂离/退院/转床 403 且数据未动、本院区转床 200 再转回复原、公共池老人可入住到本院区床）
  scope-detail-smoke.ps1    # v3.7 CUSTOM 数据范围明细：47 条用例，全绿 exit 0（角色范围读写 + 候选目录 + 403/401/404、造一院区/二院区/公共池三条任务做可见性对照、改明细实时收窄两次、五类参数校验、PATCH 改类型清明细、SQL 造「CUSTOM+空明细」脏数据后不回退成全量、收尾复原 [1,4]）
  all-smoke.ps1             # 十七组按序串联（v5.85 起失败组自动回显 FAIL 行与日志路径，逐组日志在项目根 work\tmp\chain_v53_<组>.log）（auth/account/account-org/l1a/l1b/l1c/l1d-scope/l1d-elder/report/report-trend/admission/l1d-elder-org/scope-detail/platform/bills/audit-dropped/brand），逐组日志 work\tmp\chain_v53_<组>.log，末行 GROUPS=17 TOTAL_BY_SUMMARY=1308 FAIL_GROUPS=0
  bills-smoke.ps1           # v5.60/v5.61/v5.66/v5.70/v5.79/v5.80/v5.81/v5.83 L2 月度账单、账目汇总、冲正、出账、收款与收款流水：234 条用例（v5.84 加 9 条按院区合计（公共池一桶／各桶相加=已收与有效笔数／没有孤儿桶／桶名与明细一致／orgId 过滤后为空／导出「按院区合计」块且排在明细表头之前）；v5.83 加 32 条收款流水（三种状态都列／已收与汇总同一判据／byMethod 只算有效／范围过滤／导出 BOM 与行数）；v5.82 加 21 条汇总导出（BOM／文件名／X-Report-Rows 等于 1+分组行／合计行与 API 一致／每行自洽／按院区应收之和=合计／护理档已收之和=合计／无千分位／孤儿行张数／导出不改账单／账期越界 400／403）；v5.81 加 12 条汇总三数（应收−已收=未收自洽、两组已收相加=顶层、收款后 +2000、冲回后回基线）；v5.80 加 37 条收款：401／金额 0 与负数 400／非法方式 400／现金可多笔／超额 400 带四数／收满转 SETTLED 且 issuedAt 不变／同回单号同额 200 repeat=true／同号不同额 400／SETTLED 再收 400／冲回记负数单且原单 REVERSED／冲回单再冲 400／有收款时冲正账单 400／冲完再冲账 200／DRAFT 与 CANCELLED 400／t1staff 403／收尾清 payments；v5.79 加 11 条出账：401／DRAFT 出账 200 且 repeat=false／ISSUED 且 issuedAt 有值／不改金额／二出 repeat=true 同 id／二出不改写 issuedAt／GET 持久化／账单不存在 404／跨老人 404／CANCELLED 400／t1staff 403）（出账/同月幂等/护理等级快照/范围 403/非法账期/明细求和/跨实例幂等/冲正 20 条/重出 13 条 + 汇总缺省账期/账期起止/两组自洽/六档固定顺序/公共池最后/未来月 200 且 0/孤儿单列不进合计 + 冲正 20 条：负数单全负明细/原单 CANCELLED/同账期两条倒序/二次冲正 400/越权 403/未登录 401），第 15 组
audit-dropped-smoke.ps1   # v5.71 审计落盘兜底 + v5.75/v5.76 actuator 告警出口 + v5.77 人工回灌：29 条用例（临时改名 audit_logs 制造写库失败 → 断言业务仍 200、落盘 +1 且含 action 与 dbError、finally 恢复后审计正常进库、落盘不再增长；v5.75 追加 4 条：`/actuator/health` 仍 200 UP、`/actuator/audit-dropped` 已暴露、有记录时 503 且 alert=true、两个出口 lines 一致；v5.76 追加 2 条：只回文件名不回绝对路径、带 lastAt；v5.77 追加 7 条：回灌未登录 401、dryRun 只算不写且给出预计条数、真回灌 inserted≥1 且 failed=0、掉的那条 trace 确实补进库、remainingLines 与文件行数一致、再调一次 inserted=0、回灌后告警出口跟着剩余行数走），第 16 组；开头有自愈（上次崩在中间则先改回表名）
  brand-smoke.ps1           # v5.62 白标换肤纵切：54 条用例（8 组 B0–B53：匿名 bootstrap 四态同构 / 限流 42900 + Retry-After / 租户侧 GET /brand / 平台 GET+PUT+preview / 对比度回退 / 跨租户负向与通道隔离 / 直改库等价 / finally 还原），第 17 组；B7 打 80 次 burst 后自带 62s 等窗口
  multi-instance-smoke.ps1 # v5.3 双实例一致性：23 条用例（要求 38080 与 38081 同时在线；不进全链）
  platform-smoke.ps1        # 平台平面 + 套餐权益 + 换档续约 + 权益覆盖 + 权益缓存 + 到期清扫 + 审计日志 + token 吊销/续期 + v4.7 审计对象 id 与死语境视图 + v4.8 审计导出 CSV + **v5.1 换档影响预演** + **v5.4 缓存观测** + **v5.6 登录锁定台账** + **v5.7 锁定事件审计** + **v5.8 跨实例锁定汇总** + **v5.9 锁定事件筛选与导出**：242 条用例，全绿 exit 0（v5.8 的 224 条 + v5.9 新增 19 条：无筛选 `filters` 三 null / `facets` 三项与三份分布一致 / 筛 ACCOUNT 后 total 不变且事件全 ACCOUNT / 筛未知维度 total 0 且回显 / 按标签值 `(未标注)` 能筛 / 筛选后 `facets` 仍是未筛选口径 / 导出 200 + `text/csv` / `X-Report-Rows` 等于 total / BOM 三字节 / 10 列表头逐字 / 尾注含窗口与匹配条数 / 带筛选文件名含 `-filtered` / 两次导出 → 2 行审计 / 导出审计可查 / 收尾按 id 区间清理；v5.8 新增 15 条：默认 60/20 回显 / 越界夹 1..1440 与 1..100 / 时间口径 19 字符不含 T / 造锁后 total +1 / 新事件带本实例标识 / 明细平铺 ACCOUNT|DEMO|5|300|127.0.*.* / limit=1 只回 1 条 / 首条 id = 库内 max(id) / 1440 窗口含「(未标注)」/ 三个分布和都等于 total / 租户分布同含「(平台通道)」与 DEMO / 只读（两次 total 不变）/ 租户 token 403 / 无 token 401 / 按 id 区间清理；v5.6 新增 19 条：阈值与开关回显 / 造真锁第 6 次 429 / 账号条目租户与用户名对上 / 剩余秒数 1..300 / 失败次数=阈值 / 只列锁定中 / 来源未锁 / 只读（两次查询锁定数不变且秒数只减不增）/ 平台第 6 次 429 / 平台锁以 `P` 标识 / 平台失败不进来源维度 / 两条锁并存 / 降序 / 响应无一处完整 IPv4 / 租户 token 403 / 无 token 401；v5.0 的 146 条 + v5.1 新增 17 条：降档方向与 4 个功能码逐字 / 受影响 3 行 1 账号 1 角色 / 三条都 ACTIVE 且带 grantId / 调用前后授权行数与生效期都没变 / note 两句话术 / 同档 SAME / 不存在套餐 400 带可选 / 缺 planCode 400 / 租户不存在 404 / 租户 token 403 / 无 token 401 / 降档响应带 impact / 升档响应带 UPGRADE 且不掉功能 / 只续约不带 impact / 预演写审计；会临时停用 T2、临时开通并清理 SMK_XXXX(PRO)/SMK_BXXXX(BASIC)/SMK_SWP(PRO)，其中若干条故意绕过接口直改库以验证缓存命中与过期清扫）
docs/
  version-matrix.md / 00-context.md
  contracts/core-account.yaml   # core 组 OpenAPI 3.1（登录/续期/账号/角色/权限点 + v3.7 角色数据范围读写 + v4.0 账号组织语境候选目录与 orgId 四道校验 + v4.1 跨语境原子改绑 + v4.2 授权来源与生效期明细 + v4.3 回显归一 + v4.4 候选目录 `userId` 与 `state`/`bound`/`orphan`、`orgState` + v5.0 单条授权改期 `PATCH /users/{id}/role-grants/{grantId}`（`GrantPeriodCmd` 三态、`RoleGrantPeriodResult`，`RoleGrantDetail` 补 `grantId`）+ **v5.1 授权到期台账 `GET /users/role-grants/expiring`**（`days` 0–365、`GrantExpiringResult` 含三档计数与 `daysLeft`、`GrantExpiringItem`）+ **v5.2 强踢 `POST /users/{id}/revoke-tokens`**（无请求体、200 `RevokeTokensResult`、403/404，并改掉 `roles/move` 的「重新登录后生效」口径），**16 路径 / 23 schema**（v5.5 加 `LoginLocked`））
  contracts/l1a-elder.yaml      # L1a 组 OpenAPI 3.1（v4.9：15 路径 / 22 schema，新增 /elders/export 与 /elders/bulk-public-pool + BulkPoolResult）
  contracts/l1b-care.yaml       # L1b 组 OpenAPI 3.1（10 路径 / 15 schema）
  contracts/l1c-care-staff.yaml # L1c 组 OpenAPI 3.1（5 路径 / 6 schema，只管增量部分）
  contracts/l1d-org-scope.yaml  # L1d 院区范围增量（9 路径：任务 6 + 档案读 3，含 orgName/executorName）
  contracts/brand-theme.yaml    # 白标与主题（v5.62：4 路径 / 5 操作 / 10 schema：匿名 bootstrap · 租户 GET /brand · 平台 GET/PUT /tenants/{id}/brand · POST .../brand/preview）
  contracts/l1e-report.yaml     # L1e 床位/报表增量（v4.6：6 路径 / 13 schema：院区总览含 from/to 与 range + CSV 导出 + 床位口径 + 趋势按日/周分桶 + v4.5 按院区并列与趋势 CSV + v4.6 两个快照写端点与 ResidentSource）
  contracts/platform.yaml       # 平台平面（**v5.9：20 路径 / 32 schema**：v5.9 加 `GET /auth/lock-events/export`、给 `/auth/lock-events` 加 `instance`/`dimension`/`tenantCode` 三参数与 `filters`/`facets`、新增 `LockEventFilter`；v5.8 加 `GET /auth/lock-events`（`LockEventGroup` / `LockEvent` / `LockEventSummary`）；v5.7 补 `LoginLockSnapshot.droppedAudits`、`AuditLogRow.detail` 与 `DENIED` 结果档；v5.6 固有 18 / 28：平台登录/续期 + 套餐/功能目录 + 租户总览/详情/启停/开通 + 换档续约 + 权益快照 + 覆盖增删 + 到期清扫 + 审计日志（含 targetDead 筛选）+ 死语境汇总 + 审计导出 CSV + **v5.1 换档影响预演 `/tenants/{id}/plan-impact`**（`PlanImpact` / `PlanImpactSummary` / `PlanImpactFeature` / `PlanImpactGrant`，`SubscriptionUpdateResult` 补 `impact`）+ 手动吊销 token + **v5.5 登录 429（`PlatformLoginLocked`）** + **v5.6 登录锁定台账 `GET /auth/login-locks`**（`LoginLockItem` / `LoginLockSnapshot`：阈值回显 + 计数表规模 + 锁定清单，IP 已打码）；v5.1 时为 17 路径 / 23 schema、v4.8 时为 16 路径 / 19 schema）
server/                    # kk-core(内核) + kk-start(启动器)，Boot 4.2.0 + MP 3.5.16 + Flyway 12.11.0
```

## 表清单

**V1（L0，31 张）**：`tenants`、`tenant_domains`、`plans`、`feature_catalog`、`plan_features`、`tenant_subscriptions`、`tenant_feature_overrides`、`usage_records`、`organizations`、`users`、`roles`、`permissions`、`user_roles`、`role_permissions`、`data_scope_details`、`field_auth_overrides`、`platform_subjects`、`platform_tenant_grants`、`modules`、`module_versions`、`tenant_modules`、`feature_flags`、`context_policies`、`menu_nodes`、`menu_grants`、`ui_pages`、`ui_schemas`、`tenant_brands`、`tenant_terms`、`audit_logs`、`idempotency_keys`

**V2（L1a，8 张）**：`elderly_profiles`、`elder_contacts`、`consent_records`、`elder_family_authorizations`、`family_auth_scopes`、`beds`、`admissions`、`assessments`

**V3（L1b，4 张）**：`care_plans`、`care_tasks`、`care_records`、`attachments`

**V7（L1e，1 张）**：`occupancy_snapshots`（v4.6 新增；`source` 记 `SNAPSHOT`/`BACKFILL`，唯一键 `tenant_id+campus_id+snapshot_date`）

## 和文档的差别：这里已经是物理形态

文档 §3.2 是「逻辑模型」，唯一键写成业务列的裸组合，落地要再跑一遍 ALTER。这两个脚本把变换**内联进 CREATE TABLE**，一次建到位，不再有「裸键 + 后续 ALTER」两步——避免漏表，也避免重复 ADD COLUMN。

22 张表已内联生成列（其余 18 张没有 `deleted_at` + 业务唯一键的组合，裸键即最终形态；v4.6 的 `occupancy_snapshots` 属后者）：

| 类型 | 表 | 生成列 → 唯一键 |
|---|---|---|
| 单列 | `tenants`、`plans` | `active_code` → `(active_code)` |
| 单列 | `tenant_domains`、`feature_catalog`、`permissions`、`modules`、`menu_nodes` | `active_domain` / `active_feature_code` / `active_perm_code` / `active_module_code` / `active_menu_key` |
| 单列 + tenant_id | `tenant_feature_overrides`、`users`、`roles`、`tenant_modules`、`ui_pages` | `(tenant_id, active_*)` |
| 单列（BIGINT） | `tenant_brands` | `active_brand_tenant` → `(active_brand_tenant)` |
| 多列拼接 | `tenant_terms`、`beds` | `CONCAT_WS(0x1f, …)` → `active_term_ref` / `active_bed_ref` |
| is_active | `field_auth_overrides`、`feature_flags`、`context_policies`、`platform_tenant_grants` | `is_active`（`platform_tenant_grants` 用 `revoked_at` 判活跃） |
| 状态机 | `tenant_subscriptions` | `active_sub_key` = `IF(status IN ('ACTIVE','GRACE'), tenant_id, NULL)` |
| is_active + status | `elder_family_authorizations` | `is_active` = `IF(deleted_at IS NULL AND status='ACTIVE', 1, NULL)` |

永久唯一白名单（`care_plans.plan_no`、`care_tasks.idempotency_key`、`fee_bills.bill_no`、`ltc_assessments.assess_no`）不在本批，L1b/L2/L3 建表时保持裸键、不得加生成列。

## 执行

Flyway 约定：把 `migration/` 作为 `flyway.locations`，库由 Flyway 管理，脚本里不写 `CREATE DATABASE` / `USE`。

```bash
mysql -u<user> -p -e "CREATE DATABASE kangyang DEFAULT CHARACTER SET utf8mb4"
mysql -u<user> -p kangyang < db/migration/V1__l0_core.sql
mysql -u<user> -p kangyang < db/migration/V2__l1a_profile.sql
mysql -u<user> -p -t kangyang < db/selfcheck/selfcheck_l0_l1a.sql
```

自检判定：`R1`/`R2`/`R3`/`R5`/`R6` 有任何一行输出即失败；`R0`（表数 45）、`R7`（`uniq_sub_active`）、`R8`（撤销留痕）、`R9`（裸键白名单）是断言行，比对 val 与 expected。`scripts/verify.ps1` 和 `db/selfcheck/check_selfcheck.py` 已把全部断言做成硬失败。

## 后端骨架（server/）

模块：`server/pom.xml` 聚合 `kk-core`（内核）+ `kk-start`（启动器）。PoC 阶段的单模块代码已移到 `work/backups/20261226/poc-server-src`，结论留在 `docs/version-matrix.md`。

`kk-core` 落地的四件套：

| 组件 | 类 | 行为 |
|---|---|---|
| 租户上下文 | `TenantContext` | ThreadLocal 存 tenantId/userId/operator/traceId，`requireTenantId()` 取不到就抛，绝不回落全表 |
| 租户拦截 | `TenantInterceptor` + `@TenantIgnore` | 从 `X-Tenant-Id` 取租户，缺失 400；`@TenantIgnore` 接口走平台通道，不要求租户 |
| 行级过滤 | `MybatisPlusConfig` + `PlatformTables` | 26 张有 `tenant_id` 的表 SQL 自动拼条件；13 张平台表白名单跳过 |
| 统一响应/异常 | `ApiResult` / `ErrorCode` / `BizException` / `GlobalExceptionHandler` | 业务码 4 万段，HTTP 状态按码映射，未知异常回 500 + traceId |
| 审计 | `@Audit` + `AuditAspect` | 成功记 SUCCESS、异常记 ERROR，写 `audit_logs`（只记摘要 + retain_until） |
| 幂等 | `@Idempotent` + `IdempotentAspect` | 从 `X-Idempotency-Key` 取 key，先占位 `idempotency_keys`（唯一键防并发），重复抛 409 |

演示接口（`/api/v1/demo`）：`GET /users`（租户表）、`GET /plans`（平台通道）、`GET /boom`（业务异常）、`POST /orgs`（幂等 + 审计）。

```powershell
pwsh scripts/build.ps1                      # 自动挑 JDK17（本机全局 JAVA_HOME 指向 JDK8）
java -jar server/kk-start/target/kk-start-0.1.0-SNAPSHOT.jar   # 端口 38080
```

实测（2026-12-26，库 `kangyang_poc`，两租户 3 个用户）：

| 场景 | 结果 |
|---|---|
| `GET /users` 不带租户头 | 400 `{code:40003}` |
| `GET /users` `X-Tenant-Id:1` | 200，返回 admin + t1staff，不含租户 2 |
| `GET /users` `X-Tenant-Id:2` | 200，只返回 t2admin |
| `GET /plans`（@TenantIgnore） | 200，无租户头也通 |
| `GET /boom` | 400 `{code:50001}` |
| `POST /orgs` 首次 | 200，`organizations.tenant_id` 由插件自动补齐为 2（实体里没有该字段） |
| `POST /orgs` 同 key 第二次 | 409 `{code:40901}`，`idempotency_keys` 只有 1 行 |
| 审计落库 | 5 行：user.list ×2(租户1)、plan.list(租户0)、org.create SUCCESS+ERROR(租户2) |

骨架阶段的两个新坑：

1. **Boot 4.2 不再提供 `spring-boot-starter-aop`**，切面要直接用 `spring-aop` + `aspectjweaver`（版本由 BOM 管）。
2. **容器里 mysql 客户端默认 `character_set_client=latin1`**，任何导入的 `.sql` 必须首行 `SET NAMES utf8mb4` 或命令加 `--default-character-set=utf8mb4`，否则中文双编码（`ä¸€éƒ¨`）。`dev-up.ps1` 与 `verify.ps1` 已改为显式指定。

### 鉴权（登录 + JWT + 权限点）

| 组件 | 类 | 行为 |
|---|---|---|
| 登录 | `AuthService` | 请求体带 `tenantCode`（登录时还没有 token，不能靠 `X-Tenant-Id` 定租户）；BCrypt 校验；租户不存在/账号不存在/密码错统一 401「租户或账号密码不正确」，不泄露哪个环节错 |
| 令牌 | `JwtService` | jjwt 0.13.0，HS256，claims 带 `tid`(tenantId) / `nm` / `perms`（v3.4 加 `tv` 租户版本 / `uv` 账号版本，平台 token 带 `plt=1`）；密钥 `<32` 字节启动即失败；默认 2h |
| 请求鉴权 | `JwtAuthInterceptor` | 解析 Bearer → 写 `TenantContext` → **版本校验（v3.4，不一致 401「登录状态已失效」）** → 校验 `X-Tenant-Id` 与 token 的 `tid` 必须一致（不一致 403，视为跨租户试探）→ 校验 `@RequiresPerm`（缺权限 403）；`afterCompletion` 必清上下文 |
| 吊销 | `TokenVersionService` | `tenants/users/platform_subjects.token_version` 逐请求比对（条目缓存 60s，bump 即失效 + `afterCommit` 补刀）；版本 +1 = 该主体所有已签发 token 立刻失效 |
| 续期 | `AuthService.refresh` | `POST /api/v1/auth/refresh`，用当前有效 Bearer 换新 token（权限点重查）；被吊销时同样 401 |
| 权限点 | `@RequiresPerm("core.user.manage")` | 权限点在登录时按 `permissions ⋈ role_permissions ⋈ user_roles` 算好放进 token，请求内不回查；改权限需重新登录（refresh 可替代重登） |
| 入口 | `AuthController` | `POST /api/v1/auth/login` + `POST /api/v1/auth/refresh`，白名单里只有前两者（含平台登录/续期） |
| 模式切换 | `WebMvcConfig` + `kangyang.auth.mode` | `jwt`（默认，全部 `/api/**` 要 token）；`header`（仅本地联调，直接信 `X-Tenant-Id`，不做鉴权，生产禁用） |

配置（`application.yml`）：`kangyang.auth.mode`、`kangyang.auth.jwt-secret`（默认值只用于开发，生产必须用 `KANGYANG_JWT_SECRET` 覆盖）、`kangyang.auth.ttl-seconds`、`kangyang.auth.version-cache.ttl-seconds`（v3.4，默认 60，吊销生效的最大延迟）。

开发账号（`db/seed/seed_dev_auth.sql`，密码统一 `Kangyang@123`）：`DEMO/admin`、`T2/t2admin` 各有 `ORG_ADMIN` → `core.user.manage`；`DEMO/t1staff` 故意不给角色，用来验 403。

鉴权冒烟（应用起着时跑，11 条全绿 exit 0）：

```powershell
pwsh scripts/auth-smoke.ps1
```

| 用例 | 实测 |
|---|---|
| DEMO/admin 正确密码登录 | 200，`perms=[core.user.manage]` |
| 密码错 / 租户不存在 | 401 `{code:40100}`（两者文案相同） |
| t1staff 登录 | 200，`perms=[]` |
| 无 token 访问 `/api/v1/demo/users` | 401 |
| 手改 token 末位（签名坏） | 401 |
| admin 访问 `/users` | 200，2 行（admin + t1staff） |
| t1staff 访问 `/users` | 403 `{code:40300}`「缺少权限点：core.user.manage」 |
| admin token 配 `X-Tenant-Id:2` | 403（token 与头不一致） |
| t2admin 访问 `/users` | 200，1 行，只有 t2admin |

鉴权阶段的坑：

3. **`TINYINT(1)` 映射成 `Boolean` 也会反过来坑人**：`users.status` 直接 `(Number) row.get("status")` 会 `ClassCastException`；改成 SQL 里 `status = 1 as enabled` 后，驱动又可能给 `Integer` 而不是 `Boolean`，所以判定写成「`Boolean` 或 `Number==1` 都认」（`AuthService.isEnabled`）。
4. **`spring-security-crypto` 的 `BCryptPasswordEncoder` 需要 `commons-logging`**：脱离 Spring 容器单跑（比如生成哈希）要额外把 `commons-logging` 加进 classpath，否则 `NoClassDefFoundError`；且 JDK17 单文件模式要用 `--class-path`，`-cp` 不生效。

### 账号组与角色组（core，v2.1）

契约在 `docs/contracts/core-account.yaml`，实现在 `UserController` / `RoleController` / `PermissionController` + `AccountService` / `RoleService`。

| 组 | 接口 | 权限点 | 关键约束 |
|---|---|---|---|
| 账号 | `GET/POST /api/v1/users`，`GET/PATCH/DELETE /api/v1/users/{id}` | `core.user.manage` | 建号幂等；响应不含 `password_hash`（`@JsonIgnore`）；`username` 不可改；删除是逻辑删除 |
| 账号授权 | `GET/PUT /api/v1/users/{id}/roles` | `core.user.manage` | 按 `org_id` 语境**覆盖式**替换，不做增量合并；`orgId` 四道校验 + 越界 403（v4.0，见「账号「组织语境」绑定」节） |
| 账号语境目录 | `GET /api/v1/users/org-candidates`（v4.0） | `core.user.manage` | 只含 `ORG`/`CAMPUS` 且 `status=1`；与角色数据范围共用一份目录 SQL，**不做范围过滤** |
| 账号改绑 | `POST /api/v1/users/{id}/roles/move`（v4.1） | `core.user.manage` | 跨语境**原子**搬迁：删源语境 + 并入目标语境（并集，不覆盖原有）；目标走四道校验 + 403，源只校验「存在 + 在自己范围内」；任一端 org 0 / 源＝目标 / 源无角色 → 400 |
| 角色 | `GET/POST /api/v1/roles`，`GET/PATCH/DELETE /api/v1/roles/{id}` | `core.role.manage` | 编码 `^[A-Z][A-Z0-9_]{1,63}$`；数据范围 `ALL/UPWARD/ORG/CUSTOM/SELF`；删角色连清两张关系表 |
| 角色授权 | `GET/PUT /api/v1/roles/{id}/permissions` | `core.role.manage` | 覆盖式设置，不存在的权限点 400 |
| 角色数据范围 | `GET/PUT /api/v1/roles/{id}/scope`（v3.7） | `core.role.manage` | 覆盖式写；`CUSTOM` 必须 ≥1 个 `ORG`/`CAMPUS` 组织；非 CUSTOM 带明细 400；响应带 `candidates` 组织目录 |
| 权限目录 | `GET /api/v1/permissions` | `core.role.manage` | 平台表只读，供授权面板选点 |

逻辑删除配置：`mybatis-plus.global-config.db-config.logic-delete-field=deletedAt`、`logic-delete-value=now()`。删除后 `active_username` 生成列变 NULL，**同名账号可以重建**。

实测（`pwsh scripts/account-smoke.ps1`，22 条全绿）：

| 用例 | 实测 |
|---|---|
| admin 登录 | perms 含 `core.user.manage` + `core.role.manage` |
| `GET /users` 分页 | total=2（租户 1 内） |
| t1staff 访问 `/users`、`/roles` | 403 |
| 建号 + 同幂等 key 重放 | 200 → 409 |
| 新号用密码登录 | 200，perms 空（未授权） |
| 授 `ORG_ADMIN` 后再登录 | perms 含 `core.user.manage` |
| 禁号后登录 | 403「账号已被禁用」 |
| t2admin 查租户 1 的用户 id | 404（行级隔离，不区分"不存在"） |
| 建角色 + 设权限点 + 回读 | 200，权限点生效 |
| 参数不合法（用户名 1 位、密码 5 位） | 400 |
| 删号后再 GET / 列表 | 404 / 不再出现 |

本组未做：账号批量导入、密码重置与改密、登录限流（平台平面的独立登录链路已在 v2.8/v2.9 单列，见下文）。

### 前端（frontend-web，v2.2）

Vue 3.5 + Vite 8 + TypeScript + Pinia + vue-router 5 + Element Plus（全量引入，`zh-cn` locale）。

```powershell
cd frontend-web
npm install
npm run dev       # http://127.0.0.1:5173，/api 代理到后端 38080
npm run build     # 产物 dist/
npm run preview   # http://127.0.0.1:4173，同一份代理
npm run typecheck # vue-tsc --noEmit
```

| 页面 | 内容 |
|---|---|
| 登录 | 租户编码 / 用户名 / 密码；失败直出后端 message（401 不区分环节） |
| 工作台 | 租户、账号、账号数、角色数、token 里的权限点徽标、有效期 |
| 账号管理 | 分页 + 关键字；新建（自动带幂等头）、编辑、角色授权、删除确认 |
| 角色管理 | 角色 CRUD + 数据范围；权限点覆盖式面板（回读已勾选） |

路由守卫：未登录跳 `/login`（带 `redirect`）；`meta.perm` 不满足时提示并回工作台；侧边菜单按 `perms` 裁剪。

实测（`npm run typecheck` 零错、`npm run build` 通过 1677 模块；浏览器四页走通）：登录 admin → 工作台显示账号数 2、权限点两项 → 账号表格 2 行（admin/t1staff）→ 角色表格 4 行 → 权限点对话框两项目前都勾选。

前端两个坑：

5. **Vite 默认 `host: localhost` 在本机只监听 `[::1]`**，`http://127.0.0.1:4173` 连不上（curl 返回 000）。`vite.config.ts` 里 dev 与 preview 都显式 `host: '0.0.0.0'`。
6. **`preview.proxy` 要单独配**：只配 `server.proxy` 会让预览环境的 `/api` 502。

闸门口径变了：`scripts/verify.ps1` 前端段从 `npm run lint` 改成 `npm run typecheck` —— 现在没有 ESLint，规则定稿前硬塞只会制造无意义红。

### L1a 长者档案（v2.3）

V2 八张表全部打通：实体 + Mapper + Service + Controller + Web 页。

| 组 | 接口 | 权限点 |
|---|---|---|
| 档案 | `GET/POST /api/v1/elders`、`GET/PATCH/DELETE /api/v1/elders/{id}` | `data.elder.manage` |
| 联系人 | `GET/POST /api/v1/elders/{id}/contacts`、`PATCH/DELETE .../{cid}` | `data.elder.manage` |
| 床位 | `GET/POST /api/v1/beds`、`GET/PATCH/DELETE /api/v1/beds/{id}`（v3.5 起叠加院区范围） | `data.bed.manage` |
| 院区报表 | `GET /api/v1/reports/campus-overview`（v3.5，只读聚合；v3.6 加 `from`/`to` 区间）、`GET .../campus-overview/export`（v3.6，CSV） | `data.bed.manage` |
| 入住流水 | `GET/POST /api/v1/elders/{id}/admissions`（`{type, toBedId?, reason?}`；v3.6 起读写都叠院区范围） | `data.bed.manage` |
| 评估 | `GET/POST /api/v1/elders/{id}/assessments` | `data.assess.manage` |
| 同意台账 | `GET/POST /api/v1/consents`、`POST .../{id}/revoke` | `data.consent.manage` |
| 家属授权 | `GET/POST /api/v1/family-auths`、`GET .../{id}/scopes`、`POST .../{id}/revoke` | `data.consent.manage` |

口径要点：

- 身份证/手机 **AES-256-GCM 加密存库**（`enc:v1:` + Base64(iv‖ct)），响应只回掩码（`510101********1234` / `138****1234`）。编辑时传 `null` = 不改，传掩码值 = 400（防"把掩码写回库"）。
- 档案状态与床位状态**只在入住流程一处写**：入住 / 转床 / 暂离 / 退院。床位 `OCCUPIED` 不接受手工设置，只能由入住产生。
- 评估 `version_no` 按 `tenant+elder+type+scaleCode+scaleVersion` 取 max+1，换量表独立起版。
- 同意撤销只写 `revoked_at` 不删行；家属授权撤销写 `status=REVOKED`，生成列 `is_active` 变 NULL 释放唯一键，可再授予。
- 权限点由 `db/seed/seed_l1a_perms.sql` 幂等注册（4 个 BUTTON 点），`dev-up.ps1` 已带。

```powershell
pwsh scripts/l1a-smoke.ps1   # 51 条用例，需后端 38080 在跑
```

前端新增两页：`/elders`（列表 + 筛选 + 建档/编辑 + 详情抽屉）、`/beds`（列表 + 新建 + 维护/恢复 + 删除）。详情抽屉四个 tab（联系人 / 入住记录 / 评估记录 / 同意与授权），无权限的 tab 直接禁用。

实测：`l1a-smoke.ps1` 51 条全 PASS；`verify.ps1` 全绿（R0 39/39、R7 1/1、R8 2/2/1/1 + BUILD SUCCESS + 前端 1686 模块）；浏览器实测列表 3 行、详情四 tab 数据正确、办理入住后头部床位刷新、登记同意与授予家属可见均写库成功。

后端四个坑（真跑才暴露）：

7. **Boot 4 是 Jackson 3**：`com.fasterxml.jackson.databind` 不存在，`ObjectMapper`/`JsonNode` 要用 `tools.jackson.databind.*`，否则启动报 `No qualifying bean of type ObjectMapper`。
8. **MyBatis-Plus `updateById` 跳过 null 字段**：用它写 `current_bed_id = null` 会静默失败（表现为"退院后档案仍指向床位"），必须用 `LambdaUpdateWrapper.set(...)`。
9. **运行中的 jar 锁文件**：`spring-boot:repackage` 会报 `Unable to rename ...jar.original`，打之前先停 38080；`mvn` 输出直接管道过滤会提前杀进程导致未 repackage（启动报"没有主清单属性"），要先 `Out-String` 收全。
10. **详情抽屉是常驻组件**：不 `watch(() => props.elder?.id)` 重置，换一位老人打开会看到上一位的数据。

### L1b 照护执行（v2.4）

V3 四张表把「建档 → 评估 → 照护」接成闭环：计划挂在档案上，任务按班次派发，完成任务当场落护理记录。

| 组 | 接口 | 权限点 |
|---|---|---|
| 照护计划 | `GET/POST /api/v1/care-plans`、`GET/PATCH/DELETE /api/v1/care-plans/{id}` | `data.care.manage` |
| 照护任务 | `GET/POST /api/v1/care-tasks`、`GET/DELETE /api/v1/care-tasks/{id}`、`POST .../{id}/done`、`POST .../{id}/skip` | `data.care.manage` |
| 护理记录 | `GET/POST /api/v1/care-records`、`GET /api/v1/care-records/{id}`（**无 PATCH/DELETE**） | `data.care.manage` |
| 附件 | `GET/POST /api/v1/attachments`、`DELETE /api/v1/attachments/{id}` | `data.care.manage` |

口径要点：

- `plan_no`（`CP-yyyyMMddHHmmss`）与 `idempotency_key`（`T-` + SHA-256 前 40 位）都是**永久唯一白名单**：裸唯一键，逻辑删除后仍占号，同号重建 400。
- **完成任务是闭环枢纽**：`done` 在同一事务里生成 `care_records`（内容 = 任务原文 + `；` + 补充说明）、回填任务 `record_id`/`done_at`/`status=DONE`。非 `PENDING` 再调 `done`/`skip` 一律 400。
- `care_records` 是**禁删表**（表里没有 `deleted_at`），接口不提供 PATCH/DELETE，调了返回 **405 + 40501**。纠错一律新增更正记录。
- `record_no` = `CR<yyyyMMdd>-4位当日序号`，`count(*)+1` 算号、唯一键冲突重算一次。
- 附件只登记元数据（`fileName`/`filePath`），文件本体等对象存储接入。
- 权限点 `data.care.manage` 由 `db/seed/seed_l1b_perms.sql` 幂等注册，`dev-up.ps1` 与 `ci.yml` 已带。

```powershell
pwsh scripts/l1b-smoke.ps1   # 42 条用例，需后端 38080 在跑
```

前端新增 `/care` 页（三 tab：照护计划 / 当日任务 / 护理记录），顶部老人选择器 + 班次日期；长者档案行加「照护」按钮带 `?elderId=` 直接跳转。

实测：`l1b-smoke.ps1` 42 条全 PASS；自检 R0 43/43、R7 1/1、R8 2/2/1/1、R9 3/3/0/0，R1/R2/R3/R5/R6 零违规；浏览器实测旧 token 缺 `data.care.manage` 时菜单隐藏 + 路由拦截，重新登录后建计划 / 派任务 / 完成任务生成记录 #7 / 记录回显 / 附件登记全部成功。

后端两个坑（真跑才暴露）：

11. **`HttpRequestMethodNotSupportedException` 会被 `@ExceptionHandler(Exception.class)` 吃成 500**："禁删表没有 PATCH 接口"在前端看起来就成了服务端打嗝。必须单列 handler 映射 405 并注册 `METHOD_NOT_ALLOWED(40501)`。
12. **jar 锁不止端口占用**：另一个遗留 java 进程（跑别的端口）也持有同一个 jar，`repackage` 同样报 `Unable to rename ...jar.original`。用 `Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Select ProcessId,CommandLine` 按命令行找出来杀掉，再删残留 `.jar.original`。

### L1c 护理员执行侧（v2.5）

L1b 只有「管理侧」在跑：派单、改单、代完成都在 Web 后台。L1c 补的是执行侧——护理员拿手机看自己的任务、接单、完成。

| 组 | 接口 | 权限点 |
|---|---|---|
| 任务读 + 执行 | `GET /api/v1/care-tasks`、`GET /{id}`、`POST /{id}/done`、`POST /{id}/skip`、`POST /{id}/claim` | `data.care.manage` **或** `data.care.execute` |
| 建任务 / 删除 / 派单目录 | `POST /api/v1/care-tasks`、`DELETE /{id}`、`GET /api/v1/care-tasks/executors` | 仅 `data.care.manage` |
| 档案读 | `GET /api/v1/elders`、`GET /{id}` | `data.elder.manage` **或** `data.care.execute`（写仍只 manage） |

口径要点：

- **权限不拆表、拆语义**：内核 `@RequiresPerm` 新增 `anyOf`（`value` 保留单点），两者都不写视为配置错误直接拒绝、不静默放行；403 文案「缺少权限点：A 或 B」。
- **范围收窄在 service 层**：无 manage 时列表强制 `executor_id = 自己 OR (executor_id IS NULL AND status='PENDING')`，客户端传的 `executorId` 一律忽略；`GET` 只挡「他人已接」、未指派 200（要能点进去接单）；`done`/`skip` 对未指派 400「请先接单」、对他人 403。
- **接单用 CAS 不用先查后写**：`WHERE executor_id IS NULL`，影响 0 行即 403「刚被他人接单」；已是自己幂等返回；非 PENDING 400。
- **来源诚实**：`done` 的 `source` 取 `APP/WEB/IMPORT`，移动端传 `APP`，不传默认 `WEB`，落进 `care_records.source`。
- 演示账号 `DEMO/staff1`（王护理，userId=13，`CARE_STAFF`/SELF），密码`Kangyang@123`，由 `seed_l1c_care_staff.sql` 幂等建；`dev-up.ps1` 导入清单 8→9 条。

```powershell
pwsh scripts/l1c-smoke.ps1   # 31 条用例，需后端 38080 在跑
```

前端：`/m/tasks`（今日/明日/全部 + 状态筛选、待执行/已完成计数、未指派显示「接单」、自己的 PENDING 显示「直接完成/跳过」，按钮 ≥44px）、`/m/tasks/:id`（老人卡含护理等级/性别年龄/过敏史/慢病 + 执行登记 + 跳过）；只持 execute 的账号登录后自动进 `/m/tasks`。管理侧 `/care` 新建任务加「执行人」下拉（留空=进抢单池），任务表加「执行人」列。

实测：`l1c-smoke.ps1` 31 条全 PASS，全链路 124 条（51+42+31）；`verify.ps1` 全绿（R0 43/43、R7 1/1、R8 2/2/1/1、R9 3/3/0/0、BUILD SUCCESS、前端 typecheck+build 1698 模块）。浏览器实测 staff1 登录自动进 `/m/tasks`（待执行 2 / 已完成 5）→ 接单 → 详情页填「进食约 300 g，无明显呛咳，餐后协助漱口」选「护理」→ 生成记录 #15；admin 侧派单下拉出现「王护理（staff1）」，建任务 `executorId=13` 落库。

坑（真跑才暴露）：

13. **列表收窄把「接单」入口收没了**：第一版无 manage 只查 `executor_id = 自己`，未指派任务在移动端永远不可见，UI 上的「接单」点不到（冒烟直接打接口所以照过）。凡是"接口对、界面走不通"的功能，必须界面实测。
14. **抢单池漏了状态条件**：`executor_id IS NULL` 单条件会把已跳过/已完成的未指派历史任务倒进护理员列表（实测多出 4 条噪音），必须补 `status='PENDING'`。
15. **`el-select` 的 placeholder `<span>` 挡点击**：内置浏览器里常报 `target_obscured`，点下拉右侧空白坐标（归一化 0–1000）才展开。

### L1d 任务侧院区数据范围收窄（v2.6）

v2.5 留下的口子是抢单池全租户可见——机构一多就是「全院的活都能抢」。L1d 让 V1 里一直空着的 `user_roles.org_id` 与 `data_scope_details` 真正生效。

| 动作 | 口径 |
|---|---|
| 范围解析 | `DataScopeService`：`ALL` 整租户 / `ORG`·`SELF` 绑定组织 / `UPWARD` 按 `organizations.path` 查下级 / `CUSTOM` 查 `data_scope_details`；多角色并集；**没有任何组织绑定（`org_id` 全 0）退化租户级**（兼容老账号） |
| 抢单池 | 自己名下 ∪ (未指派 ∧ `PENDING` ∧ (`org_id IS NULL` ∨ `org_id ∈ 可见集`)) |
| 跨院区 | 查详情、接单 → 403「该任务属于其他院区，不在你的数据范围」（先判院区再判归属，避免侧信道） |
| 建单落值 | `resolveOrgId()`：显式 `orgId` > 执行人组织 > 建单人组织 > `null` |
| 派单目录 | 按当前用户范围过滤（跨院区护理员不进下拉），返回 `orgId`/`orgName`。**v3.5 起 `ORG_ADMIN` 显式改成 `ALL`**，admin 的目录会含两个院区护理员；收窄侧改由 L1e 的 `campus2` 在床位/报表上演示 |
| 完成 / 跳过 | 不校验院区，只看「是否指派给我」 |
| 展示 | 服务端补 `orgName`（空 = 租户公共池）与 `executorName`（跨院区执行人不在目录里，前端反查不到） |

`org_id IS NULL` 是**过渡口径**：poc 库仍有 15 条历史未指派任务为 NULL（建单人当时 `org_id=0`），一律当租户公共池、谁都能抢；新任务只要建单人有组织绑定就会落值。

```powershell
pwsh scripts/l1d-scope-smoke.ps1   # 24 条用例，需后端 38080 在跑
```

实测：`l1d-scope-smoke.ps1` 24 条全 PASS；全链路 148 条（51+42+31+24）；`verify.ps1` 闸门全部通过（R0 43/43、BUILD SUCCESS、前端 1698 模块）。浏览器实测：admin 任务表出现「院区」列（一院区/二院区区分）、派单下拉只有「王护理（staff1·示范养老机构）」；staff1 移动端只见一院区任务、staff2 只见二院区两条（待执行 2 / 已完成 0）。**v3.5 注**：`ORG_ADMIN` 改为 `ALL` 后，admin 派单下拉会同时出现 staff1/staff2（该条断言已同步改判），任务侧收窄仍由 `staff1`/`staff2` 的执行侧用例验证。

坑（真跑才暴露）：

16. **范围只管读不管写会造死单**：第一版只在列表/详情/接单判院区，建单不落 `org_id`，派给跨院区护理员的任务谁也接不了。判定范围、落值范围、可见范围是同一件事的三段，缺一段就漏。
17. **`data_scope_details` 与 `UPWARD` 分支已实现但无数据、无冒烟**：别当成已验证；`CUSTOM` 要用得先给角色配明细行。
18. **两库 id 不一致**：`kangyang` 库二院区 id=2、`kangyang_poc` 库 id=4，冒烟脚本不硬编码，改用派单返回的 `orgId`，否则换个库就红。

### L1d 档案读路径院区范围（v2.7）

任务侧收窄后，护理员读长者档案仍不受院区限制——「活按院区分了，人却能看全院档案」。v2.7 补上，**不改表**：`elderly_profiles` 不加 `org_id`，归属由 `current_bed_id → beds.org_id → 最近 ORG/CAMPUS 节点` 推导。

| 动作 | 口径 |
|---|---|
| 归属推导 | `ElderService#orgIdOfBed`：床位所在组织沿 `organizations.path` 向上取最近 `ORG`/`CAMPUS` 的 id（床位挂楼层/房间也归到院区） |
| 列表 | 无 `data.elder.manage` 时在 SQL 层加条件：`current_bed_id IS NULL OR 该床位最近院区 id ∈ 可见集`（不是前端过滤） |
| 详情 / 联系人 | 先判存在（404）→ 再判院区，跨院区 403「该长者档案属于其他院区，不在你的数据范围」 |
| 管理侧 | 有 `data.elder.manage` 全量，不收窄 |
| 无床位档案 | 按租户公共池放行（两侧护理员都能读） |
| 转床 | 可见性随 `current_bed_id` 立即翻转，无需回写字段 |
| 展示 | `ElderVO` 加 `orgName`（批量补，避免 N+1）；前端档案表加「院区」列、详情首行显示院区 |

```powershell
pwsh scripts/l1d-elder-scope-smoke.ps1   # 30 条用例，需后端 38080 在跑
```

实测：30 条全 PASS；全链路 178 条（51+42+31+24+30，另 auth 11 / account 22）；`verify.ps1` 闸门全部通过（R0 43/43、BUILD SUCCESS、前端 typecheck + build）。组织 id 不硬编码——从 `GET /users/{id}/roles` 的 `org_id` 现取；跨院区转床用二院区备用空床（在住床位占着转不进去，第一版 400 就是踩这个）。

坑（本轮真跑才暴露）：

19. **`organizations.path` 前缀判定会让父子院区串**：staff1 绑机构根 `/1/`、二院区是子节点 `/1/4/`，`'/1/4/'.startsWith('/1/')` 成立 → 一院区能读二院区档案；反向却正常 403。这种「一边放行一边 403」的不对称就是缺陷信号。修法：判定改回**组织 id 精确比对**（与任务侧同口径），「楼层床位向上归院区」放到 `orgIdOfBed` 里做，别为兼容下级节点去放宽前缀。
20. **转床目标必须是空床**：跨院区转床拿「已在住」的床位当 `toBedId` 会 400，冒烟里得单开一张备用床。

### L1e 床位与报表院区范围（v3.5）

任务和档案按院区分了，床位和报表还是全租户可见——「活按院区分了，床却能看全院的、报表也是全院一张」：院区管理员打开床位页看到别的院区的床、还能改；报表干脆没有。v3.5 把范围铺到这两处，**不改表**（床位/档案都没加 `org_id`，全靠组织树推导）。

先说一个**口径变化**，容易踩：v3.5 起床位**不再**因为「有 `data.bed.manage` 就全租户放行」而豁免——床位是院区里的物理资源，全量只能来自 `roles.data_scope_type='ALL'`。为此 `seed_l1e_campus_admin.sql` 把 `ORG_ADMIN` 从默认值显式改成 `'ALL'`（三租户都改），机构管理员仍全量；院区管理员由新角色 `CAMPUS_ADMIN`（`'ORG'`）承担。

| 组 | 口径 |
|---|---|
| 院区解析 | `CampusResolver#campusOfOrg`：组织沿 `organizations.path` 向上取最近 `ORG`/`CAMPUS`（`order by length(o2.path) desc limit 1`），楼层/房间也能归到院区 |
| 床位列表 | 非 tenantWide 时 SQL 层加：`org_id in (该床位归到的院区 id ∈ 可见集)`；每行带 `orgName`（批量补，避免 N+1） |
| 床位详情/改/删 | 先判存在（404）→ `campusOfOrg(bed.orgId)` 判 `scope.allows(campus)`，不在范围 403「该床位属于其他院区，不在你的数据范围」 |
| 床位新增 | `ensureOrgInScope(cmd.orgId)`，不在范围 403「该组织不属于你所在院区，不能在这里建床位」 |
| 报表 | `GET /api/v1/reports/campus-overview`（权限复用 `data.bed.manage`，不新增功能码）：每院区一行 + 合计，床位按院区归集、在住按档案 `current_bed_id → 床位 → 院区`、任务按 `care_tasks.org_id → 院区`；公共池任务单独放 `totals.taskUnassigned` |
| 演示账号 | `DEMO/campus2`（`CAMPUS_ADMIN`、绑二院区 org 4、只授 `data.bed.manage`）：只看本院区 27 床、改/删/建一院区一律 403 |
| 前端 | 床位页加「院区」列 + 范围提示条；「组织节点」下拉直接取报表的院区清单（campus2 默认就是二院区，不会一点就 403）；新增 `/reports` 院区报表页（汇总卡 + 院区表格 + 合计对账行） |

```powershell
pwsh scripts/report-scope-smoke.ps1   # 57 条用例（v3.6 起含报表区间与 CSV 导出），需后端 38080 在跑（前置：seed_l1e 已执行）
```

v3.5 实测：38 条全 PASS（campus2 列表 27 张全在 org 4、一院区床位读/改/删/建四条 403、本院区建/改/删 200 且报表随建床实时 +1、admin ALL 91 床两院区、报表 campus2 单行 27 与列表对账、admin 双行且各院区之和 == 合计、staff1 床位与报表双 403）；v3.5 当时全链路 **363 条**（11+23+51+42+31+24+30+38+113）；`verify.ps1` 闸门通过。浏览器实测：campus2 登录只看到「工作台/床位管理/院区报表」三项菜单，床位页 31 条全是二院区、报表页提示「你的数据范围只到本院区（org 4）」且 1 行 31 床 51.6%；admin 两院区 2 行 91 床 33 在住 180 任务、合计行与行之和一致，新建床位对话框组织下拉两项、默认「示范养老机构（#1）」。

坑（本轮真跑才暴露）：

34. **口径迁移会把测试断言变成假红**：`ORG_ADMIN` 从默认 `SELF` 改成 `ALL` 后，`l1d-scope-smoke` 的「派单目录不含二院区护理员 staff2」立刻 FAIL——那不是回归，是断言本身绑在旧口径上。改法是同一条断言改成「ALL 目录含两个院区护理员」，并在脚本注释里写明新口径，而不是把 `ORG_ADMIN` 改回去。
35. **`DataScope.allows(null)` 恒为 true（公共池放行）**：`ensureInScope` 里必须先判 `campus == null` 再 403，否则组织树挂件异常、床位归不到任何院区时会**默默全放行**，比报错更危险。
36. **报表聚合要先算归属再 group by**：床位挂在楼层/房间时，一床对着多个上级组织，直接 `join organizations` 会重复计数。本实现把 `campus_of_bed` 放进子查询的标量子查询（`limit 1`），外层再 `group by campus_id, status`。
37. **PowerShell 单值管道不是数组**：`@($beds | ForEach-Object { $_.orgName } | Sort-Object -Unique)` 忘了外层 `@()` 时，结果是字符串，`$names[0]` 取到的是**第一个字**「示」，`-like '*二院区*'` 假失败。聚合后要按元素取值的，一律先 `@()` 包住。

### L1e 收尾：入住写路径补范围 + 报表区间与导出（v3.6）

v3.5 漏了一件事：**床位和报表收窄了，入住写路径没收窄**。`AdmissionService` 的 `admit/transfer/leave/discharge` 只 `requireBed` 判床位存在，院区管理员拿着 `elderId` 就能把一院区的老人暂离/退院，拿着 `bedId` 就能把别院区的老人塞进二院区的床。床位页 403 了，业务动作照样能改库。

| 判定点 | v3.6 口径 |
|---|---|
| 老人归属 | `current_bed_id → campusOfBed` 归院区；`tenantWide`（ALL）放行；**无床位＝公共池放行**；否则 403「该长者档案属于其他院区，不在你的数据范围」 |
| 是否沿用档案豁免 | **不沿用**。档案读路径「有 `data.elder.manage` 就豁免」在入住写路径上等于「有档案权限就能跨院区搬人」，所以这里纯 scope 判定 |
| 目标床位 | 一律 `BedService.ensureBedInScope(toBedId)`（原 `private ensureInScope` 的 public 版）→ 跨院区 403「该床位属于其他院区，不在你的数据范围」 |
| 结果 | **跨院区转床默认禁止**；机构管理员（ALL）不受限；公共池老人可以入住到自己的院区 |
| 校验顺序 | 存在 404 → 老人范围 403 → 业务前置（身故/在住/无床位/同床）→ 目标床位范围 403 → 床位空闲 400 |

报表 v3.6 加两件事，**不改表**：

| 能力 | 口径 |
|---|---|
| `from`/`to` 区间 | `yyyy-MM-dd`，`to` 当天含（`to+1天 atStartOfDay` 做上界，不写 `date()` 以免废索引）；`from>to` 400「from 不能晚于 to」，非法 400「from 必须是 yyyy-MM-dd 格式的日期」 |
| 吃区间的字段 | 任务 `care_tasks.created_at`；入住/退院 `resident_stay_records.operated_at`（ADMISSION 归 `to_bed_id` 的床、DISCHARGE 归 `from_bed_id` 的床，TRANSFER/LEAVE 不计） |
| 不吃区间的字段 | 床位四态与在住人数是**当前快照**，没有历史表；响应 `range.scope` 用一句人话讲清楚，前端直接展示 |
| CSV 导出 | `GET /api/v1/reports/campus-overview/export`：`campusOverviewCsv` 直接调 `campusOverview`，**与页面同一份聚合**；UTF-8 BOM、`attachment; filename="campus-report-{tenantId}-{span}.csv"`、额外头 `X-Report-Rows`、审计 `report.campus.export` |
| 前端 | 报表页加日期区间（选完自动刷新）+「清空区间」+「导出 CSV」；第 6 卡与末两列随 `range.applied` 在「累计 / 区间」之间切标签；`http.download` 处理 blob、401 先续期一次、从 `content-disposition` 取文件名 |

```powershell
pwsh scripts/report-scope-smoke.ps1     # 57 条（新增 19 条：区间 applied/快照一致性/两个 400/导出头 + BOM + 5 行结构 + 对账 + staff1 403 + 无 token 401）
pwsh scripts/admission-scope-smoke.ps1 # 35 条（跨院区暂离/退院/转床 403 且数据未动、本院区转床 200 再复原、公共池老人入住到本院区床）
pwsh scripts/all-smoke.ps1             # 十二组串联（v3.8 起含 l1d-elder-org 与 scope-detail，504 条），逐组日志 work\tmp\chain_v38_<组>.log
```

实测：`report-scope-smoke` 57 条全 PASS、`admission-scope-smoke` 35 条全 PASS，十组全链路 **417 条**（11+23+51+42+31+24+30+57+35+113）exit 0、零 FAIL，`verify.ps1` 闸门通过（当时口径，v3.7 后为十一组 464 条，v3.8 后为十二组 504 条）。浏览器实测：admin `/reports` 全量 2 院区 / 96 床 / 35 在住 / 189 任务 / 60 入住 · 25 退院；选 2026-12-26 至 2026-12-26 后列标签自动变「区间入住 / 区间退院」、第 6 卡变「区间入住 / 退院」、区间提示条变绿并显示「任务按创建时间、入住/退院按办理时间落在区间内计数；床位与在住是当前快照，不受区间影响」，出现「清空区间」按钮；点「导出 CSV」提示成功，经前端代理复核响应 `text/csv;charset=UTF-8`、`attachment; filename="campus-report-1-all.csv"`、15 列表头含区间两列、数据行 `1,示范养老机构,ORG,63,45,18,0,28.6,18,151,24,85,42,41,23`。

坑（本轮真跑才暴露）：

- **时间条件函数不能绑死 SQL 别名**：`taskUnassigned` 的别名是 `t`，却复用了写死 `ct` 的版本，一带区间就 500 `Unknown column 'ct.created_at'`。时间条件要收「列名」参数（`timeCond("t.created_at", from, to)`），别按查询各写一份。
- **CSV 多一个空白行**：合计行 `csvRow` 自带结尾 `\n`，注释段又以 `"\n# "` 开头 → 拼出空行，行数被断成 7。改成 `sb.append("# ")` 追加，断言侧同时过滤空行；纯文本格式的边界只能靠「数行 + 断言首末行」兜住。
38. **PowerShell 里 `J (Req ...).data` 会被解析成 `J ((Req ...).data)`**：取到 `$null` 传进 `J`，报 `ConvertFrom-Json: InputObject 为 null`，且报错只显示函数定义行（line 33/35），完全定位不到调用点。修法是加一层 helper `function D($resp) { (J $resp).data }`，之后所有取 `.data` 一律写 `D (Req ...)`，并在 `J` 内加空响应体守卫（抛错时带 `$MyInvocation.ScriptLineNumber`）。

### 自定义数据范围 `data_scope_details`（v3.7）

`data_scope_details` 表从 V1 就在，但一直「有表、有解析、没入口、没数据」。v3.7 把它补成可配可验，顺手修了两个更严重的口径错误。

| 维度 | v3.6 及以前 | v3.7 |
|---|---|---|
| CUSTOM 可见集 | 明细 ∪ 账号绑定组织 | **明细本身**（不并入绑定组织） |
| CUSTOM 明细为空 | 退化成租户级（静默全量） | **空范围**，只剩 `org_id` 为空的公共池任务 |
| 明细可落的节点 | 未约束 | 只 `ORG` / `CAMPUS`（楼层/房间节点在范围比对里永远匹配不上院区） |
| 任务侧抢单池 | `in(org_id, poolOrgs)`，空集合行为不确定 | 空范围显式收成 `org_id IS NULL` |

接口与前端：

| 对象 | 内容 |
|---|---|
| `GET /api/v1/roles/{id}/scope` | `{roleId,dataScopeType,orgIds,candidates}`，`candidates` 只含 `ORG`/`CAMPUS`（带 `path`），审计 `role.scope.get` |
| `PUT /api/v1/roles/{id}/scope` | `{dataScopeType,orgIds}` 覆盖式：删明细 → 逐条插 → 改类型；CUSTOM 空明细 400「CUSTOM 至少要选一个组织；漏配明细等于这个角色什么都看不到」、非 CUSTOM 带明细 400「只有 CUSTOM 才需要组织明细」、组织不存在/停用/跨租户 400、非 ORG/CAMPUS 400；审计 `role.scope.set` |
| `PATCH /api/v1/roles/{id}` | 改类型时：离开 CUSTOM 清明细（防「改回来静默复活旧组织」），改成 CUSTOM 而无明细 400 |
| 生效时机 | 范围每请求重算，**不用重新登录**（改权限点才要重登） |
| 前端 | 角色页操作列「数据范围」→ 对话框：类型下拉 + 按类型变的口径说明 + CUSTOM 勾选组织（「名称 类型 path（#id）」+「已勾 N 个组织」），空明细前端拦一次 |

演示种子（`db/seed/seed_l1f_scope_detail.sql`，幂等）：角色 `FLOAT_NURSE`（机动护理员，`CUSTOM`，明细＝一院区＋二院区，只授 `data.care.execute`）+ 账号 `DEMO/nurse2`（绑一院区）。一条路径验两件事：跨院区抢活、改成只留一个院区后立刻收窄。

```powershell
pwsh scripts/scope-detail-smoke.ps1     # 47 条：范围读写 + 候选目录 + 403/401/404 + 三条任务可见性对照 + 两次实时收窄 + 五类 400 + 脏数据「CUSTOM+空明细」不回退成全量 + 复原 [1,4]
pwsh scripts/all-smoke.ps1              # 十二组串联（含 l1d-elder-org 与 scope-detail），逐组日志 work\tmp\chain_v38_<组>.log
```

实测：`scope-detail-smoke` 47 条全 PASS，十一组全链 **464 条**（11+23+51+42+31+24+30+57+35+47+113）exit 0、零 FAIL，`verify.ps1` 闸门通过。浏览器实测（admin `/roles` 27 行）：FLOAT_NURSE 类型列「自定义」，点「数据范围」弹窗标题「数据范围（决定这个角色能看到哪些院区）」、说明「只看下面勾选的组织集合，不并入账号绑定组织；一个组织都不勾等于这个角色什么都看不到（只剩租户公共池）」、两个候选、底部「已勾 2 个组织」；取消勾一院区 → 保存提示「数据范围已保存（对已有会话即时生效，不需要重新登录）」→ 接口 `orgIds=[4]`；现场建一条一院区未指派任务（id 236），nurse2 抢单池 `total=0`、admin 可见，验证后删除；重开回显「已勾 1 个」→ 勾回 → `orgIds=[1,4]`。

坑（本轮）：

39. **`JdbcTemplate.queryForList(sql, tenantId, ids.toArray())` 把数组当成一个实参**：`toArray()` 作为 varargs 尾巴传入时不再展开，第二个占位符绑到一个 `Object[]` 上，SQL 查 0 行。症状是 `PUT scope` 一律 400「有组织不存在：」，日志里没有 SQL 报错。修法是自己攒一维 `Object[] args` 再传。
- **CUSTOM 不能并入绑定组织**：`visible = 绑定组织 ∪ 明细` 会让明细只能放大不能收窄，绑一院区的机动护理员永远看得见一院区。改法是按「哪个角色给哪个范围」分类聚合，不是一个集合继续并。
- **空集合别交给 `in()`**：`in(org_id, 空集)` 的拼装结果随实现漂移（实测表现为公共池任务不可见），范围空了就该显式落到「只剩公共池」，否则「收窄到底」反而可能变成「什么都看得见」。

### 评估总分自动分档 + 等级来源落库（v5.59）

评估表从 V2 起就有 `score` / `level`，可 `level` 一直靠人填、也没留来源：同一个 88 分，今天写「轻度失能」、换个人写「半失能」，页面上问不出「这等级谁定的」。这一版只给「等级留空」这条路径一个确定答案，并把来源留痕：

- 新建 `LevelRule`（只对演示量表 `MZ_42195`）：≥90 能力完好 / 70–89 轻度失能 / 50–69 中度失能 / 30–49 重度失能 / <30 完全失能；规则原文常量标「项目演示口径，待机构确认」。`GB38600_RISK` / `LTCI_DISABILITY` 回「X 未定义自动分档，等级需人工填写」。
- `AssessmentService.create`：`level` 去空格非空 → 原样保留 + `level_source=MANUAL`（人工优先、绝不覆盖）；留空且量表有规则且有分数 → 自动填 + `level_source=AUTO`；留空且无规则 → 等级留空 + 回 `levelRule` 说明。
- `AssessmentService.listByElder`：以库里 `level_source` 判绿标；历史「等级空 + 有分数」的行给「建议：X（按 规则 算，未落库）」；有等级但无来源的老记录写「未标记来源（V11 之前的历史记录）」，不猜。
- **`V11__l1a_assessment_level_source.sql`**：`assessments` 加 `level_source VARCHAR(16) NULL`（`AUTO` / `MANUAL` / `NULL`＝V11 之前），只加列、表数仍 45。第一版把 `levelAuto` 做成瞬态字段，真机发现列表里那条自动算出的 88 分显示成「人工填写」——等级一进 `level`，瞬态标记就丢了，所以必须落库。
- 前端 `ElderDetailPanel.vue`：等级列绿标（自动）/ 灰标（人工或未标记）/「（未定）」；新增「等级依据」列（`min-width=220`）显示规则原文 / `人工填写` / `未标记来源（V11 之前的历史记录）` / `GB38600_RISK 未定义自动分档，等级需人工填写`；新增评估表单等级 placeholder 改成 `留空则按 MZ_42195 演示分档自动判定`。
- 契约 `l1a-elder.yaml`：`AssessmentPayload.level` 描述改「人工填的优先；留空且量表有规则时服务端自动判定」；`Assessment` 加 `levelSource` + 瞬态 `levelAuto`。
- 冒烟 `l1a-smoke.ps1` 加 5 条（85 自动 / 72.5 人工不被覆盖 / `GB38600_RISK` 12 分不瞎猜 / 列表 6 条 / `levelSource` 断言），71 → **76 条**，全链 **1109**。
- 真机四态（`DEMO/admin`，`SCOPE-A-75370 范围甲` 评估记录）：分数 88 留空 → 绿标 `轻度失能` + 规则原文；72.5 + 人工 `半失能` → 灰标 + `人工填写`；`GB38600_RISK` + 12 留空 → `（未定）` + 无规则说明；库里 `level_source` 为 NULL 的老记录 → 灰标 + `未标记来源（V11 之前的历史记录）`。

**刻意不做**：不做加权 / 分项规则引擎；`levelAuto` 不落库（只落 `level_source`）；**不把评估等级自动同步到档案 `care_level`**（运营口径 vs 量表口径，自动同步会悄悄改掉照护计划）。

### 月度费用账单：按月把钱算清楚，账期唯一、账单是快照（v5.60）

L2 结算一直排在「费用模块开工前」，因为真正难的是收款流水与长护险申报，那两块现在一个接口都没有。这一版只做能闭环的一步：**按月把一位老人的账算出来、明细看得见**，无新建页面、无新菜单节点。

- 迁移 **V12**：新建 `fee_bills` + `bill_items`，业务表 45 → **47**；两表都是流水（**没有 `deleted_at`**），唯一键列全 `NOT NULL`、时间列一律 `DATETIME(3)`，自检 `R0` 同步 47。
- 口径（演示价目，界面原样显示）：一张账单 = 一位老人 + 一个自然月（`period` = `YYYY-MM`）；床位费 **1200**、餐饮费 **900**、护理费按档案护理等级分档——能力完好/自理 **1200**、半失能/轻度失能 **1800**、失能/中度失能 **2400**、重度 **3000**、完全失能 **3600**、未评估/空 **1500**，全部按月计。半失能老人合计 **3900.00**，未评估 **3600.00**。
- 接口（挂 `/api/v1/elders/{id}/bills`，权限点**复用 `data.elder.manage`**，不新增权限点也不动套餐功能数）：`GET` 列表（账期倒序、带明细与 `priceRule`）、`POST /generate?period=`、`GET /{billId}`（归属不符 404）。
- 四条 400：`period` 空 / 不是 `YYYY-MM` / 月份越界 / 晚于当前月；另有「档案不是 `IN_CARE`」→ 400。同一 (租户, 老人, 账期) 已存在时 **幂等返回既有那张并 `repeat=true`**，不重复插。
- 范围校验单独写（`requireElderInScope`）：`ElderService.get` 的 `ensureInScope` 对有 `data.elder.manage` 的账号直接放行（历史口径），账单是整院区的钱，这里一律按 `DataScope.allows` 判、**不豁免权限点**。
- 前端 `ElderDetailPanel.vue` 新增「费用账单」tab：账期输入（默认当月）+「生成这个月的账单」+ 表格（账期 / 护理等级 / 金额 / 状态 / 生成时间 / 看明细）+ 明细对话框（项目 / 数量 / 单价 / 金额 / 备注 + 合计 + 价目口径原文）。
- 冒烟 `scripts/bills-smoke.ps1` **45 条**（含跨实例幂等：38081 不在线时该条自动跳过）；`all-smoke.ps1` 第 **15** 组，全链合计 **1109 → 1077**（**中途口径**：同轮末 `platform-smoke` 按契约重建为 207 条，终态是 15 组 **1111** 条，见 v5.61 条目）。契约 `docs/contracts/l2-bill.yaml`（3 路径 / 5 schema）。
- **刻意不做**（v5.60 当时的清单；`payments` 已在 v5.80 建、状态流转已到 `SETTLED`，见下文「收款流水」小节）：`report_snapshots`、长护险申报、账单删除（流水禁删；「纠错走新增更正账单」是 L2 收口目标口径，**本版无更正路径**，见方案 §4.78）、价目表（没机构报价，建了就是空表）。

### 月度汇总按院区筛：院区在账上，所以账和钱一起收窄（v7.15）

`GET /api/v1/bills/summary` 与 `/bills/summary/export` 加 `orgId`——上一版筛了「谁收的」，多院区机构对账还得问「二院区这个月应收多少、收了多少」。

- **口径跟筛人正好相反**：院区是账单上的属性（`org_id` 优先、为空按床位推导，同一套 `orgIdOf`），所以筛院区是「账和钱一起收窄」——`amount`／`billCount`／`elderCount`／`receivedAmount`／`byOrg`／`byCareLevel`／`byOperator` 全部只剩这个院区那一份，`outstandingAmount` ＝ 该院区应收 − 该院区已收。
- 两层可叠加（先院区再经手人），叠加时「按经手人」那段只算该院区凭证：同一个人两个院区都收过钱，叠加后只剩这个院区那几笔——不这么做，「叠加」看起来对、人的钱其实是全院区的。
- 范围外／不存在的院区不报错：对齐 `PaymentService.flow` 的写法（`orgFilter != null && !Objects.equals(orgFilter, org)` 就跳过），整表回 0 行、HTTP 200；回显的 `orgId`／`orgName` 仍是传进来的那个（不因没数据变 null），查不到名字写「院区 #<id>」。
- 实现是委托不是重写：一参／两参 `summary` 各一行委托到三参 `summary(rawPeriod, rawOperator, Long orgFilter)`；循环里在 `scope.allows` 之后、算钱之前按院区跳过；`orgFilterName` 单独查一次名（筛后的院区可能不在任何账单里）；`statusNote` 条件拼接说明；`Summary` 加 `orgId`／`orgName`，`summaryCsv` 同构三参。
- 导出多一行、段序不变：表头区「价目」之后按筛各多一行，先经手人后院区（`筛选：院区,<id> <名字>`），`X-Report-Rows` 随行数变（不筛 5、筛院区 4）。
- 冒烟新增 **13 条**（独立账期 2027-02；org1 老人 1469、org4 老人 31 各一张 ISSUED 100，`version=9941/9942`，各一笔张护士收款 60／40）：bills **566 → 579**、全链 17 组 **1736 → 1749**（656.2 秒 `FAIL_GROUPS=0`）、双实例 **23/23**、闸门通过、契约 18 路径 / 37 schema、jar 36,763,770。
- 这一版踩的坑：补丁脚本里（Python 非 raw 三引号）`-split "\r?\n"` 的 `\r`／`\n` 先被 Python 解释成真换行，写进 `.ps1` 就成了断行，导出两条断言一红一绿；改成 `-split [char]10`。**补丁脚本一律用 raw 字符串或落成 `.py` 再跑。**
### 账龄名单补权限点 + 批量退款逐张审计：把「纸上写了、代码里没做」的两处补上（v7.16）

`GET /bills/aging` 补 `data.elder.manage`；批量退款改为逐张落 `payment.refund`。两条都是上一版复核挑出来的「承诺与实现对不上」，而且都被冒烟的写法盖住了。

- **账龄名单原来是「只验 token」**：`/aging` 从 v6.5 起没有任何权限注解，而拦截器对没有注解的处理方法只验 token、连套餐权益都跳过——任何持 token 的账号（含 `t1staff`）都能把整张应收／逾期／催收名单（老人姓名、院区、欠款金额）拉走，契约写着 403、代码里从未发生。补的是同一行 `@RequiresPerm("data.elder.manage")`，与 `/aging/export`、`/summary` 同档。
- **批量退款没有逐张审计**：`batchRefund` 逐张调的是 `this.refund(...)`，同一个类内部调用不过切面代理，单张端点那行 `@Audit` 对批量一次都没触发，一次退三十笔账上只有 `payment.refund.batch` 一行。
- **补法**：内核新增 `AuditTrail`（`com.kangyang.core.audit`）——按当前登录人写（`tenant_id`／`operator_id`／`operator_name` 取 `TenantContext`，`ip`／`user_agent` 取请求头，`retain_until` 与切面同一把尺），**不抛出**、写库失败只降级落 `DroppedAuditStore`（钱已经退出去了，不能因为留痕失败把这张改成 failed）。批量里每张成功后写一行：`resource_id` = 账单 id，`after_digest` 带 `billNo`／`elderId`／`refunded`／`method`／`paymentId`／`overpaidRemaining`／`batch=true`。
- **没有做成「`refund()` 加注解 + 自注入自己」**：那会让单张退款一次落两行，现有断言全要跟着改；单张端点那条注解原样留着，两条路各写各的。
- **冒烟改水位法**：段前记 `max(id)`，段后断「新增行数 == 本批成功张数（4）」，另补「四条审计带四个不同单号（A/B/C/F）」「`resource_id` 点得回那张单」。原来那句全局 `count(*) -ge 4` 是拿绝对值护一个按批变化量——退 30 张只写 1 行也照样绿。
- **验证**：bills 单组 **582**（579 → 582）全 PASS、全链 **17 组 1752**、双实例 23/23、`verify.ps1` 闸门通过、`check_workspace --baseline` 新增 0；jar 36,767,696，零迁移、不动视图。


### 并发冲回只许成功一次 + 冲正先锁再读 + 审计到期台账三条口径（v7.17）



上一版复核剩的中危三条（F3／F13）和审计到期台账的口径三条（F4／F5／F6）在本版一起收。对调用方可见的变化只有一条：**同一笔收款被并发冲回时，只有第一路 200、其余 400「已经冲回过」**。



- **并发冲回（F13）**：锁账单行之后，用 `select bill_id, status, reversal_of from payments … for update`（锁定读）重取收款行再判一次。第一版写的是「锁后再 `selectById` 一次」，被三路并发冒烟当场打红——REPEATABLE READ 下普通 SELECT 读事务快照、同一条语句第二次调用还会被 MyBatis 一级缓存直接返回第一份对象，两种都看不到前一个事务刚提交的 `REVERSED`，于是三条 200、三条负数单。



- **冲正（F3）**：原单行锁挪到读实体之前（后到的看到 CANCELLED → 400）；`version` 撞 `uniq_bill_period_version` 时重算重试最多 3 次，不把并发暴露成 500；「先冲钱再冲账」的已收合计改锁定读，避免快照里还挂着已冲干净的收款而误回 400。锁用 `queryForList` 不用 `queryForObject`——账单不存在时后者抛 `EmptyResultDataAccessException`，「冲正不存在的账单 → 404」会变 500。



- **审计到期台账（F4／F5／F6）**：`today` 改取库 `curdate()`（过期行数是 SQL 用 curdate() 算的，回显走应用时钟就会跨日对不上）；新增 `V17__audit_logs_retain_index.sql` 给 `audit_logs(retain_until)` 加索引（一次台账 3 遍 count、一次预演 2 遍全表扫，十万行表上不能一直裸扫），`dev-up.ps1` 加 `idx:` 探针否则已有库会反复重跑撞「Duplicate key name」；预演 guards ③ 的口径从「ID 区间相等」改成「**每条 id 都落在归档里**」，并写明 `idFrom`／`idTo` 只是外包区间、**禁止按区间删**。



- **顺带修两条假红**：锁定事件「明细 id 倒序」原来要求窗口内 ≥2 条（只锁了一次就红）、`tenantCode=(平台通道)` 要求窗口内恰有一次平台通道锁定（隔一小时就红）。前者改成一条时只断「有且 ≤limit」，后者改用本脚本自己造的 DEMO 锁定 + 「平台通道那格不许混入租户名」。



- **验证**：bills 单组 **585**（582 → 585）、platform **263**（258 → 263）、全链 **17 组 1760** `FAIL_GROUPS=0`、双实例 23/23、`verify.ps1` 闸门通过、`check_workspace --baseline` 新增 0、jar 36,768,796，1 份迁移 V17、不动视图。



## 月度汇总按经手人筛：点一下谁，就只算谁收的钱（v7.14）

`GET /api/v1/bills/summary` 与 `/bills/summary/export` 加 `operator`——v7.13 把每个经手人的钱摆出来了，但对账真正要问的是「张护士这个月收了多少、还差多少没收到」，界面上得能点下去。

- **筛人只收窄「钱」，不收窄「账」**：账单上没有经手人（账单是应收，钱才认人）。筛完之后 `amount`（应收）、`billCount`、`elderCount` 仍是这个范围内的全部，只有「已收」那一族收窄：`receivedAmount`／`byOrg.received`／`byCareLevel.received`／`byOperator` 都只算这个人收的那部分。于是 `outstandingAmount` ＝ 全部应收 − 他收的，读法是「这个人手上还差多少补齐」，不是「这个人欠了多少」——这句话写进了 `statusNote`。
- 一处判据四处共用：`payLinesByBill` 的同一份明细先过 `filterByOperator` 再分发（算每张单净收款、算顶层已收、算院区/护理档已收、算按经手人分组），所以「各处相加 = 顶层」在筛后依然成立，冒烟三条分别断顶部、按院区、按护理档。不筛时直接返回同一份 map、不拷贝。
- `operator=__none__` 专指「没记操作人」那一桶（凭证的 `operator_name` 空串/空白）；`operator` 空串或纯空白当不筛；名字不存在回 200 + 0 笔；回显里 `__none__` 原样回（不翻译成人话），CSV 渲染成「未记录（接口直调）」。
- 导出跟随筛选：段序不变，表头区「价目」之后多一行 `筛选：经手人,<名字>`，`X-Report-Rows` 随行数变（不筛 6、筛后 4）。
- 冒烟新增 **18 条**（账期 2027-01，`2026-07/08/09/10/11/12` 都被上面几段占着，2026-11 还有一张真实 DRAFT 单）：bills **548 → 566**、全链 17 组 **1718 → 1736**（430.1 秒 `FAIL_GROUPS=0`）、双实例 **23/23**（新 jar 下再跑一次仍 23/23）、闸门通过、契约 18 路径 / 37 schema、jar 36,763,162。
- 这一版踩了自己的坑：换账期时用整文件字符串替换 `2026-11` → `2027-01`，连账龄段两张「已逾期」样本（`smoke-aging-D030`／`smoke-orgbucket-A`）一起改了，逾期样本变未来单，0–30 天桶空、44 天那张不进 31–60 天，八条断言连锁红；修法只能是按样本名定向替换整段字面量。**改账期不许全文件替换。**
### 月度汇总按经手人：对账到最后，问的还是「这笔谁收的」（v7.13）

`GET /api/v1/bills/summary` 加 `byOperator`（`BillSummaryCollector`：`operator`／`payments`／`amount`／`refunded`）——按院区、按护理档都有了，流水那边也能按经手人查，但真正拿去对账的月度汇总，只有「哪个院区收了多少」，没有「谁收的」。

- 与顶层 `receivedAmount` **同一批凭证**（`status=RECORDED` 且 `reversalOf` 为空，含退款负数单）：各行 `amount`（净额）相加恒等于 `receivedAmount`，各行 `refunded`（正数）相加等于本月退款总额——这不是第四份统计，是同一笔钱换个切法。
- 退款算进这个桶，因为「已收」本来就是净额；若只算正数收款，各行相加会比顶层多出退款那一截，两个数当面对不上。单行 `amount + refunded` = 这个人实际收到的钱。
- 冲回单不进：冲回一笔收款在库里是「原单置 `REVERSED` + 负数单且 `reversal_of` 非空」两条，都不满足判据；冒烟里专门造了「收 20 再冲回」的一对，断言桶数不变、人不在里面、已收与净额不动。
- `operator=null`（没记操作人的凭证）单独一桶排最后，不冒充真人：与 v7.12 流水侧同一套写法，排序 `null 最后 → 净额倒序 → 名称`。
- 只算 `DataScope` 范围内的账单（`inScopeBills`）：孤儿、范围外的钱一分都不进，与 `byOrg`／`byCareLevel` 同一套范围判定。
- `/bills/summary/export` 加一段 `按经手人`（表头 `段,经手人,凭证笔数,净额,其中退款`，未记录写「未记录（接口直调）」），每行计入 `X-Report-Rows`，表头区「口径」行补一句定义。
- 冒烟新增 **15 条**（独立账期 2026-07，含冲回负向）：bills **533 → 548**、全链 17 组 **1718**、双实例 23/23、契约 18 路径 / 37 schema。

### 收款流水按经手人筛：谁收的钱，点一下就只看那几笔（v7.12）

`GET /api/v1/bills/payments` 与 `/payments/export` 加 `operator`，`PaymentFlow` 加 `operator` 回显与 `byOperator` 分桶——退款那边 v7.8／v7.11 能问「谁退的」，收钱这边原来只能按院区／按方式看，钱进来了、账对上了，「这笔谁收的」还是没人答。

- `byOperator` 只算有效收款（与 `byOrg`／`byMethod` 同源）：各桶相加 = `recordedAmount`；被冲回的原单、负数冲回单、退款单都不进；孤儿账单的钱进 `orphanCount`；没记操作人的一桶 `operator=null`、单列排最后。
- 筛选用与 v7.11 同一套口径：操作人显示名精确匹配（trim 后比较）、`__none__`＝没记操作人、空／纯空白＝不筛、名字不存在回 200 + 0 笔；**筛选在统计之前做**——合计与三个分桶都按筛后全量算，与 `page`／`pageSize` 叠用时仍只裁 `list`。
- 导出跟随筛选：表头区多一行 `筛选：经手人,<名字>`（`__none__` 写「未记录（接口直调）」）、多一段 `按经手人合计（只算有效收款）：`，`X-Report-Rows` 是筛后行数。
- 顺手修掉一个藏了三个版本的错：`flowCsv` 原来经 `flow(2 参)` 取数、`list` 被裁到 200，**导出最多只导 200 行**；现直取 `buildFlow` 全量（仍受 `FLOW_LIMIT` 2000 约束）。
- 冒烟新增 **13 条**（独立账期 2026-08）：bills **520 → 533**、全链 17 组 **1703**、双实例 23/23、契约 18 路径 / 36 schema。

### 退款台账按经手人筛：点一个桶，就只看那几笔（v7.11）

`GET /api/v1/bills/refunds` 与 `/refunds/export` 加 `operator`：点 v7.8 的按经手人桶，就只看那几笔。**筛选在统计之前做**——`refundCount`／`refundAmount`／`orphan*`／`byOrg`／`byOperator`／`byMethod` 一律按筛后范围算，筛「张护士」时 `byOperator` 只剩一桶；若只筛明细、合计照旧，点完会看到总额没变，读的人第一反应是「筛选没生效」。

- `operator` 按操作人显示名精确匹配（trim 后比较）；空／纯空白＝不筛；`__none__`＝「没记操作人」那一桶（不能拿空串表示它，空串已经被「不筛」占了）；名字不存在回 200 + 0 笔 + 空表，不 400。
- 与 `page`／`pageSize` 可叠用：分页仍只裁 `list`，`rows` 是筛后的总条数。
- 导出跟随同一份筛选：表头区多一行 `筛选：经手人,<名字>`（`__none__` 写「未记录（接口直调）」），明细只含筛后的人；不筛就不打这一行。
- 冒烟 13 条用独立账期 `2026-09` 隔离（段前 0 笔 → 造 1 张多收单 + 5 笔退款：张护士 3／李会计 1／未记 1），bills **507 → 520**。

```
GET /api/v1/bills/refunds?period=2026-12&operator=张护士&page=2&pageSize=20
GET /api/v1/bills/refunds?period=2026-12&operator=__none__
GET /api/v1/bills/refunds/export?period=2026-12&operator=张护士
```

### 收款流水分页：同一台秤，换个账本也称一遍（v7.10）



v7.9 只修了退款台账那头，收款流水（`GET /bills/payments`）还是「一次摊平、上限 2000 行」。同一类毛病留着不修，下一个租户就会在收款这边撞上。这版把同一套做法搬过去，规矩一个字不新发明。



- **边界照抄**：`page` 默认 1（小于 1 回 400「页码从 1 开始」）、`pageSize` 默认 200、范围 1–500（越界回 400「每页条数要在 1–500 之间」），页数越过末尾回 200 + 空 `list` + `hasMore=false`；`FLOW_LIMIT` 含义改成「可分页区间总上限」。两处各定一套默认值，前端要记两套、实测要跑两种。
- **多出来的合计一个都不许跟着翻**：流水比退款多几项——`recordedCount`／`recordedAmount`（已收）、`reversed*`（已冲回）、`reversal*`（冲回单）、`refundCount`／`refundAmount`、`receivedAmount`（净额）、`orphan*`，加 `byOrg`／`byMethod`，全按全量。尤其 `receivedAmount` 必须与汇总相等，跟着页码走就自动对不上账。
- **老入口留一条路**：`flow(2 参数)` 委托到 `flow(4 参数)`，`flowCsv` 与内部调用不改签名；导出不分页，一次摊开 2000 行；`hasMore` 按位置判，不看 `list.size()==pageSize`。
- **冒烟 15 条，用独立账期隔离**：其它用例都占 `2026-12`，这版改用 `2026-10`——段前断言 `rows=0`，插 1 张 `ISSUED` 单（应收 100）+ 5 笔有效收款 11/12/13/14/15；四态分页、三页拼接 == `pageSize=500` 全量、第 2 页合计 == 全量、默认参数、三个 400、导出 5 行、清场回 0。bills 492 → **507**。



实测（2026-12-29，38080 + 38081）：全链 17 组 **1677**（**338.7 秒**）`FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过、契约 18 路径 / 35 schema（`PaymentFlow` 只加三个字段）、零迁移、库清洁（50 表 / 2 账单 / 0 收款 / 0 smoke / 6 明细）、jar **36,756,158**。



一个设计取舍：**分页只对明细有意义，不对聚合**。把「按院区／按方式」也分页，等于承认「合计可以只算一部分」，那和「已收要等于汇总」直接打架。



### 退款台账分页：一页一页翻，合计不跟着翻（v7.9）



v7.8 的台账是一次摊平、上限 2000 行；真到一年上千笔退款的租户，页面一次拉 2000 行、渲染卡，拉一半就以为「没数据了」。这版给明细分页，但**合计和三个分桶仍按全量**——翻页翻的是明细，不是口径。



- **只裁明细**：`page` 默认 1，`pageSize` 默认 200、范围 1–500；`REFUND_LIMIT=2000` 的含义改成「可分页区间的总上限」。`refundCount`／`refundAmount`／`orphan*`／`byOrg`／`byOperator`／`byMethod` 一律全量——翻到第 2 页看到的合计只剩那两笔，读的人第一反应是「总额怎么变了」。
- **参数非法回 400，翻过头回 200 空列表**：`page<1` 回「页码从 1 开始：page=」，`pageSize` 不在 1–500 回「每页条数要在 1–500 之间：pageSize=」；页数越过末尾给 200 + 空 `list` + `hasMore=false`（翻过头是正常操作，报错等于让前端猜边界）。
- **`hasMore` 不看 `list.size()==pageSize`**：整除时最后满页会误报还有下一页；改按「已取到全量的哪个位置 + 本页实际给了几条」判，页内不足即到底。
- **导出不分页**：`refundLedgerCsv` 走 4 参老入口（`buildRefundLedger`）一次摊开，导出件要么全、要么不给半截；老入口改成委托到 6 参方法，内部调用不用改签名。
- **冒烟 15 条**：造 1 张单（应收 100 收 200）+ 5 笔退款，page1/2/3 四态与 page4 空列表、三页 id 拼接 == `pageSize=500` 全量、第 2 页三桶之和 == 全量、默认参数、三个 400、导出 5 行全在且 `X-Report-Rows`==rows；清场回段前。bills 477 → **492**。
- **顺手修掉一个假 flaky**：全链第一次跑 `account-org` 时 C119 红（期望「改库降档、不 bump 代际号 → 60 秒内仍 200」得 403），单组重跑 159/0 复现不了。根在用例把 60 秒当成本次预热起算——C118 命中的可能是更早的旧条目、只剩几秒。改成预热前先 bump `entitlement` 代际号作废旧条目，断言与条数一个字没动。



实测（2026-12-29，38080 + 38081）：全链 17 组 **1662**（**333.1 秒**）`FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过、契约 18 路径 / 35 schema、零迁移、库清洁（50 表 / 2 账单 / 0 收款 / 0 smoke / 6 明细）。



### 退款台账按经手人：钱是谁退的，得能查到人（v7.8）



退款台账到 v7.4 有「按院区」「按方式」两维，明细里也带「操作人」一列，但没人能一眼回答「这个人一共退了多少、退了几笔」。这一版补第三维：`byOperator`。



- **同一套统计**：`byOperator` 与 `byOrg`、`byMethod` 在同一个循环里累加（同一批已过滤的退款单），各桶 `amount` 相加 = `refundAmount`、`count` 相加 = `refundCount`——多一次 SQL 就多一份口径，冒烟里用恒等式钉住。
- **空操作人单列、排最后**：`operator_name` 为空的历史退款自成一桶、`operator=null`；给它编「未知用户」混进人名单，等于在责任账上伪造一个经手人。
- **按金额倒序**：退得多的在前，同额按名字定序；异常桶沉底，与 `byOrg` 的「公共池最后」同一思路。
- **导出跟着加一段**：`refundLedgerCsv` 复用同一份 `RefundLedger`，在按院区之后、按退款方式之前插「按经手人（没记操作人的单列最后一桶）」，三段顺序与 JSON 一致；明细「操作人」列照原样保留（空的就是空，不塞占位文）。
- **冒烟怎么造出两个人**：退款端点永远记当前登录人，只能直接 SQL 插三笔（张护士 40／李会计 60／空操作人 10，单子应收 100 收 250）；断言各桶分开、null 桶排最后且值为 null、恒等式、金额倒序、CSV 段位置与三行金额、明细列、清场回桶前。冒烟 bills **465 → 477**、全链 **1647** `FAIL_GROUPS=0`、契约 **18 路径 / 35 schema**。

### 单张账单导出：一张能直接交给家属的单（v7.7）



v7.3–v7.6 把「多收的钱」补齐了，但看一张单本身还只有屏幕：家属要纸质单、会计要贴凭证，只能截图或手抄。这版补导出：`GET /api/v1/elders/{id}/bills/{billId}/export`。



- **同一份计算**：直接调 `FeeService#billCsv`（内部先 `getOfElder`），与详情端点同一个方法、同一套范围校验——不会出现「页面 3900、文件 3800」；账单不属于该老人／不存在都回 404；

- 抬头 12 行写全：账单号、长者（姓名＋档案号）、院区、账期带起止、护理等级、状态（**中文**；草稿单「草稿（还没出账，不算应收）」）、开具时间（草稿「未出账」）、应收、净收、累计已退、剩余多收、未收，再接价目原文；

- **净收含退款**（有效收款净额）；未收与剩余多收小于 0 记 0；累计已退与剩余多收复用 v7.5 两个瞬态字段——四个「钱」各说一件事，不合成一个「差额」；

- 明细逐行（项目/单位/数量/单价/金额/说明，数量去尾零）＋ 合计核对行（不一致时明写「别拿它当对账依据」）；金额两位小数、不加千分位；

- **不带身份证与手机号**（导出件会被转发、打印）；导出写审计 `elder.bill.export`（同日去重）、详情不写；`X-Report-Rows` = 明细行数。



实测：100 应收（明细 60＋40）＋130 收款 → 净收 130／剩余多收 30；退 30 后再导 → 净收 100／累计已退 30／剩余 0／已结清；草稿单 → 「未出账」且金额 0；404 两例、401／403；冒烟 bills 465、全链 1635、契约 18/34。



### 批量退款：清单上几十张，别一张一张点（v7.6）

v7.2 给了清单、v7.3 给了按钮，清单上站着四十几张时还是要一张一张点开档案填金额。这版补「一次退完」：`POST /api/v1/bills/refunds/batch`。

- **不整体回滚**：每张单的退款各自成立（自己的负数收款单、自己的审计行、自己的状态推进），逐张调既有单张退款；单张失败只写进这一条的 `error`（「没有多收」≠「账单不存在」），其余照退。返回 `succeeded + failed = total`，`refundedAmount` 只累加成功项；
- 不传 `ids` 就退清单本身：`GET /bills/aging` 的 `overpaidBills`（只含有档案的单、跨全部账期、按数据范围过滤），姓名与院区直接从清单带过来；
- `period` 是**过滤器**不是校验：只退那个账期的行，不存在的账期回 200 + 0 张；
- `method` 必填（一次退几十笔，钱怎么出去只能靠这一栏）；一次最多 **200 张**，超出 400，先拦数量不退到一半停下；
- 空清单回 200 + `total=0`（手滑点第二次不该报错）；每张单各自落 `payment.refund`，批量另写 `payment.refund.batch`。

实测：3 张多收（50／40／30）全退成 120、剩余多收归 0、再调 `total=0`、台账 +3 笔；显式 `ids` 混一张没有多收的与一张不存在的 → 1 成 2 败、成功的照样退；`method` 缺/非法 400、201 张 400、401／403。冒烟 bills 409 → **432**，全链 **1602**，契约 l2-bill **17 路径 / 34 schema**。

### 账单行带已退：看一张单不用跳台账（v7.5）

v7.4 的台账是全租户的退款流水；院长在档案页看某位长者的账单，想知道「这张单退过多少、还剩多少多收」，还得跳去台账按单号找。这版把两个数直接填到账单行上：

- `FeeBill` 加两个 `@TableField(exist = false)` **瞬态字段**（照 `items`／`priceRule` 的做法）：`refunded` = 该单累计已退（正数），`overpaid` = 有效收款净额 − 应收（小于 0 记 0）——**表不加列**，JSON 形状不变；
- 只在 `GET /elders/{id}/bills`（列表）与 `GET /elders/{id}/bills/{billId}`（详情）回填；出账／收款／冲回／退款结果里的 `bill` 这两字段是 null（那些动作的余额在手边的 `received`／`outstanding`／`overpaidRemaining` 里）；
- 净额不另算，直接复用 `receivedByBill`（账龄、汇总同一个函数），所以列表的 `overpaid`、账龄的 `overpaid`、台账的 `billOverpaid` 是同一个算法；
- 没退过的单给 `0.00` 不给 null——「退过 0 元」和「不知道退过多少」在屏幕上不能长得一样。

实测：部分退 30 → `refunded=30／overpaid=20`；全额退 30 → `30／0` 且 `SETTLED`；未退款的单全 `0.00`；详情与列表一致；台账两栏逐一相等；再退 20 → `50／0`（读端现算）；清场回段前。冒烟 bills 396 → **409**，全链 **1579**，契约 l2-bill 16 路径 / 31 schema。

### 退款台账：退出去的钱，得有一张自己的表（v7.4）

退款在收款流水里能看到，但流水按账期组织、一行只讲一张单这一次；`byOrg`／`byMethod` 只算有效收款，退款永远不进任何分组合计。所以「这个月退出去多少」得自己一行行加，「这张单退了几次、还剩多少多收」看不出来。这版单开一张台账 `GET /api/v1/bills/refunds`（+ `/refunds/export`）：

- 只列退款单（`RECORDED`、`reversal_of` 空、金额为负），**金额一律正数**——账上负数是为了减已收，报表按正数看；
- 每行补 `billDue` 应收、`billReceived` 净收（含退款，退完多收就归零）、`billRefunded` 该单累计已退、`billOverpaid` 剩余多收（小于 0 记 0）、`billStatus`；
- 两个过滤维度别混：`period` 按**账单账期**，`from`／`to` 按**退款发生时间**（两端含当天）；`period` 不传 = 全部账期（台账默认看全，不是「当前月」）；
- `byOrg`／`byMethod` 只算退款、各桶相加 = `refundAmount`（与流水那套「只算有效收款」相反，两条恒等式各自成立）；孤儿单列不进合计；
- 查询只读不写审计、导出写 `bill.refund.export`；17 列 CSV、`X-Report-Rows` = 明细条数。

实测（部分退 A 40 / 全额退 B 30）：台账 +2 笔 / +70 元，A 行 `40／200／220／40／20／ISSUED`、B 行 `30／100／100／30／0／SETTLED`；按院区与按方式增量对、`orgId` 与日期过滤、`from>to`／日期格式／未登录／t1staff 全挡住；清场回段前。冒烟 bills 368 → **396**，全链 **1566**，契约 l2-bill 16 路径 / 31 schema。

### 多收退款：清单后面得有一个能真按下去的按钮（v7.3）

v7.2 只给了「该退给谁」，没给「按什么退」——会计拿着清单还得去别的系统记一笔手工出账，系统里的多收一直挂着。这版补写端点 `POST /api/v1/elders/{id}/bills/{billId}/refund`：

- **退款不是冲回**：原收款单原样保留，另记一条 `status=RECORDED`、`reversal_of` 为空、`amount < 0` 的收款单；冲回是「这笔收错了」，会把原单置 `REVERSED` 并让负数单指向它；
- 它按既有「有效收款」判据（`RECORDED` 且 `reversal_of` 空）自动进「已收」净额，退完多收归零、`overpaid` 与 `overpaidBills` 自己消失——**不改表、不加「已退」列**；
- 三条边界：`refundAmount` 缺省 = 退全部多收；超过多收 → 400（消息带应收／已收／多收／本次／最多能退）；没有多收的单 → 400（不让人拿退款当预收退回用）；`DRAFT`／`CANCELLED` → 400；回单号独立键空间 `REF:{回单号}`、现金 `CASHREF-{billId}-{nanoTime}`，同号同额重放 → `repeat=true`；
- **账单状态两个方向都推**：退到应收之下 → `ISSUED`；退成「刚刚好」→ `SETTLED`。第一版只写了前一个方向，实测多收单（库里是 `ISSUED`）退完仍挂 `ISSUED`、继续被当欠款扫；
- 收款流水 `kind` 加第四态「退款」，`Flow` 加 `refundCount`／`refundAmount`／`receivedAmount`（净额 = 有效收款 − 退款，与汇总的「已收」同一个数），CSV 加「退款」与「已收（净额）」两行；`byOrg`／`byMethod` 仍只算有效收款，老恒等式（各桶相加 = `recordedAmount`）一条不动。

实测手测 22 条 + 冒烟 23 条全过（含跨实例打另一台、`repeat` 不重记、超退 400 带五个数）。冒烟 bills 345 → **368**，全链 **1538**，契约 l2-bill 14 路径 / 29 schema。

### 多收待退清单：知道总共退多少，还得知道退给谁（v7.2）

`overpaid` 只回答「几张、多少钱」，回答不了业务上最要紧的那句：这笔钱退给谁。这版给账龄加 `overpaidBills`（每张多收单一行、10 个字段）：

- `overpaid` = 已收 − 应收，恒 > 0——要退的是超出应收的那部分，不是收到的钱本身；
- 只收有档案的单：没有档案的进不了清单，只计入 `overpaid` 的张数金额（`statusNote` 写明这条）；
- 按多收金额降序（同额按 `elderId`、`billNo`），**不截断、不受 `topN` 影响**：退钱漏一个人就是漏一个人；
- 院区兜底与两份名单同一套：公共池「公共池（未指定院区）」，查不到名字「院区 #id」。

实测踩到一个坑：院区名原来只按 `byOrg` 查，而多收单不进 `byOrg`（它不是欠款），org4 那张的院区名退化成「院区 #4」——把 `overpaidBills` 的 `orgId` 并进查名集合才修正。导出在 `多收,N,M` 小计行之后紧跟明细表头（9 列）与逐行。实测造 org1／org4／公共池三张（多收 15／30／10）→ 3 条降序、院区名全对、`topN=1` 仍 3 条、导出 9 列 3 行，清场回基线。冒烟 bills 323 → **345**，全链 **1515**。

### 名单带院区：同一张表，院长和片区主管各看自己那摊（v7.1）

催收清单和到期提醒都是全租户一份，每行原来只有老人和账单——院长看到别的院区的单，只能靠老人名猜。这版每行补两个字段：

- `orgId`：老人所属院区，公共池（档案没绑院区）为 `null`；
- `orgName`：院区名；公共池固定「公共池（未指定院区）」，查不到兜「院区 #id」，与 `byOrg.name` 同一套写法；
- 院区信息在同一轮扫描已拿到，不另查库。

导出两段列名 8 → 9 列，在「老人姓名」后插「院区」；行数与 `X-Report-Rows` 不变。实测：造 org4／org1／公共池三张 → 各自院区写对、两份名单不串、导出 9 列，清场回基线。冒烟 bills 314 → **323**，全链 **1493**。
### 院区交叉：七桶摊到每个院区，院长能单看自己那摊（v7.0）

之前账龄有三张切面：全院七桶、每院区合计、全院到期名单。院长拿到的是「全院 7 天内到期 12 张」+「我这院区总共欠 4.2 万」——拼不出「我这一院区下周到期多少」。这版加 `byOrgBucket`：

- 每个院区一行，`cells` **恒七个**（顺序与七桶一致、**0 张的桶也给 0**，空桶不是「没算」）；
- 单元复用 `AgingBucket`，桶代码/标签只有一套，界面不用学第二套；
- 行序与 `byOrg` 完全一致（未收降序、公共池最后），两张表能并排看；
- 恒等式：每院区 `cells` 未收相加 = 该院区合计，全院区相加 = 七桶之和。

导出在「按院区」后加一段，行数恒为「院区数 × 7」。实测：基线 1 院区（7 天内 3900）→ 造两张分属两院区（7 天内 200 / 逾期 44 天 300）→ 2 行、跨院区不串、导出 14 行、`X-Report-Rows=29`、清场回基线。冒烟 bills 302 → **314**，全链 **1484**。

### 到期提醒：催收看「欠了多久」，提醒看「还剩几天」（v6.9）

七桶解决「谁下周该交钱」，但 `NOT_DUE_7` 只有张数和金额——具体是谁答不出来；催收清单又只收已经过期的单。这版给账龄加 `dueSoon`：

- **只取 7 天内到期**（`daysUntilDue` 恒 1..7）**且仍有未收的单**；到期当天算逾期第 0 天，进「0–30 天」桶、不进本清单；
- 按**剩余天数升序**排（越早到期越前，和催收清单正好反向），同天数按未收降序；
- **不截断、不受 `topN` 影响**——催收清单截断是因为「欠最久的 20 个」够用了，到期提醒反过来：7 天内就这么多，截断等于漏人。`topN=1` 时清单只剩 1 条，`dueSoon` 仍是全量。

导出也跟着加一段「到期提醒」（列含「剩余天数」，段头写「共 N 张…不截断」）。实测：基线 1 张（剩 2 天），造 4 张（剩 1／5／7／8 天）→ 清单 4 条按 1→2→5→7 升序，8 天那张不进、落「8–30 天」桶；`dueSoon` 条数 = 7 天内那桶的张数；`offenderBills` 不变。冒烟 bills 288 → **302**，全链 **1472**。

### 未到期拆三档：到期前该做的事，之前看不见（v6.8）

到 v6.7 为止账龄的「未到期」只有一档，「谁下周就该交钱」和「谁两个月后才到期」混在同一行数字里——看不出该先打给谁。这版把它拆成三档：

- **7 天内到期**（还剩 1–7 天）：该提醒了；
- **8–30 天到期**；
- **30 天以上到期**（31 天以上，或没有到期日可算）。

加上逾期四档，一共七桶。**只改分档不改口径**：还是同一批单，等式 `Σ七桶 = totals 未收 + 多收` 不变。

两条界线写死：**到期日当天算逾期第 0 天**（进「0–30 天」），但仍**不进催收清单**——付款期限是到期日当天结束，当天还算没违约；**没有到期日的单进「30 天以上到期」**，算不出天数就不编天数，放最宽一档，宁可它不出现在该催的名单里。

实测（2026-12-29）：造 5 张（剩 7／8／30／31 天 + 当天）各落各档、`offenderBills` 不变。冒烟 bills 281 → **288**，全链 **1458**。

### 账龄导出：把催收名单带走，且和页面上是同一批（v6.7）

账龄页能排出「谁欠得最久」，但催收是拿出去发给人看的动作——页面上的数带不走。这版加 `GET /bills/aging/export?asOf=&topN=`，直接调 `aging()` 再摊成 CSV，所以**文件里的五桶与页面上的五桶一分不差**：清单对不上，打电话的人和表上的人就不是同一批。

文件分五段：表头口径（观察日／只认已出账／范围／逾期定义）→ 合计与五桶（0 张的桶也打，少一档会让人以为漏了）→ 按院区／按护理档 → 多收（待退的钱，不混进欠款）→ 催收清单（段头写「共 N 张，这里显示前 M 张」）。

两个细节写死：**合计行的老人数留空**——五桶的老人数各自去重，同一老人跨两个桶会被数两次，相加不等于全租户，张数能加、人数不能；**导出写审计** `bill.aging.export`，整张欠款名单被导走要能追溯，`/aging` 自己仍是只读不写。

实测（2026-12-29）：3 张过期单 → 12 行、清单 182/90/29、`topN=1` → 10 行、`topN=0` → 400。冒烟 bills 264 → **281**，全链 **1451**。

### 账龄的催收清单：谁欠得最久，直接能打电话（v6.6）

账龄只回答「0–30 天里欠了 12,000」，回答不了「这 12,000 是谁的」。这一版补 `worstOffenders`：**只列已过期**（过了到期日）且仍有未收余额的单，按逾期天数降序、同天数按未收金额降序，取前 `topN` 条（默认 20，1..100，越界 400）。每行带老人 id／姓名／单号／账期／到期日／未收／逾期天数／桶。

两个口径写死：**未到期与到期日当天都不进清单**——「还没到日子」不该出现在催收名单里；`offenderBills` 报**截断前的总张数**，界面据此写「共 37 张，这里显示前 20 张」，只给 20 条不说总数，等于让人以为只有 20 个人欠钱。

实测（2026-12-29）：造 5 张过期单（182/90/59/29 天）后清单 4 条、顺序 182→90→59→29、姓名与档案一致、`offenderBills=4`；未到期那张没出现；`topN=1` 截成 1 条但仍报 4；`topN=0` 与 `101` 都 400。冒烟 bills 255 → **264**，全链 **1434**。

### 应收账龄：只认已出账，多收不算「欠得更久」（v6.5）

汇总回答「这个月一共欠多少」，回答不了「哪笔欠得最久、先催谁」。新增只读 `GET /api/v1/bills/aging?asOf=2026-12-29`：与 `/bills/summary` 的唯一差别是**只认 `status=ISSUED`**——草稿还没出账、谈不上逾期，`CANCELLED` 的原单已被负数冲正单抵掉，再算一次应收就是重复。

「欠多久」按 `periodEnd`（到期日）到 `asOf` 的天数分五桶 `NOT_DUE / D0_30 / D31_60 / D61_90 / D90P`。三条口径写进响应：**桶里只含仍有未收余额的单**（已结清只在 `totals` 计数）；**单张多收不进桶**、单列 `overpaid`（多收是待退的钱，混进账龄会把催收顺序读歪）；未到期不算逾期。恒等式 `Σbuckets = totals + overpaid`（实测 7700 = 7690 + 10）。

实测（2026-12-29）：一次造 9 张样本 → 五桶各 +1 张（未收 100..500）、`totals` 只 +7 张（草稿与作废不进）、+1560 元、已收 +70；`asOf` 写坏 400、无 token 401。冒烟 bills 234 → **255**，全链 **1425**。

### 到期处置先给边界：只预演、不删一行的「批次」（v6.4）

v5.98 只摆事实，删除规矩一直空着。规矩要能落地，第一步**不是写 DELETE，而是能看清这一批**——不知道会删掉哪 5,000 行、它们都是什么动作，任何批准都是盲批。

新增只读 `GET /api/v1/platform/audit-retention/purge-plan?maxRows=5000`：给出这一批的行数、ID 区间、按 action 分布、粗估占用，**不写文件、不删一行**，响应里 `executable` 恒 `false`。

五条口径写进响应 `guards`，删除入口落地前它们就是规矩的骨架：只取 `retain_until < 今天`；一次只算一批（默认 5000、上限 50000），下一批重新预演、**不连删**；先归档并校验（行数相等、ID 区间相等）通过才允许删；删除须显式批次号确认，不接受「删除全部」；删除动作本身写 `platform.audit.purge` 痕。

四个细节口径：无到期行时 `idFrom/idTo` 回 `null` 而非 0（0 号 id 会被读成「从 0 开始删」）；`oldestExpiredRetainUntil` 取**全库**最早；`estBytes` 是粗估（表均字节 × 本批行数）；`maxRows` 越界（< 1 或 > 50000）直接 400——0 是「删 0 行」的假动作、100 万是「一把删光」。

实测（2026-12-29）：无到期行 → `eligible=0/batch=0/idFrom=null/oldest=null/byAction=[]`；造三条已到期痕后 `maxRows=2` → `eligible=3/batch=2/idFrom=116985/idTo=116986/byAction=A=2`，`maxRows=5000` → `batch=3/byAction=A=2+B=1/oldest=2026-12-26/estBytes=873`；`maxRows=0`／`999999` 都 400、无 token 401、租户 token 403。冒烟 252 → **258**，全链 **1404**。
### 三个动作一次查痕：33 次再降到 31 次（v6.3）

v6.2 之后还剩三次「按 action 查最近一条痕」——三个平台维护写端点的摘要断言各查一次。这版把三个端点**先全按完**、再一次取回三条痕：三个 `action` 互不相同，各自 `order by id desc limit 1` 取到的必然是本次那条，不会串。一条多语句返回三行（`标签 + tab + 摘要`），按首字符分流回各自的断言。

原计划顺带把造样本改成 `insert … on duplicate key update`，**落空**：`audit_logs` 只有 `PRIMARY(id)` 和三个普通索引，没有 `(tenant_id, action, resource_id)` 唯一键，`on duplicate key update` 无从触发；反向加这个唯一键也不行——现有审计里「同 action + 同 resource_id」的重复分组 **1,255 组、9,530 行**（重复按按钮、重复导出、反复登录失败都是真实事件），加键等于丢历史。造样本维持「先删后插」。

实测（2026-12-29）：252 条 **42,848 ms**（v6.2 43,871，再省 **1.0 秒 / 2.3%**）；SQL 33 → **31 次**（26,769 → 25,962 ms）；全链 17 组 **284.9 秒**，平台组 44.2 秒。

**提速到此收束**：剩下 31 次每次夹在 HTTP 之间守着一个时点，再合就是拿证据换秒数；单次约 838 ms 是 `docker exec` 的进程启动固定成本，v6.1 已排掉换传参与常驻会话。继续抠的收益已低于改一个业务端点。
### 合并相邻 SQL：45 次降到 33 次，一组快 7.9 秒（v6.2）

v6.1 量出来「45 次 `docker exec` 占 67%」，结论是别拆、要快就合并。这版把**中间没有 HTTP 调用**的相邻查询并成一次：`delete`+`insert` 造样本 4 处、清场 `delete`+回读 2 处、`count(*)`+`max(id)` 2 处、两个 `count` 合成 `count(case when … then 1 end)` 2 处、`min`+`max` 1 处、同一条 count 在断言和详情里各查一次 1 处——**45 → 33 次**。

多语句的输出只取最后一行 `select`（`Select-Object -Last 1`），两列按 tab 拆；`mysql -N -B` 不输出 DML 结果行，所以「先删后插再查」不会错位。

实测（2026-12-29）：252 条 **43,871 ms**（v6.1 51,794 ms，**省 7.9 秒 / 15.3%**）；SQL 33 次 26,769 ms；HTTP 230 次 7,861 ms 不变。全链 17 组 **286.9 秒**，平台组 52.5 → **44.1 秒**。

**中间夹 HTTP 的一律不并**：造痕→请求→查痕、请求前后各取一次库计数，合并会把两个时点压成一个，「这个端点不写库」这条断言就被自己的优化弄丢。
### 先量，别先拆：一组 52 秒里 34 秒是 `docker exec`（v6.1）

252 条跑 52 秒，第一反应是「拆成几组跑」。这版先装表再决定：结论是**不拆**。

- `platform-smoke.ps1` 的 `Check` 记「距上一条 `Check` 的毫秒」（含自己的准备与断言计算），`Req`/`Sql` 另累计次数与耗时，末尾打一行 `TIMING total=… req=… sql=…`；加 `-Timing` 再打最慢 15 段。
- `all-smoke.ps1` 每组行尾加 `t=…s`，末行加 `TOTAL_MS=`（原 `GROUPS=… FAIL_GROUPS=…` 格式未动）。

实测（2026-12-29）：平台组 51,794 ms / 252 条（平均 200 ms）；其中 HTTP 230 次 8,091 ms（35 ms/次）、**SQL 45 次 34,742 ms（772 ms/次，占 67%）**。全链 17 组 292.6 秒；除 `brand`（83 s，含 60 s 限流等待）、`account-org`（66.6 s）、`platform`（52.5 s），其余 14 组合计约 90 秒。

**拆不省**：每份拆出来的脚本都得自己登录、自己造前置租户，45 次 `docker exec` 一次不少，而平台组只占全链 18%。要快就合并 SQL（相邻查询能并成一条就别分两次），不是拆文件。换 `docker -e` 传参不省（709 vs 789 ms），宿主机也没有 `mysql.exe`。
### 先收成一句：几个开着、几个红了（v6.0）

三行摆出来之后，运维问的还是那句「现在到底有没有事」。`GET /platform/maintenance/jobs` 的 `data` 现在多一层 `summary`：`jobs` / `enabled` / `staleCount` / `unknownCount` / `oldestRunAt`。

**`staleCount=0` 不等于「都正常」**，这是这版唯一真正要坚持的：`unknownCount` 数的是 `stale=null`（`on-change` 任务或没有痕，本来就不该判）。只给一个 `staleCount` 就等于让「不知道」冒充「正常」——运维看到 `0` 以为万事大吉，实际可能有两项压根没法判。

`oldestRunAt` 取三行 `at` 里最早那个：定长 `yyyy-MM-dd HH:mm:ss`，字典序即时间序，直接比字符串，不解析成时间。

实测（2026-12-29）：常态 `staleCount=0 / unknownCount=1 / oldestRunAt=2026-12-29 00:21:04`；造一条 5 天前的痕 → `1 / 1`，`oldestRunAt` 指到 `2026-12-24 00:29:32`；清掉造痕 → 两个数回前置值。

冒烟 **247 → 252**（+5）；全链 17 组 **1398**、双实例 23/23、闸门通过；契约仍 **26 路径 / 38 schema**。

### 红点之外，再给一个「晚了多久」（v5.99）

v5.94 的 `stale` 只回答「该跑而没跑了吗」。运维看到红点，下一个问题永远是「晚了 3 小时还是三天」——`lastRun.at` 就在同一屏上，却要人自己去减。

这版把这道减法做进响应：`staleHours` = 距上次痕的小时数（一位小数），**只在 `stale=true` 时给值**。`stale=false` 回 `null` 而不是 `0`（`0` 会被读成「刚好赶上」）；`stale=null`（`on-change` 或没痕）也回 `null`，不给 `-1` 这种能被当真数值用的哨兵。三种状态各有各的话说。

一个小细节：它和 `stale` 用**同一对** `lastAt` / `dbNow` 算，不另取一次 `now()`——否则可能出现「`stale=true` 但只晚了 1 小时」这种自相矛盾的输出（阈值是 48 小时）。

实测（2026-12-29）：造 5 天前的痕 → `stale=true` / `staleHours=120.0`；造 50.5 小时前 → `50.5`（一位小数生效）；改回 `now()` → `false` / `null`；订阅清扫（`on-change`）→ `null` / `null`。造痕用完即删，`0` 行残留。

冒烟 **244 → 247**（+3）；全链 17 组 **1393**、双实例 23/23、闸门通过；契约 **26 路径 / 38 schema**（只加字段）。

### 六年的审计什么时候到期（v5.98）

`audit_logs` 每行都带 `retain_until = created_at + 6 年`，可到期之后怎么处置一直没定，也没有观测手段——「要不要清、从哪年清、一次掉多少」只能靠猜。这版只做一件事：把事实摆出来，**一个字节都不删**。

`GET /api/v1/platform/audit-retention` 一次给全：总量、已过期、30 天内到期、最早/最晚到期日、最早一条痕的时间、按 `retain_until` 年份分组（各行相加等于总量）与表大小（`data_length + index_length`）。响应里带一句 `deletionPolicy`，把「到期删除须单独立规矩并经用户批准」写在接口本身，免得后来的人以为这里只差一个 `DELETE`。

实测（2026-12-28）：**112,036 行**全部在 `2032-12-26 ~ 2032-12-28` 到期，表 **32 MB**，当前过期 **0**、30 天内到期 **0**，最早一条痕是 `2026-12-26 16:37:35`。不挂 `@Audit`（这屏会被反复刷新）；`tableBytes` 取不到回 0 而不 500。

冒烟 **237 → 244**（+7，含「请求前后库计数不变，端点确实不写审计」）；全链 17 组 **1390**、双实例 23/23、闸门通过；契约 **26 路径 / 38 schema**。

### 总览里的「上次跑了什么」算上手动那一次（v5.97）

`GET /api/v1/platform/maintenance/jobs` 的 `lastRun` 原来只查 cron 痕（`auto*`）。v5.95 补了三个平台手动入口之后，这里就有一个别扭的场面：人刚按完「记录今天的在住快照」，回到总览看到的还是昨晚 23:55 那条，或者 `null`。

这版改成「一个任务两条痕动作、取最新那条」：每项多回一个 `manualAction`，`lastRun` 在 cron 痕与手动痕里按 id 倒序取第一条，并回 `trigger`（`cron` / `manual`）说明是谁触发的。`detail` 仍是 `after_digest` 原文——v5.96 之后手动入口也有摘要，所以「刚点了什么」在总览上直接看得到：

```
occupancy-snapshot    trigger=manual  at=2026-12-28 23:53:26  instance=[]  stale=false  detail={"date": "2026-12-28", "tenants": 3, "written": 5}
audit-read-day-purge  trigger=manual  at=2026-12-28 23:50:53  instance=[]  stale=false  detail={"purged": 0, "keepFrom": "2026-11-28", "retainDays": 30}
```

手动痕没有实例号（平台入口是「这个实例内的操作」），`instance` 如实为 `null`，不编一个。契约里该字段因此放宽成 `['string','null']`。连带一条口径：`stale`（该跑而没跑）也按最新痕判——人手动补跑过就算跑过，不算「该跑没跑」。

冒烟 **234 → 237**（+3），另改两条老断言的口径（`detail`/`instance` 允许 `null`；清掉造痕后不再要求 `lastRun=null`，只要求「不再指向造的那条且 `stale` 不为 true」）。全链 17 组 **1383**、双实例 23/23、闸门通过。

### 审计里补「这一次产生了什么」（v5.96）

`@Audit` 一直只记「谁、什么时候、对什么、成没成」，不碰入参和返回值——三个平台维护写端点（标记清扫、订阅清扫、手动快照）的痕 `after_digest` 因此全是 `null`，审计答得了「有人按过」，答不了「删了几行、记了几个租户几行」。

这版给注解加 `after`（**SpEL 表达式**，根变量 `#result` 是返回值，**只在成功返回后求值**，解析后缓存），三个端点标 `after = "#result.data"`：

```
purgeReadDay          {"purged": 0, "keepFrom": "2026-11-28", "retainDays": 30}
snapshotOccupancy     {"date": "2026-12-28", "tenants": 3, "written": 5}
sweep                 {"toGrace": 0, "toExpired": 0, "tenantsExpired": 0, "tenantsGraceExtended": 0}
```

摘要形状是**固定白名单**：`Map` 或 Java record 组件；值只留数字、字符串、布尔、null，日期时间转 ISO；列表与嵌套对象跳过（`toJson` 会把它们变成 `"{a=1}"` 这种没法用的字符串）。求值失败、类型不认识、超 800 字符一律**不落摘要**、这一行照写——审计留痕不能把已经成功的业务打成 500。

只给这三个端点标真，其余 106 处不动：读类的产出就是响应体本身，写类多数只关心「改了没改」，摘要没有增量信息。

如实记一处差异：订阅清扫摘要里**没有 `changed`**——它是 `Report` 上的方法而不是 record 组件；要看这轮动没动，四个计数相加即可。

顺手修掉 v5.95 自己埋的假红：快照冒烟原来断言「库里当天行数差 = `written`」，当天已有行（23:55 的 cron 已记过）时 upsert 原地更新、差值为 0，必红。改成「原为空→差=written；已有→行数不变且 written≥tenants」，两条路径都实跑过。

冒烟 **231 → 234 条**（+3）、全链 **1380**、双实例 23/23、闸门 R0 49/49。零迁移、业务表仍 **49**。

### 手动触发在住快照（v5.95）

三个 cron 到 v5.94 有两个平台手动入口，在住快照只有租户侧 `POST /reports/occupancy/snapshot`——得先钻进某个租户语境，还只覆盖那一个租户和本人数据范围。运维刚补录床位、刚改档案归属，想让今天的快照立刻跟上，平台侧点不动。

`POST /api/v1/platform/maintenance/snapshot-occupancy` 补上：遍历 `status=1` 租户的全部院区，与 23:55 的 cron **共用** `recordAllTenants`，返回 `{date, tenants, written}`。

**定时要单活，手动不要**：不接 `JobLease`、也不查「今天有没有痕」。`JobLease` 和今日痕是给 cron 防两台机器重复劳动的，照搬到手动入口就变成「今天跑过就不许再点」——运维正需要重算这一刻，按钮却灰掉，比没有入口更气人。幂等交给 `on duplicate key update`（`(tenant_id, campus_id, snapshot_date)` 唯一键，同日同院区原地更新），与 cron 撞上也只是重算同一份真实状态。审计 `platform.maintenance.snapshotOccupancy`，写类不去重。

实测（当天快照基线 0 行）：触发一次 → `{tenants:3, written:5}`、库里 5 行＝`written`；再触发仍 5 行（不翻倍）；审计 2 条；无 token 401、租户 token 403；按前置 `max(id)` 水位清场回 0 行。冒烟 **224 → 231 条**（+7）、全链 **1377**、双实例 23/23、闸门 R0 49/49。零迁移、业务表仍 **49**。

**现状记录**：`@Audit` 没有摘要参数、切面也不写入参与返回值，平台写类动作（`purgeReadDay`／`sweep`／`snapshotOccupancy`）的 `after_digest` 一律 `null`——审计答得了「谁按的、成没成」，答不了「这次记了几个租户几行」。要答得在服务层显式写摘要（`SystemAuditWriter` 就是这么做的），本版没做。

### 预计下次与「该跑没跑」（v5.94）

v5.93 那一屏只答「上次真跑过没有」，答不了「现在这个点该不该已经跑过」。同一端点加两个现算字段：

- `nextExpected`：当前生效 cron 经 `CronExpression.next(dbNow)` 算下次触发。cron 空或写错只让这一项回 `null`（`cron` 原文照显），**不让整屏 500**。
- `stale`：只在 `every-run` 且**真有痕**时判，痕旧过**两个周期**（hour→2h、day→48h）才 `true`。

**两个字段分开摆，不合成一个「状态」**：预计是预测、痕迹是事实，合成四态就会让预测盖住「到底跑过没有」——v5.93 刚守住的东西不能在这一版丢掉。`on-change`、无痕、痕在宽限内三种都回 `null`/`false` 而不是 `false`/`true`：**「不知道」不写「正常」，也不写「故障」**。宽限两个周期而非「过点即红」，是承认单次错过不是异常（时钟差、正在跑、被锁挡住）。

实测：基线 `nextExpected`＝`23:05:00`/`23:55:00`/`03:10:00`（第三项跨天），`stale` 全 `null`；造 5 天前 `autoOccupancySnapshot` 痕 → `stale=true`；`created_at` 改 `now()` → `false`；删痕回 `null`。

冒烟 **218 → 224 条**（+6）、全链 **1370**、双实例 23/23、闸门 R0 49/49。零迁移、业务表仍 **49**。

### 维护任务总览（v5.93）

三个 cron 在 v5.89–v5.92 都做成了「单活 + 留痕」，可「开没开、几点跑、判据是什么、最近真跑过没有」还散在 `application.yml` 和环境变量里。这版加一个只读端点把它们摆到一屏：`GET /api/v1/platform/maintenance/jobs`（`MaintenanceJobOverviewService`，不挂 `@Audit`——会被反复刷新，写审计是自造噪声）。

固定三项、顺序固定：`subscription-sweep`（订阅清扫，hour，`on-change`）、`occupancy-snapshot`（在住快照，day，`every-run`）、`audit-read-day-purge`（标记清扫，day，`every-run`，带 `retainDays`）。每项给 `enabled / cron（当前生效的配置值）/ period / traceAction / traceMode / note / lastRun`。

`lastRun` **只认痕**：取该 `traceAction` 在 `audit_logs` 的最近一条（`at / instance / result / detail`），**没有痕就是 `null`**。不按 cron 倒推——「跑过但没留痕」（订阅清扫 `changed=false`）与「压根没跑」处置完全不同，填空会把两者涂成一个样。实测把清扫 cron 临时改 `0/20` 起 38080：该任务 `lastRun` 立刻有值（`node-a`、`detail={"purged":0,"keepFrom":"2026-11-28","retainDays":30}`）而另两项仍 `null`；无 token 401、租户 token 403。

冒烟 **212 → 218 条**（+6，其中一条是「库里 `auto%` 痕的 action 集合与非空 `lastRun` 一一对上」的反推检查）；全链 **1364**、双实例 23/23、闸门 R0 49/49。零迁移、业务表仍 **49**。

### 三个定时任务全接单活（v5.92）

v5.91 只接了标记清扫，这版把订阅清扫（每小时）与在住快照（23:55）也接上——但**不是照抄一套参数**，因为三个任务「什么算有话说」不一样：

| 任务 | 周期键 | 判据 | 痕 |
|---|---|---|---|
| 标记清扫（03:10） | 天 | 锁 + 今日痕 | `autoPurgeReadDay`，每天一条 |
| 在住快照（23:55） | 天 | 锁 + 今日痕 | `autoOccupancySnapshot`，每天一条 |
| 订阅清扫（每小时第 5 分） | **小时** | **只有锁** | `autoSweepSubscriptions`，仅 `changed=true` 或 ERROR |

- 订阅清扫只加锁：它的痕只在有改动时写，没改动就没痕可当「这小时跑过」的判据。时钟差几秒的窗口里两台都跑，任务幂等、最多多一条痕。要堵死就得每小时扔一行噪声，不值。
- 快照每轮都写：快照的价值是连续，缺一天趋势要退回流水反推，「今晚跑没记」必须能查。

实测（双实例两个 cron 都每 20 秒）：75 秒后快照痕 **1 条**、当天快照行 **5 行**＝`written`（**没翻倍**，只跑一次的硬证据）、订阅痕 **0 条**、三任务的「另一实例正在执行」都出现。测完清产物、恢复默认 cron，全链后 `auto%` 仍 0 条。

全链 **1358 条** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过（R0 49/49）；零迁移、业务表仍 49。

### 定时任务的单活执行（v5.91）

v5.90 的一句「双实例一天两条痕」其实是欠账：单看每条都合理，合起来答不上「今天到底跑了几次」。

两层判据，缺一层都不够：

- **会话锁**（`JobLease`）：`GET_LOCK("kangyang.job.audit-read-day:<日期>", 0)`，**不等锁**，拿不到就跳过。不等是刻意的——排队等锁会让第二个实例在第一个跑完后再做一遍，等于没解决。
- **周期去重**：抢到锁后查 `audit_logs` 今天有没有 `SUCCESS` 痕，有就跳过。这层挡「时钟差几秒、上一台已跑完放锁」。

周期键与「今天」都取**库的** `curdate()`，不用应用时钟；锁名带日期，某条连接泄漏没释放也只挡一天。

结果：**一天一条痕，只由真正执行的那台写**，跳过的实例只打一行 info。

实测：双实例各带 `0/15 * * * * *` 起动，95 秒约 6 轮触发只出 **1 条**痕（`resource_id=node-b`）；两个实例日志里「另一实例正在执行」「今天已执行过」两种跳过路径都被走到——锁层和痕层都在生效。测完按 id 删痕、恢复默认 cron，全链后该 action 仍 0 条。

只用 MySQL（`GET_LOCK` 是会话锁，换 PG 要改）；零迁移、业务表仍 49。订阅清扫与在住快照**还没接**，是下一版的事。

全链 **1358 条** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过（R0 49/49）、`platform-smoke` 仍 212 条。

### 定时任务的审计痕迹（v5.90）

`@Audit` 靠注解和请求上下文工作，cron 任务两样都没有——所以 v5.89 那套清扫跑完，`audit_logs` 里一行不留，只有 stdout 的 log。换台机器、过一周，就没人能回答「昨晚 03:10 跑没跑、删了几行」。

- **谁写**：`SystemAuditWriter`，口径写死——`tenant_id=0`、`operator_id=0`、`operator_name="system-job"`、`user_agent="cron"`、`ip`/`trace_id` 为 null，`retain_until` 与切面同一把尺（配 0 钳到 ≥1）。**不拿真实账号冒名**。
- **写什么**：`platform.maintenance.autoPurgeReadDay`，`resource_id` 放实例名，`after_digest` 放 `{purged, retainDays, keepFrom, instance}`；失败写 `ERROR`。
- **`purged=0` 也写**：这条痕回答的是「任务活着没有」。只在删到行时才写，表里就只剩出过事的那几天。
- **双实例一天两条**：各跑各的 cron，带各自实例名——这是「谁跑的」的证据；单活选举另立一版。

实测（不靠断言绿）：临时 cron `0/20 * * * * *` 起实例，65 秒后库里 4 条痕，`operator_name=system-job`、`resource_id=node-a`、`retain_until=2032-12-28`、摘要 `{"purged": 0, ... "keepFrom": "2026-11-28", "retainDays": 30}`；`GET /platform/audit-logs?action=...` 平铺能查到。测试痕按 id 区间删净，全链跑完该 action 仍 0 条。

顺带纠正：实例标识键是 `kangyang.instance.id`，此前命令里写 `kangyang.instance-id` 静默无效（回落 `pid@主机名`），双实例断言仍绿但名字不对，本版起用对的键。

全链 **1358 条** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过（R0 49/49）；无迁移、业务表仍 49、无新端点。

### 读路径标记的保留清扫（v5.89）

v5.88 记的欠账落地：`audit_read_day` 只写不删。

- **不跟 6 年**：这张表不是审计数据，跨天 `day` 就换了，老行只剩占空间。默认留 **30 天**（`read-day-retain-days`，配 ≤0 时钳到 1）。
- **边界**：`where day < keepFrom`（`keepFrom = 今天 - 30`），当天本身保留。写成 `<=` 会把当天标记删掉，当晚起去重失效——而且当天看不出来，第二天查审计表才发现。
- **两个入口**：定时 `AuditReadDayPurgeJob`（默认每天 03:10）+ 手动 `POST /api/v1/platform/maintenance/purge-read-day`（返回 `{purged, retainDays, keepFrom}`，写审计 `platform.maintenance.purgeReadDay`，写类不去重）。
- **只删标记表，不碰 `audit_logs`**：删真审计要单独立规矩。

冒烟 `platform-smoke` 207 → **212 条**（+5）：造 60 天/今天两行样本 → 清扫 `purged≥1` 且 `retainDays=30` → 60 天前删掉、今天留着 → 再清扫 `purged=0` → 清扫动作留痕。

实测：全链 **1358 条** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过（R0 49/49）；无迁移，业务表仍 49。契约 `platform.yaml` 加 1 path + `ReadDayPurgeReport`。

### 读路径审计按「账号 + 动作 + 天」去重（v5.88）

v5.86 量出「审计表 37.3% 是浏览」、v5.87 撤了五个当过渡。这版收口：V16 建 `audit_read_day`（`(tenant_id, operator_id, action, day)` 唯一键 + `INSERT IGNORE`），`@Audit` 加 `dedupeDaily()`，给 **42 处读端点**标真（data 29、core 13）——同一账号同一天同一个读动作只写一条；写类一条不省，平台侧读类全部不标（`platform.audit.export` 有 `total +1` 断言，标了会红）。

- **为什么不 count**：十万行表没有合适的 (动作, 天, 账号) 索引，每次浏览都 count 就把审计问题换成性能问题；表只回答「今天记过没有」。
- **只对 SUCCESS 去重**：失败每次都要留痕，读失败往往是权限或数据问题的线索。
- **fail-open**：去重表写不进去（库被锁、DDL 在跑）按「该写」处理——宁可多一条，不能因为去重表坏了把审计整个吞掉。
- **实测**：本轮全链 1353 条跑完，`audit_logs` 只新增 **547 行**（读 **114** / 写 **433**），`audit_read_day` **54 行**（6 账号 × 38 动作）；读类头名让给写类 `user.role.set`（51 行）。
- **冒烟**：`audit-dropped-smoke` 29 → **33 条**，+4 条行为断言（首次读 +1、同账号再读 +0、标记表 1 行、换 `campus2` 再 +1 且标记 2 行）。

实测：全链 **1353 条** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 通过（自检 R0 **49/49**）；业务表 **48 → 49**。**遗留**：`audit_read_day` 还没有清理任务，未接 `retain_until` 保留策略。

### 读路径审计先撤最高频的五个（v5.87）

按 v5.86 复核的建议做过渡：撤掉五个最高频读端点的 `@Audit`——`care.task.list`（11,852 行）、`elder.get`（5,404）、`elder.list`（2,946）、`report.campus.trend`（2,911）、`platform.tenant.entitlements`（2,186），合计 **25,299 行 = 24.1%**，`@Audit` 114 → **109**。每处原地留一行注释，写清为何不挂和撤前行数。

**验证方法值得记**：只看「断言没红」不算证据（那只能说明没有断言依赖它）。真正能证明的是时间戳——全链 17 组 1349 条跑完一圈（21:20 起），这五个 action 的 `max(created_at)` 仍停在 **20:59–21:03**、行数与撤前一致，说明那一整圈的请求一条审计都没写。

没动任何断言：现网依赖审计的都是写类（`audit-dropped` 的 `elder.create/delete`、`account-org` 的 `user.role.grant.period`、`brand` 的品牌更新）。**这是过渡不是收口**——读类还剩 48 个（`bed.get` 2,816、`user.role.grant.list` 2,752、`bed.list` 2,625…），真要齐口径得走「按 (账号, 天, 资源) 去重」那条（需 V16 去重表），仍待拍板。

实测：全链 **1349 条** `FAIL_GROUPS=0`（条数不变）、双实例 **23/23**、`verify.ps1` 通过；无迁移，业务表 48。

### 旧账复核：冲正三件站不站得住、读路径审计治到哪一步（v5.86，零代码）

把 §4.78 留的「冲正三件待定」和 §4.81 留的「`bill.summary` 写审计」对一遍，迁移/代码/现网库三方核：

- **三件全部仍成立**：`fee_bills` 索引只剩 `uniq_bill_period_version(tenant,elder,period,version)`（`uniq_bill_period` 已不存在）；`CANCELLED` 全仓唯一赋值点是冲正路径 `FeeService:297`（其余 3 处都是读判断）；`POST /elders/{id}/bills/{billId}/reverse` 在位并带 `elder.bill.reverse` 审计。
- **没做的仍没做**：「更正正数单 / 改金额」（`version`/`correction_of` 是给它留的位）、前端冲正入口（UI 批次）。
- **`bill.summary` 这一处对了**：读汇总不写审计，只有两个导出带痕，与 v5.67 一致。
- **但同一个病只治了一处**：全仓 114 个 `@Audit` 里 53 个读类；现网 `audit_logs` **105,010 行**，前 12 名 9 个读类、合计 **39,167 行（37.3%）**，头名 `care.task.list` **11,852 行**。`care.task.*`、`elder.*`、`bed.*`、`report.campus.trend`、`platform.tenant.entitlements` 仍是「点一次写一行」。这版不动，因为改埋点会动台账与多条断言，要单独一版＋全链。

处置选项（等拍板）：① 撤读类；② 按 (账号, 天, 资源) 去重（BillController 注释里的原话，需 V16 去重表）；③ 只治 top-3～5。**建议 ③ 过渡、② 收口**。

### 全链某组跑红时，先说清是哪一条（v5.85）

上一版的 `audit-dropped-smoke` 偶发 28/29，而「红在哪一条」没留下——两个事实得分开说：

- **逐组日志一直在写**：`work\tmp\chain_v53_<组>.log`（是**项目根**的 `work\tmp`，不是 `kangyang-saas\work\tmp`）。上一版是我找错目录，不是脚本缺功能。
- **缺的是主输出**：失败组原来只有一行 `exit=1 PASS=28`，还得自己翻文件、还得知道在哪。

这版补上：失败组在汇总行后直接回显该组的 FAIL 行（最多 8 条，多的提示「还有 N 行见日志」）和日志路径；该组没打 FAIL 行（例如进程崩了）就回显末三行并明说「没有 FAIL 行可回显」。

回显逻辑放在 `scripts\_smoke-common.ps1` 的 `Show-GroupFails`，`all-smoke.ps1` 点源——**单独成文件是为了能测**：`test_smoke_common.ps1` 点源同一个文件，喂三种假日志（3 条 FAIL / 12 条 FAIL / 没有 FAIL 行）加一条不存在的路径，**10 条全过**。逻辑复制进测试，测的就不是真代码。

**第一跑就红了一次，正好证明它有用**：`audit-dropped-smoke` 28/29、累计 1348，回显直接把那条写在终端上——`actuator 带 lastAt` `FAIL lastAt=12/28/2026 12:50:23`，不用翻日志就知道看哪儿。查下去这个「偶发」也不是并发：`ConvertFrom-Json` 把能解析的 ISO 串转成 `DateTime`，而落盘行的 `at` 小数位是 3/6/9 位不定的（`Instant.toString()` 去掉尾部 0），9 位留成字符串（绿）、6 位被转换后字符串化成本地时间（红）——**跟 RENAME 表、跟 38081 在线都无关，v5.84 说的「对并发敏感」是错的归因**。改法只动断言：先看类型，`DateTime` 就 `ToString('yyyy-MM-ddTHH:mm')` 还原 ISO 再判；29 条不变。

实测：单跑该组 29/29（连跑两次绿）；全链 17 组 **1349 条** `FAIL_GROUPS=0`（条数不变，只在输出层加东西）；双实例 **23/23**；`verify.ps1` 通过；无迁移。**没解决**：日志同名会被下一次全链覆盖，偶发红仍只有当场看见才留得住。

### 收款流水：一张单三种样子（v5.83）

钱收上来了，可「这个月谁交了、哪一笔退了」得一笔笔翻账单。这版把某账期的收款单一次列出来，并能导成 CSV。

- `GET /api/v1/bills/payments?period=&orgId=`：`kind` 三态——`有效收款`（算已收）、`已冲回`（原单，钱已退回）、`冲回单`（负数凭证，把原单置成已冲回，自己不参与已收）。**三种都列，不替人合并**。
- **已收只加有效收款**，与汇总 `receivedAmount` 同一条判据。第一稿写「净收 = 已收 − 冲回单」，实测收 2000 再冲回输出 −2000、汇总是 0——同一笔退款被减了两遍，所以这个字段直接删了。
- `byMethod` 只算有效收款；孤儿账单（档案已删）上的钱单列 `orphanCount`，不进合计。
- 明细上限 2000 行，超了只截明细、**合计仍按全量**（否则明细加不出合计）。
- `GET /api/v1/bills/payments/export`：同一次计算摊成 CSV（表头区含「已收（有效收款合计）」与口径 → 13 列明细 → 注/提示），UTF-8 BOM、`X-Report-Rows`、文件名 `bill-payments-202612.csv`；写审计 `bill.payment.flow.export`。
- **按院区合计（v5.84）**：`byOrg` 只算有效收款，公共池（`orgId` 为空）单独一桶排最后，其余按金额倒序；**各桶金额相加 = 已收、笔数相加 = 有效笔数**，是会自动断言的恒等式。孤儿账单的钱不进这个分组（已经在 `orphanCount`）。
- 导出表头区在「孤儿收款」之后多一段「按院区合计（只算有效收款）：」，每院区一行、公共池排最后，位置在明细表头之前——先看合计再看明细。

实测：`bills-smoke` **193 → 234 条**（v5.83 +32、v5.84 +9）全 PASS；全链 17 组 **1308 → 1349**（`FAIL_GROUPS=0`）；双实例 **23/23**；`verify.ps1` 通过；契约 `l2-bill.yaml` **11 路径块 / 18 schema**；无迁移（业务表仍 48 张）。界面上的流水表与导出按钮归 UI 批次。

### 汇总导成 CSV：能拿去对账的那一份（v5.82）

页面看得见、拿不走——真对账还是要 Excel 求和、给财务发一份。这版加 `GET /api/v1/bills/summary/export`：

- **与 JSON 版同一份计算**：直接复用 `summary()` 再摊平，不另写聚合。两套代码算同一件事，早晚出现「页面 3900、文件 3900.01」。
- 文件四段：表头区（账期／口径／范围／孤儿张数／价目原文）→ 明细表（`合计` + `按院区` + `按护理档`，固定 8 列）→ 空行 → `注`（`statusNote` 原句）与 `提示`（`hint`）。
- **口径写进文件**：文件离开页面就没人提醒了；只拿到 CSV 的人也该知道孤儿账单的钱既不在应收也不在已收。
- 金额两位小数、**不加千分位**（`3,900.00` 会被 Excel 当文本，求和全变 0）；UTF-8 BOM，Excel 双击不乱码；文件名 `bill-summary-202612.csv`。
- 审计划线：`/summary` 只读不写，`/summary/export` 写 `bill.summary.export`——线划在「带走」上。

实测：`bills-smoke` **172 → 193 条**全 PASS；全链 17 组 **1287 → 1308**（`FAIL_GROUPS=0`）；双实例 **23/23**；`verify.ps1` 通过；契约 `l2-bill.yaml` **9 路径块 / 14 schema**；无迁移（业务表仍 48 张）。界面上的导出按钮归 UI 批次。

### 汇总拆成三个数：应收／已收／未收（v5.81）

v5.80 之后账单能走到 `SETTLED`，可汇总页仍只回一个「金额」——那个数其实是**应收**，读者却会当成「这个月收了多少」。这版把它拆开：

- `amount`（应收）：`DRAFT`／`ISSUED`／`SETTLED` 的账单金额都算，含负数冲正单。
- `receivedAmount`（已收）：这些账单上**有效收款**之和，判据与 `PaymentService#receivedOf` 一字不差（`status='RECORDED'` 且 `reversalOf` 为空）；冲回单不进合计。
- `outstandingAmount`（未收）：应收 − 已收，**后端算好再回**——界面自己减，两处算法早晚分叉。
- `byOrg`／`byCareLevel` 每行多一个 `received`，两组各相加都等于顶层（与 `amount` 的自洽性同一套判据）。
- **孤儿账单的钱也不进**（档案已删、账还在）：归属判不了就不猜院区；`statusNote` 写明「拿这张表当收银对账单之前先看这一条」。
- 实现：一次 `group by bill_id` 拿齐该月有效收款，再在 Java 里按院区／护理档归集——现有一笔账单都只有几条收款，20 张级别不成问题。
- 界面（工作台四卡、档案页合计条、报表页）归 UI 批次；后端三个数已可直接接。

实测：`bills-smoke` **160 → 172 条**全 PASS；全链 17 组 **1275 → 1287**（`FAIL_GROUPS=0`）；双实例 **23/23**；`verify.ps1` 通过；契约 `BillSummary` 三数 + 两个分组 schema 加 `received`；无迁移（业务表仍 48 张）。

### 收款流水与「钱到了才算结清」（v5.80）

账和钱是两条线：`payments` 记「钱怎么进来的」（V15，业务表 47 → 48），`fee_bills.status` 跟着钱走。

- `POST /api/v1/elders/{id}/bills/{billId}/payments`（审计 `payment.create`）：只有 `ISSUED` 能收，`DRAFT`／`CANCELLED`／`SETTLED` 各自 400；不许超收（已收 + 本次 > 应收就 400，消息带「应收／已收／本次／最多还能收」四个数）；钱刚好够 → 账单自动 `SETTLED`。
- `GET /{id}/bills/{billId}/payments`：正负都在里面，按 id 正序。**有效收款 = `status='RECORDED' and reversal_of is null` 之和**——冲回单是负数凭证，不进合计，否则「冲回一笔 + 重收一笔」会抵成 0。
- `POST /{id}/bills/{billId}/payments/{paymentId}/reverse?reason=`（审计 `payment.reverse`）：记一条负数单、原收款置 `REVERSED`；账单原本 `SETTLED` 就退回 `ISSUED`（**不改写 `issued_at`**）。
- **先认重复、再判状态**：同回单号同金额 = 同一个请求重放，任何状态都回同一笔 + `repeat=true`（收满那一刻手抖点两次也不会收到「已结清」）；同号不同额 → 400。现金（无回单号）不去重。
- **多一列 `voucher_key` 的原因**：自检 R2 禁止「唯一索引里的列可空」，可空的 `voucher_no` 进唯一索引是假防线（唯一索引遇 NULL 不比较）。所以 `voucher_key VARCHAR(80) NOT NULL`（有回单号 `V:{号}`、现金 `CASH-{billId}-{nanoTime}`），唯一键 `(tenant_id, bill_id, voucher_key)` 三列全 NOT NULL 才真防重。
- **先冲钱、再冲账**：`FeeService.reverse()` 前查有效收款，>0 → 400「这张账单已经收了 X 元，冲正账单前先把收款冲回」。
- 汇总 `statusNote` 换成如实的口径（「已出账」≠「已收」），**拆成两个数是 vC**；收款界面归 UI 批次。

实测：`bills-smoke` **123 → 160 条**全 PASS；全链 17 组 **1238 → 1275**（`FAIL_GROUPS=0`）；双实例 **23/23**；`verify.ps1` 通过；契约 `l2-bill.yaml` **8 路径块 / 14 schema**（新增 2 路径块 + `Payment`/`PaymentCreateCmd`/`PaymentCreateResult`/`PaymentReverseResult`）。

### 出账成为独立动作（v5.79）

v5.60 起到这版之前，账单只有一个动作：`generate` 把价算出来、状态写死 `DRAFT`。`ISSUED` 虽在枚举和冲正校验里出现过，但**没有任何代码路径能写进去**——也就是「这单发出去了没有」在库里看不出来。

这版补上「出账」：`POST /api/v1/elders/{id}/bills/{billId}/issue`。

- `DRAFT` → `ISSUED`，同时写 `issued_at`（新列，V14 `fee_bills.issued_at DATETIME(3)`，紧跟 `status`）。**不复用 `generated_at`**：算价的时间和发出去的时间是两件事，账单可以先批量算、对完账再发。
- 已是 `ISSUED` 再点：200 + `repeat=true`，回同一张，**不改写已记的 `issued_at`**（第二次点击不是新的出账事实）。
- `CANCELLED` → 400（要改就重新出账成下一版）；`SETTLED` → 400；其它状态 → 400「只有草稿」。
- 不建 `payments` 表、不推进 `SETTLED`：钱没到就是没到，那一步留到 vB（方案 §4.92 拆的 vA/vB/vC，§4.93 是这一版的说明）。
- 审计 `elder.bill.issue`；前端按钮归 UI 批次，接口已可直接接。

实测：`bills-smoke` **112 → 123 条**全 PASS；全链 17 组 **1227 → 1238**（`FAIL_GROUPS=0`）；双实例 **23/23**；`verify.ps1` 通过；契约 `l2-bill.yaml` **6 路径块**（新增 `+BillIssueResult`，`FeeBill` 加 `issuedAt`）。

### 落盘审计的人工回灌（v5.77）

写不进库的审计落了盘（v5.71）、也能被监控看见了（v5.75／v5.76），但「在文件里」不等于「回来了」——审计要能查、能追溯。这一版把它补回 `audit_logs`：

- `POST /api/v1/platform/audit-dropped/replay?dryRun=true|false`（平台通道）。`dryRun=true` 只算不写：不插入、不动文件，先看「会补几条、跳过几条」。
- 为什么不自动：落盘行没有唯一键（id 是库里自增的，写不进去那一刻没生成），自动重放 = 造重复审计。
- 幂等判据 `(trace_id, action)`：库里已有 → 跳过并归档；没有 `traceId` 的行不回灌、留在文件里等人工判。
- 处理掉的行从主文件移出、追加进 `logs/audit-dropped.jsonl.replayed.jsonl`（按 `(trace_id, action)` 去重），主文件只留没处理掉的——所以成功回灌后 `lines` 归零，`/actuator/audit-dropped` 回 200。
- 字段：`created_at` 用落盘行的 `at`（UTC 换算本地时区）而不是回灌时刻；`retain_until` = 该日期 + 6 年。

实测：8 行全部补进库、主文件 0 行、告警 503 → 200；把归档贴回主文件再灌一次 `skippedExisting=8 inserted=0`；塞一条 `traceId:null` 的行 → `skippedNoTrace=1` 且它留在文件里。`audit-dropped-smoke` **22 → 29 条**；全链 **17 组 1227 条** `FAIL_GROUPS=0`、双实例 23/23、闸门通过。契约 `docs/contracts/platform.yaml` 新增 `POST /audit-dropped/replay` 与 `AuditReplayResult`。

### 告警出口只回文件名（v5.76）

v5.75 的 `/actuator/audit-dropped` 是免登录的，却把本机绝对路径（`D:\codes\…\logs\audit-dropped.jsonl`）原样回了出去——对外暴露时等于漏出目录结构。v5.76 收口两条：

- `file` 字段改 `fileName`，只回 `audit-dropped.jsonl`，不再回路径；
- 新增 `lastAt`，取落盘文件最后一行的 `"at"`，回答「最近一条是什么时候落的」；取不到就给空串，不猜。

实测（38080／38081 一致）：`/actuator/audit-dropped` → 503 `{"alert":true,"lines":7,"sizeBytes":…,"appendedInThisProcess":0,"fileName":"audit-dropped.jsonl","lastAt":"2026-12-28T10:26:28.648065600Z","expect":"lines == 0"}`；`/actuator/health` 仍 200 UP。`audit-dropped-smoke` **20 → 22 条**（断言 `fileName` 无路径分隔且不再有 `file`、`lastAt` 是 ISO 时间）；全链 **17 组 1220 条** `FAIL_GROUPS=0`、双实例 23/23、`verify.ps1` 闸门通过。

### 审计落盘接告警出口（v5.75）

v5.71 让审计写不进库时能落盘，但「落下来没人看」等于延迟丢失：平台页红标要人主动打开页面（归 UI 批次），运维侧还需要一个不登录、能被监控轮询的出口。

原计划是「`/actuator/health` 加一段只读 `auditDropped`」，实测走不通——**Boot 4 的健康默认组是所有指标的并集**，`management.endpoint.health.group.default.exclude` 配了也不生效（临时实例 38090 验证：配了 exclude，`/actuator/health` 仍 503）。任何「自身会 DOWN」的指标一进健康体系，就把整体健康拖成 503，而这只是「有审计没写进库」，不代表服务不可用——拖垮就绪探针的代价太大。

改成独立只读端点 `GET /actuator/audit-dropped`（免登录）：

- 没有落盘记录 → **200** `{"alert":false,"lines":0,…}`；
- 还有没回灌的审计 → **503** `{"alert":true,"lines":N,"sizeBytes":…,"file":…}`。

用 503 是为了让最朴素的探针（只看状态码）也能告警，`alert` 字段给会读 body 的监控更精确的判断；只读，不写、不轮转、不清空。`/actuator/health` 保持干净。

**实测**（38080 与 38081 一致）：`/actuator/health` → 200 `{"groups":["liveness","readiness"],"status":"UP"}`；`/actuator/audit-dropped` → 503 `alert=true` `lines=5`（历史 4 条 + 冒烟新增 1 条）。`audit-dropped-smoke` **16 → 20 条**（新增 4 条：health 仍 UP / 端点已暴露 / 有记录时 503 且 `alert=true` / 两个出口 `lines` 一致）；全链 **17 组 1218 条** `FAIL_GROUPS=0`、双实例 23/23、`verify.ps1` 闸门通过。

一条口径：`/actuator/health` 的 `status` 永远不含审计落盘状态，告警判据看 `/actuator/audit-dropped` 的 HTTP 状态码与 `alert` 字段。顺带修了冒烟脚本的 `J()`：actuator 回的 `Content-Type` 是 `application/vnd.spring-boot.actuator.v3+json`（不带 charset），`Content` 是 `byte[]`，直接 `ConvertFrom-Json` 会得到空对象、断言全假红。

### 班组口径收口（v5.74，零代码）

班组自 v5.30 起就是 `users.team_name`（V10 加列，`VARCHAR(32)`，null = 未编班组），目录＝执行侧账号去重，筛选＝`resolveTeam(teamName)` → 执行人 id 集合。三件挂着的事本轮定完：

| 事项 | 结论 | 理由 |
|---|---|---|
| 要不要建独立班组表 | **不建** | 班组是人的属性，不参与权限与范围判定；建表要 V14 + 目录端点 + 账号页 + 回填，只换来「改名改一处」。已登记为已知限制：**重命名要逐人改** |
| 跨班组交接怎么记 | **不做交接确认单** | 未完成任务随班次日期留在原执行人名下；跨班组接手 = 改派（单条 / 批量派单），没接走就进逾期清单。交接班小结与逾期清单已覆盖「看得见欠账」 |
| 移动端摘要跟不跟班组 | **不跟**（v5.34 已定并已落地） | 班组筛选只收窄清单，摘要格与交班小结仍是全天口径，页面原话已写明；否则换个筛选就能把「今天剩多少活」藏起来 |

**还差一件拍板**：锁定事件接告警走哪条通道。候选 A `/actuator/health` 加只读 `auditDropped` 段（推荐，零出网、后端一版做完，监控看这个端点）；B 平台审计页红标（纯前端，归 UI 批次，要人主动打开页面）；C 外部 webhook（要定地址/超时/重试/脱敏）。建议 A 打底 + B 配套。

### 斑马纹不再靠模板自己写（v5.73）

v5.65 的表格规范写了「极浅暖斑马纹」，但它只覆盖 Element Plus 的 `--el-fill-color-lighter`，要不要条纹取决于页面模板有没有 `stripe`——没写的表就没有。于是同一页里会出现「这张有条纹、那张没有」。

`main.css` 补一条按行序兜底的规则，与原有的 `--striped` 规则并存：

```css
.el-table__body > tbody > tr:nth-child(even) > td.el-table__cell {
  background: var(--ky-table-stripe) !important;
}
```

两条规则指向同一个 `--ky-table-stripe`（浅色 `#fdfbf8` / 暗色 `#1b212a`），暗色只换值不换规则。固定列、树形行、展开行不适用于兜底，那类表仍需显式 `stripe`。

**读法陷阱**：斑马纹背景画在 `td` 上，`tr` 的 background 永远是卡片白。要判断「有没有条纹」必须读 `td.el-table__cell` 的 `background-color`，正确值 `rgb(253, 251, 248)`；读 `tr` 一定得出「没有」。

#### CSS 全站回归实测（2026-12-28，1280×960 视口）

| 检查项 | 实测 |
|---|---|
| 全链 | 17 组 **1214 条** `FAIL_GROUPS=0`；`verify.ps1` 闸门通过（含 typecheck + build） |
| 表头（主表 / 小表） | 背景 `rgb(250, 247, 242)`，字色 `rgb(31, 39, 51)`，13px / 600；高 51 / 48 |
| 斑马纹 | 档案页 20 行、照护「当日任务」100 行均生效，`td` 背景 `rgb(253, 251, 248)` |
| 行高 | 当日任务（3 个按钮）**49**；档案页（4 个按钮）**67**——按钮多换行把行撑高，属模板问题 |
| 操作列 | 档案页仍是「详情 / 照护 / 编辑 / 删除」4 个（收成「详情＋⋯」在 UI 批次） |
| 工作台 | 已无 `el-table`，改卡片区（本次无需验表） |
| 照护页 | 默认停在「照护计划」空表；切「当日任务」并「清回全部筛选」后 100 行 |

### 文档计数回到实测值（v5.72）

零代码。v5.62 之后每版都往冒烟里加东西，但「现在怎么跑」的那几句话没改，于是当前视图里的数字和实测对不上：

- `README` 工具说明：`bills-smoke` 97 → **112** 条（v5.61 +34 汇总 / v5.66 +20 冲正 / v5.69 +1 软删断言 / v5.70 +13 重出）；补 `audit-dropped-smoke.ps1`（**第 16 组**，16 条）；`brand-smoke` 组号 16 → **17**。
- `AGENTS.md`：scripts 清单补 `audit-dropped-smoke`；bills 79 → 112；规则 4 的组序清单补 audit-dropped、总条数改「十七组 1214」。
- `docs/00-context.md` 命令速查：`all-smoke` 十四组 918 → **十七组 1214**；`platform-smoke` 242 → **207**。

**历史条目一个没动**：`README` 里各版本的落地说明、`00-context` 的版本记录、`docs/维护日志.md` 写的是当时的实测值，回头改就等于篡改证据。判断方法：这句话是描述「现在怎么跑」，还是记录「那次跑出了什么」。

同批补 `work/tickets/t1-brand-theme/issues/06-verify-01-05.md`（不入库）：01–05 五卡验收点逐条对账（契约 4 路径 / 5 操作、三个后端类、两个前端文件、四处页面接线、`brand-smoke` 54 条）全部对得上；五卡 `Status:` 仍保持分诊词——`docs/agents/triage-labels.md` 规定 `Status` 只表达分诊状态，进度写正文或主线任务文件。

### 审计写不进库时落盘（v5.71）

`audit_logs` 写不进去（表被锁 / DDL 在跑 / 连接断）时，那条记录不再只打一行日志，而是先追加进 `logs/audit-dropped.jsonl`：字段与 `audit_logs` 列同名，另加 `at` 与 `dbError`；落盘也失败才 `log.error` 并写明「这条审计将丢失」。

平台侧 `GET /api/v1/platform/audit-dropped?recent=5` 直接读文件（库写不进时它照样能查），返回 `lines` / `sizeBytes` / 最近几行原文。**只追加、不自动回灌**——回库会把「库里原本没有」这件事抹掉，且没有幂等键会重复。

验证用 `scripts/audit-dropped-smoke.ps1`（16 条）：把 `audit_logs` 临时改名 → 触发一次带审计的写请求 → 看落盘 → `finally` 改回来再断言恢复后审计正常进库。脚本开头有自愈，上一次跑崩在中间也不会把表名留在 `_dropx`。

### 冲正之后可以重出（v5.70）

以前冲正完再点「出账」，返回的是那张已作废的账单（`repeat=true`、状态 `CANCELLED`、金额还是原来的错数）——因为幂等查询写死了 `version = 1`，而冲正只改状态不加版本。现在幂等只认「该账期当前有效的那张正单」（`correctionOf` 为空且非 `CANCELLED`），重出会新建下一版：`version` 递增、单号加 `-C{version}`（如 `FY202612-E9-C3`），冲正单仍是 `-R{version}`。`bills-smoke` 99 → **112 条**，覆盖「出账 → 冲正 → 重出 → 再点幂等 → 再冲正」整条链。

### 三项口径裁决（v5.69）

- **`RB-` 床位不是残留**：库里 20 行 `RB-%` 全部 `deleted_at` 非空（未软删 0 张）。`DELETE /beds` 走软删是 v1 以来的口径，上一轮把它当「20 张残留」是误判。`bills-smoke` 收尾补断言「未软删 0 张」，用例 97→**99 条**。
- **`snapshotBuckets` 不改名**：改名要同步契约、`types.ts`、`ReportsView.vue` 与 `report-trend-smoke` 断言，而 `ReportsView.vue` 在 UI 批次手里；语义已由契约注释说明。保留原名。
- **Flyway 不接回**：老库 `flyway_schema_history` 只有 1、2 两行，接回需先 baseline 到 V13、双库各写一次；`dev-up.ps1`（v5.68）已能幂等建到 V13，收益被覆盖。迁移唯一入口就是它。

### 一键从零建库（v5.68）

`scripts/dev-up.ps1` 的迁移清单原来只到 **V9**（V10–V13 不在内），且只按文件里的 `CREATE TABLE` 判跳过——`ALTER` 类迁移重复跑撞 duplicate column，**换台机器从零建库建不起来**（冒烟连的是已有库，测不出这个缺口）。

现在：清单补齐 **V1…V13**，每份迁移配一个探针判「是否已生效」——`auto`（纯建表全存在）、`col:表.列`（加列）、`tab:表`（建表）、`data:<SQL>`（回填）。seed 段把 `Duplicate entry` 记 skip 继续、其他错误照旧抛；只补迁移和建表时加 `-SkipSeeds`。

验收（实测）：空库 `kangyang_devup2` 一趟 `exit=0` → **47 表**、`fee_bills.version` 列存在、11 份 seed 全 ok；与主库 `kangyang_poc` 的 **(表,列) 与 (表,索引) 集合差异均为 0**；同库二次跑 12 份迁移全 skip、seed 无报错。另注：`spring.flyway.enabled` 仍为 `false`，迁移执行主体仍是这个脚本。

### 只读汇总不写审计（v5.67）

`GET /api/v1/bills/summary` 去掉 `@Audit(action="bill.summary")`——页面刷新、切账期、换院区都会打一次，v5.61–v5.66 实测累积 **118 行**噪声。审计留给写操作（`bill.generate` / `bill.reverse` 仍在 `ElderController` 留痕）；判据是三条：能由业务表复算、会被刷新触发、不承担「谁改了什么」→ 不审计；CSV 导出是例外（数据外流）。实测连调 3 次 summary 计数 118 → 118 不变，`bills-smoke` 98 条 PASS。

### L2 账单冲正：负数红冲单 + 状态机（v5.66）

把复核 F1 那句「纠错走新增更正账单」落成真能走的一条：**对已出账账单做整单冲正，出一张等额负数单，原单置 `CANCELLED`**。

- 迁移 **V13**（纯 `ALTER`，表数仍 47）：`fee_bills` 加 `version INT DEFAULT 1`（正单 1、冲正单 2+）与 `correction_of BIGINT`（自引用，正单 NULL）；`uniq_bill_period` 换成 `uniq_bill_period_version(tenant_id, elder_id, period, version)`，另建 `idx_bill_correction(tenant_id, correction_of)`。MySQL 没有部分唯一索引，想把「一期一张」放宽成「一期一张正单 + N 张冲正单」，只能把 `version` 纳入键。
- 状态机：`DRAFT→ISSUED→SETTLED`，新增 `CANCELLED` **只由冲正产生**——不开放草稿作废（作废却不补负数单，合计会虚高）；`SETTLED` 因无收款回款流程，不开放转移。
- 端点 `POST /api/v1/elders/{id}/bills/{billId}/reverse?reason=`（权限点仍 `data.elder.manage`）：冲正单金额与三项明细全部取负、`bill_no = FY{YYYYMM}-E{id}-R{version}`；原单 note 记「已冲正 → 新单号（原因）」，原单无明细时补一条 `itemCode=REVERSE` 的整单冲正明细。二次冲正 400（幂等靠状态），`t1staff` 403，未登录 401。
- 出账幂等的 `findOne` 加 `version=1` 过滤，否则会命中同账期冲正单；`generate` 显式写 `version=1`、`correctionOf=null`；`nextVersion` 用 `coalesce(max(version),0)` 查库，并发靠唯一键兜底。
- 汇总不特判状态：正单 +3900 与负数单 −3900 自然相加为 0；`billCount` 冲正后 +1（作废正单与冲正单各占一张），口径写进 `statusNote` 文案。
- 两个踩坑：① 无 body 的 POST 带 `x-www-form-urlencoded` 时 `@RequestBody(required=false)` 照样 500（`HttpMediaTypeNotSupportedException`）→ 改 `@RequestParam` 走 query，契约同步；② 冒烟不能断言「某档合计归 0」——库里一张残留同档账单就永远红，改成「该档合计比冲正前少被冲金额」的差额断言。
- 验收：`bills-smoke` 79 → **97 条 PASS=97 FAIL=0**、全链 **16 组 1184** `FAIL_GROUPS=0`、双实例 **23/23**、`verify.ps1` 闸门全部通过（R0 47/47）。
- **刻意不做**：更正正数单 / 改金额（`version` 与 `correction_of` 已留位，V14 再开）；不开放草稿作废；`bill.summary` 每次调用写审计的噪声未处置；前端冲正按钮归 UI 批次。

### el-table 统一规范（v5.65）

表格观感统一走 `frontend-web/src/styles/main.css` 末尾 96 行全局覆盖，不碰页面模板：行高 44 / 表头 48（`size="small"` 34 / 40）、表头 `#faf7f2` + 600 / 13px、去掉 `border` 模式的竖线只留横线、斑马纹 `#fdfbf8`、hover `#f7efe6`、圆角 `var(--ky-radius)`、右对齐列等宽数字；表格内按钮 32→28。先比了 GitHub 星最多的表格（`vxe-table` 8.6k 是唯一「只替表格」候选），结论是不换库。真机实测表头 51、纯数据行 44、斑马纹 `rgb(253,251,248)`、竖线 0。档案页行高 67（4 按钮）、684 横向溢出、标题竖排属模板层，归 UI 批次；全局覆盖在模板落地后要补一次全链回归。

### 默认品牌换暖阳（v5.64）

默认包主色从工程蓝 `#2F6FED` 换成暖橙 `#C2410C`（服务端实测对白底 **5.18:1**，`onPrimary=#FFFFFF`、`light3=#D47A55`）。三处必须同步：`BrandService.DEFAULT_PRIMARY`、`main.css :root` 的 `--ky-brand` 兜底、`brand-smoke.ps1` 的 `-DefaultPrimary`（54 条断言按默认色写）；`SEMANTIC_BASE.info` 仍蓝、平台平面 LOGO 仍紫，都不是遗留。验收：`brand-smoke` **54/0**、全链 **16 组 1165** `FAIL_GROUPS=0`、双实例 **23/23**、闸门 `OUTER_EXIT=0`、真机 4173 浅色逐字看通（品牌弹窗版本 27 · 5.18:1 达标）。一条口径：品牌包缓存 TTL 60s，改完立刻刷新会看到「侧栏已换、主体旧底」的混合态，等 ≤60s 或再刷一次即一致，不是 CSS 缺陷。

### 复核 F 项的口径收口（v5.63，纯文档）

第三方复核提的 F1–F5 里，三条是真口径问题、一条比复核说的更严重、两条落在视图上不属这版。零代码、零迁移，因此不打 jar、不重跑全链（仍 16 组 1165 条）。

- **F1 更正账单**：`V12` 注释与 README v5.60 写的「纠错走新增更正账单」在现有端点上走不通——只有 `POST /bills/generate` + 两个 GET，`uniq_bill_period` 又钉死「同老人同账期一张」。不改已发布迁移的 COMMENT（红线），改成明确「本版不支持更正」，并把 L2 冲正要定的三件事写下：唯一键（放宽版本号 or `correction_of` 自引用列）、状态机（谁可转谁）、端点形态（负数账单 or 带 `correction_of` 的正数账单）。
- **F2 蓝图漂移**：§3 的 `fee_bills` 蓝图（`UNPAID/PARTIAL/PAID`、`issued_at/due_at`、`period VARCHAR(16)`、有 `deleted_at`）与 V12 落地口径（`DRAFT/ISSUED/SETTLED`、`period VARCHAR(7)`、`generated_by/generated_at/note`、无 `deleted_at`）不一致 → 蓝图前加「口径冻结」，以 V12 与 §4.75 为准，`payments`/对账按新口径设计。
- **F3 规则排列**：复核说「89 排在 88 前」其实是 69 之后整段 70–89 倒序插入（69→89→88→…→70→90→91→92）。已按编号递增重排（只移动行块，104 行进 104 行出、逐行集合比对一致），`## 硬规则` 开头补排列约定，删掉规则 88 里与实际相反的那句自述。
- **F5 计数**：v5.60 条目「1109 → 1077」加注「中途口径，终态 1111」。
- **F4② / O1**：出账按钮 loading（`ElderDetailPanel.vue`）与 PC `onTeamChange` 不清 `assigneeFilter`（`CareView.vue`）都落在视图文件，移出本版、并入 UI 改造批次。

### 白标换肤：一套代码按租户换皮，版本号只用代际号（v5.62）

v5.61 之后，页面长得一样、名字一样，谁也没法把它交给第二家机构去用。主题这条线原本由另一个 agent 起了头（契约、`BrandService`、注入器、页面接线都写了），但一条冒烟没跑、一次真机没看。这一版把它推到「跑得起来 + 可回归」。

- 后端零新增表、零迁移：`themeVersion` 就是 `cache_epochs(scope=brand)` 的代际号（`PUT` 与业务写入同事务 bump，跨实例天然一致）；`BrandService` 按 `tenantId` + TTL 60s 缓存，命中前比代际号。匿名 `GET /brand/bootstrap`（登录页换肤、**四态同构**、内存固定 60s 窗口 60 次/分钟限流）与登录后 `GET /brand` 走同一个 `packageOf`。
- 平台三端点挂 `PlatformController`：`GET /tenants/{id}/brand`、`PUT`（`@Audit(platform.tenant.brand.update, skipOnError)`）、`POST .../brand/preview`（只读，只回对比度结论与 warnings）。
- 前端：`stores/brand.ts` + `utils/themeTokens.ts`（品牌包 → `--ky-*` 与全套 `--el-color-primary*`；色阶只做「枚举 → 值」映射）+ `main.ts` 先读缓存同步注入、再异步拉包；平台租户页新增**品牌配置弹窗**（名称 / 主色 / 主题预设 / 配色模式 / Logo / 欢迎语 / 副标题 + 预览对比度 + 保存即生效，顶部回显版本号与最近更新时间）。
- 修三个真缺陷：① `tenants.status` 是 `tinyint(1)`、JDBC 映射成 **Boolean**，而 `bootstrap` 用 `instanceof Number` 判启用 → 所有合法租户都被判停用、bootstrap 恒回 `themeVersion=0` 的默认包（与 `/brand` 两套白标）；② 品牌弹窗 `720px` 在 684 视口横向溢出（改 `min(720px, 92vw)`）；③ 深色模式登录页卡片写死 `#fff`、标题用 `--ky-ink` → 白卡浅字几乎读不出（新增 `--ky-card` token，卡片/底/字/阴影成套接 token）。
- 冒烟 `scripts/brand-smoke.ps1` **54 条**（8 组 B0–B53，第 16 组）：全链 **十六组 1165 条** `FAIL_GROUPS=0`、双实例 23/23、闸门 R0 47/47。
- 真机（4173，684×727）：弹窗「版本 18 · 对比度达标 · 最近更新 2026-12-28 14:13:29」→ 预览 **4.55:1** → 切深色保存版本 **19**，**登录页下一个请求即 `html.dark` + `--ky-bg=#14181f`**（不重登）→ 修后卡片 `rgb(28,34,48)`、标题 `rgb(230,233,239)` → 切回浅色版本 **20**、登录页恢复白卡。
- **刻意不做**：菜单树下发 / 字段级授权（T2/T3）、i18n / 域名证书 / 移动端包名（T4）、自定义 HTML/CSS 与拖拽布局、每租户独立页面结构。
- **未验**：417 精确视口（in-app browser 无 setViewport，按 684 近似）、长辈模式（`fontScale=LARGE`）、`prefers-reduced-motion` 各切一次。

### 月度账目汇总：这个月出了多少钱，按院区、按护理档一次摊开（v5.61）

v5.60 只会一张一张地出账，可「这个月一共出了多少」页面上没有一处能回答。这一版补一块**只读汇总**：不新增表、不新增页面、不建 `payments`。

- 接口 `GET /api/v1/bills/summary?period=YYYY-MM`（权限点仍复用 `data.elder.manage`，审计 `bill.summary`）：与列表同一份 where、同一份范围判定（Java 逐条 `DataScope.allows`，不把范围拼进 SQL），返回 `elderCount` / `billCount` / `amount` + `byOrg`（按院区，金额倒序、公共池排最后、查不到的兜 `院区 #id`）+ `byCareLevel`（六档固定顺序，走 `FeeRule.normalize`）+ `orphanBills`，另附 `statusNote` / `scopeNote` / `priceRule` / `hint` 四段口径原文（界面逐字复述，前端不另写一遍）。
- 三条硬口径：`period` 缺省＝当前月（`parsePeriod` 只认 `YYYY-MM`）；**未来月份回 200、合计 0**（查不等于出账）；档案已逻辑删、账还留着的**孤儿账单**单独计数、**不进合计也不进 `byOrg`**（归属判不了就不猜院区）。
- 前端两处：工作台「本月已出账（2026-12）」四卡（`已出账金额 ¥3900.00` / `账单 1 张 · 覆盖 1 位老人` / `按院区 1`：`示范养老机构 ¥3900.00` / `按护理档 1`：`1 档，金额最大：半失能 ¥3900.00` / `账期 2026-12`：`2026-12-01 → 2026-12-31`）+ 三行口径小字；长者档案页标题下一行合计条（`¥3900.00` + `2026-12 本月已出账 · 1 张账单 · 覆盖 1 位老人` + 灰字 `不是已收账；只统计你数据范围内的院区，公共池一并计入；金额与分页无关`）。两处都只降级：403 或其它失败就整条不出，不挡首页主数字。
- 冒烟 `scripts/bills-smoke.ps1` **45 → 79 条**（新增 34 条：缺省账期 / 账期起止 / 两组自洽等于顶层合计 / 六档固定值且顺序固定 / 公共池最后 / 未来月 200 且合计 0 / 连查两次不变（只读）/ 孤儿场景「建档案 → 出账 4500 → 汇总 +1 → 删档 → `orphanBills≥1` 且合计正好减 4500、两组之和仍等于合计」）；契约 `docs/contracts/l2-bill.yaml`（4 路径 / 8 schema）。全链 **十五组 1111 条** `FAIL_GROUPS=0`、双实例 23/23、闸门 R0 47/47。
- 同轮把三组「跨日即红」的假红改成不依赖库内数据量的断言：`account-org` C52 改相对区间（昨天 → 明天）、`l1b` 10 条改「今天全部任务」/ 子集口径 / 同参列表对账 / `admin mine` 每行执行人自证、`platform` 分页补造 2 把锁 + `limit` 按 total 自适应。
- **刻意不做**：不把汇总并进 `DashboardService` / `dashboard.yaml`（不去动首页那份契约）、不做汇总 CSV 导出、不按月出曲线、不建 `payments` / `report_snapshots`、不改 `FeeRule` 价目。

### 修掉 v5.52 的旧指引：别让人点回「开关」上（v5.58）

第三方只读复核挑出一处口径残留：首次自动勾选「未派单」时的 toast 还写着「派完这一批再点一次这一行继续」，可 v5.53 之后这行是开关，再点会清回筛选。这版只改这一句（纯前端一行）：

- `CareView.vue` 的 `moreHint` 尾句 → `派完这一批清单会停在这里，点「全选本页可派的」接着派`。
- 触发条件不变：桶内待执行 > 本页、且没有老人 / 院区收窄；被收窄时后缀整体不出现。
- 真机（造 150 条今日未派单 `DEMO-V558-%`、桶待执行 151）：`已把本页「未派单」的 100 条勾好（状态已随未派单筛到「待执行」）；交班那一桶全租户共 151 条「待执行」未派，本页只勾了 100 条（单页最多 100 行，派完这一批清单会停在这里，点「全选本页可派的」接着派）——点「派给选中的 100 条」或「沿用上次派法」，再确认一次就派`。

### 首页先说清「点进去只看到前 100 行」（v5.57）

v5.56 的两条报数条只长在清单上，首页逾期卡还是只写总数：207 条时点进「去看逾期清单」只落到前 100 行，中间那截没有任何一句话。这一版（纯前端）：

- 首页 `DashboardView.vue`：新增 `overduePageNote` computed（`today.overdue > 100` 才出）+ 逾期卡内、链接之前一条 `.ky-page-note`（浅蓝 `#f2f6ff`、左侧 4px `var(--ky-brand)`、`#2b4a80`、12px）。文案 `点进去只看到前 100 行（共 M 条，最久优先）；补完一条就少一条，刷新后后面的会顶上来`。
- 顺手改正 v5.56 的错口令：PC `overflowHint` / 移动端 `pageHint` 的逾期尾句原写「刷新后下一批会是另一段」——那张表固定 `page=1`，刷新只会回到同一段前 N 条。改成「补完一条就少一条，刷新后后面的会顶上来」，按天模式改「补完这一页再刷新，后面的会顶上来」。
- 数字同源：首页逾期数与清单 `total` 同一口径，实测 207/207；补完一条后 206/206，两边同步。
- ≤100 时首页提示条与清单 `.c-overflow` 都不出现（实测降到 80/93 时两端皆无）。

真机（造 205 条 `DEMO-HO-%`、逾期 total 207）：首页 → `点进去只看到前 100 行（共 207 条，最久优先）；补完一条就少一条，刷新后后面的会顶上来`；PC 逾期 oldest / newest 只换排序尾；PC 按天（造 105 条）→ `这张清单共 105 条，本页只显示 100 条（单页最多 100 行），补完这一页再刷新，后面的会顶上来`；移动端 staff1 逾期 206/200 同句换上限。十四组 1104 条 `FAIL_GROUPS=0`、双实例 23/23、`verify.ps1` 闸门全通。

### 逾期清单也报数：两端同一句，连带把「本页 / 全部」讲清（v5.56）

v5.55 只在移动端的「按天」模式报了数，逾期清单（PC 100 行、移动端 200 条）撞上限时仍不提「只看到一页」。这一版（纯前端）：

- PC `CareView.vue`：新增 `listTotal`（`loadTasks` 记 `res.total`）与 `overflowHint`；模板在任务表正上方加 `.c-overflow`（浅蓝 + 左侧 4px 品牌色）。
- 移动端 `MyTasksView.vue`：`bucketTotal` 改为两模式都记 `total`；`pageHint` 加逾期分支（上限 200 条、带排序尾）。
- 移动端橙色 `overdueHint` 改口径：`逾期未做：本页 N 条（全部共 M 条），本页里我名下 a 条、没人认领 b 条…`；只看我名下那支 `只看我名下：本页 N 条逾期，我名下全部共 M 条`。修掉「橙色报本页、摘要报全量」的打架。
- 有意修订 v5.55「逾期不叠提示」：橙色讲口径、浅蓝报条数，两色分工不变。

真机（造 205 条逾期 `DEMO-OV-%`、逾期 total 220）：PC 逾期 oldest → `逾期清单共 207 条，本页只显示 100 条（单页最多 100 行）…排序是「最久优先…」，刷新后下一批会是另一段`；newest → 同句换「最近优先」；PC 按天（造 105 条 `DEMO-PD-%`）→ `这张清单共 105 条，本页只显示 100 条…`；移动端逾期 → `逾期清单共 207 条，本页只显示 200 条（单页最多 200 条）…`，橙色 `逾期未做：本页 200 条（全部共 207 条）…`；只看我名下 → 报数条不出现（2 = 2）。

### 移动端也说清「这一桶还剩多少」（v5.55）

PC 上 v5.52 / v5.53 报过数、也做过接力，护理员的手机端一直没跟上：今日清单固定 100 条，桶里 459 条时页面上没有任何「还有更多」的信号。这一版（纯前端）：

- `MyTasksView.vue` 新增 `bucketTotal`（非逾期模式记 `listCareTasks` 的 `total`，逾期置 0，那条口径交给橙色逾期提示）与 `pageHint`（仅桶内多于本页时出现，相等 / 为 0 不显示）。
- 文案：`本页 N 条，这一桶共 M 条（今日班次〔，状态「待执行」/「已完成」〕）：单页最多 100 条，先做完这一页，刷新一下再看下一批。上面两个小数字（待执行 / 已完成）只数这一页。`
- 只报数，不替人翻页：移动端没有批量派单入口，也就不做自动接力、不清筛选、不自动刷新。
- 新增 `.m-page-hint`：浅蓝底 `#f2f6ff` + 左侧 4px 品牌色，不借用橙色 `.m-hint`（那是逾期告警色）。

真机（staff1，655×717，造 105 条本人今日待执行）：今天+全部 → 459 条提示；待执行 → 105 条带状态尾；已完成 → 266 条；明天 0 条 → 不出；逾期 → 只留橙色那条；切回今天 → 重现。

### 派单维度记本机：只记维度本身（v5.54）

v5.43 定过「派单维度不做本地记忆」，2026-12-27 改为**只做本地记忆、仍不做 URL 回填**（原文保留在方案 §4.43）。这一版（纯前端）：

- 新增 `utils/assigneeFilterPref.ts`：key `ky_assignee_filter_pc`，值只允许 `none` / `teamless`；读到脏值丢弃并顺手清 key。
- 只记维度本身，**不记状态 / 日期 / 老人**（那些是点击副作用或本次选择）。
- 写入点：`pickAssignee`、`clearAssignee`、`pickTeam`（被班组挤掉时）；`clearMemos` 只清「记忆回填的」维度。
- 回填：URL 带 `teamName` 时不回填；与班组记忆互斥；**不自动勾选**；`none` 仍把状态带到「待执行」；复用现有提示条「已按上次的筛选回填：派单维度「…」」；没选老人时补 `loadTasks()`。

真机（1280×960）：点未派单→写 key→刷新回填 3 行 0 勾 + 提示条；清回全部筛选→key 删除→刷新不回填；teamless 回填 50 行；点真班组行挤掉维度并清 key；脏值 `garbage` 刷新后被清成 null。

### 一批派完原地接力（v5.53）

v5.52 只说了「派完这一批再点一次这一行继续」，可那一行是开关：再点就清回筛选、状态也还原。这一版（纯前端）把它接上：

- `narrowedByElderOrOrg` 提成 computed，v5.52 的「还剩」和这一版的「接力」共用同一口径。
- 点「派给选中的 N 条」时先算 `leftAfterAssign = 桶内待执行 - N`（限「未派单 + 未被老人 / 院区收窄 + 桶内 > N」；失败不报）。
- 成功后不清筛选、`noneBucketPending` 改写为剩余数，`loadTasks()` 下一页自动顶上来，再提示「「未派单」这一桶还剩 X 条「待执行」；清单已经停在「未派单」上，本页能派 Y 条——点「全选本页可派的（Y 条）」接着派下一批」。
- 桶里刚好派完不提示。

真机（417 宽，105 条）：首批 100 派完 → 剩 5 句 + 清单原地 5 行 0 勾；第二批 5 条派完 → 无「还剩」；单次点击只弹 1 个确认框。

### 本页只勾一部分时把「桶内还剩多少」说清楚（v5.52）

单页最多 100 行。桶里 105 条待执行未派时点「未派单」只勾 100 条，原文只说「已把本页 100 条勾好」，容易被当成「全院的活都勾上了」。这一版（纯前端）：

- `pickHandoverRow` 把交班行报的 `pending` 传进 `pickAssignee`，`noneBucketPending` 只在进入未派单时保存。
- toast 追加「；交班那一桶全租户共 M 条「待执行」未派，本页只勾了 N 条（单页最多 100 行，派完这一批再点一次这一行继续）」，条件是 `M > N` 且**没有老人 / 院区收窄**。
- 相等不加、取不到不加；收窄时不加（全租户口径 vs 被筛小的清单，硬比会算假「还剩」）。

真机（417 宽，造 105 条）：无院区筛 → 100 行 100 勾 + 追加句；带院区 → 100 勾但不追加。

### 点「未派单」顺手把状态筛到「待执行」（v5.51）

全租户「未派单」共 218 条（待执行只有 2 条），清单按 `id` 升序、单页 100 行上限，前 100 行全是历史——点进来能派 0 条。这一版（纯前端）：

- `pickAssignee` 进入 `none` 且非逾期模式时，`taskStatus='PENDING'`，点击前状态记进 `statusBeforeNone`。
- 离开「未派单」（再点同一行 / 「清回」/ 切「执行人未编班组」）调 `restoreStatus()`：只在不被用户改过时还原（当前仍 `PENDING` 且原状态不是 `PENDING`）。
- 逾期模式不动状态（后端已固定待执行、选择框禁用）。
- 小标签点名「状态「待执行」（随「未派单」自动带上，清回会还原）」，toast 补「（状态已随未派单筛到「待执行」）」。

真机（417 宽）：点未派单 → 状态「待执行」、3 行变 2 行 2 勾；清回 → 状态回「全部状态」、3 行；全租户视角从「100 行历史、0 可派」变成「2 行待执行、2 勾」。

### 交接班小标签点名「还叠着的筛选」（v5.50）

交班小结是全天台账、全租户口径，清单还叠着老人 / 院区 / 状态 / 日期。v5.49 之后点「未派单」会自动勾，标签却只写「只看：未派单（人还没派）」，于是「交班 216 条、清单 2 行」看着像 bug。这一版只改文案：

- 新增 `assigneeEcho`：老人「名字」、院区「名字」（0 走公共池文案）、状态「待执行 / 已完成 / 已跳过」、逾期「早于某日」或非今天的「班次日期 某日」，逐项点名。
- 拼成「只看：未派单（人还没派）· 清单还叠着：老人「口径演示老人」、院区「示范养老机构」」；一项都没叠时不加后半句。
- 标签允许换行（`flex:1`、`line-height:1.5`、`word-break:break-word`），417 宽不会挤出框。
- 只解释口径，不改筛选、不动数字。

### 交接班「未派单」点一下就连勾选（v5.49）

v5.48 之后，从交班「未派单」那一行点进来，清单筛好了还要再点一次「全选本页可派的」。这一版把后两步并进那一次点击（纯前端）：

- `pickAssignee` 判 `turningOn`：只有切到 `none` 才置一次性标志 `autoSelectNone`；下拉筛选 / URL / 刷新 / 换院区都不自动勾——勾选是动作，不能自己冒出来。
- `loadTasks` 成功后 `await nextTick()` 再按 `assignableRows`（待执行 + 未派人）逐行 `toggleRowSelection`。
- 有条：toast「已把本页「未派单」的 N 条勾好——点「派给选中的 N 条」或「沿用上次派法」，再确认一次就派」；没条：toast「「未派单」这一桶本页没有能派的（可能被状态筛选或条数上限挡住了），先清掉筛选再看」。
- 再点同一行 = 清回派单维度（标志一起清）；「清回」小标签、请求失败也都清标志；确认弹窗照旧。

真机（417 宽）：点「未派单」→ 勾 2 条 + 批量条「已选 2 条（只派得动「待执行 + 还没派人」的） 王护理（staff1·早班组）」；再点同行为清回（3 行 / 0 勾 / 无 toast）；「执行人未编班组」只筛清单不勾。

### 派单下拉按院区分组、选项写上班组（v5.48）

v5.46 / v5.47 解决了「上次派给谁」，但第一次派和换人仍要在平铺名单里找。护工记的是「一院区早班组那个王姐」，界面给的是按 `id` 排的三行。这一版：

- **目录带班组**：`GET /care-tasks/executors` 一人一条补 `teamName`（`users.team_name`，没编班组给 `null`）。只用于展示，派单校验照旧看「在目录 + 授权生效 + 在范围内」，不看班组。
- **下拉分组**：`el-option-group` 按院区分组——本院区最前并标「（本院区）」，其他院区按 id 升序，「未绑定院区（公共池执行人）」最后；组内按班组名排，没编班组排本组末尾。
- **选项文案**：`王护理（staff1·早班组）`；「上次派给」的灰字 / 按钮 / toast 与下拉共用同一个 `execLabel()`，所以 v5.47 的「王护理（staff1·示范养老机构）」也统一成了带班组的样子。
- **两处共用**：批量条与「新建任务」弹窗的执行人下拉是同一份 `execGroups`。
- **顺手补契约**：`/care-tasks/executors` 一直没进 `l1b-care.yaml`，这次补上（路径 16→17、schema 18→19）；`l1c-smoke` 加两条断言（`staff1.teamName=早班组`、目录里的班组名必须都在 `/care-tasks/teams` 内），31→33。

真机（admin 417 宽）：一院区下拉 = 「示范养老机构（本院区）」→ 机动护理员（nurse2·机动组）、王护理（staff1·早班组）；下一组「示范养老机构-二院区」→ 李护理（staff2·晚班组）。勾一行 → 预填与灰字都是「王护理（staff1·早班组）」；去掉院区筛选后组标题不带「（本院区）」。全链 1104、双实例 23/23、`verify.ps1` 全绿。

### 批量派单记忆按院区各记一个（v5.47）

v5.46 的记忆只有一个值，机构一分院区就互相覆盖：本院区派给王护理、二院区派给李护理、切回本院区，预填的是李护理。这一版只改前端：

- **按院区各记一个**：本地存成 `{桶: 执行人 id}`，桶就是当前的院区筛选（`all` = 全部院区、`0` = 公共池、`1` / `4` = 具体院区）。一个桶只留最后一次派成功的那个；换院区时下拉、灰字、「沿用上次派法」各回各家，互不覆盖。
- **文案带语境**：筛了具体院区时补「（本院区）」——「沿用上次派法（本院区）：王护理（N 条）」、灰字「已沿用上次（本院区）：…」，跟「全部院区」分开看。
- **老数据自动迁移 + 逐桶裁决**：v5.46 的 `"13"` 读出来就是 `{"all":13}`；整表仍用执行人目录核一遍，哪个桶的人没了只清那个桶，其余保留；桶全空就删 key。
- **顺手修一条自己坑自己的冒烟**：`platform-smoke` 的「代际号 +1 后 stale ≥1」被测条目（权限点缓存 TTL 10 秒）在三次 `docker exec` 之后早就过期，机器慢就误红——现在 bump 前再打一次真实请求。

真机（admin 417 宽）：一院区首次派王护理 → `{"1":13,"all":13}`；二院区无按钮 → 派李护理 → `{"1":13,"4":15,"all":13}`、按钮「沿用上次派法（本院区）：李护理（0 条）」；切回一院区仍是「王护理（0 条）」，勾一行灰字「已沿用上次（本院区）：王护理（staff1·示范养老机构）」；手改 `4` 桶为 `999` 刷新只清该桶。全链 1102 复跑、双实例 23/23、`verify.ps1` 全绿。

### 批量派单记住「上次派给谁」（v5.46）

护士长一天派几十单，九成给同一个人，但每次开批量条都要重新找一遍名字。这一版只改前端：

- **自动预填**：上次派成功的人被记在本地（`ky_bulk_assignee_pc`，只记 id 不记名字）。勾第一行时下拉直接预填成他，并出灰字「已沿用上次：王护理（staff1·示范养老机构）」；你要是改选了李护理，灰字变成「上次派给：王护理（…）」，提醒你上次是谁。
- **一键沿用**：工具栏多一个「沿用上次派法：王护理（2 条）」，点一下就把本页能派的勾好 + 执行人设回上次那个人，只剩「派给选中的 2 条 → 确认」两步。**确认弹窗不省**——整批全或无，宁可多点一下。
- **记忆要被目录裁决**：每次进页面都拿服务端执行人目录核一遍，人停用 / 权限被收 / 换了人就丢弃，不会拿一个不存在的人预填下拉。只有派单成功才写记忆，失败不写。

真机（admin 417 宽）：清记忆后无预填；手动派成功后按钮出现（`0 条` 置灰）；再来两条公共池任务后变「（2 条）」，勾一行即预填王护理 + 灰字 132×36；点沿用 → 两条勾上 → 确认派成功，早班组 308→310。把记忆手改成 `999` 刷新，按钮消失、key 被清。全链 1102 复跑、双实例 23/23、闸门四断言全过。

### 批量派单不再让人白跑一趟（v5.45）

v5.44 的批量派单在真机上留了三处「前端本该早拦住」的事，这一版只改前端（`CareView.vue`）：

- **窄窗口不再挤成竖排**：批量条加 `flex-wrap` + `row-gap: 8px`，执行人下拉给「最小 150 px」。真机 417 宽下，下拉从 55 px 回到 **150 px**（值能读全），宽屏仍是 240 px 横条。
- **一键勾「本页能派的」**：工具栏新按钮「全选本页可派的（2 条）」，只勾「待执行 + 还没派人」的行（逐行 `toggleRowSelection`）。**不用表格自带的全选**：那是全页全选，会把已完成 / 已跳过 / 已有执行人的行一起勾上，整批派单必然 400。本页没有能派的行时按钮置灰、文案显示「（0 条）」。
- **勾错就当场拦住**：勾选里混进一条派不动的，批量条多一行红字「含 1 条派不动的（已完成 / 已跳过 / 已有执行人），整批会一条都不成功——先在表里取消这几条，再点「派给选中的」。」，同时「派给选中的」直接置灰（红字实测 132×117、`rgb(245,108,108)`）。

服务端那四道入参闸门与逐条五项校验一条没减：前端只是**少发无谓请求**，不替代校验。

真机（admin 417 宽，公共池）：点「全选本页可派的（2 条）」→ 两行都勾上 → 选王护理 → 派成功 → 未派单 204→202（待执行 2→0）、早班组 302→304。全链 1102（纯前端复跑）、双实例 23/23、闸门四断言全过。

### 批量派单：勾几条一次派给一个人（v5.44）

PC 任务清单以前只能一条一条派：点「派单」、选人、确认、再下一条。五条活就是五次确认框，还怕中间失败一半。v5.44 加了**表格多选 + 批量派单**：

- 表格多选列勾几条 → 表格上方出条：`已选 2 条（只派得动「待执行 + 还没派人」的）` + 执行人下拉（`王护理（staff1·示范养老机构）`）+ 按钮「派给选中的 2 条」+ 文本按钮「清空选择」。
- 点按钮先确认：标题「批量派单」，正文「把选中的 2 条任务整批派给 王护理（staff1）？整批全或无：只要有一条已经派给别人、已经完成或已经跳过，整批都不会成功，并会点名卡在哪一条。」
- 后端 `POST /api/v1/care-tasks/bulk-assign`（只认 `data.care.manage`，护理员不派活）：**先全部校验、再一次性写、整批全或无**（`@Transactional`）。一条不合格，整批不写，并点名字段或任务：`任务 #1357（照护冒烟老人）已经有执行人（王护理），不能直接夺活` / `任务 #1359（照护冒烟老人）属于院区「示范养老机构」，执行人在院区「示范养老机构-二院区」，跨院区不能直接派`。
- 顺手落院区：任务原本没院区、执行人有所属院区，就跟着落下去，响应回 `orgMoved`，成功提示补一句「其中 2 条本来没挂院区，已随执行人落院区」——不然公共池的活派出去还挂「公共池」，交班按院区那一维永远对不上。
- 不做「夺活」：已经有执行人的任务一律 400，要改就让原执行人先跳过、或删掉重建。移动端不放进这个入口：护理员是接活的人。

真机实测：公共池「未派单 共 202 · 待执行 2」→ 勾 2 条 → 派给王护理 → 提示「已把 2 条派给 王护理（staff1）；其中 2 条本来没挂院区，已随执行人落院区」→ 未派单回 200、早班组 298→300、执行人列变「王护理」、院区列从「公共池」变「示范养老机构」。冒烟 139 → 157 条。

### 交班「未派单」「执行人未编班组」两行也能点了（v5.43）

交接班「按班组」维度有两行兜底桶：`未派单（人还没派） 共 …`、`执行人未编班组 共 …`。它们不是班组，v5.33 做班组下拉时刻意把它们的名字挡在外面（塞进去只会筛出空表还说不清原因），于是这两行成了**唯一看得见、点不动**的数字——机构里欠多少没派的活，只能靠肉眼记。

v5.43 把它们做成可筛，做法是「先给行一个身份，再给清单一个筛法」：

- `GET /care-tasks/handover?groupBy=team` 的两兜底行多了一个稳定字段 `bucket`（`none` / `teamless`）；前端不再靠 `teamLabel` 文案认行。
- `GET /care-tasks`（列表）与 `/care-tasks/export` 多了 `assignee`：`none` = 执行人为空；`teamless` = 有执行人、但那个人不在任何「执行侧班组」里（目录为空时退化为「只要有执行人」）。**与交班那两行同一份口径**，点进去的条数和页面上那个数字一致。
- 三条互斥直接 400 点名：`assignee` + `mine`（空集）、`assignee` + `teamName`（定义冲突）、取值不是 `none`/`teamless`。不给空表——空表会让人以为「这个地方真没活」。
- PC 与移动端：两兜底行 `clickable` 打开，点 = 按派单维度筛清单、同值再点清回；筛选区出一条「只看：未派单（人还没派）／执行人未编班组」+「清回」。点真班组行、切班组下拉会先把派单维度清掉；移动端点派单维度时把「只看我名下」切回「全部（含抢单池）」（否则服务端 400）。
- CSV 尾注补 `班组=…（N 人）` 与 `派单=未派单 / 执行人未编班组`（契约早写着 `班组=…`，代码一直没写，这次一并补齐）。

真机（admin，417 宽，2026-12-27）：`groupBy=team` 五行全部 `cursor:pointer`，「未派单（人还没派） 共 196 · 已完成 98 · 已跳过 98」「执行人未编班组 共 37 · 待执行 37」；点前者 → 请求 `…&shiftDate=2026-12-27&assignee=none`、清单执行人列全是「未指派」、该行变 `on`；点后者 → `…&assignee=teamless`、执行人列是「机构管理员」；班组筛着「早班组」时点「未派单」→ 班组下拉自动回「全部班组」，请求只剩 `assignee=none`。

### 概览区常驻「各院区逾期」：不点按钮也看得见（v5.42）

- 位置：`/m/tasks` 的摘要格与「你有 N 条逾期未做」横幅下面。只在**今天真有逾期**时出现，逾期模式下不出现（那里是 v5.41 那条「截止到 X」的筛选用版本，同一屏不出两条）。
- 逐字：「各院区逾期」「（今天欠的活压在哪；点院区去看该院区的逾期清单）」「合计 N 条」+ 每个院区一个标签（有逾期危色、0 条灰色）+ 一行灰注释「显示 0 的院区不是「不在统计里」，是今天真没漏项；「公共池（未指定院区）」是没有挂院区的任务。」
- 点标签 = **切到「逾期」模式 + 把「院区」筛到它**（不是「再点清回」，清回交给逾期模式里那条）；会写 `ky_org_filter_m`，不弹提示条。
- 口径固定「早于今天」，所以在「明天 / 全部」模式下也在；进页面、接单/完成/跳过之后、以及从逾期模式切回时各重拉一次。
- 0 条逾期时：整条不渲染，但仍会发一次只读 `GET /care-tasks/overdue-summary`（staff2 实测）。

### 移动端逾期模式也有「各院区逾期」条（v5.41）

- 位置：`/m/tasks` 点「逾期」后，「截止到」下面多一条 `各院区逾期（截止 2026-12-27，点院区即筛，再点一次清回全部）：` + `合计 N 条` + 每个院区一个标签（如「示范养老机构 2」「公共池（未指定院区） 0」）。
- 点标签 = 把上方「院区」下拉切到它、清单跟着 `orgId` 收窄；再点同一个 = 清回全部院区。会写 `ky_org_filter_m`（下次进来还是它），但不弹「记忆回填」提示条。
- 切回「今天 / 明天 / 全部」整块消失，也不再发 `overdue-summary` 请求。
- 失败分级：403 说「当前账号没有照护权限」，其它说「拉取失败」，两种都只影响这一条，清单照常。
- 复用 PC 的 `views/dashboard/OrgOverdueStrip.vue`（`mode='page'`），两端口径与文案同源；这条是「各院区全天逾期」的分布，不随当前所选院区变化。
- 本轮顺带核对：**PC 端交班块「按院区」行点即筛自 v5.33 起就已具备**（v5.40 工单里写的「下轮补 PC」不成立）。

### 交班块的「按院区」行点一下即筛（v5.40）

v5.35 让班组行可点、v5.39 把院区下拉搬到了手机，中间还剩一条缝：交班块「按院区」那几行只能看。

- **手势同班组行**：点一行即把下面的「院区」筛到它，同值再点一次清回全部院区；不重算交班块（它仍按「我名下」全天口径）。
- **「公共池」那行也能点**：按院区行是以目录为底建的，每行都有真值 `orgId`（公共池就是 `0`，点它就是筛公共池）；这与按班组的两行兜底桶不同——那两行 `team` 为 `null`，没有可筛的值，所以仍不可点。判断写的是 `r.orgId !== undefined && r.orgId !== null`，**不用 `!!r.orgId`**，否则 `0` 会被判假。
- **点行写记忆、但不弹提示条**：提示条只属于「记忆回填」（你没主动选它却生效了）；点行是主动选择，只写 `ky_org_filter_m`。
- **说明文字**：按院区那档补成「按院区统计当天任务，只看我名下。点院区行即把下面的「院区」筛到它（「公共池」那行也能点，就是筛公共池），再点一次清回全部院区。」
- **真机（staff1 王护理，417 宽）**：按院区两行「示范养老机构 共 278 · 已完成 209 · 待执行 0 · 已跳过 69」「公共池（未指定院区） 共 0 · 已完成 0 · 待执行 0」均高 41 px、`role=button`、`tabindex=0`；点示范养老机构 → 下拉「示范养老机构」、请求 `?page=1&size=100&shiftDate=2026-12-27&orgId=1`、行底 `rgb(236,245,255)`；再点同值 → 下拉「全部院区」、请求掉 `orgId`、key 归 null；点公共池 → 下拉「公共池（未指定院区）」、请求 `…&orgId=0`、该行高亮；按班次四行 21 px 不可点、按班组三真行 41 px 仍可点、两兜底行 21 px 仍不可点。

### 移动端也把院区筛起来（v5.39）

v5.38 的院区记忆只落在 PC，可护理员正是拿手机在院区之间跑的人。

- **两种 key，互不覆盖**：`utils/orgFilterPref.ts` 加 `ORG_FILTER_M_KEY='ky_org_filter_m'`，与班组的 `ky_team_filter_m` 同一约定。
- **筛选行**：`/m/tasks` 的「班组」行上面多一行「院区」——标签 `院区`、下拉宽 132 px、占位「全部院区」、可清空；右边灰字「只收窄清单；摘要格与交班小结仍是全天口径」。
- **目录裁决是唯一防线**：CARE_STAFF 是 SELF 范围，`GET /care-tasks/orgs` 只回「示范养老机构」与「公共池（未指定院区）」两项，越界 id 必然 403，所以存储值一律过 `resolveOrgFilter`；目录拉失败时不动记忆。
- **逾期也认院区**：`overdue=true` 与 `shiftDate/status` 互斥，但与 `orgId` 不互斥——逾期清单同样能被院区收窄。
- **提示条还是那一条**：`memoText` 讲所有被回填的项，样式 `m-team-memo*` → `m-memo*`，按钮「清回全部筛选」，一次清两个 key、只重拉一次。
- **真机（staff1 王护理，417 宽）**：`ky_org_filter_m=1` 重载 → 下拉「示范养老机构」+ 提示条「已按上次的筛选回填：院区「示范养老机构」（本机记住的，不是你这次选的）」（高 57 px、底色 `rgb(239,246,255)`、圆角 8 px）；两 key 同时有值 → 「已按上次的筛选回填：院区「示范养老机构」、班组「早班组」（本机记住的，不是你这次选的）」；点「清回全部筛选」→ 两下拉回「全部院区」「全部班组」、两 key 归 null、只发一次 `?page=1&size=100&shiftDate=2026-12-27`；手选「公共池（未指定院区）」→ key `0`、请求 `orgId=0`；失效 `999` → 丢弃、key 清空、零 403。

### 院区下拉也记在本机（v5.38）

班组记住了，院区就是同一处缺口里最扎眼的那块：总院 + 二院区的院长，每天进来都得重挑一次院区。

- **两个下拉，一套纪律**：新增 `src/utils/orgFilterPref.ts`，与 `teamFilterPref` 同构——`readOrgFilter`（不是数字就 null）/ `saveOrgFilter`（清空即删 key）/ `resolveOrgFilter`（存储值必须过 `GET /care-tasks/orgs` 目录裁决；核不上丢弃并清 key，目录为空时不动记忆）。多费的心都在「院区 id 比班组名脆」上：院区停用或改名，`id` 一失效，拿去发请求就是 403/404。
- **只做 PC**：移动端没有院区下拉，所以只有 `ky_org_filter_pc` 一个 key，没有 `_m` 姊妹。
- **提示条只有一条**：v5.37 的单句文案扩成 `memoText`——按「这次真回填了哪几项」拼 `已按上次的筛选回填：院区「X」、班组「Y」（本机记住的，不是你这次选的）`，一项都没有就整条不渲染；按钮统一叫 **`清回全部筛选`**。两条浅蓝条并排堆在筛选区下面，比不提示更吵。
- **清回一次清干净**：清 `teamFilter` + `orgId` + 两个 key + 地址栏的 `teamName` / `orgId`，只重拉一次清单。
- **顺序**：回填放在「假选中清理」之后、首个清单请求之前；地址栏带 `orgId` 时按地址栏走、不显示提示条、也不改记忆。
- **真机（admin，417 宽）**：`ky_org_filter_pc=4` 重载 → 下拉「示范养老机构-二院区」+ 提示条同文案；点「刷新」清单请求带 `orgId=4`；两 key 同时有值 → 提示条一句说清两项；点「清回全部筛选」→ 两下拉回默认、两 key 归 null、地址栏回 `?tab=task`、请求掉两个参数；手选「公共池（未指定院区）」→ key `0`、地址栏 `orgId=0`、无提示条；key 写 `999` → 被丢弃、key 清空、零 400。

### 把「记忆生效」说出来（v5.37）

「班组」记忆是静的，用户看不出这个筛选是自己上次选的还是别人改的。现在两端各多一条提示：

- **提示条**（浅蓝底、文字色 `#1d4ed8`）：`已按上次的班组「早班组」筛（本机记住的，不是你这次选的）` + 右侧按钮 **`清回全部班组`**；只在「这次是记忆带进来的」时出现，手选 / 点交班行之后立刻消失。
- **清回按钮一次做三件事**：清下拉、清本机 key（`ky_team_filter_pc` / `ky_team_filter_m`）、重拉清单；PC 端还顺手把地址栏的 `teamName` 删掉。
- **尺寸**：移动端提示条高 57 px（窄屏折行）；PC 窄屏折行后 99 px。
- **测过的四种状态**：记忆回填 → 有提示；手选 → 无提示；点清回 → 提示消失 + key 归 null + 请求掉 `teamName`；再重载 → 提示又回来。
- 后端 / 契约 / 迁移零改动；十四组全链 1074（纯前端复跑）、`multi-instance` 23/23、`verify.ps1` 闸门全部通过。

### 班组筛选记在本机（v5.36）

「班组」下拉现在活过刷新：上次筛的是哪一组，下次进页面直接回填。

- **回填前先过目录**：存储里留着「解散组」这种已经不存在的名字，会先被服务端目录 `GET /care-tasks/teams` 核掉（丢弃 + 清 key），不会拿它去发清单请求——否则第一批清单就是 400「本租户没有叫「解散组」的执行侧班组」。
- **顺序**：移动端 `await loadTeamOptions()` → 回填 → `load()`；PC 端在「假选中清理」之后、`refreshAll` 之前回填。所以重载后的**第一批清单**就带 `teamName`，不会再先发一次全量。
- **PC 的 URL 优先**：地址栏带 `?teamName=晚班组` 时按 URL 走、不读也不覆盖记忆；清掉参数才回填。
- **两个 key 分仓**：`ky_team_filter_pc`（PC）/ `ky_team_filter_m`（移动端），互不覆盖。
- 后端 / 契约 / 迁移零改动；十四组全链 1074（纯前端复跑）、`multi-instance` 23/23、`verify.ps1` 闸门全部通过。

### 移动端交班行点一下即筛（v5.35）

`/m/tasks` 的「今日交班小结」在「按班组」维度下，五行的前三行（真班组）现在可以点：

- **点一下即筛**：点「早班组 共 258 · 已完成 194 · 待执行 0 · 已跳过 64」→ 下面「班组」下拉变「早班组」、清单重拉 `…&shiftDate=2026-12-27&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84`；**再点同一行**→ 回「全部班组」、请求掉 `teamName`。
- **谁不能点**：「未派单（人还没派）」「执行人未编班组」两行（`team` 为 null）点了没有任何反应，也不发请求；切到「按班次」「按院区」两档，所有行都回到纯文本（行高 21 px、无 `role`、`cursor:auto`）。
- **误触防护**：真班组行上下 10 px 内边距（行高 21 → 41 px）、`cursor:pointer`、`role=button`、`tabindex=0`、`Enter` 同效；选中行浅蓝底 `#ecf5ff` + 内描边。
- **口径不变**：点行只重拉**清单**，交班小结与摘要格仍是全天口径（v5.34 的约定）。
- 后端 / 契约 / 迁移零改动；十四组全链 1074（纯前端复跑）、`multi-instance` 23/23、`verify.ps1` 闸门全部通过。

### 移动端班组筛选（v5.34）

护理员在手机上也能只挑本组的活：`/m/tasks` 筛选行下面多一行「班组」+ 下拉（`placeholder` 全部班组、132 px、可清空）+ 小字「只看该班组的人干的活；摘要格与交班小结仍是全天口径」。

- 纯前端一版：后端 `teamName`（v5.33）与契约一个字没改；`load()` 两条分支（逾期 / 普通）各带 `teamName`，所以「逾期 + 早班组」自然叠乘。
- 只收窄清单：摘要格（待执行 / 已完成 / 逾期未做）与「今日交班小结」仍按全天统计——护理员最怕「待执行 0」被读成「今天没活」。
- 空态给路口：空表尾部写「（已按班组「X」筛；把「班组」下拉清空可看全部班组）」。
- 目录请求是硬检查项：进页面网络里必须出现 `GET /api/v1/care-tasks/teams`（v5.33 就是漏了 `loadTeamOptions()` 才让下拉恒空）。
- 真机（staff1 王护理 / 早班组 / 417×717）：下拉三项「早班组 / 晚班组 / 机动组」；早班组 → 100 条、URL 带 `teamName`；晚班组 → 0 条 + 班组尾巴空态；清空回 100 条、显示「全部班组」；逾期 + 早班组 → 2 条（我名下两条逾期都在早班组）。
- 验证：十四组全链 1074（纯前端复跑）、`multi-instance` 23/23、`verify.ps1` 四断言 + BUILD SUCCESS。

### 班组行可点即筛（v5.33）

「按班组」那几行从「只能看」变成「点了就筛」：`GET /care-tasks` 与 `/care-tasks/export` 各加一个可选 `teamName`，新增只读 `GET /care-tasks/teams` 给下拉供名字。

- 后端：`CareTaskService` 的 `list` 加第十二参、`careTasksCsv` 加第十参；`wrapper` 加第八参 `teamFilter`（落点在 `mineFilter` 之后，`in(executor_id, 本组人)`）；`teams()` 只回名字、不回人数；`resolveTeam` 把 null／空串／纯空白当「不筛」，目录外 → 400「本租户没有叫「X」的执行侧班组（班组在账号页维护，先确认这个班组里有人在岗）」，超 32 字 → 400「teamName 最多 32 个字（现在 N 个）」——**不给空清单**，否则与「这组今天真没活」分不清。
- 前端：筛选条在院区下拉后插「班组（默认全部）」（170 px、clearable）；灰字多一行「班组：全部班组（只看该班组执行人名下的任务；「未派单」「执行人未编班组」不在班组目录里，筛不到它们）」；交班块里三行真班组 `clickable`，点一下把下拉切到它、再点清回；`未派单`／`执行人未编班组` 两行不给 `clickable`、点了没反应；`teamName` 进 URL 可回填，`onMounted` 没带参数时显式清成 `undefined`（防 `el-select` 假选中）。
- 真机（admin，同日清单 total 500）：五行「早班组 共 250 · 已完成 188 · 待执行 0 · 已跳过 62 / 晚班组 共 54 · 待执行 54 / 机动组 共 0 / 未派单（人还没派） 共 170 · 已完成 85 · 已跳过 85 / 执行人未编班组 共 26 · 待执行 26」；点早班组 → 执行人全是「王护理」、行高亮、地址栏带 `teamName=早班组`；再点清回；下拉三项，选机动组空表、清空回全量。
- 本轮修的真缺陷：首版 `onMounted` 漏调 `loadTeamOptions()`，下拉从未请求 `/care-tasks/teams`、选项恒空——冒烟、双实例、闸门全绿也照样是坏的，只有真机看得见。
- 验证：`l1b-smoke` 120 → **129**；十四组全链 **1074**；`multi-instance` 23/23；`verify.ps1` 四断言 + BUILD SUCCESS。

### 班组可在账号页维护（v5.32）

班组不再是「只能 SQL 改」的一列：账号页表格多了「班组」（有值蓝 tag、空值灰字「未编班组」），新建与编辑弹窗各多一格输入框。`PATCH /users/{id}` 的 `teamName` 三态——不传 = 不改、空串 = 清空落 `NULL`、其余 trim 后 ≤32 字（超了 400 点名 `teamName`）。交接班按班组读的同一列，改完下一次请求行名就变，行数与合计不动。移动端交班空态也按维度换成三档话（各院区 / 各班组 / 各班次）。

### 交接班按班组摊开（v5.31）

交接班小结现在有三个切法：`groupBy=slot`（默认，按班次）、`org`（按院区）、`team`（按班组）。班组不建表，只挂在 `users.team_name`（V10 迁移，NULL = 没编班组），目录取本租户执行侧账号去重后的班组名；末尾固定补 `未派单（人还没派）` 与 `执行人未编班组` 两行兜底桶——不补这两行，`sum(rows.total)` 就会小于清单 total，而「行合计 = 清单 total」是这个端点从 v5.27 起就一直当断言用的一行字。前端两端各多一枚「按班组」按钮（移动端三枚各 58×28 px），记忆的合法值扩成 `slot|org|team`。

### 交接班维度记在本机（v5.30）

小结的「按班次 / 按院区」现在会记住上次的选择：PC 用 `ky_handover_group_pc`、移动端用 `ky_handover_group_m`，两个 key 分仓互不覆盖；读只认 `org`，其余（没存过、改坏了、隐私模式读不出）一律回 `slot`，写不进静默降级。因为初值就是记忆值，重进页面第一条 `handover` 请求就带对了 `groupBy`。

### PC 任务页也放交接班小结（v5.29）

照护执行页「当日任务」页多了 `今日交班小结`：`按班次` / `按院区` 两枚小按钮，与移动端同一端点（`groupBy=slot|org`）。按院区时每行可点——点一下把页头「院区」下拉切到它（清单收窄），再点一次清回全部院区。口径写明「全天台账，不跟老人 / 状态筛选走」；`只看逾期未做` 下整块不显示。同版修掉一档硬伤：查询参数类型不对（如 `?shiftDate=bad-date`）以前落 500，现在 400 并指出参数与期望格式。

### 交接班按院区摊开（v5.28）

`/care-tasks/handover` 多一个 `groupBy`：`slot`（默认，按班次）或 `org`（按院区一行，取 `/care-tasks/orgs` 目录，0 条也出一行、公共池 `id=0` 最后），其他值 400。只换维度不换口径——按院区仍是同一个 `wrapper` 换 `orgFilter`，所以「所有行合计 = 同日清单 total」照样成立。移动端一块 `按班次` / `按院区` 小开关，切换只重拉这一块。

### 交接班小结（v5.27）

`GET /api/v1/care-tasks/handover?shiftDate=&mine=` 只读：按 早 / 中 / 晚 / 夜间 给 `total / done / pending / skipped`，末尾另附「该日之前仍欠」。口径复用同一个 `wrapper`，`timeSlot` 为空才补一行 `slot=null`；`mine` 沿用 v5.26 的 `resolveMine`，**`executorId` 传了直接 400**（不认识的参数不许静默忽略）。移动端 `/m/tasks` 摘要格下方多一块「今日交班小结」，403 / 失败整块不显示。

### 只看我名下（v5.26）

**问题**：护理员在手机上打开「逾期」，看到的是「我名下 + 本院区抢单池」的合并清单，顶上那个数字也是两者之和。一个只有 2 条自己活的人，屏幕上写着 19 条，点「去补做」还得一条条挑。而执行侧传 `executorId` 是被服务端**忽略**的（`wrapper` 会把执行侧强制拼成「我名下 OR 待执行且无人认领」，v3.7 起防「全院的活都能抢」），前端口子上根本没有把手。

**做法**：

- 列表与导出各加 `mine`：`true` = 只留 `executor_id = 当前登录账号`，叠加在数据范围 / 逾期 / 院区之上，抢单池被摘掉。
- 收口位置：`eq(executor_id, 我)` 加在「我名下 OR 抢单池」那个 `and(...)` **之后**——AND 上去才只剩自己；放在前面会被 `or` 吃掉。
- `mine` 与 `executorId` 同时给 → **400**；`mine` 与 `executorId` 二选一，列表与导出同一份校验，CSV 尾注多一段 `执行人=只看我名下`。
- 六个内部聚合调用点（工作台计数、`/overdue-summary`）不受影响：六参 `wrapper` 保留并委托（`mineFilter=null`）；旧十参 `list()` 也保留，委托给十一参版本。
- 移动端 `MyTasksView`：摘要格「逾期未做」下方小字「我名下 N（服务端算的 total）」；逾期模式在排序下面多一排 `全部（含抢单池）` / `只看我名下`；提示行与空态改成两个 computed——空态会把「另有 N 条不在你名下（含待认领的抢单池）」写出来，不让人以为活都没了。
- 契约：`l1b-care.yaml` 列表与导出补 `mine`（路径 13 / schema 15 不变）。

**冒烟**：`l1b-smoke` 92 → **96**（admin `mine=true` = 0、staff1 全部行都是自己、`mine`+`executorId` 400、导出行数与注释）；全链 **1036**；`multi-instance` 23/23；闸门 BUILD SUCCESS。

### 首页院区逾期分布 + 一键下钻（v5.25）

**问题**：v5.24 的分布藏在任务页里。运营每天先看工作台，而首页只有一个「逾期未做」总数——想知道压在哪几个院区，得先想起来去照护执行页、再勾「只看逾期未做」。

**做法**：

- `DashboardView` 调任务页那个 `listOverdueByOrg()`，**后端一行没动**；工作台的规矩是「不造新口径、只拼已有读端」，同一个接口两处用，数字不可能两套。
- 逾期卡下面加一行分布：`各院区逾期` + `（今天欠的活压在哪；点院区去看该院区的逾期清单）` + `合计 N 条`；有逾期 `danger/dark`、0 条 `info/plain`、公共池最后。
- 点标签 `router.push('/care?overdue=1&tab=task&orgId=N')`：直接落在任务页逾期模式且按该院区筛好；0 条也能点（进去「暂无数据」本身是信息）。
- 合计与卡片不一致时红字提示「两处本该同一口径，先把这个问题查掉再看数」。
- 降级：403 →「当前账号没有照护权限（`data.care.manage` / `data.care.execute`）」；其他失败 →「院区逾期分布拉取失败（不影响上方数字）」；首页主数字不被带红。
- 任务页与首页共用 `views/dashboard/OrgOverdueStrip.vue`（`home` / `page` 两模式），v5.24 两个窄屏坑只在一处处理（标签独立一行 + `flex: 0 0 auto` + `disable-transitions`）；`main.css` 删掉 `.ky-org-sum` / `.ky-org-tag` 死样式。
- 契约、迁移、后端：**零改动**。

**冒烟**：`report-scope-smoke` 76 → **79**（+3）；全链 14 组 **1032 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 逾期按院区分布（v5.24）

**问题**：v5.23 能按院区筛了，但「今天欠了多少」还是**一个总数**；问「压在哪几个院区」只能一个个筛着数，或者把清单导出来自己加总。

**做法**：

- 新只读端点 `GET /care-tasks/overdue-summary`，参数只认 `beforeDate`（与逾期清单同一套三条校验）；返回 `[{id,name,count}]`，`id=0` = 公共池。
- 口径只借不复刻：`resolveOverdue(...)` 拿可见范围与截止日 → `wrapper(...).select(org_id).groupBy(org_id)` 找出有逾期的院区 → 逐院区给同一个 `wrapper` 加 `orgFilter` 精确数（`org_id is null` 归 `0`）。**不另写 where**，所以分布之和恒等于逾期 `total`。
- 以 `/care-tasks/orgs` 的目录补 0：范围内但今天没逾期的院区也列 `0`，不让它看起来「不在统计里」。
- 排序固定：条数降序 → 同数按 id 升序 → 公共池永远最后。
- 权限 `data.care.manage` / `data.care.execute` 任一，`@Audit("care.task.overdueSummary")`。
- 前端：逾期模式下任务表上方一行 `各院区逾期（截止 <日期>，点院区即筛，再点一次清回全部）` + 若干 `el-tag`（选中 `primary/dark`）；点标签写 `orgId` 进 URL（与下拉同参），再点同一标签清回全部；分布拉失败静默置空。移动端不加。
- 契约：`l1b-care.yaml` 路径 **13**、schema 15。

**两个窄屏坑（已写进 §4.39）**：① 分布行塞进 flex 工具栏会被压成 `width: 0` → 改独立 `.ky-org-sum` 行 + 标签 `flex: 0 0 auto`；② `el-tag` 的 `el-zoom-in-center` 进场过渡在后台标签页停在 `enter-from`（`scrollWidth=97` 而宽度 0）→ `disable-transitions`。

**冒烟**：`l1b-smoke` 86 → **92**（+6）；全链 14 组 **1029 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 任务清单院区筛选（v5.23）

**问题**：任务表有「院区」列却没有筛的口子；机构一多，「只看二院区今天派了哪些活」只能肉眼挑。

**做法**：

- `orgId` 三档：不传 = 不过滤；`0` = 公共池（`org_id is null`）；正数 = `eq(org_id)`，且必须在本账号数据范围内，否则 **403**（`该院区不在你的数据范围内，不能按它筛任务`，不给空表）；负数 400。
- 筛选叠加在数据范围之上（`wrapper` 第 6 参）；`countByStatus` / `countOverdue` 传 `null`，摘要数字不受影响。
- 新端点 `GET /care-tasks/orgs`：只给范围内组织 + 固定的「公共池（未指定院区）」id=0，`@Audit("care.task.orgs")`。
- 导出同步认 `orgId`，尾注加 `院区=…；可见范围=…`。
- 前端：`CareView.vue` 工具栏加「院区（默认全部）」下拉，`orgId` 进 URL；灰字第二行「院区：…（「公共池（未指定院区）」是没挂院区的任务；筛院区在数据范围之上再收一层）」；移动端不加。
- 契约：`l1b-care.yaml` 路径 **12**、schema 15。

**冒烟**：`l1b-smoke` 76 → **86**（+10）；全链 14 组 **1023 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 任务 / 逾期清单导出 CSV（v5.22）

**问题**：清单能看能筛，但看完只能截图；向上报数时逾期天数、院区、执行人要对方自己数，也没有留档。

**做法**：

- 后端把 `list` 的四条参数校验抽成 `resolveOverdue(...)`（返回 `record OverdueSpec(before, sort)`），列表与导出共用——**400 文案只有一处**；`list` 九参签名与行为不变。
- `careTasksCsv(...)` 用同一个 `wrapper`（含执行侧「我名下 + 本院区抢单池」），排序分支同 `list`，只把 `Page` 换成 `w.last("limit 2000")`；`fillDisplayNames` 补院区 / 执行人 / `overdueDays`，老人姓名按 `elderId` 查 `elderly_profiles.name`（查不到写 `#<id>`）。
- 列：`ID,老人,班次日期,时段,院区,执行人,任务内容,状态,来源计划,逾期天数`；BOM + 三条尾注（筛选 / 条数上限 / 天数口径）；单元格含逗号、引号、换行才加引号。
- `GET /care-tasks/export`：权限同列表（manage / execute 任一），`@Audit("care.task.export")`，`X-Export-Files: 1` + `X-Report-Rows`，文件名 `care-tasks-overdue-<截止日>.csv` / `care-tasks-<班次日期或 all>.csv`。
- 前端：`exportCareTasks()` 走既有 `download()`；任务页工具栏按钮跟模式换字「导出逾期清单 / 导出任务清单」，成功 toast「已导出逾期清单 / 已导出任务清单」。
- 契约：`l1b-care.yaml` 加 `/api/v1/care-tasks/export`（路径 **11**、schema 15）。

**冒烟**：`l1b-smoke` 69 → **76**（+7）；全链 14 组 **1013 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 逾期截止日（v5.21）

**问题**：逾期口径把「今天」写死，想核对「上周欠的活」只能按天翻页数。

**做法**：

- 后端：`CareTaskService.list` 加 `beforeDate`（`String`，自己解析 `ISO_DATE`），九参最内层、六/七/八参逐级委托。只在 `overdue=true` 时可用；不传 = 今天。三条 400：非逾期带上（`beforeDate 只在 overdue=true 时可用（按天视图的日期是班次日期本身，不是逾期截止日）`）、晚于今天（`beforeDate 不能晚于今天（…今天及以后的任务不算逾期）`）、格式非法（`beforeDate 只接受 YYYY-MM-DD 格式的日期`）。SQL 上只换 `wrapper(...)` 里的 `lt(shiftDate, …)` 阈值，where 结构与 `overdueSort` 分支不动。
- 管理侧：`CareView.vue` 加 `todayStr` / `beforeDate`（默认今天，`route.query.beforeDate` 回填）/ `onBeforeDateChange()`（写 URL + 重拉）+ 「截止到（默认今天）」`el-date-picker`（`:disabled-date` 挡住未来）；灰字改成「班次日期早于 {beforeDate}（可改，最晚到今天 {todayStr}）…；工作台与移动端摘要格仍按「早于今天」统计」。
- 移动端：`MyTasksView.vue` 逾期模式加「截止到」+ 日期框 + 小字「默认今天，只能往前改」，提示块同步；空态改成「本范围内没有班次日期早于 {beforeDate} 的待执行任务（摘要格仍按「早于今天」）」。
- 契约：`l1b-care.yaml` `/care-tasks` 加 `beforeDate`（string，示例 `2026-12-24`；10 / 15 不变）。

**冒烟**：`l1b-smoke` 64 → **69**（+5）；全链 14 组 **1006 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

**两个新坑**：63）`[IO.File]::ReadAllText` 这类 .NET 调用不认 PowerShell 的 `Set-Location`，相对路径会落到进程 CWD（表现为「找不到路径」），一律传绝对路径；64）模板表达式里写 TS 类型注解（如 `(d: Date) => …`）会被 `vue-tsc` 拒，改用 `<script setup>` 里的薄封装函数。

### 逾期清单显式排序（v5.20）

**问题**：逾期清单从 v5.16 起就是「班次日期升序（最久在前）」，但页面没写这个口径；清单长起来也没法切到另一端看「今天刚漏的」。

**做法**：

- 后端：`CareTaskService.list` 加 `overdueSort`（`oldest` 默认 / `newest`）。三条规则：非 `overdue=true` 带上 → 400；非法值 → 400；空值当 `oldest`。排序只在 `list` 里分支（`newest` 时 `shiftDate`/`timeSlot`/`id` 一起降序），**where 不动**，`total` 与工作台数字不受影响。`CareTaskController` 加同名参数。
- 管理侧：`CareView.vue` 逾期模式多一排 `最久优先` / `最近优先`（`el-radio-group`，`v-if="overdueOnly"`），切换走 `router.replace({query:{...route.query, overdueSort}})` + `loadTasks()`——URL 可直接发给别人；灰字写明「排序：最久优先（原班次日期升序，同一日期按早→夜间再按 ID）」。
- 移动端：`MyTasksView.vue` 逾期模式加同样两键（`.m-sort-seg`），`load()` 逾期分支带 `overdueSort`，提示块补排序口径。
- 契约：`l1b-care.yaml` `/care-tasks` 加 `overdueSort`（enum oldest/newest，default oldest；10 路径 / 15 schema 不变）。

**冒烟**：`l1b-smoke` 60 → **64**（+4：oldest 与不传一致且升序 / newest 降序且条数同 / 非法值 400 / 非逾期带 400）；全链 14 组 **1001 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 逾期天数（v5.19）

**问题**：v5.18 的提醒只说「2 条」，不说「欠了几天」——摘要、蓝带、卡片三处都要人自己减日期；管理侧逾期清单连「班次日期」这一列都没有。

**做法**：

- **服务端算、前端只显示**：`CareTask` 加 `overdueDays`（`@TableField(exist = false)`，不落库），`CareTaskService.fillDisplayNames` 收尾循环里填「今天 - 班次日期」，**仅 `PENDING` 且班次日期早于今天**才有值，其余 null。`list` 与详情共用这个方法，所以两处天然一致。
- **管理侧多一列**：`CareView.vue` 任务表加 `v-if="overdueOnly"` 的「班次日期」列，格内 `2026-12-26` + 红字 `逾期 1 天`（全局 `.ky-late`，`#d9480f` / 600）。非逾期模式不渲染这一列。
- **移动端**：`MyTasksView.vue` 卡片日期 `逾期 1 天 · 2026-12-26`；`TaskDetailView.vue` 的 `overdueDays` 先读服务端值，缺失才本地算（时区/时钟不同不再各说一套）。
- 契约：`l1b-care.yaml` 的 `CareTask` 加 `overdueDays`（nullable，10 路径 / 15 schema 不变）。

**坑 62**：前端模板插值常跨行（`{{` 与三元分在 281 / 282 行），Python 补丁按单行锚点会 0 命中且前面的文件已写盘——先 `Select-String -Pattern 'm-late'` 取真实行号，再用「两行整块」替换；补丁中途失败不要整脚本重跑。

**冒烟**：`l1b-smoke` 57 → **60**（+3：每行 `overdueDays` 恰等于「今天 - 班次日期」/ 今天的 PENDING 不带 / DONE 不带）；全链 14 组 **997 条** 全绿；`multi-instance` 23/23；闸门 R0 45/45 + BUILD SUCCESS。

### 逾期提醒与「原班次」写明（v5.18）

**问题**：v5.17 的逾期是 `/m/tasks` 里第 4 个段控 + 摘要第三格的小数字；护理员上班是「打开手机 → 点第一张卡 → 干活」，不会主动去看那个数字。

**做法（只动 `MyTasksView.vue` / `TaskDetailView.vue`，后端零改动）**：

- `/m/tasks` 摘要下方加蓝带（`overdueCount > 0 && dateMode !== 'overdue' && !bannerDismissed`）：`你有 N 条逾期未做（班次日期早于今天）。` +「去补做」（复用 `pickDate('overdue')`）+「×」（本次会话内不再出现）。
- `/m/tasks/:id` 副标题日期变红字 `逾期 · 原班次 2026-12-26`，并加橙块`这条任务原班次是 2026-12-26，已逾期 1 天。完成或跳过都会留在原班次日期上，不会挪到今天。`
- 详情页 `isOverdue` 只看 `status === 'PENDING'` 与 `shiftDate < 今天`，与后端 `overdue` 同条件。

**验收**：staff1 摘要 `0 / 55 / 2`；蓝带逐字见上，「去补做」进逾期模式后蓝带消失；`/m/tasks/21` 显示「逾期 · 原班次 2026-12-26」「已逾期 1 天」；× 后切「明天」仍不出现。`l1b` **57**、`report-scope` **76**、全链 **994**、`multi-instance` **23**、闸门 45/45。

坑（本轮）：

61. **断言不能只看单页 200 条**：`report-scope` 的「admin 列表同时出现一院区与二院区」原本只读 `/beds?page=1&size=200`。冒烟每轮造床，床位到 313 张后一院区占满第一页，二院区在第二页 → 断言误判为 FAIL，整条全链 `FAIL_GROUPS=1`。修法：按 `total` 翻页取全量（≤5 页 / 1000 张），并加一条「取到数 = min(total,1000)」自证。

### 执行端「逾期」段（v5.17）

**问题**：v5.16 的逾期清单只到管理侧（工作台 → 任务页）。护理员的 `/m/tasks` 只有「今天 / 明天 / 全部」，欠账混在「全部」里，手机上一屏五六张卡，翻到才知道自己漏了 12-26 的活。

**做法（只动 `frontend-web/src/views/mobile/MyTasksView.vue`，后端零改动）**：

- 摘要条加第三格「逾期未做 N」＝ `GET /api/v1/care-tasks?overdue=true&size=1` 的 `total`，点它切进逾期模式。
- 日期段控 3 → 4 键：今天 / 明天 / 全部 / 逾期；选「逾期」时清空状态、三个状态键 `disabled` 整行置灰，只发 `overdue=true`。
- 逾期模式顶部橙框提示：`逾期未做 X 条，其中我名下 A 条、没人认领 B 条[，他人名下 C 条]。口径：班次日期早于今天、状态仍是「待执行」；这里不能再按日期 / 状态筛。`（三个数前端按 `executorId` 分类算）。
- 卡片日期变红字 `逾期 · 2026-12-26`；空态「本范围内没有逾期未做的任务，今天之前的班次都清完了。」；逾期模式下摘要右侧的口径提示隐藏（避免两个「逾期未做」）。

**验收**：staff1（王护理）摘要 `0 / 57 / 2`；切「逾期」状态段控全 disabled、两行卡片（21 / 26，均 12-26）；切回「今天」恢复。`l1b-smoke` **56**（53→56）、`report-scope-smoke` **75**（74→75），全链 **992**、`multi-instance` **23**、闸门 45/45。

坑（本轮）：

60. **`@()` 包出来的「单个值」是数组**：`$exId = @($rows | ... | Select-Object -First 1)` 得到 `Object[]`（长度 1），`13 -ne @(13)` 返回的是数组而不是布尔，`Check` 于是判失败（现象：「越界 2」而两行其实是同一执行人）。取单个值不要包 `@()`。

### 逾期清单可下钻（v5.16）

**问题**：v5.15 那张「逾期未做 2」只是数字，旁边写「按班次日期往前翻任务页补齐」——任务页只能按「某一天 + 某状态」筛，逾期是「早于今天 + 仍 PENDING」的跨日期组合，照着这句话补漏等于逐日往前翻。

**做法**：

- `GET /api/v1/care-tasks` 加 `overdue`（boolean）：`overdue=true` 只留 `shift_date < 今天` + `status='PENDING'`；与 `shiftDate` / `status` **互斥**，同时给出 → 400（40001，话术「overdue=true 时不要再带 shiftDate / status（逾期口径已固定为「班次日期早于今天且待执行」）」）。
- `CareTaskService.wrapper(shiftDate, elderId, executorId, status, overdueBefore)`：第 5 参数非空时只拼逾期条件、不再接 `shiftDate`/`status`；`list` 加七参重载（老签名委托），`countByStatus`/`countOverdue` 一并改走它——**工作台数字与清单同一份 where**。
- 任务页顶部「只看逾期未做」勾选框：勾上切到「当日任务」tab、清空状态、班次日期与状态下拉置灰，只发 `overdue=true`；灰字变「逾期未做：班次日期早于今天、状态「待执行」（不受班次日期与状态筛选影响）」；取消勾选回「班次日期 2026-12-27」口径。
- `?overdue=1&tab=task` 可回填；工作台逾期卡加链接「去看逾期清单」。
- 契约：`docs/contracts/l1b-care.yaml` 加 `overdue` + 一条 `400`（路径 / schema 数不变）。

**验收**：38080/38081 `overdue=true&size=1` 都 `total=2`，SQL 2，`/dashboard/overview.today.overdue` 2，`overdue=false&shiftDate=2026-12-27&status=PENDING` 仍 17；真机 4173 勾选后列表两行（21 / 26），日期输入 `disabled=true`。冒烟 `l1b-smoke` **53**（42→53）、`report-scope-smoke` **74**（72→74），全链 **988** / `multi-instance` **23**，闸门 45/45。

坑（本轮）：

59. **`el-select` 的「假选中」会无声收窄列表**：没有初始值时它会挑第一个选项当选中项——档案按 id 倒序，第一条就是最新的 703「范围无床」。从工作台点进逾期清单（没带 `elderId`），列表被静默收窄到那个人，界面显示「暂无数据」且不报错。修法：`onMounted` 里 `await loadElders()` → `await nextTick()` → 若无 `route.query.elderId` 就 `elderId.value = undefined`，再拉数据。

### 业务工作台（v5.15）

**问题**：`DashboardView.vue` 从 v1 起就是开发者自检页——四个卡写「当前租户 / 当前账号 / 租户账号数 / 角色数」，下面一排权限点 tag。它回答「这个 token 里有什么」，不回答「今天该干什么」：运营早上想看「在住多少、今日待办多少、有没有漏班」，得自己进四个页各翻一遍；演示点进首页，第一屏是 `tenantId = 1`。

**做法**：

- 新端点 `GET /api/v1/dashboard/overview`（`DashboardController` + `DashboardService`，**不设 `@RequiresPerm`**，沿用「登录 + 数据范围」）：`date` / `range{from,to,days=7}` / `today{shiftDate,pending,done,skipped,overdue}` / `report`。
- `report` **就是** `ReportService.campusOverview(今天-6, 今天)` 的整份响应（`tenantWide` / `scopeOrgIds` / `orgs` / `totals` / `range` 原样带回，口径说明不改写）——工作台不自己算床位、在住、入住/退院。
- `today` 走 `CareTaskService` 新增的 `countByStatus(今天, PENDING/DONE/SKIPPED)` 与 `countOverdue(今天)`；`CareTaskService.list` 的 where 抽成私有 `wrapper(...)` 供三者共用（**scope 分支一字未改**）。逾期口径 = `shift_date < 今天 且 status = PENDING`。
- 前端 `DashboardView.vue` 整页重写：一行「今日 2026-12-27 · 近 7 天 2026-12-21 至 2026-12-27 · 当前租户 DEMO · 账号 机构管理员」；四张今日卡（待执行 / 已完成 / 已跳过 / 逾期未做，逾期 > 0 标红 +「有漏项，按班次日期往前翻任务页补齐」）；四张床位卡（床位总数 / 占用率 / 在住 / 范围内院区）；四张近 7 天卡（新开任务 / 入住 / 退院 / 区间完成情况）；院区明细 13 列表格；口径灰字；三个链接 `/care`、`/elders`、`/reports`；底部折叠「账号与权限（调试信息）」（原来的调试内容一字未删）。`orgCount = 0` 时明写「这不是今天没事，而是账号没有绑定到任何院区」。
- 契约新增 `docs/contracts/dashboard.yaml`（`/dashboard/overview` + `ApiResult` / `DashboardOverview` / `DashboardToday` / `DashboardRange` / `DashboardReport`，**1 路径 / 5 schema**）；`l1e-report.yaml` / `l1b-care.yaml` 未改。

**验收**：接口（38080，admin）`date=2026-12-27`、`range 12-21..12-27 / days=7`、今日 17 / 165 / 81 / 逾期 2（SQL 复核 2）、床位 308 / 占用 119 / 38.6% / 在住 119 / 院区 2、近 7 天任务 398 / 完成 254 / 入住 255 / 退院 136；与 `/reports/campus-overview` 同区间逐项相等、与 `/care-tasks?shiftDate&status` 三个 `total` 逐项相等。campus2 只有二院区一行、115 床与 `/beds` 的 `total` 一致；staff1 执行侧 `tenantWide=false`、床位 188、今日待执行 0。真机（4173，417×717）读到上述全部卡片文案与三个链接 href，点「刷新」数字不变、无报错 toast。冒烟 `report-scope-smoke` 57 → **72 条**、全链 14 组 **975 条**、双实例 23 条、闸门 R0 45/45。

坑（本轮）：

58. **排序别留在 where 构造器里**：`wrapper(...)` 一开始连 `orderByAsc(shiftDate, timeSlot, id)` 一起返回，`mapper.selectCount(w)` 会把 `order by` 拼进 count 语句（MySQL 虽容忍，但语义已经不对）；改成构造器只造条件、`list` 在它之上加 `orderByAsc` 再分页，两个 count 不排序。

### 锁定事件明细分页（v5.14）

**问题**：v5.13 能把一张表按实例拆成十份，可这一屏的明细还是「只给最近 20 条」——v5.12 放开到 7 天后，一周积到 94 条时，总数写着「共 94 条」、下面永远 20 行，第 21 条往后在界面上不存在。

**做法**：

- 后端 `PlatformLockEventService`：`summary(Window, limit, offset, instance, dimension, tenantCode)` 先 `count` 出 `total`，再 `events(where, args, limit, offset)`（SQL 末尾 `order by id desc limit ? offset ?`）取本页；响应补 `offset`（回显，负数当 0）与 `hasMore = offset + 本页条数 < total`；`limit` 仍夹 1..100。老签名 `summary(Window, int, ...)` / `summary(int, int, ...)` 各留一行委托（offset 0）；`csv()` / `exportZip()` 显式传 `CSV_MAX, 0`——**导出取全量，不受分页影响**。
- 控制器 `GET /platform/auth/lock-events` 加 `@RequestParam(defaultValue = "0") int offset`；`offset` 超过 `total` 回空列表 + `hasMore=false`（不 400）。
- 契约 `docs/contracts/platform.yaml`：加 `offset`（integer / default 0 / minimum 0）；`LockEventSummary` 补 `offset` / `hasMore` 并入 `required`；20 路径 / 32 schema 不变。
- 前端 `PlatformLoginLocksView.vue`：`PAGE_SIZE = 20`、`eventOffset`；明细标题 `明细（按时间倒序）：共 N 条 · 第 a–b 条（每页 20 条）`；「上一页」在 `offset<=0` 禁用、「下一页」在 `!hasMore` 禁用，下方一行「翻页只切明细，上面的总数与分布仍是整个窗口的」；空页显示「这一页没有数据（offset X 已超出末尾）」+「回到第 1 页」；换窗口 / 换筛选（快捷档、两个 datetime、三个下拉）一律回第 1 页；URL 只在第 2 页起带 `offset`，翻页失败回滚原页并重拉。

**验收**：真机 7 天窗口（12-21 00:00 → 12-27 09:02，共 100 条）第一页「第 1–20 条」→ 下一页 `offset=20`「第 21–40 条」→ 连点到 `offset=80`「第 81–100 条」且下一页禁用 → 上一页 `offset=60`「第 61–80 条」→ 点「近 7 天」URL 去掉 `offset` 回第 1 页；`?offset=200` 打开是空页文案 + 「回到第 1 页」。接口（38080）：`total=94`、`offset=20` 与第一页无重叠、`offset=200` 空 + `hasMore=false` + `total` 不变、`offset=-5` 回显 0。冒烟 `platform-smoke` 284 条全绿、全链 14 组 960 条、双实例 23 条、闸门 R0 45/45。

坑（本轮）：

56. **`applyFilter()` 返回 `void`，不能当布尔用**：`goPage` 里写 `if (!(await applyFilter()))` 直接 `TS1345: An expression of type 'void' cannot be tested for truthiness`；改成先 `if (await loadSummary()) await syncUrl()`，失败分支再回滚 offset 并重拉。
57. **`events(...)` 加参数后，旧调用点全要跟着改**：`summary` 内部改完就打包，`csv()` 与 `exportZip()` 两处仍调三参 `events(c.where, c.args, CSV_MAX)`，`mvn package` 报「实际参数列表和形式参数列表长度不同」——加参数时先把全部调用点列出来再编译。

### 按实例拆包导出 ZIP（v5.13）

**问题**：v5.12 把窗口放到 7 天后，一次按周对账导出来的就是十来台实例的行混在一张表里——想交给「A 实例的值班人只看 A 那几行」，只能拿整表手工拆。这一版只加一个「装法」，不加新数据源。

**做法**

1. 契约开一个口子：导出端点加 `splitBy`，**只认 `instance`**，给别的值 400「splitBy 只支持 instance（收到 xxx）；不拆就直接不带这个参数」——不静默当「不拆」（静默返回混排表比报错更难发现）。
2. 服务端把 CSV 的「表头 + 行 + 尾注」抽成 `csvText(...)`，`csv()` 改成「同 where 数 total → 取行（仍 `CSV_MAX=2000`）→ `csvText(…, note=null)`」，**单份导出逐字不变**（尾注文案一字未改，只是搬了位置）。
3. 新增 `exportZip(...)`：同一份 where、同一批行按 `instance` 分桶（条数降序），`ZipOutputStream`（`java.util.zip`，无新依赖）写 `00-index.csv` + `<两位序号>-<安全名>.csv`；实例标签安全化（`(未标注)` → `unlabeled`，其余非 `[A-Za-z0-9._-]` 压成单个连字符，如 `401248@GoldPickaxe` → `401248-GoldPickaxe`）。
4. 每份 CSV 尾注多一行「# 本文件：实例「X」（N 条）」，其余四行尾注与单份完全一致；索引写 `序号,实例,条数,文件` + 两行尾注。`SPLIT_MAX_FILES=200`，超了 400「按实例拆最多 200 个文件（当前 N 个实例），请先用「实例」筛选收窄」。
5. 响应 `application/zip`、文件名 `…-split.zip`；新增 `X-Export-Files`（实例数 + 1）与 `X-Export-Rows`（数据行数），拆包分支**不返回** `X-Report-Rows`；审计仍只写 1 行 `platform.lock.export`。
6. 前端工具栏在「导出 CSV」与「复制链接」之间加「按实例拆包（ZIP）」（独立 `exportingSplit` loading），`download()` 直接复用，`api/http.ts` 未改一行。

**包内结构**

| 条目 | 内容 |
| --- | --- |
| `00-index.csv` | `序号,实例,条数,文件`，一行一个实例（按条数降序）+ 两行尾注 |
| `NN-<安全名>.csv` | 该实例的行（与单份 CSV 同 10 列）+ 五行尾注（首行「# 本文件：实例「X」（N 条）」） |

**实测**（38080 接口 + 4173 真机）：7 天窗口 → `200 / application/zip / platform-lock-events-custom-202612210000-202612270822-split.zip / X-Export-Files=11 / X-Export-Rows=64`；包内 11 条目（`00-index.csv` + 10 实例：`01-401248-GoldPickaxe.csv` 16 条、`02-unlabeled.csv` 13 条、`03-412844-GoldPickaxe.csv` 8 条…），索引条数之和 = 各实例数据行之和 = 64 = 同窗口 `total`；加 `instance` 筛选再拆 → `X-Export-Files=2`（1 份实例 + 索引）、包内 2 条目；`splitBy=dimension` → 400 逐字；两次成功拆包 = 2 行 `SUCCESS` 审计、非法值那次 1 行 `ERROR` 审计。真机点按钮 → toast「已按实例拆包导出 ZIP（压缩包内 00-index.csv 写清每个实例的条数与文件名；总条数仍最多 2000 条）」，下载落 `platform-lock-events-custom-202612210000-202612270814-split.zip`（8007 字节 / 11 条目）。`npm run typecheck` + `build` 过（`PlatformLoginLocksView-YvsLN-a0.js` 13.68 kB / gzip 5.56 kB、`index-BH6ofKul.js` 1,100.60 kB）；`platform-smoke` **272 条**全绿（+11）、全链 **14 组 948 条** `FAIL_GROUPS=0`、`multi-instance-smoke` 23 条、`verify.ps1` 闸门全过（R0 45/45、BUILD SUCCESS）；契约 `platform.yaml` **20 路径 / 32 schema 不变**。

**顺带收口（冒烟坑 41 泛化）**：任务列表按 `shift_date/time_slot/id` 升序、单页 `size` 上游还被夹到 200，库内任务积到 359 条后「只看第一页」的断言全成假阴——`l1d-scope` 5 处与 `l1c` 1 处改走翻页 `FindTask`（上限 12 页），`scope-detail` 的 `PoolIds` 改翻页取全量 id；`platform-smoke` 的「锁定数不变」放宽为「锁数只减不增、探针那条仍在」（有锁在两次查询间自然到期）。

坑（本轮）：

54. **`-OutFile -PassThru` 的自定义响应头是 `String[]`**：`$resp.Headers['X-Export-Files']` 在冒烟脚本上下文里拿到 `System.String[]`，`[int]` 转换得 0/null；必须 `[int](@($resp.Headers['X-Export-Files'])[0])`。同一写法在独立探针脚本里却是标量——行为依赖调用上下文，别赌。
55. **失败导出的审计 `result` 是 `ERROR` 不是 `FAIL`**：400 的导出请求同样留审计，但 `AuditAspect` 在 `finally` 里按异常写 `ERROR`；按 `FAIL` 断言会得 0 行（本轮实测就是这么红的）。

### 快捷区间与 7 天上限（v5.12）

**问题**：v5.11 能点「从几点到几点」了，但跨度锁死 24 小时——「按周对账」（上周一 00:00 到上周日 23:59，**10079 分钟**）正好被挡在门外，而这几乎是这一屏唯一会天天用到的查法；另外要看一周，还得手点两次日历。

**做法**

1. 后端常量拆两半：`MAX_PRESET_MINUTES = 1440`（预设档「近 N 分钟」仍夹 1..1440，`clampMinutes` 用它）、`MAX_CUSTOM_MINUTES = 10080`（自定义 7 天，`customWindow` 用它）。超限话术：「自定义区间最长 10080 分钟（7 天），收到 N 分钟；更早的历史请到审计日志页按日期查」；CSV 尾注分两支——自定义写「最长 7 天（10080 分钟）」，预设写「预设档 24 小时（1440 分钟）、自定义区间 7 天（10080 分钟）」。
2. 前端在「自定义区间」模式下、两个时间选择器上方加一整行：「快捷」+ **今天 / 昨天 / 本周 / 上周 / 近 7 天**。点一下由 `setRange(kind)` 算好起止、写进 `fromText` / `toText`，再走同一个 `applyFilter()`——「成功才写 URL」这条规矩自动继承。
3. 一周从**周一**算（ISO 口径）：`mondayOf()` 里先 `day = getDay() === 0 ? 7 : getDay()`（周日是 0，要当第 7 天），再往前减 `day - 1` 天；不这么写「本周」会算到上周日去、白白多一天。
4. 灰字「最长 24 小时」改「最长 7 天」，说明段补快捷档一句。

**五档口径**

| 档位 | 起点 | 终点 | 实测跨度 |
| --- | --- | --- | --- |
| 今天 | 今日 00:00:00 | 现在 | 0~1439 分钟 |
| 昨天 | 昨日 00:00:00 | 昨日 23:59:59 | 1439 分钟 |
| 本周 | 本周一 00:00:00 | 现在 | 0~10079 分钟 |
| 上周 | 上周一 00:00:00 | 上周日 23:59:59 | **10079 分钟**（本次放宽的关键用例） |
| 近 7 天 | 6 天前 00:00:00 | 现在 | 8640~10079 分钟 |

**实测**：`npm run typecheck` + `build` 过（`PlatformLoginLocksView-CEcpBs2a.js` 13.00 kB / gzip 5.34 kB、`PlatformLoginLocksView-CNe1RFZK.css` 546 B）；`platform-smoke` **261 条**全绿（+2：7 天整 200、7 天窗口导出 200 + custom 文件名；原「25 小时 400」改「8 天 400」且断言提示含 `10080`；导出审计断言行数 1 → 2）；全链 **14 组 937 条** `FAIL_GROUPS=0`；`multi-instance-smoke` 23 条；`verify.ps1` 闸门全过（R0 45/45、BUILD SUCCESS）；契约 `platform.yaml` **20 路径 / 32 schema 不变**（4 处描述改 10080）。

**真机（4173，591×717）**：新 UI 要 `tab.reload()` 才拿到（`?t=` 这一步没绕过去），AX 里先看到「快捷」「最长 7 天」才算数。`?from=2026-12-27T00:00:00` 打开即自定义模式，回显「当前窗口：自定义区间 12-27 00:00 至 12-27 08:13（跨度 493 分钟）」、「共 64 条 · 涉及实例 10 个 · 涉及租户 2 家」；点「昨天」→ `?from=2026-12-26T00:00:00&to=2026-12-26T23:59:59`、回显「自定义区间 12-26 00:00 至 12-26 23:59（跨度 1439 分钟）」、共 0 条；点「上周」→ `?from=2026-12-14T00:00:00&to=2026-12-20T23:59:59`、回显「跨度 10079 分钟」、共 0 条（这两段 0 条是真数据：库里最早的锁事件是 `2026-12-27 06:16:27`，SQL 核过）；点「本周」→ `?from=2026-12-21T00:00:00&to=2026-12-27T08:14:07`、回显「跨度 9134 分钟」、**共 64 条 · 涉及实例 10 个 · 涉及租户 2 家**；点「近 7 天」→ 同为 `12-21 00:00` 起（今天恰好周日，与本周重合，属正常）；点「今天」→ `12-27 00:00` 至 `08:14:18`；点「导出 CSV」→ toast「已按当前窗口与筛选导出 CSV（最多 2000 条，文件末尾写明了区间、筛选条件与是否截断）」，库内 `platform.lock.export SUCCESS` 1 行（实测后已删）。

坑（本轮）：

52. **jar 被运行中的 java 占着，`repackage` 必失败**：`mvn package` 报 `Unable to rename ...kk-start-0.1.0-SNAPSHOT.jar to ...kk-start-0.1.0-SNAPSHOT.jar.original`——两个实例正跑着这个 jar。先 `Get-Process java | Stop-Process -Force` 再打包，打完重启实例（本轮就是这个顺序）。
53. **`?t=` 也不是万能的，改完前端先验 UI 文案**：本轮 `goto(...?t=新值)` 后 AX 里仍是「最长 24 小时」、没有「快捷」行（拿到的是旧 bundle），`tab.reload()` 之后才变成新 UI。规矩：点任何按钮之前，先在状态里确认新文案存在。

### 自定义起止区间（v5.11）

**问题**：窗口只有「近 15 / 60 / 360 分钟」三档，只能表达「从此刻往前推」。按周对账（周一 00:00 到周日 24:00）、翻某天凌晨的集中撞库、把一次演练的窗口整段摘出来，三档没有一个对得上。

**做法**

1. `PlatformLockEventService` 加 `record Window(from, to, minutes, custom)`：`window(minutes)` 走预设档，`customWindow(from, to)` 走自定义（`from` 必填、`to` 缺省＝现在 / 未来夹到现在、`to` 必须晚于 `from`、跨度 ≤ 10080 分钟即 7 天，v5.12 放宽），`windowOf(minutes, from, to)` 是控制器唯一入口。`summary` / `csv` / `csvFileName` / `describe` / `cond` 全改收 `Window`，老 `int` 签名留成一行委托。
2. `cond` 的 where 补上界 `created_at <= to+1s`：`audit_logs.created_at` 是 `datetime(3)`，秒截断会漏掉「本秒内刚写」的行。
3. `parseTime` 认 `yyyy-MM-ddTHH:mm:ss` / `yyyy-MM-ddTHH:mm` / `yyyy-MM-dd HH:mm:ss` / `yyyy-MM-dd HH:mm` 四种，全失败 400 并回显原值；响应加 `custom`（`minutes` 自定义时＝跨度）。
4. 导出：自定义文件名 `platform-lock-events-custom-<起yyyyMMddHHmm>-<止yyyyMMddHHmm>[-filtered].csv`，尾注写「自定义区间按「起止时刻」查（上界宽容 1 秒）」；其余（10 列 / BOM / 2000 上限 / 写审计）不变。
5. 前端：窗口下拉多「自定义区间」，选中垫「过去 1 小时」并露出两个 `el-date-picker type="datetime"`（占位「起始时间，如 2026-12-26 00:00」「结束时间，留空＝现在」）；窗口回显念后端那份「当前窗口：自定义区间 12-27 05:00 至 12-27 07:59（跨度 179 分钟）」；URL 自定义时写 `from`/`to`、不写 `minutes`。
6. **`applyFilter` 改成成功才写 URL**：第一版并行「发请求 + 写地址栏」，超 24 小时的区间 400 了、地址栏却写成了坏链接；现在 `if (await loadSummary()) await syncUrl()`，失败保持上一个可用视图。
7. 冒烟 17 条：custom 回显 / SQL 同区间对账（上界 +1 秒）/ 明细落在区间 / 三分布自洽 / 只给 from / 只给 to 400 / from≥to 400 / 25 小时 400 / 非法格式 400 / 未来 to 夹到现在 / 区间 + 维度叠加 / 导出文件名与尾注 / 数据行＝total / 写审计 1 行 / 收尾清理。

**实测**：`npm run typecheck` + `build` 过（`PlatformLoginLocksView-4jnsICmQ.js` 11.70 kB、`PlatformLoginLocksView-ByHBhBvF.css` 546 B）；`platform-smoke` **261 条** `ALL GREEN`（v5.12 起；v5.11 当时 259）；全链 **14 组 937 条**（24+23+159+71+42+31+24+30+57+93+35+40+47+261）`FAIL_GROUPS=0`；`multi-instance-smoke` 23 条；`verify.ps1` 闸门全过（R0 45/45）；契约 `platform.yaml` **20 路径 / 32 schema**（只加 query 参数与 `custom`）。

**真机（4173，591×717，`?t=` 绕旧 dist）**：窗口下拉四项「近 15 分钟 / 近 60 分钟 / 近 360 分钟 / 自定义区间」；选自定义 → 两选择器（06:59:16 / 07:59:16 垫值）、URL `?from=2026-12-27T06:59:16&to=2026-12-27T07:59:16`、回显「自定义区间 12-27 06:59 至 12-27 07:59（跨度 60 分钟）」；from 改 05:00 → `共 56 条 · 涉及实例 9 个 · 涉及租户 2 家`、跨度 177→179；清空 to → URL 只留 `from`、后端补到现在；from 改 12-26 00:00（超 24 小时）→ toast「自定义区间最长 1440 分钟（24 小时），收到 1919 分钟；更早的历史请到审计日志页按日期查」，**URL 仍是上一步的可用区间**；`?from=2026-12-27T05:00:00&dimension=ACCOUNT` 打开即还原（两选择器 + 从值 05:00:00 + 筛选：维度 ACCOUNT + 链接行逐字、`t=` 被丢）；点「导出 CSV」→ toast「已按当前窗口与筛选导出 CSV（最多 2000 条，文件末尾写明了区间、筛选条件与是否截断）」，库内 `platform.lock.export SUCCESS` +1 行（实测后已删）。

坑（本轮）：

48. **冒烟里的随机 code 会撞唯一键**：`account-smoke` 每轮建 `AUDITOR_<Get-Random 1..998>`，库里已积 53 个同类角色，本轮随机撞车让「建角色」+ 两条依赖 roleId 的用例连片假红（`id= code=` 看着像 400，其实是 409/唯一键）。改成 `Get-Date('HHmmssfff')`，不依赖库内残留。
49. **`datetime(3)` 的上界必须宽容 1 秒**：`created_at <= to` 会把 `to.500` 那行挡掉，用户看「明明在区间里」。上界一律绑 `to.plusSeconds(1)`。
50. **「发请求」和「写地址栏」不能并行**：前端把 `syncUrl` 与 `loadSummary` 同时发，失败时地址栏留下一条打开就 400 的链接（还会被「复制链接」发出去）。成功才写、失败保持上一个可用视图。
51. **`el-select` 扩项后仍是 combobox 遮挡**：展开下拉要点遮住它的内层 `<span>`（`target_obscured`），选中后两个 `el-date-picker` 的 value 是 `YYYY-MM-DD HH:mm:ss` 而 URL 里是 `T` 分隔；`typeText` 后必须 `Enter` 才触发 change。

### 筛选状态进 URL + 复制链接（v5.10）

**问题**：v5.9 的筛选只属于当下这个人——窗口停在 60、三个下拉停在空。想让同事看「同一段时间、同样三行」，只能口头描述「你选 15 分钟、维度 ACCOUNT、实例 395032」，对方照着点还会点错。

**做法**（只动 `frontend-web/src/views/PlatformLoginLocksView.vue`）

1. 窗口与三个筛选双向绑定 query：`minutes` / `instance` / `dimension` / `tenantCode`。
2. `readQuery()`：`minutes` 只认 15/60/360（`windowOptions.includes(Number(...))` 校验），其它归一到 60；三个筛选按字符串原样套。
3. `applyFilter()`：`loadSummary()` → `syncUrl()`；`syncUrl` 用 `router.replace`（不堆历史）、**只写非默认值**（60 分钟 + 无筛选 → query 为空），`?t=` 杂参数顺手丢掉。
4. 页面多一行 `当前视图链接：<URL>`（等宽、`break-all`、`user-select: all`）+「复制链接」按钮；说明段补一句「本页的窗口与筛选会写进地址栏：把这条链接发给别人，对方打开就是同一个视图（链接只带筛选条件，不带登录状态）」。
5. `copyLink()`：`navigator.clipboard.writeText` + **3 秒 `Promise.race` 超时**（剪贴板权限会被浏览器吊着，`writeText` 既不成功也不报错）；成功 toast「当前视图的链接已复制（只带筛选条件，不带登录状态；对方要先用自己的平台账号登录）」、超时 warning「没能自动复制（浏览器可能还没给剪贴板权限），请手动选中页面上「当前视图链接」那一行」；按钮带 `:loading="copying"` 防连点。

**实测**：`npm run typecheck` + `build` 过（`PlatformLoginLocksView-Basyy606.js` 9.79 kB、`index-ClegxTB7.js` 1,100.60 kB）；带参数打开还原「近 15 分钟 + 实例 395032@GoldPickaxe（4）+ ACCOUNT（4）」、回显与链接行逐字（`t=` 被丢）；窗口切 60 分钟 → `?instance=…&dimension=ACCOUNT`；清空实例 → `?dimension=ACCOUNT`、数据回 25 条 6 实例；`?minutes=999` → 显示 60 分钟、URL 不写 minutes；点复制 → 读到 toast 原文。`verify.ps1` 闸门全过（R0 45/45、BUILD SUCCESS）；`platform-smoke` **242 条**全绿、全链 14 组 **918 条** `FAIL_GROUPS=0`、双实例 **23 条**。

坑（本轮）：

44. **剪贴板权限会被吊在半空**：浏览器弹 `Pending permission prompt: ["clipboard"]`，`navigator.clipboard.writeText` 既不 resolve 也不 reject，按钮像点了没反应。必须自己套 3 秒超时并给「手动选中那一行」兜底；`readText()` 在 agent 的 `evaluate` 里必定 `DEADLINE_EXCEEDED`，剪贴板字节只能人核对。
45. **`router.replace` 不是 `push`**：`push` 会让每次切筛选都压一条历史，后退键变成「逐个回放筛选过程」；`replace` 才是「同一视图换条件」。
46. **默认值不进 URL**：把 `minutes=60` 写进 query，「干净链接」就永远带一条 `minutes=60`；只写非默认值，地址栏才回得到 `/platform/login-locks`。
47. **`size=200` 的老坑又咬人（坑 41 复发）**：床位到 390、任务过 200 后，`admission-scope` 与 `l1c` 第一页装不下靶子（假红 10 + 1 条），改分页拉全；`all-smoke` 在后台 / 936 代码页下会把 docker 的 UTF-8 按 GBK 解码，中文断言（「账号不存在」）假红，内外层都钉死 UTF-8 才恢复全绿。

### 锁定事件筛选与导出（v5.9）

**问题**：v5.8 的汇总屏答的是「有多少」，答不了「哪一部分」——六台实例混在一屏，「打 GoldPickaxe 的那两台是不是重点」得自己数；想把这三小时的事件交给上级，只能对着屏幕抄。

**做法**（三个等值筛选 + 一个导出，共用同一份 where）

1. `PlatformLockEventService` 抽出 `Cond(where, args, from)`，由 `cond(minutes, now, instance, dimension, tenantCode)` 生成同一份 where，总数 / 三份分布 / 明细 / 导出共用。
2. `GET /api/v1/platform/auth/lock-events?instance=&dimension=&tenantCode=` 三个可选等值参数；筛选表达式 `coalesce(nullif(after_digest->>'$.<key>','null'), ?) = ?` —— **右值也参数绑定**，所以 `(未标注)` / `(平台通道)` 这两个「标签值」也能筛。
3. 响应补两块：`filters`（回显三值，null = 未筛）与 `facets`（**永远未筛选口径**再数一遍的实例 / 维度 / 租户分面，筛完下拉不会塌）。
4. 新增 `GET /api/v1/platform/auth/lock-events/export`（`@Audit(platform.lock.export)`）：10 列 CSV + BOM + 尾注（窗口 / 筛选条件 / 匹配条数 / 是否截断），`CSV_MAX=2000`，`Content-Disposition: platform-lock-events-<N>m[-filtered].csv` + `X-Report-Rows`。
5. 前端汇总段加三个 `clearable` 下拉（全部实例 / 全部维度 / 全部租户）+「导出 CSV」，下面一行 `筛选：无（显示全部）` 或 `筛选：实例 395032@GoldPickaxe / 维度 ACCOUNT`。

**实测**：`platform-smoke` **242 条** `ALL GREEN`（v5.8 的 224 + v5.9 的 19）；全链 **14 组 918 条**（24+23+159+71+42+31+24+30+57+93+35+40+47+242）`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 = 45）；`multi-instance-smoke` 23 条；契约 `platform.yaml` **20 路径 / 32 schema**。

**真机（4173，591×717，`?t=` 绕旧 dist）**：筛选行逐字「筛选 / 全部实例 / 全部维度 / 全部租户 / 导出 CSV」，回显「筛选：无（显示全部）」；维度下拉只有 `ACCOUNT（30）` 一项，选中后 `筛选：维度 ACCOUNT`、规模句不变（共 30 条）；实例选 `395032@GoldPickaxe（4）` → `共 4 条 · 涉及实例 1 个 · 涉及租户 2 家`、`筛选：实例 395032@GoldPickaxe / 维度 ACCOUNT`、实例分布只剩 1 行；**再展开实例下拉仍列 6 项**（facet 未塌）；点两次「导出 CSV」→ 库内 `platform.lock.export SUCCESS` 新增 25417 / 25418 两行。

坑（本轮）：

40. **标签值不是库里的值**：`(未标注)` / `(平台通道)` 由 `coalesce` 归一产生，筛选右值必须走参数绑定，硬编码进 SQL 会筛出 0 行。
41. **`facets` 不能跟着筛**：跟着算就会出现「筛完 ACCOUNT，实例下拉里 IP 那一路消失」，用户再也切不回去。
42. **`JAVA_HOME` 默认指着 JDK 8**（`D:\Eclipse Adoptium\jdk-8.0.432.6-hotspot`）：`mvn package` 报「需要')'」（JDK 8 不支持 `instanceof` 模式匹配），打包与 `verify.ps1` 都要在同一 PowerShell 调用里先切到 JDK 17。
43. **in-app browser 缓存旧 dist**：`?t=` 要换新值才拿到新页面；`el-select` 的 combobox 会被内层 span 遮挡（`target_obscured`），要点遮挡它的 span 索引才能展开 `listboxoption`。

### 跨实例锁定汇总（v5.8）

**问题**：v5.7 的审计让「谁被锁过」有了持久证据，但只能**一条一条读**；而 `/auth/login-locks` 那份快照只看得到**本进程**内存（双实例各给一份、重启归零）。
运营真正要答的是三个问题：这个窗口内**一共被锁几次**、**几台机器在挨打**、**打的是平台还是某家机构** —— 都要人肉数。

**做法**（只写一个字段，只加一屏只读）

1. `LoginLockAuditor` 的 `after_digest` 首个字段写 `instance`：取配置 `kangyang.instance.id`，留空则用 `ManagementFactory.getRuntimeMXBean().getName()`（即 `pid@主机名`）。**不加列、不迁移**——明细本来就是 JSON。
2. 新增 `PlatformLockEventService#summary(minutes, limit)`：一次查询给出 `total` + 三份分布（`instances` / `dimensions` / `tenants`）+ 最近 `limit` 条明细。
3. `GET /api/v1/platform/auth/lock-events?minutes=60&limit=20`：`minutes` 夹 1..1440、`limit` 夹 1..100，**越界回显夹后值、不报 400**；只读、`@Audit` 不挂（事故里会反复刷新）；租户 token 403、无 token 401。

**返回形状**

| 字段 | 说明 |
|---|---|
| `minutes` / `limit` / `from` / `to` | 夹后入参与窗口（时间串 `yyyy-MM-dd HH:mm:ss`，窗口是 `created_at >= from`） |
| `total` | 窗口内 `auth.login.lock` 行数（与三份分布同一份 where） |
| `instances[]` / `dimensions[]` / `tenants[]` | `{name, count}`；`instance` 缺失（v5.7 之前的行）→ `(未标注)`，`dimension` 缺失 → `(未知)`，`tenantCode` 为 JSON null → `(平台通道)` |
| `events[]` | 最近 `limit` 条，字段**已平铺**：`id` / `createdAt` / `instance` / `dimension` / `tenantCode` / `username` / `ipMasked` / `failures` / `lockSeconds` / `reason` |

**前端逐字（盲人用户可照读）**

- 登录锁定页，工具栏下面那块内存快照不动；表格再往下是小标题「跨实例汇总（来自审计表）」。
- 该小标题下一行左侧是标签「统计窗口」，右侧下拉，当前值默认「近 60 分钟」，可切「近 15 分钟」「近 60 分钟」「近 360 分钟」。
- 下拉下一行是规模句：`共 24 条 · 涉及实例 4 个 · 涉及租户 2 家 · 明细最多 20 条`。
- 再下一行是说明：`数据来自审计表（动作名 auth.login.lock），双实例共享、重启不丢；上面那块只是本实例内存快照。`
- 再往下是两列表头「实例」「条数」，行如 `(未标注 · v5.7 之前的行没有实例字段)` `13`、`386264@GoldPickaxe` `8`、`385640@GoldPickaxe` `2`、`359416@GoldPickaxe` `1`。
- 再往下是小标题「最近 20 条明细（按时间倒序）：」，两列表头「时间」「事件」，行如 `12-27 06:52` / `账号 · 平台通道 / lg_pk_374750（失败 5 次，锁 5 分钟）· 386264@GoldPickaxe`。
- 切到「近 15 分钟」后规模句变成 `共 11 条 · 涉及实例 3 个 · 涉及租户 2 家 · 明细最多 20 条`，13 行「(未标注)」被正确排除。

**命令**

```powershell
pwsh scripts/platform-smoke.ps1   # 224 条（v5.7 的 209 + v5.8 的 15）
pwsh scripts/all-smoke.ps1        # 十四组串联，900 条
```

**实测**：`platform-smoke` 224 条 `ALL GREEN`；全链 **14 组 900 条**（24+23+159+71+42+31+24+30+57+93+35+40+47+224）`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 = 45）；`multi-instance-smoke` 23 条。
接口手测：默认 60 分钟 → 13 行全 `(未标注)`；`minutes=0&limit=999` → 回显 1 / 100；`minutes=1` vs `1440` → 1 vs 14。

**坑**

- **`->>` 取 JSON null 得到字符串 `'null'`**：不 `coalesce(nullif(x, 'null'), 标签)`，「平台通道」会显示成一个叫 `null` 的租户。
- **`Timestamp` 序列化成带 `T` 的 ISO 串**：前端按「月-日 时:分」截取会切出 `12-27T06:43`，必须在服务端格式化。
- **造锁要算来源维度阈值 40**：v5.7 段每轮已用掉 ~15 次失败，v5.8 段开头与结尾各做一次成功租户登录把计数清零，中间只造 1 把锁（5 次失败）。
- **591px 视口容不下第三列**：把实例并进事件文案末尾（`· pid@主机名`），事件列 `min-width` 从 230 收到 214，横滚消失。
- **别用「旧实例」当断言目标**：已停进程留下的行会一直躺在库里（`359416@GoldPickaxe`），只能断言「新事件带本实例标识且 ≠ `(未标注)`」。

### 锁定事件审计（v5.7）

**问题**：v5.6 那一页是**内存快照**——重启即空，两个实例各看各的。更要紧的是侦察时翻审计表翻出来的事：
平台登录入口挂着 `@Audit`，而 `AuditAspect` 在 `finally` 里写库，于是**每一次登录失败都落一行 `platform.login` ERROR**（实测 **226** 条）。
v5.5 / v5.6 文档里「失败登录不进审计」只对租户通道成立（`AuthController#login` 上没有 `@Audit`）。

**做法**（一手收写放大、一手补证据）

1. `@Audit` 加 `skipOnError`（默认 `false`，旧行为不动）→ `AuditAspect#write` 首行 `if ("ERROR".equals(result) && audit.skipOnError()) return;`，只标在 `PlatformController#login`：失败与 429 不再入库，成功仍写 `platform.login SUCCESS`。
2. 新增内核 `LoginLockAuditor`：**只在 `bump` 返回 true 那一刻**写一行 `auth.login.lock`——一条锁一行，锁期间再撞不写（这是 `bump` 的天然语义）。
3. **每分钟 20 条上限**（`kangyang.auth.login-guard.audit-max-per-minute`），超出丢弃但计数：`snapshot()` 多一个 `droppedAudits`，台账工具栏显示「超频丢弃 N 条」，不做静默。
4. 内容只放脱敏摘要，`tenant_id` 固定 **0**（登录没有租户上下文，平台审计页的口径就是 `tenant_id = 0`；写字面量以外的值等于让证据在页面上不可见）。

**落库形状**

| 字段 | 值 |
|---|---|
| `action` | `auth.login.lock` |
| `module_code` / `resource_type` | `auth` / `login_lock` |
| `result` | **`DENIED`**（`FAIL` 是「抛了异常」，`DENIED` 是「被规则拒了」，排查路径不同） |
| `ip` | 打码后的 `127.0.*.*`（和台账页同一个口径） |
| `after_digest` | `{"reason":"账号不存在","failures":5,"ipMasked":"127.0.*.*","username":"lg_ae_t_328946","dimension":"ACCOUNT","tenantCode":"DEMO","lockSeconds":300}`（平台通道 `tenantCode` 为裸 `null`） |
| `tenant_id` | `0` |

**为什么手写 JSON**：`kk-core` / `kk-start` 的 pom 都**没有** `jackson-databind`（`jjwt-jackson` 是 JWT 的传递依赖）。第一版用 `ObjectMapper` 编译报「找不到符号 com.fasterxml.jackson.databind」→ 改成手写 `digest()` + `esc()`（`"`、`\\`、`\\n\\r\\t`、0x00–0x1F 转 `\\u%04x`）。

**明细怎么到页面**：`AuditLogRow` 加 `detail`——`after_digest` 的**原文 JSON 字符串**（前端自行 JSON.parse；契约里写 `string` 不写 object，因为各 action 的形状不同，硬塞联合 schema 只会让契约失真）。
`detailText(row)` 认 `dimension`：ACCOUNT → `账号 · DEMO / xxx（失败 5 次，锁 5 分钟）`；IP → `来源 IP · 127.0.*.*（失败 40 次，锁 5 分钟）`；解析不出 → `—`。

**前端逐字（盲人用户可照读）**

- 登录锁定页，表格下方新增小标题「最近锁定事件（持久 · 来自审计）」，说明「共 N 条，最多显示 20 条。这里的事件来自审计表（动作名 auth.login.lock），跨实例、重启不丢。」；两列表头「时间」「事件」，行如 `12-27 06:34` / `账号 · 平台通道 / ui_ev_842831（失败 5 次，锁 5 分钟）`；空态「暂无持久化的锁定事件。」
- 原提示框加第 4 段：「上面这块是内存快照，重启即空；下面「最近锁定事件」来自审计表，跨实例、可追溯。每次锁定写一条审计，每分钟最多 20 条，超出会丢弃并在工具栏显示「超频丢弃」。」
- 工具栏在丢弃数 > 0 时多一枚红色标签「超频丢弃 N 条」（实测为 0 时不出现）。
- 审计日志页在「对象」列后加「明细」列，`auth.login.lock` 行显示中文摘要，其它动作多为「—」。

**命令**

```powershell
pwsh scripts/platform-smoke.ps1   # 209 条（v5.6 的 196 + v5.7 的 13）
pwsh scripts/all-smoke.ps1        # 十四组串联，885 条
```

**实测**：`platform-smoke` 末行「平台平面冒烟：209 条，FAIL 0 条」/ `ALL GREEN`；全链 **14 组 885 条**（24+23+159+71+42+31+24+30+57+93+35+40+47+209）`FAIL_GROUPS=0`；
`verify.ps1` 闸门通过（R0 = 45）；`multi-instance-smoke` 23 条。
手测（38080）：平台探针 5 次 401 → 第 6 次 429，`platform.login ERROR` 恒 226 不动，`auth.login.lock` +1；租户探针同样 +1（`tenantCode: "DEMO"`）。
真机（4173，591×717）：登录锁定页「最近锁定事件」13 行可读；审计页 `auth.login.lock` 行「被拒」/ `login_lock` / `auth` / `127.0.*.*` /「账号 · 平台通道 / ui_ev_842831（失败 5 次，锁 5 分钟）」。

**坑**

- **造锁必须真实失败，而来源维度阈值是 40**：v5.7 第一版用例跑了 25 把锁（125 次失败），把本机 IP 锁了 5 分钟，后面十来个登录用例连片 429（`401` 全变 `429`）。现在每轮失败次数压在 20 左右：连跑两轮 ≈ 40，**第三轮前要等 5 分钟**。
- **别拿上一段造的锁当核对对象**：a锁行的 `id` 早于本段的 `max(id)` 快照，按 `id > mark` 查就是 0 行 → 本段自己再造一把。
- **MySQL 对 JSON `null` 的 `->>` 返回字符串 `'null'`**（不是 SQL NULL）：判「平台通道」要用 `after_digest->>'$.tenantCode' = 'null'`，不能写 `is null`（实测返回 0 行）。
- **PowerShell 三连引号**：`...ip regexp ''...$'''` 会把 Python / PS 的字符串直接截断，判「完整 IPv4」改用 `length(ip) - length(replace(ip, 0x2E, 0x20)) = 3`。

### 登录锁定台账（v5.6）

**问题**：v5.5 把撞库挡住了，但**挡的过程看不见**——失败计数只在内存里，运营能看到的只有「用户说登不上」
和日志里一串 `warn`：谁被锁了、还要等多久、是不是某个 IP 在换着账号撞，界面上一个字都没有。
撞库发生时运营第一件要做的事就是判断「自己人被锁，还是有人在打我们」。

**做法**：`LoginGuard#snapshot()` + 平台只读端点 `GET /api/v1/platform/auth/login-locks`。
不加表、不加权限点、**不写审计、不加 `@Audit`**（运营在事故中会高频刷新，写审计等于给审计表灌水，而这个动作不改变任何东西）。

**响应**

| 字段 | 说明 |
|---|---|
| `enabled` / `accountMaxFailures` / `ipMaxFailures` / `windowSeconds` / `lockSeconds` | 阈值与开关回显（页面不自己编数字） |
| `entries` | 内存里所有计数桶（含「错几次还没锁」的） |
| `lockedAccounts` / `lockedIps` | 锁定中的数量 |
| `locks[]` | `dimension`(ACCOUNT/IP) / `tenantCode`（平台为 `P`）/ `username` / `ipMasked` / `failures` / `lockLeftSeconds`，按剩余秒数**降序** |

**三条硬约束**

1. **只列锁定中的桶**，不列「错几次还没到阈值」——那是风声，不是事故，列出来会淹没真被锁的那几条。
2. **IP 在服务端就打码**（IPv4 留前两段 `127.0.*.*`；非 IPv4 截前 6 字符加 `***`；空或 `-` 写「未知来源」）——前端拿不到它不该拿到的东西。
3. **平台通道不判、不计来源锁**（v5.6 修正的真缺陷）：来源锁对同一出口 IP 是**连坐**的，而运营往往和撞库者同处一个办公网；
   若平台也判来源锁，「租户侧被打满 40 次」的结果是「运营被锁在门外，进不去看这一页」，而这一页的存在前提正是「最需要的时候进得来」。
   `isPlatform(tenantCode)` 为真时：不探来源锁、不计来源失败、成功登录也不清来源键。平台账号只有几个，账号维度 5 次足够拦。

**前端逐字（盲人用户可照读）**：平台台侧栏第三项「登录锁定」，页面标题「登录锁定」。
工具栏「刷新」+「上次刷新：06:02:11」+ 三枚标签「锁定账号 2 个」「锁定来源 1 个」「计数表 38 条」；
提示框标题「这是当前实例内存里的锁定快照，只读」，三段说明（账号维度阈值 / 来源维度阈值 + 「来源锁定只拦租户登录，不拦平台登录」/
「只列锁定中、多实例各算一份、本页不自动刷新」）；表格两列「对象」「剩余锁定」，行文案
`来源 IP · 127.0.*.*（失败 40 次）` / `账号 · 平台通道 / ui_plt_119707（失败 5 次）` / `账号 · DEMO / ui_acc_328946（失败 5 次）`，
剩余写「约 4 分 23 秒」（不自动走秒，所以加「约」）；空态「当前没有锁定的账号或来源。」

**命令**

```powershell
pwsh scripts/platform-smoke.ps1   # 209 条（v5.6 的 196 条 + v5.7 的 13 条审计用例）
pwsh scripts/all-smoke.ps1        # 十四组串联，885 条
```

**实测**：`platform-smoke` 末行「平台平面冒烟：209 条，FAIL 0 条」；全链 **14 组 885 条**
（24+23+159+71+42+31+24+30+57+93+35+40+47+209）`FAIL_GROUPS=0`（v5.6 当时是 196 / 872）；`verify.ps1` 闸门通过（R0 = 45）；`multi-instance-smoke` 23 条。
来源维度的真锁用**临时第三实例** 38082（`--kangyang.auth.login-guard.ip-max-failures=1` 覆盖配置）验：
一次租户失败即锁 → 同实例租户 `admin` 正确密码 **429**（`Retry-After: 300`）、**平台正确密码 200**、台账 `lockedIps=1` / `ipMasked=127.0.*.*`；
打完即停，主实例 38080 毫发无损（顺带反证「每实例各算一份」）。
真机（4173，591×717）：逐字核对有数据态（三行 + 三枚标签 2/1/38）与空态（三枚标签归零 + 空态文案）两屏；重启 38080 后刷新归零。

**坑**

- **「空态」用例不可重复跑**：锁在内存里活 5 分钟，上一轮刚跑完再跑「空态」必红 → 改成自洽断言（`lockedAccounts` = 清单里 ACCOUNT 条数、`entries ≥ locks.length`），并把「恰好 1 条 / 2 条」改成 `-ge` + 单独确认本条探针存在。
- **来源阈值 40 不能在冒烟里真打满**：打满后本机 5 分钟内所有租户登录（含 `admin`）都 429，后面十几组全红。真验来源维度只能起临时实例 + 覆盖阈值。
- **`entries` 与 `locks.length` 天生不等**（实测 38 vs 3）：`entries` 含「错几次还没锁」的桶，页面两个数都要讲，否则会被读成「38 个账号被锁」。
- **账号键拆解必须 `split("\\|", 3)`**：用户名里若带竖线，limit 缺省会多拆出一段，租户与用户名双错位。
- **前端一打开就读是假空**：`onMounted` 的请求还没回来，读到的是初值（阈值 0、「尚未刷新」）；实测要等一次刷新或 800ms。
- **四列在 591px 视口里溢出 258px**（侧栏 208px 后只剩 383px）：改两列（类型与失败次数并进对象列，`min-width 180` + `width 150`）后主区不再横滚。
- **本页不做自动轮询**：事故里人会自己刷新；自动刷新会把「5 分钟窗口」变成动画，也会让盲读的秒数一直变。

### 登录失败限流（v5.5）

**问题**：v5.2–v5.4 把「权限正确性」这条线做得很硬，但**两个登录入口本身是裸的**——没有任何失败计数。
脚本每 2 秒试一次密码字典，一天 4 万多次，全程正常 401；平台通道 `platform` 一旦被撞开，整个跨租户平面就归别人；
审计也帮不上（失败的登录本来就不进审计）。

**做法**：`kk-core/auth/LoginGuard`（纯内存 `ConcurrentHashMap`，不写库、不引 Redis）。

| 维度 | 键 | 阈值 | 锁 |
|---|---|---|---|
| 账号 | `a|租户编码|用户名`（平台通道 `P`） | 5 次失败 / 5 分钟 | 5 分钟 |
| 来源 | `i|客户端IP` | 40 次失败 / 5 分钟 | 5 分钟（NAT 后面的人会互相连累，所以高一个量级） |

三条设计决定：① **先判锁、再校验密码**（`ensureNotLocked` 在 service 第一行，锁定期连 BCrypt 都不跑，也堵住「锁着试对密码」）；
② **键用输入的原文**（租户不存在 / 账号不存在 / 密码错同键同话术），否则「被限流」本身就是账号枚举；
③ **话术不给进度条**（不说还剩几次）。成功登录即清零（账号键 + IP 键一起清）。

**接口**：`429` + `Retry-After: N` 头 + body `{"code":42900,"message":"登录尝试次数过多，已临时锁定，请 N 秒后再试","data":{"retryAfterSeconds":N}}`。
两处都给，是给两种消费者：网关/脚本读头，前端按钮读 body。新错误码 `TOO_MANY_REQUESTS(42900)`，新异常 `LoginLockedException`（不复用 `BizException`，
它要多带秒数）。配置 `kangyang.auth.login-guard{enabled,max-failures=5,window-seconds=300,lock-seconds=300,ip-max-failures=40}`，都可环境变量覆盖。

**前端逐字（盲人用户可照读）**：两个登录页收到 `code=42900` 后 ——
toast「登录尝试次数过多，已临时锁定，请 287 秒后再试」（服务端原文案）；表单上方黄条 `el-alert` 标题「登录已临时锁定」、
说明「连续登录失败次数过多，请 286 秒后再试。等待期间不必重复点击。」；主按钮变「286 秒后可再试」并 `disabled`，归零恢复「登录」/「登录平台」。
倒计时中点击只提示「已临时锁定，N 秒后可再试」，不发请求。秒数差 1 是正常的（toast 用响应秒数，黄条是本地倒计时）。

**命令**

```powershell
pwsh scripts/auth-smoke.ps1       # 24 条（v5.5 加 13 条限流用例）
pwsh scripts/all-smoke.ps1        # 十四组串联，853 条（v5.5 当时的条数；v5.7 起为 14 组 885 条）
```

**实测**：`auth-smoke` 24 条 `全部通过`（探针全是随机「不存在账号」：5 次 401 → 第 6 次 429/42900 → `Retry-After=300` →
`data.retryAfterSeconds=300` → 锁定期正确密码也 429 → 话术不含「还剩」→ 同租户另一账号 401 → admin 200 →
平台同 5 次 → 429 → 平台正常登录 200 → t1staff 3 错 + 成功 + 4 错仍 401 → 恢复 200）；
全链 **14 组 853 条**（24+23+159+71+42+31+24+30+57+93+35+40+47+177）`FAIL_GROUPS=0`（v5.5 当时的条数；v5.7 起为 885 条，`platform-smoke` 209）；`verify.ps1` 闸门通过（R0 = 45）。
真机：4173 `/login` 与 `/platform/login` 各实测一次锁定（黄条 286 / 272 秒、按钮「286 秒后可再试」`[disabled]`、toast 287 / 273 秒）。

**坑**

- `failures` 不在锁释放时归零 → 解封后再错一次立刻再锁（等于永久锁）。`bump` 里「锁刚释放」与「窗口过期」两种重置必须分开处理。
- 冒烟**绝不能拿真实账号撞阈值**：用随机不存在账号，否则 `t1staff` 被锁会把后面 13 组全带红。
- IP 键会因为本地反复跑冒烟累积；每次成功登录都会清 IP 键（每组开头 admin 登录就是解毒），真要清就重启实例。
- 平台与租户共用限流器必须分键前缀（`P`），否则撞租户账号会把平台账号也锁了。
- 429 不要加 `@Audit`：审计写库，攻击者正好拿它做写放大。
- `ClientIp` 的 `X-Forwarded-For` 只取第一段；真上反向代理要确认代理**覆盖**而不是追加这两个头，否则来源维度能被伪造绕过。

### 权益弹窗的缓存观测（v5.4）

**问题**：v5.3 在库里有代际号，但运营**看不见它在不在工作**。缓存条目在三个进程内 Map 里，页面能看到的只有「权益快照」这份结果；
结果对不上时（「为什么这台实例还放行？」），只能 `docker exec`、等一个 TTL、或者猜。

**做法**：不新增端点，把观测加进已有的 `GET /api/v1/platform/tenants/{id}/entitlements`——响应多一个 `cache` 块：
库里四个 scope 的代际号 + 三处缓存**本实例**的条目状态。

**一句顺序**：`cacheBlock(id)` 必须在 `snapshot(id)` **之前**采。`snapshot` 撞到「代际号落后」或「TTL 到点」会重算并回填条目，
顺序反了就永远只看到 `HIT`——面板会被自己的读操作修好，什么也看不见。

**四种状态（权益那一条）**

| state | 门槛 | 运营怎么读 |
|---|---|---|
| `HIT` | 条目在、`entry.epoch == 库里的值`、未过 TTL | 看的是最新一代，下一个请求直接吃缓存 |
| `STALE` | 条目在、未过 TTL、但 `entry.epoch != 库里的值` | 库里已被改过，**下一个请求就会重算，不用等 TTL** |
| `EXPIRED` | 条目还在但 TTL 到点 | 时间到了自然失效（观测时顺手清掉） |
| `MISS` | 本实例没算过这个租户 | 冷启动 / 刚重启 / 没人访问过 |

**新增 / 改动**

| 位置 | 内容 |
|---|---|
| `kk-core/.../scope/EntitlementService.java` | 加 `ttlSeconds()` / `cacheInspect(tenantId)`：只观察不刷新（`EXPIRED` 时顺手摘掉废条目）；`entryEpoch=-1` 表示无条目 |
| `kk-core/.../auth/PermService.java` | 加 `ttlSeconds()` / `cacheStats(tenantId)`：按 `t{tenantId}:` 前缀聚合 `entries` / `live` / `stale` / `dbEpoch` / `minTtlLeftMs`，只数不改 |
| `kk-core/.../auth/TokenVersionService.java` | 加 `ttlSeconds()` / `cacheStats(tenantId)`：租户通道按 `t{tenantId}:`、平台通道按 `p` 前缀全局聚合（`platformEntries` / `platformLive` / `platformStale` / `platformEpoch`） |
| `kk-start/.../service/PlatformTenantService.java` | 构造器加 `PermService` / `CacheEpochService`；`entitlements(id)` 先 `cacheBlock(id)` 再 `snapshot(id)`；响应加 `cache` |
| `frontend-web/src/api/types.ts` | `TenantCacheScope` / `TenantCacheInfo`；`TenantEntitlements` 加可空 `cache` |
| `frontend-web/src/views/PlatformTenantsView.vue` | 弹窗内加「缓存状态（本实例 · 只读）」段（`el-divider` + 说明 + 六项 `el-descriptions`）与 6 个 helper |

**前端逐字（盲人用户可照读）**：`el-divider`「缓存状态（本实例 · 只读）」→ 说明第一段「打开弹窗之前，本实例缓存里这份权益是：」+ 状态句
（`命中（条目里的代际号与库里一致）` / `落后（库里的代际号更新了，打开时已重算）` / `已过期（TTL 到点，打开时已重算）` / `未缓存（本实例还没算过这份权益）`）
→ 说明第二段讲「代际号在库里、三个 scope、平台通道另有全局一份、落后大于 0 说明下一个请求就重算、TTL 只兜时间自己走到」。
六项：权益缓存（`剩余约 33.9 秒（TTL 60 秒）`）、权益代际号（`条目 22 · 库里 23`）、权限点条目（`1 条（有效 0，已过期 1，落后 0），代际号 450`）、
token 版本条目（同格式）、平台通道条目（全局，同格式）、库里四个代际号（`权限点 450 · 权益 23 · 版本 23 · 平台 0`）。`-1` 一律显示破折号。

**命令**

```powershell
pwsh scripts/platform-smoke.ps1   # 177 条（含 v5.4 的 14 条缓存观测）
pwsh scripts/all-smoke.ps1        # 十四组串联，日志 work\tmp\chain_v53_<组>.log
```

**实测**：`platform-smoke` `平台平面冒烟：177 条，FAIL 0 条` / `ALL GREEN`（`HIT entry=25 db=25` → 直改库 bump → `STALE entry=25 db=26` →
重算后 `HIT entry=26 db=26`；TTL `perm=10 ent=60 ver=60`；平台通道 `entries=1 stale=0`；只读 `before=2/ACTIVE after=2/ACTIVE`）；
全链 **14 组 840 条**（11+23+159+71+42+31+24+30+57+93+35+40+47+177）`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 = 45）。（v5.4 当时的条数；v5.5 起为 14 组 853 条，见上一节）
真机：4173 平台台 → 租户 DEMO「套餐/权益」，三段逐字核对过（命中 / 落后（打库 bump 后）/ 已过期（等 TTL 到点））。

**坑**

- 观测顺序是这一版唯一硬约束：`cacheBlock` 放 `snapshot` 之前，顺序一改，冒烟全绿而面板失效（`HIT` 永远成立）。
- `entries` 含「已过期但还没被清掉」的条目（`fresh()` 只在真读时才清），所以 `entries` 与 `live` 天然可能不等，前端两个数都要讲。
- 平台通道的 `platformEntries` 与租户的 `entries` **不能相加**（一个是全局 `p` 键、一个是 `t{id}:` 前缀）。
- 多实例下同一租户在两个实例上的 `cache` 本来就不同（各自内存），这是面板存在的理由，不要为「看着一致」去做全局聚合。

### 跨实例缓存代际号（v5.3）

**问题**：v5.2 让权限点「请求时现算」，撤权/改期/踢人都在一个进程里即时生效。但三处缓存都只活在本进程
（权限点 10 秒、权益 60 秒、token 版本 60 秒）——**部署两个实例后，A 上撤的权，B 上还在放行，最长一个 TTL**。

**做法**：库里放一张两列小表当「代际号」，缓存条目记下「算它时的代际号」，命中前先比库里的值，对不上就重算。
写路径只做一件事：把代际号 +1。真相永远在库 → 多实例天然一致、零广播、无消息丢失。

```sql
-- db/migration/V9__core_cache_epochs.sql
cache_epochs(tenant_id, scope, epoch, bumped_at)   -- primary key (tenant_id, scope)
-- scope: perm=权限点 / entitlement=权益 / version=租户 token 版本 / platform=平台通道主体
```

**新增 / 改动**

| 位置 | 内容 |
|---|---|
| `db/migration/V9__core_cache_epochs.sql` | 建表；表数 44 → 45（自检 `R0_table_count` 期望值同步） |
| `kk-core/.../cache/CacheEpochService.java` | 新建：`epochOf`（无行=0）/ `epochsOf`（一次读全 scope）/ `bump`（`on duplicate key update epoch=epoch+1`） |
| `kk-core/.../auth/PermService.java` | 条目加 `epoch`，`permsOf` 先比代际号；`invalidate` / `invalidateRole` / `invalidateTenant` 里 bump |
| `kk-core/.../scope/EntitlementService.java` | 条目加 `epoch`，`entryOf` 先比；`invalidate` / `invalidateAfterCommit` 里 bump |
| `kk-core/.../auth/TokenVersionService.java` | 条目加 `epoch`，租户通道比 `version`、平台通道比 `platform`；三处 bump |
| `kk-start/application.yml` | 三处 TTL 显式化并注明「跨实例靠代际号，TTL 只兜绕过代际号的直改库」 |

**为什么不用 Redis / 事件表**：POC 只有一个 MySQL 容器，加 Redis 等于把部署门槛抬高一档，而 pub/sub 是尽力送达——
丢一条消息就退化成本地 TTL，还得做重连、降级、去重；事件表轮询则有 1 秒延迟与表增长。代际号没有广播、没有延迟、不会增长，
代价只是**每个请求多一次单行主键查询**。更大的好处是事务语义自洽：代际号的 +1 与业务写入同事务，提交前别人读旧号配旧数据、
提交后读新号重算、回滚则一起回滚——v3.2 起那个「提交前清缓存、并发读者回填旧值」的坑在这里根本不存在。

**TTL 为什么还要留**：代际号只覆盖「别人改了」。授权 `effective_from` 到点、订阅 `end_at` 到期，是「时间自己走到」，
库里没有任何行被写、代际号不会变，只能靠 TTL 与「到期点对齐」兜住。两者互补。

**命令**

```powershell
# 双实例（同一个 jar、同一个库，只是端口不同）
java -jar server/kk-start/target/kk-start-0.1.0-SNAPSHOT.jar --server.port=38080
java -jar server/kk-start/target/kk-start-0.1.0-SNAPSHOT.jar --server.port=38081

pwsh scripts/multi-instance-smoke.ps1    # 23 条：A 改、B 读同一个 token，立刻生效
pwsh scripts/account-org-smoke.ps1       # 159 条（含 C114–C126 直改库 + bump 的等价证明）
pwsh scripts/all-smoke.ps1               # 十四组串联，日志 work\tmp\chain_v53_<组>.log
```

**实测**：`multi-instance-smoke` `PASS=23 FAIL=0 TOTAL=23`；`account-org-smoke` `PASS=159 FAIL=0 TOTAL=159`；
全链 **14 组 826 条**（11+23+159+71+42+31+24+30+57+93+35+40+47+163）`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 = 45）。（v5.3 当时的条数；v5.4 起 840 条、v5.5 起 853 条，见前面两节）

双实例逐条（A=38080 动作，B=38081 读取，用的都是 B 上早就拿到的那个 token）：

| 用例 | 动作 → B 上的结果 |
|---|---|
| M5 / M7 | A 给护理员加机构管理员 → B 立刻 200；A 收回 → B 立刻 40300 |
| M10 / M12 | A 把授权改到 2027 才生效 → B 立刻 40300；A 清回 → B 立刻 200 |
| M15 / M17 | A 平台换 BASIC → B 立刻 40301（权益层拦的，不是 40300）；换回 PRO → 立刻 200 |
| M20 | A 强踢 nurse2 → B 上她手里的 token 立刻 401「已被吊销」 |

**坑**

- 代际号**不要**在 `afterCommit` 里再 bump：事务内 bump 已覆盖提交前后，再补一次只是让 epoch 涨两倍。
- 直改库造数据（冒烟 / 排障）必须记得 bump 对应 scope，否则本实例会吃 10/60 秒旧缓存；现象是「明明改了却要等一会儿」。
- 双实例必须**同一个 JWT secret、同一个库**，否则 token 互不认、也谈不上共享代际号。
- 两个实例都要停掉再 `mvn package`：jar 被任一进程占用都会报 `Unable to rename …jar.original`。
- 冒烟数据会随轮次增长（本次床位已到 203 张）。`account-org-smoke` 的 A8 原来只数第一页（`size=200`），
  装不下就把期望值算小、把 B7/B11/C37/C40 误判 FAIL；已改成 `AllBeds` 分页拉全。

### 权限点请求时现算 + 用户级强踢（v5.2）

**这一版修的是一个设计错误**：权限点从 v1 起跟着 JWT 一起签出去（签发时的快照），可它本来是派生量——
`user_roles` 一行被撤、生效期被改成未来、角色权限被摘，都在变。快照一冻结，「撤权」就只剩「请你重新登录」这一条路，
而运营既没法让一个护理员重登、也没法验证他重登没有。v5.2 做三件事：

1. **请求时现算**：新建内核 `PermService`（`permsOf` 的 SQL 与 v4.2 口径逐字一致，10 秒条目缓存只兜「绕过接口直改库」），
   `JwtAuthInterceptor` 租户通道每请求按 `tenantId+userId` 重算并重建 `Principal`，`AuthService` 的登录/续期也委托它——**不会两套口径**。
   平台通道仍用 claims（平台端点不挂 `@RequiresPerm`）。
2. **写路径主动失效**：`setRoles`/`patchPeriod`/`moveRoles` 末尾 `touch`（立即清 + `afterCommit` 再清），
   `RoleService.setPermissions` 末尾、`RoleService.delete` **删行之前** `invalidateRole`。
3. **「改授权」与「踢下线」分工**：改授权＝权限变了、人还登着（即时生效、不踢人）；踢下线＝会话不该留着（离职/丢手机/外包到期），
   新增 `POST /api/v1/users/{id}/revoke-tokens`（`core.user.manage`、审计 `user.tokens.revoke`），只动 `users.token_version + 1`，
   旧 token 下一次请求 401「登录状态已失效（已被吊销），请重新登录」，**授权一条不动**。刻意不给所有授权写操作 bump 版本——那会把「降档试用」变成全员掉线。

端点与前端：

- `POST /api/v1/users/{id}/revoke-tokens` → `{userId, tenantId, tokenVersion, note, operatorId}`；`note` 原文
  `已强制该账号下线：它当前持有的 token 下一次请求就会被拒（401「登录状态已失效」），前端会自动跳回登录页。它重新登录后按最新授权拿权限点；要「少给权限但别踢人」，请改授权而不是踢下线。`
- 账号页操作列 `编辑 / 授权 / 踢下线 / 删除`（踢下线 `type="warning"`，列宽 240）；确认框标题 `踢下线`、正文
  `让账号「xxx」当前的登录立刻失效？它下一次请求会被拒（401），前端自动跳回登录页。授权不会被改动；它重新登录后按最新授权拿权限。`
  成功 toast `已踢下线：{username}（token 版本 {v}），它下一次请求回 401`。
- 三处「（重新登录后生效）」统一改成「（已即时生效：这个账号的下一次请求就按新权限算）」（落点：保存语境 / 单条改期 / 一键改绑）。

脚本：

```powershell
pwsh scripts/account-org-smoke.ps1    # 146 条：v5.1 的 128 条 + v5.2 18 条（C96–C113：同一 token 加权/撤权/改期/角色改权限/强踢/重登/收尾）
pwsh scripts/all-smoke.ps1           # 十四组串联，日志 work\tmp\chain_v52_<组>.log
```

实测：`account-org-smoke` **146 条**（`PASS=146 FAIL=0 TOTAL=146`）、`platform-smoke` **163 条**（`ALL GREEN`）；
全链 **14 组 813 条**（11+23+146+71+42+31+24+30+57+93+35+40+47+163）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过。
浏览器实测（`DEMO/admin`，591×717）：staff1 点「踢下线」→ 确认框逐字如上 → toast `已踢下线：staff1（token 版本 5），它下一次请求回 401`；
授权弹窗「保存当前语境」→ toast `已保存：示范养老机构 语境授 1 个角色（已即时生效：这个账号的下一次请求就按新权限算）`；
单条改期到 `2027-01-01 09:00` → 明细 `状态：未到生效期`、toast `已改期（只改这一条）：护理员（CARE_STAFF）· 示范养老机构 → 2027-01-01 09:00:00 起 · 长期有效，当前状态：未到生效期（已即时生效：这个账号的下一次请求就按新权限算）`；
清回两端 → `立即生效 · 长期有效 · 状态：生效中`。

坑（本轮）：

- **`LoginResult` 的字段叫 `perms`**，不是 `permissions`；取 `data.permissions` 得到空串会误判「没权限」。
- **护理员的探针用 `GET /care-tasks?page=1&size=5`**（`data.care.execute` 即可）；`/care-tasks/executors` 要 `data.care.manage`，拿它验护理员必红。
- **`PUT /users/{id}/roles` 是覆盖式**（删后插），`user_roles.id` 会变号：改完授权再按 `grantId` PATCH 的用例必须先 `GET /role-grants` 现取。
- **`PUT /roles/{id}/permissions` 的 200 响应不是权限点数组**，要回读 `GET /roles/{id}/permissions` 再比个数。
- **`api/index.ts` 统一用 `request<T>({method,url})`**，这个文件没有 `http` 绑定，写 `http.post` 会 TS2304。
- **`PermService` 是进程内缓存**：多实例下「A 实例改授权、B 实例还用旧缓存」最多滞后 10 秒；要跨实例立刻生效必须先上广播或换 Redis，这一版不声称支持多实例。

### 降档影响预演 + 授权到期台账（v5.1）

v5.0 让授权能「按行改期」，但还有两个「看不见」：平台降套餐是一刀切一批功能，运营按「保存」前不知道会掉哪几个功能、谁的授权行落在那上面；
授权会到期，却没有「提前几天知道」的入口——等护理员打不开执行页才发现某条授权上月就到期了。v5.1 补两个**只读**端点，都是「把信息摆到人面前」：

- `GET /api/v1/platform/tenants/{id}/plan-impact?planCode=BASIC`（平台通道，审计 `platform.tenant.plan-impact`）：
  与换档写库算的是**同一段逻辑**（`PlatformTenantService#planImpact`，套餐校验共用 `requirePlan`）；功能集走内核 `EntitlementService#featuresWithPlan`
  （假设换档 + 叠加现有 overrides，**不读不写缓存**）；`direction` 四档 `DOWNGRADE / UPGRADE / MIXED / SAME`；
  `affectedGrants` 是持有「会失效功能」权限点的 `user_roles` 行（一行持多个权限点就会出现同一 `grantId` 多行，这是对的），
  每行带账号、角色、语境、生效期与此刻 `state`；`note` 写死「一条授权行都不会被改动」「本接口只读」。
- `GET /api/v1/users/role-grants/expiring?days=7`（`core.user.manage`，审计 `user.role.grant.expiring`）：
  `days` 夹到 0–365（参数错不打红页面），窗口 `effective_to <= now + days`，即将到期的排前面、已过期的排后面，`limit 200` 且满 200 标 `truncated`；
  每行 `daysLeft`（负数＝已过几天，0＝今天到期）；`total = expiredCount + expiringCount + futureCount` 恒等。

两个端点共同的取舍：**降档只提示、不自动改人的授权期；到期不做定时写库「清扫」**。授权与功能是两层——换档改的是「功能可用性」，
授权行的期/来源/语境一条都不该动（自动清会把「降档试用三个月」变成「全员授权被抹」）；而「到期」是派生量，加个定时改写状态的列只会多一个
与时间赛跑的不一致来源。动手仍走 v5.0 的单行改期或整语境覆盖。

前端：平台「套餐与权益」在「保存」后加「先看影响（只读）」（独立 loading），点出来是影响面板（标题「换档影响预览：当前档 → 目标档」、方向标签、
摘要「会失效 N 个功能、新增 M 个；受影响授权行 K 条，涉及 U 个账号、R 个角色（此刻状态：生效中 a / 未开始 b / 已过期 c）。」、
「会失效的功能」逐项、「受影响的授权行（一条都不会被改动）」表格、`note` 原文、「关闭预览」）；真降档保存成功时 toast 追加
`换档影响：N 个功能失效、K 条授权行受影响（授权行一条未改动，只是功能不再可用）`。账号页工具栏上方提示条
`授权到期提醒：有 X 条已过期、Y 条 7 天内到期。已过期的授权此刻不授权限、也不给数据范围，但行还挂在账号上。`+「看清单」→ 台账对话框
（标题「授权的到期台账（N 条）」、`note` 原文、台账时刻/提前量（含窗口右界）/三档计数、表格 账号/角色/语境/到期时间/状态+还剩几天、
每行「去处理」跳到该账号的角色授权弹窗、「刷新」「关闭」）。

```powershell
pwsh scripts/platform-smoke.ps1       # 163 条：v5.0 的 146 条 + v5.1 17 条（预演与换档响应）
pwsh scripts/account-org-smoke.ps1    # 128 条：v5.0 的 117 条 + v5.1 11 条（到期台账）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v52_<组>.log
```

实测：`platform-smoke` **163 条**（`平台平面冒烟：163 条，FAIL 0 条` / `ALL GREEN`）、`account-org-smoke` **128 条**（`PASS=128 FAIL=0 TOTAL=128`）；
全链 **14 组 795 条**（11+23+128+71+42+31+24+30+57+93+35+40+47+163）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。
接口直测（真实数据）：租户 1 `plan-impact?planCode=BASIC` → `direction=DOWNGRADE`、4 个 lost 功能（`core.role.manage` 1 行 1 人、
`core.user.manage` 1 行、`data.care.execute` 3 行 3 人、`data.care.manage` 1 行）、`affectedGrantCount=6 / affectedUserCount=4 / affectedRoleCount=3`。
浏览器实测（平台 `platform` + 租户 `DEMO/admin`，591×717）：
同档预演 → 标题 `换档影响预览：专业版（PRO）→ 专业版（PRO）`、标签 `同档（功能集不变）`、摘要 `会失效 0 个功能、新增 0 个；受影响授权行 0 条，涉及 0 个账号、 0 个角色（此刻状态：生效中 0 / 未开始 0 / 已过期 0）。`；
切 BASIC 再点 → 标签 `降档`、摘要 `会失效 4 个功能、新增 0 个；受影响授权行 6 条，涉及 4 个账号、 3 个角色（此刻状态：生效中 6 / 未开始 0 / 已过期 0）。`、
功能列表四条（角色与权限 1/1/ORG_ADMIN、用户管理 1/1/ORG_ADMIN、照护执行 3/3/CARE_STAFF、FLOAT_NURSE、照护计划 1/1/ORG_ADMIN）、
表格 6 行（admin ×3、staff1、nurse2、staff2；nurse2 那行 `立即生效 · 至 2027-01-01 04:15:18 止`）；点「保存」→ toast
`已更新：套餐 PRO → BASIC；换档影响：4 个功能失效、6 条授权行受影响（授权行一条未改动，只是功能不再可用）（下一个请求立即生效）`；
改回 PRO 保存 → `已更新：套餐 BASIC → PRO（下一个请求立即生效）`。账号页（先把 `user_roles#145` 直改库设 5 天后到期）→
提示条 `授权到期提醒：有 1 条 7 天内到期。已过期的授权此刻不授权限、也不给数据范围，但行还挂在账号上。`+「看清单」→ 对话框
`授权的到期台账（1 条）`、`台账时刻 2026-12-27 04:15:50`、`提前量 7 天（窗口到 2027-01-03 04:15:50）`、`已过期 / 即将到期 / 未开始 = 0 / 1 / 0`、
一行 `nurse2（机动护理员）/ 机动护理员（跨院区）FLOAT_NURSE / 示范养老机构 / 2027-01-01 04:15:18 / 生效中 / 还剩 4 天 / 去处理`；
点「去处理」→ 台账关闭、直接打开 nurse2 的角色授权弹窗（明细 `生效期：立即生效 · 至 2027-01-01 04:15:18 止 · 状态：生效中`，结束期框预填该值）。
测完把 `effective_to` 清回 NULL（复查租户 1 带生效期的行 = 0）。

### 单条授权改期 + `grant_source` 回填（v5.0）

v4.3 让生效期能填，但填的方式是**整批**：`PUT /users/{id}/roles` 的两个期字段会把该语境**全部**授权行一起替换。
「给这个账号的这条授权单独延到年底」只能靠拆语境，一次改期变成一次重新授权。v5.0 把改期做成**按行**的动作，
顺手把「这一行是平台开通时自动建的、还是人手工加的」按可证判据回填一次。

| 项 | 口径 |
|---|---|
| 按行定位 | `PATCH /api/v1/users/{id}/role-grants/{grantId}`，`grantId` 就是 `user_roles.id`；只改这一行，同语境其它行不动。权限 `core.user.manage`，审计 `user.role.grant.period`（`resourceType=user_role`，对象 id 落 user id）。改期不改变「在哪个组织担任什么角色」，所以**不重跑** v4.0 那四道校验，只要求语境是活组织时过 `campusResolver.allowsOrg`（403，`该语境不在你的数据范围，不能改它的授权生效期：名字（#id）`）；孤儿语境放行（与 v4.4「清空/搬走对死语境开豁免」同口径，改期只能让一行更早失效或更晚开始，不构成扩权） |
| 三态语义 | `null/缺省`＝这次不动该端；`""`＝把该端清成 NULL（该端不限）；有值＝按值写。初版把缺省与空串都当「不限」，冒烟立刻给出两个真实反例：「只给开始、结束留空」顺手清掉库里原有的结束；「开始 2027-01 + 现存结束 2026-12」被 400 拦住而用户只想改开始。区间校验与写库都用**合并后**的两端（左闭右开、开始必须早于结束），拿不出合法区间 → 400；格式非法 → 400 且话术带可接受格式 |
| 探测面 | `grantId` 不属于该账号 → 404 `授权行不存在：{id}`，与「真不存在」同一句话术：既不泄漏「这个人有哪些 grantId」，也不给探测面 |
| 回填 | `V8__l1d_grant_source_backfill.sql` 只有一条 UPDATE：`MANUAL` + `org_id=0` + `roles.code='ORG_ADMIN'` + 该行 user 是本租户**最早**用户（`min(id)`，不按 `created_at`——测试脚本改过它）+ `abs(TIMESTAMPDIFF(SECOND, u.created_at, ur.created_at)) <= 2` 五项同时成立才改 `PROVISION`。seed 手工授的、运营 PUT 出来的、CARE_STAFF/CAMPUS_ADMIN/FLOAT_NURSE 一律保持 `MANUAL`（不可证就不猜）；幂等靠 `= 'MANUAL'` 天然成立（第二遍 0 行变更）。**不能加**「该租户没有 PROVISION 行」这条判据：UPDATE 子查询引用 `user_roles` 自身 → MySQL 1093 |
| 前端 | 授权明细每行行尾「改期」链接 → 二级对话框（`append-to-body`、460px）：标题「改这一条授权的生效期」，说明「只改这一行：角色（CODE）· 语境。同一个语境的其它授权行不受影响。生效期左侧含、右侧不含；两端都留空＝立即生效且长期有效。」，两个文本框预填库里现值，按钮「保存这一条」/「取消」；成功 toast「已改期（只改这一条）：{roleName}（{roleCode}）· {语境} → {期描述}，当前状态：{state}（重新登录后生效）」 |

```powershell
pwsh scripts/account-org-smoke.ps1    # 117 条：既有 99 条 + C68–C84（单条改期 14 + 回填 4，含一条「只给结束」的合并反例）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v50_<组>.log
```

实测：`account-org-smoke` **117 条**全 PASS（`PASS=117 FAIL=0 TOTAL=117`）；全链 **14 组 767 条**（11+23+117+71+42+31+24+30+57+93+35+40+47+146）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。V8 在 `kangyang` 库连跑两遍 0 行变更（该库没有可真接回填的行，命中路径由冒烟造的两个临时租户验证：同秒+最早+ORG_ADMIN 变 `PROVISION`，另三种反例不动）。浏览器实测（`DEMO/admin`，591×717，`staff1`）：明细行尾「改期」→ 对话框预填空期 → 填 `2027-01-01 09:00` →「保存这一条」→ 明细变 `生效期：2027-01-01 09:00:00 起 · 长期有效 · 状态：未到生效期`，页面出现「有 1 条授权不在生效期（已过期或未开始）……但授权行仍在」，toast `已改期（只改这一条）：护理员（CARE_STAFF）· 示范养老机构 → 2027-01-01 09:00:00 起 · 长期有效，当前状态：未到生效期（重新登录后生效）`；逐字清空开始框再保存 → 明细回 `立即生效 · 长期有效 · 状态：生效中`，toast `… → 立即生效 · 长期有效，当前状态：生效中（重新登录后生效）`。

踩坑（值得记）：① 前端 `normTime(...) || undefined` 会把「清空」变成「不动」——三态语义在前端必须**原样传字符串**，`undefined` 只能表达「纯 API 调用方不动这一端」；不改这一条，用户永远清不掉生效期（本次实测第二次保存就卡在这里）；② 浏览器里清空 Element Plus 输入框不能用 `Control+A` + `Delete`（没选中），要 `End` + 循环 `Backspace`；③ 冒烟把 `staff1` 的授权改成 `FUTURE` 后，依赖护理员执行权限的 6 组会整批变红（本轮全链首跑就是这样），实测/冒烟收尾都要清回 `ACTIVE`；④ 「只给一端」的合并用例要单独写一条（C71b）——三态语义最容易在「未传的那一端」上退化。

未做：降套餐与单条改期的联动（降档不该顺手改人的授权期）、到期转 `EXPIRED` 的定时清扫、改期后 token 立即失效（现为「重新登录后生效」）、按 `grant_source` 做运营筛选。

### 档案批量导出 + 批量置回公共池（v4.9）

v4.8 让审计台能带走，但真正每天在动的东西还留在屏幕里：档案要报给民政、要按院区对账，只能「翻到哪页抄哪页」；
「人退院了、档案该回公共池」也要一条一条点编辑改归属。v4.9 给档案组补两条批量入口。

| 项 | 口径 |
|---|---|
| 一份筛选条件 | `list` 原来在方法体里现拼 `LambdaQueryWrapper`；导出若另拼一遍必然出现「页面 177 条、导出 120 条」。抽成 `elderCond(keyword, status)`（含 keyword 的 or-like、status 的 eq 与 `applyScopeGuard`），列表与导出各调一次；导出再叠 `orderByDesc(id)` + `last("limit 2000")`。**count 与行要分开构造两个对象**——加过 `limit` 的 wrapper 不能再拿来 count |
| 导出端点 | `GET /api/v1/elders/export?keyword&status`，权限 `data.elder.manage`（刻意比列表的 `anyOf data.elder.manage\|data.care.execute` 严：列表是逐页翻，导出是一次性把整表拿走，护理员执行侧不该有这个口子），`@Audit(action="elder.export")`，`text/csv;charset=UTF-8` + `Content-Disposition: attachment; filename="elders-<tenantId>-<status\|all>-<yyyyMMddHHmm>.csv"` + `X-Report-Rows`（行数由 service 的 `CsvSheet(text, rows)` 一并返回） |
| 文件结构 | 12 列表头 `ID,院内编号,姓名,性别,出生日期,年龄,状态,护理等级,归属院区,当前床位ID,入住时间,建档时间`；性别/状态翻中文，归属空值写「公共池」；**身份证与手机号完全不出现**（只做页面掩码，不随导出扩散）；4 条 `#` 尾注：筛选条件 / `匹配共 N 条，按 id 倒序导出 M 条`（截断时追加「已截断：单次上限 2000 条，请收窄条件后分批导出」）/ 状态三档与「公共池」口径 / 敏感字段说明 |
| 批量置公共池 | `POST /api/v1/elders/bulk-public-pool`，body `{ids:[...]}`，权限 `data.elder.manage`，`@Audit(action="elder.bulk.public-pool")`，`@Transactional`。顺序：空 / 含空值 / 超 200 → 400；逐条 `requireElder` 不存在 → 404；逐条 `ensureInScope`；逐条在住（`current_bed_id` 非空）→ 400 `档案 #id（姓名）` + 与单条 PATCH **同一句** `MSG_STAY_LOCKED`；**先全量校验、通过后才写** `clearToPool(id)`（`org_id = null` 的唯一写口，单条 0 分支与批量共用）；已是公共池计入 `skipped`。响应 `BulkPoolResult(requested, cleared, skipped)` |
| 前端 | 档案页工具栏顺序：`姓名或院内编号` 输入 → 状态下拉 → 「查询」→ 「建档」→ 「导出 CSV」→ 「置回公共池（N 条）」（没选则 disabled、计数 `（0 条）`）；表格首列多选框（`type="selection"` + `@selection-change`）；确认框标题「批量置回公共池」、正文「把选中的 N 条档案置回公共池？（前三条姓名…）置回后档案不归属任何院区；在住档案的归属随床位走，后端会整批退回。」；成功 toast「已把 N 条档案置回公共池（其中 M 条本来就在公共池）」；整批退回时**原样显示后端话术**，前端不二次包装 |

```powershell
pwsh scripts/l1a-smoke.ps1            # 71 条：v2.3–v3.8 的 51 条 + v4.9 的 20 条（导出 10：200+text/csv / BOM / 12 列表头逐字 / X-Report-Rows 与数据行自洽 / 导出行数与列表 total 对账 / 表头与数据行不含身份证手机号 / 文件名形状 / 4 条尾注 / status 过滤后 0 行 / 无 manage 导出 403；批量 9：空 ids 400 / 不存在 id 404 / 超 200 条 400 / 护理员 403 / 含在住档案整批 400 且库未动 / cleared=1 / 置回后 orgId 为空 / 重复提交 skipped=1 + 造在住样本；收尾 1：退院 + 删档）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测：`l1a-smoke` **71 条**全 PASS（末行「全部通过（71 条）。」）；全链 **14 组 749 条**（11+23+99+71+42+31+24+30+57+93+35+40+47+146）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。浏览器实测（`DEMO/admin`，591×717，页面「共 177 条」）：工具栏出现「导出 CSV」与置灰的「置回公共池（0 条）」；点导出 toast `导出已开始，文件在浏览器下载目录`，下载目录真落盘 `elders-1-all-202612270330.csv`（18,382 字节）；勾选两条 → 按钮变「置回公共池（2 条）」→ 确认框 → 提交，页面显示后端整批退回话术 `档案 #353（范围乙）该档案在住，归属随床位走：请先转床或退院再改归属`；改选两条本来就在公共池的档案，toast `已把 0 条档案置回公共池（其中 2 条本来就在公共池）`。

踩坑（值得记）：① 「导出不含身份证/手机号」断言不能用**整份文件** `Contains('身份证')`——尾注里那句说明本身就含这四个字，必须先把 `#` 开头的行剔掉再判（首跑就红在这一条）；② 文件名断言别把租户 id 写死（写死等于把「DEMO 恰好是租户 1」变成隐式前提）；③ 批量「在住」判定用 `current_bed_id != null`（与单条 PATCH 完全一致），不是 `status == 'IN_CARE'`——库里存在「在住但无床位」的样本，按状态判会误退；④ 冒烟造「在住档案」要挑 `IDLE` 的床，收尾「退院 → 删档 → 床位回 IDLE」走完。

未做：批量把档案改归属到某个具体院区（只做了「回公共池」这一侧）、导出分页续传（>2000 条只能收窄条件分批导）、档案导出按院区拆多表、档案导入（Excel 回灌）。

### 平台审计导出 CSV（v4.8）

v4.7 让审计台「看得见」，但它只能**看**——运营要写整改单、要给合规留证、要在 Excel 里按机构汇总，都只能对着屏幕抄。v4.8 把它变成可下载的文件。

| 项 | 口径 |
|---|---|
| 一份筛选条件 | `auditLogs` 原先把 where 在方法体里现拼；导出若另拼一遍，两边条件迟早漂移（「页面 96 条、导出 120 条」这种账最难查）。抽出 `private record Cond(String where, List<Object> args)` + `auditCond(action, result, from, to, targetDead)`，列表与导出共用；`targetDead` 仍是 v4.7 的 `DEAD_TARGET_COND`，没有第二份 |
| 导出端点 | `GET /api/v1/platform/audit-logs/export?action&result&from&to&targetDead`，`text/csv;charset=UTF-8` + `Content-Disposition: attachment; filename="platform-audit-<from|start>-<to|now>[-dead].csv"` + `X-Report-Rows` |
| 导出也写审计 | `@Audit(action="platform.audit.export", module="platform", resourceType="audit_log")`——把审计台数据导走这件事本身要被追溯，否则「谁把审计数据搬走了」查不到 |
| 上限与截断 | `EXPORT_MAX=2000`：先 count 出 total，再 `order by id desc limit ?`；超了截断并在尾注写「（已截断：单次最多 2000 条，请把日期区间缩窄后分批导出）」；暂不做分页续传 |
| 文件结构 | 12 列表头 `ID,时间,动作,结果,操作人,对象机构ID,对象机构编码,对象机构名称,对象状态,IP,链路号,模块`；`csvCell` 对逗号/双引号/换行加引号并把内部引号翻倍（机构名里一个逗号就能把整行列错位）；4 条 `#` 尾注（筛选条件 / 匹配总数与实导条数 / 对象状态五档 / v4.7 前旧记录无对象 id 的缺口） |
| 前端 | 审计页工具栏「导出 CSV」（独立 loading）；toast `已按当前筛选导出 CSV，最多 2000 条，文件末尾写明了筛选条件与是否截断`，勾了死语框时插 `（只含对象已失效的记录）` |

```powershell
pwsh scripts/platform-smoke.ps1       # 146 条：v3.3–v4.7 的 129 条 + v4.8 的 17 条（csv 头 / BOM / 12 列表头逐字 / 行数 ≤2000 且与 X-Report-Rows 自洽 / 截断提示与行数互证 / 空区间只剩表头+4 尾注 / 空区间文件名 / 与列表 total 对账 / 按 id 倒序 / targetDead 状态列 / 导出写审计 / 租户 token 403 / 无 token 401 / 非法日期 400）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测：`platform-smoke` **146 条**全 PASS（末行「平台平面冒烟：146 条，FAIL 0 条」/ `ALL GREEN`）；全链 **14 组 729 条**（11+23+99+51+42+31+24+30+57+93+35+40+47+146）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。浏览器实测（`platform` 平台登录，591×717，`?t=` 绕旧 dist）：点「导出 CSV」→ toast `已按当前筛选导出 CSV，最多 2000 条，文件末尾写明了筛选条件与是否截断`；勾「只看对象已失效」再点 → toast 变 `已按当前筛选导出 CSV（只含对象已失效的记录），最多 2000 条，文件末尾写明了筛选条件与是否截断`、页面 `共 120 条（只算对象已失效的）`；取消勾选后列表首行 `… platform.audit.export | 成功 | 平台运营 | audit_log | … | platform`、`共 2279 条`——导出留痕生效。

踩坑（值得记）：① 冒烟里 `Invoke-WebRequest` 对 `text/csv` 的 `Content` 是**字符串**不是 `byte[]`，对它调 `UTF8.GetString` 会报 MethodException（BOM 已在首字符 U+FEFF，`Substring(1)` 即可）；② 「导出行数与列表 total 对账」必须现查现算，**不许写死数字**（库里审计行每次跑都在长）；③ 平台 token 失效时审计页会「假 0」（共 0 条 / 暂时取不到汇总），点「查询」或重新登录即恢复——`ky_platform_token` 与租户 `ky_token` 分仓。

未做：审计日志保留期清理、导出分页续传（>2000 条只能按日期区间切）、审计行 `resource_id` 的历史回填、租户平面里的「我这条记录指向谁」视图。

### 平台审计死语境视图（v4.7）

v4.4 起平台审计台只能按「动作 / 结果 / 日期」筛，而运营真正要回答的是另一类问题——「这条记录指向的机构现在还活着吗」：机构停用、过期、删除后，审计行仍钉在旧 `tenant_id` 上，翻十页也看不出哪条已经成了死语境。v4.7 把「审计行指向谁」和「那个谁现在怎么样」连起来。

| 项 | 口径 |
|---|---|
| 对象 id | `@Audit` 加 `resourceIdArg()`（默认 -1），`AuditAspect` 按**参数位置**取实参（只认 `Number`，否则 null），insert 多写 `resource_id`（列本来就在表里）；7 个带 `{id}` 的平台接口标 `resourceIdArg = 0`，`create`/`list`/`plans`/`features`/`audit.list`/`sweep` 不加（没有单一对象） |
| 死语境判定 | `DEAD_TARGET_COND`：`resource_type='tenant' and resource_id is not null and (指向 deleted_at 非空或 status<>1 的租户 or 指向已不存在的租户)`；**不把「`expire_at` 已过但 status 仍 1」算失效**——时间流逝会让集合每天变，等到期清扫落 status=2 自然进集合 |
| 状态五档 | `DELETED`（`deleted_at` 非空）/ `DISABLED`（status 0）/ `EXPIRED`（status 2）/ `NORMAL`（status 1）/ `MISSING`（租户行不存在）；判的是**当前**状态，机构恢复后它的历史记录就回 `NORMAL` |
| 列表筛选 | `GET /platform/audit-logs?...&targetDead=true` 只留失效对象的行；v4.7 之前的旧记录 `resource_id` 为空，一律不进（设计决定，不是漏） |
| 汇总 | `GET /platform/audit-logs/dead-summary?limit=30`（1–200）→ `{deadRows, deadTargetCount, targetsTruncated, limit, targets[], scannedAt}`；`targets[]` 每家 `{tenantId, code, name, state, auditCount, lastAuditAt}`，一次 `in` 查询批量取状态（禁 N+1）；**不写审计** |
| 顺手修的 500 | `GET /api/v1/audit-logs` 原返 500：真因是**该路径不存在**，Spring 抛 `NoResourceFoundException` 被兜底 handler 变成 `50000/500`；现在单独 handler 返 404 + `40400`「接口不存在：{resourcePath}」，并给 `ErrorResponseException` 按状态映射 400/401/403/404/405 |
| 前端 | 审计页勾选框「只看对象已失效的机构（已停用 / 已过期 / 已删除 / 已不存在）」+ 汇总行「死语境：N 条记录指向已失效机构——#999999（记录指向的机构已不存在）、…」；「资源」列改「对象」列（`租户 #2 第二机构` + 状态中文，失效红字、旧记录 `—（旧记录未带对象）`）；分页「共 N 条（只算对象已失效的）」 |

```powershell
pwsh scripts/platform-smoke.ps1       # 129 条：v3.3–v4.4 的 113 条 + v4.7 的 16 条（对象 id 落库、状态五档、targetDead 过滤、汇总读数、租户 token 403 / 无 token 401、/api/v1/audit-logs → 404+40400、恢复 T2 后不再算死语境）
pwsh scripts/report-trend-smoke.ps1   # 93 条（v4.7 只改「期末在住链」断言语义，见下）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测：`platform-smoke` **129 条**全 PASS（末行「平台平面冒烟：129 条，FAIL 0 条」/ `ALL GREEN`）；全链 **14 组 712 条**（11+23+99+51+42+31+24+30+57+93+35+40+47+129）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。浏览器实测（`platform` 平台登录，591×717，`?t=` 绕旧 dist）：勾选框与汇总行出现；点「查询」→ 汇总「死语境：96 条记录指向已失效机构——#999999（记录指向的机构已不存在）、#116（…）、#115（…）」，列表 20 行、`对象` 列出现 `租户 #2 第二机构 （正常）`、`—（旧记录未带对象）`、`租户 #999999 （无名称） （记录指向的机构已不存在）`，底部 `共 2187 条`；勾选后只剩失效对象行（`租户 #116 （无名称） （记录指向的机构已不存在）` 等），底部 `共 96 条（只算对象已失效的）`。

踩坑（值得记）：① `NoResourceFoundException` **不是** `ErrorResponseException` 的子类——只接父类 handler 实测仍 500，必须单独接一个；② 审计对象 id 用**参数位置**而不是参数名（本项目没开 `-parameters`），签名改了会编译失败正好当提醒；③ `dead-summary` 不写审计，否则翻页噪音会挤掉真正要追溯的动作；④ v4.6 那条「期末在住链」断言把「快照值 = 流水值」写成了恒等式，数据一变（历史 BACKFILL 过时）就红——改成维护 `flowEnd = prevEnd + netChange`、只有 `residentSource = DERIVED` 的桶才断言等于 `flowEnd`，快照桶只校验 `netChange = admission − discharge`；⑤ 冒烟造数用 `cmd /c docker exec -i … mysql …` 传 stdin，库名沿用脚本已有的 `$Db`；⑥ 首次进审计页若浏览器里只有租户 token（`ky_token`）、没有 `ky_platform_token`，请求会被 403 打回、页面显示「共 0 条 / 暂时取不到汇总」，平台登录后点「查询」即恢复——平台/租户口令分仓，不是页面 bug。

未做（本节时点）：审计导出 CSV（已由 v4.8 补齐，见上节）、审计行 `resource_id` 的历史回填（v4.7 之前的行无从可靠回填）、租户平面里的「我这条记录指向谁」视图。

### 在住按日快照留档（v4.6）

v3.9 起「期末在住」一直只能是流水反推（累计入住 − 累计退院），页面口径里自己就写着「历史那一刻的真实床位数没有留档」，`residentDrift` 是拿当前快照给它对账。v4.6 把这笔账补上：建按日快照表、每天记一次、能回填历史，趋势每桶按「有没有留档」决定取值，并把来源写在格子里。

| 项 | 口径 |
|---|---|
| 表 | `V7__l1e_occupancy_snapshot.sql` 建 `occupancy_snapshots`（表数 43→44）：`tenant_id` / `campus_id`（与报表 `campus_id` 同口径）/ `snapshot_date` / `resident_count` / `bed_total` / `bed_idle` / `bed_occupied` / `bed_maintenance` / `source` / `created_at` / `updated_at`；唯一键 `uniq_occupancy_snapshot(tenant_id,campus_id,snapshot_date)`、索引 `idx_occupancy_date(tenant_id,snapshot_date)`；`CREATE TABLE IF NOT EXISTS` 幂等 |
| 记今天 | `POST /reports/occupancy-snapshot`：按调用者数据范围逐院区写 `source=SNAPSHOT`，重复调用原地更新（幂等）；`OccupancySnapshotJob` 每天 23:55 自动跑同一方法（`kangyang.report.occupancy-cron` 可改、`kangyang.report.occupancy-enabled:false` 可关） |
| 回历史 | `POST /reports/occupancy-snapshot/backfill?from=&to=`：用入住/退院流水逐日逐院区写 `source=BACKFILL`；`to` 必须早于今天（400 原文「回填只能补今天之前的日期（今天及以后留给实测）」）、区间 ≤120 天；`bed_*` 一律 0——床位状态没有历史，填数就是编数 |
| 保护 | upsert 逐列 `if(source='SNAPSHOT' and values(source)<>'SNAPSHOT', 旧值, 新值)`：回填撞上实测行**整行不动**（冒烟造一行 `999|SNAPSHOT` 再回填，断言仍是 `999|SNAPSHOT`） |
| 读 | 每桶「期末在住」优先取桶末日快照，判据是「该范围**每个**节点当天都有行」（`hits == snapNodes.size()`）；每桶带 `residentSource` 四档 `SNAPSHOT` / `BACKFILL` / `MIXED` / `DERIVED`；`totals` 加 `residentSource` + `snapshotBuckets`（区间内有留档行的桶数，含回填） |
| 合计口径 | `campusTrend` 先算 nodes 再算合计，合计的快照覆盖用**全部范围内节点**判定，12 条序列截断不影响合计 |
| CSV | 仍 14 列（不破坏 v4.5 断言），尾注补一句「在住列不带来源后缀，来源见页面「在住来源」或 residentSource」 |
| 前端 | 趋势工具栏「记录今日在住」「回填区间在住」；主表与各院区小表加「在住来源」列（实测/回填/混合/反推，中文写在格子里）；合计卡改「期末在住（趋势 / 当前快照）」+「末桶来源 X（区间内 N / M 个桶用了快照行）」；并列卡摘要同口径；底部「趋势口径」整段重写 |

```powershell
pwsh scripts/report-trend-smoke.ps1   # 93 条：v3.9/v4.5 的 64 条 + v4.6 的 29 条（表与唯一键、清空后 DERIVED、记录幂等、回填只在历史、to=今天 400、130 天 400、staff1 403、campus2 只记本院区、部分覆盖不冒充、BACKFILL 不覆盖 SNAPSHOT、收尾清回 0）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测：`report-trend-smoke` **93 条**全 PASS（`PASS=93 FAIL=0`），全链 **14 组 696 条**（11+23+99+51+42+31+24+30+57+93+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 44/44）。浏览器实测（admin `/reports`，417×717，`?t=` 绕旧 dist）：点 `记录今日在住` → toast `已记录 2026-12-27 的在住快照：2 个院区、2 行（来源：当日实测）`，合计卡 `59 / 59`、副文案 `末桶来源： 实测（区间内 6 / 7 个桶用了快照行）`，主表 12-21..12-25 来源列 `回填`、12-26 `反推`、12-27 `实测`；终点留在今天再点 `回填区间在住` → toast `回填只能补今天之前的日期（今天及以后留给实测）：to 必须早于 2026-12-27`；把终点改成 12-26 再点 → toast `已回填 2026-12-21 至 2026-12-26：6 天 × 2 个院区 = 12 行（流水反推，标为「回填」）`，合计卡 `37 / 59`、`差额 +22`、`末桶来源： 回填（区间内 6 / 6 个桶用了快照行）`，主表 12-26 行来源变 `回填`，一院区摘要 `期初 0 人 → 期末 19 人（当前快照 30，差 +11；末桶来源 回填，6 / 6 个桶用了快照行）`。

踩坑（值得记）：① 覆盖判据必须按「该范围每个节点当天都有行」判——只按「有没有一行」判，会把「只有二院区记了」当成全量实测，冒烟专造这个场景断言退回 `DERIVED`；② upsert 保护用 `values(source)` 逐列，别写成「先 select 再 if 再 update」，并发下会丢行；③ `information_schema.statistics` 里唯一键是**一行一列**，三列唯一键要数 3 不是 2；④ 冒烟自己删 today/yesterday 行才能重跑，开头清、结尾清，否则第二次跑「清空后 DERIVED」必挂。

未做：趋势的图表画布（现在还是表格 + 多序列，画线交给 Excel）、总览导出的「按院区多表」、按日快照的保留策略（现在永久留行，将来按年归档）。

### 趋势按院区并列 + 趋势 CSV 导出（v4.5）

v3.9 的趋势只能二选一：「合计」或「钉一个院区」；导出也只到总览。机构有两个院区、一个在涨一个在跌时，运营得开两次页面手抄。v4.5 把这份聚合拆成「合计 + 每院区一条序列」，并补上趋势导出。

| 项 | 口径 |
|---|---|
| 序列来源 | `GET /reports/campus-trend` 新增 `campuses[]`：未钉 `orgId` 时按数据范围内每个 `ORG`/`CAMPUS` 节点各算一条（与总览 `orgs` 行同一口径）；钉了就只有一条，与合计等价 |
| 同一份算法 | v3.9 的一整段聚合抽成 `aggregateTrend(tenantId, campusCond, from, to, step, starts)`，合计与各院区都调它——所以 `Σ各院区 taskTotal + taskUnassigned = totals.taskTotal`、`Σ各院区 residentEnd = totals.residentEnd` 必然成立（冒烟逐桶核对） |
| 公共池 | 公共池任务（`org_id` 为空/0）不进任何院区；series 的 `totals` **没有** `taskUnassigned` 字段，只在合计层报 |
| 条数上限 | `MAX_TREND_SERIES = 12`；超过只给前 12 条，置 `range.seriesTruncated = true`，并在 `range.scope` 里写明 |
| CSV | `GET /reports/campus-trend/export`：竖表，一行 = 一个桶 × 一个范围（合计行在前、之后每院区一组），14 列；UTF-8 带 BOM；文件名 `campus-trend-{tenantId}-{from}-{to}-{group}[-org{id}].csv`；`X-Report-Rows`；末尾两条 `#` 注释（口径 + 公共池） |
| 前端 | 趋势工具栏「导出趋势 CSV」（独立 loading）；主表之后新增「按院区并列：N 条曲线…」块：每院区一张卡（`院区：名字` + 类型标签 + `#id` + 摘要行 `期初 → 期末（快照，差）+ 任务/完成率 + 入住/退院` + 5 列小表）；单院区/钉院区不显示，避免复读 |

```powershell
pwsh scripts/report-trend-smoke.ps1   # 64 条：v3.9 的 42 条 + v4.5 的 22 条（守恒 / 逐桶 / 同数 / 导出入参 / 错误码）
pwsh scripts/all-smoke.ps1            # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测：`report-trend-smoke` **64 条**全 PASS（`PASS=64 FAIL=0`），全链 **14 组 667 条**（11+23+99+51+42+31+24+30+57+64+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过。浏览器实测（admin `/reports`，417×717）：工具栏出现 `导出趋势 CSV`；全部院区视图出现标题 `按院区并列：2 条曲线（每个院区一条，与上面合计用同一段 SQL、同一套入桶规则）`，一院区摘要 `期初 0 人 → 期末 29 人（当前快照 29，差 0）；区间新开任务 229 条、完成率 56.8%；入住 63 / 退院 34`，二院区 `期初 0 人 → 期末 28 人（当前快照 28，差 0）；区间新开任务 62 条、完成率 0%；入住 41 / 退院 13`，合计 `291 / 44.7%`、`104 / 47`、`57 / 57`（229+62=291、29+28=57）；点导出 → toast `已导出趋势 CSV（一行 = 一个桶 × 一个院区，可直接用 Excel 打开或按院区分组画线）`；切到二院区 → 并列块消失、合计变 `62 / 0%`、期末 `28 / 28`。

踩坑（值得记）：**in-app browser 会先给你旧 dist**。`reload` 不够（index.html 命中缓存），要 `goto('http://127.0.0.1:4173/reports?t=' + Date.now())` 才拿到新 bundle；另外窄视口（417px）下 `el-select` 的下拉选项会 offscreen，`click` 报 `actor_kElementOffscreen`，用键盘 `ArrowDown`/`ArrowUp` + `Enter` 选更稳。

未做（v4.5 时）：~~真正的历史床位快照留档~~（v4.6 已结案，见下一节）、趋势的图表画布（现在是表格 + 多序列，画线交给 Excel）、总览导出的「按院区多表」。

### 语境目录按范围过滤 + 死语境可清可搬（v4.4）

v4.0 刻意让 `org-candidates` **不做范围过滤**（写入 403 兜底），机构一多就成了「运营在别人院区里选语境」；而组织被删/停用后，账号上的 `user_roles` 行**永久钉住**——清空被四道校验拦（组织不存在 400）、搬移被「源语境必须存在」拦，连范围校验都过不去（`campusOfOrg` 对已删组织返回 null）。v4.4 两件一起收掉。

| 项 | 口径 |
|---|---|
| 目录过滤 | `GET /users/org-candidates` → `AccountService.orgCandidates(Long userId)`：先取 `RoleService.orgCandidates(tenantId)`（那份 SQL 不动，角色「数据范围」对话框要全院节点），再逐项 `campusResolver.allowsOrg` 过滤 |
| 孤儿并入 | 传 `?userId=N` 时把该账号已绑、但不在活目录里的语境并进来：`{state, bound:true, orphan:true, path:null}`；在活目录里的把 `bound` 置 true |
| 状态 | `orgState(deletedAt, status, name)` → `DELETED` / `STOPPED` / `MISSING` / `ACTIVE`；`role-grants` 与 `orgBindings` 也带 `orgState`（org 0 → `GLOBAL`），join 不再排除已删组织 |
| 清空豁免 | `roleIds` 空且 `orgId>0` → `requireClearableOrg`：必须确实有行（`count(*)=0` → 400「该语境下没有任何授权行，无需清空」）；组织行不存在或 `deleted_at` 非空 → 放行；否则仍过 `allowsOrg`（403） |
| 搬移豁免 | `move` 的源 → `requireMovableSource`（取代 `requireExistingOrg`）：`from=0` → 400、组织行不存在或已删 → 放行、否则过 `allowsOrg`（403） |
| 豁免边界 | **只覆盖清理**：往已删/停用语境**加角色**仍 400「组织不存在或已删除」 |
| 前端 | 绑定列/明细行带 `（已删除）/（已停用）`；明细块下方黄色提示 `有 N 个语境已被删除或停用…`；语境下拉带后缀（死语境才选得中）；改绑**目标只列活组织**（`activeCandidates()`） |

```powershell
pwsh scripts/account-org-smoke.ps1   # 99 条：既有 86 条 + C55–C67（范围过滤、孤儿目录、已删/停用语境清空与搬移、收尾）
pwsh scripts/all-smoke.ps1           # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测（v4.4 当时）：`account-org-smoke` **99 条**全 PASS（`PASS=99 FAIL=0 TOTAL=99`），全链 **14 组 645 条**（11+23+99+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过。浏览器实测（admin `/users`，591×717，`staff1`，临时建一个院区授权后软删）：绑定列 `示范养老机构、SMK_UI_DEAD（已删除）`；弹窗明细 `· SMK_UI_DEAD（已删除）` + 黄色提示 `有 1 个语境已被删除或停用…`；语境下拉 `SMK_UI_DEAD（CAMPUS #136）（已删除）`；改绑目标只剩 `示范养老机构-二院区`；选中死语境取消勾选保存 → toast `已清空：SMK_UI_DEAD（已删除） 语境不再有任何角色`，明细与提示消失、绑定列回 `示范养老机构`；再点保存 → `该语境下没有任何授权行，无需清空（orgId=136）`（临时组织已清理复原）。

踩坑（值得记）：**逻辑删除 ≠ 表里没这行**。首版 `requireClearableOrg` 用 `select id, name from organizations`（不带 `deleted_at`）判「组织不存在」，逻辑删除的行还在表里 → 继续走 `allowsOrg` → 已删组织 `campusOfOrg` 返回 null → 必 false → 403，冒烟 4 条 FAIL 全是它（detail `HTTP 403 残留=1`）。

未做：~~平台侧审计日志里没有死语境视图~~（v4.7 已结案，见上面的「平台审计死语境视图」节；`/users` 侧的语境状态标注仍保留）、按单条授权改期、到期自动清理任务、`grant_source` 历史回填。

### 授权生效期在弹窗内可编辑（v4.3）

v4.2 做到了「看得见」，但只能看得见：改期还得走 API。v4.3 把编辑入口补进弹窗，顺手抹掉一个 v4.2 留下的口径分裂。

| 项 | 口径 |
|---|---|
| 位置 | `/users` 授权弹窗内，明细块（`.ky-grant-box`）之后、改绑块之前，新增 `.ky-period-box` |
| 标题与说明 | 标题 `生效期（保存当前语境时写入）`；说明 `这两个值会整批写到当前语境的全部授权行（替换原有生效期，不是逐条改）；换语境配置就切「组织语境」再填。留空＝该端不限；两端都空＝立即生效且长期有效。格式如 2026-12-28 09:00，也接受 2026-12-28T09:00。` |
| 输入 | `生效期开始（含）`（placeholder `2026-12-28 09:00（留空＝立即生效）`）、`生效期结束（不含）`（placeholder `2027-03-28 09:00（留空＝长期有效）`），都可 `clearable` |
| 清空 | 链接按钮 `清空生效期（改成立即生效 · 长期有效）` |
| 预填 | 打开弹窗 / 切换「组织语境」/ 保存 / 改绑之后，都取**当前语境的第一条授权**把两端填回（同语境整批一个区间，取第一条就对） |
| 前端校验 | 只拦两种明显矛盾：开始晚于结束、开始与结束完全相同（左闭右开下一条都不会生效）；格式细节交给后端 400 |
| 保存 | `PUT /users/{id}/roles` 带 `effectiveFrom`/`effectiveTo`（空串送 `null`）；toast 追加 `，生效期 2026-12-28 09:00 起 · 长期有效` |
| 回显归一 | 后端新增 `AccountService.normalizedPeriod(raw, field)`（复用 `parsePeriod` + `fmtTime`），`PUT /{id}/roles` 响应统一回 `yyyy-MM-dd HH:mm:ss`。v4.2 时是**原样回请求串**：ISO 进、ISO 出，与明细接口两套写法 |

```powershell
pwsh scripts/account-org-smoke.ps1   # 86 条：既有 82 条 + C51–C54（ISO 写法、带秒区间、只给开始、收尾复原）
pwsh scripts/all-smoke.ps1           # 十四组串联，日志 work\tmp\chain_v49_<组>.log
```

实测（v4.3 当时）：`account-org-smoke` **86 条**全 PASS。新增四条：C51 `effectiveFrom=2026-12-28T09:00:00` 回显 `2026-12-28 09:00:00`（归一生效）；C52 带秒的完整区间 → 回显两端带秒、明细两行 `ACTIVE`；C53 只给开始 → `effectiveTo` 回 `null`（该端不限）；C54 收尾恢复无期。同时把 C34 的断言从「等值」改成「前缀」——归一口径下回显多了 `:00`，等值比较必假红。十四组全链 **632 条**（11+23+86+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过。浏览器实测（admin `/users`，591×717，`staff1`）：明细块下方出现 `生效期（保存当前语境时写入）` 与两个输入，预填为该语境现有期；把结束填成昨天后保存，明细立刻显示 `已过期` 与黄色提示；再点 `清空生效期（改成立即生效 · 长期有效）` 并保存，明细回到 `立即生效 · 长期有效 · 生效中`（数据复原）。

取舍（值得记）：**前端不要把校验做得比后端严**。v4.2 的后端已经给出 400 话术（格式 / 先后），前端再自造一套格式白名单，只会出现「前端拦下后端能收的值」。所以前端只拦「区间自相矛盾」这一类**业务上必然错**的输入。

未做：按单条授权改期（现在只能整语境一个区间，要逐条不同期得拆语境）、到期自动清理任务、`grant_source` 历史回填；候选目录按范围过滤与死语境清空/搬移已在 v4.4 结案（见上一节）。

### 授权来源与生效期（v4.2）

v4.1 把「授权能不能搬」做通了，但授权行本身在页面上还是黑盒：只有「角色名 + 语境」，看不出这条是**平台开通租户时自动建的**还是管理员手工加的、什么时候加的、会不会过期。v4.2 把授权行打开来看，并让生效期真的接管判定。

| 项 | 口径 |
|---|---|
| 迁移 | `db/migration/V6__l1d_grant_period.sql`：`user_roles` 加 `effective_from` / `effective_to`（`datetime(3) NULL`）；**左闭右开**，NULL ＝ 该端不限；存量行全 NULL，判定结果不变 |
| 来源 | 沿用 `grant_source`：`MANUAL` 手工、`IMPORT` 批量导入、`SYNC` 同步下发，v4.2 新增 `PROVISION`（平台开通租户时自动创建的初始管理员）；授予时间直接用 `created_at`，不另造列 |
| 权限点 | `AuthService.permsOf` 的 SQL 加时间窗——**可以安全用 SQL**：权限点为空＝没权限，不存在空表放大 |
| 数据范围 | `DataScopeService.resolve` **不能用 SQL**：原口径「查不到授权行 → 退化成租户级可见」，若把时间窗写进 `where`，「授权全部过期」就变成「一行都没有」→ **整租户可见**（放大）。改为查全行 + Java 内按生效期过滤：原行空 → 仍退化租户级；原行非空但过滤后空 → **空范围**（`Set.of()`）；否则照常解析 |
| 绑定组织 | `orgsOfUser` / `primaryOrgOfUser` / `CareTaskService.executors`（派单下拉）同样加时间窗（空集本来就不放大，可直接放 SQL） |
| 写入 | `PUT /users/{id}/roles` 新增可选 `effectiveFrom` / `effectiveTo`（整批一个区间）；接受 `yyyy-MM-dd HH:mm[:ss]` 或 ISO；`from >= to` → 400「生效期开始必须早于结束」；格式不认识 → 400 并回显可接受格式 |
| 改绑 | `moveRoles` 搬移时**保留原期与来源**（换语境不是重新授权，否则临时三个月授权搬到新院区会变永久） |
| 只读接口 | `GET /api/v1/users/{id}/role-grants`（`core.user.manage`，审计 `user.role.grant.list`，`resourceType=user_role`）→ `roleId/roleCode/roleName/scopeType/orgId/orgName/grantSource/grantedAt/effectiveFrom/effectiveTo/state`，`state` = `ACTIVE` / `FUTURE` / `EXPIRED`；**不在生效期的行照样返回**（行还在库里，要让人看见） |

前端 `/users` 授权弹窗在角色勾选之后、改绑块之前插入「授权明细」块：标题 `授权明细（谁给的、授予时间、生效期、此刻是否生效）`，说明原文 `生效期左侧含、右侧不含；两端都不填＝立即可用且长期有效。不在生效期的授权行仍然留着（能在这里看到），但不计入权限点、也不产生数据范围。`；每条两行，首行 `护理员（CARE_STAFF · SELF） · 示范养老机构`，次行 `来源：手工授予 · 授予：2026-12-27 01:11:54 · 生效期：立即生效 · 长期有效 · 状态：生效中`；有非生效期行时追加黄色提示 `有 N 条授权不在生效期（已过期或未开始）：它们此刻既不授权限、也不给数据范围，但授权行仍在——要彻底撤销请在上面的语境里取消勾选后保存。`

```powershell
pwsh scripts/account-org-smoke.ps1   # 82 条：既有 63 条 + v4.2 新增 Part C3 19 条（授权明细与生效期）
pwsh scripts/all-smoke.ps1           # 十四组串联（account-org 插在 account 之后、platform 最后），日志 work\tmp\chain_v42_<组>.log
```

实测：`account-org-smoke` **82 条**全 PASS。Part C3（C32–C50）关键几条——过期授权不影响另一条有效授权的 perms（C36）、**过期授权不扩大范围（床位仍是院区 47 而不是院区+机构 84）**（C37）、未来生效同样不扩大范围（C40）、**两个语境都过期后登录 200 但 perms 为空**（C42）、随后读床位 40300（C43）、格式非法 400 与 `from`>`to` 400（C45/C46）、**改绑后生效期与来源都保留**（C48/C49）。十四组全链 **628 条**（11+23+82+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过。当前基线床位 `admin 全量 / 一院区 84 / 二院区 47`（v4.1 文档记的 121/78/43 已随数据增长失效，脚本一律相对计算）。浏览器实测（admin `/users`，591×717，`staff1`）：明细块标题与说明逐字符合，正常态 `来源：手工授予 · 授予：2026-12-27 01:11:54 · 生效期：立即生效 · 长期有效 · 状态：生效中`；用 API 把授权临时设成昨天结束后重开弹窗，显示 `… 至 2026-12-26 17:00:00 止 · 状态：已过期` 并出现黄色提示行；改回复原后回到「生效中」（数据复原）。

取舍（值得记）：**范围解析宁可在 Java 里多过滤一遍，也不把时间窗塞进 SQL**——同一张表上「查不到行」在旧口径里是放宽的信号，任何把它变得更「查不到」的改动都会把权限放大。这一条已写进 `AGENTS.md` 的硬规则。

未做：按单条授权改期（现在整语境一个区间）、过期行自动清理任务、`grant_source` 历史回填（存量全按 `MANUAL`，`PROVISION` 只对开通后的新租户生效）；生效期在弹窗里可编辑已在 v4.3 结案（见上一节）。

### 账号跨语境一键「改绑」（v4.1）

v4.0 的授权是**按语境覆盖**，于是「账号换院区」变成两步：先 `PUT roleIds=[]` 清空旧语境，再 `PUT` 授新语境。两个毛病都出在这两步之间——（1）中间态是「这个账号此刻哪儿都不在」，第二步一旦 400（组织停用/越界/角色被删），账号就停在半路；（2）第二步是覆盖式的，会把目标语境**已有的**授权一起冲掉。

| 项 | 口径 |
|---|---|
| 接口 | `POST /api/v1/users/{id}/roles/move`（`core.user.manage`，审计 `user.role.move`，`resourceType=user_role`，`@Transactional`） |
| 入参 | `{fromOrgId, toOrgId, roleIds?}`；`roleIds` 省略/空＝搬源语境全部 |
| 目标校验 | 与 PUT 完全相同的四道（负数/不存在/已停用/非 `ORG`-`CAMPUS` → 400）+ `allowsOrg` → 403（它将成为账号之后的范围来源） |
| 源校验 | 只要求「在库存在且未删」（400）+「在自己范围内」（403「源语境不在你的数据范围」）——源语境可能已停用或是历史脏数据，清理它不该被拦，但仍防跨范围窥探 |
| 两端 | 源＝目标 → 400「不需要改绑」；任一端为 `org 0` → 400（要收回组织归属请用 PUT 清空，改绑不做单向不可逆的降级） |
| 合并语义 | 目标语境**取并集、不覆盖**（`LinkedHashSet` 跳过已存在，不靠唯一键冲突报错）；响应 `movedRoleIds` / `toOrgRoleIds`（改绑后目标完整集）/ `remainingFromRoles`（只搬子集时源还剩几个） |
| 生效 | 不 bump token（与授权一致，重新登录后生效） |

前端 `/users` 授权弹窗新增一块（有 ≥1 个非零语境且候选 ≥2 项时出现）：标题 `改绑（把整个语境的角色挪到另一个机构/院区）`，说明原文 `一个事务里「清源语境 + 并入目标语境」，不会只搬个别角色；目标语境已有的角色保留（并集）。要把账号变回全院账号，请用上面的「保存当前语境」清空该语境——改绑不能搬去 org 0。`；`原语境` 下拉只列已绑的非零语境（形如 `示范养老机构（1 个角色）`），`目标语境` 下拉自动排除原语境（形如 `示范养老机构-二院区（CAMPUS #4）`），按钮 `一键改绑（搬走原语境全部角色）`；成功 toast `已改绑：示范养老机构 → 示范养老机构-二院区，搬走 1 个角色（重新登录后生效）`。顺带修一处体验：弹窗打开时 `组织语境` 默认落在账号已绑的第一个非零语境（v4.0 固定落 org 0，「已绑语境：X（1）」却勾选全空，像授权丢了）。

```powershell
pwsh scripts/account-org-smoke.ps1   # 63 条：候选与展示 8 + 绑定生效 17 + 四道校验与越界 403 共 14 + 改绑 17 + 收尾 5
pwsh scripts/all-smoke.ps1           # 十四组串联（account-org 插在 account 之后、platform 最后），日志 work\tmp\chain_v41_<组>.log
```

实测：`account-org-smoke` 63 条全 PASS（新增 Part C2 17 条：改绑院区→机构搬全部（`moved=1`/`留在源=0`）、源语境清空且库内只剩目标 1 行、改绑后登录床位 `78` 只见该机构、只搬子集时目标取并集 2 个而源留 1 个、全部搬回院区清空、源＝目标 400、目标 org 0 400、源 org 0 400、源不存在 400、源无角色 400、`roleIds` 不在源语境 400、目标为 `FLOOR` 400、目标已停用 400、连续 400 后源语境 2 行仍在、院区管理员跨范围搬人 403）；十四组全链 **609 条**（11+23+63+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`；`verify.ps1` 闸门通过（R0 43/43）。当前基线床位 `admin 121 / 一院区 78 / 二院区 43`（脚本一律相对计算，不硬编码）。浏览器实测（admin `/users`，视口 591×717，`staff1`）：点 `授权` 后弹窗底部出现改绑块，`原语境`=`示范养老机构（1 个角色）`、`目标语境`=`示范养老机构-二院区（CAMPUS #4）`、按钮 `一键改绑（搬走原语境全部角色）`；点一次 toast `已改绑：示范养老机构 → 示范养老机构-二院区，搬走 1 个角色（重新登录后生效）`，列表 `绑定组织` 变 `示范养老机构-二院区`，再点一次改回（数据复原）。

取舍（值得记）：**第一版允许 `toOrgId = 0`，手测发现不可逆**——`fromOrgId = 0` 被拦，于是「挪到全院账号」之后只能靠两次 PUT 手工恢复。改成显式 400，把「收回组织归属」交回 PUT，语义更干净：改绑只做组织归属迁移。

未做：候选目录按范围过滤、已删除组织残留的「死语境」清理（`from` 必须在库存在，删了就既搬不走也清不掉）；`grant_source` 与生效期可视化已在 v4.2 结案（见上一节）。

### 账号「组织语境」绑定（v4.0）

v3.5–v3.9 把范围铺到了任务、档案、床位、报表、入住写路径，但账号这一端一直是空的：角色的组织语境（`user_roles.org_id`，0＝租户全局）**前端只能授 org 0**，后端 `PUT /users/{id}/roles` 的 `orgId` **裸传无校验**。于是三种静默失效：绑楼层/房间节点绑了也匹配不上院区、绑停用组织得到空范围、院区管理员能把别人绑到自己看不见的院区（绕边界扩权）；`CAMPUS_ADMIN`/`FLOAT_NURSE` 这类「在某个院区里」的角色只能靠 seed 建。

| 项 | 口径 |
|---|---|
| 候选目录 | `GET /api/v1/users/org-candidates`（`core.user.manage`，审计 `user.org.candidates`）；`deleted_at is null`、`status=1`、`type in (ORG,CAMPUS)`、`order by path,id`；与角色「数据范围」`candidates` 共用 `RoleService.orgCandidates` |
| 目录不做范围过滤 | 调用者能看到全部候选，写人时再由 403 兜底（刻意选择：避免「目录过滤了但写入没校验」的假安全） |
| `orgId` 四道校验 | 负数 400 / 组织不存在或已删除 400 / 已停用 400 / 类型非 ORG\|CAMPUS 400（FLOOR、ROOM 绑了也不会生效范围） |
| 越界 | `CampusResolver.allowsOrg` 不过 → **403**「该组织不在你的数据范围，不能给它绑定角色语境」 |
| 覆盖语义 | 一次 PUT 只替换当前 `orgId` 语境，其他语境（含 org 0）不动；`roleIds` 空数组＝清空该语境；他租户角色 400，重复/null 去重 |
| 展示 | `User` 加 `@TableField(exist=false) orgBindings`（`{orgId, orgName}`，org 0 时 name 为 null），`list`/`get` 一条 join 批量填（禁 N+1） |

前端 `/users`：列表新增 `绑定组织` 列（有语境显示机构名，没有显示 `未绑定`）；授权弹窗标题 `角色授权（按组织语境）`，说明原文 `角色绑在某个组织语境下：选「租户全局（org 0）」＝全院账号；选院区＝这个账号在该院区担任这些角色，角色的 ORG/SELF 范围就按该院区算。保存只覆盖当前语境，其他语境不动。`；`组织语境` 下拉（`租户全局（org 0）` / `示范养老机构（ORG #1）` / `示范养老机构-二院区（CAMPUS #4）`）+ `已绑语境：示范养老机构（1）` 摘要 + 按语境回填勾选 + footer `关闭`/`保存当前语境`；保存 toast 分「已保存：X 语境授 N 个角色（重新登录后生效）」/「已清空：X 语境不再有任何角色」。

```powershell
pwsh scripts/account-org-smoke.ps1   # v4.0 时 46 条；v4.1 起并入「改绑」17 条共 63 条（见上一节）
pwsh scripts/all-smoke.ps1           # 十四组串联（account-org 插在 account 之后、platform 最后），日志 work\tmp\chain_v41_<组>.log
```

实测：`account-org-smoke` 46 条全 PASS；十四组全链 **592 条**（11+23+46+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、`FAIL_GROUPS=0`，`verify.ps1` 闸门通过（R0 43/43）。基线床位 `admin 116 / 一院区 75 / 二院区 41`：绑二院区 → 41、绑一院区 → 75、双语境 → 116（并集）、org 0 语境且无组织绑定 → 116（兼容口径）。浏览器实测（admin `/users`，视口 591×717）：表头出现 `绑定组织`，`admin`/`staff1` 显示 `示范养老机构`、其余 `未绑定`，共 34 条；弹窗下拉三项，角色项带 `（ORG_ADMIN · ALL）`/`（CAMPUS_ADMIN · ORG）`/`（FLOAT_NURSE · CUSTOM）`。

坑（本轮）：

43. **3 条 FAIL 全是断言假设错、不是代码错**：覆盖式接口一次 PUT 不会顺手清掉别的语境——授 org1 后 org4 仍在，床位是并集 116 而不是 75；「授 org0 就退化租户级」也不成立，账号还绑着 org1。脚本必须**显式先清旧语境再授新语境**，并单加一条「全清空后授 org0 → 116」验兼容口径。另附 PowerShell 坑：`Check '...' $ok $(if (...) {...} else {...})` 里嵌套 `$()` + `ForEach-Object` 报 `Missing closing ')'`，改成先算变量再传。

未做（v4.0 时）：跨语境一键「改绑」按钮、`grant_source` 与生效期可视化、候选目录按范围过滤。其中「改绑」已在 v4.1 结案（见上一节）。

### 报表趋势：按日/周的在住曲线与任务完成率（v3.9）

到此为止报表只有两个视角：「现在」（床位与在住快照）和「区间累计」（任务与出入院落在区间内计数）。它答不出院区管理者每天真正要问的那句——这周入住净增几张床、哪一天任务突然堆起来没人做、完成率是在涨还是在掉。

**为什么是反推**：库里只有床位的当前状态，没有任何按日的占用快照，凭空画历史曲线就是编数。所以用入住/退院流水反推：`ADMISSION` 减 `DISCHARGE` 的累计净额。演示库实测 86 − 45 = 41，与「有床位的档案 41」吻合（`residentDrift = 0`）；哪天对不上，差额会显式摆在页面上，不藏着。

| 项 | 口径 |
|---|---|
| 接口 | `GET /api/v1/reports/campus-trend`，权限复用 `data.bed.manage`（**未新增功能码**），审计 `report.campus.trend` |
| 区间 | `from`/`to` **必填**（缺一个 400「趋势查询必须同时带 from 与 to」），`yyyy-MM-dd`，`to` 当天含；`from > to` 400 |
| 分组 | `groupBy=DAY`（默认）/`WEEK`，大小写不敏感，其他值 400；`WEEK` = 自 `from` 起每 7 天一个桶（末桶可不足 7 天，**不是 ISO 自然周**） |
| 桶数 | 上限 **120**，超了 400 |
| 院区 | `orgId` 可选，先归并到最近 ORG/CAMPUS；不存在/停用 400、超范围 **403**、`0`/负数 400；不传＝本人范围全部院区 |
| 入桶 | 任务按 `created_at`；入住按 `ADMISSION` 的 `to_bed_id`、退院按 `DISCHARGE` 的 `from_bed_id` 所在院区；`TRANSFER`/`LEAVE` 不计 |
| 完成率 | 桶内 `DONE / 新开`（分母含 `SKIPPED`）；桶内 0 任务记 `null`，页面显示「—」，不拿 0% 冒充 |
| 在住曲线 | `residentStart`（区间前净额）+ 每桶 `netChange` → `residentEnd`；`residentSnapshot` 是档案当前床位的真实在住，`residentDrift = snapshot − end` |
| 公共池 | `org_id` 空/0 的任务不进任何桶，单列 `totals.taskUnassigned` |

响应：`buckets[]`（`label`/`from`/`to`/`taskTotal`/`taskDone`/`taskPending`/`taskSkipped`/`taskDoneRate`/`admissionCount`/`dischargeCount`/`netChange`/`residentEnd`）+ `totals`（桶数、任务与完成率合计、`taskUnassigned`、出入院、`residentStart`/`residentEnd`/`residentSnapshot`/`residentDrift`）+ `range`（含 `groupBy` 与一句 `scope` 文案，前端直接展示）。

前端 `/reports` 在合计说明下方新增「趋势：在住曲线与任务完成率」：`起点`/`终点`（默认**最近 7 天**、不可清空）+ `按日`/`按周` + 院区下拉（`全部院区（我的范围）` + 各院区）+ `查询趋势`；四张卡（趋势桶数 / 区间新开任务与完成率 / 区间入住退院与净增 / 期末在住流水与快照与差额）+ 10 列表格（`桶（起始日）`/`新开任务`/`已完成`/`待完成`/`已跳过`/`完成率`/`入住`/`退院`/`净变化`/`期末在住`），按周时首列追加「（至 yyyy-MM-dd）」。

```powershell
pwsh scripts/report-trend-smoke.ps1   # 64 条：参数 7 + 按日 8 + 按周 3 + 与总览对齐 3 + 钉院区 6 + 造数进桶 9 + v4.5 并列/CSV 22
pwsh scripts/all-smoke.ps1            # 十三组串联（report-trend 插在 report-scope 之后、platform 最后），日志 work\tmp\chain_v39_<组>.log
```

实测：`report-trend-smoke` 42 条全 PASS，十三组全链 **546 条**（11+23+51+42+31+24+30+57+42+35+40+47+113）逐组 exit 0、零 FAIL，`verify.ps1` 闸门通过（R0 43/43）。浏览器实测（admin `/reports`，视口 417×717）：按日 7 桶，`区间新开任务 / 完成率` = `228 / 44.7%`、`区间入住 / 退院` = `76 / 33`（净增 `+43`）、`期末在住（流水 / 快照）` = `43 / 43`（差额 0），与总览合计逐项一致；切「按周」→ 1 桶（`2026-12-21`（至 `2026-12-27`））；院区下拉三项，选「示范养老机构-二院区」→ `48 / 0%`、`27 / 6`、`21 / 21`；切回「全部院区」恢复。

坑（本轮）：

42. **趋势任务 SQL 的子查询漏了 `campus_id` 列、外层却按 `t.campus_id` 过滤**：`tenantWide` 账号把范围条件拼成空串，缺陷被遮住；`campus2`（非 tenantWide、拼 `in (4)`）一测即 `Unknown column 't.campus_id' in 'where clause'` 500。教训：外层按子查询算出的列做条件时，必须用**非 tenantWide** 账号再跑一遍。附带一个 PowerShell 老坑：`$null -lt 0` 为真，完成率断言对 `null` 桶要先判 `$null -ne`，否则假红。

未做：趋势 CSV 导出、每桶按院区并列的多条曲线、真正的历史床位快照留档（要新增按日快照表，属另一批迁移）。

### 档案归属列 `org_id`（v3.8）

`elderly_profiles` 从 V2 建表起就没有归属列，院区归属只能按 `current_bed_id → beds.org_id → organizations.path` 现推。演示库实测 100 条档案：有床位 37 条、**没床位 63 条**（其中 `IN_CARE` 62 条）。没床位的统统落「租户公共池」——院区管理员看不到本院的预登记档案、退院后档案立刻退回全院可见、报表也归集不了。

| 维度 | v3.7 及以前 | v3.8 |
|---|---|---|
| 归属真相 | 只按 `current_bed_id` 推导 | **`org_id` 列优先**；列为空才按床位兜底；都空＝租户公共池 |
| 无床位档案 | 一律公共池（两院区都可见） | 建档时指定院区即归该院区，只有该院区可见 |
| 退院 | 床位清空 → 退回公共池 | **保留 `org_id`**（人离院，档案仍归原院区） |
| 入住 / 转床 | 归属随床位自然变 | 成功后**主动跟随**到目标床位院区（解析不到就保持原值） |
| 建档传 `orgId` | 无此概念 | `0`＝显式公共池；`>0`＝校验存在/范围后归并到 ORG-CAMPUS；不传＝tenantWide 账号留空、否则取主组织 |
| 在住档案改归属 | 无此概念 | 目标院区 ≠ 床位院区 → 400「该档案在住，归属随床位走：请先转床或退院再改归属」 |

接口与前端：

| 对象 | 内容 |
|---|---|
| `GET/POST/PATCH /api/v1/elders` | 请求与响应新增 `orgId`（`ElderVO` 里排在 `currentBedId` 之后）；`orgName` 改为「`org_id` 优先、床位兜底」取名 |
| 范围判定 | `((org_id in (ids) or org_id is null) and (org_id is not null or current_bed_id is null or current_bed_id in (bedIds)))`，`bedIds` 由 `bedsInScope()` 在 `JdbcTemplate` 里预计算 |
| 写路径补漏 | `update` / `delete` 补上原先漏掉的 `ensureInScope`（跨院区改/删现在会 403） |
| 前端 | 建档/编辑加「归属院区」下拉（默认「公共池（不归属院区）」+ 各院区，在住档案置灰）+ 提示文案「公共池 = 各院区都能看到；选院区则只有该院区可见。在住档案的归属随床位走，转床或退院后再改」；列表与详情空归属显示「公共池」 |

迁移 `db/migration/V5__l1d_elder_org.sql`：`information_schema` 守卫 + `PREPARE` 加列（MySQL 8.0.19 无 `ADD COLUMN IF NOT EXISTS`）、加索引 `idx_elder_org (tenant_id, org_id)`、按床位院区回填（只填 `org_id IS NULL`，可重跑）。**只加列不建表，表数仍 43**。两库各跑两遍 exit=0：poc 回填 37 条（一院区 19 / 二院区 18），「有床位但 `org_id` 空」0 条、与床位院区 mismatch 0 条。

```powershell
pwsh scripts/l1d-elder-org-smoke.ps1    # 40 条：迁移一致性 4 + 建档归属 11 + 入住跟随与退院保留 6 + 改归属校验 4 + org_id 优先于床位 2 + 收尾
pwsh scripts/all-smoke.ps1              # 十二组串联（l1d-elder-org 插在 admission 之后、platform 最后），逐组日志 work\tmp\chain_v38_<组>.log
```

实测：`l1d-elder-org-smoke` 40 条全 PASS，十二组全链 **504 条**（11+23+51+42+31+24+30+57+35+40+47+113）逐组 exit 0、零 FAIL，`verify.ps1` 闸门通过。核心几条：admin 给无床位档案指定一院区 → 200 且落库，staff1 读 200 / staff2 读 **403**；`orgId=0` → 公共池且两院区都可见；二院区档案入住一院区床位后 `orgId` 与 `orgName` 跟随、可见性翻转；退院后归属仍是一院区、staff2 仍 403；直接改库把 `org_id` 挪到二院区后「列优先于床位」成立。浏览器实测（admin `/elders`，共 110 条）：院区列出现「公共池」「示范养老机构」「示范养老机构-二院区」；「新建档案」对话框「归属院区」显示「公共池（不归属院区）」，展开三选项；编辑在住档案 `SCOPE-B-81454` 时下拉显示「示范养老机构-二院区」并置灰。

坑（本轮）：

40. **MyBatis-Plus 分页重写 SQL，`ORDER BY` 藏在 `CASE WHEN` / 深层 `OR` 里会让 JSqlParser 5.0 直接抛错**：`ParseException: Encountered unexpected token "ORDER"`，档案列表 500。两版嵌套写法都挂。解法是两条并用——(a) 床位判定先在 `JdbcTemplate` 里算成 id 集合（这段 SQL 不经 JSqlParser），再拼 `in (bedIds)`；(b) 条件结构只留「括号 OR 组由 AND 连接」两层。同类症状：替换方法段时多留一个 `}`，编译报「需要 class/interface/enum 或 record」。
41. **脆弱断言被数据量击穿（非本轮引入）**：`l1d-scope-smoke` 两条断言假设「任务列表第一页 size=200 含本组新建任务」。全链跑到第十组时任务累积 200+ 条，新任务掉到第 2 页，断言必挂（列表按 `shift_date`、`time_slot`、`id` 升序）。改成 `FindTask` 翻页查找（最多 6 页）。


### 平台平面（v2.8–v3.4）：平台独立登录 + 租户开通/启停 + 开通即开套餐 + 权益运营化 + 权益缓存 + 到期清扫 + 审计日志 + token 吊销/续期

到此为止系统里只有「租户内的人」。v2.8 拆出第二条通道，让平台运营能管「哪些机构在用、谁该续费、谁该停」。

**身份来源**：平台账号落 `users(tenant_id=0, user_type='PLATFORM')` + `platform_subjects`（`status`/`valid_from`/`valid_until`）——账号存在 ≠ 有运营权。**没有复用** `user_roles.org_id=0`：那是「租户内的全局语境」，拿来当跨租户身份会让「谁都可能是平台」。

**通道怎么隔离**（`JwtAuthInterceptor` 按路径前缀判，不逐接口判）：

| 场景 | 结果 |
|---|---|
| 平台 token 打 `/api/v1/elders`、`/care-tasks` 等租户接口 | 403「平台账号不能访问租户接口」 |
| 租户 token 打 `/api/v1/platform/**` | 403「租户账号不能访问平台接口」 |
| 平台请求带不匹配的 `X-Tenant-Id` | 不校验（平台请求没有租户归属），照常 200 |
| 平台 token 里 | `tid=0` + `plt=1` |

**租户侧登录补了两个校验**（不加就等于「平台停了租户，里面的人还能接着用」）：

- `tenants.status=0` → 403「该租户已停用，请联系平台运营」
- `tenants.status=2` 或 `expire_at` 已过 → 403「该租户服务已到期，请联系平台运营续约」

**接口**（都在 `/api/v1/platform` 下，全部 `@Audit(module="platform")`，**没有 `@RequiresPerm`**——平台主体没有权限点体系，通道本身就是准入）：

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/auth/login` | `{username,password}` → `token / expiresInSeconds / subjectId / subjectType / realName`（**无 tenantId、无 perms**） |
| POST | `/tenants` | **开通租户（v2.9 / v3.0 加套餐）**：一次事务建租户 + 顶层组织 + ORG_ADMIN 与 7 个权限点 + 管理员 + 套餐订阅；返回一次性初始密码 |
| GET | `/plans` | **套餐目录（v3.0）**：`[{code, name, priceMonthly, featureCount, features[{code,name}]}]`，开通表单下拉数据源 |
| GET | `/features` | **功能目录（v3.1）**：`[{code, name, category}]`，权益覆盖表单的功能下拉源 |
| GET | `/tenants?page&size&keyword&status` | 租户总览，`keyword` 匹配 `code`/`name`，回显 `planCode/planName/subscriptionStatus/subscriptionEndAt` |
| GET | `/tenants/{id}` | 详情，不存在 404 |
| PATCH | `/tenants/{id}/status` | `{status:0|1|2, remark?}`，返回含 `previousStatus`；非法值 400 |
| PUT | `/tenants/{id}/subscription` | **换套餐/续约（v3.1）**：`{planCode?, extendTo?}` 至少给一个，原地改订阅并同步 `tenants.expire_at`；返回租户 + `subscription` + `previousPlanCode` |
| GET | `/tenants/{id}/entitlements` | **权益快照（v3.1）**：套餐 ∪ 授予 − 收敛，带中文功能名与覆盖明细（含 `active`） |
| POST | `/tenants/{id}/overrides` | **新增/修改覆盖（v3.1）**：`{featureCode, enabled?, expireAt?, reason?}`，同功能原地 update；返回最新快照 |
| DELETE | `/tenants/{id}/overrides/{overrideId}` | **撤销覆盖（v3.1）**：软删；不存在或不属该租户 404 40400；返回最新快照 + `deletedId` |
| GET | `/audit-logs?page&size&action&result&from&to&targetDead` | **审计日志（v3.3）**：固定 `where tenant_id=0`（只含平台动作），action 模糊 / result 精确 / 日期按天（`to` 当天含），返回 `PageOfAuditLog`；**v4.7** `targetDead=true` 只留「对象机构已失效」的行，每行可带 `target`（`{tenantId,code,name,state}`），`state` 五档 `NORMAL/DISABLED/EXPIRED/DELETED/MISSING` |
| GET | `/audit-logs/dead-summary?limit=30` | **死语境汇总（v4.7）**：`{deadRows,deadTargetCount,targetsTruncated,limit,targets[],scannedAt}`，`targets[]` 每家 `{tenantId,code,name,state,auditCount,lastAuditAt}`；limit 1–200；**不写审计**（翻页辅助，写了会把要追溯的动作挤出第一页） |
| GET | `/audit-logs/export?action&result&from&to&targetDead` | **导出 CSV（v4.8）**：与列表**共用同一份筛选条件**（`auditCond`），`text/csv;charset=UTF-8` + `Content-Disposition` + `X-Report-Rows`；12 列表头、按 `id` 倒序、上限 2000 行（超了尾注写「已截断」）、4 条 `#` 尾注；**导出本身写审计** `platform.audit.export`；租户 token 403 / 无 token 401 / 非法日期 400 |
| POST | `/maintenance/sweep-subscriptions` | **手动到期清扫（v3.3）**：与定时 Job 同一段代码，事务内 ACTIVE→GRACE→EXPIRED；幂等，返回 `SweepReport`（`changed` 为 false 表示本次没动任何订阅） |
| POST | `/auth/refresh` | **平台续期（v3.4）**：用当前 Bearer 换新 token，主体已撤销/账号已禁用时同样 401 |
| POST | `/tenants/{id}/revoke-tokens` | **手动吊销（v3.4）**：不改状态、只把 `tenants.token_version` +1 → 该租户已签发 token 立刻 401；返回 `{tenantId, tokenVersion, revoked}`，租户不存在 404 |

**开通租户（v2.9）怎么实现**：`POST /tenants` body `{code, name, shortName?, type?, expireAt?, adminUsername?, adminRealName?, adminPassword?, remark?, planCode?}`，一次事务落**七件事**——`tenants` 行 → 顶层 `organizations`（`path` 占位 `/` 再回写 `/{orgId}/`）→ `roles.ORG_ADMIN` → 7 个管理面权限点（`core.user.manage`/`core.role.manage`/`data.elder.manage`/`data.bed.manage`/`data.assess.manage`/`data.consent.manage`/`data.care.manage`，**不含** `data.care.execute`）→ `users` 管理员 → `user_roles(org_id=0)` → **`tenant_subscriptions`（v3.0 第 7 步：`plan_id` 按 `planCode` 查、`status=ACTIVE`、`start_at=now`、`end_at=expire_at`、`auto_renew=1`）**。任何一步失败整体回滚。

- 只建租户不发权限点＝新管理员登录进去全是 403，属半成品，所以开通必须连权限一起初始化。
- 权限点**按 `code` 授权**、数量不为 7 时整体失败（报「请先跑 seed」），不许开出权限少几个的租户。
- 不传 `adminPassword` 生成 12 位随机（字符集去掉 `0/O/1/l/I`），**明文只在本次响应出现一次**；传了也不回显第二遍。
- `expireAt` 只给日期按当天 `23:59:59`；早于当前时间 400（要模拟到期走 `PATCH status=2`）。`code` 开通后不可改，重复 409/40901。

**演示账号**：`platform` / `Kangyang@123`（`seed_l0_platform.sql` 幂等建，已导入两库）。

```powershell
pwsh scripts/platform-smoke.ps1   # 146 条用例，需后端 38080 在跑；会临时停用 T2、临时开通 SMK_XXXX(PRO) / SMK_BXXXX(BASIC) / SMK_SWP(PRO) 并 SQL 清理（8 张表）
```

实测：113 条全 PASS（含「停用 T2 后 `t2admin` 登录 403、DEMO 不受影响、恢复后回到 200」「开通 → 初始密码登录 → 新租户 total=0 → 停用后 403」「BASIC 租户 `/care-tasks` 与 `/users` 双 40301、`/elders` 与 `/beds` 200」「授予 `data.care.manage` → `care-tasks` 200、撤销回 40301」「收敛 `data.elder.manage` → `elders` 40301 而 `beds` 200」「`PRO→BASIC` 后 `featureCount=4` 且 `previousPlanCode=PRO`」「续约后 `subscription.endAt == tenant.expireAt`」「绕过接口直改库后快照仍命中缓存、走接口换档后立即失效」「清扫 ACTIVE→GRACE 且 `tenants.expire_at == grace_until`、宽限期内可重新登录」「过期后旧 token 立刻 401 且 refresh 也 401」「重复清扫 `changed=false`」「审计只含 `tenant_id=0` 的平台动作、`case-task` 域 0 条」「停用/恢复后旧 token 均 401（版本只增不减）」「租户/平台 refresh 各自 200，租户 token 打平台 refresh 403」「手动吊销 T2 后旧 token 401、重新登录 200，不存在租户 404」）；全链路 **363 条**（11+23+51+42+31+24+30+38+113）；`verify.ps1` 闸门通过。（v4.7 已扩到 **129 条**、v4.8 已扩到 **146 条**，见下一节。）

**权益层（v3.0）**：`plans / feature_catalog / plan_features / tenant_subscriptions` 从「有表无链路」变成真正参与鉴权。`EntitlementService`（`kk-core/scope`）读租户有效订阅（`ACTIVE/GRACE` 且未过期，唯一键保证至多一条）→ `plan_features.feature_code`；没有订阅 = 空集 = 所有需要功能码的接口都拒绝。`JwtAuthInterceptor#preHandle` 顺序固定：先 `@RequiresPerm`（403 `40300`「缺少权限点」）→ 再套餐（403 **`40301`「套餐未包含该功能（code），请联系平台升级套餐」**），平台通道跳过。功能码与权限点 code 同名（8 个，POC 取舍）。

两档套餐（`db/seed/seed_l0_plans.sql`，幂等）：`BASIC` 基础版 4 项（档案/床位/评估/同意）、`PRO` 专业版 8 项（全含，含照护计划与执行）；开通 `planCode` 不传按 `PRO`，传了不存在 → 400 并回「可选：BASIC / PRO」。存量 `DEMO`/`T2`/`QINGHE_01` 由 seed 兜底置 PRO——**不兜底就是全功能 40301、252 条老冒烟集体变红**（坑 26）。

**权益运营化（v3.1）**：v3.0 之后还剩两处「运营只能改 SQL」——改套餐、临时多给一项。v3.1 做成两档粒度：**整档只走换套餐，单项只走覆盖**。

- **换套餐/续约 = 原地改**：`PUT /tenants/{id}/subscription`，`{planCode?, extendTo?}` 至少一个。不「关旧开新」——`uniq_sub_active` 只允许同一租户一条 `ACTIVE/GRACE` 订阅，关旧开新会在同一事务里出现「一条有效订阅都没有」的窗口（并发请求正好落进去就是全功能 40301），也会把换档历史打散到多行。只做 `update tenant_subscriptions set plan_id=?, end_at=coalesce(?, end_at)`。
- **续约要同步 `tenants.expire_at`**：租户侧登录读的是 tenants 的到期日，只延 `end_at` 会出现「订阅续了、登录仍报已到期」（同坑 24 的「生效点在另一条链路」）。`extendTo` 必须晚于当前 `end_at`；缩期不做反向操作，提前结束用 `PATCH status=2`。
- **覆盖 = 套餐之上的一层微调**：`tenant_feature_overrides`（V1 里就有，**不新增迁移、表数仍 43**），`enabled=1` 授予 / `enabled=0` 收敛，`expire_at` 到期逐条跳过。`EntitlementService#featuresOf` 改成：

```text
权益 = 套餐功能 ∪ {enabled=1 的覆盖} − {enabled=0 的覆盖}
```

  无有效订阅仍为空集（覆盖加不进没套餐的租户）；先加后减，顺序不影响结果；同功能只有一条未删除记录（`uniq_override_active`），重复提交即原地 update。`featuresOf` 是拦截器与展示共用的唯一口径，`GET /entitlements` 走同一个方法，前端不在自己算。
- **撤销是软删**，撤销后该功能回到「套餐本身的状态」（套餐有就放行、没有就挡住），不是回落到另一套；记录不存在或不属该租户一律 404（不泄露归属）。
- 审计：5 个新映射全部 `@Audit(module="platform")`，action 为 `platform.tenant.subscription / platform.tenant.entitlements / platform.tenant.override.upsert / platform.tenant.override.delete / platform.feature.list`。

**前端**：`/platform/login`、`/platform/tenants` 独立壳（`PlatformLayout`），平台 token 存 `ky_platform_token`、主体存 `ky_platform_subject`，与租户 `ky_token` 分仓；`http.ts` 按 `url.startsWith('/platform/')` 自动选 token，401 只清本条通道。浏览器实测：平台侧点「停用」→ 确认框写明后果（「该机构所有账号登录会被 403 拒绝，业务数据不动」）→ 表格 tag 转「停用」、提示「「第二机构」：正常 → 停用」；另一标签用 `T2/t2admin` 登录即弹「该租户已停用，请联系平台运营」；点「启用」后恢复进工作台。

**开通租户的前端**（v2.9）：租户管理页加「开通租户」按钮 → 表单弹窗（编码/名称/简称/类型/到期/管理员账号/姓名/初始密码留空自动生成，每项都带口径说明）→ 提交后切到结果弹窗，用 `el-descriptions` 摊开租户编码/名称/ID、顶层组织 `path`、管理员账号、授权角色权限点数，再把初始密码用等宽大字（`user-select: all`）+「复制密码」按钮展示，并写明「只显示这一次，关闭后系统里只剩哈希」。591×717 窄视口实测无遮挡。

浏览器实测闭环：开通 `QINGHE_01 青河颐养中心`（tenantId=5、org path `/7/`、ORG_ADMIN 7 权限点、初始密码 12 位）→ 新标签用返回的初始密码登录 → 工作台显示 `tenantId=5`、7 个权限点 chip、「core.user.manage 已授权」→ `/elders` 0 条 → 建档 `QH-0001 青河测试老人` 成功。演示租户留在 `kangyang_poc`（管理员 `qinghe`，密码已重置为统一的 `Kangyang@123` 便于复现；演示前若想干净，按 SQL 删掉 tenant_id=5 的六张表行即可）。

**前端套餐（v3.0）**：开通表单加「套餐」下拉（数据来自 `GET /platform/plans`，默认 `PRO`）；选中即显示「含 N 项：功能名…」，选 `BASIC` 出红色提示「这一档不含照护计划与执行：开通后能建档、管床位、做评估、记同意，但派单和护理员执行会被 40301 挡住」。结果弹窗加「套餐」「套餐到期」两行；租户列表加「套餐」列（`专业版 PRO` / `基础版 BASIC` / 红字「未开通套餐」）。浏览器实测：`/platform/tenants` 三行都显示「专业版 PRO」→ 打开开通表单默认「专业版（PRO，8 项功能）」→ 键盘 `ArrowDown`+`Enter` 切到基础版，红字提示出现 → 提交后列表新增「基础版 BASIC」、结果弹窗「基础版（BASIC）· 4 项功能 · ACTIVE」「套餐到期：长期有效（未设到期）」（验证租户已 SQL 清理）。

**前端「套餐/权益」弹窗（v3.1）**：租户列表操作列加「套餐/权益」（列宽 190→270），弹窗三块：① 当前套餐 / 订阅状态 / 到期日 / 可用功能数（`el-descriptions`）；② 功能 `el-tag` 清单（中文名由服务端给）；③ 换套餐下拉 + 续约日期（留空不改）+ 保存，只在套餐与当前不同才带 `planCode`。下面是「权益覆盖」表格（功能 / 类型 额外授予|显式收敛 / 到期 / 生效 / 原因 / 撤销）+ 添加行（`filterable` 功能下拉、授予|收敛 radio、到期、原因、提交），撤销走确认框、取消即 return；底部写明「收敛只能关掉套餐里的功能」。实测（591×717）：新开 `FE_ENT_01`（BASIC/4 项）→ 授予 `data.care.manage` → 「5 项」+ 1 行覆盖 + 提示「已额外授予…当前可用 5 项」→ 撤销 → 「4 项」+「暂无覆盖」→ 换档 PRO → 列表「专业版 PRO」、弹窗 8 项且照护计划/照护执行出现；验证租户 SQL 物理清理（8 张表），租户回 3 条。

坑（真跑才暴露）：

23. **`tenants.status` 是 `tinyint(1)`，Connector/J 直读会变 `Boolean`**：`0`/`2` 到前端就成了 `false`/`true`，`status === 0` 判断全废（首版列表显示成 `True(正常)`）。修法是在 SQL 里 `cast(status as signed) as status`——`Boolean` 到了 VO 就已经丢了「到底是 0 还是 2」，Java 层补救不回来。
24. **「平台能停租户」必须配「租户登录会看状态」，只做前者是假停用**。和「范围收窄只管读不管写会造死单」同型：一个动作的生效点在另一条链路上，两条必须同批交付。
25. **`organizations.path` 是 `NOT NULL` 的物化路径，开通时拿不到自身 id**：`AUTO_INCREMENT` 值要插入后才可见，只能在 insert 时先占位 `/`、拿到 id 再 `update ... set path = '/{id}/'`。同事务内「先插后修」不是脏写。
26. **开权益校验前必须先给存量租户补订阅**：拦截器一旦开始读 `plan_features`，没订阅的租户就是空集，所有带功能码的接口一起变 40301——252 条老冒烟会「整体突然全红」，容易被误判成拦截器写坏。做法是 seed 按租户 code 显式兜底（DEMO/T2/QINGHE_01 → PRO），让「开通时显式选 BASIC」成为唯一产生受限套餐的路径；开关与数据同一批交付（同 24 的「生效点」逻辑）。
27. **`el-dialog` 在窄视口下可能整体位于视口上方**：591×717 下弹窗 `bounds.y=-37`，关闭按钮和「我已记下，关闭」一律 `target_obscured`，`scrollIntoView` 与 `pressKey('Escape')` 都救不回来——直接 `reload()` 页面最省事（数据不受影响，只是视口装不下整个弹窗）；刷新首帧还会闪一下「暂无数据 共 0 条」，再 `getState()` 一次即可。
28. **缓存失效必须「立即 + afterCommit」两次，只做一次都会变成偶发 bug**：只在 `afterCommit` 失效，`POST /overrides` 这种「改完立刻读快照再返回」的方法会返回旧集合（页面看起来没更新）；只在事务内失效，并发请求可能在事务未提交时重新加载并缓存了旧值，且此后永不刷新。两个时机都做，才既有「写后立即正确」又有「提交后不会被旧值污染」。
29. **`tinyint(1)` 不等于 boolean**：`tenants.status` / `users.status` 用 `queryForList` 取出来是 `Boolean`，`2` 映射成 `true`，`toInt` 得 1——「status=2 已过期」直接失效。三值状态必须 SQL 内 `cast(status as signed)`。v3.3 之前「过期租户仍能登录」就藏在这（`AuthService`）。
30. **冒烟脚本查列表的 `size` 要给足，别只看首页**：`care-tasks` 按 `shift_date`+`time_slot`+`id` 升序，DEMO 累积到 125 条后新任务落在第 3 页，脚本 `size=50` 扫不到 → 「未指派任务进抢单池」误报 FAIL 且稳定复现（看库数据完全正常，极易被误判成 DataScope 回归）。脚本分页上限统一提到 200（l1c 4 处、l1d 7 处）后全绿。演示库只增不减，这类断言要按「全量可见」写。
31. **恢复状态必须清缓存，只 +1 不管方向会「已恢复仍 401」**：停用期间必有请求把 `ok=false` 条目写进 60s 缓存；`PATCH status=1` 若只改库不 invalidate，恢复后第一屏还是 401（冒烟「恢复 T2 → 立刻登录 → 拉档案」正好撞上）。结论：状态变更**不分方向一律 invalidate**，只有版本 +1 是单向的。
32. **篡改 JWT 末位是假红**：HS256 签名 32 字节 = 43 个 base64url 字符，末字符只有 4 bit 有效，`A/B/C/D` 之间互换解码出的字节完全相同 → 验签照样通过。`auth-smoke` 原来「改最后一位」的用例因此随机变红（跑得越勤越容易撞）。要改就改 payload 段中间字符。
33. **同一秒 refresh 会签出逐字节相同的 token**：claims（含 `iat/exp`）与密钥全同，HS256 输出一致。断言只能写「拿到 token 且可用」，不能写「新旧必须不同」。

**权益缓存（v3.2）**：v3.1 之后「每个带功能码的请求 2–3 次查询」，机构多了这条链比业务查询还重，而且它跑在拦截器里、影响全站。v3.2 按 tenant 缓存**整份快照**（`planCode / planName / status / startAt / endAt / features` 一起存，`snapshot` / `featuresOf` / 拦截器 `allows` 共用同一条条目，展示与放行只有一个真相）。三条约束，缺一条就出事：

| 约束 | 做法 | 少了会怎样 |
|---|---|---|
| TTL | 默认 60 秒，`kangyang.entitlement.cache.ttl-seconds` 可调 | 绕过接口直改库后永远读不到新值 |
| 与订阅窗口对齐 | 条目到期 = min(now + TTL, `end_at`/`grace_until`) | 订阅过期后仍多放行最多一个 TTL |
| 写入「立即 + afterCommit」双失效 | 写订阅/覆盖后先 `invalidate`，再注册 `afterCommit` 清一次 | 只做一半：`POST /overrides` 返回旧集合，或并发读者把旧值永久缓存 |

- 失效点：`PlatformTenantService` 的 `create` / `updateSubscription` / `upsertOverride` / `deleteOverride` 四处；缓存条目上限 5000（超出整表清空 + `warn`，正常租户量远小于此）。
- **单实例边界**：同进程失效只能清本节点，多实例要补「订阅/覆盖变更事件」广播（MQ / Redis pub-sub）或缓存下沉 Redis——这是缺口，不是已做。
- 冒烟里那 5 条只有在有缓存时才有意义：v3.1 之前它们全都「立即正确」，断言不出任何东西；现在「直改库仍命中」证明缓存真在起作用，「走接口立即失效」证明失效链路没断。

**到期清扫与审计日志（v3.3）**：v3.2 把握把「到期」判定押在查询侧（`end_at` + 缓存窗口对齐），但状态本身没人推进——`status` 永远停在 ACTIVE，`GRACE` 是个没人写的枚举，停一家机构只能手点「标记过期」。

- **`SubscriptionSweeper`（`kk-core`）**：一次事务两段迁移——① ACTIVE 且 `end_at<=now<grace_until` → GRACE；② ACTIVE/GRACE 且 `end_at<=now` 且（`grace_until` 空或 `<=now`）→ EXPIRED；③ 兜底「GRACE 且 `grace_until<=now`」（含 `end_at` 为空的历史行）。
- **同步 tenants（关键）**：转 EXPIRED 置 `status=2` 但 `and status=1`（运营手动停用的 0 不让覆盖）；转 GRACE 把 `expire_at` 顺延到 `grace_until`、转 EXPIRED 落回 `coalesce(end_at, grace_until, now)`。不顺手改 `expire_at`，宽限期内一重登就撞「服务已到期」——库里宽限成立、用户那里不存在。
- **触发**：`SubscriptionSweepJob` + `@EnableScheduling`，`kangyang.subscription.sweep-cron`（默认 `0 5 * * * *`）/ `sweep-enabled`（默认 true）；手动 `POST /maintenance/sweep-subscriptions`，与 Job 同一段代码，幂等（`changed=false`）。
- **缓存失效**：按 `Report.tenantIds` 逐个 `invalidateAfterCommit`，不在事务内清（坑 28）。
- **修掉的三个既有缺陷**：① `EntitlementService.inWindow` 原按 `end_at` 一刀切 → GRACE 权益掉零，改 GRACE 看 `grace_until`；`windowEnd` 也改同口径，否则缓存条目每次落在 `<=now`、缓存永不命中；② 上面的 `expire_at` 顺延；③ `AuthService` 的 `cast(status as signed)`（坑 29）。
- **审计**：`GET /audit-logs` 固定 `where tenant_id=0`；前端 `/platform/audit`（筛选 action/result/日期区间 + 表格 + 分页 + 「手动跑到期清扫」确认按钮），`PlatformLayout` 菜单加「审计日志」（`active` 从硬编码改 `computed(() => route.path)`）。
- **前端 GRACE 口径**：租户列表「服务到期」列显示「宽限中 + `subscriptionEndAt` 已到期，宽限至 `expireAt`」；权益弹窗「到期日」同。首版写成「`expireAt` 已到期」是错的——清扫已把 `expireAt` 顺延成宽限截止日，那句话会读成「后天到期」，浏览器实测后改对。
- **浏览器实测**：审计页 694 条、筛选 `maintenance.sweep` 命中 37 条、手动清扫两次（第二次「没有需要迁移的订阅」）；SQL 造 T2「昨天到期 / 后天宽限结束」→ 清扫「转宽限 1 条（涉及租户 2）」→ 列表「宽限中 2026-12-25 22:10:51 已到期，宽限至 2026-12-28 22:10:51」、权益弹窗同且「可用功能 8 项」（证明 GRACE 不掉权益）→ 恢复 T2 原值。

**token 吊销与续期（v3.4）**：JWT 是无状态的，签发后 2 小时内一直有效——「平台停租户 / 禁账号」只能拦住下一次登录，已登录的人照常翻页，演示里最刺眼。v3.4 给主体加**版本戳**：`V4__l1e_token_version.sql` 给 `tenants` / `users` / `platform_subjects` 各加一列 `token_version`（只加列、表数仍 43；MySQL 8 无 `ADD COLUMN IF NOT EXISTS`，用 `information_schema` 守卫 + `PREPARE` 做成幂等，`dev-up` 与 CI 可重复跑）。

- **签发**：租户 token 的 claims 加 `tv`（租户版本）/ `uv`（账号版本）；平台 token 仍只带 `tid=0`+`plt=1`。
- **校验（`TokenVersionService`）**：租户通道一次查询取齐「租户状态 + 租户版本 + 账号状态 + 账号版本」，条目 `t{tid}:u{uid}` 缓存 60s（`kangyang.auth.version-cache.ttl-seconds`）；平台通道 `p{uid}` 判「账号启用 + ACTIVE 主体在有效期内」。不一致/不可用 → **401 `40100`「登录状态已失效（已被吊销）」**。
- **拦截器顺序**：验签 → 通道互斥 → **版本校验（401）** → `X-Tenant-Id` → `@RequiresPerm`（403）→ 权益（40301）。版本校验在权限点之前：否则被停用的人会看到误导性的「缺少权限点」。
- **吊销触发面（四处 + 一处手动）**：平台 `PATCH status=0|2`、`SubscriptionSweeper` 转 EXPIRED（仅当 `tenants.status` 真被改成 2）、账号禁用/删除 → bump；手动 `POST /platform/tenants/{id}/revoke-tokens`（状态不变、只作废已签发 token，怀疑泄露/交接清场用）。**恢复(status=1)/启用(status=1) 只清缓存不 +1**——恢复语义是让原会话继续，要强踢用 revoke。
- **续期**：`POST /auth/refresh` + `POST /platform/auth/refresh`，用当前 Bearer 换新 token（权限点重查）。被吊销时 refresh 也 401；租户 token 打平台 refresh 403。**不做「过期后容忍」**，否则吊销会被窗口期打穿。前端 `http.ts` 遇 401 先 `tryRefresh`（`client.post` 直连，避免 `request` 递归）→ 成功带 `_retried` 重放一次 → 失败才清 token 跳登录。
- **浏览器实测**：吊销 QINGHE token 后刷新 `/elders`，页面自动跳 `/login?redirect=/elders`；重新登录 DEMO 正常。
- 缺口：refresh token 表与 rotation（过期即重登）、多实例吊销广播（各节点最多晚 60s）、平台主体撤销无接口（改库后 ≤60s 生效）、无 `jti` 单 token 黑名单。

**v4.1 未做（更新后的明确缺口）**：v4.0 清单里的「跨语境一键改绑」一项**已在 v4.1 结案**（`POST /users/{id}/roles/move` + 弹窗「改绑」块 + 冒烟并到 63 条），其余缺口延续：`user_roles.grant_source` 与生效期在页面上可见、候选目录按范围过滤、已删除组织残留的「死语境」清理（`from` 必须在库存在，删了就既搬不走也清不掉）、趋势 CSV 导出、每桶按院区并列的多条曲线、**真正的历史床位快照留档**（在住曲线仍只能靠流水反推，要新增按日快照表/物化视图，属另一批迁移）、床位导出与档案/表格类批量导出、`UPWARD` 范围无演示数据与冒烟覆盖、平台侧没做「跨租户数据范围」（`platform_tenant_grants`）、审计日志导出与保留期清理、范围配置的历史留痕只有审计日志行（没有独立版本表）；旧账仍在：**「把档案置回公共池」的批量入口**、**`data.elder.manage` 且范围非 ALL 的账号**在当前种子下不存在（`update`/`delete` 的 `ensureInScope` 只有逻辑保证、无自动化用例）。

**v4.0 未做（历史原文）**：v3.9 清单里的「院区角色只能靠 seed 建」一项已在 v4.0 结案，但仍只是「账号分段绑」，不是「角色定义里带默认院区」；其余缺口延续：跨语境一键「改绑」按钮、`user_roles.grant_source` 与生效期在页面上可见、候选目录按范围过滤、趋势 CSV 导出、每桶按院区并列的多条曲线、**真正的历史床位快照留档**（在住曲线仍只能靠流水反推，要新增按日快照表/物化视图，属另一批迁移）、床位导出与档案/表格类批量导出、`UPWARD` 范围无演示数据与冒烟覆盖、平台侧没做「跨租户数据范围」（`platform_tenant_grants`）、审计日志导出与保留期清理、范围配置的历史留痕只有审计日志行（没有独立版本表）；旧账仍在：**「把档案置回公共池」的批量入口**（退院保留归属是有意变更，存量里想批量归零只能逐个 PATCH `orgId=0`）、**`data.elder.manage` 且范围非 ALL 的账号**在当前种子下不存在，`update`/`delete` 的 `ensureInScope` 补丁只有逻辑保证、没有自动化用例。

**v3.9 未做（历史原文）**：v3.8 清单里的「报表趋势图与按日/周分组」一项**已在 v3.9 结案**（`/campus-trend` + 页面趋势区 + 冒烟 42 条），其余缺口延续：趋势 CSV 导出、每桶按院区并列的多条曲线、**真正的历史床位快照留档**（现在在住曲线只能靠流水反推，要新增按日快照表/物化视图，属另一批迁移）、床位导出与档案/表格类批量导出、`UPWARD` 范围无演示数据与冒烟覆盖、`CAMPUS_ADMIN`/`FLOAT_NURSE` 之外的院区角色仍只能靠 seed 建（角色页不支持「绑院区」）、平台侧没做「跨租户数据范围」（`platform_tenant_grants`）、审计日志导出与保留期清理、范围配置的历史留痕只有审计日志行（没有独立版本表）；v3.8 的两条仍在：**「把档案置回公共池」的批量入口**（退院保留归属是有意变更，存量里想批量归零只能逐个 PATCH `orgId=0`）、**`data.elder.manage` 且范围非 ALL 的账号**在当前种子下不存在，`update`/`delete` 的 `ensureInScope` 补丁只有逻辑保证、没有自动化用例。

**v3.8 未做（历史原文）**：v3.7 清单里的「档案本体 `org_id` 列」一项**已在 v3.8 结案**（V5 迁移 + 读写口径 + 入住跟随 + 冒烟 40 条），其余缺口延续：报表趋势图与按日/周分组、床位导出与档案/表格类批量导出、`UPWARD` 范围无演示数据与冒烟覆盖、`CAMPUS_ADMIN`/`FLOAT_NURSE` 之外的院区角色仍只能靠 seed 建（角色页不支持「绑院区」）、平台侧没做「跨租户数据范围」（`platform_tenant_grants`）、审计日志导出与保留期清理、范围配置的历史留痕只有审计日志行（没有独立版本表）；v3.8 另加两条：**「把档案置回公共池」的批量入口**（退院保留归属是有意变更，存量里想批量归零只能逐个 PATCH `orgId=0`）、**`data.elder.manage` 且范围非 ALL 的账号**在当前种子下不存在，`update`/`delete` 的 `ensureInScope` 补丁只有逻辑保证、没有自动化用例。

**v3.5 未做（历史原文）**：refresh token 表与 rotation、多实例缓存/吊销广播、套餐价格只落字段无计费对账、换档历史无独立表（只有 `updated_at` + 审计日志）、覆盖 `quota` 未用、`GET /entitlements` 逐功能码查中文名的 N+1、床位/院区不随开通初始化、开通后无「重置管理员密码／补建管理员」接口、`platform_tenant_grants` 聚合授权、审计日志无导出与保留期清理、定时 Job 不写审计（无平台主体，只能从手动触发的行反推）、登录限流与防爆破；v3.5 另加：报表只有实时快照（无时间维度/导出/趋势）、院区范围还没铺到「转床选床」与入住流水（选床仍按 `data.bed.manage` 权限点走）、`data_scope_details`（CUSTOM 枚举、按机构微调范围）没有维护界面、`CAMPUS_ADMIN` 只能靠 seed 建（角色/账号页面不支持「绑院区」）、任务侧收窄在 v3.5 后没有 ORG 范围的 manage 账号可演示（`campus2` 只有床位权限）。

## 实跑记录（2026-12-26）

MySQL 8.0.19（容器 `jeecg-boot-mysql:latest`），空库顺序执行 V1 → V2（→ V3 在现有库补跑；V4 在 `kangyang` 与 `kangyang_poc` 两库补跑，幂等可重复）：

- V1：0 报错；V2：0 报错；V3：0 报错；V4：0 报错（两次执行第二次无变化）；业务表数 31 + 8 + 4 = 43（V4 只加列；另有 `flyway_schema_history`，不计入）
- R0 = 43 / 43（已排除 `flyway_schema_history`）
- R1、R2、R3、R5、R6：无输出（无违规）
- R7：found 1，表达式 `if(status in ('ACTIVE','GRACE'), tenant_id, NULL)`
- R8：revoke_cols 2，gen_in_uniq 1
- R9：found 3，gen_in_uniq 0（`care_plans.plan_no`/`care_tasks.idempotency_key`/`care_records.record_no` 三张裸键白名单齐全）

v3.5 补跑：`seed_l1e_campus_admin.sql` 在 `kangyang` 与 `kangyang_poc` 两库各执行一遍（幂等，第二遍无变化），核对 `ORG_ADMIN` 三租户（id 1/2/18）均 `data_scope_type='ALL'`、`CAMPUS_ADMIN`（id 82，`ORG`）、`campus2`（id 103）绑 org 4；`GET /api/v1/reports/campus-overview` 在 38080 上实测 campus2 单行 31 床 / admin 双行 91 床，与 `GET /beds` 的 total 对账一致。

v3.6 补跑：**无新迁移、无新 seed**（区间靠 `operated_at`/`created_at` 过滤，导出是纯读）。改动只在后端 service/controller 与前端源码，重打包（`mvn -q -o package -DskipTests`，打包前先停 java，否则 jar 被锁）后 `java -jar kk-start\target\kk-start-0.1.0-SNAPSHOT.jar --server.port=38080` 起；前端 `npm run typecheck` + `verify.ps1`（含 build）后 `npm run preview -- --port 4173` 起预览。实测库内：96 床（org1 63 / org4 33）、在住 35（18/17）、任务 189（151/38）、累计入住 60（41/19）、累计退院 25（23/2）；报表接口与页面、导出 CSV 三者数字一致。

v3.9 补跑：**无新迁移、无新 seed**（趋势是纯读聚合，靠 `created_at`/`operated_at` 分桶）。改动落在 `kk-start` 的 `ReportService`（新增 `campusTrend`）与 `ReportController`（新增 `/campus-trend`）、前端 `types.ts`/`api/index.ts`/`ReportsView`，打包前先停 java 再 `mvn -q -o package -DskipTests`、起 38080；前端 `npm run typecheck` + build 后重起 preview 4173。实测库内（v3.9 全链跑完）：116 床（org1 75 / org4 41）、在住 43（22/21）、任务 228（180/48）、累计入住 76（49/27）、累计退院 33（27/6）；趋势接口 `2026-12-21~12-27` 按日 7 桶、任务 228 完成率 44.7%、出入院 76/33、`residentEnd` 43 与 `residentSnapshot` 43 一致（`residentDrift` 0），与总览逐项同数。`report-trend-smoke` 会真实建一条派给 staff1 的任务、完成后软删（**累计计数只增不减，重跑前后基线要重新取**）。

v4.3 补跑：**无新迁移、无新 seed**（只改响应写法与前端）。后端改动落在 `AccountService`（新增 `public static normalizedPeriod`）与 `UserController`（`PUT /{id}/roles` 回显改用它）；前端改动落在 `UsersView.vue`（`effFrom`/`effTo`、`syncPeriodInputs`、`clearPeriod`、`normTime`、`periodError`、明细块下的 `.ky-period-box`、`saveRoles` 带期）。打包流程同上（先停 java → `mvn -q -o package -DskipTests` → 起 38080）；前端 `npm run typecheck` + `build` 后重起 preview 4173。冒烟新增 4 条只在一份临时账号上改期（收尾复原），不推高床位/任务/出入院基线。

v4.7 补跑：**无新迁移、无新 seed**（对象 id 与死语境判定都在 Java 侧，`audit_logs.resource_id` 列本来就有）。后端改动落在 `kk-core` 的 `audit/Audit`（`resourceIdArg`）、`audit/AuditAspect`（写 `resource_id`）、`web/GlobalExceptionHandler`（`NoResourceFoundException` → 404、`ErrorResponseException` 按状态映射）与 `kk-start` 的 `web/PlatformController`（7 处 `resourceIdArg`、`targetDead`、`dead-summary`）、`service/PlatformTenantService`（`DEAD_TARGET_COND` / `stateOf` / `loadTenantStates` / `auditDeadSummary`）；前端落在 `api/types.ts`、`api/index.ts`、`views/PlatformAuditView.vue`；契约 `docs/contracts/platform.yaml` 升 v4.7（14→15 路径 / 16→19 schema），其余六份未变。冒烟新增 16 条用 `SMOKE_V47_OLD`/`SMOKE_V47_MISSING` 两条造数行并 `try/finally` 清理（恢复 T2 + 删行），**不推高床位/任务/出入院基线**，可反复重跑。
v4.8 补跑：**无新迁移、无新 seed**（导出是纯读 + 写一条审计）。后端改动落在 `kk-start` 的 `service/PlatformTenantService`（`Cond`/`auditCond`/`EXPORT_MAX`/`auditLogsCsv`/`auditExportFileName`/`describeAuditFilter`/`csvCell`）与 `web/PlatformController`（新增 `GET /audit-logs/export`）；前端落在 `api/index.ts`（`platformExportAuditLogs`）与 `views/PlatformAuditView.vue`（`导出 CSV` + `exportCsv`）；契约 `docs/contracts/platform.yaml` 升 v4.8（15→16 路径 / 19 schema 不变）。打包流程同上（先停 java → `mvn -q -o package -DskipTests` → 起 38080）；前端 `npm run typecheck` + `build` 后重起 preview 4173。冒烟新增 17 条**只读导出 + 一条平台审计自写**，不建临时租户、**不推高床位/任务/出入院基线**，可反复重跑（只在 `audit_logs` 里多一条 `platform.audit.export`）。

v5.0 补跑：**新增一次迁移 `V8__l1d_grant_source_backfill.sql`（只 UPDATE，不加表，表数仍 44）**，已接进 `scripts/dev-up.ps1` 的迁移清单（`V7` 之后）；`verify.ps1` 全文没有 `V7` 引用，不需要改；`db/selfcheck` 没有 `grant_source` 规则。后端改动落在 `kk-start` 的 `service/AccountService`（`roleGrants` 输出 `grantId`、`patchPeriod` 三态合并、`requirePatchableOrg`、`periodState` 抽静态）与 `web/UserController`（`PATCH /users/{id}/role-grants/{grantId}` + `PatchPeriodCmd` + 审计），前端 `api/types.ts`（`RoleGrantDetail.grantId`）、`api/index.ts`（`patchUserRoleGrantPeriod`）与 `views/UsersView.vue`（明细行「改期」+ 二级对话框 + `openOnePeriod`/`saveOnePeriod`/`onePeriodError`）。重打包前先停 38080 上的 java（jar 被占用会让 repackage 报 `Unable to rename ... jar.original`），起 jar 后以平台登录 200 判就绪；前端 `npm run typecheck` + build。

v4.9 补跑：**无新迁移、无新 seed**（导出是纯读 + 写两条审计，批量只写 `org_id = null`）。后端改动落在 `kk-start` 的 `service/ElderService`（`elderCond` / `EXPORT_MAX` / `BULK_MAX` / `CsvSheet` / `eldersCsv` / `exportFileName` / `bulkToPool` / `clearToPool` / `BulkPoolResult` / `csvCell` / `genderText` / `statusText` / `ageText` / `fmtTime` / `poolName` / `describeFilter` / `MSG_STAY_LOCKED`）与 `web/ElderController`（`/elders/export`、`/elders/bulk-public-pool`、`BulkPoolCmd`），前端 `api/index.ts`（`exportElders` / `bulkPublicPool`）与 `views/EldersView.vue`（多选列、两个按钮、`canElder`）。重打包前先停 38080 上的 java（jar 被占用会导致 repackage 报 `Unable to rename ... jar.original`），起 jar 后以平台登录 200 判就绪。

v4.4 补跑：**无新迁移、无新 seed**（目录过滤与豁免都是 Java 侧判定，`organizations`/`user_roles` 结构没动）。后端改动落在 `kk-start` 的 `AccountService`（`orgCandidates(Long userId)`、`orgState`、`requireClearableOrg`、`requireMovableSource` 取代 `requireExistingOrg`、`roleGrants`/`fillOrgBindings` 的 join 与输出）与 `UserController`（`org-candidates` 加可选 `userId`）；前端改动落在 `types.ts`（三处字段）、`api/index.ts`（`listUserOrgCandidates(userId?)`）与 `UsersView.vue`（`orgStateText`/`orgLabelWithState`/`activeCandidates`/`deadOrgCount`、绑定列与明细状态、死语境提示行、下拉后缀、改绑目标过滤、打开弹窗传 `userId`）。打包流程同上（先停 java → `mvn -q -o package -DskipTests` → 起 38080）；前端 `npm run typecheck` + `build` 后重起 preview 4173。冒烟新增 13 条只用临时组织（`SMK_DEAD_CAMPUS`/`SMK_STOPPED_CAMPUS`/`SMK_DEAD_CAMPUS2`，收尾全清、`user_roles` 残留复核 0），**不推高床位/任务/出入院基线**，可反复重跑。
v4.5 补跑：**无新迁移、无新 seed**（趋势序列与 CSV 都是读聚合，表结构没动）。后端改动落在 `kk-start` 的 `ReportService`（抽 `aggregateTrend`、新增 `trendCampusNodes` / `campusTrendCsv` / `appendTrendRows` / `trendExportFileName`）与 `ReportController`（新增 `/campus-trend/export`）；前端落在 `api/types.ts`、`api/index.ts`、`views/ReportsView.vue`。契约 `docs/contracts/l1e-report.yaml` 升 v4.5（3→4 路径 / 9→11 schema），`core-account.yaml` 仍 13/17。复跑命令与上面「趋势按院区并列」节相同：`report-trend-smoke` 64 条、`all-smoke` 十四组 667 条、`verify.ps1`。

v4.2 补跑：新增 `db/migration/V6__l1d_grant_period.sql`，在 `kangyang_poc` 库手工执行一遍（`application.yml` 里 `spring.flyway.enabled: false`，poc 库的 V4/V5 也是手工执行，`dev-up.ps1` 的清单虽已加 V6，但只在空库顺序执行时才用得上）；执行后 `show columns from user_roles` 确认 `effective_from`/`effective_to` 两列存在。改动落在 `kk-core` 的 `AuthService`（`permsOf` 加时间窗）、`DataScopeService`（`resolve` 改 Java 内过滤 + 空范围分支、`orgsOfUser`/`primaryOrgOfUser` 加时间窗、新增 `activeAt`/`timeOf`）与 `kk-start` 的 `AccountService`（`setRoles` 五参、`roleGrants`、`moveRoles` 保留期）、`UserController`（新增 `/role-grants`、`PUT roles` 带期）、`PlatformTenantService`（开通租户改 `PROVISION`）、`CareTaskService`（`executors` 时间窗）与前端 `types.ts`/`api/index.ts`/`UsersView`，打包前先停 java 再 `mvn -q -o package -DskipTests`、起 38080；前端 `npm run typecheck` + build 后重起 preview 4173。**踩过一次错**：忘了手工灌 V6 就重启，登录直接 500 `Unknown column 'ur.effective_from'`。冒烟的 19 条只在一份临时账号上来回改期（收尾复原），**不推高床位/任务/出入院基线**。

v4.1 补跑：**无新迁移、无新 seed**（改绑只是在既有 `user_roles` 上做「删源 + 插目标」，没加表没加列）。改动落在 `kk-start` 的 `AccountService`（新增 `moveRoles`、`requireExistingOrg`、`orgName`、`MoveResult`）、`UserController`（新增 `POST /{id}/roles/move` + `MoveRolesCmd`）与前端 `api/index.ts`（`moveUserRoles`）/`UsersView.vue`（改绑块 + 打开弹窗默认语境），打包前先停 java 再 `mvn -q -o package -DskipTests`、起 38080；前端 `npm run typecheck` + build 后重起 preview 4173。冒烟新增的 17 条只在一份临时账号上来回搬（收尾全清），**不推高床位/任务/出入院基线**。

v4.0 补跑：**无新迁移、无新 seed**（组织语境落在既有 `user_roles.org_id` 上，没加表也没加列）。改动落在 `kk-start` 的 `AccountService`（`setRoles` 加四道校验、新增 `requireBindableOrg`/`orgCandidates`/`fillOrgBindings`/`statusValue`/`num`）、`User`（加 `orgBindings`）、`UserController`（新增 `GET /org-candidates`、`/roles` 加 403）、`RoleService`（`candidateOrgs` → `public orgCandidates`）与前端 `types.ts`/`api/index.ts`/`UsersView`，打包前先停 java 再 `mvn -q -o package -DskipTests`、起 38080；前端 `npm run typecheck` + build 后重起 preview 4173。实测基线：床位 `admin 116`、一院区（`ORG#1`）`75`、二院区（`CAMPUS#4`）`41`；候选目录 2 项；账号列表 `total=34` 且每行都带 `orgBindings`。`account-org-smoke` 会临时建两个角色（`SMK_BIND_<rand>`、`SMK_ORG_MGR_<rand>`）、两个账号、并经 SQL 造 `FLOOR` 节点与 `status=0` 组织（收尾全部清理、`user_roles` 残留复核为 0），因此**不会推高床位/任务/出入院基线**，可反复重跑。

v3.8 补跑：新增 `db/migration/V5__l1d_elder_org.sql`，在 `kangyang` 与 `kangyang_poc` 两库各执行两遍（幂等，第二遍无变化；`dev-up.ps1` 的迁移数组与 CI 都加上了 V5 两遍；V5 不含 `CREATE TABLE`，所以不会被「已建表就跳过」的逻辑误跳）——poc 库实测 `org_id` 非空 37 条（一院区 19 / 二院区 18）、「有床位但 `org_id` 仍空」0 条、与床位院区 mismatch 0 条；`kangyang` 库当时无档案（0 条回填）。改动落在 `kk-start` 的 `ElderlyProfile`/`ElderService`/`AdmissionService` 与前端 `types.ts`/`EldersView`/`ElderDetailPanel`，须重打包再起 38080（打包前先停 java）；前端 `npm run typecheck` + `verify.ps1`（含 build）后重起 preview 4173。`l1d-elder-org-smoke` 会建 2 张床 + 4 份档案、真实入住与退院各 2 次（**流水只增不删，会把累计入住/退院推高**），并在 Part4 直接改库把某档案 `org_id` 挪到另一院区后复原，收尾删档案 + 删床 + 全库冲突复核。顺带修了 `l1d-scope-smoke` 两条被数据量击穿的断言（任务累积 200+ 条后「首页含新任务」必挂，改成 `FindTask` 翻页查找，最多 6 页）。

## 边界

- 不含 L2 结算、L3 长护险与药品。
- 费用项、长护险上报字段（§9 Q5）与数据权限粒度（Q3）未确认前，不要往本批表里加业务列。新增列走新的 Flyway 版本，不回改 V1–V7。
- 逻辑外键不建物理 FK：写入靠事务与校验，孤儿行由每日扫描兜底（§3.3）。
- 文档再升版后，本目录需按新 §3.2.1 重新生成，不要手工改这几份脚本（V3 由 `db/tools/gen_from_doc.ps1` 生成，改动同样走工具）。
- 档案导出**不含身份证与手机号**：敏感字段只做页面掩码，导出这条通道刻意不开（要带敏感字段的报表走线下的合规流程，不在本 POC 范围内）。
