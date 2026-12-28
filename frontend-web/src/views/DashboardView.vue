<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getDashboardOverview, listOverdueByOrg, billSummary } from '../api'
import type { BillSummary, CampusReportOrg, CareTaskOrgOverdue, DashboardOverview } from '../api/types'
import { useAuthStore } from '../stores/auth'
import OrgOverdueStrip from './dashboard/OrgOverdueStrip.vue'

const auth = useAuthStore()
const router = useRouter()
const data = ref<DashboardOverview | null>(null)
const loading = ref(true)
const errorText = ref('')

/**
 * 各院区逾期分布（v5.25）：直接调任务页同一个 `listOverdueByOrg`，后端一行没动。
 * 拉不到就整段降级（403 = 当前账号没有照护权限；其他失败只提示一句），不许把首页主数字带红。
 */
const orgOverdue = ref<CareTaskOrgOverdue[] | null>(null)
const orgOverdueDenied = ref<'' | '403' | 'fail'>('')
const orgOverdueLoading = ref(false)

async function loadOrgOverdue() {
  orgOverdueLoading.value = true
  orgOverdue.value = null
  orgOverdueDenied.value = ''
  try {
    orgOverdue.value = await listOverdueByOrg()
  } catch (e) {
    // ApiError 带的是 code（HTTP 状态码或业务码），403 = 这个账号没有照护权限
    const err = e as Error & { code?: number }
    orgOverdueDenied.value = err.code === 403 ? '403' : 'fail'
  } finally {
    orgOverdueLoading.value = false
  }
}

async function load() {
  loading.value = true
  errorText.value = ''
  try {
    data.value = await getDashboardOverview()
  } catch (e) {
    errorText.value = (e as Error).message
    ElMessage.error(errorText.value)
  } finally {
    loading.value = false
  }
  await loadOrgOverdue()
  await loadBillSummary()
}

/**
 * v5.61 本月已出账（只读汇总）：直接调 `/bills/summary`，没有并进工作台 overview——
 * 那样得改 dashboard.yaml 和它的冒烟，而这张卡片本来就是「另一个数」，单独拉更清楚。
 * 403 = 当前账号没有 data.elder.manage；其他失败只提示一句，不许把首页主数字带红。
 */
const billSum = ref<BillSummary | null>(null)
const billSumDenied = ref<'' | '403' | 'fail'>('')
const billSumLoading = ref(false)

async function loadBillSummary() {
  billSumLoading.value = true
  billSum.value = null
  billSumDenied.value = ''
  try {
    billSum.value = await billSummary()
  } catch (e) {
    const err = e as Error & { code?: number }
    billSumDenied.value = err.code === 403 ? '403' : 'fail'
  } finally {
    billSumLoading.value = false
  }
}

/** 金额统一两位小数、带 ¥（后端聚合值是 JSON 数字，别让界面出现 3900.0） */
function money(v: number | string | null | undefined) {
  const n = Number(v ?? 0)
  return `¥${n.toFixed(2)}`
}

/** 首页只给「前两个院区 + 省略」，完整的按院区分组在档案页与账单明细里 */
const orgLine = computed(() => {
  const rows = billSum.value?.byOrg ?? []
  if (!rows.length) return '本月还没有账单'
  const head = rows.slice(0, 2).map((r) => `${r.orgName} ${money(r.amount)}`).join(' · ')
  return rows.length > 2 ? `${head} …… 共 ${rows.length} 个院区` : head
})

/** 护理档：显示档数与金额最大的一档，不给首页堆六行 */
const topLevelLine = computed(() => {
  const rows = billSum.value?.byCareLevel ?? []
  if (!rows.length) return '本月还没有账单'
  const top = rows.reduce((a, b) => (b.amount > a.amount ? b : a))
  return `${rows.length} 档，金额最大：${top.careLevel} ${money(top.amount)}`
})

/** 点院区 = 去任务页的逾期模式并按该院区筛（与院区下拉是同一个 `orgId`） */
function openOrgOverdue(id: number) {
  router.push({ path: '/care', query: { overdue: '1', tab: 'task', orgId: String(id) } })
}

onMounted(load)

const today = computed(() => data.value?.today ?? null)
const totals = computed(() => data.value?.report.totals ?? null)
const orgs = computed<CampusReportOrg[]>(() => data.value?.report.orgs ?? [])
const range = computed(() => data.value?.range ?? null)
const reportRange = computed(() => data.value?.report.range ?? null)

/** 逾期未做一旦大于 0 就是排班漏项，页面上直接标红，不靠人去找 */
const overdueWarn = computed(() => (today.value?.overdue ?? 0) > 0)

/**
 * v5.57：点「去看逾期清单」只落到前一页（清单单页 100 行，且这张表没有页码）。
 * 首页是全量数字，清单是本页条数——先在这里把两者的差说清，别等点进去才发现少了一截。
 * 这里不承诺「翻页」：能让后面的露出来的，是补完一条就少一条。
 */
const overduePageNote = computed(() => {
  const total = today.value?.overdue ?? 0
  if (total <= 100) return ''
  return `点进去只看到前 100 行（共 ${total} 条，最久优先）；补完一条就少一条，刷新后后面的会顶上来`
})

/** 演示态：一个院区都没有时说明是数据范围的问题，而不是「今天真没事」 */
const noOrg = computed(() => totals.value != null && totals.value.orgCount === 0)
</script>

<template>
  <div class="ky-page">
    <div class="ky-head">
      <h2 class="ky-title">工作台</h2>
      <el-button size="small" :loading="loading" @click="load">刷新</el-button>
    </div>

    <div v-if="loading && !data" class="ky-muted">加载中…</div>
    <div v-else-if="errorText" class="ky-muted ky-err">加载失败：{{ errorText }}</div>

    <template v-else-if="data">
      <div class="ky-muted ky-today-line">
        今日 {{ data.date }} · 近 {{ range?.days ?? 7 }} 天 {{ range?.from }} 至 {{ range?.to }}
        · 当前租户 {{ auth.tenantCode }} · 账号 {{ auth.displayName }}
      </div>

      <h3 class="ky-sub">今日照护</h3>
      <div class="ky-grid">
        <div class="ky-card">
          <div class="ky-muted">今日待执行</div>
          <div class="ky-stat">{{ today?.pending ?? 0 }}</div>
          <div class="ky-muted ky-small">班次日期 {{ today?.shiftDate }}，状态「待执行」</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">今日已完成</div>
          <div class="ky-stat">{{ today?.done ?? 0 }}</div>
          <div class="ky-muted ky-small">班次日期 {{ today?.shiftDate }}，状态「已完成」</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">今日已跳过</div>
          <div class="ky-stat">{{ today?.skipped ?? 0 }}</div>
          <div class="ky-muted ky-small">班次日期 {{ today?.shiftDate }}，状态「已跳过」</div>
        </div>
        <div class="ky-card" :class="{ 'ky-warn': overdueWarn }">
          <div class="ky-muted">逾期未做</div>
          <div class="ky-stat" :class="{ 'ky-warn-text': overdueWarn }">{{ today?.overdue ?? 0 }}</div>
          <div class="ky-muted ky-small">
            班次日期早于今天、仍是「待执行」；{{ overdueWarn ? '有漏项，按班次日期往前翻任务页补齐' : '没有漏项' }}
          </div>
          <div v-if="overduePageNote" class="ky-page-note">{{ overduePageNote }}</div>
          <router-link to="/care?overdue=1&tab=task" class="ky-link">去看逾期清单</router-link>
        </div>
      </div>

      <org-overdue-strip
        :rows="orgOverdue"
        :denied="orgOverdueDenied"
        :loading="orgOverdueLoading"
        :total="today?.overdue ?? 0"
        mode="home"
        @open="openOrgOverdue"
      />

      <h3 class="ky-sub">床位与在住（当前快照）</h3>
      <div class="ky-grid">
        <div class="ky-card">
          <div class="ky-muted">床位总数</div>
          <div class="ky-stat">{{ totals?.bedTotal ?? 0 }}</div>
          <div class="ky-muted ky-small">空闲 {{ totals?.bedIdle ?? 0 }} · 维修 {{ totals?.bedMaintenance ?? 0 }}</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">床位占用率</div>
          <div class="ky-stat">{{ totals?.bedUsageRate ?? 0 }}%</div>
          <div class="ky-muted ky-small">占用 {{ totals?.bedOccupied ?? 0 }} 床</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">在住长者</div>
          <div class="ky-stat">{{ totals?.residentCount ?? 0 }}</div>
          <div class="ky-muted ky-small">范围内院区合计</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">范围内院区</div>
          <div class="ky-stat">{{ totals?.orgCount ?? 0 }}</div>
          <div class="ky-muted ky-small">{{ data.report.tenantWide ? '整租户范围' : '仅限授权院区' }}</div>
        </div>
      </div>

      <h3 class="ky-sub">本月已出账（{{ billSum?.period ?? '本月' }}）</h3>
      <div v-if="billSum" class="ky-grid">
        <div class="ky-card">
          <div class="ky-muted">已出账金额</div>
          <div class="ky-stat">{{ money(billSum.amount) }}</div>
          <div class="ky-muted ky-small">账单 {{ billSum.billCount }} 张 · 覆盖 {{ billSum.elderCount }} 位老人</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">按院区</div>
          <div class="ky-stat">{{ billSum.byOrg.length }}</div>
          <div class="ky-muted ky-small">{{ orgLine }}</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">按护理档</div>
          <div class="ky-stat">{{ billSum.byCareLevel.length }}</div>
          <div class="ky-muted ky-small">{{ topLevelLine }}</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">账期</div>
          <div class="ky-stat">{{ billSum.period }}</div>
          <div class="ky-muted ky-small">{{ billSum.periodStart }} → {{ billSum.periodEnd }}</div>
        </div>
      </div>
      <div v-else-if="billSumDenied === '403'" class="ky-muted ky-small ky-note">
        当前账号没有「档案管理」权限，看不到账目汇总——上面的床位与照护数字不受影响。
      </div>
      <div v-else-if="billSumDenied === 'fail'" class="ky-muted ky-small ky-note">
        账目汇总加载失败——不影响上面的床位与照护数字。
      </div>
      <div v-else-if="billSumLoading" class="ky-muted ky-small ky-note">账目汇总加载中…</div>
      <div v-if="billSum" class="ky-muted ky-small ky-note">
        {{ billSum.statusNote }}。{{ billSum.scopeNote }}。{{ billSum.hint }}
      </div>
      <div v-if="billSum && billSum.orphanBills > 0" class="ky-muted ky-small ky-note">
        另有 {{ billSum.orphanBills }} 张账单的档案已被删除，判定不了院区，没有算进合计。
      </div>

      <h3 class="ky-sub">近 {{ range?.days ?? 7 }} 天动静</h3>
      <div class="ky-grid">
        <div class="ky-card">
          <div class="ky-muted">新开照护任务</div>
          <div class="ky-stat">{{ totals?.taskTotal ?? 0 }}</div>
          <div class="ky-muted ky-small">
            已跳过 {{ totals?.taskSkipped ?? 0 }} · 未指派 {{ totals?.taskUnassigned ?? 0 }}
          </div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">办理入住</div>
          <div class="ky-stat">{{ totals?.admissionCount ?? 0 }}</div>
          <div class="ky-muted ky-small">按办理时间落在区间内</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">办理退院</div>
          <div class="ky-stat">{{ totals?.dischargeCount ?? 0 }}</div>
          <div class="ky-muted ky-small">按办理时间落在区间内</div>
        </div>
        <div class="ky-card">
          <div class="ky-muted">区间任务完成情况</div>
          <div class="ky-stat">{{ totals?.taskDone ?? 0 }} / {{ totals?.taskTotal ?? 0 }}</div>
          <div class="ky-muted ky-small">已完成 / 新开（区间内）</div>
        </div>
      </div>

      <div v-if="noOrg" class="ky-card ky-empty">
        <div class="ky-muted">
          你当前的数据范围里没有院区，所以床位、在住、任务都是 0。
          这不是「今天没事」，而是账号没有绑定到任何院区——去账号管理给自己的账号绑一个院区，或申请整租户范围。
        </div>
      </div>

      <h3 class="ky-sub">院区明细（近 {{ range?.days ?? 7 }} 天）</h3>
      <el-table v-if="orgs.length" :data="orgs" border size="small" empty-text="没有院区">
        <el-table-column prop="orgName" label="院区" min-width="140" />
        <el-table-column prop="orgType" label="类型" width="80" />
        <el-table-column prop="bedTotal" label="床位" width="70" />
        <el-table-column prop="bedIdle" label="空闲" width="70" />
        <el-table-column prop="bedOccupied" label="占用" width="70" />
        <el-table-column prop="bedUsageRate" label="占用率%" width="90" />
        <el-table-column prop="residentCount" label="在住" width="70" />
        <el-table-column prop="taskTotal" label="任务" width="70" />
        <el-table-column prop="taskPending" label="待执行" width="80" />
        <el-table-column prop="taskDone" label="已完成" width="80" />
        <el-table-column prop="taskSkipped" label="已跳过" width="80" />
        <el-table-column prop="admissionCount" label="入住" width="70" />
        <el-table-column prop="dischargeCount" label="退院" width="70" />
      </el-table>
      <div v-else-if="!noOrg" class="ky-muted ky-empty">范围内没有院区数据。</div>

      <div class="ky-muted ky-small ky-note">{{ reportRange?.scope }}</div>

      <div class="ky-links">
        <router-link to="/care" class="ky-link">去照护执行</router-link>
        <router-link to="/elders" class="ky-link">去长者档案</router-link>
        <router-link to="/reports" class="ky-link">去院区报表</router-link>
      </div>

      <div class="ky-card ky-debug">
        <div class="ky-muted">账号与权限（调试信息）</div>
        <div class="ky-small ky-debug-line">tenantId = {{ auth.tenantId }} · userId = {{ auth.userId }}</div>
        <div v-if="auth.perms.length" class="ky-perm-list">
          <el-tag v-for="p in auth.perms" :key="p" type="success" effect="plain" class="ky-perm-tag">{{ p }}</el-tag>
        </div>
        <div v-else class="ky-muted ky-small ky-empty">当前账号没有任何权限点——账号/角色/档案/床位/报表/照护页都会被 403 拦下。</div>
        <div class="ky-muted ky-small ky-note">token 有效期 {{ auth.info?.expiresInSeconds ?? 0 }} 秒；临近到期前端自动续期，被吊销或停用直接跳回登录页。</div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.ky-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.ky-today-line {
  margin: 4px 0 12px;
  font-size: 13px;
}

.ky-sub {
  margin: 18px 0 10px;
  font-size: 15px;
  font-weight: 600;
}

.ky-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 14px;
}

.ky-stat {
  font-size: 26px;
  font-weight: 600;
  margin: 6px 0;
}

.ky-small {
  font-size: 13px;
}

.ky-warn {
  border-color: #f56c6c;
}

/* v5.57：首页先说清「点进去只看到前一页」，中性浅蓝——红留给漏项本身 */
.ky-page-note {
  margin: 6px 0 4px;
  padding: 6px 10px;
  background: #f2f6ff;
  border-left: 4px solid var(--ky-brand);
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.6;
  color: #2b4a80;
}

.ky-warn-text {
  color: #f56c6c;
}

.ky-empty {
  margin-top: 12px;
}

.ky-note {
  margin-top: 12px;
}

.ky-links {
  display: flex;
  gap: 16px;
  margin-top: 12px;
}

.ky-link {
  font-size: 13px;
  color: var(--el-color-primary);
}

.ky-debug {
  margin-top: 18px;
}

.ky-debug-line {
  margin-top: 8px;
}

.ky-perm-list {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 10px;
}

.ky-err {
  color: #f56c6c;
}
</style>
