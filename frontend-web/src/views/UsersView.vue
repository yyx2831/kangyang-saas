<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { createUser, deleteUser, listExpiringGrants, listRoles, listUserOrgCandidates, listUserRoleGrants, listUserRoles, listUsers, moveUserRoles, patchUserRoleGrantPeriod, revokeUserTokens, setUserRoles, updateUser } from '../api'
import type { ApiError } from '../api/http'
import type { GrantExpiringResult, Role, RoleGrant, RoleGrantDetail, ScopeCandidate, User } from '../api/types'

const loading = ref(false)
const rows = ref<User[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(10)
const keyword = ref('')

const USER_TYPES = [
  { value: 'STAFF', label: '员工' },
  { value: 'FAMILY', label: '家属' },
  { value: 'REGULATOR', label: '监管' },
  { value: 'PLATFORM', label: '平台方' },
]

async function load() {
  loading.value = true
  try {
    const result = await listUsers({ page: page.value, size: size.value, keyword: keyword.value || undefined })
    rows.value = result.records
    total.value = result.total
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  load()
}

// --- 新建 ---
const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({
  username: '',
  password: '',
  realName: '',
  phone: '',
  email: '',
  userType: 'STAFF',
  status: 1,
  teamName: '',
})

function openCreate() {
  Object.assign(createForm, { username: '', password: '', realName: '', phone: '', email: '', userType: 'STAFF', status: 1, teamName: '' })
  createVisible.value = true
}

async function submitCreate() {
  if (!/^[a-zA-Z0-9_.-]{3,64}$/.test(createForm.username)) {
    ElMessage.warning('用户名：字母/数字/_.-，3–64 位')
    return
  }
  if (createForm.password.length < 8) {
    ElMessage.warning('密码至少 8 位')
    return
  }
  if (!createForm.realName.trim()) {
    ElMessage.warning('姓名不能为空')
    return
  }
  creating.value = true
  try {
    await createUser({
      username: createForm.username.trim(),
      password: createForm.password,
      realName: createForm.realName.trim(),
      phone: createForm.phone || undefined,
      email: createForm.email || undefined,
      userType: createForm.userType,
      status: createForm.status,
      teamName: createForm.teamName.trim() || undefined,
    })
    ElMessage.success('账号已创建')
    createVisible.value = false
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    creating.value = false
  }
}

// --- 编辑 ---
const editVisible = ref(false)
const saving = ref(false)
const editForm = reactive({ id: 0, realName: '', phone: '', email: '', status: 1, teamName: '' })

function openEdit(row: User) {
  Object.assign(editForm, {
    id: row.id,
    realName: row.realName,
    phone: row.phone ?? '',
    email: row.email ?? '',
    status: row.status,
    teamName: row.teamName ?? '',
  })
  editVisible.value = true
}

async function submitEdit() {
  saving.value = true
  try {
    await updateUser(editForm.id, {
      realName: editForm.realName.trim(),
      phone: editForm.phone,
      email: editForm.email,
      status: editForm.status,
      teamName: editForm.teamName.trim(),
    })
    ElMessage.success('已保存')
    editVisible.value = false
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    saving.value = false
  }
}

// --- 角色授权（按组织语境） ---
const rolesVisible = ref(false)
const rolesLoading = ref(false)
const rolesSaving = ref(false)
const allRoles = ref<Role[]>([])
const checkedRoleIds = ref<number[]>([])
const rolesTarget = ref<User | null>(null)
/** 全部已授关系（含 org_id），用于按语境回填勾选与展示已绑语境 */
const granted = ref<RoleGrant[]>([])
const orgCandidates = ref<ScopeCandidate[]>([])
/** 当前编辑的组织语境：0 = 租户全局 */
const grantOrgId = ref(0)


/** v4.4：语境状态后缀。正常语境（ACTIVE / org 0）不带后缀——正常不该有噪声 */
function orgStateText(state?: string): string {
  if (state === 'DELETED') return '（已删除）'
  if (state === 'STOPPED') return '（已停用）'
  if (state === 'MISSING') return '（语境已不存在）'
  return ''
}

function orgLabel(orgId: number): string {
  if (orgId === 0) return '租户全局'
  return orgCandidates.value.find((o) => o.id === orgId)?.name ?? `#${orgId}`
}

/** 带状态的语境标签：运营看到「二院区（已删除）」才知道这条授权为什么读不到数据 */
function orgLabelWithState(orgId: number): string {
  if (orgId === 0) return '租户全局'
  const hit = orgCandidates.value.find((o) => o.id === orgId)
  return `${hit?.name ?? `#${orgId}`}${orgStateText(hit?.state)}`
}

/** 只能作为「目标语境」的候选：活组织。孤儿语境（已删/停用）只能清空或当搬走源 */
function activeCandidates(): ScopeCandidate[] {
  return orgCandidates.value.filter((o) => !o.state || o.state === 'ACTIVE')
}

/** 已绑语境摘要，如「租户全局（2）、示范养老机构-二院区（1）」 */
function boundSummary(): string {
  const groups = new Map<number, number>()
  for (const g of granted.value) {
    groups.set(g.org_id, (groups.get(g.org_id) ?? 0) + 1)
  }
  if (groups.size === 0) return '未绑定任何语境'
  return Array.from(groups.entries())
    .sort((a, b) => a[0] - b[0])
    .map(([orgId, n]) => `${orgLabelWithState(orgId)}（${n}）`)
    .join('、')
}

function syncChecked() {
  checkedRoleIds.value = granted.value.filter((g) => g.org_id === grantOrgId.value).map((g) => g.id)
}

// --- 授权明细（v4.2）：谁给的、什么时候给的、什么时候到期 ---
const grantDetails = ref<RoleGrantDetail[]>([])

/** 来源枚举的中文说法：运营看的是「这条授权是谁给的」，不是 MANUAL/PROVISION 这种码 */
function sourceText(src: string): string {
  const map: Record<string, string> = {
    MANUAL: '手工授予',
    PROVISION: '开通租户时自动创建',
    IMPORT: '批量导入',
    SYNC: '同步下发',
  }
  return map[src] ?? src
}

function stateText(state: string): string {
  if (state === 'ACTIVE') return '生效中'
  if (state === 'FUTURE') return '未到生效期'
  if (state === 'EXPIRED') return '已过期'
  return state
}

/** 生效期一句话：两端都空＝立即且长期 */
function periodText(g: RoleGrantDetail): string {
  if (!g.effectiveFrom && !g.effectiveTo) return '立即生效 · 长期有效'
  if (g.effectiveFrom && !g.effectiveTo) return `${g.effectiveFrom} 起 · 长期有效`
  if (!g.effectiveFrom && g.effectiveTo) return `立即生效 · 至 ${g.effectiveTo} 止`
  return `${g.effectiveFrom} 起 · 至 ${g.effectiveTo} 止`
}

/** 不在生效期的授权条数（明细里要给提示，否则运营会以为「明明授了却读不到数据」） */
function inactiveCount(): number {
  return grantDetails.value.filter((g) => g.state !== 'ACTIVE').length
}

/** v4.4：授权挂在「已删/停用」语境上的语境个数（这些行还在，但语境已经不能用了） */
function deadOrgCount(): number {
  const ids = new Set<number>()
  for (const g of grantDetails.value) {
    if (g.orgState && g.orgState !== 'ACTIVE' && g.orgState !== 'GLOBAL') ids.add(g.orgId)
  }
  return ids.size
}

// --- 生效期编辑（v4.3）：保存当前语境时整批写入，不是逐条改 ---
const effFrom = ref('')
const effTo = ref('')

/** 预填：当前语境已授权的生效期（同一语境整批一个区间，取第一条） */
function syncPeriodInputs() {
  const first = grantDetails.value.find((g) => g.orgId === grantOrgId.value)
  effFrom.value = first?.effectiveFrom ?? ''
  effTo.value = first?.effectiveTo ?? ''
}

function clearPeriod() {
  effFrom.value = ''
  effTo.value = ''
}

/** 归一化：支持 `2026-12-28 09:00` 与 `2026-12-28T09:00:00`，去首尾空白 */
function normTime(v: string): string {
  return v.trim().replace('T', ' ')
}

/** 只在明显矛盾时拦（格式细节交给后端的 400 话术，避免前端判得比后端严） */
function periodError(): string | null {
  const f = normTime(effFrom.value)
  const t = normTime(effTo.value)
  if (f && t && f > t) return `生效期开始必须早于结束（开始=${f}，结束=${t}）`
  if (f && t && f === t) return `生效期开始与结束不能相同（都是 ${f}），左闭右开意味着这样一条都不会生效`
  return null
}

// --- 单条改期（v5.0）：只动这一行，不重写整个语境 ---
const onePeriodVisible = ref(false)
const onePeriodSaving = ref(false)
const onePeriodTarget = ref<RoleGrantDetail | null>(null)
const oneFrom = ref('')
const oneTo = ref('')

/** 打开「只改这一条」：预填这条授权现有的两端（空 = 该端不限） */
function openOnePeriod(g: RoleGrantDetail) {
  onePeriodTarget.value = g
  oneFrom.value = g.effectiveFrom ?? ''
  oneTo.value = g.effectiveTo ?? ''
  onePeriodVisible.value = true
}

/** 与整批改期同一套「只拦必然矛盾」的口径：格式细节交后端 400 */
function onePeriodError(): string | null {
  const f = normTime(oneFrom.value)
  const t = normTime(oneTo.value)
  if (f && t && f > t) return `生效期开始必须早于结束（开始=${f}，结束=${t}）`
  if (f && t && f === t) return `生效期开始与结束不能相同（都是 ${f}），左闭右开意味着这一条一刻都不会生效`
  return null
}

async function saveOnePeriod() {
  if (!rolesTarget.value || !onePeriodTarget.value?.grantId) return
  const perr = onePeriodError()
  if (perr) {
    ElMessage.error(perr)
    return
  }
  // 两个框都预填库里现值：原样提交＝不动；清空某端＝「该端不限」。所以这里不能把空串改成 undefined
  // （undefined 会被序列化成 null，后端按「这次不动这一端」处理，用户就永远清不掉生效期）。
  const from = normTime(oneFrom.value)
  const to = normTime(oneTo.value)
  onePeriodSaving.value = true
  try {
    const r = await patchUserRoleGrantPeriod(rolesTarget.value.id, onePeriodTarget.value.grantId, from, to)
    const orgText = r.orgId === 0 ? '租户全局' : orgLabelWithState(r.orgId)
    const periodMsg = !r.effectiveFrom && !r.effectiveTo
      ? '立即生效 · 长期有效'
      : `${r.effectiveFrom ? `${r.effectiveFrom} 起` : '立即生效'} · ${r.effectiveTo ? `至 ${r.effectiveTo} 止` : '长期有效'}`
    ElMessage.success(
      `已改期（只改这一条）：${r.roleName}（${r.roleCode}）· ${orgText} → ${periodMsg}，当前状态：${stateText(r.state)}（已即时生效：这个账号的下一次请求就按新权限算）`,
    )
    onePeriodVisible.value = false
    grantDetails.value = await listUserRoleGrants(rolesTarget.value.id)
    syncPeriodInputs()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    onePeriodSaving.value = false
  }
}

async function openRoles(row: User) {
  rolesTarget.value = row
  rolesVisible.value = true
  rolesLoading.value = true
  checkedRoleIds.value = []
  granted.value = []
  grantDetails.value = []
  grantOrgId.value = 0
  effFrom.value = ''
  effTo.value = ''
  try {
    const [roles, grants, candidates, details] = await Promise.all([
      listRoles(),
      listUserRoles(row.id),
      listUserOrgCandidates(row.id),
      listUserRoleGrants(row.id),
    ])
    allRoles.value = roles
    granted.value = grants
    orgCandidates.value = candidates
    grantDetails.value = details
    // 默认落在账号已有的第一个组织语境上，避免「已绑语境：X（1）」但勾选全空看着像丢了授权
    const firstBound = Array.from(new Set(grants.map((g) => g.org_id))).filter((id) => id !== 0).sort((a, b) => a - b)
    grantOrgId.value = firstBound[0] ?? 0
    syncChecked()
    syncPeriodInputs()
    moveFromOrgId.value = 0
    moveToOrgId.value = 0
    syncMoveTargets()
  } catch (e) {
    const err = e as ApiError
    ElMessage.error(err.code === 40300 ? '当前账号没有 core.role.manage，读不到角色列表' : err.message)
  } finally {
    rolesLoading.value = false
  }
}

function onGrantOrgChange() {
  syncChecked()
  syncPeriodInputs()
}

// --- 跨语境一键改绑（v4.1） ---
const moveSaving = ref(false)
/** 原语境（只列已绑的非零语境）与目标语境（候选里排除原语境） */
const moveFromOrgId = ref(0)
const moveToOrgId = ref(0)

/** 这个账号已经绑了的组织语境 id（不含 org 0：全局语境没有「搬走」的说法） */
function boundOrgIds(): number[] {
  return Array.from(new Set(granted.value.map((g) => g.org_id))).filter((id) => id !== 0).sort((a, b) => a - b)
}

/** 某语境里的角色数（下拉里显示「N 个角色」，也用于改绑提示） */
function roleCountIn(orgId: number): number {
  return granted.value.filter((g) => g.org_id === orgId).length
}

function syncMoveTargets() {
  const froms = boundOrgIds()
  if (!froms.includes(moveFromOrgId.value)) {
    moveFromOrgId.value = froms[0] ?? 0
  }
  const targets = activeCandidates().filter((o) => o.id !== moveFromOrgId.value).map((o) => o.id)
  if (!targets.includes(moveToOrgId.value)) {
    moveToOrgId.value = targets[0] ?? 0
  }
}

/** 原语境变了：目标下拉里排除它，原来选中的目标若撞上就自动顺延 */
function onMoveFromChange() {
  const targets = activeCandidates().filter((o) => o.id !== moveFromOrgId.value).map((o) => o.id)
  if (!targets.includes(moveToOrgId.value)) {
    moveToOrgId.value = targets[0] ?? 0
  }
}

async function doMove() {
  if (!rolesTarget.value) return
  if (moveFromOrgId.value === 0 || moveToOrgId.value === 0) return
  moveSaving.value = true
  try {
    const r = await moveUserRoles(rolesTarget.value.id, moveFromOrgId.value, moveToOrgId.value, [])
    const fromText = orgLabelWithState(r.fromOrgId)
    const toText = orgLabelWithState(r.toOrgId)
    const kept = r.toOrgRoleIds.length - r.movedRoleIds.length
    let msg = `已改绑：${fromText} → ${toText}，搬走 ${r.movedRoleIds.length} 个角色（已即时生效：这个账号的下一次请求就按新权限算）`
    if (kept > 0) msg += `；目标语境原有 ${kept} 个角色保留`
    if (r.remainingFromRoles > 0) msg += `；${fromText} 还剩 ${r.remainingFromRoles} 个角色未搬`
    ElMessage.success(msg)
    granted.value = await listUserRoles(rolesTarget.value.id)
    grantDetails.value = await listUserRoleGrants(rolesTarget.value.id)
    syncChecked()
    syncPeriodInputs()
    syncMoveTargets()
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    moveSaving.value = false
  }
}

async function saveRoles() {
  if (!rolesTarget.value) return
  const perr = periodError()
  if (perr) {
    ElMessage.error(perr)
    return
  }
  const from = normTime(effFrom.value) || null
  const to = normTime(effTo.value) || null
  rolesSaving.value = true
  try {
    await setUserRoles(rolesTarget.value.id, checkedRoleIds.value, grantOrgId.value, from ?? undefined, to ?? undefined)
    loadExpiring()
    const orgText = orgLabelWithState(grantOrgId.value)
    const periodMsg = !from && !to
      ? ''
      : `，生效期 ${from ? `${from} 起` : '立即生效'} · ${to ? `至 ${to} 止` : '长期有效'}`
    ElMessage.success(
      checkedRoleIds.value.length > 0
        ? `已保存：${orgText} 语境授 ${checkedRoleIds.value.length} 个角色${periodMsg}（已即时生效：这个账号的下一次请求就按新权限算）`
        : `已清空：${orgText} 语境不再有任何角色`,
    )
    // 只在当前语境覆盖，其他语境不动：刷新这份关系表，弹窗留着方便接着配别的语境
    granted.value = await listUserRoles(rolesTarget.value.id)
    grantDetails.value = await listUserRoleGrants(rolesTarget.value.id)
    syncChecked()
    syncPeriodInputs()
    syncMoveTargets()
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    rolesSaving.value = false
  }
}

function bindingText(row: User): string {
  const list = row.orgBindings ?? []
  if (list.length === 0) return '未绑定'
  return list
    .map((b) => (b.orgId === 0 ? '租户全局' : `${b.orgName ?? `#${b.orgId}`}${orgStateText(b.orgState)}`))
    .join('、')
}

// --- 删除 ---
async function remove(row: User) {
  try {
    await ElMessageBox.confirm(`确定删除账号「${row.username}」？逻辑删除，同名可重建。`, '确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteUser(row.id)
    ElMessage.success('已删除')
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  }
}

/**
 * v5.2 强踢：让这个账号**当前持有的 token**立刻失效（下一次请求 401 → 前端跳登录）。
 * 与「改授权」的分工写清楚：改授权是「权限变了、人还登着」（即时生效，不用踢）；
 * 踢下线是「这个会话不该留着」（离职 / 手机丢了 / 外包到期）。运营照场景选。
 */
async function revoke(row: User) {
  try {
    await ElMessageBox.confirm(
      `让账号「${row.username}」当前的登录立刻失效？它下一次请求会被拒（401），前端自动跳回登录页。` +
        '授权不会被改动；它重新登录后按最新授权拿权限。',
      '踢下线',
      { type: 'warning', confirmButtonText: '踢下线' },
    )
  } catch {
    return
  }
  try {
    const r = await revokeUserTokens(row.id)
    ElMessage.success(`已踢下线：${row.username}（token 版本 ${r.tokenVersion}），它下一次请求回 401`)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  }
}

// --- v5.1 授权到期台账（只读）：已过期 + 7 天内到期 -------------------------------------------------
// 状态是服务端按「现在」派生的，不做定时改写；这里只负责「让人看得见」——到期不是等某人不能干活了才发现。
const expiring = ref<GrantExpiringResult | null>(null)
const expiringVisible = ref(false)
const expiringLoading = ref(false)

const expiringNotice = computed(() => {
  const e = expiring.value
  if (!e || e.total === 0) return ''
  const bits: string[] = []
  if (e.expiredCount > 0) bits.push(`${e.expiredCount} 条已过期`)
  if (e.expiringCount > 0) bits.push(`${e.expiringCount} 条 ${e.days} 天内到期`)
  if (e.futureCount > 0) bits.push(`${e.futureCount} 条未开始但结束日已很近`)
  return `授权到期提醒：有 ${bits.join('、')}。已过期的授权此刻不授权限、也不给数据范围，但行还挂在账号上。`
})

function expiringStateText(state: string) {
  return state === 'EXPIRED' ? '已过期' : state === 'FUTURE' ? '未开始' : '生效中'
}

function daysLeftText(days: number) {
  if (days === 0) return '今天到期'
  return days > 0 ? `还剩 ${days} 天` : `已过 ${-days} 天`
}

async function loadExpiring() {
  expiringLoading.value = true
  try {
    expiring.value = await listExpiringGrants(7)
  } catch {
    // 台账只是提醒：接口失败（无权限/网络）不能打断账号页本身的加载
    expiring.value = null
  } finally {
    expiringLoading.value = false
  }
}

function openExpiring() {
  expiringVisible.value = true
  loadExpiring()
}

function openRolesFromExpiring(row: { userId: number; username: string; realName?: string | null }) {
  expiringVisible.value = false
  openRoles({ id: row.userId, username: row.username, realName: row.realName ?? '' } as unknown as User)
}

onMounted(() => {
  load()
  loadExpiring()
})
</script>

<template>
  <div class="ky-page">
    <div
      v-if="expiringNotice"
      class="ky-warn ky-hint"
      style="display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px"
    >
      <span>{{ expiringNotice }}</span>
      <el-button size="small" type="primary" plain :loading="expiringLoading" @click="openExpiring">看清单</el-button>
    </div>
    <div class="ky-toolbar">
      <h2 class="ky-title" style="margin: 0">账号管理</h2>
      <el-input
        v-model="keyword"
        placeholder="用户名或姓名"
        clearable
        style="width: 220px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-button type="primary" plain @click="search">查询</el-button>
      <el-button type="primary" @click="openCreate">新建账号</el-button>
    </div>

    <div class="ky-card">
      <el-table v-loading="loading" :data="rows" row-key="id" stripe>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="username" label="用户名" min-width="130" />
        <el-table-column prop="realName" label="姓名" min-width="110" />
        <el-table-column label="类型" width="90">
          <template #default="{ row }">
            {{ USER_TYPES.find((t) => t.value === row.userType)?.label ?? row.userType }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'" effect="plain">
              {{ row.status === 1 ? '正常' : '禁用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="phone" label="手机" min-width="120" />
        <el-table-column label="班组" min-width="120">
          <template #default="{ row }">
            <el-tag v-if="row.teamName" size="small" disable-transitions>{{ row.teamName }}</el-tag>
            <span v-else class="ky-muted">未编班组</span>
          </template>
        </el-table-column>
        <el-table-column label="绑定组织" min-width="180">
          <template #default="{ row }">
            <span :class="{ 'ky-muted': !row.orgBindings || row.orgBindings.length === 0 }">{{ bindingText(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" min-width="150">
          <template #default="{ row }">{{ (row.createdAt ?? '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="primary" @click="openRoles(row)">授权</el-button>
            <el-button link type="warning" @click="revoke(row)">踢下线</el-button>
            <el-button link type="danger" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="ky-pager">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="size"
          :total="total"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next"
          @current-change="load"
          @size-change="search"
        />
      </div>
    </div>

    <!-- 新建 -->
    <el-dialog v-model="createVisible" title="新建账号" width="480px">
      <el-form label-width="88px">
        <el-form-item label="用户名" required>
          <el-input v-model="createForm.username" placeholder="3–64 位字母/数字/_.-" />
        </el-form-item>
        <el-form-item label="初始密码" required>
          <el-input v-model="createForm.password" type="password" show-password placeholder="至少 8 位，存 BCrypt" />
        </el-form-item>
        <el-form-item label="姓名" required>
          <el-input v-model="createForm.realName" placeholder="真实姓名" />
        </el-form-item>
        <el-form-item label="类型">
          <el-select v-model="createForm.userType" style="width: 100%">
            <el-option v-for="t in USER_TYPES" :key="t.value" :label="t.label" :value="t.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="手机">
          <el-input v-model="createForm.phone" placeholder="选填" />
        </el-form-item>
        <el-form-item label="班组">
          <el-input v-model="createForm.teamName" maxlength="32" placeholder="选填，如 早班组；留空=未编班组" />
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="createForm.status">
            <el-radio :value="1">正常</el-radio>
            <el-radio :value="0">禁用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 编辑 -->
    <el-dialog v-model="editVisible" title="编辑账号" width="480px">
      <el-form label-width="88px">
        <el-form-item label="姓名">
          <el-input v-model="editForm.realName" />
        </el-form-item>
        <el-form-item label="手机">
          <el-input v-model="editForm.phone" />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="editForm.email" />
        </el-form-item>
        <el-form-item label="班组">
          <el-input v-model="editForm.teamName" maxlength="32" placeholder="留空=未编班组；清空即取消编组" />
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="editForm.status">
            <el-radio :value="1">正常</el-radio>
            <el-radio :value="0">禁用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <div class="ky-muted" style="font-size: 13px">用户名不可改；要改名请删号重建。</div>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 授权（组织语境） -->
    <el-dialog v-model="rolesVisible" title="角色授权（按组织语境）" width="540px">
      <div v-loading="rolesLoading">
        <div class="ky-muted" style="margin-bottom: 12px">
          角色绑在某个组织语境下：选「租户全局（org 0）」＝全院账号；选院区＝这个账号在该院区担任这些角色，
          角色的 ORG/SELF 范围就按该院区算。保存只覆盖当前语境，其他语境不动。
        </div>
        <el-form label-width="88px">
          <el-form-item label="组织语境">
            <el-select v-model="grantOrgId" style="width: 100%" @change="onGrantOrgChange">
              <el-option label="租户全局（org 0）" :value="0" />
              <el-option
                v-for="o in orgCandidates"
                :key="o.id"
                :label="`${o.name}（${o.type} #${o.id}）${orgStateText(o.state)}`"
                :value="o.id"
              />
            </el-select>
          </el-form-item>
        </el-form>
        <div class="ky-muted" style="margin: 4px 0 10px">已绑语境：{{ boundSummary() }}</div>
        <el-checkbox-group v-model="checkedRoleIds">
          <div v-for="r in allRoles" :key="r.id" class="ky-role-line">
            <el-checkbox :value="r.id">
              <span>{{ r.name }}</span>
              <span class="ky-muted">（{{ r.code }} · {{ r.dataScopeType }}）</span>
            </el-checkbox>
          </div>
        </el-checkbox-group>
        <div v-if="!rolesLoading && allRoles.length === 0" class="ky-muted">没有可选角色（先去角色管理建）。</div>
        <div v-if="!rolesLoading && checkedRoleIds.length === 0" class="ky-muted" style="margin-top: 6px">
          当前语境一个角色都不勾＝把这个账号在该语境的授权清空。
        </div>

        <div v-if="!rolesLoading" class="ky-grant-box">
          <div class="ky-grant-title">授权明细（谁给的、授予时间、生效期、此刻是否生效）</div>
          <div class="ky-muted" style="margin: 2px 0 8px">
            生效期左侧含、右侧不含；两端都不填＝立即可用且长期有效。
            不在生效期的授权行仍然留着（能在这里看到），但不计入权限点、也不产生数据范围。
          </div>
          <div v-for="g in grantDetails" :key="`${g.orgId}-${g.roleId}`" class="ky-grant-line">
            <span>{{ g.roleName }}（{{ g.roleCode }} · {{ g.scopeType }}）</span>
            <span class="ky-muted"> · {{ g.orgId === 0 ? '租户全局' : (`${g.orgName ?? '#' + g.orgId}${orgStateText(g.orgState)}`) }}</span>
            <div class="ky-muted">
              来源：{{ sourceText(g.grantSource) }} · 授予：{{ g.grantedAt ?? '未知' }} · 生效期：{{ periodText(g) }} ·
              状态：{{ stateText(g.state) }}
              <el-button link type="primary" style="margin-left: 6px" @click="openOnePeriod(g)">改期</el-button>
            </div>
          </div>
          <div v-if="grantDetails.length === 0" class="ky-muted">该账号还没有任何授权。</div>
          <div v-if="inactiveCount() > 0" class="ky-warn-line">
            有 {{ inactiveCount() }} 条授权不在生效期（已过期或未开始）：它们此刻既不授权限、也不给数据范围，
            但授权行仍在——要彻底撤销请在上面的语境里取消勾选后保存。
          </div>
          <div v-if="deadOrgCount() > 0" class="ky-warn-line">
            有 {{ deadOrgCount() }} 个语境已被删除或停用（上面明细里带「已删除 / 已停用」）：授权行还留着，
            但这个语境已经不能再用了。要清掉它，把「组织语境」切到它、取消全部勾选后保存；要保留角色只换地方，用下面的「改绑」。
          </div>
        </div>

        <div v-if="!rolesLoading" class="ky-period-box">
          <div class="ky-grant-title">生效期（保存当前语境时写入）</div>
          <div class="ky-muted" style="margin: 2px 0 8px">
            这两个值会整批写到当前语境的全部授权行（替换原有生效期，不是逐条改）；换语境配置就切「组织语境」再填。
            留空＝该端不限；两端都空＝立即生效且长期有效。格式如 2026-12-28 09:00，也接受 2026-12-28T09:00。
          </div>
          <el-form label-width="130px">
            <el-form-item label="生效期开始（含）">
              <el-input v-model="effFrom" placeholder="2026-12-28 09:00（留空＝立即生效）" clearable />
            </el-form-item>
            <el-form-item label="生效期结束（不含）">
              <el-input v-model="effTo" placeholder="2027-03-28 09:00（留空＝长期有效）" clearable />
            </el-form-item>
          </el-form>
          <el-button link type="primary" @click="clearPeriod">清空生效期（改成立即生效 · 长期有效）</el-button>
        </div>

        <div v-if="!rolesLoading && boundOrgIds().length > 0 && activeCandidates().length > 1" class="ky-move-box">
          <div class="ky-move-title">改绑（把整个语境的角色挪到另一个机构/院区）</div>
          <div class="ky-muted" style="margin: 2px 0 8px">
            一个事务里「清源语境 + 并入目标语境」，不会只搬个别角色；目标语境已有的角色保留（并集）。
            要把账号变回全院账号，请用上面的「保存当前语境」清空该语境——改绑不能搬去 org 0。
          </div>
          <el-form label-width="80px">
            <el-form-item label="原语境">
              <el-select v-model="moveFromOrgId" style="width: 100%" @change="onMoveFromChange">
                <el-option
                  v-for="id in boundOrgIds()"
                  :key="id"
                  :label="`${orgLabelWithState(id)}（${roleCountIn(id)} 个角色）`"
                  :value="id"
                />
              </el-select>
            </el-form-item>
            <el-form-item label="目标语境">
              <el-select v-model="moveToOrgId" style="width: 100%">
                <el-option
                  v-for="o in activeCandidates().filter((x) => x.id !== moveFromOrgId)"
                  :key="o.id"
                  :label="`${o.name}（${o.type} #${o.id}）`"
                  :value="o.id"
                />
              </el-select>
            </el-form-item>
          </el-form>
          <el-button
            type="warning"
            :loading="moveSaving"
            :disabled="moveFromOrgId === 0 || moveToOrgId === 0"
            @click="doMove"
          >
            一键改绑（搬走原语境全部角色）
          </el-button>
        </div>
      </div>
      <template #footer>
        <el-button @click="rolesVisible = false">关闭</el-button>
        <el-button type="primary" :loading="rolesSaving" @click="saveRoles">保存当前语境</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="onePeriodVisible" title="改这一条授权的生效期" width="460px" append-to-body>
      <div v-if="onePeriodTarget" class="ky-muted" style="margin-bottom: 10px">
        只改这一行：{{ onePeriodTarget.roleName }}（{{ onePeriodTarget.roleCode }}）·
        {{ onePeriodTarget.orgId === 0 ? '租户全局' : `${onePeriodTarget.orgName ?? '#' + onePeriodTarget.orgId}${orgStateText(onePeriodTarget.orgState)}` }}。
        同一个语境的其它授权行不受影响。生效期左侧含、右侧不含；两端都留空＝立即生效且长期有效。
      </div>
      <el-form label-width="130px">
        <el-form-item label="生效期开始（含）">
          <el-input v-model="oneFrom" placeholder="2026-12-28 09:00（留空＝立即生效）" clearable />
        </el-form-item>
        <el-form-item label="生效期结束（不含）">
          <el-input v-model="oneTo" placeholder="2027-03-28 09:00（留空＝长期有效）" clearable />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="onePeriodVisible = false">取消</el-button>
        <el-button type="primary" :loading="onePeriodSaving" @click="saveOnePeriod">保存这一条</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="expiringVisible"
      :title="expiring ? `授权的到期台账（${expiring.total} 条）` : '授权的到期台账'"
      width="780px"
    >
      <div v-if="expiring">
        <div class="ky-muted ky-hint" style="margin-bottom: 10px">{{ expiring.note }}</div>
        <el-descriptions :column="3" border size="small" style="margin-bottom: 10px">
          <el-descriptions-item label="台账时刻">{{ expiring.now }}</el-descriptions-item>
          <el-descriptions-item label="提前量">{{ expiring.days }} 天（窗口到 {{ expiring.windowEnd }}）</el-descriptions-item>
          <el-descriptions-item label="已过期 / 即将到期 / 未开始">
            {{ expiring.expiredCount }} / {{ expiring.expiringCount }} / {{ expiring.futureCount }}
          </el-descriptions-item>
        </el-descriptions>
        <el-table v-loading="expiringLoading" :data="expiring.grants" size="small" max-height="380">
          <el-table-column label="账号" min-width="130">
            <template #default="{ row }">
              {{ row.username }}<span v-if="row.realName">（{{ row.realName }}）</span>
            </template>
          </el-table-column>
          <el-table-column label="角色" min-width="140">
            <template #default="{ row }">
              {{ row.roleName }}
              <div class="ky-muted ky-short">{{ row.roleCode }}</div>
            </template>
          </el-table-column>
          <el-table-column label="语境" min-width="150">
            <template #default="{ row }">
              {{ row.orgId === 0 ? '全租户' : (row.orgName ?? `#${row.orgId}`) }}
            </template>
          </el-table-column>
          <el-table-column label="到期时间" min-width="150">
            <template #default="{ row }">{{ row.effectiveTo ?? '长期有效' }}</template>
          </el-table-column>
          <el-table-column label="状态" width="110">
            <template #default="{ row }">
              <el-tag
                :type="row.state === 'EXPIRED' ? 'danger' : row.state === 'FUTURE' ? 'info' : 'warning'"
                effect="plain"
              >
                {{ expiringStateText(row.state) }}
              </el-tag>
              <div class="ky-muted ky-short">{{ daysLeftText(row.daysLeft) }}</div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link type="primary" @click="openRolesFromExpiring(row)">去处理</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div v-if="expiring.truncated" class="ky-warn ky-hint" style="margin-top: 8px">
          台账只列前 200 条：先处理最前面的，再点「刷新」看下一批。
        </div>
      </div>
      <template #footer>
        <el-button :loading="expiringLoading" @click="loadExpiring">刷新</el-button>
        <el-button type="primary" @click="expiringVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ky-pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}

.ky-role-line {
  padding: 4px 0;
}

.ky-move-box {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--el-border-color);
}

.ky-grant-box {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--el-border-color);
}

/* v4.3 生效期编辑块：紧跟在明细之后，共用同一条分隔线以上的视觉归属 */
.ky-period-box {
  margin-top: 12px;
}

.ky-grant-title {
  font-weight: 600;
  margin-bottom: 2px;
}

.ky-grant-line {
  padding: 4px 0;
  line-height: 1.6;
}

.ky-warn-line {
  margin-top: 6px;
  color: var(--el-color-warning);
}

.ky-move-title {
  font-weight: 600;
  margin-bottom: 2px;
}
</style>
