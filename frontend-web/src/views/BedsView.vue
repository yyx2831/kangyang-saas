<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { createBed, deleteBed, getCampusReport, listBeds, updateBed } from '../api'
import type { Bed, BedCreatePayload } from '../api/types'

const loading = ref(false)
const rows = ref<Bed[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const query = reactive({ keyword: '', status: '' })

/** 可建床的组织节点：直接取院区报表里的院区清单，院区管理员只有自己那一个，默认就填它 */
const orgOptions = ref<{ id: number; name: string }[]>([])
const tenantWide = ref(true)

const dialogVisible = ref(false)
const form = reactive<BedCreatePayload>({ orgId: 1, roomNo: '', bedNo: '', bedType: '护理床' })
const saving = ref(false)

const statusText: Record<string, string> = {
  IDLE: '空闲',
  OCCUPIED: '占用',
  MAINTENANCE: '维护',
}

async function load() {
  loading.value = true
  try {
    const res = await listBeds({ page: page.value, size: size.value, keyword: query.keyword, status: query.status })
    rows.value = res.records
    total.value = res.total
  } finally {
    loading.value = false
  }
}

async function loadOrgOptions() {
  try {
    const rep = await getCampusReport()
    tenantWide.value = rep.tenantWide
    orgOptions.value = rep.orgs.map((o) => ({ id: o.orgId, name: o.orgName }))
  } catch {
    // 报表不可用不挡床位页：退回手填组织编号
    orgOptions.value = []
  }
}

function defaultOrgId() {
  if (!orgOptions.value.length) return 1
  return orgOptions.value[0].id
}

function openCreate() {
  form.orgId = defaultOrgId()
  form.roomNo = ''
  form.bedNo = ''
  form.bedType = '护理床'
  dialogVisible.value = true
}

async function submit() {
  if (!form.bedNo.trim()) {
    ElMessage.warning('床位号不能为空')
    return
  }
  saving.value = true
  try {
    await createBed({ ...form, bedNo: form.bedNo.trim() })
    ElMessage.success('床位已创建')
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function changeStatus(row: Bed, status: string) {
  try {
    await updateBed(row.id, { status })
    ElMessage.success(`床位 ${row.bedNo} → ${statusText[status]}`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function remove(row: Bed) {
  try {
    await ElMessageBox.confirm(
      `删除床位 ${row.bedNo}？只有空闲床位能删，删掉后编号可重建。`,
      '删除确认',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteBed(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

onMounted(async () => {
  await loadOrgOptions()
  await load()
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-page-head">
      <h2>床位管理</h2>
      <div class="ky-tools">
        <el-input v-model="query.keyword" placeholder="床位号或房间号" clearable style="width: 200px" @keyup.enter="load" />
        <el-select v-model="query.status" placeholder="全部状态" clearable style="width: 130px">
          <el-option label="空闲" value="IDLE" />
          <el-option label="占用" value="OCCUPIED" />
          <el-option label="维护" value="MAINTENANCE" />
        </el-select>
        <el-button type="primary" @click="load">查询</el-button>
        <el-button @click="openCreate">新建床位</el-button>
      </div>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="占用状态只能由入住流程写入：手工只能切空闲/维护，避免床位与老人档案各说各话。"
    />
    <el-alert
      v-if="!tenantWide"
      type="warning"
      :closable="false"
      show-icon
      style="margin-top: 8px"
      title="你的数据范围只到本院区：列表只显示本院区床位，跨院区床位改/删/建都会被服务端拦下。"
    />

    <el-table v-loading="loading" :data="rows" border stripe style="margin-top: 12px">
      <el-table-column prop="id" label="ID" width="70" />
      <el-table-column label="院区" min-width="180">
        <template #default="{ row }">
          <span>{{ row.orgName || '—' }}</span>
          <span class="ky-muted" style="margin-left: 6px">#{{ row.orgId }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="roomNo" label="房间" width="110" />
      <el-table-column prop="bedNo" label="床位号" width="130" />
      <el-table-column prop="bedType" label="类型" width="110" />
      <el-table-column label="状态" width="110">
        <template #default="{ row }">
          <el-tag :type="row.status === 'IDLE' ? 'success' : row.status === 'OCCUPIED' ? 'warning' : 'info'">
            {{ statusText[row.status] || row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="260">
        <template #default="{ row }">
          <el-button
            size="small"
            @click="changeStatus(row, row.status === 'MAINTENANCE' ? 'IDLE' : 'MAINTENANCE')"
          >
            {{ row.status === 'MAINTENANCE' ? '恢复空闲' : '转维护' }}
          </el-button>
          <el-button size="small" type="danger" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      v-model:current-page="page"
      v-model:page-size="size"
      :total="total"
      :page-sizes="[10, 20, 50]"
      layout="total, sizes, prev, pager, next"
      style="margin-top: 12px; justify-content: flex-end"
      @current-change="load"
      @size-change="load"
    />

    <el-dialog v-model="dialogVisible" title="新建床位" width="480px">
      <el-form label-width="90px">
        <el-form-item label="组织节点">
          <el-select v-if="orgOptions.length" v-model.number="form.orgId" style="width: 100%">
            <el-option v-for="o in orgOptions" :key="o.id" :label="`${o.name}（#${o.id}）`" :value="o.id" />
          </el-select>
          <el-input v-else v-model.number="form.orgId" type="number" />
        </el-form-item>
        <el-form-item label="房间号"><el-input v-model="form.roomNo" placeholder="如 R-301" /></el-form-item>
        <el-form-item label="床位号"><el-input v-model="form.bedNo" placeholder="如 A-01" /></el-form-item>
        <el-form-item label="床位类型"><el-input v-model="form.bedType" placeholder="护理床 / 普通床" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
      </template>
    </el-dialog>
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
}
.ky-page-head h2 {
  margin: 0;
  font-size: 18px;
}
.ky-tools {
  display: flex;
  gap: 8px;
}
</style>
