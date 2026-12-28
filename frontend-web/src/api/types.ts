// 与 docs/contracts/core-account.yaml 一一对应的类型
export interface ApiResult<T> {
  code: number
  message: string
  data: T
}

export interface PageResult<T> {
  total: number
  page: number
  size: number
  records: T[]
}

export interface LoginResult {
  token: string
  expiresInSeconds: number
  tenantId: number
  userId: number
  realName: string
  perms: string[]
}

export interface User {
  id: number
  tenantId: number
  username: string
  realName: string
  phone?: string | null
  email?: string | null
  userType: string
  status: number
  createdBy?: number | null
  createdAt?: string
  /** v5.32 班组名（交接班按班组摊开用）；null = 未编班组 */
  teamName?: string | null
  /** v4.0 账号在哪些组织语境里担任角色；orgId=0 是租户全局语境（orgName 为 null） */
  orgBindings?: OrgBinding[]
}

export interface OrgBinding {
  orgId: number
  orgName?: string | null
  /** v4.4 语境状态：ACTIVE / STOPPED（组织停用）/ DELETED（组织已删）/ MISSING（组织行已不存在）/ GLOBAL（org 0） */
  orgState?: string
}

export interface Role {
  id: number
  tenantId: number
  code: string
  name: string
  dataScopeType: string
  isDefault: number
  status: number
}

export interface Permission {
  id: number
  moduleCode: string
  code: string
  name: string
  type: string
  resource?: string | null
  status: number
}

export interface RoleGrant {
  id: number
  code: string
  name: string
  org_id: number
}

/** v4.2 授权明细（GET /users/{id}/role-grants）：来源、授予时间、生效期、当前状态 */
export interface RoleGrantDetail {
  /** v5.0：这一行的主键（user_roles.id），PATCH /users/{id}/role-grants/{grantId} 用它只改这一条 */
  grantId: number
  roleId: number
  roleCode: string
  roleName: string
  scopeType: string
  orgId: number
  orgName: string | null
  /** MANUAL=手工授予 / PROVISION=开通租户时自动创建 / IMPORT=批量导入 / SYNC=同步下发 */
  grantSource: string
  grantedAt: string | null
  effectiveFrom: string | null
  effectiveTo: string | null
  /** ACTIVE=生效中 / FUTURE=未到生效期 / EXPIRED=已过期 */
  state: 'ACTIVE' | 'FUTURE' | 'EXPIRED'
  /** v4.4 语境状态：ACTIVE / STOPPED / DELETED / MISSING（org 0 不出现在这里，因为它没有组织行） */
  orgState?: string
}

export interface UserCreatePayload {
  username: string
  password: string
  realName: string
  phone?: string
  email?: string
  userType?: string
  status?: number
  roleIds?: number[]
  /** v5.32 班组名（选填，≤32 字；不传或空 = 未编班组） */
  teamName?: string
}

export interface UserUpdatePayload {
  realName?: string
  phone?: string
  email?: string
  status?: number
  /** v5.32 班组名：不传 = 不改；空串 = 清空（后端落 null） */
  teamName?: string
}

export interface RoleCreatePayload {
  code: string
  name: string
  dataScopeType?: string
  permissionIds?: number[]
}

export interface RoleUpdatePayload {
  name?: string
  dataScopeType?: string
  status?: number
}

/** 可作为 CUSTOM 明细的组织节点（只返机构/院区，楼层房间在范围里匹配不上） */
export interface ScopeCandidate {
  id: number
  name: string
  type: string
  path: string
  /** v4.4 语境状态：ACTIVE / STOPPED / DELETED / MISSING（后三种是并进目录的孤儿语境） */
  state?: string
  /** 这个账号在该语境里已有授权 */
  bound?: boolean
  /** 已绑、但已不在活目录里的孤儿语境（组织已删/停用/不在自己范围） */
  orphan?: boolean
}

/** 角色数据范围（v3.7）：类型 + 明细组织 + 同一份候选目录 */
export interface RoleScope {
  roleId: number
  dataScopeType: string
  orgIds: number[]
  candidates?: ScopeCandidate[]
}

export interface RoleScopePayload {
  dataScopeType: string
  orgIds: number[]
}

// ---------------- L1a 长者档案 ----------------

export interface Elder {
  id: number
  elderNo: string
  name: string
  gender?: string | null
  birthDate?: string | null
  age?: number | null
  /** 只回脱敏值，明文永不出现 */
  idCardMask?: string | null
  phoneMask?: string | null
  address?: string | null
  bloodType?: string | null
  allergies?: unknown
  medicalHistory?: unknown
  chronicDiseases?: unknown
  status: string
  currentBedId?: number | null
  /** 档案归属的组织节点（ORG/CAMPUS，v3.8） */
  orgId?: number | null
  /** 院区名：orgId 有值取组织名，否则按床位推导（v2.7 起），都空为公共池 */
  orgName?: string | null
  careLevel?: string | null
  admittedAt?: string | null
  dischargedAt?: string | null
  remark?: string | null
  createdAt?: string
}

export interface ElderCreatePayload {
  elderNo: string
  name: string
  gender?: string
  birthDate?: string | null
  idCard?: string
  phone?: string
  address?: string
  bloodType?: string
  allergies?: unknown
  medicalHistory?: unknown
  chronicDiseases?: unknown
  status?: string
  careLevel?: string
  remark?: string
  /** 建档归属院区（可空）；留空时后端按建单人绑定组织归属，再空即公共池 */
  orgId?: number | null
}

export type ElderUpdatePayload = Omit<ElderCreatePayload, 'elderNo'>

export interface ElderContact {
  id: number
  elderId: number
  name: string
  relation?: string | null
  phoneMask?: string | null
  isEmergency: number
  priority: number
  createdAt?: string
}

export interface ElderContactPayload {
  name: string
  relation?: string
  /** 明文提交，落库前服务端加密；留空表示不改 */
  phone?: string
  isEmergency?: number
  priority?: number
}

export interface Bed {
  id: number
  tenantId: number
  orgId: number
  roomNo?: string | null
  bedNo: string
  bedType?: string | null
  status: string
  /** 床位所属院区名（L1e 床位范围口径：org_id 沿组织树归到最近 ORG/CAMPUS 再回查名称） */
  orgName?: string | null
}

export interface BedCreatePayload {
  orgId: number
  roomNo?: string
  bedNo: string
  bedType?: string
}

export interface Admission {
  id: number
  elderId: number
  type: string
  fromBedId?: number | null
  toBedId?: number | null
  reason?: string | null
  status: string
  operatedAt: string
}

export interface Assessment {
  id: number
  elderId: number
  assessmentType: string
  scaleCode: string
  scaleVersion: string
  purpose?: string | null
  versionNo: number
  assessorId?: number | null
  assessedAt: string
  score?: number | null
  level?: string | null
  /** v5.59（V11 落库列）：AUTO=总分分档自动判定 / MANUAL=人工填写 / null 或缺失=V11 之前的历史记录 */
  levelSource?: 'AUTO' | 'MANUAL' | null
  /** v5.59 瞬态（不落库）：由 levelSource 推导，true=AUTO */
  levelAuto?: boolean | null
  /** v5.59 瞬态（不落库）：分档规则原文，或「该量表未定义自动分档」的说明、或历史留空时的「建议」 */
  levelRule?: string | null
  riskItems?: unknown
  conclusion?: string | null
  validUntil?: string | null
  source: string
}

export interface AssessmentPayload {
  assessmentType: string
  scaleCode: string
  scaleVersion: string
  purpose?: string
  score?: string
  level?: string
  riskItems?: unknown
  conclusion?: string
  validUntil?: string | null
}

export interface ConsentRecord {
  id: number
  subjectType: string
  subjectId: number
  elderId: number
  consentType: string
  purpose: string
  scope?: unknown
  consentVersion: string
  consentTextHash?: string | null
  consentTextSnapshot?: string | null
  consentedAt: string
  channel?: string | null
  revokedAt?: string | null
  evidencePath?: string | null
}

export interface FamilyAuth {
  id: number
  elderId: number
  userId: number
  relation?: string | null
  authScope?: unknown
  validFrom: string
  validUntil?: string | null
  status: string
  grantedAt: string
  revokedAt?: string | null
}

export interface FamilyAuthScope {
  id: number
  authorizationId: number
  scopeType: string
  scopeKey: string
  permission: string
  validFrom: string
  validUntil?: string | null
}

// ---------------- L1b 照护执行 ----------------

export interface CarePlan {
  id: number
  tenantId: number
  elderId: number
  /** 业务主键，永久不可复用：删掉后再建同号会被 400 拦下 */
  planNo: string
  careLevel?: string | null
  /** 服务端存的 JSON 数组文本：{ name, frequency } */
  items?: string | null
  effectiveFrom: string
  effectiveTo?: string | null
  reviewerId?: number | null
  status: string
  createdAt?: string
}

export interface CarePlanCreatePayload {
  elderId: number
  planNo?: string
  careLevel?: string
  items?: { name: string; frequency?: string }[]
  effectiveFrom: string
  effectiveTo?: string | null
}

export interface CarePlanUpdatePayload {
  careLevel?: string
  items?: { name: string; frequency?: string }[]
  effectiveFrom?: string
  effectiveTo?: string
  status?: string
}

export interface CareTask {
  id: number
  tenantId: number
  planId?: number | null
  elderId: number
  executorId?: number | null
  orgId?: number | null
  shiftDate: string
  timeSlot?: string | null
  content: string
  status: string
  doneAt?: string | null
  recordId?: number | null
  /** 服务端按「计划+老人+日期+时段+内容」派生，同键只会有一条 */
  idempotencyKey: string
  /** 任务所属院区（由 org_id 回查组织表补齐；空 = 租户公共池） */
  orgName?: string | null
  /** 执行人姓名（跨院区任务不在派单目录里，靠服务端补齐） */
  executorName?: string | null
  /** 逾期天数（服务端算：仅「PENDING 且班次日期早于今天」有值，其余为 null） */
  overdueDays?: number | null
  createdAt?: string
}

export interface CareTaskCreatePayload {
  planId?: number | null
  elderId: number
  executorId?: number | null
  orgId?: number | null
  shiftDate: string
  timeSlot?: string
  content: string
  idempotencyKey?: string
}

export interface CareTaskDonePayload {
  note?: string
  category?: string
  attachments?: unknown
  /** 记录来源：移动端传 APP，管理端默认 WEB */
  source?: string
}

/** 派单下拉用的可执行人员 */
export interface CareExecutor {
  id: number
  username: string
  real_name: string
  /** 该护理员所在院区（无绑定则为空） */
  orgId?: number | null
  orgName?: string | null
  /** 班组名（v5.48；没编班组为 null） */
  teamName?: string | null
}

/** 禁删表：只增不改，接口没有 PATCH / DELETE */
export interface CareRecord {
  id: number
  tenantId: number
  elderId: number
  taskId?: number | null
  executorId?: number | null
  orgId?: number | null
  shiftDate: string
  category?: string | null
  content: string
  attachments?: string | null
  source: string
  recordNo: string
  createdAt?: string
}

export interface CareRecordCreatePayload {
  elderId: number
  taskId?: number | null
  executorId?: number | null
  orgId?: number | null
  shiftDate?: string
  category?: string
  content: string
  attachments?: unknown
  source?: string
}

/** 只登记元数据，文件本体走对象存储（PoC 未接入） */
export interface Attachment {
  id: number
  tenantId: number
  bizType: string
  bizId: number
  fileName: string
  filePath: string
  mime?: string | null
  sizeBytes?: number | null
  uploaderId?: number | null
  createdAt?: string
}

export interface AttachmentCreatePayload {
  bizType: string
  bizId: number
  fileName: string
  filePath: string
  mime?: string
  sizeBytes?: number
}

// ---------------- 平台平面（跨租户运营） ----------------

/** 平台登录返回：没有 tenantId/perms —— 平台主体不走租户权限点体系 */
export interface PlatformLoginResult {
  token: string
  expiresInSeconds: number
  subjectId: number
  subjectType: string
  realName: string
}

export interface TenantRow {
  id: number
  code: string
  name: string
  shortName?: string | null
  type: string
  /** 0 停用 / 1 正常 / 2 过期（服务端已转整数，不会是布尔） */
  status: number
  statusText: string
  expireAt?: string | null
  remark?: string | null
  createdAt?: string
  updatedAt?: string
  /** 当前套餐（来自 tenant_subscriptions + plans）；未开通套餐时三项都为 null */
  planCode?: string | null
  planName?: string | null
  subscriptionStatus?: string | null
  subscriptionEndAt?: string | null
}

/** 启停返回带上一状态，便于前端提示「已从正常改为停用」 */
export interface TenantStatusResult extends TenantRow {
  previousStatus: number
}

export type TenantStatusFilter = '' | 0 | 1 | 2

/** 套餐目录：featureCount 与服务端 plan_features 条数一致，features 给运营直接读功能名 */
export interface PlanRow {
  code: string
  name: string
  priceMonthly: number | string
  featureCount: number
  features: Array<{ code: string; name: string }>
}

/** 开通租户入参：adminPassword 留空则由服务端生成 12 位随机密码，明文只在结果里出现一次 */
export interface TenantCreatePayload {
  code: string
  name: string
  shortName?: string
  type?: 'GROUP' | 'ORG'
  expireAt?: string
  adminUsername?: string
  adminRealName?: string
  adminPassword?: string
  remark?: string
  /** 套餐编码（BASIC / PRO）；不传时服务端按 PRO 处理 */
  planCode?: string
}

/** 开通结果：一起返回新建的租户、顶层组织、授权角色、初始管理员与订阅，便于运营当场核对与转述 */
export interface TenantCreateResult {
  tenant: TenantRow
  organization: {
    id: number
    name: string
    type: string
    path: string
    level: number
  }
  role: {
    id: number
    code: string
    name: string
    dataScopeType: string
    permissionCount: number
  }
  admin: {
    userId: number
    username: string
    realName: string
    userType: string
    initialPassword: string
    passwordGenerated: boolean
  }
  subscription: {
    id: number
    planCode: string
    planName: string
    featureCount: number
    status: string
    startAt: string
    endAt?: string | null
  }
}

/** 功能目录里的单项（权益覆盖表单的下拉源） */
export interface FeatureRow {
  code: string
  name: string
  category: string
}

/** 租户级权益覆盖：enabled=true 表示在套餐之上额外授予，false 表示显式收敛 */
export interface TenantOverride {
  id: number
  featureCode: string
  featureName: string
  enabled: boolean
  quota?: number | null
  expireAt?: string | null
  /** 是否仍在有效期内（过期记录仍在列表里，只是不生效） */
  active: boolean
  reason?: string | null
  createdAt?: string
}

/** 权益快照：与拦截器同一个口径（套餐功能 ∪ 授予项 − 收敛项） */
export interface TenantEntitlements {
  tenantId: number
  planCode?: string | null
  planName?: string | null
  subscriptionStatus?: string | null
  startAt?: string | null
  endAt?: string | null
  /** 宽限期到哪天：GRACE 时「还能用到哪天」看它；为空表示没设宽限 */
  graceUntil?: string | null
  featureCount: number
  features: FeatureRow[]
  overrides: TenantOverride[]
  /** v5.4 缓存观测（只读）：本实例内存里的条目状态 + 四个 scope 的库内代际号 */
  cache?: TenantCacheInfo | null
}

/** 一处缓存在「本实例」的状态：entries/live/stale 是条目计数，state/entryEpoch/ttlLeftMs 是权益那唯一一份条目 */
export interface TenantCacheScope {
  scope: string
  /** 仅权益：打开弹窗前的状态 MISS / HIT / STALE / EXPIRED */
  state?: string | null
  entryEpoch?: number | null
  dbEpoch: number
  stale?: boolean | null
  ttlSeconds: number
  ttlLeftMs?: number | null
  entries?: number | null
  live?: number | null
  minTtlLeftMs?: number | null
  /** 仅版本：平台通道（tenant 0）的条目数，全局一份 */
  platformEntries?: number | null
  platformLive?: number | null
  platformStale?: number | null
  platformEpoch?: number | null
}

/** v5.4 缓存观测块：epochs 是库里四个 scope 的当前值，其余是三处缓存各自的本实例状态 */
export interface TenantCacheInfo {
  epochs: Record<string, number>
  entitlement: TenantCacheScope
  perm: TenantCacheScope
  version: TenantCacheScope
}

/** 换套餐 / 续约入参：两个都可选，但至少给一个 */
export interface SubscriptionUpdatePayload {
  planCode?: string
  /** yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss；必须晚于当前到期日 */
  extendTo?: string
}

/** 换档结果 = 租户行 + 订阅块 + 上一档套餐编码 */
/** v5.1 换档影响预览里的一个功能码 */
export interface PlanImpactFeature {
  code: string
  name: string
  grantCount?: number
  userCount?: number
  roleCodes?: string[]
}

/** v5.1 换档影响预览里的一条授权行（此刻状态按服务端「现在」算） */
export interface PlanImpactGrant {
  grantId: number
  userId: number
  username: string
  realName?: string | null
  roleId: number
  roleCode: string
  roleName: string
  orgId: number
  orgName?: string | null
  featureCode: string
  effectiveFrom?: string | null
  effectiveTo?: string | null
  state: 'ACTIVE' | 'FUTURE' | 'EXPIRED'
}

export interface PlanImpactSummary {
  lostFeatureCount: number
  gainedFeatureCount: number
  affectedGrantCount: number
  affectedUserCount: number
  affectedRoleCount: number
  byState: { ACTIVE: number; FUTURE: number; EXPIRED: number }
}

/** v5.1 换档影响预演：只算不做，一条授权行都不改 */
export interface PlanImpact {
  tenantId: number
  tenantCode?: string | null
  tenantName?: string | null
  currentPlanCode?: string | null
  currentPlanName?: string | null
  currentFeatureCount: number
  targetPlanCode: string
  targetPlanName: string
  targetFeatureCount: number
  direction: 'DOWNGRADE' | 'UPGRADE' | 'MIXED' | 'SAME'
  lostFeatures: PlanImpactFeature[]
  gainedFeatures: PlanImpactFeature[]
  affectedGrants: PlanImpactGrant[]
  summary: PlanImpactSummary
  note: string
}

export interface SubscriptionUpdateResult extends TenantRow {
  subscription: TenantCreateResult['subscription']
  previousPlanCode?: string | null
  /** v5.1：换档时随响应带回的影响摘要（降档时前端用它提示；不含则说明是同档或只续约） */
  impact?: PlanImpact | null
}

/** v5.1 授权到期台账里的一行 */
export interface GrantExpiringItem {
  grantId: number
  userId: number
  username: string
  realName?: string | null
  roleId: number
  roleCode: string
  roleName: string
  orgId: number
  orgName?: string | null
  orgState?: string
  grantSource?: string
  effectiveFrom?: string | null
  effectiveTo?: string | null
  state: 'ACTIVE' | 'FUTURE' | 'EXPIRED'
  daysLeft: number
}

/** v5.1 授权到期台账（只读）：已过期 + days 天内即将到期 */
/** v5.2：强踢结果（让已签发的 token 立刻失效） */
export interface RevokeTokensResult {
  userId: number
  tenantId: number
  tokenVersion: number
  note: string
  operatorId?: number
}

export interface GrantExpiringResult {
  now: string
  days: number
  windowEnd: string
  expiredCount: number
  expiringCount: number
  futureCount: number
  total: number
  truncated: boolean
  grants: GrantExpiringItem[]
  note: string
}

/** 权益覆盖入参：expireAt 为空即长期；同一功能原地覆盖 */
export interface OverrideUpsertPayload {
  featureCode: string
  enabled: boolean
  expireAt?: string
  reason?: string
}

/** 平台侧审计日志行（只含平台通道自己的操作，tenant_id = 0） */
export interface AuditLogRow {
  id: number
  action: string
  moduleCode?: string | null
  resourceType?: string | null
  resourceId?: string | null
  operatorName?: string | null
  result?: string | null
  ip?: string | null
  traceId?: string | null
  createdAt?: string | null
  /**
   * 明细（v5.7）：审计行的 `after_digest` 原文 JSON 字符串，目前只有登录锁定事件
   * （`auth.login.lock`）有；其余动作为 null，页面按「—」显示。导出 CSV 不含这一列。
   */
  detail?: string | null
  /** 对象机构现状（v4.7）：只有 resourceType=tenant 且 resourceId 是数字时才有 */
  target?: AuditLogTarget | null
}

/** 审计行指向的机构现在是什么状态：正常 / 停用 / 过期 / 已删除 / 已不存在 */
export type AuditTargetState = 'NORMAL' | 'DISABLED' | 'EXPIRED' | 'DELETED' | 'MISSING'

export interface AuditLogTarget {
  tenantId: number
  code?: string | null
  name?: string | null
  state: AuditTargetState
}

/** 死语境汇总（v4.7）：还剩多少条指向失效机构的记录、分别是哪几家 */
export interface AuditDeadSummary {
  deadRows: number
  deadTargetCount: number
  targetsTruncated: boolean
  limit: number
  targets: Array<AuditLogTarget & { auditCount: number; lastAuditAt?: string | null }>
  scannedAt: string
}

/** 订阅清扫结果：三段迁移各多少条，以及被动了状态的租户 */
export interface SweepReport {
  toGrace: number
  toExpired: number
  tenantsExpired: number
  tenantIds: number[]
  changed: boolean
}

// ---------------- 院区报表（L1e） ----------------

/** 单个院区一行：床位按院子归集、在住按档案当前床位归集、任务按 care_tasks.org_id 归集 */
export interface CampusReportOrg {
  orgId: number
  orgName: string
  /** ORG 机构 / CAMPUS 院区 */
  orgType: string
  bedTotal: number
  bedIdle: number
  bedOccupied: number
  bedMaintenance: number
  /** 已四舍五入到 0.1 的百分比，服务端算好 */
  bedUsageRate: number
  residentCount: number
  taskTotal: number
  taskPending: number
  taskDone: number
  taskSkipped: number
  /** v3.6 区间内该院区办理入住 / 退院的次数（不含转床、暂离） */
  admissionCount: number
  dischargeCount: number
}

/** 合计行：多 orgCount；taskUnassigned 是没挂院区的公共池任务，单独报出便于核对总数 */
export interface CampusReportTotals {
  orgCount: number
  bedTotal: number
  bedIdle: number
  bedOccupied: number
  bedMaintenance: number
  bedUsageRate: number
  residentCount: number
  taskTotal: number
  taskPending: number
  taskDone: number
  taskSkipped: number
  taskUnassigned: number
  admissionCount: number
  dischargeCount: number
}

/** v3.6 时间维度说明：applied=false 表示没带区间，任务与出入院都是全量累计 */
export interface CampusReportRange {
  from: string | null
  to: string | null
  applied: boolean
  /** 一句话说明哪些数字受区间影响、哪些是当前快照，直接展示给用户 */
  scope: string
}

/** tenantWide=false 表示你的数据范围只到 scopeOrgIds 里的院区 */
export interface CampusReport {
  tenantWide: boolean
  scopeOrgIds: number[]
  orgs: CampusReportOrg[]
  totals: CampusReportTotals
  range: CampusReportRange
}

// ---------------- 业务工作台（v5.15） ----------------

/**
 * 今日四数，与任务列表**同一份 where**：
 * 有 data.care.manage 的账号看到的是本租户（受数据范围）全部任务，
 * 执行侧账号看到的是「我名下 + 本院区抢单池」——所以工作台数字和任务页数字永远对得上。
 */
export interface DashboardToday {
  /** 这四数统计的班次日期，正常就是今天 */
  shiftDate: string
  pending: number
  done: number
  skipped: number
  /** 班次日期早于今天、仍是「待执行」的任务数 */
  overdue: number
}

export interface DashboardRange {
  from: string
  to: string
  days: number
}

/** 一屏概览：`report` 就是院区总览那一份（同一口径），不另算一套 */
export interface DashboardOverview {
  date: string
  range: DashboardRange
  today: DashboardToday
  report: CampusReport
}

/**
 * 逾期按院区分布（v5.24 接口 / v5.25 首页入口）：
 * `id=0` 是「公共池（未指定院区）」；`count=0` 表示该院区今天没有逾期（不是「不在统计里」）。
 */
/** 交接班小结（v5.27 / v5.28）：一行四个数。`groupBy=slot` 时 `slot` 是班次（null = 没填时段那桶）；
 * `groupBy=org` 时给 `orgId` / `orgName`（0 = 公共池，固定排最后） */
export interface CareTaskHandoverRow {
  slot?: string | null
  orgId?: number
  orgName?: string
  /** 班组名（只在 groupBy=team 且该行是真实班组时给；两个兜底桶为 null） */
  team?: string | null
  /** 行标签（只在 groupBy=team 时给）：班组名，或「未派单（人还没派）」「执行人未编班组」 */
  teamLabel?: string
  /** v5.43：两行兜底桶的稳定标识（none=还没派人、teamless=派了人但没编班组）；真实班组行没有这个字段 */
  bucket?: 'none' | 'teamless'
  total: number
  done: number
  pending: number
  skipped: number
}

export interface CareTaskHandover {
  date: string
  /** 该日之前仍待执行的条数（与工作台逾期数、逾期清单同一口径） */
  overdue: number
  /** 是否只看我名下（回显，便于页面写文案） */
  mine: boolean
  /** 摊开维度（v5.28 / v5.30）：slot=按班次（默认），org=按院区，team=按班组 */
  groupBy: 'slot' | 'org' | 'team'
  rows: CareTaskHandoverRow[]
}

export interface CareTaskOrgOverdue {
  id: number
  name: string
  count: number
}

// ---------------- 院区趋势（L1e，v3.9） ----------------

/**
 * 在住数的来源（v4.6）：
 * `SNAPSHOT` 当日实测快照、`BACKFILL` 历史回填（流水反推后冻结）、`MIXED` 同一范围里两者混着、
 * `DERIVED` 没有可用快照，现算流水反推。
 */
export type ResidentSource = 'SNAPSHOT' | 'BACKFILL' | 'MIXED' | 'DERIVED'

/** 一个桶：按日是一天；按周是自 from 起每 7 天一个桶，末桶可能不满 7 天 */
export interface CampusTrendBucket {
  /** 桶起始日 yyyy-MM-dd（按周时是该桶第一天，未必是周一） */
  label: string
  from: string
  to: string
  taskTotal: number
  taskDone: number
  taskPending: number
  taskSkipped: number
  /** 已完成 / 新开，服务端四舍五入到 0.1；桶内没有任务时为 null（显示「—」，不拿 0 冒充） */
  taskDoneRate: number | null
  admissionCount: number
  dischargeCount: number
  /** 入住 - 退院，正数表示这桶净增在住 */
  netChange: number
  /** 截至桶末的在住人数：有当日快照就用快照（实测/回填），没有才由流水累加反推 */
  residentEnd: number
  /** v4.6：这个 residentEnd 是怎么来的，页面必须显示出来，别让回填值看起来像实测 */
  residentSource: ResidentSource
}

/** 趋势合计：residentSnapshot 是按档案当前床位算的真实在住，residentDrift 是它与流水末值的差 */
export interface CampusTrendTotals {
  bucketCount: number
  taskTotal: number
  taskDone: number
  taskDoneRate: number | null
  /** 区间内没挂院区的公共池任务，不计入任何桶 */
  taskUnassigned: number
  admissionCount: number
  dischargeCount: number
  /** 区间起点之前的净在住（流水口径），趋势的起始水位 */
  residentStart: number
  residentEnd: number
  residentSnapshot: number
  residentDrift: number
  /** v4.6：末桶在住数的来源 */
  residentSource: ResidentSource
  /** v4.6：区间内有多少个桶用上了快照行（含回填行；其余桶是流水反推） */
  snapshotBuckets: number
}

/** 按院区并列的一条曲线（v4.5）：buckets 与合计完全同结构；totals 没有 taskUnassigned——公共池任务不进任何院区 */
export interface CampusTrendSeriesTotals {
  bucketCount: number
  taskTotal: number
  taskDone: number
  taskDoneRate: number | null
  admissionCount: number
  dischargeCount: number
  residentStart: number
  residentEnd: number
  residentSnapshot: number
  residentDrift: number
  residentSource: ResidentSource
  snapshotBuckets: number
}

export interface CampusTrendSeries {
  orgId: number
  orgName: string
  orgType: 'ORG' | 'CAMPUS'
  buckets: CampusTrendBucket[]
  totals: CampusTrendSeriesTotals
}

export interface CampusTrendRange {
  from: string
  to: string
  applied: boolean
  groupBy: string
  /** 一句话说明分桶口径与在住曲线的推算方式，直接展示在页面上 */
  scope: string
  /** v4.5：院区数超过服务端上限时，campuses 只给了前 N 条，这个标记为 true */
  seriesTruncated?: boolean
}

export interface CampusTrend {
  tenantWide: boolean
  scopeOrgIds: number[]
  /** 钉死的院区 id；null 表示统计你范围内的全部院区 */
  orgId: number | null
  orgName: string | null
  groupBy: 'DAY' | 'WEEK'
  buckets: CampusTrendBucket[]
  totals: CampusTrendTotals
  /** v4.5 按院区并列：钉院区时只有一条（与合计等价），未钉时是范围内每个 ORG/CAMPUS 各一条 */
  campuses: CampusTrendSeries[]
  range: CampusTrendRange
}

// --- v5.6：登录锁定台账（平台侧只读快照）---
export type LoginLockDimension = 'ACCOUNT' | 'IP'

/** 一条锁定记录：账号维度带 tenantCode/username（平台通道的 tenantCode 是 `P`），来源维度带打码后的 ipMasked。 */
export interface LoginLockItem {
  dimension: LoginLockDimension
  tenantCode: string | null
  username: string | null
  /** IPv4 只保留前两段（如 `127.0.*.*`）；其他形态截断加 ***；认不出来是「未知来源」 */
  ipMasked: string | null
  /** 当前窗口内的失败次数（锁定时一般等于阈值） */
  failures: number
  /** 剩余锁定秒数（服务端已向上取整，最小 1） */
  lockLeftSeconds: number
}

/** 阈值回显 + 计数表规模 + 锁定清单。多实例部署时每个实例各给一份，数字不同是正常的。 */
export interface LoginLocks {
  enabled: boolean
  accountMaxFailures: number
  ipMaxFailures: number
  windowSeconds: number
  lockSeconds: number
  /** 计数表总条目数（含「错了几次还没到阈值」的，所以会大于 locks.length） */
  entries: number
  lockedAccounts: number
  lockedIps: number
  /** v5.7：本实例因「锁定事件审计每分钟上限」被丢弃的条数（只增不减，重启归零）；0 表示没丢过 */
  droppedAudits: number
  locks: LoginLockItem[]
}

// --- v5.8：跨实例锁定汇总（平台侧只读，来自审计表）---
/** 分布里的一格：名字 + 条数（如实例 `(未标注)` / `359416@GoldPickaxe`，租户 `(平台通道)` / `DEMO`） */
export interface LockEventGroup {
  name: string
  count: number
}

/** 一条锁定事件明细：后端已把 `after_digest` 拆成平铺字段，前端不用再 parse */
export interface LockEvent {
  id: number
  /** `yyyy-MM-dd HH:mm:ss`（后端已格式化，不带 `T`） */
  createdAt: string | null
  /** 写这行的实例：配置 `kangyang.instance.id`，未配置时是 `pid@主机名`；v5.7 之前的行没有该字段，一律 `(未标注)` */
  instance: string
  dimension: string | null
  /** 平台通道为 null */
  tenantCode: string | null
  username: string | null
  ipMasked: string | null
  failures: number | null
  lockSeconds: number | null
  reason: string | null
}

/** 近 N 分钟的跨实例汇总：总数 + 三个维度的分布 + 一页明细（v5.14 可分页） */
export interface LockEventSummary {
  /** 跨度分钟（自定义区间时是 from→to 的实际跨度，至少 1） */
  minutes: number
  /** 回显夹到 1..100 后的明细条数（前端固定 20，即一页） */
  limit: number
  /** v5.14：明细起始偏移（第 2 页起 = 20），负数已被后端当 0 */
  offset: number
  /** v5.14：offset + 本页条数 < total，前端据此启用「下一页」 */
  hasMore: boolean
  from: string
  to: string
  /** v5.11：本次是否是自定义起止区间（false/缺省＝「近 N 分钟」口径） */
  custom?: boolean
  /** 窗口内（并受筛选后的）事件条数；与下面三个分布各自的 count 之和相等 */
  total: number
  /** v5.9 回显生效中的筛选（未传为 null） */
  filters: LockEventFilter
  instances: LockEventGroup[]
  dimensions: LockEventGroup[]
  tenants: LockEventGroup[]
  /** v5.9 分面：三个下拉的候选，永远按「未筛选」口径给一遍，否则选中一个值之后别的选项就消失了 */
  facets: {
    instances: LockEventGroup[]
    dimensions: LockEventGroup[]
    tenants: LockEventGroup[]
  }
  events: LockEvent[]
}

/** v5.9：三个维度的等值筛选（都是可选；传标签值本身也能筛，如 `(未标注)` / `(平台通道)`） */
export interface LockEventFilter {
  instance: string | null
  dimension: string | null
  tenantCode: string | null
}

// --- v5.60：L2 月度费用账单 ---
/** 账单明细一项：目前只有 BED 床位费 / CARE 护理费 / MEAL 餐饮费 */
export interface BillItem {
  id: number
  tenantId: number
  billId: number
  itemCode: 'BED' | 'CARE' | 'MEAL'
  itemName: string
  unit: string | null
  quantity: string
  unitPrice: string
  amount: string
  remark: string | null
  createdAt: string
}

/** 月度账单：一位老人 + 一个自然月（period = YYYY-MM）一张 */
export interface FeeBill {
  id: number
  tenantId: number
  elderId: number
  /** FY{YYYYMM}-E{elderId}，永久不可复用 */
  billNo: string
  period: string
  periodStart: string
  periodEnd: string
  /** 出账时的档案护理等级快照；档案为空时为 null */
  careLevel: string | null
  amount: string
  status: 'DRAFT' | 'ISSUED' | 'SETTLED'
  generatedBy: number | null
  generatedAt: string
  note: string | null
  createdAt: string
  updatedAt: string
  /** 读端填的三条明细，顺序固定 BED / CARE / MEAL */
  items?: BillItem[]
  /** 价目口径原文，界面原样显示 */
  priceRule?: string
}

/** 生成结果：repeat = true 表示这次没有新建，返回的是早就出过的同一张 */
export interface BillGenResult {
  bill: FeeBill
  repeat: boolean
}

// --- v5.61：月度账目汇总（只读） ---

/** 一个院区的合计；orgId 为 null = 租户公共池 */
export interface BillSummaryOrg {
  orgId: number | null
  orgName: string
  elders: number
  bills: number
  /** 后端聚合值，JSON 数字、固定两位小数（不是账单实体那种 DECIMAL 字符串） */
  amount: number
}

/** 一个护理档的合计（等级是账单上的快照，已按价目口径归并） */
export interface BillSummaryLevel {
  careLevel: string
  elders: number
  bills: number
  amount: number
}

/**
 * 某个月「已经出了多少账」。
 *
 * 口径：elderCount 是「有账单的老人去重数」，不是档案总数；金额是「已出账」不是「已收账」（本版账单只有草稿）。
 * byOrg / byCareLevel 的三项分别相加都等于顶层合计——冒烟里逐条核过。
 */
export interface BillSummary {
  period: string
  periodStart: string
  periodEnd: string
  elderCount: number
  billCount: number
  amount: number
  /** 档案已逻辑删除、账还留着的张数；归属无法判定，所以没算进合计 */
  orphanBills: number
  statusNote: string
  scopeNote: string
  priceRule: string
  byOrg: BillSummaryOrg[]
  byCareLevel: BillSummaryLevel[]
  hint: string
}

// --- T1.3：品牌与主题（白标），与 docs/contracts/brand-theme.yaml 一一对应 ---

export interface BrandColors {
  primary: string
  onPrimary: string
  light3: string
  light5: string
  light7: string
  light8: string
  light9: string
  dark2: string
  semantic?: Record<string, string>
}

export type BrandPreset = 'WARM_DAWN' | 'BAMBOO' | 'OCEAN' | 'HIGH_CONTRAST' | 'MIDNIGHT' | 'CUSTOM'

export interface BrandCssVars {
  preset?: BrandPreset
  radius?: 'SMALL' | 'MEDIUM' | 'LARGE'
  density?: 'COMPACT' | 'COMFORT' | 'LOOSE'
  fontScale?: 'NORMAL' | 'LARGE' | 'XLARGE'
  fontFamily?: 'SYSTEM' | 'SERIF' | 'ROUNDED'
  shadow?: 'FLAT' | 'SOFT' | 'GLASS'
  motion?: 'OFF' | 'REDUCED' | 'FULL'
  glass?: boolean
  loginLayout?: 'SPLIT' | 'CENTER' | 'FULLSCREEN' | 'BRAND_WALL'
  sidebarStyle?: 'SOLID' | 'GLASS' | 'THIN_LINE'
  darkMode?: 'LIGHT' | 'DARK' | 'AUTO'
}

export interface BrandLogin {
  welcomeText?: string
  subtitle?: string
  backgroundUrl?: string | null
  illustrationUrl?: string | null
}

/** 匿名 bootstrap 与登录后 GET /brand 的唯一响应体，字段集合恒定 */
export interface BrandPackage {
  platformName: string
  logoUrl?: string | null
  faviconUrl?: string | null
  colors: BrandColors
  cssVars: BrandCssVars
  login: BrandLogin
  themeVersion: number
}

export interface BrandValidation {
  contrastRatio: number
  passed: boolean
  fallbackApplied: boolean
  warnings: string[]
}

/** 平台侧配置视图 = 白标包 + 内部状态（不出现在租户 / 匿名响应里） */
export interface BrandConfig extends BrandPackage {
  contrastPassed: boolean
  status: number
  updatedBy?: number | null
  updatedAt?: string | null
}

export interface BrandUpdateCmd {
  platformName: string
  logoUrl?: string | null
  faviconUrl?: string | null
  colors: { primary: string }
  cssVars?: BrandCssVars
  login?: BrandLogin
}

export interface BrandPreview {
  package: BrandPackage
  validation: BrandValidation
  note: string
}

export interface BrandUpdateResult {
  config: BrandConfig
  validation: BrandValidation
  note: string
}
