<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { platformLockEvents, platformLockEventsExport, platformLoginLocks } from '../api'
import { ApiError } from '../api/http'
import type { LockEvent, LockEventGroup, LockEventSummary, LoginLocks, LoginLockItem } from '../api/types'

const empty = (): LoginLocks => ({
  enabled: true,
  accountMaxFailures: 0,
  ipMaxFailures: 0,
  windowSeconds: 0,
  lockSeconds: 0,
  entries: 0,
  lockedAccounts: 0,
  lockedIps: 0,
  droppedAudits: 0,
  locks: [],
})

const data = reactive<LoginLocks>(empty())
const loading = ref(false)
const refreshedAt = ref<Date | null>(null)

/**
 * 跨实例汇总（v5.8）：上面那块是**本进程内存**的快照，重启即空、两台实例各看各的；
 * 这一块来自审计表（`auth.login.lock`），双实例共享，才答得了「另一台机器上锁了谁」。
 */
const summary = ref<LockEventSummary | null>(null)
const summaryLoading = ref(false)
const windowMinutes = ref(60)
const windowOptions = [15, 60, 360]

/**
 * v5.14：明细一页多少条 + 当前起始偏移。大窗口（7 天）下事件可能远超 20 条，
 * 以前只能看到「最近 20 条」；现在翻页把整段走完，且 `offset` 也进地址栏——别人打开链接看到的是同一页。
 * 换窗口 / 换筛选一律回到第 1 页（新条件下的第 2 页没有意义）。
 */
const PAGE_SIZE = 20
const eventOffset = ref(0)

/**
 * v5.11：窗口支持「自定义起止」。15/60/360 三档够日常看，但按周对账、翻某天凌晨的集中撞库，
 * 需要点名「从几点到几点」。自定义时不再发 minutes，改发 from/to（后端按起止时刻查，最长 7 天 = 10080 分钟）。
 */
const customMode = ref(false)
const fromText = ref('')
const toText = ref('')

/**
 * v5.9 三个筛选（空串＝不筛）。选项来自后端 `facets`（永远按未筛选口径给），
 * 所以选了「DEMO」之后下拉里别的租户还在，切得回去。
 */
const filterInstance = ref('')
const filterDimension = ref('')
const filterTenant = ref('')
const exporting = ref(false)
const exportingSplit = ref(false)

/**
 * v5.10：窗口与三个筛选**以地址栏为准**——进页面从 `?minutes=&instance=&dimension=&tenantCode=`
 * 读初值，改完就写回去。这样「把同一个视图发给别人」只需要给一条链接，不用口头复述筛了哪些。
 */
const route = useRoute()
const router = useRouter()
const DEFAULT_MINUTES = 60
const linkText = ref('')

const asStr = (v: unknown) => (typeof v === 'string' ? v : '')

/** 把毫秒时间戳转成「本地时区」的 `YYYY-MM-DDTHH:mm:ss`，正好是时间选择器的 value-format */
function inputTime(ms: number) {
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

/**
 * 下拉的取值：`'15' / '60' / '360'` 是预设档，`'custom'` 是自定义区间。
 * 选「自定义区间」时先垫上「过去 1 小时」，用户再改具体时刻——总比给两个空框好操作。
 */
const windowKey = computed<string>({
  get: () => (customMode.value ? 'custom' : String(windowMinutes.value)),
  set: (v) => {
    if (v === 'custom') {
      customMode.value = true
      if (!fromText.value) fromText.value = inputTime(Date.now() - 3600 * 1000)
      if (!toText.value) toText.value = inputTime(Date.now())
    } else {
      customMode.value = false
      windowMinutes.value = Number(v)
    }
    void applyFilterReset()
  },
})

/** 拼窗口参数：自定义走 from/to，预设走 minutes（两者都传也行——后端见到 from 就以区间为准） */
function windowParams(): { minutes?: number; from?: string; to?: string } {
  return customMode.value ? { from: opt(fromText.value), to: opt(toText.value) } : { minutes: windowMinutes.value }
}

/**
 * v5.12 快捷区间：把「按周对账 / 昨天凌晨」这类常用段一键填进起止。
 * 一周从周一算（ISO 口径）：周日 getDay() 是 0，要当成第 7 天，否则「本周」会跑到上周日去。
 */
function startOfDay(d: Date) {
  const x = new Date(d)
  x.setHours(0, 0, 0, 0)
  return x
}

function endOfDay(d: Date) {
  const x = new Date(d)
  x.setHours(23, 59, 59, 0)
  return x
}

function mondayOf(d: Date) {
  const x = startOfDay(d)
  const day = x.getDay() === 0 ? 7 : x.getDay()
  x.setDate(x.getDate() - (day - 1))
  return x
}

const DAY_MS = 86400000

function setRange(kind: 'today' | 'yesterday' | 'thisWeek' | 'lastWeek' | 'last7') {
  const now = new Date()
  let f = startOfDay(now)
  let t = now
  if (kind === 'yesterday') {
    const y = new Date(now.getTime() - DAY_MS)
    f = startOfDay(y)
    t = endOfDay(y)
  } else if (kind === 'thisWeek') {
    f = mondayOf(now)
  } else if (kind === 'lastWeek') {
    const m = mondayOf(now).getTime()
    f = new Date(m - 7 * DAY_MS)
    t = endOfDay(new Date(m - DAY_MS))
  } else if (kind === 'last7') {
    f = startOfDay(new Date(now.getTime() - 6 * DAY_MS))
  }
  fromText.value = inputTime(f.getTime())
  toText.value = inputTime(t.getTime())
  void applyFilterReset()
}

function readQuery() {
  const q = route.query
  const f = asStr(q.from)
  if (f) {
    // 带 from 的链接一律进「自定义区间」模式；只给 to 不给 from 后端会 400，所以链接里 from 是必需项
    customMode.value = true
    fromText.value = f
    toText.value = asStr(q.to)
  } else {
    customMode.value = false
    const m = Number(asStr(q.minutes))
    windowMinutes.value = windowOptions.includes(m) ? m : DEFAULT_MINUTES
  }
  filterInstance.value = asStr(q.instance)
  filterDimension.value = asStr(q.dimension)
  filterTenant.value = asStr(q.tenantCode)
  // v5.14：offset 也是视图状态（「发给同事看第 3 页」）；非数字/负数/0 一律当第 1 页
  const o = Math.floor(Number(asStr(q.offset)))
  eventOffset.value = Number.isFinite(o) && o > 0 ? o : 0
}

/** 只写非默认值：链接越短越好念，也让「默认视图」不带多余参数 */
async function syncUrl() {
  const query: Record<string, string> = {}
  if (customMode.value) {
    if (fromText.value) query.from = fromText.value
    if (toText.value) query.to = toText.value
  } else if (windowMinutes.value !== DEFAULT_MINUTES) {
    query.minutes = String(windowMinutes.value)
  }
  if (filterInstance.value) query.instance = filterInstance.value
  if (filterDimension.value) query.dimension = filterDimension.value
  if (filterTenant.value) query.tenantCode = filterTenant.value
  // v5.14：第 1 页不写 offset（默认视图链接越短越好）；第 2 页起才带
  if (eventOffset.value > 0) query.offset = String(eventOffset.value)
  await router.replace({ path: route.path, query })
  linkText.value = window.location.href
}

/**
 * 筛选 / 窗口一变：先拉数据，**成功了才把状态落到地址栏**。
 * 失败时（比如自定义区间超过 7 天 → 400）地址栏保持上一个可用视图——否则复制出去的是
 * 一条打开就报错的链接，画面和地址栏也各说一套。
 */
async function applyFilter() {
  if (await loadSummary()) await syncUrl()
}

/** v5.14：换窗口 / 换筛选一律回第 1 页（旧窗口的第 3 页在新条件下没有意义），再走同一套「成功才写地址栏」 */
async function applyFilterReset() {
  eventOffset.value = 0
  await applyFilter()
}

/**
 * v5.14 翻页：先按新 offset 拉数据，失败就退回原页并重拉（页面与地址栏不许各说一套）。
 * 下一页只在 `hasMore` 时可用，上一页只在 offset > 0 时可用——按钮的 disabled 与这两个条件绑定。
 */
async function goPage(delta: number) {
  const prev = eventOffset.value
  eventOffset.value = Math.max(0, prev + delta * PAGE_SIZE)
  if (await loadSummary()) {
    await syncUrl()
  } else {
    eventOffset.value = prev
    await loadSummary()
  }
}

/**
 * 复制当前视图链接；只带筛选，不带登录状态，对方仍需自己登录。
 * 剪贴板权限可能被浏览器吊在半空（writeText 既不成功也不报错），所以带 3 秒超时 +
 * 明确的兜底话术——页面上那一行「当前视图链接」始终可手选，读屏也能念出来。
 */
const copying = ref(false)

async function copyLink() {
  const url = window.location.href
  if (!navigator.clipboard?.writeText) {
    ElMessage.warning('这个浏览器不提供自动复制，请手动选中页面上「当前视图链接」那一行')
    return
  }
  copying.value = true
  try {
    await Promise.race([
      navigator.clipboard.writeText(url),
      new Promise((_, reject) => setTimeout(() => reject(new Error('timeout')), 3000)),
    ])
    ElMessage.success('当前视图的链接已复制（只带筛选条件，不带登录状态；对方要先用自己的平台账号登录）')
  } catch {
    ElMessage.warning('没能自动复制（浏览器可能还没给剪贴板权限），请手动选中页面上「当前视图链接」那一行')
  } finally {
    copying.value = false
  }
}

/** 空串转 undefined：axios 会把空串当成 `key=` 发出去，后端 trim 后当 null 也行，但少发一个更干净 */
const opt = (v: string) => (v ? v : undefined)

function filterOptions(kind: 'instances' | 'dimensions' | 'tenants') {
  return summary.value?.facets?.[kind] || []
}

/** 筛选条一句人话：没筛就明说「显示全部」，免得被读成「只有这些」 */
function filterText() {
  const parts: string[] = []
  if (filterInstance.value) parts.push(`实例 ${filterInstance.value}`)
  if (filterDimension.value) parts.push(`维度 ${filterDimension.value}`)
  if (filterTenant.value) parts.push(`租户 ${filterTenant.value}`)
  return parts.length ? `筛选：${parts.join(' / ')}` : '筛选：无（显示全部）'
}

async function doExport() {
  exporting.value = true
  try {
    await platformLockEventsExport({
      ...windowParams(),
      instance: opt(filterInstance.value),
      dimension: opt(filterDimension.value),
      tenantCode: opt(filterTenant.value),
    })
    ElMessage.success('已按当前窗口与筛选导出 CSV（最多 2000 条，文件末尾写明了区间、筛选条件与是否截断）')
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    exporting.value = false
  }
}

/** v5.13：按实例拆包——同一批行按「实例」分成多份 CSV，外加 00-index.csv 索引，压成一个 zip */
async function doExportSplit() {
  exportingSplit.value = true
  try {
    await platformLockEventsExport({
      ...windowParams(),
      instance: opt(filterInstance.value),
      dimension: opt(filterDimension.value),
      tenantCode: opt(filterTenant.value),
      splitBy: 'instance',
    })
    ElMessage.success('已按实例拆包导出 ZIP（压缩包内 00-index.csv 写清每个实例的条数与文件名；总条数仍最多 2000 条）')
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    exportingSplit.value = false
  }
}

const refreshedText = () =>
  refreshedAt.value
    ? refreshedAt.value.toLocaleTimeString('zh-CN', { hour12: false })
    : '尚未刷新'

/** 剩余秒数说人话：不自动走秒，所以一律加「约」 */
function leftText(sec: number) {
  if (sec <= 0) return '已解锁'
  if (sec < 60) return `约 ${sec} 秒`
  const m = Math.floor(sec / 60)
  const s = sec % 60
  return s === 0 ? `约 ${m} 分` : `约 ${m} 分 ${s} 秒`
}

/**
 * 一行说完「谁被锁了、错了几次」：窄视口（侧栏 208px 后只剩 383px）放不下四列，
 * 所以把「类型」和「失败次数」并进对象列，只留「对象」「剩余锁定」两列。
 */
function targetText(row: LoginLockItem) {
  if (row.dimension === 'IP') {
    return `来源 IP · ${row.ipMasked || '未知来源'}（失败 ${row.failures} 次）`
  }
  const tenant = row.tenantCode === 'P' ? '平台通道' : row.tenantCode || '—'
  return `账号 · ${tenant} / ${row.username || '—'}（失败 ${row.failures} 次）`
}

/** 一句总结这个窗口规模：三个数字 + 每页条数，别让运营以为「就这么几条」 */
function summaryText() {
  const s = summary.value
  if (!s) return '尚未加载'
  return `共 ${s.total} 条 · 涉及实例 ${s.instances.length} 个 · 涉及租户 ${s.tenants.length} 家 · 明细每页 ${s.limit || PAGE_SIZE} 条`
}

/**
 * v5.14 明细页码一句人话：`共 N 条 · 第 a–b 条（每页 20 条）`。
 * 越界（手改 URL 的 offset 大于 total）时 events 为空，这句要如实说「这一页没有数据」，而不是把 0 条当总数。
 */
function pageText() {
  const s = summary.value
  if (!s) return '尚未加载'
  const got = s.events.length
  if (!got) return s.total > 0 ? `共 ${s.total} 条 · 这一页没有数据（offset ${s.offset} 已超出末尾）` : '共 0 条'
  const a = s.offset + 1
  const b = s.offset + got
  return `共 ${s.total} 条 · 第 ${a}–${b} 条（每页 ${s.limit} 条）`
}

/**
 * 窗口一句人话：一律以后端回显的 from/to 为准——页面上控件写的时刻和后端真查的时刻
 * 可能差一点（比如 to 是未来被夹到现在），念后端那份才不会自相矛盾。
 */
function windowText() {
  const s = summary.value
  if (!s) return '当前窗口：尚未加载'
  const from = (s.from || '').substring(5, 16)
  const to = (s.to || '').substring(5, 16)
  return s.custom
    ? `当前窗口：自定义区间 ${from} 至 ${to}（跨度 ${s.minutes} 分钟）`
    : `当前窗口：近 ${s.minutes} 分钟（${from} 至 ${to}）`
}

/** 实例分布一行：没标实例的历史行要说明白，不装作知道是哪个实例 */
function instanceText(row: LockEventGroup) {
  return row.name === '(未标注)' ? '(未标注 · v5.7 之前的行没有实例字段)' : row.name
}

/** 一条明细：对象 + 失败次数 + 锁多久 + 哪个实例锁的 */
function eventText(row: LockEvent) {
  const mins = row.lockSeconds && row.lockSeconds > 0 ? Math.round(row.lockSeconds / 60) : 5
  const who =
    row.dimension === 'IP'
      ? `来源 IP · ${row.ipMasked || '未知来源'}`
      : `账号 · ${row.tenantCode || '平台通道'} / ${row.username || '—'}`
  return `${who}（失败 ${row.failures} 次，锁 ${mins} 分钟）· ${row.instance}`
}

/** 只留「月-日 时:分」，窄视口下比完整时间好读 */
function eventTime(row: LockEvent) {
  const s = row.createdAt || ''
  return s.length >= 16 ? s.substring(5, 16) : s
}

/** 拉汇总；返回是否成功（`applyFilter` 据此决定要不要写地址栏） */
async function loadSummary(): Promise<boolean> {
  summaryLoading.value = true
  try {
    summary.value = await platformLockEvents({
      ...windowParams(),
      limit: PAGE_SIZE,
      offset: eventOffset.value || undefined,
      instance: opt(filterInstance.value),
      dimension: opt(filterDimension.value),
      tenantCode: opt(filterTenant.value),
    })
    return true
  } catch (e) {
    ElMessage.error((e as ApiError).message)
    return false
  } finally {
    summaryLoading.value = false
  }
}

async function load() {
  loading.value = true
  try {
    const res = await platformLoginLocks()
    Object.assign(data, res)
    refreshedAt.value = new Date()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    loading.value = false
  }
  // 快照是内存态、汇总是库里的：一次刷新两处都对齐到同一时刻
  await loadSummary()
}

onMounted(async () => {
  readQuery()
  await syncUrl() // 顺手把非法参数（如 minutes=999）归一到默认值，地址栏与页面才对得上
  await load()
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-toolbar">
      <el-button type="primary" :loading="loading" @click="load">刷新</el-button>
      <span class="ky-muted">上次刷新：{{ refreshedText() }}</span>
      <div class="ky-fill" />
      <el-tag v-if="data.droppedAudits > 0" type="danger" effect="plain">
        超频丢弃 {{ data.droppedAudits }} 条
      </el-tag>
      <el-tag type="warning" effect="plain">锁定账号 {{ data.lockedAccounts }} 个</el-tag>
      <el-tag type="warning" effect="plain">锁定来源 {{ data.lockedIps }} 个</el-tag>
      <el-tag type="info" effect="plain">计数表 {{ data.entries }} 条</el-tag>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="这是当前实例内存里的锁定快照，只读"
      class="ky-tip"
    >
      <p>
        账号维度：同一租户内连续 {{ data.accountMaxFailures }} 次失败（统计窗口
        {{ Math.round(data.windowSeconds / 60) }} 分钟）→ 锁定
        {{ Math.round(data.lockSeconds / 60) }} 分钟；平台通道没有租户编码，按账号单独计。
      </p>
      <p>
        来源维度：同一出口 IP 跨账号累计 {{ data.ipMaxFailures }} 次失败（统计窗口
        {{ Math.round(data.windowSeconds / 60) }} 分钟）→ 锁定
        {{ Math.round(data.lockSeconds / 60) }} 分钟。来源锁定只拦租户登录，不拦平台登录——否则撞库的人和运营同处一个出口时，运营会被锁在门外。
      </p>
      <p>
        本页只列「锁定中」的账号与来源，不列「错了几次还没到阈值」的。多实例部署时每个实例各算一份，两台实例上的数字不同是正常的；本页也不会自动刷新。
      </p>
      <p>
        上面这块是内存快照，重启即空；下面两块来自审计表，跨实例、可追溯。每次锁定写一条审计，每分钟最多 20 条，超出会丢弃并在工具栏显示「超频丢弃」。
      </p>
    </el-alert>

    <el-alert
      v-if="!data.enabled"
      type="warning"
      :closable="false"
      show-icon
      title="登录限流当前是关闭的（配置项 kangyang.auth.login-guard.enabled=false）"
      class="ky-tip"
    >
      关闭时不会产生任何锁定，这个清单会一直是空的。仅限本地调试，正式环境必须打开。
    </el-alert>

    <el-table
      v-loading="loading"
      :data="data.locks"
      empty-text="当前没有锁定的账号或来源。"
      stripe
    >
      <el-table-column label="对象" min-width="180">
        <template #default="{ row }">{{ targetText(row) }}</template>
      </el-table-column>
      <el-table-column label="剩余锁定" width="150">
        <template #default="{ row }">{{ leftText(row.lockLeftSeconds) }}</template>
      </el-table-column>
    </el-table>

    <h3 class="ky-sub">跨实例汇总（来自审计表）</h3>
    <div class="ky-row">
      <span class="ky-muted">统计窗口</span>
      <el-select v-model="windowKey" size="small" style="width: 118px">
        <el-option v-for="m in windowOptions" :key="m" :label="`近 ${m} 分钟`" :value="String(m)" />
        <el-option label="自定义区间" value="custom" />
      </el-select>
      <span class="ky-muted">{{ summaryText() }}</span>
    </div>
    <div v-if="customMode" class="ky-row">
      <span class="ky-muted">快捷</span>
      <el-button size="small" @click="setRange('today')">今天</el-button>
      <el-button size="small" @click="setRange('yesterday')">昨天</el-button>
      <el-button size="small" @click="setRange('thisWeek')">本周</el-button>
      <el-button size="small" @click="setRange('lastWeek')">上周</el-button>
      <el-button size="small" @click="setRange('last7')">近 7 天</el-button>
    </div>
    <div v-if="customMode" class="ky-row">
      <span class="ky-muted">从</span>
      <el-date-picker
        v-model="fromText"
        type="datetime"
        size="small"
        style="width: 196px"
        value-format="YYYY-MM-DDTHH:mm:ss"
        placeholder="起始时间，如 2026-12-26 00:00"
        @change="applyFilterReset"
      />
      <span class="ky-muted">到</span>
      <el-date-picker
        v-model="toText"
        type="datetime"
        size="small"
        style="width: 196px"
        value-format="YYYY-MM-DDTHH:mm:ss"
        placeholder="结束时间，留空＝现在"
        @change="applyFilterReset"
      />
      <span class="ky-muted">最长 7 天</span>
    </div>
    <p class="ky-muted">{{ windowText() }}</p>
    <div class="ky-row ky-gap">
      <span class="ky-muted">筛选</span>
      <el-select
        v-model="filterInstance"
        size="small"
        style="width: 168px"
        placeholder="全部实例"
        clearable
        @change="applyFilterReset"
      >
        <el-option v-for="g in filterOptions('instances')" :key="g.name" :label="`${g.name}（${g.count}）`" :value="g.name" />
      </el-select>
      <el-select
        v-model="filterDimension"
        size="small"
        style="width: 112px"
        placeholder="全部维度"
        clearable
        @change="applyFilterReset"
      >
        <el-option v-for="g in filterOptions('dimensions')" :key="g.name" :label="`${g.name}（${g.count}）`" :value="g.name" />
      </el-select>
      <el-select
        v-model="filterTenant"
        size="small"
        style="width: 150px"
        placeholder="全部租户"
        clearable
        @change="applyFilterReset"
      >
        <el-option v-for="g in filterOptions('tenants')" :key="g.name" :label="`${g.name}（${g.count}）`" :value="g.name" />
      </el-select>
      <el-button size="small" :loading="exporting" @click="doExport">导出 CSV</el-button>
      <el-button size="small" :loading="exportingSplit" @click="doExportSplit">按实例拆包（ZIP）</el-button>
      <el-button size="small" :loading="copying" @click="copyLink">复制链接</el-button>
    </div>
    <p class="ky-muted">{{ filterText() }}</p>
    <p class="ky-muted">
      当前视图链接：<span class="ky-url">{{ linkText }}</span>
    </p>
    <p class="ky-muted">
      数据来自审计表（动作名 auth.login.lock），双实例共享、重启不丢；上面那块只是本实例内存快照。
      「(未标注)」是 v5.7 之前的行（当时还没有实例字段）；「(平台通道)」是平台登录通道。
      导出为 CSV（带 UTF-8 BOM、最多 2000 条、末尾写明区间与筛选条件），且每次导出都会在审计表里留一行 platform.lock.export。
      「按实例拆包（ZIP）」把同一批行按实例分成多份 CSV，外加一份 00-index.csv 索引（每个实例的条数与文件名），打包下载——总条数仍是 2000 条，只是换了装法。
      本页的窗口与筛选会写进地址栏：把这条链接发给别人，对方打开就是同一个视图（链接只带筛选条件，不带登录状态）。
      窗口支持「自定义区间」：下拉选它，再点起止时刻，按「从几点到几点」查（最长 7 天；结束时间留空即「到现在」）。上方「快捷」一排按钮可直接填「今天 / 昨天 / 本周 / 上周 / 近 7 天」，一周从周一算。
      明细每页 20 条，用「上一页 / 下一页」把整段走完（翻页只切明细，上面的总数与分布仍是整个窗口的）；当前页码也会进地址栏（第 2 页起带 offset），换窗口或换筛选会自动回到第 1 页。
    </p>

    <el-table
      v-loading="summaryLoading"
      :data="summary?.instances || []"
      empty-text="这个窗口内没有锁定事件。"
      stripe
    >
      <el-table-column label="实例" min-width="200">
        <template #default="{ row }">{{ instanceText(row) }}</template>
      </el-table-column>
      <el-table-column label="条数" width="90" align="right">
        <template #default="{ row }">{{ row.count }}</template>
      </el-table-column>
    </el-table>

    <p class="ky-muted ky-gap">明细（按时间倒序）：{{ pageText() }}</p>
    <el-table
      v-loading="summaryLoading"
      :data="summary?.events || []"
      empty-text="暂无持久化的锁定事件。"
      stripe
    >
      <el-table-column label="时间" width="110">
        <template #default="{ row }">{{ eventTime(row) }}</template>
      </el-table-column>
      <el-table-column label="事件" min-width="214">
        <template #default="{ row }">{{ eventText(row) }}</template>
      </el-table-column>
    </el-table>
    <div class="ky-row ky-gap">
      <el-button
        size="small"
        :disabled="summaryLoading || !summary || summary.offset <= 0"
        @click="goPage(-1)"
      >
        上一页
      </el-button>
      <el-button
        size="small"
        :disabled="summaryLoading || !summary || !summary.hasMore"
        @click="goPage(1)"
      >
        下一页
      </el-button>
      <span v-if="summary && summary.total > 0 && !summary.events.length" class="ky-muted">
        这一页超出了末尾（offset {{ summary.offset }}）：
      </span>
      <el-button
        v-if="summary && summary.total > 0 && !summary.events.length"
        size="small"
        @click="applyFilterReset"
      >
        回到第 1 页
      </el-button>
      <span class="ky-muted">翻页只切明细，上面的总数与分布仍是整个窗口的</span>
    </div>
  </div>
</template>

<style scoped>
.ky-fill {
  flex: 1;
}

.ky-tip {
  margin: 0 0 12px;
}

.ky-sub {
  margin: 18px 0 4px;
  font-size: 14px;
  font-weight: 600;
}

.ky-muted {
  margin: 0 0 8px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.ky-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 6px;
}

.ky-gap {
  margin-top: 14px;
}

/* 链接要能被读屏念、也要能被手选复制：等宽 + 允许折行，不靠省略号截断 */
.ky-url {
  font-family: Consolas, 'Courier New', monospace;
  word-break: break-all;
  user-select: all;
  color: var(--el-text-color-primary);
}
</style>
