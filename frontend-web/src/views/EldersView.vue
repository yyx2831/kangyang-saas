<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  billSummary,
  bulkPublicPool,
  createElder,
  deleteElder,
  exportElders,
  getCampusReport,
  getElder,
  listBeds,
  listElders,
  updateElder,
} from '../api'
import type { Bed, BillSummary, Elder, ElderCreatePayload } from '../api/types'
import ElderDetailPanel from '../components/ElderDetailPanel.vue'
import { useAuthStore } from '../stores/auth'

const auth = useAuthStore()
const canBed = auth.hasPerm('data.bed.manage')
const canCare = auth.hasPerm('data.care.manage')
const canElder = auth.hasPerm('data.elder.manage')
const router = useRouter()

const loading = ref(false)
const rows = ref<Elder[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const query = reactive({ keyword: '', status: '' })

/** 表格多选（v4.9）：只用于「批量置回公共池」，翻页/查询后自动清空 */
const selected = ref<Elder[]>([])
const exporting = ref(false)
const pooling = ref(false)

const beds = ref<Bed[]>([])
const bedLabel = (id?: number | null) => {
  if (!id) return '—'
  const b = beds.value.find((x) => x.id === id)
  return b ? `${b.roomNo ? b.roomNo + '/' : ''}${b.bedNo}` : `#${id}`
}

/** 归属院区候选（来自院区报表；拿不到权限时下拉为空，留空交给后端按本人组织归属） */
const orgOptions = ref<{ id: number; name: string }[]>([])

const genderText: Record<string, string> = { MALE: '男', FEMALE: '女', UNKNOWN: '未知' }
const statusText: Record<string, string> = { IN_CARE: '在住', LEFT: '离院', DECEASED: '身故' }
const careLevels = ['自理', '半失能', '失能', '特级']
const bloodTypes = ['A', 'B', 'AB', 'O', '未知']

const dialogVisible = ref(false)
const editingId = ref<number | null>(null)
const editingBedId = ref<number | null>(null)
const editingOrgId = ref<number>(0)
/** 在住档案的归属随床位走：下拉置灰，避免造出「档案归 A 院区、床位在 B 院区」的矛盾 */
const orgLocked = () => editingId.value !== null && editingBedId.value !== null
const saving = ref(false)
const form = reactive({
  elderNo: '',
  name: '',
  gender: 'UNKNOWN',
  birthDate: '',
  idCard: '',
  phone: '',
  address: '',
  bloodType: '',
  allergiesText: '',
  medicalHistoryText: '',
  chronicDiseasesText: '',
  status: 'IN_CARE',
  careLevel: '',
  remark: '',
  /** 0 = 公共池（不归属院区）；>0 = 具体院区组织 id */
  orgId: 0,
})

const drawerVisible = ref(false)
const detail = ref<Elder | null>(null)

function splitText(v: string): string[] | undefined {
  const arr = v.split(/[,，、\s]+/).map((s) => s.trim()).filter(Boolean)
  return arr.length ? arr : undefined
}

function jsonToText(v: unknown): string {
  if (v == null) return ''
  if (Array.isArray(v)) return v.join('，')
  return String(v)
}

async function load() {
  loading.value = true
  try {
    const res = await listElders({ page: page.value, size: size.value, keyword: query.keyword, status: query.status })
    rows.value = res.records
    total.value = res.total
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

/**
 * v5.61 顶部合计条：本月「已经出了多少账」（只读）。
 * 与表格分页无关——它是「这个月你范围里全部账单」的合计，不是「这一页」的合计，所以不随查询/翻页变。
 * 拉不到就整条不显示（没有 data.elder.manage 时本来也会 403），不挡档案主流程。
 */
const billSum = ref<BillSummary | null>(null)

async function loadBillSummary() {
  if (!canElder) return
  try {
    billSum.value = await billSummary()
  } catch {
    billSum.value = null
  }
}

/** 金额统一两位小数、带 ¥ */
function money(v: number | string | null | undefined) {
  const n = Number(v ?? 0)
  return `¥${n.toFixed(2)}`
}

async function loadBeds() {
  if (!canBed) return
  try {
    const res = await listBeds({ page: 1, size: 200 })
    beds.value = res.records
  } catch {
    // 床位列表只是辅助展示，失败不影响档案主流程
  }
}

async function loadOrgOptions() {
  try {
    const rep = await getCampusReport()
    orgOptions.value = rep.orgs.map((o) => ({ id: o.orgId, name: o.orgName }))
  } catch {
    // 报表不可用（缺 data.report.view）时下拉留空：建档归属交给后端按本人组织兜底
    orgOptions.value = []
  }
}

function openCreate() {
  editingId.value = null
  editingBedId.value = null
  editingOrgId.value = 0
  Object.assign(form, {
    elderNo: '',
    name: '',
    gender: 'UNKNOWN',
    birthDate: '',
    idCard: '',
    phone: '',
    address: '',
    bloodType: '',
    allergiesText: '',
    medicalHistoryText: '',
    chronicDiseasesText: '',
    status: 'IN_CARE',
    careLevel: '',
    remark: '',
    orgId: 0,
  })
  dialogVisible.value = true
}

function openEdit(row: Elder) {
  editingId.value = row.id
  editingBedId.value = row.currentBedId ?? null
  editingOrgId.value = row.orgId ?? 0
  Object.assign(form, {
    elderNo: row.elderNo,
    name: row.name,
    gender: row.gender ?? 'UNKNOWN',
    birthDate: row.birthDate ?? '',
    idCard: '',
    phone: '',
    address: row.address ?? '',
    bloodType: row.bloodType ?? '',
    allergiesText: jsonToText(row.allergies),
    medicalHistoryText: jsonToText(row.medicalHistory),
    chronicDiseasesText: jsonToText(row.chronicDiseases),
    status: row.status,
    careLevel: row.careLevel ?? '',
    remark: row.remark ?? '',
    orgId: row.orgId ?? 0,
  })
  editingOrgId.value = row.orgId ?? 0
  dialogVisible.value = true
}

async function submit() {
  if (!form.elderNo.trim() || !form.name.trim()) {
    ElMessage.warning('院内编号与姓名必填')
    return
  }
  const base: ElderCreatePayload = {
    elderNo: form.elderNo.trim(),
    name: form.name.trim(),
    gender: form.gender,
    birthDate: form.birthDate || null,
    address: form.address || undefined,
    bloodType: form.bloodType || undefined,
    allergies: splitText(form.allergiesText),
    medicalHistory: splitText(form.medicalHistoryText),
    chronicDiseases: splitText(form.chronicDiseasesText),
    status: form.status,
    careLevel: form.careLevel || undefined,
    remark: form.remark || undefined,
  }
  if (form.idCard.trim()) base.idCard = form.idCard.trim()
  if (form.phone.trim()) base.phone = form.phone.trim()
  if (editingId.value === null) {
    // 建档：0 = 公共池，>0 = 指定院区；都显式下发，避免「不传」在管理员账号下变成自动归属
    base.orgId = form.orgId
  } else if (form.orgId !== editingOrgId.value) {
    // 编辑：只有真正改了归属才下发（置回公共池传 0；在住档案后端会拒绝与床位院区冲突的值）
    base.orgId = form.orgId
  }

  saving.value = true
  try {
    if (editingId.value) {
      await updateElder(editingId.value, base)
      ElMessage.success('档案已更新')
    } else {
      await createElder(base)
      ElMessage.success('档案已创建')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    saving.value = false
  }
}

async function openDetail(row: Elder) {
  try {
    detail.value = await getElder(row.id)
  } catch (e) {
    ElMessage.error((e as Error).message)
    return
  }
  drawerVisible.value = true
}

/** 从档案直接进照护执行：把 elderId 带过去，闭环少点两次选择 */
function toCare(row: Elder) {
  router.push({ path: '/care', query: { elderId: String(row.id) } })
}

function onSelectionChange(rows: Elder[]) {
  selected.value = rows
}

/** 导出当前筛选结果（与列表同一份条件）：2000 条以内一次导完，超出后端会在尾注写明已截断 */
async function exportCsv() {
  exporting.value = true
  try {
    await exportElders({ keyword: query.keyword, status: query.status })
    ElMessage.success('导出已开始，文件在浏览器下载目录')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    exporting.value = false
  }
}

async function bulkToPool() {
  if (!selected.value.length) return
  const head = selected.value.map((r) => r.name).slice(0, 3).join('、')
  const more = selected.value.length > 3 ? ' 等' : ''
  try {
    await ElMessageBox.confirm(
      `把选中的 ${selected.value.length} 条档案置回公共池？（${head}${more}）置回后档案不归属任何院区；在住档案的归属随床位走，后端会整批退回。`,
      '批量置回公共池',
      { type: 'warning' },
    )
  } catch {
    return
  }
  pooling.value = true
  try {
    const res = await bulkPublicPool(selected.value.map((r) => r.id))
    ElMessage.success(`已把 ${res.cleared} 条档案置回公共池（其中 ${res.skipped} 条本来就在公共池）`)
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    pooling.value = false
  }
}

async function remove(row: Elder) {
  try {
    await ElMessageBox.confirm(
      `删除档案 ${row.name}（${row.elderNo}）？逻辑删除：联系人一并失效，编号可重建，历史留痕在库里。`,
      '删除确认',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteElder(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function onChanged() {
  await load()
  await loadBeds()
  if (detail.value) {
    detail.value = await getElder(detail.value.id)
  }
}

onMounted(async () => {
  await Promise.all([load(), loadBeds(), loadOrgOptions(), loadBillSummary()])
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-page-head">
      <h2>长者档案</h2>
      <div class="ky-tools">
        <el-input v-model="query.keyword" placeholder="姓名或院内编号" clearable style="width: 200px" @keyup.enter="load" />
        <el-select v-model="query.status" placeholder="全部状态" clearable style="width: 120px">
          <el-option label="在住" value="IN_CARE" />
          <el-option label="离院" value="LEFT" />
          <el-option label="身故" value="DECEASED" />
        </el-select>
        <el-button type="primary" @click="load">查询</el-button>
        <el-button @click="openCreate">建档</el-button>
        <el-button v-if="canElder" :loading="exporting" @click="exportCsv">导出 CSV</el-button>
        <el-button
          v-if="canElder"
          type="warning"
          plain
          :disabled="!selected.length"
          :loading="pooling"
          @click="bulkToPool"
        >
          置回公共池（{{ selected.length }} 条）
        </el-button>
      </div>
    </div>

    <div v-if="billSum" class="bill-sum-line">
      <span class="bill-sum-money">{{ money(billSum.amount) }}</span>
      <span class="bill-sum-text">
        {{ billSum.period }} 本月已出账 · {{ billSum.billCount }} 张账单 · 覆盖 {{ billSum.elderCount }} 位老人
      </span>
      <span class="bill-sum-note">
        （不是已收账；只统计你数据范围内的院区，公共池一并计入。金额与分页无关）
      </span>
    </div>
    <div v-if="billSum && billSum.orphanBills > 0" class="bill-sum-note">
      另有 {{ billSum.orphanBills }} 张账单的档案已被删除，判定不了院区，没有算进合计。
    </div>

    <el-table v-loading="loading" :data="rows" border stripe @selection-change="onSelectionChange">
      <el-table-column v-if="canElder" type="selection" width="44" />
      <el-table-column prop="elderNo" label="院内编号" width="140" />
      <el-table-column prop="name" label="姓名" width="110" />
      <el-table-column label="性别" width="70">
        <template #default="{ row }">{{ genderText[row.gender ?? ''] || '—' }}</template>
      </el-table-column>
      <el-table-column prop="age" label="年龄" width="70" />
      <el-table-column prop="careLevel" label="护理等级" width="100" />
      <el-table-column label="状态" width="90">
        <template #default="{ row }">
          <el-tag :type="row.status === 'IN_CARE' ? 'success' : row.status === 'LEFT' ? 'info' : 'danger'" size="small">
            {{ statusText[row.status] || row.status }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="床位" width="140">
        <template #default="{ row }">{{ bedLabel(row.currentBedId) }}</template>
      </el-table-column>
      <el-table-column label="院区" width="170">
        <template #default="{ row }">{{ row.orgName || '公共池' }}</template>
      </el-table-column>
      <el-table-column prop="phoneMask" label="手机（脱敏）" width="140" />
      <el-table-column prop="createdAt" label="建档时间" width="170" />
      <el-table-column label="操作" width="310" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="openDetail(row)">详情</el-button>
          <el-button v-if="canCare" size="small" type="primary" plain @click="toCare(row)">照护</el-button>
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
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

    <!-- 建档 / 编辑 -->
    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑档案' : '新建档案'" width="640px">
      <el-form label-width="100px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="院内编号">
              <el-input v-model="form.elderNo" :disabled="!!editingId" placeholder="如 KY-0001" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="姓名"><el-input v-model="form.name" /></el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="性别">
              <el-select v-model="form.gender" style="width: 100%">
                <el-option label="男" value="MALE" />
                <el-option label="女" value="FEMALE" />
                <el-option label="未知" value="UNKNOWN" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="出生日期">
              <el-date-picker v-model="form.birthDate" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="身份证">
              <el-input v-model="form.idCard" :placeholder="editingId ? '留空表示不修改（只存密文）' : '18 位（落库前加密）'" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="手机">
              <el-input v-model="form.phone" :placeholder="editingId ? '留空表示不修改（只存密文）' : '11 位（落库前加密）'" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="血型">
              <el-select v-model="form.bloodType" clearable style="width: 100%">
                <el-option v-for="b in bloodTypes" :key="b" :label="b" :value="b" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="护理等级">
              <el-select v-model="form.careLevel" clearable style="width: 100%">
                <el-option v-for="c in careLevels" :key="c" :label="c" :value="c" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="归属院区">
              <el-select v-model="form.orgId" :disabled="orgLocked()" style="width: 100%">
                <el-option label="公共池（不归属院区）" :value="0" />
                <el-option v-for="o in orgOptions" :key="o.id" :label="o.name" :value="o.id" />
              </el-select>
              <div class="ky-muted" style="width: 100%; font-size: 12px; line-height: 1.4">
                公共池 = 各院区都能看到；选院区则只有该院区可见。在住档案的归属随床位走，转床或退院后再改
              </div>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="状态">
              <el-select v-model="form.status" style="width: 100%">
                <el-option label="在住" value="IN_CARE" />
                <el-option label="离院" value="LEFT" />
                <el-option label="身故" value="DECEASED" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="住址"><el-input v-model="form.address" /></el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="过敏史">
              <el-input v-model="form.allergiesText" placeholder="多项用逗号分隔，如 青霉素，磺胺类" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="病史">
              <el-input v-model="form.medicalHistoryText" placeholder="如 高血压 10 年，2019 年脑梗" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="慢病">
              <el-input v-model="form.chronicDiseasesText" placeholder="如 高血压，2 型糖尿病" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" /></el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        title="身份证与手机号落库前 AES-256-GCM 加密，接口只回脱敏值（掩码不能回填，改档时留空即不改）。"
      />
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 详情抽屉 -->
    <el-drawer v-model="drawerVisible" size="60%" :title="detail ? `${detail.name} · ${detail.elderNo}` : '档案详情'">
      <ElderDetailPanel :elder="detail" @changed="onChanged" />
    </el-drawer>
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
  margin-bottom: 12px;
}
.ky-page-head h2 {
  margin: 0;
  font-size: 18px;
}
.ky-tools {
  display: flex;
  gap: 8px;
}
.bill-sum-line {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 10px;
  margin: 0 0 12px;
  padding: 10px 12px;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  background: #fafafa;
}
.bill-sum-money {
  font-size: 20px;
  font-weight: 600;
  color: #303133;
}
.bill-sum-text {
  font-size: 13px;
  color: #606266;
}
.bill-sum-note {
  font-size: 12px;
  color: #909399;
}
</style>
