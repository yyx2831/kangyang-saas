<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { platformAuditDeadSummary, platformExportAuditLogs, platformListAuditLogs, platformSweepSubscriptions } from '../api'
import { ApiError } from '../api/http'
import type { AuditDeadSummary, AuditLogRow, AuditTargetState } from '../api/types'

const rows = ref<AuditLogRow[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const loading = ref(false)
const sweeping = ref(false)
const exporting = ref(false)
const dead = ref<AuditDeadSummary | null>(null)

const filters = reactive({
  action: '',
  result: '' as '' | 'SUCCESS' | 'ERROR' | 'DENIED',
  from: '',
  to: '',
  targetDead: false,
})

/**
 * 审计明细（v5.7）：`detail` 是 `after_digest` 的原文 JSON，目前只有登录锁定事件
 * （`auth.login.lock`）会写；解析不出来就按「—」显示，不猜。
 */
function detailText(row: AuditLogRow) {
  if (!row.detail) return ''
  try {
    const d = JSON.parse(row.detail) as {
      dimension?: string
      tenantCode?: string | null
      username?: string | null
      ipMasked?: string | null
      failures?: number
      lockSeconds?: number
    }
    const mins = d.lockSeconds && d.lockSeconds > 0 ? Math.round(d.lockSeconds / 60) : 5
    if (d.dimension === 'IP') {
      return `来源 IP · ${d.ipMasked || '未知来源'}（失败 ${d.failures} 次，锁 ${mins} 分钟）`
    }
    const tenant = d.tenantCode || '平台通道'
    return `账号 · ${tenant} / ${d.username || '—'}（失败 ${d.failures} 次，锁 ${mins} 分钟）`
  } catch {
    return ''
  }
}

async function load() {
  loading.value = true
  try {
    const res = await platformListAuditLogs({
      page: page.value,
      size: size.value,
      action: filters.action.trim() || undefined,
      result: filters.result || undefined,
      from: filters.from || undefined,
      to: filters.to || undefined,
      targetDead: filters.targetDead || undefined,
    })
    rows.value = res.records
    total.value = res.total
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    loading.value = false
  }
}

async function loadDead() {
  try {
    dead.value = await platformAuditDeadSummary(30)
  } catch {
    // 汇总只是辅助信息，取不到就退回「暂无」文案，不打断列表
    dead.value = null
  }
}

function search() {
  page.value = 1
  load()
  loadDead()
}

function resultTag(result?: string | null) {
  if (result === 'SUCCESS') return { type: 'success' as const, text: '成功' }
  if (result === 'DENIED') return { type: 'warning' as const, text: '被拒' }
  if (result === 'ERROR') return { type: 'danger' as const, text: '异常' }
  return { type: 'info' as const, text: '—' }
}

/** 对象机构的状态，一律写成中文（不靠颜色，读屏和窄屏都要能读出来） */
function stateText(state?: AuditTargetState | string | null) {
  if (state === 'NORMAL') return '（正常）'
  if (state === 'DISABLED') return '（已停用）'
  if (state === 'EXPIRED') return '（已过期）'
  if (state === 'DELETED') return '（已删除）'
  if (state === 'MISSING') return '（记录指向的机构已不存在）'
  return ''
}

/** 死语境是否真的失效（NORMAL 只是「那个机构现在还活着」） */
function isDead(row: AuditLogRow) {
  return !!row.target && row.target.state !== 'NORMAL'
}

const deadText = computed(() => {
  const d = dead.value
  if (!d) return '死语境：暂时取不到汇总（列表不受影响）。'
  if (!d.deadRows) return '死语境：暂无——没有记录指向已停用 / 已过期 / 已删除 / 已不存在的机构。'
  const names = d.targets
    .slice(0, 3)
    .map((t) => `${t.name || t.code || `#${t.tenantId}`}${stateText(t.state)}`)
    .join('、')
  const trunc = d.targetsTruncated ? `（还有更多，这里只列最近 ${d.limit} 家）` : ''
  return `死语境：${d.deadRows} 条记录指向已失效机构${trunc}——${names}。`
})

async function sweep() {
  try {
    await ElMessageBox.confirm(
      '定时任务每小时第 5 分钟跑一次。手动跑一次与它同一份逻辑，重复跑不会重复迁移（幂等）。要不要现在跑？',
      '手动执行到期清扫',
      { type: 'info', confirmButtonText: '现在跑', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  sweeping.value = true
  try {
    const r = await platformSweepSubscriptions()
    if (r.changed) {
      ElMessage.success(
        `清扫完成：转宽限 ${r.toGrace} 条、转过期 ${r.toExpired} 条、租户置过期 ${r.tenantsExpired} 个（涉及租户 ${r.tenantIds.join('、') || '无'}）`,
      )
    } else {
      ElMessage.success('清扫完成：没有需要迁移的订阅')
    }
    await load()
    await loadDead()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    sweeping.value = false
  }
}

/** 导出交出去的是「一份能直接排序过滤的表」，不是十几页下载：单次最多 2000 条，超出时尾注写明已截断 */
async function exportCsv() {
  exporting.value = true
  try {
    await platformExportAuditLogs({
      action: filters.action.trim() || undefined,
      result: filters.result || undefined,
      from: filters.from || undefined,
      to: filters.to || undefined,
      targetDead: filters.targetDead || undefined,
    })
    ElMessage.success(
      `已按当前筛选导出 CSV${filters.targetDead ? '（只含对象已失效的记录）' : ''}，最多 2000 条，文件末尾写明了筛选条件与是否截断`,
    )
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    exporting.value = false
  }
}

onMounted(() => {
  load()
  loadDead()
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-toolbar">
      <h2 class="ky-title" style="margin: 0">审计日志</h2>
      <el-input
        v-model="filters.action"
        placeholder="动作关键字，如 tenant.override"
        clearable
        style="width: 220px"
        @keyup.enter="search"
        @clear="search"
      />
      <el-select v-model="filters.result" placeholder="全部结果" clearable style="width: 120px" @change="search">
        <el-option label="成功" value="SUCCESS" />
        <el-option label="被拒" value="DENIED" />
        <el-option label="异常" value="ERROR" />
      </el-select>
      <el-date-picker
        v-model="filters.from"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="开始日期"
        style="width: 140px"
      />
      <el-date-picker
        v-model="filters.to"
        type="date"
        value-format="YYYY-MM-DD"
        placeholder="结束日期（当天包含）"
        style="width: 180px"
      />
      <el-button type="primary" plain @click="search">查询</el-button>
      <el-button type="success" plain :loading="exporting" @click="exportCsv">导出 CSV</el-button>
      <el-button type="warning" plain :loading="sweeping" @click="sweep">手动跑到期清扫</el-button>
    </div>

    <div class="ky-card">
      <div class="ky-muted" style="font-size: 13px; margin-bottom: 6px">
        这里只有平台通道自己的操作（开通、启停、换档、覆盖、清扫、平台登录），租户内部的业务操作不进来——
        平台平面不下钻机构数据，也看不到别人机构里谁给哪位老人建了档。
      </div>
      <div class="ky-muted" style="font-size: 13px; margin-bottom: 10px">
        每条记录保留 6 年；失败的操作也记（结果列标「异常」/「被拒」），排查「为什么这家机构突然进不去」时先看这里。
      </div>
      <div class="ky-dead-bar">
        <el-checkbox v-model="filters.targetDead" @change="search">
          只看对象已失效的机构（已停用 / 已过期 / 已删除 / 已不存在）
        </el-checkbox>
      <div class="ky-dead-text">{{ deadText }}</div>
      </div>
      <el-table v-loading="loading" :data="rows" row-key="id" stripe>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="createdAt" label="时间" width="165" />
        <el-table-column prop="action" label="动作" min-width="210" />
        <el-table-column label="结果" width="80">
          <template #default="{ row }">
            <el-tag :type="resultTag(row.result).type" effect="plain">{{ resultTag(row.result).text }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="operatorName" label="操作人" width="110">
          <template #default="{ row }">{{ row.operatorName || '—' }}</template>
        </el-table-column>
        <el-table-column label="对象" width="230">
          <template #default="{ row }">
            <div v-if="row.target">
              <span>租户 #{{ row.target.tenantId }} {{ row.target.name || row.target.code || '（无名称）' }}</span>
              <div :class="isDead(row) ? 'ky-target-dead' : 'ky-muted'">{{ stateText(row.target.state) }}</div>
            </div>
            <div v-else-if="row.resourceType === 'tenant'" class="ky-muted">—（旧记录未带对象）</div>
            <div v-else-if="row.resourceType">
              <span>{{ row.resourceType }}</span>
              <div v-if="row.resourceId" class="ky-muted ky-short">#{{ row.resourceId }}</div>
            </div>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="明细" min-width="220">
          <template #default="{ row }">
            <span v-if="detailText(row)">{{ detailText(row) }}</span>
            <span v-else class="ky-muted">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="ip" label="IP" width="130">
          <template #default="{ row }">{{ row.ip || '—' }}</template>
        </el-table-column>
        <el-table-column label="链路号" min-width="150">
          <template #default="{ row }">
            <span class="ky-muted">{{ row.traceId || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="模块" width="90">
          <template #default="{ row }">{{ row.moduleCode || '—' }}</template>
        </el-table-column>
      </el-table>
      <div class="ky-muted" style="margin-top: 10px; font-size: 13px">
        共 {{ total }} 条{{ filters.targetDead ? '（只算对象已失效的）' : '' }}
      </div>
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="size"
        :total="total"
        :page-sizes="[20, 50, 100]"
        layout="total, sizes, prev, pager, next"
        style="margin-top: 10px; justify-content: flex-end"
        @current-change="load"
        @size-change="search"
      />
    </div>
  </div>
</template>

<style scoped>
.ky-dead-bar {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  margin-bottom: 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}
.ky-dead-text {
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.5;
}
.ky-target-dead {
  font-size: 12px;
  color: var(--el-color-danger);
}
</style>
