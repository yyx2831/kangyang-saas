<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import {
  platformCreateTenant,
  platformDeleteOverride,
  platformGetBrand,
  platformListFeatures,
  platformListPlans,
  platformListTenants,
  platformTenantEntitlements,
  platformTenantPlanImpact,
  platformPreviewBrand,
  platformUpdateBrand,
  platformUpdateSubscription,
  platformUpdateTenantStatus,
  platformUpsertOverride,
} from '../api'
import { ApiError } from '../api/http'
import type {
  BrandConfig,
  BrandCssVars,
  BrandPreview,
  BrandUpdateCmd,
  FeatureRow,
  OverrideUpsertPayload,
  PlanImpact,
  PlanRow,
  SubscriptionUpdatePayload,
  TenantCreatePayload,
  TenantCreateResult,
  TenantCacheScope,
  TenantEntitlements,
  TenantOverride,
  TenantRow,
  TenantStatusFilter,
} from '../api/types'

const loading = ref(false)
const rows = ref<TenantRow[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(10)
const keyword = ref('')
/** 筛选值留空 = 全部；0/1/2 是接口认的整数，不发 '0' 字符串 */
const statusFilter = ref<TenantStatusFilter>('')

async function load() {
  loading.value = true
  try {
    const result = await platformListTenants({
      page: page.value,
      size: size.value,
      keyword: keyword.value || undefined,
      status: statusFilter.value === '' ? undefined : statusFilter.value,
    })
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

const STATUS_TAG: Record<number, { type: 'success' | 'info' | 'warning'; text: string }> = {
  1: { type: 'success', text: '正常' },
  0: { type: 'info', text: '停用' },
  2: { type: 'warning', text: '过期' },
}

function statusTag(status: number) {
  return STATUS_TAG[status] ?? { type: 'info' as const, text: String(status) }
}

/** 停用会直接断掉该机构所有人的登录，必须在确认框里把后果说清 */
const STATUS_EFFECT: Record<number, string> = {  0: '停用后，该机构所有账号登录会被 403 拒绝（提示「已停用」），业务数据不动。',
  1: '启用后，该机构账号恢复登录。',
  2: '标记过期后，该机构所有账号登录会被 403 拒绝（提示「服务已到期」）。',
}

const changing = ref<number | null>(null)

async function changeStatus(row: TenantRow, status: 0 | 1 | 2) {
  try {
    await ElMessageBox.confirm(`${STATUS_EFFECT[status]}确定把「${row.name}」改为${statusTag(status).text}？`, '变更租户状态', {
      type: status === 1 ? 'info' : 'warning',
      confirmButtonText: '确定变更',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  changing.value = row.id
  try {
    const result = await platformUpdateTenantStatus(row.id, { status, remark: `平台运营改为${statusTag(status).text}` })
    ElMessage.success(`「${result.name}」：${statusTag(result.previousStatus).text} → ${statusTag(result.status).text}`)
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    changing.value = null
  }
}

// --- 开通租户 ---
/** 默认套餐 PRO：开通后「建档 → 评估 → 派单 → 护理员执行」这条主线要能立刻跑通 */
const EMPTY_FORM = (): TenantCreatePayload => ({
  code: '',
  name: '',
  shortName: '',
  type: 'ORG',
  expireAt: '',
  adminUsername: 'admin',
  adminRealName: '机构管理员',
  adminPassword: '',
  planCode: 'PRO',
})

const createVisible = ref(false)
const creating = ref(false)
const createForm = ref<TenantCreatePayload>(EMPTY_FORM())
const createFormRef = ref<FormInstance>()

/** 套餐目录（/platform/plans）：表单下拉与「选了这档包含什么」的唯一来源，不在前端写死功能列表 */
const plans = ref<PlanRow[]>([])
const planLoading = ref(false)
const selectedPlan = computed(() => plans.value.find((p) => p.code === createForm.value.planCode))
/** 有没有照护能力，直接决定「开通完能不能派单」，一句人话提示比列 4 个功能码有用 */
const selectedPlanHasCare = computed(() =>
  (selectedPlan.value?.features ?? []).some((f) => f.code === 'data.care.manage'),
)

async function loadPlans() {
  if (plans.value.length > 0 || planLoading.value) return
  planLoading.value = true
  try {
    plans.value = await platformListPlans()
  } catch (e) {
    ElMessage.error(`套餐目录加载失败：${(e as ApiError).message}`)
  } finally {
    planLoading.value = false
  }
}

const createRules: FormRules = {
  code: [
    { required: true, message: '租户编码不能为空', trigger: 'blur' },
    {
      pattern: /^[A-Z][A-Z0-9_]{1,63}$/,
      message: '大写字母开头，只能含大写字母、数字、下划线，2–64 位（例：XINAN_01）',
      trigger: 'blur',
    },
  ],
  name: [
    { required: true, message: '机构名称不能为空', trigger: 'blur' },
    { max: 128, message: '机构名称最多 128 字', trigger: 'blur' },
  ],
  adminUsername: [
    { pattern: /^[a-zA-Z0-9_.-]{3,64}$/, message: '字母数字和 _.- ，3–64 位', trigger: 'blur' },
  ],
  adminPassword: [
    { min: 8, max: 64, message: '留空则自动生成 12 位随机密码；填的话至少 8 位', trigger: 'blur' },
  ],
}

async function openCreate() {
  createForm.value = EMPTY_FORM()
  createVisible.value = true
  loadPlans()
  // dialog 是懒渲染的，等 DOM 出来再清上一次的校验红字
  await nextTick()
  createFormRef.value?.clearValidate()
}

const created = ref<TenantCreateResult | null>(null)
const resultVisible = ref(false)

async function submitCreate() {
  const form = createFormRef.value
  if (!form) return
  const valid = await form.validate().catch(() => false)
  if (!valid) return
  const f = createForm.value
  const payload: TenantCreatePayload = { code: f.code.trim(), name: f.name.trim(), type: f.type }
  if (f.planCode) payload.planCode = f.planCode
  if (f.shortName?.trim()) payload.shortName = f.shortName.trim()
  if (f.expireAt) payload.expireAt = f.expireAt
  if (f.adminUsername?.trim()) payload.adminUsername = f.adminUsername.trim()
  if (f.adminRealName?.trim()) payload.adminRealName = f.adminRealName.trim()
  if (f.adminPassword) payload.adminPassword = f.adminPassword

  creating.value = true
  try {
    created.value = await platformCreateTenant(payload)
    createVisible.value = false
    resultVisible.value = true
    ElMessage.success(`租户「${created.value.tenant.name}」已开通`)
    search()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    creating.value = false
  }
}

async function copyPassword() {
  const pwd = created.value?.admin.initialPassword
  if (!pwd) return
  try {
    await navigator.clipboard.writeText(pwd)
    ElMessage.success('初始密码已复制到剪贴板')
  } catch {
    ElMessage.warning('浏览器不允许写剪贴板，请手动选中密码复制')
  }
}

function closeResult() {
  resultVisible.value = false
  // 明文密码只在本次弹窗里，关掉就彻底没了；列表刷新后只剩下哈希
  created.value = null
}

// --- 套餐与权益（v3.1）：换档 / 续约 / 单项覆盖 -------------------------------------------------
// 权益改动走同一套口径：套餐功能 ∪ 授予 − 收敛。这里不做前端本地计算，一律读服务端快照，
// 否则页面显示和拦截器实际放行会对不上（这是最容易骗自己的地方）。
const entVisible = ref(false)
const entLoading = ref(false)
const entSaving = ref(false)
const entTenant = ref<TenantRow | null>(null)
const entitlements = ref<TenantEntitlements | null>(null)
const features = ref<FeatureRow[]>([])
const subForm = ref<{ planCode: string; extendTo: string }>({ planCode: '', extendTo: '' })
const ovForm = ref<{ featureCode: string; enabled: boolean; expireAt: string; reason: string }>({
  featureCode: '',
  enabled: true,
  expireAt: '',
  reason: '',
})

async function loadEntitlements(id: number) {
  entitlements.value = await platformTenantEntitlements(id)
}

// --- v5.4 缓存观测（只读）：服务端在「取快照之前」记录本实例条目状态，四种状态都翻成人话 ----------
// MISS/HIT/STALE/EXPIRED 讲的是「打开弹窗之前」，之后服务端已按最新代际号取过快照，
// 所以这里不会把「落后」说成「还没生效」——落后恰恰说明已经被重算了。
const CACHE_STATE_TEXT: Record<string, string> = {
  MISS: '没算过（本实例第一次取这份权益，打开时就现算）',
  HIT: '命中（条目里的代际号与库里一致）',
  STALE: '落后（库里的代际号更新了，打开时已重算）',
  EXPIRED: '已过期（TTL 到点，打开时已重算）',
}

function cacheStateText(c: TenantEntitlements['cache']): string {
  const state = c?.entitlement?.state
  return state ? (CACHE_STATE_TEXT[state] ?? state) : '—'
}

function entCacheText(c: TenantEntitlements['cache']): string {
  const e = c?.entitlement
  if (!e) {
    return '—'
  }
  if (e.state === 'MISS') {
    return `未缓存（TTL ${e.ttlSeconds} 秒）`
  }
  if (e.state === 'EXPIRED') {
    return `已过期（TTL ${e.ttlSeconds} 秒）`
  }
  const sec = Math.round((e.ttlLeftMs ?? 0) / 100) / 10
  return `剩余约 ${sec} 秒（TTL ${e.ttlSeconds} 秒）`
}

/** 条目摘要：entries 里可能混着「已过期但还没被清掉」的条目，用有效/已过期/落后三个数讲清，别让「1 条（未过期 0）」这种话被读屏念歪 */
function entrySummary(s?: TenantCacheScope | null): string {
  if (!s) {
    return '—'
  }
  const n = s.entries ?? 0
  if (n === 0) {
    return '0 条（本实例还没算过）'
  }
  const expired = n - (s.live ?? 0)
  return `${n} 条（有效 ${s.live ?? 0}，已过期 ${expired}，落后 ${s.stale ?? 0}）`
}

/** 平台通道的条目不分租户，单独按 platform* 三个字段讲 */
function platformSummary(s?: TenantCacheScope | null): string {
  if (!s) {
    return '—'
  }
  const n = s.platformEntries ?? 0
  if (n === 0) {
    return '0 条'
  }
  const expired = n - (s.platformLive ?? 0)
  return `${n} 条（有效 ${s.platformLive ?? 0}，已过期 ${expired}，落后 ${s.platformStale ?? 0}）`
}

/** 代际号：服务端用 -1 表示「没有条目」，这里统一显示破折号，别把 -1 摆到运营眼前 */
function epochText(n?: number | null): string {
  return n === null || n === undefined || n < 0 ? '—' : String(n)
}

async function openEntitlements(row: TenantRow) {
  entTenant.value = row
  entVisible.value = true
  entLoading.value = true
  try {
    await Promise.all([loadPlans(), (async () => (features.value = await platformListFeatures()))()])
    await loadEntitlements(row.id)
    subForm.value = { planCode: entitlements.value?.planCode ?? '', extendTo: '' }
    ovForm.value = { featureCode: '', enabled: true, expireAt: '', reason: '' }
  } catch (e) {
    ElMessage.error(`权益加载失败：${(e as ApiError).message}`)
  } finally {
    entLoading.value = false
  }
}

// --- v5.1 换档影响预览（只读）：降档前先看清「会掉哪些功能、谁的授权行落在那上面」 -------------
// 服务端算、服务端回：前端不重算功能集，否则「预览说掉 4 个、真换完提示掉 3 个」这种账最难查。
const impact = ref<PlanImpact | null>(null)
const impactLoading = ref(false)

const IMPACT_DIRECTION_TEXT: Record<string, string> = {
  DOWNGRADE: '降档',
  UPGRADE: '升级',
  MIXED: '升降混合',
  SAME: '同档（功能集不变）',
}

function directionText(d: string) {
  return IMPACT_DIRECTION_TEXT[d] ?? d
}

function grantStateText(state: string) {
  return state === 'EXPIRED' ? '已过期' : state === 'FUTURE' ? '未开始' : '生效中'
}

function periodText(from?: string | null, to?: string | null) {
  if (!from && !to) return '立即生效 · 长期有效'
  return `${from ? `${from} 起` : '立即生效'} · ${to ? `至 ${to} 止` : '长期有效'}`
}

function clearImpact() {
  impact.value = null
}

async function previewImpact() {
  const id = entTenant.value?.id
  if (!id) return
  const target = subForm.value.planCode
  if (!target) {
    ElMessage.warning('先选一档目标套餐，再看影响')
    return
  }
  impactLoading.value = true
  try {
    impact.value = await platformTenantPlanImpact(id, target)
  } catch (e) {
    ElMessage.error(`预览失败：${(e as ApiError).message}`)
  } finally {
    impactLoading.value = false
  }
}

async function saveSubscription() {
  const id = entTenant.value?.id
  if (!id) return
  const payload: SubscriptionUpdatePayload = {}
  // 只有「和当前不一样」才提交换档：否则一次续约也会顺手把套餐再写一遍，日志里看不出本意
  if (subForm.value.planCode && subForm.value.planCode !== entitlements.value?.planCode) {
    payload.planCode = subForm.value.planCode
  }
  if (subForm.value.extendTo) {
    payload.extendTo = subForm.value.extendTo
  }
  if (!payload.planCode && !payload.extendTo) {
    ElMessage.warning('没有要提交的变更：换套餐请选不同的一档，续约请填新的到期日')
    return
  }
  entSaving.value = true
  try {
    const res = await platformUpdateSubscription(id, payload)
    const changedImpact = res.impact ?? null
    clearImpact()
    await loadEntitlements(id)
    await load()
    const parts: string[] = []
    if (payload.planCode) parts.push(`套餐 ${res.previousPlanCode ?? '—'} → ${res.subscription.planCode}`)
    if (payload.extendTo) parts.push(`到期日顺延到 ${res.subscription.endAt ?? '未设置'}`)
    if (changedImpact && changedImpact.direction !== 'UPGRADE' && changedImpact.direction !== 'SAME') {
      parts.push(
        `换档影响：${changedImpact.summary.lostFeatureCount} 个功能失效、${changedImpact.summary.affectedGrantCount} 条授权行受影响（授权行一条未改动，只是功能不再可用）`,
      )
    }
    ElMessage.success(`已更新：${parts.join('；')}（下一个请求立即生效）`)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    entSaving.value = false
  }
}

async function addOverride() {
  const id = entTenant.value?.id
  if (!id) return
  if (!ovForm.value.featureCode) {
    ElMessage.warning('先选一项功能')
    return
  }
  const payload: OverrideUpsertPayload = {
    featureCode: ovForm.value.featureCode,
    enabled: ovForm.value.enabled,
  }
  if (ovForm.value.expireAt) payload.expireAt = ovForm.value.expireAt
  if (ovForm.value.reason.trim()) payload.reason = ovForm.value.reason.trim()
  entSaving.value = true
  try {
    entitlements.value = await platformUpsertOverride(id, payload)
    const label = payload.enabled ? '额外授予' : '显式收敛'
    ElMessage.success(`已${label} ${payload.featureCode}；当前可用 ${entitlements.value.featureCount} 项`)
    ovForm.value = { featureCode: '', enabled: true, expireAt: '', reason: '' }
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    entSaving.value = false
  }
}

async function removeOverride(o: TenantOverride) {
  const id = entTenant.value?.id
  if (!id) return
  try {
    await ElMessageBox.confirm(
      `撤销后「${o.featureName}」会回到套餐本身的状态（套餐里有就放行，没有就挡住）。历史记录软删保留。`,
      '撤销权益覆盖',
      { type: 'warning', confirmButtonText: '撤销', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  entSaving.value = true
  try {
    const res = await platformDeleteOverride(id, o.id)
    entitlements.value = res
    ElMessage.success(`已撤销；当前可用 ${res.featureCount} 项`)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    entSaving.value = false
  }
}

// --- 品牌配置（T1.4）：改名称/主色/登录页文案，保存后各端「下一个请求」即生效，不发版不会话 ---
const brandVisible = ref(false)
const brandLoading = ref(false)
const brandSaving = ref(false)
const brandPreviewing = ref(false)
const brandTenant = ref<TenantRow | null>(null)
const brandCfg = ref<BrandConfig | null>(null)
const brandPreview = ref<BrandPreview | null>(null)
const brandPrimary = ref('#2F6FED')
const brandName = ref('')
const brandWelcome = ref('')
const brandSubtitle = ref('')
const brandPreset = ref<NonNullable<BrandCssVars['preset']>>('WARM_DAWN')
const brandDarkMode = ref<NonNullable<BrandCssVars['darkMode']>>('LIGHT')
const brandLogoUrl = ref('')
const brandFaviconUrl = ref('')
/** 主色对白底的比值由服务端按 WCAG 公式算，前端只展示结论、不复算——同一件事不能有两套账 */
const PRIMARY_FLOOR = 4.5
const BRAND_PRESETS: { label: string; value: NonNullable<BrandCssVars['preset']> }[] = [
  { label: '暖阳（默认）', value: 'WARM_DAWN' },
  { label: '竹青', value: 'BAMBOO' },
  { label: '海蓝', value: 'OCEAN' },
  { label: '高对比', value: 'HIGH_CONTRAST' },
  { label: '午夜', value: 'MIDNIGHT' },
  { label: '自定义', value: 'CUSTOM' },
]
const brandRatioText = computed(() => {
  const v = brandPreview.value?.validation
  if (!v) return '未预览'
  return `${v.contrastRatio.toFixed(2)}:1（底线 ${PRIMARY_FLOOR}:1）`
})

async function openBrand(row: TenantRow) {
  brandTenant.value = row
  brandVisible.value = true
  brandPreview.value = null
  brandLoading.value = true
  try {
    const cfg = await platformGetBrand(row.id)
    brandCfg.value = cfg
    brandName.value = cfg.platformName
    brandPrimary.value = cfg.colors.primary
    brandLogoUrl.value = cfg.logoUrl ?? ''
    brandFaviconUrl.value = cfg.faviconUrl ?? ''
    brandWelcome.value = cfg.login.welcomeText ?? ''
    brandSubtitle.value = cfg.login.subtitle ?? ''
    brandPreset.value = cfg.cssVars.preset ?? 'WARM_DAWN'
    brandDarkMode.value = cfg.cssVars.darkMode ?? 'LIGHT'
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    brandLoading.value = false
  }
}

function brandCommand(): BrandUpdateCmd {
  const cfg = brandCfg.value
  const base: BrandUpdateCmd = {
    platformName: brandName.value.trim(),
    colors: { primary: brandPrimary.value },
    logoUrl: brandLogoUrl.value.trim() || null,
    faviconUrl: brandFaviconUrl.value.trim() || null,
    cssVars: { ...(cfg?.cssVars ?? {}), preset: brandPreset.value, darkMode: brandDarkMode.value },
    login: { ...(cfg?.login ?? {}), welcomeText: brandWelcome.value.trim(), subtitle: brandSubtitle.value.trim() },
  }
  return base
}

/** 取色器可能回 null（清空），此时保留原值——主色不允许被“清空”成空串 */
function onPrimaryPick(v: string | null) {
  if (v) brandPrimary.value = v.toUpperCase()
}

/** 前端只挡「明显填错」（空名称、非 hex）；对比度这类服务端裁决的一律不在这里预判 */
function brandGuard(): BrandUpdateCmd | null {
  const cmd = brandCommand()
  if (!cmd.platformName) {
    ElMessage.warning('平台名称不能为空')
    return null
  }
  if (!/^#[0-9A-Fa-f]{6}$/.test(brandPrimary.value)) {
    ElMessage.warning('主色要写成 #RRGGBB 六位十六进制')
    return null
  }
  return cmd
}

async function runPreview() {
  const id = brandTenant.value?.id
  if (!id) return
  const cmd = brandGuard()
  if (!cmd) return
  brandPreviewing.value = true
  try {
    brandPreview.value = await platformPreviewBrand(id, cmd)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    brandPreviewing.value = false
  }
}

async function saveBrand() {
  const id = brandTenant.value?.id
  if (!id) return
  const cmd = brandGuard()
  if (!cmd) return
  brandSaving.value = true
  try {
    const res = await platformUpdateBrand(id, cmd)
    brandCfg.value = res.config
    brandName.value = res.config.platformName
    brandPrimary.value = res.config.colors.primary
    brandLogoUrl.value = res.config.logoUrl ?? ''
    brandFaviconUrl.value = res.config.faviconUrl ?? ''
    brandWelcome.value = res.config.login.welcomeText ?? ''
    brandSubtitle.value = res.config.login.subtitle ?? ''
    brandPreset.value = res.config.cssVars.preset ?? 'WARM_DAWN'
    brandDarkMode.value = res.config.cssVars.darkMode ?? 'LIGHT'
    brandPreview.value = { package: res.config, validation: res.validation, note: res.note }
    const tail = res.validation.fallbackApplied ? '；主色对比度不足，服务端已回退到上一合规色' : ''
    ElMessage.success(`已保存（版本 ${res.config.themeVersion}）${tail}；各端下一个请求即生效`)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    brandSaving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="ky-page">
    <div class="ky-toolbar">
      <h2 class="ky-title" style="margin: 0">租户管理</h2>
      <el-input
        v-model="keyword"
        placeholder="编码 / 名称"
        clearable
        style="width: 200px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width: 130px" @change="search">
        <el-option label="正常" :value="1" />
        <el-option label="停用" :value="0" />
        <el-option label="过期" :value="2" />
      </el-select>
      <el-button type="primary" plain @click="search">查询</el-button>
      <el-button type="primary" @click="openCreate">开通租户</el-button>
    </div>

    <div class="ky-card">
      <div class="ky-muted" style="font-size: 13px; margin-bottom: 10px">
        平台平面只处理租户生命周期（开通、启停、续约），不下钻到某家机构的老人、床位与照护数据。
      </div>
      <div class="ky-muted" style="margin-bottom: 10px; font-size: 13px">
        开通时同时开套餐：套餐决定这家机构买了哪些功能，缺的功能即使人有权也会被 403 挡住（提示「套餐未包含该功能」）。
      </div>
      <el-table v-loading="loading" :data="rows" row-key="id" stripe>
        <el-table-column prop="id" label="ID" width="64" />
        <el-table-column prop="code" label="编码" width="100" />
        <el-table-column label="机构名称" min-width="160">
          <template #default="{ row }">
            {{ row.name }}
            <div v-if="row.shortName" class="ky-muted ky-short">{{ row.shortName }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="type" label="类型" width="82" />
        <el-table-column label="状态" width="88">
          <template #default="{ row }">
            <el-tag :type="statusTag(row.status).type" effect="plain">{{ statusTag(row.status).text }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="套餐" width="130">
          <template #default="{ row }">
            <template v-if="row.planCode">
              <el-tag type="primary" effect="plain">{{ row.planName }}</el-tag>
              <div class="ky-muted ky-short">{{ row.planCode }}</div>
            </template>
            <el-tag v-else type="danger" effect="plain">未开通套餐</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="服务到期" width="150">
          <template #default="{ row }">
            <template v-if="row.subscriptionStatus === 'GRACE'">
              <el-tag type="warning" effect="plain" size="small">宽限中</el-tag>
              <div class="ky-muted ky-short">
                {{ row.subscriptionEndAt }} 已到期，{{ row.expireAt ? `宽限至 ${row.expireAt}` : '未设宽限期' }}
              </div>
            </template>
            <template v-else>{{ row.expireAt || '未设置' }}</template>
          </template>
        </el-table-column>
        <el-table-column prop="remark" label="备注" min-width="120">
          <template #default="{ row }">{{ row.remark || '—' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="330">
          <template #default="{ row }">
            <el-button text type="primary" @click="openEntitlements(row)">套餐/权益</el-button>
            <el-button text type="primary" @click="openBrand(row)">品牌</el-button>
            <el-button
              v-if="row.status !== 1"
              text
              type="success"
              :loading="changing === row.id"
              @click="changeStatus(row, 1)"
            >
              启用
            </el-button>
            <el-button
              v-if="row.status !== 0"
              text
              type="danger"
              :loading="changing === row.id"
              @click="changeStatus(row, 0)"
            >
              停用
            </el-button>
            <el-button
              v-if="row.status !== 2"
              text
              type="warning"
              :loading="changing === row.id"
              @click="changeStatus(row, 2)"
            >
              标记过期
            </el-button>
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

    <el-dialog
      v-model="createVisible"
      title="开通租户"
      width="560px"
      :close-on-click-modal="false"
      :close-on-press-escape="!creating"
      :show-close="!creating"
    >
      <div class="ky-muted" style="font-size: 13px; margin-bottom: 12px">
        这是一次事务：同时建租户、顶层组织、机构管理员角色与 7 个管理面权限点、管理员账号、套餐订阅。任何一步失败都不会留下半个租户。
      </div>
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="104px" label-position="right">
        <el-form-item label="租户编码" prop="code">
          <el-input v-model="createForm.code" placeholder="大写字母开头，如 XINAN_01" />
          <div class="ky-muted ky-hint">登录时用它做「租户编码」，开通后不可改须重新开通</div>
        </el-form-item>
        <el-form-item label="机构名称" prop="name">
          <el-input v-model="createForm.name" placeholder="如 西安颐养院" />
        </el-form-item>
        <el-form-item label="简称">
          <el-input v-model="createForm.shortName" placeholder="可留空，如 西安院" />
        </el-form-item>
        <el-form-item label="租户类型">
          <el-radio-group v-model="createForm.type">
            <el-radio value="ORG">机构</el-radio>
            <el-radio value="GROUP">集团</el-radio>
          </el-radio-group>
          <div class="ky-muted ky-hint">机构：单店；集团：下挂多个机构。顶层组织类型跟着变</div>
        </el-form-item>
        <el-form-item label="套餐">
          <el-select
            v-model="createForm.planCode"
            :loading="planLoading"
            placeholder="选择套餐"
            style="width: 100%"
          >
            <el-option
              v-for="p in plans"
              :key="p.code"
              :label="`${p.name}（${p.code}，${p.featureCount} 项功能）`"
              :value="p.code"
            >
              <div>{{ p.name }}（{{ p.code }}）</div>
              <div class="ky-muted ky-short">{{ p.featureCount }} 项：{{ p.features.map((f) => f.name).join('、') }}</div>
            </el-option>
          </el-select>
          <div v-if="selectedPlan" class="ky-muted ky-hint">
            含 {{ selectedPlan.featureCount }} 项：{{ selectedPlan.features.map((f) => f.name).join('、') }}
          </div>
          <div v-if="selectedPlan && !selectedPlanHasCare" class="ky-warn ky-hint">
            这一档不含照护计划与执行：开通后能建档、管床位、做评估、记同意，但派单和护理员执行会被 40301 挡住。
          </div>
        </el-form-item>
        <el-form-item label="服务到期">
          <el-date-picker
            v-model="createForm.expireAt"
            type="date"
            value-format="yyyy-MM-dd"
            placeholder="留空表示不设到期"
            style="width: 100%"
          />
          <div class="ky-muted ky-hint">只填日期时按当天 23:59:59 算；到期后该机构登录一律 403</div>
        </el-form-item>
        <el-form-item label="管理员账号" prop="adminUsername">
          <el-input v-model="createForm.adminUsername" placeholder="默认 admin" />
        </el-form-item>
        <el-form-item label="管理员姓名">
          <el-input v-model="createForm.adminRealName" placeholder="默认 机构管理员" />
        </el-form-item>
        <el-form-item label="初始密码" prop="adminPassword">
          <el-input v-model="createForm.adminPassword" placeholder="留空则自动生成 12 位随机密码" show-password />
          <div class="ky-muted ky-hint">留空生成更好：明文只在开通结果里出现一次，库里只存哈希</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="creating" @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">开通</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="resultVisible" title="租户已开通" width="560px" @closed="closeResult">
      <div v-if="created">
        <el-descriptions :column="1" size="small" border>
          <el-descriptions-item label="租户编码">{{ created.tenant.code }}</el-descriptions-item>
          <el-descriptions-item label="机构名称">
            {{ created.tenant.name }}
            <span v-if="created.tenant.shortName" class="ky-muted">（{{ created.tenant.shortName }}）</span>
          </el-descriptions-item>
          <el-descriptions-item label="租户 ID">{{ created.tenant.id }}</el-descriptions-item>
          <el-descriptions-item label="顶层组织">{{ created.organization.path }} · {{ created.organization.type }} · 层级 {{ created.organization.level }}</el-descriptions-item>
          <el-descriptions-item label="管理员账号">{{ created.admin.username }}（{{ created.admin.realName }}）</el-descriptions-item>
          <el-descriptions-item label="授权角色">
            {{ created.role.code }} · {{ created.role.name }} · {{ created.role.permissionCount }} 个权限点
          </el-descriptions-item>
          <el-descriptions-item label="套餐">
            {{ created.subscription.planName }}（{{ created.subscription.planCode }}）· {{ created.subscription.featureCount }} 项功能 · {{ created.subscription.status }}
          </el-descriptions-item>
          <el-descriptions-item label="套餐到期">{{ created.subscription.endAt || '长期有效（未设到期）' }}</el-descriptions-item>
        </el-descriptions>

        <div class="ky-pwd-box">
          <div class="ky-pwd-label">初始密码</div>
          <div class="ky-pwd">{{ created.admin.initialPassword }}</div>
          <el-button size="small" plain @click="copyPassword">复制密码</el-button>
          <div class="ky-warn">
            这串密码只显示这一次，关闭弹窗后系统里只剩哈希，找不回来。请现在就转给该机构管理员，让对方首次登录后立刻改密码。
          </div>
        </div>

        <div class="ky-muted" style="font-size: 13px">
          让对方用「编码 {{ created.tenant.code }} + 账号 {{ created.admin.username }} + 上面这串密码」在租户登录页登录。
        </div>
      </div>
      <template #footer>
        <el-button type="primary" @click="resultVisible = false">我已记下，关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="entVisible"
      :title="entTenant ? `套餐与权益 · ${entTenant.name}（${entTenant.code}）` : '套餐与权益'"
      width="720px"
      :close-on-click-modal="false"
    >
      <div v-loading="entLoading">
        <template v-if="entitlements">
          <div class="ky-muted" style="font-size: 13px; margin-bottom: 12px">
            这里读的是服务端权益快照：<b>套餐功能 ∪ 授予项 − 收敛项</b>。通过本页改动（换档 / 续约 / 覆盖）会立即失效缓存，下一个请求即生效；直接改库则最多等 60 秒缓存过期。
          </div>
          <el-descriptions :column="2" border size="small" style="margin-bottom: 14px">
            <el-descriptions-item label="当前套餐">
              {{ entitlements.planCode ? `${entitlements.planName}（${entitlements.planCode}）` : '未开通套餐' }}
            </el-descriptions-item>
            <el-descriptions-item label="订阅状态">{{ entitlements.subscriptionStatus || '无有效订阅' }}</el-descriptions-item>
            <el-descriptions-item label="到期日">
              <template v-if="entitlements.subscriptionStatus === 'GRACE'">
                {{ entitlements.endAt }} 已到期，{{ entitlements.graceUntil ? `宽限至 ${entitlements.graceUntil}` : '且未设宽限期' }}
              </template>
              <template v-else>{{ entitlements.endAt || '长期有效（未设到期）' }}</template>
            </el-descriptions-item>
            <el-descriptions-item label="可用功能">{{ entitlements.featureCount }} 项</el-descriptions-item>
          </el-descriptions>

          <div style="margin-bottom: 6px; font-size: 13px">当前可用功能</div>
          <div style="margin-bottom: 16px">
            <el-tag v-for="f in entitlements.features" :key="f.code" type="success" effect="plain" style="margin: 0 6px 6px 0">
              {{ f.name }}
            </el-tag>
            <span v-if="entitlements.features.length === 0" class="ky-muted" style="font-size: 13px">
              没有任何可用功能：所有需要功能码的接口都会 40301
            </span>
          </div>

          <el-divider content-position="left">缓存状态（本实例 · 只读）</el-divider>
          <div v-if="entitlements.cache" class="ky-muted" style="font-size: 13px; margin-bottom: 10px">
            打开弹窗之前，本实例缓存里这份权益是：<b>{{ cacheStateText(entitlements.cache) }}</b>。
            代际号在库里，表示「别人把这个 scope 改到第几代」；三个 scope 分别管权限点、权益、token 版本，
            平台通道另有一份（全局）。「落后」大于 0 说明库里已被改过、本实例下一个请求就会重算，不用等 TTL；
            TTL 只兜「时间自己走到」（授权开始生效、订阅到期）与直接改库。
          </div>
          <el-descriptions v-if="entitlements.cache" :column="2" border size="small" style="margin-bottom: 16px">
            <el-descriptions-item label="权益缓存">{{ entCacheText(entitlements.cache) }}</el-descriptions-item>
            <el-descriptions-item label="权益代际号">
              条目 {{ epochText(entitlements.cache.entitlement.entryEpoch) }} ·
              库里 {{ entitlements.cache.entitlement.dbEpoch }}
            </el-descriptions-item>
            <el-descriptions-item label="权限点条目">
              {{ entrySummary(entitlements.cache.perm) }}，代际号 {{ entitlements.cache.perm.dbEpoch }}
            </el-descriptions-item>
            <el-descriptions-item label="token 版本条目">
              {{ entrySummary(entitlements.cache.version) }}，代际号 {{ entitlements.cache.version.dbEpoch }}
            </el-descriptions-item>
            <el-descriptions-item label="平台通道条目（全局）">
              {{ platformSummary(entitlements.cache.version) }}，代际号
              {{ entitlements.cache.version.platformEpoch }}
            </el-descriptions-item>
            <el-descriptions-item label="库里四个代际号">
              权限点 {{ entitlements.cache.epochs.perm }} · 权益 {{ entitlements.cache.epochs.entitlement }} ·
              版本 {{ entitlements.cache.epochs.version }} · 平台 {{ entitlements.cache.epochs.platform }}
            </el-descriptions-item>
          </el-descriptions>

          <el-divider content-position="left">换套餐 / 续约</el-divider>
          <div class="ky-muted" style="font-size: 13px; margin-bottom: 10px">
            换档是原地改订阅行（不关旧开新）；续约同时把租户到期日一起顺延，否则「订阅续了但登录仍报已到期」。
            缩短期不在这儿做：要提前结束服务用「标记过期」。
          </div>
          <div style="display: flex; gap: 10px; align-items: center; flex-wrap: wrap">
            <el-select v-model="subForm.planCode" placeholder="目标套餐" style="width: 220px">
              <el-option
                v-for="p in plans"
                :key="p.code"
                :label="`${p.name}（${p.code}，${p.featureCount} 项功能）`"
                :value="p.code"
              />
            </el-select>
            <el-date-picker
              v-model="subForm.extendTo"
              type="date"
              placeholder="续约到（留空不改到期日）"
              value-format="YYYY-MM-DD"
              style="width: 210px"
            />
            <el-button type="primary" :loading="entSaving" @click="saveSubscription">保存</el-button>
            <el-button :loading="impactLoading" @click="previewImpact">先看影响（只读）</el-button>
          </div>

          <div v-if="impact" class="ky-card" style="margin-top: 12px; padding: 12px">
            <div style="display: flex; align-items: flex-start; justify-content: space-between; gap: 12px">
              <b>
                换档影响预览：{{ impact.currentPlanName }}（{{ impact.currentPlanCode }}）→
                {{ impact.targetPlanName }}（{{ impact.targetPlanCode }}）
              </b>
              <span style="white-space: nowrap">
                <el-tag
                  :type="impact.direction === 'DOWNGRADE' ? 'warning' : impact.direction === 'UPGRADE' ? 'success' : 'info'"
                  effect="plain"
                >
                  {{ directionText(impact.direction) }}
                </el-tag>
                <el-button link type="primary" style="margin-left: 8px" @click="clearImpact">关闭预览</el-button>
              </span>
            </div>
            <div class="ky-hint" style="margin-top: 6px">
              会失效 {{ impact.summary.lostFeatureCount }} 个功能、新增 {{ impact.summary.gainedFeatureCount }} 个；受影响授权行
              {{ impact.summary.affectedGrantCount }} 条，涉及 {{ impact.summary.affectedUserCount }} 个账号、
              {{ impact.summary.affectedRoleCount }} 个角色（此刻状态：生效中 {{ impact.summary.byState.ACTIVE }} / 未开始
              {{ impact.summary.byState.FUTURE }} / 已过期 {{ impact.summary.byState.EXPIRED }}）。
            </div>
            <div v-if="impact.lostFeatures.length > 0" style="margin-top: 8px">
              <div class="ky-muted" style="font-size: 13px">会失效的功能</div>
              <ul style="margin: 4px 0 0 18px; padding: 0">
                <li v-for="f in impact.lostFeatures" :key="f.code">
                  {{ f.name }}（{{ f.code }}）：{{ f.grantCount }} 条授权行 / {{ f.userCount }} 个账号 / 角色
                  {{ (f.roleCodes ?? []).join('、') || '—' }}
                </li>
              </ul>
            </div>
            <div v-if="impact.affectedGrants.length > 0" style="margin-top: 8px">
              <div class="ky-muted" style="font-size: 13px; margin-bottom: 4px">受影响的授权行（一条都不会被改动）</div>
              <el-table :data="impact.affectedGrants" size="small" max-height="240">
                <el-table-column label="账号" min-width="130">
                  <template #default="{ row }">
                    {{ row.username }}<span v-if="row.realName">（{{ row.realName }}）</span>
                  </template>
                </el-table-column>
                <el-table-column label="角色" min-width="130">
                  <template #default="{ row }">
                    {{ row.roleName }}
                    <div class="ky-muted ky-short">{{ row.roleCode }}</div>
                  </template>
                </el-table-column>
                <el-table-column label="落在这个功能" min-width="130">
                  <template #default="{ row }">{{ row.featureCode }}</template>
                </el-table-column>
                <el-table-column label="语境" min-width="140">
                  <template #default="{ row }">
                    {{ row.orgId === 0 ? '全租户' : (row.orgName ?? `#${row.orgId}`) }}
                  </template>
                </el-table-column>
                <el-table-column label="生效期" min-width="180">
                  <template #default="{ row }">{{ periodText(row.effectiveFrom, row.effectiveTo) }}</template>
                </el-table-column>
                <el-table-column label="此刻状态" width="100">
                  <template #default="{ row }">
                    <el-tag
                      :type="row.state === 'EXPIRED' ? 'danger' : row.state === 'FUTURE' ? 'info' : 'success'"
                      effect="plain"
                    >
                      {{ grantStateText(row.state) }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </div>
            <div class="ky-warn ky-hint" style="margin-top: 10px">{{ impact.note }}</div>
          </div>

          <el-divider content-position="left">权益覆盖（临时多给一项 / 关掉一项）</el-divider>
          <div class="ky-muted" style="font-size: 13px; margin-bottom: 10px">
            覆盖只在套餐之上做增量或收敛，不替代整档；同一功能只留一条未撤销记录（再次提交即原地修改）。
          </div>
          <el-table :data="entitlements.overrides" size="small" row-key="id" style="margin-bottom: 12px">
            <el-table-column label="功能" min-width="110">
              <template #default="{ row }">
                {{ row.featureName }}
                <div class="ky-muted ky-short">{{ row.featureCode }}</div>
              </template>
            </el-table-column>
            <el-table-column label="类型" width="88">
              <template #default="{ row }">
                <el-tag :type="row.enabled ? 'success' : 'danger'" effect="plain">
                  {{ row.enabled ? '额外授予' : '显式收敛' }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="到期" width="150">
              <template #default="{ row }">{{ row.expireAt || '长期' }}</template>
            </el-table-column>
            <el-table-column label="生效" width="76">
              <template #default="{ row }">
                <el-tag :type="row.active ? 'success' : 'info'" effect="plain">{{ row.active ? '是' : '已过期' }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="reason" label="原因" min-width="110">
              <template #default="{ row }">{{ row.reason || '—' }}</template>
            </el-table-column>
            <el-table-column label="操作" width="72">
              <template #default="{ row }">
                <el-button text type="danger" :loading="entSaving" @click="removeOverride(row)">撤销</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div v-if="entitlements.overrides.length === 0" class="ky-muted" style="font-size: 13px; margin-bottom: 12px">
            暂无覆盖：这家机构的权益就是套餐本身。
          </div>

          <div style="display: flex; gap: 10px; align-items: center; flex-wrap: wrap">
            <el-select v-model="ovForm.featureCode" filterable placeholder="选一项功能" style="width: 220px">
              <el-option v-for="f in features" :key="f.code" :label="`${f.name}（${f.code}）`" :value="f.code" />
            </el-select>
            <el-radio-group v-model="ovForm.enabled">
              <el-radio :value="true">额外授予</el-radio>
              <el-radio :value="false">显式收敛（关掉）</el-radio>
            </el-radio-group>
            <el-date-picker
              v-model="ovForm.expireAt"
              type="date"
              placeholder="到期（留空长期）"
              value-format="YYYY-MM-DD"
              style="width: 190px"
            />
            <el-input v-model="ovForm.reason" placeholder="原因（如：试用期临时开通）" style="width: 220px" />
            <el-button type="primary" plain :loading="entSaving" @click="addOverride">提交覆盖</el-button>
          </div>
          <div class="ky-muted" style="font-size: 12px; margin-top: 8px">
            收敛只能关掉套餐里的功能；套餐里本来就没有的功能，收敛是空操作（授予才会加进来）。
          </div>
        </template>
      </div>
      <template #footer>
        <el-button type="primary" @click="entVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="brandVisible"
      :title="brandTenant ? `品牌配置 · ${brandTenant.name}` : '品牌配置'"
      width="min(720px, 92vw)"
      @closed="brandPreview = null"
    >
      <div v-loading="brandLoading">
        <p class="ky-brand-note">
          保存后各端（登录页 / PC 工作台 / 移动端）在<b>下一个请求</b>就换上新品牌，不发版、不用重新登录。
          主色对比度由服务端按 WCAG 算：低于 4.5:1 不会拒绝保存，而是自动回退到上一个合规主色并留审计。
        </p>

        <div class="ky-brand-preview">
          <span class="ky-brand-swatch" :style="{ backgroundColor: brandPrimary }" />
          <span class="ky-brand-preview-name">{{ brandName || '（未填名称）' }}</span>
          <span class="ky-brand-preview-meta">
            版本 {{ brandCfg?.themeVersion ?? 0 }} ·
            {{ brandCfg?.contrastPassed ? '当前配置对比度达标' : '当前配置对比度未达标' }}
            <template v-if="brandCfg?.updatedAt"> · 最近更新 {{ brandCfg.updatedAt }}</template>
          </span>
        </div>

        <el-form label-width="104px" class="ky-brand-form">
          <el-form-item label="平台名称" required>
            <el-input v-model="brandName" maxlength="40" show-word-limit placeholder="例如 康养 SaaS / 和园康养" />
          </el-form-item>
          <el-form-item label="主色">
            <div class="ky-brand-color-row">
              <el-color-picker :model-value="brandPrimary" @update:model-value="onPrimaryPick" />
              <el-input v-model="brandPrimary" class="ky-brand-hex" maxlength="7" placeholder="#2F6FED" />
              <span class="ky-brand-hint">其余 7 个色阶（light3…dark2）由服务端派生，不手填</span>
            </div>
          </el-form-item>
          <el-form-item label="主题预设">
            <el-select v-model="brandPreset" class="ky-brand-select">
              <el-option v-for="p in BRAND_PRESETS" :key="p.value" :label="p.label" :value="p.value" />
            </el-select>
          </el-form-item>
          <el-form-item label="配色模式">
            <el-select v-model="brandDarkMode" class="ky-brand-select">
              <el-option label="浅色" value="LIGHT" />
              <el-option label="深色" value="DARK" />
              <el-option label="跟随系统" value="AUTO" />
            </el-select>
          </el-form-item>
          <el-form-item label="Logo 地址">
            <el-input v-model="brandLogoUrl" placeholder="站内相对路径 /static/… 或 https 地址；留空则只用名称" />
          </el-form-item>
          <el-form-item label="登录欢迎语">
            <el-input v-model="brandWelcome" maxlength="40" placeholder="欢迎登录" />
          </el-form-item>
          <el-form-item label="登录副标题">
            <el-input v-model="brandSubtitle" maxlength="60" placeholder="例如 和园养老 · 护理管理平台" />
          </el-form-item>
        </el-form>

        <div class="ky-brand-check">
          <el-button :loading="brandPreviewing" @click="runPreview">预览对比度</el-button>
          <span class="ky-brand-ratio">主色对白底 {{ brandRatioText }}</span>
          <el-tag v-if="brandPreview" :type="brandPreview.validation.passed ? 'success' : 'warning'" size="small">
            {{ brandPreview.validation.passed ? '达标' : '未达标' }}
          </el-tag>
          <el-tag v-if="brandPreview?.validation.fallbackApplied" type="warning" size="small">保存会回退主色</el-tag>
        </div>
        <ul v-if="brandPreview?.validation.warnings?.length" class="ky-brand-warn">
          <li v-for="w in brandPreview.validation.warnings" :key="w">{{ w }}</li>
        </ul>
        <p v-if="brandPreview" class="ky-brand-note ky-brand-note-weaker">{{ brandPreview.note }}</p>
      </div>
      <template #footer>
        <el-button @click="brandVisible = false">关闭</el-button>
        <el-button type="primary" :loading="brandSaving" @click="saveBrand">保存并立即生效</el-button>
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

.ky-short {
  font-size: 12px;
}

.ky-hint {
  font-size: 12px;
  line-height: 1.5;
}

.ky-pwd-box {
  margin: 14px 0;
  padding: 12px;
  border: 1px dashed var(--el-color-warning);
  border-radius: 6px;
  background: var(--el-color-warning-light-9);
}

.ky-pwd-label {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: 4px;
}

.ky-pwd {
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 20px;
  letter-spacing: 1px;
  font-weight: 600;
  margin-bottom: 8px;
  user-select: all;
}

.ky-warn {
  margin-top: 8px;
  font-size: 13px;
  color: var(--el-color-danger);
  line-height: 1.5;
}

/* --- 品牌配置弹窗（T1.4）：只做呈现，颜色/对比度结论一律来自服务端 --- */
.ky-brand-note {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-regular);
}

.ky-brand-note-weaker {
  margin: 8px 0 0;
  color: var(--el-text-color-secondary);
}

.ky-brand-preview {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  margin-bottom: 16px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-lighter);
}

.ky-brand-swatch {
  flex: none;
  width: 28px;
  height: 28px;
  border-radius: 6px;
  box-shadow: inset 0 0 0 1px rgba(0, 0, 0, 0.12);
}

.ky-brand-preview-name {
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.ky-brand-preview-meta {
  margin-left: auto;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.ky-brand-color-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.ky-brand-hex {
  width: 120px;
}

.ky-brand-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.ky-brand-select {
  width: 200px;
}

.ky-brand-check {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 4px;
}

.ky-brand-ratio {
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.ky-brand-warn {
  margin: 8px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.6;
  color: #b26a00;
}
</style>
