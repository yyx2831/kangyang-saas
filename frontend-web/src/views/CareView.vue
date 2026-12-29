<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createAttachment,
  createCarePlan,
  createCareRecord,
  createCareTask,
  deleteAttachment,
  deleteCarePlan,
  bulkAssignCareTasks,
  deleteCareTask,
  doneCareTask,
  listAttachments,
  listCareExecutors,
  listCarePlans,
  listCareRecords,
  listCareTasks,
  exportCareTasks,
  getCareHandover,
  listCareTaskOrgs,
  listCareTaskTeams,
  listOverdueByOrg,
  listElders,
  skipCareTask,
  updateCarePlan,
} from '../api'
import type {
  Attachment,
  CareExecutor,
  CarePlan,
  CareRecord,
  CareTask,
  CareTaskHandover,
  CareTaskHandoverRow,
  Elder,
} from '../api/types'
import OrgOverdueStrip from './dashboard/OrgOverdueStrip.vue'
import { HANDOVER_GROUP_PC_KEY, readHandoverGroup, saveHandoverGroup } from '../utils/handoverGroupPref'
import {
  bucketKey,
  pruneAssigneePrefs,
  readAssigneePrefs,
  withAssigneePref,
  writeAssigneePrefs,
  type AssigneePrefMap,
} from '../utils/assigneePref'
import { TEAM_FILTER_PC_KEY, resolveTeamFilter, saveTeamFilter } from '../utils/teamFilterPref'
import { ORG_FILTER_PC_KEY, resolveOrgFilter, saveOrgFilter } from '../utils/orgFilterPref'
import {
  ASSIGNEE_FILTER_PC_KEY,
  resolveAssigneeFilter,
  saveAssigneeFilter,
} from '../utils/assigneeFilterPref'

const route = useRoute()
const router = useRouter()

const today = new Date().toISOString().slice(0, 10)
const shiftDate = ref(today)
const elderId = ref<number | undefined>(
  route.query.elderId ? Number(route.query.elderId) : undefined,
)
const elders = ref<Elder[]>([])
const tab = ref(route.query.tab === 'task' ? 'task' : 'plan')
/** v5.16：工作台「逾期未做」卡片点进来就是 /care?overdue=1&tab=task，页内开关同语义 */
const overdueOnly = ref(route.query.overdue === '1')
/** v5.20：逾期清单排序。oldest=原班次日期升序（最久在前，默认，也是 v5.16 起的隐式口径）；newest=降序 */
const overdueSort = ref<'oldest' | 'newest'>(route.query.overdueSort === 'newest' ? 'newest' : 'oldest')
/** v5.33 班组筛选：URL 可带 `teamName`（须是本租户执行侧班组目录里的名字）；不传=全部班组都看 */
const teamFilter = ref<string | undefined>(
  typeof route.query.teamName === 'string' && route.query.teamName !== '' ? route.query.teamName : undefined,
)

/** v5.23 院区筛选：URL 可带 `orgId`（0=公共池）；不传=全部院区都看 */
const orgId = ref<number | undefined>(
  typeof route.query.orgId === 'string' && route.query.orgId !== '' ? Number(route.query.orgId) : undefined,
)
const orgOptions = ref<{ id: number; name: string; campus: boolean }[]>([])
/** v5.24 逾期按院区分布：逾期模式才拉，口径跟清单同源（含 beforeDate） */
/** v5.33 班组目录（下拉选项） */
const teamOptions = ref<string[]>([])
/** v5.43 派单维度筛选：空=不筛；none=还没派人、teamless=派了人但没编班组（与 mine / 班组互斥） */
const assigneeFilter = ref<'' | 'none' | 'teamless'>('')
/**
 * v5.49：点交接班「未派单」那一行时，清单拉回来就把本页能派的勾好（只对这一次点击生效）。
 * 别的入口（下拉筛选、URL、刷新）一律不自动勾——勾选是动作，不能自己冒出来。
 */
const autoSelectNone = ref(false)
/**
 * v5.51：点「未派单」时顺手把状态筛到「待执行」（否则全租户那一桶的前 100 行全是已跳过/已完成的历史，
 * 一条都勾不到）。这里记下点击**之前**的状态，清回 / 再点同一行时还原；`null` = 当前没由这一版自动带。
 */
const statusBeforeNone = ref<string | null>(null)
/**
 * v5.52：点「未派单」时记住交班那一行报的「待执行」条数（全租户口径）。
 * 单页最多 100 行，桶里多于本页时要说清「只勾了这一页」，别让人以为一次派完了全院的活。
 */
const noneBucketPending = ref<number | null>(null)
/**
 * v5.54：这次筛的派单维度是「上次记住的」还是「这次自己点的」——记忆回填是静的，
 * 跟班组 / 院区同一套纪律：回填了就要说出来，并给一键清回。
 */
const assigneeFromMemo = ref(false)

const orgSummary = ref<{ id: number; name: string; count: number }[]>([])
/** v5.21：逾期截止日（列表口径 = 班次日期早于该日）；默认今天，URL 可带 `beforeDate` 回填 */
const todayStr = (() => {
  const d = new Date()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
})()
const beforeDate = ref<string>(
  typeof route.query.beforeDate === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(route.query.beforeDate)
    ? route.query.beforeDate
    : todayStr,
)

const planStatusText: Record<string, string> = { ACTIVE: '生效', SUPERSEDED: '被替代', CLOSED: '已关闭' }
const taskStatusText: Record<string, string> = { PENDING: '待执行', DONE: '已完成', SKIPPED: '已跳过' }
const sourceText: Record<string, string> = { APP: 'APP', WEB: '网页', IMPORT: '导入' }
const careLevels = ['自理', '半失能', '失能', '特级']
const slots = ['早', '中', '晚', '夜间']
const categories = ['生活照料', '护理', '安全', '文娱']

const elderOptions = computed(() =>
  elders.value.map((e) => ({ value: e.id, label: `${e.name}（${e.elderNo}）` })),
)
const elderName = (id: number) => {
  const hit = elders.value.find((e) => e.id === id)
  return hit ? hit.name : `#${id}`
}

/** 可派单人员（持有 data.care.execute 的账号）；管理侧才拿得到，失败不阻断页面 */
const executors = ref<CareExecutor[]>([])
const executorName = (id?: number | null) => {
  if (id == null) return '未指派'
  const hit = executors.value.find((e) => e.id === id)
  return hit ? hit.real_name : `#${id}`
}
async function loadExecutors() {
  try {
    executors.value = await listCareExecutors()
  } catch {
    executors.value = []
  }
}

/**
 * v5.48：派单下拉的读法——院区分组，本院区排最前；班组写进选项文案，没编班组的排在本院区最后。
 * 人一多（一个院区十几个护理员）时，「先找院区、再看班组」比按 id 顺序平铺快得多。
 */
function execLabel(e: CareExecutor) {
  if (e.teamName) return `${e.real_name}（${e.username}·${e.teamName}）`
  if (e.orgName) return `${e.real_name}（${e.username}·${e.orgName}）`
  return `${e.real_name}（${e.username}）`
}
const execGroups = computed(() => {
  const groups = new Map<string, { key: string; label: string; items: CareExecutor[] }>()
  for (const e of executors.value) {
    const key = e.orgId ? String(e.orgId) : '0'
    let g = groups.get(key)
    if (!g) {
      const base = e.orgId ? e.orgName || `院区 #${e.orgId}` : '未绑定院区（公共池执行人）'
      const mine = e.orgId && e.orgId === orgId.value
      g = { key, label: mine ? `${base}（本院区）` : base, items: [] }
      groups.set(key, g)
    }
    g.items.push(e)
  }
  // 本院区最前 → 有院区的按 id 升序 → 未绑定院区最后
  const order = (k: string) => {
    const n = Number(k)
    if (k === '0') return Number.MAX_SAFE_INTEGER
    if (orgId.value && n === orgId.value) return -1
    return n
  }
  return Array.from(groups.values())
    .sort((a, b) => order(a.key) - order(b.key) || a.key.localeCompare(b.key))
    .map((g) => ({
      ...g,
      // 有班组的在前、按班组名排；没编班组的排在本组末尾
      items: [...g.items].sort((a, b) => {
        const ta = a.teamName || ''
        const tb = b.teamName || ''
        if (!ta !== !tb) return ta ? -1 : 1
        return ta.localeCompare(tb, 'zh-Hans-CN') || a.id - b.id
      }),
    }))
})

// ---------------- 计划 ----------------
const planLoading = ref(false)
const plans = ref<CarePlan[]>([])
const planDialog = ref(false)
const planSaving = ref(false)
const planForm = reactive({
  id: 0,
  careLevel: '失能',
  effectiveFrom: today,
  effectiveTo: '',
  status: 'ACTIVE',
  items: [{ name: '', frequency: '' }] as { name: string; frequency: string }[],
})

function itemsOf(row: CarePlan): { name: string; frequency?: string }[] {
  if (!row.items) return []
  try {
    const v = JSON.parse(row.items)
    return Array.isArray(v) ? v : []
  } catch {
    return []
  }
}
function itemsText(row: CarePlan) {
  const list = itemsOf(row)
  if (!list.length) return '—'
  return list.map((i) => (i.frequency ? `${i.name}（${i.frequency}）` : i.name)).join('；')
}

async function loadPlans() {
  planLoading.value = true
  try {
    const res = await listCarePlans({ page: 1, size: 50, elderId: elderId.value })
    plans.value = res.records
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    planLoading.value = false
  }
}

function openPlanCreate() {
  if (!elderId.value) {
    ElMessage.warning('先选一位老人：照护计划必须挂在具体档案上')
    return
  }
  planForm.id = 0
  planForm.careLevel = '失能'
  planForm.effectiveFrom = today
  planForm.effectiveTo = ''
  planForm.status = 'ACTIVE'
  planForm.items = [{ name: '', frequency: '' }]
  planDialog.value = true
}

function openPlanEdit(row: CarePlan) {
  planForm.id = row.id
  planForm.careLevel = row.careLevel || '失能'
  planForm.effectiveFrom = row.effectiveFrom
  planForm.effectiveTo = row.effectiveTo || ''
  planForm.status = row.status
  const list = itemsOf(row)
  planForm.items = list.length
    ? list.map((i) => ({ name: i.name, frequency: i.frequency || '' }))
    : [{ name: '', frequency: '' }]
  planDialog.value = true
}

function addItemRow() {
  planForm.items.push({ name: '', frequency: '' })
}
function removeItemRow(i: number) {
  if (planForm.items.length === 1) {
    planForm.items[0] = { name: '', frequency: '' }
    return
  }
  planForm.items.splice(i, 1)
}

async function submitPlan() {
  const items = planForm.items
    .filter((i) => i.name.trim())
    .map((i) => ({ name: i.name.trim(), frequency: i.frequency.trim() }))
  if (!items.length) {
    ElMessage.warning('至少填一项服务内容')
    return
  }
  if (!planForm.effectiveFrom) {
    ElMessage.warning('生效日期不能为空')
    return
  }
  planSaving.value = true
  try {
    if (planForm.id) {
      await updateCarePlan(planForm.id, {
        careLevel: planForm.careLevel,
        items,
        effectiveFrom: planForm.effectiveFrom,
        effectiveTo: planForm.effectiveTo || undefined,
        status: planForm.status,
      })
      ElMessage.success('计划已更新')
    } else {
      await createCarePlan({
        elderId: elderId.value as number,
        careLevel: planForm.careLevel,
        items,
        effectiveFrom: planForm.effectiveFrom,
        effectiveTo: planForm.effectiveTo || null,
      })
      ElMessage.success('计划已创建')
    }
    planDialog.value = false
    await loadPlans()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    planSaving.value = false
  }
}

async function removePlan(row: CarePlan) {
  try {
    await ElMessageBox.confirm(
      `删除计划 ${row.planNo}？编号是永久唯一的，删掉后这个号也不能再用。`,
      '删除确认',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteCarePlan(row.id)
    ElMessage.success('已删除')
    await loadPlans()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 任务 ----------------
const taskLoading = ref(false)
const tasks = ref<CareTask[]>([])
/**
 * v5.56：本页清单的 `total`（带当前筛选的那个数）。
 * 单页 100 行是硬上限，桶里多于本页时页面要把「共几条」说出来——否则人做完这一页就以为清空了。
 */
const listTotal = ref(0)
const taskStatus = ref('')
const taskDialog = ref(false)
const taskSaving = ref(false)
const taskForm = reactive({
  planId: undefined as number | undefined,
  executorId: undefined as number | undefined,
  timeSlot: '早',
  content: '',
})
/** v5.44 批量派单：勾了哪些行、派给谁 */
const taskTableRef = ref()
const selectedTasks = ref<CareTask[]>([])
const assignTarget = ref<number | undefined>(undefined)
const bulkAssigning = ref(false)

/** v5.45：本页「派得动」的行（待执行 + 还没派人）——「全选本页」只勾这些，勾别的必然整批 400 */
const assignableRows = computed(() =>
  tasks.value.filter((t) => t.status === 'PENDING' && !t.executorId),
)
/** v5.45：勾中但派不动的行（已完成 / 已跳过 / 已有执行人）——有它在就不让点「派」，省一次 400 */
const unassignableSelected = computed(() =>
  selectedTasks.value.filter((t) => t.status !== 'PENDING' || !!t.executorId),
)
/**
 * v5.52/v5.53：清单被「老人 / 院区」筛小了吗？
 * 交班小结是全租户口径，一旦被筛小，它的数字就不能跟本页条数相减（会算出假的「还剩」）。
 */
const narrowedByElderOrOrg = computed(() =>
  elderId.value !== undefined && elderId.value !== null
    ? true
    : orgId.value !== undefined && orgId.value !== null,
)
/**
 * v5.56/v5.57：清单多于本页时把「共几条」写在表头上（逾期与按天两种模式同一句话，只换名词与上限）。
 * v5.57 修了 v5.56 的一句错口令：这张表没有页码，刷新永远回到第一页——真正让后面的活露出来的是
 * 「补完一条就少一条」（补完即退出 overdue 口径），所以尾句写成「补完一条就少一条，刷新后后面的会顶上来」。
 */
const overflowHint = computed(() => {
  if (listTotal.value <= tasks.value.length) return ''
  const cap = 100
  const head = overdueOnly.value
    ? `逾期清单共 ${listTotal.value} 条，本页只显示 ${tasks.value.length} 条（单页最多 ${cap} 行）`
    : `这张清单共 ${listTotal.value} 条，本页只显示 ${tasks.value.length} 条（单页最多 ${cap} 行）`
  const sortTail = overdueOnly.value
    ? `；排序是「${overdueSort.value === 'newest' ? '最近优先' : '最久优先（同一日期按早→夜间再按 ID）'}」，补完一条就少一条，刷新后后面的会顶上来`
    : '，补完这一页再刷新，后面的会顶上来'
  return head + sortTail
})
/**
 * v5.46/v5.47：上次成功派给的执行人，按院区各记一个（本院区派王护理、二院区派李护理互不覆盖）。
 * 本地只存 id 的小映射，回来用服务端目录整表核一遍；核不上那个桶就丢弃。
 */
const assigneePrefs = ref<AssigneePrefMap>(readAssigneePrefs())
const prefBucket = computed(() => bucketKey(orgId.value))
const prefAssigneeId = computed<number | undefined>(() => assigneePrefs.value[prefBucket.value])
const prefAssignee = computed(() => executors.value.find((e) => e.id === prefAssigneeId.value))
/** 「上次派给」的读法：名字要按当前目录现拼，不读记忆里的旧名 */
const prefAssigneeText = computed(() => {
  const w = prefAssignee.value
  if (!w) return ''
  return execLabel(w)
})
/** 按院区记的标记：只在筛了具体院区（含公共池）时出现，免得「全部院区」也挂个「本院区」 */
const prefScopeLabel = computed(() => (prefBucket.value === 'all' ? '' : '（本院区）'))
/** 批量条上的灰字：当前选的是不是就是上次那个人 */
const assignHint = computed(() => {
  if (!prefAssignee.value) return ''
  return assignTarget.value === prefAssigneeId.value
    ? `已沿用上次${prefScopeLabel.value}：${prefAssigneeText.value}`
    : `上次派给${prefScopeLabel.value}：${prefAssigneeText.value}`
})

const planOptions = computed(() =>
  plans.value
    .filter((p) => p.status === 'ACTIVE')
    .map((p) => ({ value: p.id, label: `${p.planNo} · ${p.careLevel || '未定级'}` })),
)

async function loadTasks() {
  taskLoading.value = true
  try {
    // 逾期模式：只传 overdue + 老人（可空），班次日期与状态由后端固定口径接管
    const res = overdueOnly.value
      ? await listCareTasks({
          page: 1,
          size: 100,
          elderId: elderId.value,
          overdue: true,
          overdueSort: overdueSort.value,
          beforeDate: beforeDate.value,
          orgId: orgId.value,
          teamName: teamFilter.value,
          assignee: assigneeFilter.value || undefined,
        })
      : await listCareTasks({
          page: 1,
          size: 100,
          elderId: elderId.value,
          shiftDate: shiftDate.value,
          status: taskStatus.value || undefined,
          orgId: orgId.value,
          teamName: teamFilter.value,
          assignee: assigneeFilter.value || undefined,
        })
    tasks.value = res.records
    // v5.56：连 total 一起记下来，表头那条「共几条 / 本页几条」要用
    listTotal.value = res.total
    if (overdueOnly.value) {
      await loadOverdueSummary()
    } else {
      orgSummary.value = []
    }
  } catch (e) {
    autoSelectNone.value = false
    ElMessage.error((e as Error).message)
  } finally {
    taskLoading.value = false
  }
  // v5.49：从交班「未派单」行点进来的，清单到手就把本页「待执行 + 没派人」的勾好；
  // 这一步必须等表格把新数据渲染完（nextTick），否则 toggleRowSelection 拿到的是上一页的行。
  if (autoSelectNone.value) {
    autoSelectNone.value = false
    await nextTick()
    const rows = assignableRows.value
    if (rows.length) {
      rows.forEach((r) => taskTableRef.value?.toggleRowSelection(r, true))
      // v5.52：桶里多于本页时说明「只勾了这一页」——只在没有老人 / 院区收窄时才说，
      // 否则拿全租户的数字跟「已被筛小的清单」比，会算出个假的「还剩」。
      const bucketPending = noneBucketPending.value
      const narrowed = narrowedByElderOrOrg.value
      // v5.58：v5.53 之后「未派单」这一行是开关，再点一次会清回筛选——旧指引「再点一次这一行继续」
      // 正是 v5.53 要消除的动作。接续方式是派成功后那条提示里的「全选本页可派的」。
      const moreHint =
        bucketPending !== null && bucketPending > rows.length && !narrowed
          ? `；交班那一桶全租户共 ${bucketPending} 条「待执行」未派，本页只勾了 ${rows.length} 条（单页最多 100 行，派完这一批清单会停在这里，点「全选本页可派的」接着派）`
          : ''
      ElMessage.info(
        `已把本页「未派单」的 ${rows.length} 条勾好${statusBeforeNone.value !== null ? '（状态已随未派单筛到「待执行」）' : ''}${moreHint}——点「派给选中的 ${rows.length} 条」或「沿用上次派法」，再确认一次就派`,
      )
    } else {
      ElMessage.info('「未派单」这一桶本页没有能派的（可能被状态筛选或条数上限挡住了），先清掉筛选再看')
    }
  }
}

/** v5.24：拉「各院区逾期」，失败只提示不改表（这一行是辅助信息，不该让清单跟着红） */
async function loadOverdueSummary() {
  try {
    orgSummary.value = await listOverdueByOrg({ beforeDate: beforeDate.value })
  } catch (e) {
    orgSummary.value = []
  }
}

function onTaskSelection(rows: CareTask[]) {
  // v5.46：批量条刚冒出来时，若上次派给的人还在目录里，直接把下拉预填成他——
  // 只在这一刻预填（从「没勾」到「勾了」），之后用户自己清空/改选都不会被再塞回去。
  if (rows.length && !selectedTasks.value.length && !assignTarget.value && prefAssignee.value) {
    assignTarget.value = prefAssigneeId.value
  }
  selectedTasks.value = rows
}

function clearTaskSelection() {
  selectedTasks.value = []
  taskTableRef.value?.clearSelection()
}

/**
 * v5.45：勾「本页能派的」——只勾「待执行 + 还没派人」的行。
 * 不能用 el-table 的 toggleAllSelection：那是全页全选，会把已完成 / 已跳过 / 已有执行人的行一起勾上，整批派单必然 400。
 */
function selectAssignable() {
  const rows = assignableRows.value
  if (!rows.length) {
    ElMessage.warning('本页没有能派的任务（要么都派过人了，要么都已做完）')
    return
  }
  rows.forEach((r) => taskTableRef.value?.toggleRowSelection(r, true))
}

/**
 * v5.46「沿用上次派法」：一键把本页能派的勾上 + 把执行人设回上次那个人。
 * 只省「勾选 + 找名字」这两步，**确认弹窗照旧**——一次派几十条，不该有绕过确认的路。
 */
function repeatLastAssign() {
  if (!prefAssignee.value) {
    ElMessage.warning('还没有「上次派给谁」可沿用，先手动派一次')
    return
  }
  const rows = assignableRows.value
  if (!rows.length) {
    ElMessage.warning('本页没有能派的任务（要么都派过人了，要么都已做完）')
    return
  }
  assignTarget.value = prefAssigneeId.value
  rows.forEach((r) => taskTableRef.value?.toggleRowSelection(r, true))
  ElMessage.info(
    `已勾好本页 ${rows.length} 条、执行人沿用${prefScopeLabel.value} ${prefAssigneeText.value}——点「派给选中的 ${rows.length} 条」再确认一次就派`,
  )
}

/**
 * v5.44 批量派单：把勾中的「未派单」待执行任务整批派给一个人。
 * 先确认（整批全或无），成功后清空勾选、重拉清单与交班小结（交班的「未派单」数字会跟着变）。
 */
async function submitBulkAssign() {
  if (unassignableSelected.value.length) {
    ElMessage.warning(
      `勾选里有 ${unassignableSelected.value.length} 条派不动（已完成 / 已跳过 / 已有执行人），整批会一条都不成功；先取消这几条再派`,
    )
    return
  }
  if (!selectedTasks.value.length) {
    ElMessage.warning('先勾选要派的几条任务')
    return
  }
  if (!assignTarget.value) {
    ElMessage.warning('先选好要派给谁')
    return
  }
  const who = executors.value.find((e) => e.id === assignTarget.value)
  const whoText = who ? `${who.real_name}（${who.username}）` : `#${assignTarget.value}`
  try {
    await ElMessageBox.confirm(
      `把选中的 ${selectedTasks.value.length} 条任务整批派给 ${whoText}？整批全或无：只要有一条已经派给别人、已经完成或已经跳过，整批都不会成功，并会点名卡在哪一条。`,
      '批量派单',
      { confirmButtonText: '确认派单', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  bulkAssigning.value = true
  // v5.53：派之前先算「这一桶还剩多少」——派成功才用，失败不报（数字要跟服务端刚确认的那批对齐）
  const leftAfterAssign =
    assigneeFilter.value === 'none' &&
    noneBucketPending.value !== null &&
    !narrowedByElderOrOrg.value &&
    noneBucketPending.value > selectedTasks.value.length
      ? noneBucketPending.value - selectedTasks.value.length
      : null
  try {
    const r = await bulkAssignCareTasks(
      selectedTasks.value.map((t) => t.id),
      assignTarget.value,
    )
    ElMessage.success(
      `已把 ${r.assigned} 条派给 ${r.executorName}（${who ? who.username : '#' + r.executorId}）` +
        (r.orgMoved ? `；其中 ${r.orgMoved} 条本来没挂院区，已随执行人落院区` : ''),
    )
    // v5.46/v5.47：派成功了才算「这个院区的上次派法」，失败不写（否则记忆会被一次 400 带偏）
    const nextPrefs = withAssigneePref(assigneePrefs.value, prefBucket.value, assignTarget.value)
    assigneePrefs.value = nextPrefs
    writeAssigneePrefs(nextPrefs)
    clearTaskSelection()
    if (leftAfterAssign !== null) {
      // 桶里还有下一批：清单照旧停在「未派单 + 待执行」，派完的这批已经不在里面，下一页自动顶上来
      noneBucketPending.value = leftAfterAssign
    }
    await loadTasks()
    await loadHandover()
    if (leftAfterAssign !== null && assigneeFilter.value === 'none') {
      ElMessage.info(
        `「未派单」这一桶还剩 ${leftAfterAssign} 条「待执行」；清单已经停在「未派单」上，本页能派 ${assignableRows.value.length} 条——点「全选本页可派的（${assignableRows.value.length} 条）」接着派下一批`,
      )
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    bulkAssigning.value = false
  }
}

/** 点某个院区 = 把下拉切到它（再点同一个就清回「全部院区」） */
function pickOrg(id: number) {
  orgId.value = orgId.value === id ? undefined : id
  onOrgChange()
}

/**
 * v5.43 点交接班「按班组」那两行兜底桶 = 按「派单维度」筛清单（同值再点清回）。
 * 与班组互斥：要筛「未派单 / 执行人未编班组」，就得先把「班组」下拉清掉。
 */
function pickAssignee(b: 'none' | 'teamless', bucketPending?: number | null) {
  const turningOn = assigneeFilter.value !== b
  assigneeFilter.value = turningOn ? b : ''
  if (assigneeFilter.value) {
    teamFilter.value = undefined
  }
  // v5.54：这一下是用户自己点的——记忆跟着改成他这次的选择，回填标记归位
  saveAssigneeFilter(ASSIGNEE_FILTER_PC_KEY, assigneeFilter.value)
  assigneeFromMemo.value = false
  // v5.52：交班那行报的「待执行」条数只在真正进入未派单时才有意义（全租户口径）
  noneBucketPending.value = assigneeFilter.value === 'none' ? (bucketPending ?? null) : null
  // v5.51：只有「点进来变成未派单」这一下，才顺手把状态筛到「待执行」并记下原状态；
  // 逾期模式下状态由后端固定为待执行，这里不动（动了也无效，反而会跟还原逻辑打架）。
  if (assigneeFilter.value === 'none' && !overdueOnly.value) {
    if (statusBeforeNone.value === null) {
      statusBeforeNone.value = taskStatus.value
    }
    taskStatus.value = 'PENDING'
  } else {
    restoreStatus()
  }
  // v5.49：只有「点进来变成未派单」这一下才顺手把能派的勾好；再点同一行清回时不勾
  autoSelectNone.value = assigneeFilter.value === 'none'
  loadTasks()
}

/** v5.51：离开「未派单」时把状态还原成点之前那个——但只在用户没自己改过的情况下还原 */
function restoreStatus() {
  if (statusBeforeNone.value === null) {
    return
  }
  if (taskStatus.value === 'PENDING' && statusBeforeNone.value !== 'PENDING') {
    taskStatus.value = statusBeforeNone.value
  }
  statusBeforeNone.value = null
}

/** v5.43 清回派单维度（那条小标签上的「清回」用） */
function clearAssignee() {
  assigneeFilter.value = ''
  autoSelectNone.value = false
  // v5.54：用户明确清回了，记忆也要跟着清——否则刷新后又冒出来，等于没清
  saveAssigneeFilter(ASSIGNEE_FILTER_PC_KEY, undefined)
  assigneeFromMemo.value = false
  restoreStatus()
  loadTasks()
}

/** 勾选「只看逾期未做」时切到任务页并重拉；取消勾选回到「当日任务」口径 */
function onOverdueSortChange() {
  // 排序只进 URL（便于把「最久优先」这一屏直接发给别人），不弹提示
  const q = { ...route.query, overdueSort: overdueSort.value }
  router.replace({ query: q })
  loadTasks()
}

/** 改逾期截止日：同样只进 URL + 重拉清单；晚于今天由控件本身挡住（disabledDate） */
function onBeforeDateChange() {
  if (!beforeDate.value) {
    beforeDate.value = todayStr
  }
  const q = { ...route.query, beforeDate: beforeDate.value }
  router.replace({ query: q })
  loadTasks()
}

/** v5.23 切院区：进 URL + 重拉（逾期/按天两种模式都认这个筛选） */
function onOrgChange() {
  const q: Record<string, string> = {}
  for (const [k, v] of Object.entries(route.query)) {
    if (typeof v === 'string') {
      q[k] = v
    }
  }
  if (orgId.value === undefined || orgId.value === null) {
    delete q.orgId
  } else {
    q.orgId = String(orgId.value)
  }
  saveOrgFilter(ORG_FILTER_PC_KEY, orgId.value)
  orgFromMemo.value = false
  router.replace({ query: q })
  loadTasks()
}

/** v5.33 切班组：进 URL + 重拉；流程与 `onOrgChange` 一致（两种模式都认这个筛选） */
function onTeamChange() {
  const q: Record<string, string> = {}
  for (const [k, v] of Object.entries(route.query)) {
    if (typeof v === 'string') {
      q[k] = v
    }
  }
  if (!teamFilter.value) {
    delete q.teamName
  } else {
    q.teamName = teamFilter.value
  }
  saveTeamFilter(TEAM_FILTER_PC_KEY, teamFilter.value)
  teamFromMemo.value = false
  router.replace({ query: q })
  loadTasks()
}

/** 点某个班组 = 把下拉切到它（再点同一个就清回「全部班组」） */
function pickTeam(name: string) {
  // v5.43：派单维度与班组互斥（teamName + assignee 同传 → 400），点真班组行先把派单维度清掉
  if (assigneeFilter.value) {
    assigneeFilter.value = ''
    // v5.54：维度被挤掉了，记忆跟着清（不然下次刷新又跟班组打架）
    saveAssigneeFilter(ASSIGNEE_FILTER_PC_KEY, undefined)
    assigneeFromMemo.value = false
    restoreStatus()
  }
  teamFilter.value = teamFilter.value === name ? undefined : name
  onTeamChange()
}

/** v5.37：这次筛的班组是「上次记住的」还是「这次自己选的」——记忆回填是静的，
 *  用户看到下拉自己变成「早班组」会以为别人改的，所以要把这件事说出来并可一键清回。
 *  v5.38 起院区也记了，两条共用同一个提示条（两条提示条会打架）。 */
const teamFromMemo = ref(false)
const orgFromMemo = ref(false)

/** 提示条文案：把「被你记住的」那几项说清楚；一个都没回填时为空串（不显示） */
const memoText = computed(() => {
  const parts: string[] = []
  if (orgFromMemo.value && orgId.value !== undefined && orgId.value !== null) parts.push(`院区「${orgLabel.value}」`)
  if (teamFromMemo.value && teamFilter.value) parts.push(`班组「${teamFilter.value}」`)
  // v5.54：派单维度回填也进同一条提示（多条提示条会打架）；与班组互斥，真回填了就不会有班组那项
  if (assigneeFromMemo.value && assigneeFilter.value) {
    parts.push(`派单维度「${assigneeFilter.value === 'none' ? '未派单（人还没派）' : '执行人未编班组'}」`)
  }
  if (!parts.length) return ''
  return `已按上次的筛选回填：${parts.join('、')}（本机记住的，不是你这次选的）`
})

/** 一键清回全部筛选：清记忆 + 清筛选 + 删 URL 参数 + 重拉（判定「是否记忆」的两位一起归位） */
function clearMemos() {
  teamFilter.value = undefined
  orgId.value = undefined
  teamFromMemo.value = false
  orgFromMemo.value = false
  saveTeamFilter(TEAM_FILTER_PC_KEY, undefined)
  saveOrgFilter(ORG_FILTER_PC_KEY, undefined)
  // v5.54：只有「记忆回填的」派单维度才顺手清掉——用户这次自己点的维度不该被这条按钮抹掉
  if (assigneeFromMemo.value) {
    assigneeFilter.value = ''
    assigneeFromMemo.value = false
    saveAssigneeFilter(ASSIGNEE_FILTER_PC_KEY, undefined)
    restoreStatus()
  }
  const q: Record<string, string> = {}
  for (const [k, v] of Object.entries(route.query)) {
    if (typeof v === 'string') {
      q[k] = v
    }
  }
  delete q.teamName
  delete q.orgId
  router.replace({ query: q })
  loadTasks()
}

/** 灰字里的班组表述：没筛 = 「全部班组」，否则就是这个名字 */
const teamLabel = computed(() => teamFilter.value || '全部班组')

/** 灰字里的院区表述：没筛 = 「全部院区」，0 = 公共池，其它 = 目录里的名字 */
const orgLabel = computed(() => {
  if (orgId.value === undefined || orgId.value === null) {
    return '全部院区'
  }
  const hit = orgOptions.value.find((o) => o.id === orgId.value)
  return hit ? hit.name : `院区 #${orgId.value}`
})

/**
 * v5.50：小标签上把「还叠着的筛选」点名。
 * 交班那行的数字是全天台账、全租户口径（不跟筛选走），清单却还老实叠着老人 / 院区 / 状态 / 日期；
 * 只写「只看：未派单」，人会以为「交班说 2 条待执行，清单怎么不是 2 条」——两边都没错，是口径不同。
 */
const assigneeEcho = computed(() => {
  const parts: string[] = []
  if (elderId.value !== undefined && elderId.value !== null) {
    const hit = elders.value.find((e) => e.id === elderId.value)
    parts.push(hit ? `老人「${hit.name}」` : `老人 #${elderId.value}`)
  }
  if (orgId.value !== undefined && orgId.value !== null) {
    parts.push(`院区「${orgLabel.value}」`)
  }
  if (taskStatus.value) {
    const map: Record<string, string> = { PENDING: '待执行', DONE: '已完成', SKIPPED: '已跳过' }
    // v5.51：这个「待执行」如果是点未派单时自动带的，要说清楚，否则像筛选被莫名改掉了
    const auto = statusBeforeNone.value !== null && taskStatus.value === 'PENDING'
    parts.push(`状态「${map[taskStatus.value] || taskStatus.value}」${auto ? '（随「未派单」自动带上，清回会还原）' : ''}`)
  }
  if (overdueOnly.value) {
    parts.push(`逾期未做（早于 ${beforeDate.value}）`)
  } else if (shiftDate.value !== todayStr) {
    parts.push(`班次日期 ${shiftDate.value}`)
  }
  return parts.length ? `清单还叠着：${parts.join('、')}` : ''
})

/** v5.22：导出当前这一屏（筛选原样带过去；文件名由后端给：care-tasks-overdue-<截止日>.csv） */
const exporting = ref(false)
async function exportTasks() {
  exporting.value = true
  try {
    await exportCareTasks({
      elderId: elderId.value,
      orgId: orgId.value,
      teamName: teamFilter.value,
      assignee: assigneeFilter.value || undefined,
      ...(overdueOnly.value
        ? { overdue: true, overdueSort: overdueSort.value, beforeDate: beforeDate.value }
        : { shiftDate: shiftDate.value, status: taskStatus.value || undefined }),
    })
    ElMessage.success(overdueOnly.value ? '已导出逾期清单' : '已导出任务清单')
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    exporting.value = false
  }
}

async function onOverdueToggle() {
  if (overdueOnly.value) {
    taskStatus.value = ''
    tab.value = 'task'
  }
  await refreshAll()
}

function openTaskCreate() {
  if (!elderId.value) {
    ElMessage.warning('先选一位老人')
    return
  }
  taskForm.planId = undefined
  taskForm.executorId = undefined
  taskForm.timeSlot = '早'
  taskForm.content = ''
  taskDialog.value = true
}

async function submitTask() {
  if (!taskForm.content.trim()) {
    ElMessage.warning('任务内容不能为空')
    return
  }
  taskSaving.value = true
  try {
    await createCareTask({
      elderId: elderId.value as number,
      planId: taskForm.planId ?? null,
      executorId: taskForm.executorId ?? null,
      shiftDate: shiftDate.value,
      timeSlot: taskForm.timeSlot,
      content: taskForm.content.trim(),
    })
    ElMessage.success('任务已创建')
    taskDialog.value = false
    await loadTasks()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    taskSaving.value = false
  }
}

const doneDialog = ref(false)
const doneSaving = ref(false)
const doneTarget = ref<CareTask | null>(null)
const doneForm = reactive({ note: '', category: '生活照料' })

function openDone(row: CareTask) {
  doneTarget.value = row
  doneForm.note = ''
  doneForm.category = '生活照料'
  doneDialog.value = true
}

async function submitDone() {
  if (!doneTarget.value) return
  doneSaving.value = true
  try {
    const res = await doneCareTask(doneTarget.value.id, {
      note: doneForm.note.trim() || undefined,
      category: doneForm.category,
    })
    ElMessage.success(`已完成，生成护理记录 #${res.recordId ?? '-'}`)
    doneDialog.value = false
    await Promise.all([loadTasks(), loadRecords()])
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    doneSaving.value = false
  }
}

async function skip(row: CareTask) {
  try {
    await ElMessageBox.confirm(
      `跳过任务「${row.content}」？跳过不生成护理记录，只在任务上留状态。`,
      '跳过确认',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await skipCareTask(row.id)
    ElMessage.success('已跳过')
    await loadTasks()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function removeTask(row: CareTask) {
  try {
    await ElMessageBox.confirm(`删除任务「${row.content}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteCareTask(row.id)
    ElMessage.success('已删除')
    await loadTasks()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 记录 ----------------
const recordLoading = ref(false)
const records = ref<CareRecord[]>([])
const recordDialog = ref(false)
const recordSaving = ref(false)
const recordForm = reactive({ category: '护理', content: '', source: 'WEB' })

async function loadRecords() {
  recordLoading.value = true
  try {
    const res = await listCareRecords({
      page: 1,
      size: 100,
      elderId: elderId.value,
      shiftDate: shiftDate.value,
    })
    records.value = res.records
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    recordLoading.value = false
  }
}

function openRecordCreate() {
  if (!elderId.value) {
    ElMessage.warning('先选一位老人')
    return
  }
  recordForm.category = '护理'
  recordForm.content = ''
  recordForm.source = 'WEB'
  recordDialog.value = true
}

async function submitRecord() {
  if (!recordForm.content.trim()) {
    ElMessage.warning('记录内容不能为空')
    return
  }
  recordSaving.value = true
  try {
    await createCareRecord({
      elderId: elderId.value as number,
      shiftDate: shiftDate.value,
      category: recordForm.category,
      content: recordForm.content.trim(),
      source: recordForm.source,
    })
    ElMessage.success('记录已登记')
    recordDialog.value = false
    await loadRecords()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    recordSaving.value = false
  }
}

// ---------------- 附件（元数据） ----------------
const attachDrawer = ref(false)
const attachLoading = ref(false)
const attachRows = ref<Attachment[]>([])
const attachTarget = ref<CareRecord | null>(null)
const attachForm = reactive({ fileName: '', filePath: '', mime: '' })

async function openAttach(row: CareRecord) {
  attachTarget.value = row
  attachForm.fileName = ''
  attachForm.filePath = ''
  attachForm.mime = ''
  attachDrawer.value = true
  await loadAttachments()
}

async function loadAttachments() {
  if (!attachTarget.value) return
  attachLoading.value = true
  try {
    const res = await listAttachments({ page: 1, size: 50, bizType: 'care_record', bizId: attachTarget.value.id })
    attachRows.value = res.records
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    attachLoading.value = false
  }
}

async function submitAttachment() {
  if (!attachTarget.value) return
  if (!attachForm.fileName.trim() || !attachForm.filePath.trim()) {
    ElMessage.warning('文件名和存储路径都要填（PoC 只登记元数据，不上传文件本体）')
    return
  }
  try {
    await createAttachment({
      bizType: 'care_record',
      bizId: attachTarget.value.id,
      fileName: attachForm.fileName.trim(),
      filePath: attachForm.filePath.trim(),
      mime: attachForm.mime.trim() || undefined,
    })
    ElMessage.success('附件已登记')
    attachForm.fileName = ''
    attachForm.filePath = ''
    attachForm.mime = ''
    await loadAttachments()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function removeAttachment(row: Attachment) {
  try {
    await ElMessageBox.confirm(`解除附件登记「${row.fileName}」？`, '确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteAttachment(row.id)
    ElMessage.success('已解除')
    await loadAttachments()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

// ---------------- 联动 ----------------
async function loadElders() {
  try {
    const res = await listElders({ page: 1, size: 200 })
    elders.value = res.records
    if (!elderId.value && res.records.length) {
      elderId.value = res.records[0].id
    }
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function loadOrgOptions() {
  try {
    orgOptions.value = await listCareTaskOrgs()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/** v5.33 班组目录：失败不弹错（下拉空着不影响清单，筛选仍可清空） */
async function loadTeamOptions() {
  try {
    teamOptions.value = await listCareTaskTeams()
  } catch (e) {
    teamOptions.value = []
  }
}

// ---------------- v5.29：PC 任务页的交接班小结 ----------------
// 与移动端 /m/tasks 同一份数据、同一个端点（groupBy=slot|org）。这里多一件事：按院区那一维的行可点，
// 点一下就把上面的院区下拉切到它（再点一次清回全部院区）。小结口径是「这一天全天台账」，
// 不跟老人 / 状态筛选走——否则「共 N」会变成「筛出来的 N」，就不再是交班时对账用的那个数。
const handover = ref<CareTaskHandover | null>(null)
// v5.30：记住上次看的是哪个维度（PC 与移动端两个 key 分仓，互不覆盖）
const handoverGroup = ref<'slot' | 'org' | 'team'>(readHandoverGroup(HANDOVER_GROUP_PC_KEY))
const handoverLoading = ref(false)

async function loadHandover() {
  // 逾期模式看的是「早于截止日」那批，与「今天这一天的交班」不是一回事，整块不显示也不拉
  if (overdueOnly.value) {
    handover.value = null
    return
  }
  handoverLoading.value = true
  try {
    handover.value = await getCareHandover({ shiftDate: shiftDate.value, groupBy: handoverGroup.value })
  } catch (e) {
    handover.value = null
  } finally {
    handoverLoading.value = false
  }
}

/** 换维度只重拉这一块（不换日期、不动筛选），顺手记下来（下次进来还是这个维度） */
function onHandoverGroupChange() {
  saveHandoverGroup(HANDOVER_GROUP_PC_KEY, handoverGroup.value)
  loadHandover()
}

/** 按院区那一维的行可点：点 = 筛到该院区，再点同一行 = 清回全部院区 */
function pickHandoverRow(r: CareTaskHandoverRow) {
  // v5.33：按班组维度下，点真班组行即把「班组」筛到它
  // v5.43：「未派单」「执行人未编班组」两行也接上了——它们不是班组，点它们 = 按派单维度筛（bucket）
  if (handoverGroup.value === 'team') {
    if (r.team) {
      pickTeam(r.team)
    } else if (r.bucket) {
      // v5.52：把这一行报的待执行条数带下去，用于「本页只勾了一部分」的说明
      pickAssignee(r.bucket, r.bucket === 'none' ? r.pending : null)
    }
    return
  }
  if (handoverGroup.value !== 'org' || r.orgId === undefined || r.orgId === null) {
    return
  }
  pickOrg(r.orgId)
}

const handoverEmpty = computed(() => {
  const h = handover.value
  if (!h || !h.rows.length) {
    return ''
  }
  return h.rows.every((r) => r.total === 0) ? '这一天还没有任务（下派后会出现在这里）。' : ''
})

async function refreshAll() {
  await Promise.all([loadPlans(), loadTasks(), loadRecords(), loadHandover()])
}

onMounted(async () => {
  await loadElders()
  await loadExecutors()
  // v5.46/v5.47：执行人目录到手后整表核一遍——桶里的 id 目录里还在才留，核不上整桶丢弃
  const pruned = pruneAssigneePrefs(assigneePrefs.value, executors.value.map((e) => e.id))
  if (Object.keys(pruned).length !== Object.keys(assigneePrefs.value).length) {
    assigneePrefs.value = pruned
    writeAssigneePrefs(pruned)
  }
  await loadOrgOptions()
  await loadTeamOptions()
  // el-select 在没有初始值时会把第一个选项当成选中项（档案列表按 id 倒序，第一条是最新档案）。
  // 从工作台「逾期未做」点进来没带 elderId，若不把这种「假选中」清掉，逾期清单会被无声地
  // 收窄到某一位老人（看起来像「一条逾期都没有」）。
  if (!route.query.elderId) {
    await nextTick()
    elderId.value = undefined
  }
  // v5.23 同理：院区下拉初次挂载也会「假选中」第一个组织，没带 URL 参数就清成「全部院区」
  if (!route.query.orgId) {
    await nextTick()
    orgId.value = undefined
  }
  // v5.38：院区同样清完假选中再回填（只认目录里还在的 id；URL 带 orgId 时按 URL 走）
  if (!route.query.orgId) {
    orgId.value = resolveOrgFilter(ORG_FILTER_PC_KEY, orgOptions.value.map((o) => o.id))
    orgFromMemo.value = !!orgId.value
  }
  // v5.33 班组下拉同理：没带 URL 参数就清成「全部班组」（否则会假选中第一个班组）
  if (!route.query.teamName) {
    await nextTick()
    teamFilter.value = undefined
  }
  // v5.36：清完假选中再回填「上次筛的班组」（顺序反了会被上面那段清掉）。
  // 只认服务端目录里还在的班组名，核不上就丢弃——否则第一批清单会 400。
  // v5.54：派单维度也记（只记维度本身），它与班组互斥——记住的维度在，就不回填班组；
  // URL 带 teamName 时按 URL 走，维度这次不回填（两个同传会 400），记忆原样留着下次用。
  const memoAssignee = route.query.teamName ? '' : resolveAssigneeFilter(ASSIGNEE_FILTER_PC_KEY)
  if (memoAssignee) {
    assigneeFilter.value = memoAssignee
    assigneeFromMemo.value = true
    teamFilter.value = undefined
    teamFromMemo.value = false
    // 记忆回填不是点击：不自动勾选（勾选是动作，不能自己冒出来）；
    // 但状态照样跟着维度走——否则第一屏又是「100 行历史、一条都派不动」。
    if (memoAssignee === 'none' && !overdueOnly.value) {
      statusBeforeNone.value = taskStatus.value
      taskStatus.value = 'PENDING'
    }
  } else if (!route.query.teamName) {
    teamFilter.value = resolveTeamFilter(TEAM_FILTER_PC_KEY, teamOptions.value)
    teamFromMemo.value = !!teamFilter.value
  }
  // 逾期模式不需要先选老人：直接拉本数据范围内全部逾期任务
  if (elderId.value || overdueOnly.value) {
    await refreshAll()
  } else {
    // v5.29：小结与老人筛选无关，挂载时先拉它（refreshAll 里也有，但那条分支走不到这里）
    await loadHandover()
    // v5.54：没选老人时原本不拉清单；派单维度是回填的，清单得跟着拉才看得出「筛选还在」
    if (memoAssignee) {
      await loadTasks()
    }
  }
})
</script>

<template>
  <div class="ky-page">
    <div class="ky-page-head">
      <h2>照护执行</h2>
      <div class="ky-tools">
        <el-select
          v-model="elderId"
          filterable
          clearable
          placeholder="选老人（可清空看全量）"
          style="width: 230px"
          @change="refreshAll"
        >
          <el-option v-for="o in elderOptions" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
        <el-select
          v-model="orgId"
          clearable
          placeholder="院区（默认全部）"
          style="width: 190px"
          @change="onOrgChange"
        >
          <el-option v-for="o in orgOptions" :key="o.id" :label="o.name" :value="o.id" />
        </el-select>
        <el-select
          v-model="teamFilter"
          clearable
          placeholder="班组（默认全部）"
          style="width: 170px"
          @change="onTeamChange"
        >
          <el-option v-for="t in teamOptions" :key="t" :label="t" :value="t" />
        </el-select>
        <el-date-picker
          v-model="shiftDate"
          type="date"
          value-format="YYYY-MM-DD"
          placeholder="班次日期"
          style="width: 150px"
          :disabled="overdueOnly"
          @change="refreshAll"
        />
        <el-checkbox v-model="overdueOnly" @change="onOverdueToggle">只看逾期未做</el-checkbox>
        <el-radio-group
          v-if="overdueOnly"
          v-model="overdueSort"
          size="small"
          @change="onOverdueSortChange"
        >
          <el-radio-button label="oldest">最久优先</el-radio-button>
          <el-radio-button label="newest">最近优先</el-radio-button>
        </el-radio-group>
        <el-date-picker
          v-if="overdueOnly"
          v-model="beforeDate"
          type="date"
          value-format="YYYY-MM-DD"
          placeholder="截止到（默认今天）"
          style="width: 170px"
          :clearable="false"
          :disabled-date="(d: Date) => d.getTime() > Date.now()"
          @change="onBeforeDateChange"
        />
        <el-button @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="闭环口径：计划挂在档案上 → 任务按班次派发 → 完成任务当场生成护理记录；护理记录只增不改，纠错要新增一条更正记录。"
    />

    <el-tabs v-model="tab" style="margin-top: 12px">
      <el-tab-pane label="照护计划" name="plan">
        <div class="ky-tools" style="margin-bottom: 10px">
          <el-button type="primary" @click="openPlanCreate">新建计划</el-button>
          <span class="ky-muted">当前老人：{{ elderId ? elderName(elderId) : '未选（显示全部）' }}</span>
        </div>
        <el-table v-loading="planLoading" :data="plans" border stripe>
          <el-table-column prop="planNo" label="计划编号" width="190" />
          <el-table-column label="老人" width="120">
            <template #default="{ row }">{{ elderName(row.elderId) }}</template>
          </el-table-column>
          <el-table-column prop="careLevel" label="护理等级" width="100" />
          <el-table-column prop="effectiveFrom" label="生效起" width="110" />
          <el-table-column prop="effectiveTo" label="生效止" width="110">
            <template #default="{ row }">{{ row.effectiveTo || '长期' }}</template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag :type="row.status === 'ACTIVE' ? 'success' : row.status === 'CLOSED' ? 'info' : 'warning'">
                {{ planStatusText[row.status] || row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="服务项目" min-width="240">
            <template #default="{ row }">{{ itemsText(row) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="150" fixed="right">
            <template #default="{ row }">
              <el-button size="small" @click="openPlanEdit(row)">编辑</el-button>
              <el-button size="small" type="danger" @click="removePlan(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="当日任务" name="task">
        <div class="ky-tools" style="margin-bottom: 10px">
          <el-button type="primary" @click="openTaskCreate">新建任务</el-button>
          <el-button :loading="exporting" @click="exportTasks">
            {{ overdueOnly ? '导出逾期清单' : '导出任务清单' }}
          </el-button>
          <el-button :disabled="!assignableRows.length" @click="selectAssignable">
            全选本页可派的（{{ assignableRows.length }} 条）
          </el-button>
          <el-button
            v-if="prefAssignee"
            :disabled="!assignableRows.length"
            @click="repeatLastAssign"
          >
            沿用上次派法{{ prefScopeLabel }}：{{ prefAssignee.real_name }}（{{ assignableRows.length }} 条）
          </el-button>
          <el-select
            v-model="taskStatus"
            placeholder="全部状态"
            clearable
            style="width: 130px"
            :disabled="overdueOnly"
            @change="loadTasks"
          >
            <el-option label="待执行" value="PENDING" />
            <el-option label="已完成" value="DONE" />
            <el-option label="已跳过" value="SKIPPED" />
          </el-select>
          <span class="ky-muted">
            {{
              overdueOnly
                ? '逾期未做：班次日期早于 ' + beforeDate + '（可改，最晚到今天 ' + todayStr + '）、状态「待执行」（不受班次日期与状态筛选影响）；排序：' +
                  (overdueSort === 'newest' ? '最近优先（原班次日期降序）' : '最久优先（原班次日期升序，同一日期按早→夜间再按 ID）') +
                  '；工作台与移动端摘要格仍按「早于今天」统计'
                : '班次日期 ' + shiftDate
            }}<br />
            院区：{{ orgLabel }}（「公共池（未指定院区）」是没挂院区的任务；筛院区在数据范围之上再收一层）<br />
            班组：{{ teamLabel }}（只看该班组执行人名下的任务；「未派单」「执行人未编班组」不是班组，点它们按派单维度筛清单）
          </span>
        </div>
        <div v-if="assigneeFilter" class="c-assignee">
          <span class="c-assignee-text">
            只看：{{ assigneeFilter === 'none' ? '未派单（人还没派）' : '执行人未编班组' }}<template v-if="assigneeEcho">· {{ assigneeEcho }}</template>
          </span>
          <el-button size="small" text @click="clearAssignee">清回</el-button>
        </div>
        <div v-if="memoText" class="c-memo">
          <span class="c-memo-text">{{ memoText }}</span>
          <button type="button" class="c-memo-btn" @click="clearMemos">清回全部筛选</button>
        </div>
        <div v-if="!overdueOnly" class="c-handover">
          <div class="c-handover-head">
            <span class="c-handover-title">今日交班小结（{{ shiftDate }}）</span>
            <el-radio-group v-model="handoverGroup" size="small" @change="onHandoverGroupChange">
              <el-radio-button label="slot">按班次</el-radio-button>
              <el-radio-button label="org">按院区</el-radio-button>
              <el-radio-button label="team">按班组</el-radio-button>
            </el-radio-group>
            <span class="c-handover-note">
              全天台账口径，不跟上面的老人 / 状态筛选走；{{ handoverGroup === 'org' ? '点院区行即把院区下拉切到它，再点一次清回全部院区。' : handoverGroup === 'team' ? '点班组行即把「班组」筛到它，再点一次清回全部班组；「未派单」「执行人未编班组」不是班组，点它们按派单维度筛清单，再点一次清回。' : '按班次看今天各时段做完多少、还剩多少。' }}
            </span>
          </div>
          <div v-if="handover" v-loading="handoverLoading" class="c-handover-body">
            <div
              v-for="r in handover.rows"
              :key="String(r.slot ?? r.orgId ?? r.teamLabel)"
              class="c-handover-row"
              :class="{
                clickable:
                  handoverGroup === 'org' || (handoverGroup === 'team' && (!!r.team || !!r.bucket)),
                on:
                  (handoverGroup === 'org' && orgId !== undefined && orgId !== null && r.orgId === orgId) ||
                  (handoverGroup === 'team' &&
                    ((!!r.team && r.team === teamFilter) || (!!r.bucket && assigneeFilter === r.bucket))),
              }"
              @click="pickHandoverRow(r)"
            >
              <span class="c-handover-name">{{ r.teamLabel || r.slot || r.orgName || '未定' }}</span>
              <span class="c-handover-nums">
                共 {{ r.total }} · 已完成 {{ r.done }} · 待执行 {{ r.pending }}<template v-if="r.skipped"> · 已跳过 {{ r.skipped }}</template>
              </span>
            </div>
            <div v-if="handoverEmpty" class="c-handover-row">{{ handoverEmpty }}</div>
            <div class="c-handover-foot">今天之前仍欠 {{ handover.overdue }} 条</div>
          </div>
          <div v-else class="c-handover-body ky-muted">
            {{ handoverLoading ? '交班小结加载中…' : '交班小结暂时取不到（不影响下面的任务清单）。' }}
          </div>
        </div>
        <org-overdue-strip
          v-if="overdueOnly"
          :rows="orgSummary"
          :selected="orgId ?? null"
          mode="page"
          :page-label="'各院区逾期（截止 ' + beforeDate + '，点院区即筛，再点一次清回全部）：'"
          @open="pickOrg"
        />
        <div v-if="selectedTasks.length" class="c-bulk">
          <span class="c-bulk-text">已选 {{ selectedTasks.length }} 条（只派得动「待执行 + 还没派人」的）</span>
          <el-select
            v-model="assignTarget"
            class="c-bulk-select"
            placeholder="派给谁（可执行人员）"
            filterable
          >
            <el-option-group v-for="g in execGroups" :key="g.key" :label="g.label">
              <el-option v-for="e in g.items" :key="e.id" :label="execLabel(e)" :value="e.id" />
            </el-option-group>
          </el-select>
          <el-button
            type="primary"
            :loading="bulkAssigning"
            :disabled="!assignTarget || !!unassignableSelected.length"
            @click="submitBulkAssign"
          >
            派给选中的 {{ selectedTasks.length }} 条
          </el-button>
          <el-button text @click="clearTaskSelection">清空选择</el-button>
          <span v-if="unassignableSelected.length" class="c-bulk-warn">
            含 {{ unassignableSelected.length }} 条派不动的（已完成 / 已跳过 / 已有执行人），整批会一条都不成功——先在表里取消这几条，再点「派给选中的」。
          </span>
          <span v-if="assignHint" class="c-bulk-hint">{{ assignHint }}</span>
        </div>
        <div v-if="overflowHint" class="c-overflow">{{ overflowHint }}</div>
        <el-table
          ref="taskTableRef"
          v-loading="taskLoading"
          :data="tasks"
          row-key="id"
          border
          stripe
          @selection-change="onTaskSelection"
        >
          <el-table-column type="selection" width="42" />
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column label="老人" width="110">
            <template #default="{ row }">{{ elderName(row.elderId) }}</template>
          </el-table-column>
          <el-table-column v-if="overdueOnly" label="班次日期" width="150">
            <template #default="{ row }">
              <span>{{ row.shiftDate }}</span>
              <span v-if="row.overdueDays" class="ky-late">逾期 {{ row.overdueDays }} 天</span>
            </template>
          </el-table-column>
          <el-table-column prop="timeSlot" label="时段" width="80" />
          <el-table-column label="院区" width="150">
            <template #default="{ row }">{{ row.orgName || '公共池' }}</template>
          </el-table-column>
          <el-table-column label="执行人" width="110">
            <template #default="{ row }">{{ row.executorName || executorName(row.executorId) }}</template>
          </el-table-column>
          <el-table-column prop="content" label="任务内容" min-width="220" />
          <el-table-column label="来源计划" width="120">
            <template #default="{ row }">{{ row.planId ? `#${row.planId}` : '临时' }}</template>
          </el-table-column>
          <el-table-column label="状态" width="95">
            <template #default="{ row }">
              <el-tag :type="row.status === 'DONE' ? 'success' : row.status === 'SKIPPED' ? 'info' : 'warning'">
                {{ taskStatusText[row.status] || row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="记录" width="90">
            <template #default="{ row }">{{ row.recordId ? `#${row.recordId}` : '—' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="200" fixed="right">
            <template #default="{ row }">
              <el-button size="small" type="primary" :disabled="row.status !== 'PENDING'" @click="openDone(row)">
                完成
              </el-button>
              <el-button size="small" :disabled="row.status !== 'PENDING'" @click="skip(row)">跳过</el-button>
              <el-button size="small" type="danger" @click="removeTask(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="护理记录" name="record">
        <div class="ky-tools" style="margin-bottom: 10px">
          <el-button type="primary" @click="openRecordCreate">登记记录</el-button>
          <span class="ky-muted">只增不改：纠错请新增一条更正记录，不要指望能改历史</span>
        </div>
        <el-table v-loading="recordLoading" :data="records" border stripe>
          <el-table-column prop="recordNo" label="记录号" width="180" />
          <el-table-column label="老人" width="110">
            <template #default="{ row }">{{ elderName(row.elderId) }}</template>
          </el-table-column>
          <el-table-column prop="shiftDate" label="班次日期" width="110" />
          <el-table-column prop="category" label="类别" width="100" />
          <el-table-column prop="content" label="内容" min-width="260" />
          <el-table-column label="来源" width="90">
            <template #default="{ row }">{{ sourceText[row.source] || row.source }}</template>
          </el-table-column>
          <el-table-column label="关联任务" width="95">
            <template #default="{ row }">{{ row.taskId ? `#${row.taskId}` : '独立登记' }}</template>
          </el-table-column>
          <el-table-column label="操作" width="110" fixed="right">
            <template #default="{ row }">
              <el-button size="small" @click="openAttach(row)">附件</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="planDialog" :title="planForm.id ? '编辑照护计划' : '新建照护计划'" width="620px">
      <el-form label-width="100px">
        <el-form-item label="护理等级">
          <el-select v-model="planForm.careLevel" style="width: 100%">
            <el-option v-for="l in careLevels" :key="l" :label="l" :value="l" />
          </el-select>
        </el-form-item>
        <el-form-item label="生效起">
          <el-date-picker v-model="planForm.effectiveFrom" type="date" value-format="YYYY-MM-DD" style="width: 100%" />
        </el-form-item>
        <el-form-item label="生效止">
          <el-date-picker
            v-model="planForm.effectiveTo"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="留空表示长期"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item v-if="planForm.id" label="状态">
          <el-select v-model="planForm.status" style="width: 100%">
            <el-option label="生效" value="ACTIVE" />
            <el-option label="被替代" value="SUPERSEDED" />
            <el-option label="已关闭" value="CLOSED" />
          </el-select>
        </el-form-item>
        <el-form-item label="服务项目">
          <div class="ky-item-rows">
            <div v-for="(it, i) in planForm.items" :key="i" class="ky-item-row">
              <el-input v-model="it.name" placeholder="项目名，如 助浴" style="width: 260px" />
              <el-input v-model="it.frequency" placeholder="频次，如 每日1次" style="width: 180px" />
              <el-button size="small" @click="removeItemRow(i)">删</el-button>
            </div>
            <el-button size="small" @click="addItemRow">加一项</el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="planDialog = false">取消</el-button>
        <el-button type="primary" :loading="planSaving" @click="submitPlan">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="taskDialog" title="新建照护任务" width="520px">
      <el-form label-width="100px">
        <el-form-item label="来源计划">
          <el-select v-model="taskForm.planId" clearable placeholder="可不选（临时任务）" style="width: 100%">
            <el-option v-for="o in planOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="时段">
          <el-select v-model="taskForm.timeSlot" style="width: 100%">
            <el-option v-for="s in slots" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="执行人">
          <el-select
            v-model="taskForm.executorId"
            clearable
            placeholder="留空=不指派（护理员可在手机上接单）"
            style="width: 100%"
          >
            <el-option-group v-for="g in execGroups" :key="g.key" :label="g.label">
              <el-option v-for="e in g.items" :key="e.id" :label="execLabel(e)" :value="e.id" />
            </el-option-group>
          </el-select>
        </el-form-item>
        <el-form-item label="任务内容">
          <el-input v-model="taskForm.content" type="textarea" :rows="3" maxlength="255" show-word-limit />
        </el-form-item>
        <el-form-item label="班次日期">{{ shiftDate }}</el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="taskDialog = false">取消</el-button>
        <el-button type="primary" :loading="taskSaving" @click="submitTask">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="doneDialog" title="完成任务" width="520px">
      <el-form label-width="100px">
        <el-form-item label="任务">{{ doneTarget?.content }}</el-form-item>
        <el-form-item label="记录类别">
          <el-select v-model="doneForm.category" style="width: 100%">
            <el-option v-for="c in categories" :key="c" :label="c" :value="c" />
          </el-select>
        </el-form-item>
        <el-form-item label="补充说明">
          <el-input v-model="doneForm.note" type="textarea" :rows="3" placeholder="留空则只记录任务原文" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="doneDialog = false">取消</el-button>
        <el-button type="primary" :loading="doneSaving" @click="submitDone">确认完成</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="recordDialog" title="登记护理记录" width="520px">
      <el-form label-width="100px">
        <el-form-item label="类别">
          <el-select v-model="recordForm.category" style="width: 100%">
            <el-option v-for="c in categories" :key="c" :label="c" :value="c" />
          </el-select>
        </el-form-item>
        <el-form-item label="来源">
          <el-select v-model="recordForm.source" style="width: 100%">
            <el-option label="网页" value="WEB" />
            <el-option label="APP" value="APP" />
            <el-option label="导入" value="IMPORT" />
          </el-select>
        </el-form-item>
        <el-form-item label="内容">
          <el-input v-model="recordForm.content" type="textarea" :rows="4" />
        </el-form-item>
        <el-form-item label="班次日期">{{ shiftDate }}</el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="recordDialog = false">取消</el-button>
        <el-button type="primary" :loading="recordSaving" @click="submitRecord">登记</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="attachDrawer" size="50%" :title="attachTarget ? `附件 · ${attachTarget.recordNo}` : '附件'">
      <el-form label-width="90px">
        <el-form-item label="文件名"><el-input v-model="attachForm.fileName" placeholder="如 体温单.jpg" /></el-form-item>
        <el-form-item label="存储路径">
          <el-input v-model="attachForm.filePath" placeholder="对象存储路径，如 /oss/2026/12/x.jpg" />
        </el-form-item>
        <el-form-item label="类型"><el-input v-model="attachForm.mime" placeholder="image/jpeg，可留空" /></el-form-item>
        <el-form-item>
          <el-button type="primary" @click="submitAttachment">登记</el-button>
        </el-form-item>
      </el-form>
      <el-table v-loading="attachLoading" :data="attachRows" border>
        <el-table-column prop="fileName" label="文件名" min-width="160" />
        <el-table-column prop="filePath" label="路径" min-width="200" />
        <el-table-column prop="mime" label="类型" width="120" />
        <el-table-column label="操作" width="90">
          <template #default="{ row }">
            <el-button size="small" type="danger" @click="removeAttachment(row)">解除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <p class="ky-muted" style="margin-top: 10px">
        PoC 只登记元数据，文件本体等对象存储接入后再补上传通道。
      </p>
    </el-drawer>
  </div>
</template>

<style scoped>

/* v5.56：清单多于本页的报数条——常态信息，用中性浅蓝，不跟「派不动」那条提醒抢注意力 */
.c-overflow {
  margin: 8px 0;
  padding: 8px 12px;
  background: #f2f6ff;
  border-left: 4px solid var(--ky-brand);
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.7;
  color: #2b4a80;
}

.c-bulk {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  row-gap: 8px;
  margin: 8px 0;
  padding: 8px 12px;
  border: 1px solid var(--el-color-primary-light-7);
  border-radius: 6px;
  background: var(--el-color-primary-light-9);
}

.c-bulk-text {
  flex: 1 1 200px;
  min-width: 0;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.c-bulk-select {
  flex: 0 1 240px;
  width: 240px;
  min-width: 150px;
}

.c-bulk-warn {
  flex: 1 1 100%;
  font-size: 13px;
  line-height: 1.5;
  color: var(--el-color-danger);
}

.c-bulk-hint {
  flex: 1 1 100%;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.c-assignee {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 8px 0;
  padding: 6px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}

.c-assignee-text {
  flex: 1;
  font-size: 13px;
  line-height: 1.5;
  word-break: break-word;
  color: var(--el-text-color-regular);
}

.c-handover {
  border: 1px solid var(--ky-line, #e4e7ed);
  border-radius: 6px;
  padding: 10px 12px;
  margin-bottom: 10px;
  background: #fbfcfe;
}
.c-handover-head {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.c-handover-title {
  font-weight: 600;
  font-size: 13px;
}
.c-handover-note {
  font-size: 12px;
  color: #909399;
}
.c-handover-body {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-height: 24px;
}
.c-handover-row {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  padding: 2px 6px;
  border-radius: 4px;
}
.c-handover-row.clickable {
  cursor: pointer;
}
.c-handover-row.clickable:hover {
  background: #f2f6ff;
}
.c-handover-row.on {
  background: #eaf1fe;
  outline: 1px solid var(--ky-brand);
}
.c-handover-name {
  min-width: 180px;
  font-weight: 500;
}
.c-handover-nums {
  color: #303133;
}
.c-handover-foot {
  font-size: 12px;
  color: #e6a23c;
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
  align-items: center;
}
.ky-item-rows {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}
.ky-item-row {
  display: flex;
  gap: 8px;
  align-items: center;
}
.c-memo {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: 6px 0 2px;
  padding: 6px 10px;
  font-size: 13px;
  color: #1d4ed8;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 6px;
}

.c-memo-btn {
  padding: 2px 8px;
  font-size: 13px;
  color: #1d4ed8;
  background: #fff;
  border: 1px solid #93c5fd;
  border-radius: 4px;
  cursor: pointer;
}

</style>
