import { download, request } from './http'
import type {Admission,
  Assessment,
  AssessmentPayload,
  Attachment,
  AttachmentCreatePayload,
  Bed,
  BedCreatePayload,
  BillGenResult,
  CampusReport,
  CampusTrend,
  CarePlan,
  CarePlanCreatePayload,
  CarePlanUpdatePayload,
  CareExecutor,
  CareRecord,
  CareRecordCreatePayload,
  CareTask,
  CareTaskCreatePayload,
  CareTaskDonePayload,
  CareTaskOrgOverdue,
  CareTaskHandover,
  ConsentRecord,
  DashboardOverview,
  Elder,
  ElderContact,
  ElderContactPayload,
  ElderCreatePayload,
  ElderUpdatePayload,
  FamilyAuth,
  FamilyAuthScope,
  GrantExpiringResult,
  FeatureRow,
  FeeBill,
  BillSummary,
  LoginResult,
  OverrideUpsertPayload,
  PageResult,
  Permission,
  PlanImpact,
  PlanRow,
  PlatformLoginResult,
  Role,
  RoleCreatePayload,
  RoleGrant,
  RoleGrantDetail,
  RoleScope,
  RoleScopePayload,
  RoleUpdatePayload,
  ScopeCandidate,
  SubscriptionUpdatePayload,
  SubscriptionUpdateResult,
  TenantEntitlements,
  TenantRow,
  TenantStatusFilter,
  TenantStatusResult,
  TenantCreatePayload,
  TenantCreateResult,
  AuditDeadSummary,
  AuditLogRow,
  SweepReport,
  User,
  UserCreatePayload,
  UserUpdatePayload,
  RevokeTokensResult,
  LoginLocks,
  LockEventSummary,
  // T1.3：品牌与主题（白标）
  BrandConfig,
  BrandPackage,
  BrandPreview,
  BrandUpdateCmd,
  BrandUpdateResult,
} from './types'

// --- auth ---
export function login(payload: { tenantCode: string; username: string; password: string }) {
  return request<LoginResult>({ method: 'POST', url: '/auth/login', data: payload })
}

// --- users ---
export function listUsers(params: { page?: number; size?: number; keyword?: string }) {
  return request<PageResult<User>>({ method: 'GET', url: '/users', params })
}

export function getUser(id: number) {
  return request<User>({ method: 'GET', url: `/users/${id}` })
}

export function createUser(payload: UserCreatePayload) {
  return request<User>({
    method: 'POST',
    url: '/users',
    data: payload,
    // 建号必须幂等：重复点击不会建出两个账号
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function updateUser(id: number, payload: UserUpdatePayload) {
  return request<User>({ method: 'PATCH', url: `/users/${id}`, data: payload })
}

export function deleteUser(id: number) {
  return request<void>({ method: 'DELETE', url: `/users/${id}` })
}

export function listUserRoles(id: number) {
  return request<RoleGrant[]>({ method: 'GET', url: `/users/${id}/roles` })
}

/** 账号「组织语境」可选目录（v4.0）：只含启用中的机构/院区节点 */
/** v4.4 账号语境候选：按调用者数据范围过滤；传 userId 时把该账号已绑的「孤儿语境」也并进来 */
export function listUserOrgCandidates(userId?: number) {
  return request<ScopeCandidate[]>({
    method: 'GET',
    url: userId === undefined ? '/users/org-candidates' : `/users/org-candidates?userId=${userId}`,
  })
}

export function setUserRoles(id: number, roleIds: number[], orgId = 0, effectiveFrom?: string, effectiveTo?: string) {
  return request<{
    userId: number
    orgId: number
    roleIds: number[]
    effectiveFrom: string | null
    effectiveTo: string | null
    operatorId: number
  }>({
    method: 'PUT',
    url: `/users/${id}/roles`,
    data: { roleIds, orgId, effectiveFrom: effectiveFrom ?? null, effectiveTo: effectiveTo ?? null },
  })
}

/** v4.2 授权明细：每条授权是谁给的、什么时候给的、生效期到哪天、此刻是否在生效 */
export function listUserRoleGrants(id: number) {
  return request<RoleGrantDetail[]>({ method: 'GET', url: `/users/${id}/role-grants` })
}

/** v5.1 授权到期台账：已过期 + days 天内即将到期（只读，不清任何一行） */
/** v5.2：强踢这个账号——它当前持有的 token 下一次请求就 401，前端会跳登录 */
export function revokeUserTokens(id: number) {
  return request<RevokeTokensResult>({ method: 'POST', url: `/users/${id}/revoke-tokens` })
}

export function listExpiringGrants(days = 7) {
  return request<GrantExpiringResult>({ method: 'GET', url: '/users/role-grants/expiring', params: { days } })
}

/** v5.0 单条授权改期：只改这一行（grantId = user_roles.id），同语境其它行不动；空串 = 该端不限 */
export function patchUserRoleGrantPeriod(id: number, grantId: number, effectiveFrom?: string, effectiveTo?: string) {
  return request<{
    grantId: number
    userId: number
    roleId: number
    roleCode: string
    roleName: string
    orgId: number
    effectiveFrom: string | null
    effectiveTo: string | null
    state: 'ACTIVE' | 'FUTURE' | 'EXPIRED'
    operatorId: number
  }>({
    method: 'PATCH',
    url: `/users/${id}/role-grants/${grantId}`,
    data: { effectiveFrom: effectiveFrom ?? null, effectiveTo: effectiveTo ?? null },
  })
}

/** v4.1 跨语境一键改绑：一个事务里「清源语境 + 并入目标语境」，目标原有角色保留（并集） */
export function moveUserRoles(id: number, fromOrgId: number, toOrgId: number, roleIds: number[] = []) {
  return request<{
    userId: number
    fromOrgId: number
    toOrgId: number
    movedRoleIds: number[]
    toOrgRoleIds: number[]
    remainingFromRoles: number
    operatorId: number
  }>({
    method: 'POST',
    url: `/users/${id}/roles/move`,
    data: { fromOrgId, toOrgId, roleIds },
  })
}

// --- roles ---
export function listRoles() {
  return request<Role[]>({ method: 'GET', url: '/roles' })
}

export function createRole(payload: RoleCreatePayload) {
  return request<Role>({
    method: 'POST',
    url: '/roles',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function updateRole(id: number, payload: RoleUpdatePayload) {
  return request<Role>({ method: 'PATCH', url: `/roles/${id}`, data: payload })
}

export function deleteRole(id: number) {
  return request<void>({ method: 'DELETE', url: `/roles/${id}` })
}

export function listRolePermissions(id: number) {
  return request<Permission[]>({ method: 'GET', url: `/roles/${id}/permissions` })
}

export function setRolePermissions(id: number, permissionIds: number[]) {
  return request<{ roleId: number; permissionIds: number[] }>({
    method: 'PUT',
    url: `/roles/${id}/permissions`,
    data: { permissionIds },
  })
}

/** 角色数据范围（v3.7）：返回类型 + 明细组织 + 候选组织目录 */
export function getRoleScope(id: number) {
  return request<RoleScope>({ method: 'GET', url: `/roles/${id}/scope` })
}

export function setRoleScope(id: number, payload: RoleScopePayload) {
  return request<RoleScope>({ method: 'PUT', url: `/roles/${id}/scope`, data: payload })
}

// --- permissions ---
export function listPermissions(module?: string) {
  return request<Permission[]>({ method: 'GET', url: '/permissions', params: module ? { module } : {} })
}

// --- elders（长者档案组）---
export function listElders(params: { page?: number; size?: number; keyword?: string; status?: string }) {
  return request<PageResult<Elder>>({ method: 'GET', url: '/elders', params })
}

export function getElder(id: number) {
  return request<Elder>({ method: 'GET', url: `/elders/${id}` })
}

export function createElder(payload: ElderCreatePayload) {
  return request<Elder>({
    method: 'POST',
    url: '/elders',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function updateElder(id: number, payload: ElderUpdatePayload) {
  return request<Elder>({ method: 'PATCH', url: `/elders/${id}`, data: payload })
}

export function deleteElder(id: number) {
  return request<void>({ method: 'DELETE', url: `/elders/${id}` })
}

/** 档案导出 CSV（v4.9）：与列表同一份筛选条件；要求 data.elder.manage（比列表更严） */
export function exportElders(params: { keyword?: string; status?: string } = {}) {
  return download('/elders/export', params as Record<string, unknown>)
}

/** 批量置回公共池（v4.9）：整批全或无，在住档案会被后端整批退回 */
export function bulkPublicPool(ids: number[]) {
  return request<{ requested: number; cleared: number; skipped: number }>({
    method: 'POST',
    url: '/elders/bulk-public-pool',
    data: { ids },
  })
}

export function listContacts(elderId: number) {
  return request<ElderContact[]>({ method: 'GET', url: `/elders/${elderId}/contacts` })
}

export function createContact(elderId: number, payload: ElderContactPayload) {
  return request<ElderContact>({ method: 'POST', url: `/elders/${elderId}/contacts`, data: payload })
}

export function updateContact(elderId: number, contactId: number, payload: ElderContactPayload) {
  return request<ElderContact>({ method: 'PATCH', url: `/elders/${elderId}/contacts/${contactId}`, data: payload })
}

export function deleteContact(elderId: number, contactId: number) {
  return request<void>({ method: 'DELETE', url: `/elders/${elderId}/contacts/${contactId}` })
}

export function listAdmissions(elderId: number) {
  return request<Admission[]>({ method: 'GET', url: `/elders/${elderId}/admissions` })
}

export function addAdmission(elderId: number, payload: { type: string; toBedId?: number; reason?: string }) {
  return request<Admission>({ method: 'POST', url: `/elders/${elderId}/admissions`, data: payload })
}

export function listAssessments(elderId: number, type?: string) {
  return request<Assessment[]>({
    method: 'GET',
    url: `/elders/${elderId}/assessments`,
    params: type ? { type } : {},
  })
}

export function createAssessment(elderId: number, payload: AssessmentPayload) {
  return request<Assessment>({
    method: 'POST',
    url: `/elders/${elderId}/assessments`,
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

// --- v5.60：L2 月度费用账单 ---
export function listBills(elderId: number) {
  return request<FeeBill[]>({ method: 'GET', url: `/elders/${elderId}/bills` })
}

export function getBill(elderId: number, billId: number) {
  return request<FeeBill>({ method: 'GET', url: `/elders/${elderId}/bills/${billId}` })
}

/** period 只认 YYYY-MM；同老人同月重复调用返回既有账单（repeat=true），不会多插 */
export function generateBill(elderId: number, period: string) {
  return request<BillGenResult>({
    method: 'POST',
    url: `/elders/${elderId}/bills/generate`,
    params: { period },
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

/** v5.61：月度账目汇总（只读）。period 不传 = 当前月 */
export function billSummary(period?: string) {
  return request<BillSummary>({
    method: 'GET',
    url: '/bills/summary',
    params: period ? { period } : {},
  })
}

// --- beds ---
export function listBeds(params: { page?: number; size?: number; status?: string; keyword?: string }) {
  return request<PageResult<Bed>>({ method: 'GET', url: '/beds', params })
}

export function createBed(payload: BedCreatePayload) {
  return request<Bed>({
    method: 'POST',
    url: '/beds',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function updateBed(id: number, payload: { roomNo?: string; bedType?: string; status?: string }) {
  return request<Bed>({ method: 'PATCH', url: `/beds/${id}`, data: payload })
}

export function deleteBed(id: number) {
  return request<void>({ method: 'DELETE', url: `/beds/${id}` })
}

// --- reports（院区总览，复用 data.bed.manage 权限点）---
export function getCampusReport(params: { from?: string; to?: string } = {}) {
  return request<CampusReport>({ method: 'GET', url: '/reports/campus-overview', params })
}

/**
 * 业务工作台（v5.15）：一屏给今日四数 + 近 7 天的院区总览。
 * 后端把 `ReportService.campusOverview` 与任务计数拼在一起，所以这里的 `report` 与报表页完全同口径，
 * 不会出现「工作台说 12 张空床、报表页说 9 张」这种两套数字。
 */
export function getDashboardOverview() {
  return request<DashboardOverview>({ method: 'GET', url: '/dashboard/overview' })
}

/** 导出 CSV：与页面同一份聚合，浏览器落到下载目录 */
export function exportCampusReport(params: { from?: string; to?: string } = {}) {
  return download('/reports/campus-overview/export', params as Record<string, unknown>)
}

/** 趋势（v3.9）：区间必填，按日/按周分桶；orgId 不传就是范围内全部院区 */
export function getCampusTrend(params: { from: string; to: string; groupBy?: 'DAY' | 'WEEK'; orgId?: number }) {
  return request<CampusTrend>({ method: 'GET', url: '/reports/campus-trend', params })
}

/** 趋势 CSV 导出（v4.5）：竖表，一行 = 一个桶 × 一个范围（合计行 + 每个院区），UTF-8 带 BOM */
export function exportCampusTrend(params: { from: string; to: string; groupBy?: 'DAY' | 'WEEK'; orgId?: number }) {
  return download('/reports/campus-trend/export', params as Record<string, unknown>)
}

/** 记录「今天」的在住快照（v4.6）：只记你数据范围内的院区，重复点原地更新 */
export function recordOccupancySnapshot() {
  return request<{ date: string; source: string; nodes: number; written: number }>({
    method: 'POST',
    url: '/reports/occupancy-snapshot',
  })
}

/** 回填历史在住快照（v4.6）：按入住/退院流水反推，to 必须早于今天，已有实测行的日期不覆盖 */
export function backfillOccupancySnapshot(params: { from: string; to: string }) {
  return request<{ from: string; to: string; days: number; nodes: number; written: number; note: string }>({
    method: 'POST',
    url: '/reports/occupancy-snapshot/backfill',
    params,
  })
}

// --- consents / family-auths（合规侧）---
export function listConsents(params: { elderId?: number; subjectType?: string; consentType?: string }) {
  return request<ConsentRecord[]>({ method: 'GET', url: '/consents', params })
}

export function createConsent(payload: {
  subjectType: string
  subjectId: number
  elderId?: number
  consentType: string
  purpose: string
  consentVersion: string
  channel?: string
  consentTextSnapshot?: string
}) {
  return request<ConsentRecord>({
    method: 'POST',
    url: '/consents',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function revokeConsent(id: number) {
  return request<ConsentRecord>({ method: 'POST', url: `/consents/${id}/revoke` })
}

export function listFamilyAuths(params: { elderId?: number; status?: string }) {
  return request<FamilyAuth[]>({ method: 'GET', url: '/family-auths', params })
}

export function listFamilyAuthScopes(id: number) {
  return request<FamilyAuthScope[]>({ method: 'GET', url: `/family-auths/${id}/scopes` })
}

export function grantFamilyAuth(payload: {
  elderId: number
  userId: number
  relation?: string
  validFrom?: string
  validUntil?: string | null
  authScope?: unknown
  scopes?: { scopeType: string; scopeKey: string; permission?: string }[]
}) {
  return request<{ authorizationId: number; scopeIds: number[] }>({
    method: 'POST',
    url: '/family-auths',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function revokeFamilyAuth(id: number) {
  return request<{ authorizationId: number; status: string }>({ method: 'POST', url: `/family-auths/${id}/revoke` })
}


// --- care-plans（照护计划）---
export function listCarePlans(params: { page?: number; size?: number; elderId?: number; status?: string }) {
  return request<PageResult<CarePlan>>({ method: 'GET', url: '/care-plans', params })
}

export function getCarePlan(id: number) {
  return request<CarePlan>({ method: 'GET', url: `/care-plans/${id}` })
}

export function createCarePlan(payload: CarePlanCreatePayload) {
  return request<CarePlan>({
    method: 'POST',
    url: '/care-plans',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

export function updateCarePlan(id: number, payload: CarePlanUpdatePayload) {
  return request<CarePlan>({ method: 'PATCH', url: `/care-plans/${id}`, data: payload })
}

export function deleteCarePlan(id: number) {
  return request<void>({ method: 'DELETE', url: `/care-plans/${id}` })
}

// --- care-tasks（照护任务）---
export function listCareTasks(params: {
  page?: number
  size?: number
  shiftDate?: string
  elderId?: number
  executorId?: number
  status?: string
  /** v5.16：只看逾期未做（班次日期早于今天且待执行）；与 shiftDate / status 互斥 */
  overdue?: boolean
  /** v5.20：逾期清单排序（oldest=最久在前，默认；newest=最近欠的在前）。只在 overdue=true 时可用 */
  overdueSort?: 'oldest' | 'newest'
  /** v5.21：逾期截止日（YYYY-MM-DD），只列「班次日期早于它」的待执行任务；不传=今天。只在 overdue=true 时可用 */
  beforeDate?: string
  /** v5.23：院区筛选（0=公共池/未指定院区，正整数=该组织；须在本人数据范围内，否则 403） */
  orgId?: number
  /** v5.26：只看我名下（执行侧会把抢单池摘掉）；与 executorId 互斥，同时给 → 400 */
  mine?: boolean
  /** v5.33：班组筛选（执行人 ∈ 该班组的人）；空串当没给，目录外的班组 → 400 */
  teamName?: string
  /** v5.43：派单维度筛选（none=还没派人、teamless=派了人但没编班组）；与 mine / teamName 互斥 */
  assignee?: 'none' | 'teamless'
}) {
  return request<PageResult<CareTask>>({ method: 'GET', url: '/care-tasks', params })
}

/** 逾期按院区分布（v5.24）：逾期清单上方那一行；`beforeDate` 与清单同一口径，不传=今天 */
export function listOverdueByOrg(params: { beforeDate?: string } = {}) {
  return request<CareTaskOrgOverdue[]>({
    method: 'GET',
    url: '/care-tasks/overdue-summary',
    params,
  })
}


/** 交接班小结（v5.27 / v5.28 / v5.30）：`mine=true` = 只看我名下；`groupBy=slot|org|team` = 按班次 / 按院区 / 按班组摊开 */
export function getCareHandover(
  params: { shiftDate?: string; mine?: boolean; groupBy?: 'slot' | 'org' | 'team' } = {},
) {
  return request<CareTaskHandover>({
    method: 'GET',
    url: '/care-tasks/handover',
    params,
  })
}

/** 班组下拉目录（v5.33）：本租户执行侧班组名（去重、升序）；一个班组都没有就给空数组 */
export function listCareTaskTeams() {
  return request<string[]>({ method: 'GET', url: '/care-tasks/teams' })
}

/** 院区下拉目录（v5.23）：只返回本人数据范围内的组织，末尾固定一条「公共池（未指定院区）」id=0 */
export function listCareTaskOrgs() {
  return request<{ id: number; name: string; campus: boolean }[]>({
    method: 'GET',
    url: '/care-tasks/orgs',
  })
}

/** 任务 / 逾期清单导出 CSV（v5.22）：筛选与 list 同一份；走 blob 下载，401 自动续期一次 */
export function exportCareTasks(params: {
  shiftDate?: string
  elderId?: number
  executorId?: number
  status?: string
  overdue?: boolean
  overdueSort?: 'oldest' | 'newest'
  beforeDate?: string
  orgId?: number
  mine?: boolean
  /** v5.33：班组筛选（与 list 同一份口径） */
  teamName?: string
  /** v5.43：派单维度筛选（与 list 同一份口径） */
  assignee?: 'none' | 'teamless'
} = {}) {
  return download('/care-tasks/export', params as Record<string, unknown>)
}

export function getCareTask(id: number) {
  return request<CareTask>({ method: 'GET', url: `/care-tasks/${id}` })
}

export function createCareTask(payload: CareTaskCreatePayload) {  return request<CareTask>({
    method: 'POST',
    url: '/care-tasks',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

/** 完成动作在服务端同一事务里落一条护理记录，返回值里带 recordId */
export function doneCareTask(id: number, payload?: CareTaskDonePayload) {
  return request<CareTask>({ method: 'POST', url: `/care-tasks/${id}/done`, data: payload ?? {} })
}

export function skipCareTask(id: number) {
  return request<CareTask>({ method: 'POST', url: `/care-tasks/${id}/skip` })
}

/** 接单：未指派任务认领到自己；两人并发只有一人成功 */
export function claimCareTask(id: number) {
  return request<CareTask>({ method: 'POST', url: `/care-tasks/${id}/claim` })
}

/** 派单下拉：本租户持有 data.care.execute 的账号（仅管理侧可调） */
export function listCareExecutors() {
  return request<CareExecutor[]>({ method: 'GET', url: '/care-tasks/executors' })
}
/** 批量派单（v5.44）：整批全或无；任何一条不合格整批 400 并点名到「任务 #id（老人）」 */
export function bulkAssignCareTasks(ids: number[], executorId: number) {
  return request<{
    requested: number
    assigned: number
    executorId: number
    executorName: string
    orgMoved: number
  }>({
    method: 'POST',
    url: '/care-tasks/bulk-assign',
    data: { ids, executorId },
  })
}


export function deleteCareTask(id: number) {
  return request<void>({ method: 'DELETE', url: `/care-tasks/${id}` })
}

// --- care-records（护理记录：只增不改，故无 PATCH / DELETE）---
export function listCareRecords(params: {
  page?: number
  size?: number
  elderId?: number
  shiftDate?: string
  taskId?: number
}) {
  return request<PageResult<CareRecord>>({ method: 'GET', url: '/care-records', params })
}

export function getCareRecord(id: number) {
  return request<CareRecord>({ method: 'GET', url: `/care-records/${id}` })
}

export function createCareRecord(payload: CareRecordCreatePayload) {
  return request<CareRecord>({
    method: 'POST',
    url: '/care-records',
    data: payload,
    headers: { 'X-Idempotency-Key': crypto.randomUUID() },
  })
}

// --- attachments（附件元数据）---
export function listAttachments(params: { page?: number; size?: number; bizType?: string; bizId?: number }) {
  return request<PageResult<Attachment>>({ method: 'GET', url: '/attachments', params })
}

export function createAttachment(payload: AttachmentCreatePayload) {
  return request<Attachment>({ method: 'POST', url: '/attachments', data: payload })
}

export function deleteAttachment(id: number) {
  return request<void>({ method: 'DELETE', url: `/attachments/${id}` })
}

// --- platform（平台运营通道：url 以 /platform 开头，http 层自动取平台 token）---
export function platformLogin(payload: { username: string; password: string }) {
  return request<PlatformLoginResult>({ method: 'POST', url: '/platform/auth/login', data: payload })
}

export function platformListTenants(params: {
  page?: number
  size?: number
  keyword?: string
  status?: TenantStatusFilter
}) {
  return request<PageResult<TenantRow>>({ method: 'GET', url: '/platform/tenants', params })
}

export function platformGetTenant(id: number) {
  return request<TenantRow>({ method: 'GET', url: `/platform/tenants/${id}` })
}

export function platformUpdateTenantStatus(id: number, payload: { status: 0 | 1 | 2; remark?: string }) {
  return request<TenantStatusResult>({ method: 'PATCH', url: `/platform/tenants/${id}/status`, data: payload })
}

export function platformCreateTenant(payload: TenantCreatePayload) {
  return request<TenantCreateResult>({ method: 'POST', url: '/platform/tenants', data: payload })
}

/** 套餐目录：开通表单的套餐下拉数据源（code/name/featureCount/features） */
export function platformListPlans() {
  return request<PlanRow[]>({ method: 'GET', url: '/platform/plans' })
}

/** 功能目录（单项）：权益覆盖表单的功能下拉数据源 */
export function platformListFeatures() {
  return request<FeatureRow[]>({ method: 'GET', url: '/platform/features' })
}

/** 权益快照：套餐 + 覆盖 + 最终功能集，与拦截器同一口径 */
export function platformTenantEntitlements(id: number) {
  return request<TenantEntitlements>({ method: 'GET', url: `/platform/tenants/${id}/entitlements` })
}

/** v5.1 换档影响预演：只读，回答「换成这一档会掉哪些功能、谁的授权行落在那上面」，不改任何数据 */
export function platformTenantPlanImpact(id: number, planCode: string) {
  return request<PlanImpact>({
    method: 'GET',
    url: `/platform/tenants/${id}/plan-impact`,
    params: { planCode },
  })
}

/** 换套餐 / 续约：planCode 原地换档、extendTo 延长到期日并同步租户到期 */
export function platformUpdateSubscription(id: number, payload: SubscriptionUpdatePayload) {
  return request<SubscriptionUpdateResult>({
    method: 'PUT',
    url: `/platform/tenants/${id}/subscription`,
    data: payload,
  })
}

/** 权益覆盖：同一功能原地覆盖（多给一项或关掉一项） */
export function platformUpsertOverride(id: number, payload: OverrideUpsertPayload) {
  return request<TenantEntitlements>({ method: 'POST', url: `/platform/tenants/${id}/overrides`, data: payload })
}

/** 撤销覆盖（软删），权益回落套餐本身 */
export function platformDeleteOverride(id: number, overrideId: number) {
  return request<TenantEntitlements & { deletedId: number }>({
    method: 'DELETE',
    url: `/platform/tenants/${id}/overrides/${overrideId}`,
  })
}

/** 平台侧审计日志：action 模糊、result 精确、from/to 为 yyyy-MM-dd（to 当天包含） */
export function platformListAuditLogs(params: {
  page?: number
  size?: number
  action?: string
  result?: string
  from?: string
  to?: string
  /** true = 只看「对象机构已失效」（已停用 / 已过期 / 已删除 / 已不存在）的记录（v4.7） */
  targetDead?: boolean
}) {
  return request<PageResult<AuditLogRow>>({ method: 'GET', url: '/platform/audit-logs', params })
}

/** 审计导出 CSV（v4.8）：与列表同一份筛选；走 blob 下载，401 自动续期一次 */
export function platformExportAuditLogs(params: {
  action?: string
  result?: string
  from?: string
  to?: string
  targetDead?: boolean
}) {
  return download('/platform/audit-logs/export', params as Record<string, unknown>)
}

/** 死语境汇总（v4.7）：审计台上还剩多少条指向已失效机构的记录、分别是哪几家 */
export function platformAuditDeadSummary(limit = 30) {
  return request<AuditDeadSummary>({ method: 'GET', url: '/platform/audit-logs/dead-summary', params: { limit } })
}

/** 手动跑一次订阅到期清扫（与每小时定时任务同一份逻辑，幂等） */
export function platformSweepSubscriptions() {
  return request<SweepReport>({ method: 'POST', url: '/platform/maintenance/sweep-subscriptions' })
}

/**
 * 登录锁定台账（v5.6，只读）：当前**这个实例**内存里被锁的账号与来源 + 阈值回显。
 * 平台登录不受来源锁定限制——这个端点的存在前提就是「被撞库时运营还进得来」。
 */
export function platformLoginLocks() {
  return request<LoginLocks>({ method: 'GET', url: '/platform/auth/login-locks' })
}

/**
 * 跨实例锁定汇总（v5.8，只读）：审计表里近 `minutes` 分钟的锁定事件，按实例 / 维度 / 租户数一遍。
 * 台账快照只看得到本进程内存，这里才看得到「另一台机器锁了谁」。
 *
 * v5.9 加三个可选筛选（等值）：维度收窄时 `facets` 仍给未筛选的候选，下拉不会把自己选没。
 * v5.14 加 `offset`：明细分页只切 events，`total` / 分布 / `facets` 仍是整个窗口的。
 */
export function platformLockEvents(
  params: {
    minutes?: number
    limit?: number
    /** v5.14 明细起始偏移（第 2 页 = limit） */
    offset?: number
    /** v5.11 自定义区间起止（`yyyy-MM-ddTHH:mm:ss` 或带空格）；给了 from 就忽略 minutes 口径 */
    from?: string
    to?: string
    instance?: string
    dimension?: string
    tenantCode?: string
  } = {},
) {
  return request<LockEventSummary>({ method: 'GET', url: '/platform/auth/lock-events', params })
}

/**
 * 锁定事件导出 CSV（v5.9）：与汇总同一份筛选、同一份 where。
 * 这个端点**写审计**（`platform.lock.export`）——导出是把安全证据交出去的动作，谁导走过要被追溯。
 */
export function platformLockEventsExport(
  params: {
    minutes?: number
    from?: string
    to?: string
    instance?: string
    dimension?: string
    tenantCode?: string
    /** v5.13：传 instance 走「按实例拆包」分支，后端回 zip（含 00-index.csv + 每实例一份 CSV） */
    splitBy?: 'instance'
  } = {},
) {
  return download('/platform/auth/lock-events/export', params as Record<string, unknown>)
}

// --- T1.3：品牌与主题（白标） ---
// 五个函数一律走 request<T>({ method, url })；isPlatformUrl() 判的是 url.startsWith('/platform/')，
// 所以平台三个端点自动进平台 token 仓，租户两个端点自动进租户 token 仓，无需改 http.ts。

/**
 * 登录页品牌预取（匿名，不带 token）：租户不存在 / 停用 / 无品牌包都回同一份默认包，
 * 响应字段集合恒定、不回显 tenantCode——前端不做存在性判断。
 */
export function brandBootstrap(tenantCode: string) {
  return request<BrandPackage>({ method: 'GET', url: '/brand/bootstrap', params: { tenantCode } })
}

/** 登录后读取当前租户品牌包：tenantId 由服务端从 token 取，**不传任何租户参数**。 */
export function getBrand() {
  return request<BrandPackage>({ method: 'GET', url: '/brand' })
}

/** 平台侧读取某租户的品牌配置（含 contrastPassed / status / updatedBy，租户与匿名响应里没有）。 */
export function platformGetBrand(id: number) {
  return request<BrandConfig>({ method: 'GET', url: `/platform/tenants/${id}/brand` })
}

export function platformUpdateBrand(id: number, cmd: BrandUpdateCmd) {
  return request<BrandUpdateResult>({ method: 'PUT', url: `/platform/tenants/${id}/brand`, data: cmd })
}

/**
 * 只读预演：不写库、不写审计、不 bump 代际号；与 PUT 共用同一份校验结论，
 * 所以预览拿到的 validation 与保存后返回的 validation 逐字段相等。
 */
export function platformPreviewBrand(id: number, cmd: BrandUpdateCmd) {
  return request<BrandPreview>({ method: 'POST', url: `/platform/tenants/${id}/brand/preview`, data: cmd })
}
