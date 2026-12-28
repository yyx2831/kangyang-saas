<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  addAdmission,
  createAssessment,
  createConsent,
  createContact,
  deleteContact,
  generateBill,
  getBill,
  grantFamilyAuth,
  listAdmissions,
  listAssessments,
  listBeds,
  listBills,
  listConsents,
  listContacts,
  listFamilyAuthScopes,
  listFamilyAuths,
  revokeConsent,
  revokeFamilyAuth,
  updateContact,
} from '../api'
import type {
  Admission,
  Assessment,
  Bed,
  ConsentRecord,
  Elder,
  ElderContact,
  FamilyAuth,
  FamilyAuthScope,
  FeeBill,
} from '../api/types'
import { useAuthStore } from '../stores/auth'

const props = defineProps<{ elder: Elder | null }>()
const emit = defineEmits<{ changed: [] }>()
const auth = useAuthStore()

const tab = ref('contacts')
const canBed = computed(() => auth.hasPerm('data.bed.manage'))
const canAssess = computed(() => auth.hasPerm('data.assess.manage'))
const canComply = computed(() => auth.hasPerm('data.consent.manage'))
/** v5.60：账单挂档案、权限点复用 data.elder.manage（不新增权限点，套餐功能数不变） */
const canBill = computed(() => auth.hasPerm('data.elder.manage'))

const contacts = ref<ElderContact[]>([])
const admissions = ref<Admission[]>([])
const assessments = ref<Assessment[]>([])
const consents = ref<ConsentRecord[]>([])
const authList = ref<FamilyAuth[]>([])
const authScopes = ref<Record<number, FamilyAuthScope[]>>({})
const bills = ref<FeeBill[]>([])
const beds = ref<Bed[]>([])
const loading = ref(false)

const stayText: Record<string, string> = { ADMISSION: '入住', TRANSFER: '转床', LEAVE: '暂离', DISCHARGE: '退院' }
const elderStatusText: Record<string, string> = { IN_CARE: '在住', LEFT: '离院', DECEASED: '身故' }
const consentTypeText: Record<string, string> = { HEALTH_INFO: '健康信息', SENSITIVE: '敏感处理', REGULATOR: '监管上报' }
const channelText: Record<string, string> = { PAPER: '纸质', E_SIGN: '电子签', APP: 'APP' }
const billStatusText: Record<string, string> = { DRAFT: '草稿', ISSUED: '已出账', SETTLED: '已结清' }

const idleBeds = computed(() => beds.value.filter((b) => b.status === 'IDLE'))
const currentBedLabel = computed(() => {
  const id = props.elder?.currentBedId
  if (!id) return '—'
  const b = beds.value.find((x) => x.id === id)
  return b ? `${b.roomNo ? b.roomNo + ' / ' : ''}${b.bedNo}` : `#${id}`
})

async function loadAll() {
  if (!props.elder) return
  const id = props.elder.id
  loading.value = true
  try {
    const tasks: Promise<unknown>[] = [
      listContacts(id).then((d) => (contacts.value = d)),
      listAdmissions(id).then((d) => (admissions.value = d)),
      listAssessments(id).then((d) => (assessments.value = d)),
      listConsents({ elderId: id }).then((d) => (consents.value = d)),
    ]
    if (canBed.value) tasks.push(listBeds({ page: 1, size: 200 }).then((r) => (beds.value = r.records)))
    if (canBill.value) tasks.push(listBills(id).then((d) => (bills.value = d)))
    if (canComply.value) tasks.push(loadComply(id))
    await Promise.all(tasks as Promise<unknown>[])
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

async function loadComply(id: number) {
  authList.value = await listFamilyAuths({ elderId: id })
  const map: Record<number, FamilyAuthScope[]> = {}
  for (const a of authList.value) {
    map[a.id] = await listFamilyAuthScopes(a.id)
  }
  authScopes.value = map
}

async function refreshed() {
  await loadAll()
  emit('changed')
}

// ---------------- 联系人 ----------------
const contactVisible = ref(false)
const contactEditing = ref<ElderContact | null>(null)
const contactForm = reactive({ name: '', relation: '', phone: '', isEmergency: 1, priority: 1 })

function openContact(row?: ElderContact) {
  contactEditing.value = row ?? null
  contactForm.name = row?.name ?? ''
  contactForm.relation = row?.relation ?? ''
  contactForm.phone = ''
  contactForm.isEmergency = row?.isEmergency ?? 1
  contactForm.priority = row?.priority ?? 1
  contactVisible.value = true
}

async function saveContact() {
  if (!props.elder) return
  if (!contactForm.name.trim()) {
    ElMessage.warning('联系人姓名不能为空')
    return
  }
  const payload = {
    name: contactForm.name.trim(),
    relation: contactForm.relation || undefined,
    phone: contactForm.phone || undefined,
    isEmergency: contactForm.isEmergency,
    priority: contactForm.priority,
  }
  try {
    if (contactEditing.value) {
      await updateContact(props.elder.id, contactEditing.value.id, payload)
    } else {
      await createContact(props.elder.id, payload)
    }
    ElMessage.success('已保存')
    contactVisible.value = false
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function removeContact(row: ElderContact) {
  if (!props.elder) return
  try {
    await ElMessageBox.confirm(`删除联系人 ${row.name}？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteContact(props.elder.id, row.id)
    ElMessage.success('已删除')
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 入住 ----------------
const stayVisible = ref(false)
const stayType = ref('ADMISSION')
const stayBedId = ref<number | null>(null)
const stayReason = ref('')

function openStay(type: string) {
  stayType.value = type
  stayBedId.value = null
  stayReason.value = ''
  stayVisible.value = true
}

async function saveStay() {
  if (!props.elder) return
  const needBed = stayType.value === 'ADMISSION' || stayType.value === 'TRANSFER'
  if (needBed && !stayBedId.value) {
    ElMessage.warning('请选择目标床位')
    return
  }
  try {
    await addAdmission(props.elder.id, {
      type: stayType.value,
      toBedId: needBed ? (stayBedId.value as number) : undefined,
      reason: stayReason.value || undefined,
    })
    ElMessage.success(`${stayText[stayType.value]}已记录`)
    stayVisible.value = false
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 评估 ----------------
const assessVisible = ref(false)
const assessForm = reactive({
  assessmentType: 'ABILITY',
  scaleCode: 'MZ_42195',
  scaleVersion: 'V1.0',
  purpose: 'ASSESSMENT',
  score: '',
  level: '',
  conclusion: '',
})

async function saveAssess() {
  if (!props.elder) return
  if (!assessForm.scaleCode.trim() || !assessForm.scaleVersion.trim()) {
    ElMessage.warning('量表标识与版本不能为空')
    return
  }
  try {
    await createAssessment(props.elder.id, {
      assessmentType: assessForm.assessmentType,
      scaleCode: assessForm.scaleCode.trim(),
      scaleVersion: assessForm.scaleVersion.trim(),
      purpose: assessForm.purpose,
      score: assessForm.score || undefined,
      level: assessForm.level || undefined,
      conclusion: assessForm.conclusion || undefined,
    })
    ElMessage.success('评估已保存（版本号由服务端自增）')
    assessVisible.value = false
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 同意台账 ----------------
const consentVisible = ref(false)
const consentForm = reactive({
  consentType: 'HEALTH_INFO',
  purpose: '健康信息处理',
  consentVersion: 'v2026.01',
  channel: 'E_SIGN',
  snapshot: '',
})

async function saveConsent() {
  if (!props.elder) return
  try {
    await createConsent({
      subjectType: 'ELDER',
      subjectId: props.elder.id,
      elderId: props.elder.id,
      consentType: consentForm.consentType,
      purpose: consentForm.purpose,
      consentVersion: consentForm.consentVersion,
      channel: consentForm.channel,
      consentTextSnapshot: consentForm.snapshot || undefined,
    })
    ElMessage.success('同意已登记（文本 hash 自动计算）')
    consentVisible.value = false
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function doRevokeConsent(row: ConsentRecord) {
  try {
    await ElMessageBox.confirm(`撤销同意 #${row.id}？撤销后留痕（不删行）。`, '撤销确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await revokeConsent(row.id)
    ElMessage.success('已撤销')
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 家属授权 ----------------
const authVisible = ref(false)
const authForm = reactive({ userId: undefined as number | undefined, relation: '家属', scopeProfile: true, scopeAssess: true })

async function saveAuth() {
  if (!props.elder) return
  if (!authForm.userId) {
    ElMessage.warning('请填写家属账号 ID（用户类型必须是 FAMILY）')
    return
  }
  const scopes: { scopeType: string; scopeKey: string; permission: string }[] = []
  if (authForm.scopeProfile) scopes.push({ scopeType: 'MODULE', scopeKey: 'profile', permission: 'READ' })
  if (authForm.scopeAssess) scopes.push({ scopeType: 'MODULE', scopeKey: 'assessment', permission: 'READ' })
  try {
    await grantFamilyAuth({
      elderId: props.elder.id,
      userId: authForm.userId,
      relation: authForm.relation,
      scopes,
    })
    ElMessage.success('授权已生效')
    authVisible.value = false
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function doRevokeAuth(row: FamilyAuth) {
  try {
    await ElMessageBox.confirm(`撤销家属 ${row.userId} 的授权？撤销后生成列释放唯一键，可再授予。`, '撤销确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await revokeFamilyAuth(row.id)
    ElMessage.success('已撤销')
    await refreshed()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 费用账单（v5.60 / L2 最小纵切） ----------------
const billPeriod = ref(currentPeriod())
const billDetail = ref<FeeBill | null>(null)
const billDetailVisible = ref(false)

/** 默认账期 = 今天所在的自然月 */
function currentPeriod() {
  const d = new Date()
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`
}

/** 金额统一两位小数、带 ¥（库里是 DECIMAL 字符串，别让界面出现 3900.0） */
function money(v: string | number | null | undefined) {
  const n = Number(v ?? 0)
  return `¥${n.toFixed(2)}`
}

/** 时间戳截到秒（后端回 ISO 带毫秒和 T） */
function fmtStamp(s: string | null | undefined) {
  if (!s) return '—'
  return s.replace('T', ' ').slice(0, 19)
}

async function doGenerateBill() {
  if (!props.elder) return
  if (!/^\d{4}-\d{2}$/.test(billPeriod.value)) {
    ElMessage.warning('账期只认 YYYY-MM，例如 2026-12')
    return
  }
  try {
    const r = await generateBill(props.elder.id, billPeriod.value)
    if (r.repeat) {
      ElMessage.warning(`这个月已经有账单了：${r.bill.billNo}（没有重复出账）`)
    } else {
      ElMessage.success(`账单已生成：${r.bill.billNo}，合计 ${money(r.bill.amount)}`)
    }
    bills.value = await listBills(props.elder.id)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function openBill(row: FeeBill) {
  if (!props.elder) return
  try {
    billDetail.value = await getBill(props.elder.id, row.id)
    billDetailVisible.value = true
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

onMounted(loadAll)
// 抽屉是常驻组件：不清空的话，换一位老人打开会看到上一位的数据
watch(
  () => props.elder?.id,
  () => {
    tab.value = 'contacts'
    contacts.value = []
    admissions.value = []
    assessments.value = []
    consents.value = []
    authList.value = []
    authScopes.value = {}
    bills.value = []
    billDetail.value = null
    loadAll()
  },
)
</script>

<template>
  <div v-loading="loading" class="panel">
    <div v-if="elder" class="panel-head">
      <div class="who">
        <strong>{{ elder.name }}</strong>
        <span class="ky-muted">{{ elder.elderNo }}</span>
        <el-tag size="small">{{ elderStatusText[elder.status] || elder.status }}</el-tag>
        <el-tag v-if="elder.careLevel" size="small" type="info">{{ elder.careLevel }}</el-tag>
      </div>
      <div class="ky-muted">
        院区：{{ elder.orgName || '公共池' }} · 床位：{{ currentBedLabel }} · 身份证：{{ elder.idCardMask || '—' }} · 手机：{{ elder.phoneMask || '—' }}
      </div>
      <div class="ky-muted">
        过敏：{{ elder.allergies ? JSON.stringify(elder.allergies) : '无' }} ·
        慢病：{{ elder.chronicDiseases ? JSON.stringify(elder.chronicDiseases) : '无' }}
      </div>
    </div>

    <el-tabs v-model="tab">
      <el-tab-pane label="紧急联系人" name="contacts">
        <div class="pane-tools">
          <el-button size="small" type="primary" @click="openContact()">新增联系人</el-button>
        </div>
        <el-table :data="contacts" border size="small">
          <el-table-column prop="name" label="姓名" width="110" />
          <el-table-column prop="relation" label="关系" width="90" />
          <el-table-column prop="phoneMask" label="手机（脱敏）" width="140" />
          <el-table-column label="紧急" width="80">
            <template #default="{ row }">
              <el-tag v-if="row.isEmergency === 1" type="danger" size="small">紧急</el-tag>
              <span v-else class="ky-muted">—</span>
            </template>
          </el-table-column>
          <el-table-column prop="priority" label="优先级" width="80" />
          <el-table-column label="操作" width="150">
            <template #default="{ row }">
              <el-button size="small" text @click="openContact(row)">编辑</el-button>
              <el-button size="small" text type="danger" @click="removeContact(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="入住记录" name="stay" :disabled="!canBed">
        <div class="pane-tools">
          <el-button size="small" type="primary" :disabled="!!elder?.currentBedId" @click="openStay('ADMISSION')">办理入住</el-button>
          <el-button size="small" :disabled="!elder?.currentBedId" @click="openStay('TRANSFER')">转床</el-button>
          <el-button size="small" :disabled="!elder?.currentBedId" @click="openStay('LEAVE')">暂离</el-button>
          <el-button size="small" type="danger" :disabled="!elder?.currentBedId" @click="openStay('DISCHARGE')">退院</el-button>
        </div>
        <el-table :data="admissions" border size="small">
          <el-table-column prop="operatedAt" label="时间" width="170" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">{{ stayText[row.type] || row.type }}</template>
          </el-table-column>
          <el-table-column prop="fromBedId" label="原床位" width="90" />
          <el-table-column prop="toBedId" label="目标床位" width="90" />
          <el-table-column prop="reason" label="原因" />
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="评估记录" name="assess" :disabled="!canAssess">
        <div class="pane-tools">
          <el-button size="small" type="primary" @click="assessVisible = true">新增评估</el-button>
        </div>
        <el-table :data="assessments" border size="small">
          <el-table-column prop="assessedAt" label="评估时间" width="170" />
          <el-table-column prop="assessmentType" label="类型" width="90" />
          <el-table-column prop="scaleCode" label="量表" width="140" />
          <el-table-column prop="scaleVersion" label="版本" width="80" />
          <el-table-column prop="versionNo" label="第几版" width="80" />
          <el-table-column prop="score" label="分数" width="80" />
          <el-table-column label="等级" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.level" size="small" :type="row.levelAuto ? 'success' : 'info'">
                {{ row.level }}
              </el-tag>
              <span v-else class="ky-muted">（未定）</span>
            </template>
          </el-table-column>
          <el-table-column label="等级依据" min-width="220">
            <template #default="{ row }">
              <span v-if="row.levelAuto" class="ky-assess-rule">{{ row.levelRule }}</span>
              <span v-else-if="row.levelSource === 'MANUAL'" class="ky-muted">人工填写</span>
              <span v-else-if="row.level" class="ky-muted">未标记来源（V11 之前的历史记录）</span>
              <span v-else class="ky-muted">{{ row.levelRule || '量表没给分档规则、也没填等级' }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="conclusion" label="结论" />
          <el-table-column prop="validUntil" label="复评截止" width="110" />
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="费用账单" name="bills" :disabled="!canBill">
        <div class="pane-tools">
          <span class="ky-muted" style="margin-right: 6px">账期</span>
          <el-input v-model="billPeriod" size="small" style="width: 110px" placeholder="YYYY-MM" />
          <el-button size="small" type="primary" @click="doGenerateBill">生成这个月的账单</el-button>
          <span class="ky-muted">一张账单＝一位老人＋一个自然月；同一个月重复点按不会重复出账</span>
        </div>
        <el-table :data="bills" border size="small">
          <el-table-column prop="period" label="账期" width="90" />
          <el-table-column label="护理等级" width="110">
            <template #default="{ row }">
              <el-tag v-if="row.careLevel" size="small" type="info">{{ row.careLevel }}</el-tag>
              <span v-else class="ky-muted">（未评估档）</span>
            </template>
          </el-table-column>
          <el-table-column label="金额" width="110">
            <template #default="{ row }">{{ money(row.amount) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag size="small" :type="row.status === 'DRAFT' ? 'info' : 'success'">{{ billStatusText[row.status] || row.status }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="生成时间" width="170">
            <template #default="{ row }">{{ fmtStamp(row.generatedAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="100">
            <template #default="{ row }">
              <el-button size="small" text type="primary" @click="openBill(row)">看明细</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="同意与授权" name="comply" :disabled="!canComply">
        <div class="sub-title">敏感信息同意台账</div>
        <div class="pane-tools">
          <el-button size="small" type="primary" @click="consentVisible = true">登记同意</el-button>
        </div>
        <el-table :data="consents" border size="small">
          <el-table-column prop="id" label="ID" width="60" />
          <el-table-column label="类型" width="100">
            <template #default="{ row }">{{ consentTypeText[row.consentType] || row.consentType }}</template>
          </el-table-column>
          <el-table-column prop="purpose" label="目的" />
          <el-table-column prop="consentVersion" label="文本版本" width="110" />
          <el-table-column label="渠道" width="80">
            <template #default="{ row }">{{ channelText[row.channel ?? ''] || row.channel || '—' }}</template>
          </el-table-column>
          <el-table-column prop="consentedAt" label="签署时间" width="170" />
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag v-if="row.revokedAt" type="danger" size="small">已撤销</el-tag>
              <el-tag v-else type="success" size="small">生效</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="100">
            <template #default="{ row }">
              <el-button size="small" text type="danger" :disabled="!!row.revokedAt" @click="doRevokeConsent(row)">撤销</el-button>
            </template>
          </el-table-column>
        </el-table>

        <div class="sub-title" style="margin-top: 16px">家属授权</div>
        <div class="pane-tools">
          <el-button size="small" type="primary" @click="authVisible = true">授予家属可见</el-button>
        </div>
        <el-table :data="authList" border size="small">
          <el-table-column prop="id" label="ID" width="60" />
          <el-table-column prop="userId" label="家属账号" width="90" />
          <el-table-column prop="relation" label="关系" width="90" />
          <el-table-column label="明细" width="220">
            <template #default="{ row }">
              <span v-if="authScopes[row.id]?.length">
                {{ authScopes[row.id].map((s) => `${s.scopeKey}/${s.permission}`).join('，') }}
              </span>
              <span v-else class="ky-muted">—</span>
            </template>
          </el-table-column>
          <el-table-column prop="validFrom" label="生效日" width="110" />
          <el-table-column prop="validUntil" label="截止日" width="110" />
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag v-if="row.status === 'REVOKED'" type="danger" size="small">已撤销</el-tag>
              <el-tag v-else type="success" size="small">生效</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="100">
            <template #default="{ row }">
              <el-button size="small" text type="danger" :disabled="row.status !== 'ACTIVE'" @click="doRevokeAuth(row)">撤销</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <!-- 账单明细（v5.60） -->
    <el-dialog v-model="billDetailVisible" :title="billDetail ? `账单 ${billDetail.billNo}` : '账单明细'" width="660px">
      <div v-if="billDetail">
        <div class="ky-muted" style="margin-bottom: 8px">
          账期 {{ billDetail.period }}（{{ billDetail.periodStart }} 至 {{ billDetail.periodEnd }}）·
          护理等级快照：{{ billDetail.careLevel || '（档案未填，按未评估档计）' }} ·
          状态 {{ billStatusText[billDetail.status] || billDetail.status }} ·
          生成时间 {{ fmtStamp(billDetail.generatedAt) }}
        </div>
        <el-table :data="billDetail.items || []" border size="small">
          <el-table-column prop="itemName" label="项目" width="100" />
          <el-table-column prop="quantity" label="数量" width="70" />
          <el-table-column label="单价" width="100">
            <template #default="{ row }">{{ money(row.unitPrice) }}</template>
          </el-table-column>
          <el-table-column label="金额" width="100">
            <template #default="{ row }">{{ money(row.amount) }}</template>
          </el-table-column>
          <el-table-column prop="remark" label="备注" />
        </el-table>
        <div style="margin-top: 10px">
          <strong>合计 {{ money(billDetail.amount) }}</strong>
          <span class="ky-muted">（＝ 明细金额之和）</span>
        </div>
        <div class="ky-muted" style="margin-top: 8px">{{ billDetail.priceRule }}</div>
      </div>
      <template #footer>
        <el-button @click="billDetailVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- 联系人 -->
    <el-dialog v-model="contactVisible" :title="contactEditing ? '编辑联系人' : '新增联系人'" width="460px">
      <el-form label-width="80px">
        <el-form-item label="姓名"><el-input v-model="contactForm.name" /></el-form-item>
        <el-form-item label="关系"><el-input v-model="contactForm.relation" placeholder="女儿 / 儿子 / 侄子" /></el-form-item>
        <el-form-item label="手机">
          <el-input v-model="contactForm.phone" :placeholder="contactEditing ? '留空表示不修改' : '11 位手机号'" />
        </el-form-item>
        <el-form-item label="紧急"><el-switch v-model="contactForm.isEmergency" :active-value="1" :inactive-value="0" /></el-form-item>
        <el-form-item label="优先级"><el-input v-model.number="contactForm.priority" type="number" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="contactVisible = false">取消</el-button>
        <el-button type="primary" @click="saveContact">保存</el-button>
      </template>
    </el-dialog>

    <!-- 入住动作 -->
    <el-dialog v-model="stayVisible" :title="stayText[stayType]" width="460px">
      <el-form label-width="90px">
        <el-form-item v-if="stayType === 'ADMISSION' || stayType === 'TRANSFER'" label="目标床位">
          <el-select v-model="stayBedId" placeholder="只列空闲床位" style="width: 100%">
            <el-option
              v-for="b in idleBeds"
              :key="b.id"
              :label="`${b.orgName ? b.orgName + ' · ' : ''}${b.roomNo ? b.roomNo + ' / ' : ''}${b.bedNo}（#${b.id}）`"
              :value="b.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="原因/备注"><el-input v-model="stayReason" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <el-alert
        v-if="stayType === 'DISCHARGE'"
        type="warning"
        :closable="false"
        title="退院会释放当前床位，并把档案状态改为离院（LEFT）。"
      />
      <el-alert
        v-else-if="stayType === 'LEAVE'"
        type="info"
        :closable="false"
        title="暂离保留床位占用，档案状态不变。"
      />
      <template #footer>
        <el-button @click="stayVisible = false">取消</el-button>
        <el-button type="primary" @click="saveStay">确认</el-button>
      </template>
    </el-dialog>

    <!-- 评估 -->
    <el-dialog v-model="assessVisible" title="新增评估" width="520px">
      <el-form label-width="100px">
        <el-form-item label="评估类型">
          <el-select v-model="assessForm.assessmentType" style="width: 100%">
            <el-option label="能力评估" value="ABILITY" />
            <el-option label="服务安全风险" value="SAFETY" />
          </el-select>
        </el-form-item>
        <el-form-item label="量表标识"><el-input v-model="assessForm.scaleCode" placeholder="MZ_42195 / GB38600_RISK" /></el-form-item>
        <el-form-item label="量表版本"><el-input v-model="assessForm.scaleVersion" placeholder="V1.0（换版必须改，否则历史分数不可比）" /></el-form-item>
        <el-form-item label="场景">
          <el-select v-model="assessForm.purpose" style="width: 100%">
            <el-option label="评估" value="ASSESSMENT" />
            <el-option label="复评" value="REVIEW" />
            <el-option label="迁移补录" value="IMPORT" />
          </el-select>
        </el-form-item>
        <el-form-item label="分数"><el-input v-model="assessForm.score" placeholder="可空，如 72.5" /></el-form-item>
        <el-form-item label="等级">
          <el-input v-model="assessForm.level" placeholder="留空则按 MZ_42195 演示分档自动判定" />
          <div class="ky-muted ky-assess-hint">
            MZ_42195 ≥90 能力完好 / 70–89 轻度失能 / 50–69 中度失能 / 30–49 重度失能 / &lt;30 完全失能（项目演示口径，待机构确认）；填了等级就以你填的为准。
          </div>
        </el-form-item>
        <el-form-item label="结论"><el-input v-model="assessForm.conclusion" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="assessVisible = false">取消</el-button>
        <el-button type="primary" @click="saveAssess">保存</el-button>
      </template>
    </el-dialog>

    <!-- 同意 -->
    <el-dialog v-model="consentVisible" title="登记同意" width="520px">
      <el-form label-width="100px">
        <el-form-item label="同意类型">
          <el-select v-model="consentForm.consentType" style="width: 100%">
            <el-option label="健康信息" value="HEALTH_INFO" />
            <el-option label="敏感处理" value="SENSITIVE" />
            <el-option label="监管上报" value="REGULATOR" />
          </el-select>
        </el-form-item>
        <el-form-item label="处理目的"><el-input v-model="consentForm.purpose" /></el-form-item>
        <el-form-item label="文本版本"><el-input v-model="consentForm.consentVersion" /></el-form-item>
        <el-form-item label="渠道">
          <el-select v-model="consentForm.channel" style="width: 100%">
            <el-option label="纸质" value="PAPER" />
            <el-option label="电子签" value="E_SIGN" />
            <el-option label="APP" value="APP" />
          </el-select>
        </el-form-item>
        <el-form-item label="文本快照">
          <el-input v-model="consentForm.snapshot" type="textarea" :rows="3" placeholder="同意书正文（不写敏感原文），服务端据此算 SHA-256" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="consentVisible = false">取消</el-button>
        <el-button type="primary" @click="saveConsent">登记</el-button>
      </template>
    </el-dialog>

    <!-- 家属授权 -->
    <el-dialog v-model="authVisible" title="授予家属可见" width="480px">
      <el-form label-width="100px">
        <el-form-item label="家属账号 ID"><el-input v-model.number="authForm.userId" type="number" placeholder="必须是 FAMILY 类型账号" /></el-form-item>
        <el-form-item label="关系"><el-input v-model="authForm.relation" /></el-form-item>
        <el-form-item label="可见范围">
          <el-checkbox v-model="authForm.scopeProfile">档案</el-checkbox>
          <el-checkbox v-model="authForm.scopeAssess">评估</el-checkbox>
        </el-form-item>
      </el-form>
      <el-alert type="info" :closable="false" title="同一位家属对同一位老人只能有一条生效授权；撤销后才能再授予。" />
      <template #footer>
        <el-button @click="authVisible = false">取消</el-button>
        <el-button type="primary" @click="saveAuth">授予</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.panel {
  padding: 0 4px;
}
.panel-head {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 4px 0 12px;
  border-bottom: 1px solid #e8ebf0;
  margin-bottom: 8px;
}
.who {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 16px;
}
.pane-tools {
  display: flex;
  gap: 8px;
  margin-bottom: 8px;
}
.sub-title {
  font-weight: 600;
  margin-bottom: 8px;
}
/* v5.59：等级依据这一列讲的是「这个等级从哪来的」，中性色，别抢分数的视线 */
.ky-assess-rule {
  font-size: 12px;
  line-height: 1.6;
  color: #2b4a80;
}
.ky-assess-hint {
  font-size: 12px;
  line-height: 1.6;
  margin-top: 4px;
}
</style>
