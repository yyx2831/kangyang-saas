<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { backfillOccupancySnapshot, exportCampusReport, exportCampusTrend, getCampusReport, getCampusTrend, recordOccupancySnapshot } from '../api'
import type { CampusReport, CampusTrend, ResidentSource } from '../api/types'

const loading = ref(false)
const exporting = ref(false)
const report = ref<CampusReport | null>(null)
/** 日期区间：[起, 止]，空表示不带时间维度（任务与出入院为全量累计） */
const dateRange = ref<[string, string] | null>(null)

const orgs = computed(() => report.value?.orgs ?? [])
const totals = computed(() => report.value?.totals ?? null)
const tenantWide = computed(() => report.value?.tenantWide ?? true)
const range = computed(() => report.value?.range ?? null)

// ---------------- 趋势（v3.9） ----------------

const trendLoading = ref(false)
const trend = ref<CampusTrend | null>(null)
const trendGroupBy = ref<'DAY' | 'WEEK'>('DAY')
/** 0 = 不钉院区，统计「我数据范围内的全部院区」 */
const trendOrgId = ref(0)
/** 趋势 CSV 导出的 loading，与查询分开，避免两个按钮一起转圈 */
const trendExporting = ref(false)
/** v4.6 在住快照两个动作各一个 loading（记录今天 / 回填区间） */
const snapshotBusy = ref(false)

/** 在住来源的中文：实测/回填/混合/反推——用户是盲人，来源必须写在文案里，不能靠颜色 */
function residentSourceText(s?: ResidentSource): string {
  if (s === 'SNAPSHOT') return '实测'
  if (s === 'BACKFILL') return '回填'
  if (s === 'MIXED') return '混合'
  return '反推'
}

/** 记录「今天」的在住快照（只记你数据范围内的院区），成功后重查趋势 */
async function doRecordOccupancy() {
  snapshotBusy.value = true
  try {
    const r = await recordOccupancySnapshot()
    ElMessage.success(`已记录 ${r.date} 的在住快照：${r.nodes} 个院区、${r.written} 行（来源：当日实测）`)
    await loadTrend()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    snapshotBusy.value = false
  }
}

/** 用当前趋势区间回填历史在住（服务端只补今天之前、已有实测行的日期不覆盖） */
async function doBackfillOccupancy() {
  const [from, to] = trendRange.value ?? []
  if (!from || !to) {
    ElMessage.warning('回填需要区间：先用上方的起止日期选好区间')
    return
  }
  snapshotBusy.value = true
  try {
    const r = await backfillOccupancySnapshot({ from, to })
    ElMessage.success(`已回填 ${r.from} 至 ${r.to}：${r.days} 天 × ${r.nodes} 个院区 = ${r.written} 行（流水反推，标为「回填」）`)
    await loadTrend()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    snapshotBusy.value = false
  }
}

/** 本地日期 n 天前，yyyy-MM-dd（不用 toISOString，避免 UTC 跨日） */
function daysAgo(n: number): string {
  const d = new Date()
  d.setDate(d.getDate() - n)
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

/** 趋势默认看最近 7 天（含今天），区间必填——趋势没有区间就不成立 */
const trendRange = ref<[string, string]>([daysAgo(6), daysAgo(0)])

const trendTotals = computed(() => trend.value?.totals ?? null)
const trendBuckets = computed(() => trend.value?.buckets ?? [])
/** v4.5 按院区并列：一条 = 一个院区（钉院区时也是这一条，与合计等价） */
const trendCampuses = computed(() => trend.value?.campuses ?? [])
/** 多于一个院区时才展示并列块——单院区看完合计就够，不必再复读一遍 */
const multiCampus = computed(() => trendCampuses.value.length > 1)

function query() {
  const [from, to] = dateRange.value ?? []
  return from && to ? { from, to } : {}
}

async function load() {
  loading.value = true
  try {
    report.value = await getCampusReport(query())
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function loadTrend() {
  const [from, to] = trendRange.value ?? []
  if (!from || !to) {
    ElMessage.warning('趋势必须带区间：趋势没有区间就不成立，请先选起止日期')
    return
  }
  trendLoading.value = true
  try {
    const params: { from: string; to: string; groupBy: 'DAY' | 'WEEK'; orgId?: number } = {
      from,
      to,
      groupBy: trendGroupBy.value
    }
    if (trendOrgId.value > 0) {
      params.orgId = trendOrgId.value
    }
    trend.value = await getCampusTrend(params)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    trendLoading.value = false
  }
}

async function doTrendExport() {
  const [from, to] = trendRange.value ?? []
  if (!from || !to) {
    ElMessage.warning('趋势必须带区间：趋势没有区间就不成立，请先选起止日期')
    return
  }
  trendExporting.value = true
  try {
    const params: { from: string; to: string; groupBy: 'DAY' | 'WEEK'; orgId?: number } = {
      from,
      to,
      groupBy: trendGroupBy.value
    }
    if (trendOrgId.value > 0) {
      params.orgId = trendOrgId.value
    }
    await exportCampusTrend(params)
    ElMessage.success('已导出趋势 CSV（一行 = 一个桶 × 一个院区，可直接用 Excel 打开或按院区分组画线）')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    trendExporting.value = false
  }
}

async function doExport() {
  exporting.value = true
  try {
    await exportCampusReport(query())
    ElMessage.success('已导出 CSV（与页面同一份聚合数，可直接用 Excel 打开）')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    exporting.value = false
  }
}

function resetRange() {
  dateRange.value = null
  load()
}

/** 净变化带符号：正数净增、负数净减，0 显示 0 */
function signed(n: number): string {
  return n > 0 ? `+${n}` : String(n)
}

/** 完成率：null 显示「—」，不拿 0 冒充 */
function pct(v: number | null): string {
  return v === null ? '—' : `${v}%`
}

onMounted(() => {
  load()
  loadTrend()
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-page-head">
      <h2>院区报表</h2>
      <div class="ky-tools">
        <el-date-picker
          v-model="dateRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          range-separator="至"
          start-placeholder="开始日期"
          end-placeholder="结束日期"
          :clearable="true"
          style="width: 260px"
          @change="load"
        />
        <el-button v-if="dateRange" @click="resetRange">清空区间</el-button>
        <el-button :loading="loading" @click="load">刷新</el-button>
        <el-button type="primary" :loading="exporting" @click="doExport">导出 CSV</el-button>
      </div>
    </div>

    <el-alert
      v-if="!tenantWide"
      type="warning"
      :closable="false"
      show-icon
      style="margin-top: 12px"
      :title="`你的数据范围只到本院区（org ${report?.scopeOrgIds.join('、') || '—' }），下面只是本院区的数，不是全机构。`"
    />
    <el-alert
      v-else
      type="info"
      :closable="false"
      show-icon
      style="margin-top: 12px"
      title="数据范围覆盖整个租户：所有院区都列在下面，可以直接横向比较。"
    />
    <el-alert
      v-if="range"
      :type="range.applied ? 'success' : 'info'"
      :closable="false"
      show-icon
      style="margin-top: 8px"
      :title="range.scope"
    />

    <div v-if="totals" class="ky-grid" style="margin-top: 14px">
      <div class="ky-card">
        <div class="ky-muted">院区数</div>
        <div class="ky-stat">{{ totals.orgCount }}</div>
        <div class="ky-muted ky-small">{{ tenantWide ? '全租户 ORG/CAMPUS 节点' : '你可见的院区' }}</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">床位总数</div>
        <div class="ky-stat">{{ totals.bedTotal }}</div>
        <div class="ky-muted ky-small">空闲 {{ totals.bedIdle }} · 占用 {{ totals.bedOccupied }} · 维护 {{ totals.bedMaintenance }}</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">床位使用率</div>
        <div class="ky-stat">{{ totals.bedUsageRate }}%</div>
        <div class="ky-muted ky-small">占用 / 总数，服务端算好；当前快照，不受区间影响</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">在住人数</div>
        <div class="ky-stat">{{ totals.residentCount }}</div>
        <div class="ky-muted ky-small">按档案当前床位归院区；当前快照</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">照护任务</div>
        <div class="ky-stat">{{ totals.taskTotal }}</div>
        <div class="ky-muted ky-small">待完成 {{ totals.taskPending }} · 已完成 {{ totals.taskDone }} · 已跳过 {{ totals.taskSkipped }}</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">{{ range?.applied ? '区间入住 / 退院' : '累计入住 / 退院' }}</div>
        <div class="ky-stat">{{ totals.admissionCount }} / {{ totals.dischargeCount }}</div>
        <div class="ky-muted ky-small">不计转床与暂离（转床不产生新在住，暂离仍占床）</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">未挂院区任务</div>
        <div class="ky-stat">{{ totals.taskUnassigned }}</div>
        <div class="ky-muted ky-small">租户公共池（org_id 为空），不计入院区行</div>
      </div>
    </div>

    <el-table v-loading="loading" :data="orgs" border stripe style="margin-top: 14px">
      <el-table-column label="院区" min-width="200">
        <template #default="{ row }">
          <span>{{ row.orgName }}</span>
          <el-tag size="small" :type="row.orgType === 'CAMPUS' ? 'warning' : 'success'" style="margin-left: 6px">
            {{ row.orgType }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="bedTotal" label="床位" width="90" />
      <el-table-column prop="bedIdle" label="空闲" width="90" />
      <el-table-column prop="bedOccupied" label="占用" width="90" />
      <el-table-column prop="bedMaintenance" label="维护" width="90" />
      <el-table-column label="使用率" width="110">
        <template #default="{ row }">{{ row.bedUsageRate }}%</template>
      </el-table-column>
      <el-table-column prop="residentCount" label="在住" width="90" />
      <el-table-column prop="taskTotal" label="任务" width="90" />
      <el-table-column prop="taskPending" label="待完成" width="100" />
      <el-table-column prop="taskDone" label="已完成" width="100" />
      <el-table-column prop="taskSkipped" label="已跳过" width="100" />
      <el-table-column :label="range?.applied ? '区间入住' : '累计入住'" width="100">
        <template #default="{ row }">{{ row.admissionCount }}</template>
      </el-table-column>
      <el-table-column :label="range?.applied ? '区间退院' : '累计退院'" width="100">
        <template #default="{ row }">{{ row.dischargeCount }}</template>
      </el-table-column>
    </el-table>

    <div v-if="totals" class="ky-muted ky-small" style="margin-top: 10px">
      合计 {{ totals.orgCount }} 个院区、{{ totals.bedTotal }} 张床位、{{ totals.taskTotal }} 条任务、
      {{ totals.residentCount }} 位在住、{{ totals.admissionCount }} 次入住 / {{ totals.dischargeCount }} 次退院；
      另有 {{ totals.taskUnassigned }} 条任务没挂院区（公共池），所以院区行任务数之和 + 公共池 = 任务总数。
    </div>

    <div class="ky-page-head" style="margin-top: 26px">
      <h3 class="ky-h3">趋势：在住曲线与任务完成率</h3>
      <div class="ky-tools">
        <el-date-picker
          v-model="trendRange"
          type="daterange"
          value-format="YYYY-MM-DD"
          range-separator="至"
          start-placeholder="起点"
          end-placeholder="终点"
          :clearable="false"
          style="width: 250px"
          @change="loadTrend"
        />
        <el-radio-group v-model="trendGroupBy" @change="loadTrend">
          <el-radio value="DAY">按日</el-radio>
          <el-radio value="WEEK">按周</el-radio>
        </el-radio-group>
        <el-select v-model="trendOrgId" style="width: 200px" @change="loadTrend">
          <el-option :value="0" label="全部院区（我的范围）" />
          <el-option v-for="o in orgs" :key="o.orgId" :value="o.orgId" :label="o.orgName" />
        </el-select>
        <el-button :loading="trendLoading" @click="loadTrend">查询趋势</el-button>
        <el-button :loading="trendExporting" @click="doTrendExport">导出趋势 CSV</el-button>
        <el-button :loading="snapshotBusy" @click="doRecordOccupancy">记录今日在住</el-button>
        <el-button :loading="snapshotBusy" @click="doBackfillOccupancy">回填区间在住</el-button>
      </div>
    </div>

    <el-alert
      v-if="trend"
      type="info"
      :closable="false"
      show-icon
      style="margin-top: 8px"
      :title="`统计口径：${trend.range.from} 至 ${trend.range.to}，${trend.groupBy === 'DAY' ? '按日' : '按周'}分桶；${trend.range.scope}`"
    />

    <div v-if="trendTotals" class="ky-grid" style="margin-top: 12px">
      <div class="ky-card">
        <div class="ky-muted">趋势桶数</div>
        <div class="ky-stat">{{ trendTotals.bucketCount }}</div>
        <div class="ky-muted ky-small">
          {{ trend?.groupBy === 'WEEK' ? '按周：自区间起点起每 7 天一个桶，末桶可能不足 7 天' : '按日：一天一个桶' }}
        </div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">区间新开任务 / 完成率</div>
        <div class="ky-stat">
          {{ trendTotals.taskTotal }} / {{ trendTotals.taskDoneRate === null ? '—' : trendTotals.taskDoneRate + '%' }}
        </div>
        <div class="ky-muted ky-small">
          已完成 {{ trendTotals.taskDone }} 条；公共池 {{ trendTotals.taskUnassigned }} 条没挂院区，不计入任何桶
        </div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">区间入住 / 退院</div>
        <div class="ky-stat">{{ trendTotals.admissionCount }} / {{ trendTotals.dischargeCount }}</div>
        <div class="ky-muted ky-small">净增 {{ signed(trendTotals.admissionCount - trendTotals.dischargeCount) }} 人（入住减退院）</div>
      </div>
      <div class="ky-card">
        <div class="ky-muted">期末在住（趋势 / 当前快照）</div>
        <div class="ky-stat">{{ trendTotals.residentEnd }} / {{ trendTotals.residentSnapshot }}</div>
        <div class="ky-muted ky-small">
          期初 {{ trendTotals.residentStart }} 人；差额 {{ signed(trendTotals.residentDrift) }}，0 表示趋势末值与档案当前床位完全对得上；末桶来源：
          {{ residentSourceText(trendTotals.residentSource) }}（区间内 {{ trendTotals.snapshotBuckets }} / {{ trendTotals.bucketCount }} 个桶用了快照行）
        </div>
      </div>
    </div>

    <el-table
      v-if="trend"
      v-loading="trendLoading"
      :data="trendBuckets"
      border
      stripe
      empty-text="这个区间内没有任何任务或入住/退院记录"
      style="margin-top: 12px"
    >
      <el-table-column label="桶（起始日）" min-width="160">
        <template #default="{ row }">
          <span>{{ row.label }}</span>
          <span v-if="row.to !== row.from" class="ky-muted ky-small">（至 {{ row.to }}）</span>
        </template>
      </el-table-column>
      <el-table-column prop="taskTotal" label="新开任务" width="100" />
      <el-table-column prop="taskDone" label="已完成" width="90" />
      <el-table-column prop="taskPending" label="待完成" width="90" />
      <el-table-column prop="taskSkipped" label="已跳过" width="90" />
      <el-table-column label="完成率" width="100">
        <template #default="{ row }">{{ row.taskDoneRate === null ? '—' : row.taskDoneRate + '%' }}</template>
      </el-table-column>
      <el-table-column prop="admissionCount" label="入住" width="80" />
      <el-table-column prop="dischargeCount" label="退院" width="80" />
      <el-table-column label="净变化" width="90">
        <template #default="{ row }">{{ signed(row.netChange) }}</template>
      </el-table-column>
      <el-table-column prop="residentEnd" label="期末在住" width="100" />
      <el-table-column label="在住来源" width="100">
        <template #default="{ row }">{{ residentSourceText(row.residentSource) }}</template>
      </el-table-column>
    </el-table>

    <h4 v-if="multiCampus" class="ky-h4">
      按院区并列：{{ trendCampuses.length }} 条曲线（每个院区一条，与上面合计用同一段 SQL、同一套入桶规则）
    </h4>
    <el-alert
      v-if="multiCampus && trend?.range.seriesTruncated"
      type="warning"
      :closable="false"
      show-icon
      style="margin-top: 8px"
      :title="`院区数超过服务端上限（12 个），下面只列前 12 条；要看全部请钉院区逐个查`"
    />
    <div v-for="s in trendCampuses" v-if="multiCampus" :key="s.orgId" class="ky-card" style="margin-top: 12px">
      <div>
        <span class="ky-series-title">院区：{{ s.orgName }}</span>
        <el-tag size="small" :type="s.orgType === 'CAMPUS' ? 'warning' : 'success'" style="margin-left: 6px">
          {{ s.orgType }}
        </el-tag>
        <span class="ky-muted ky-small" style="margin-left: 6px">#{{ s.orgId }}</span>
      </div>
      <div class="ky-muted ky-small" style="margin-top: 4px">
        期初 {{ s.totals.residentStart }} 人 → 期末 {{ s.totals.residentEnd }} 人（当前快照 {{ s.totals.residentSnapshot }}，差
        {{ signed(s.totals.residentDrift) }}；末桶来源 {{ residentSourceText(s.totals.residentSource) }}，{{ s.totals.snapshotBuckets }} /
        {{ s.totals.bucketCount }} 个桶用了快照行）；区间新开任务 {{ s.totals.taskTotal }} 条、完成率
        {{ pct(s.totals.taskDoneRate) }}；入住 {{ s.totals.admissionCount }} / 退院 {{ s.totals.dischargeCount }}
      </div>
      <el-table :data="s.buckets" size="small" border stripe style="margin-top: 8px">
        <el-table-column label="桶（起始日）" min-width="150">
          <template #default="{ row }">
            <span>{{ row.label }}</span>
            <span v-if="row.to !== row.from" class="ky-muted ky-small">（至 {{ row.to }}）</span>
          </template>
        </el-table-column>
        <el-table-column prop="residentEnd" label="期末在住" width="100" />
        <el-table-column label="在住来源" width="100">
          <template #default="{ row }">{{ residentSourceText(row.residentSource) }}</template>
        </el-table-column>
        <el-table-column prop="taskTotal" label="新开任务" width="100" />
        <el-table-column prop="taskDone" label="已完成" width="90" />
        <el-table-column label="完成率" width="100">
          <template #default="{ row }">{{ pct(row.taskDoneRate) }}</template>
        </el-table-column>
        <el-table-column label="净变化" width="90">
          <template #default="{ row }">{{ signed(row.netChange) }}</template>
        </el-table-column>
      </el-table>
    </div>

    <div v-if="trendTotals" class="ky-muted ky-small" style="margin-top: 10px">
      趋势口径：桶里的任务数按创建时间归桶（已跳过也算新开）、入住/退院按办理时间归桶；
      期末在住优先取当日快照（我们每天 23:55 记一次，也可点「记录今日在住」手动补），
      该范围每个院区那天都有快照行才算覆盖，缺一行就退回流水反推（累计入住减累计退院）。
      每行的「在住来源」写明它是实测、回填还是反推：回填是拿历史流水推出来再冻结的，不是当天真数；
      反推则连快照都没有。当前快照 {{ trendTotals.residentSnapshot }} 人只用于最后对账。
    </div>
  </div>
</template>

<style scoped>
.ky-page {
  padding: 16px 20px 24px;
}
.ky-page-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.ky-page-head h2 {
  margin: 0;
  font-size: 18px;
}
.ky-h3 {
  margin: 0;
  font-size: 16px;
}
.ky-h4 {
  margin: 22px 0 0;
  font-size: 15px;
}
.ky-series-title {
  font-weight: 600;
}
.ky-tools {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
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
</style>
