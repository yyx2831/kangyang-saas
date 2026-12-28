<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../../stores/auth'
import { ApiError } from '../../api/http'
import {
  claimCareTask,
  doneCareTask,
  getCareHandover,
  listCareTaskOrgs,
  listCareTaskTeams,
  listCareTasks,
  listElders,
  listOverdueByOrg,
  skipCareTask,
} from '../../api'
import type { CareTask, CareTaskHandover, CareTaskHandoverRow, Elder } from '../../api/types'
import { HANDOVER_GROUP_M_KEY, readHandoverGroup, saveHandoverGroup } from '../../utils/handoverGroupPref'
import { TEAM_FILTER_M_KEY, resolveTeamFilter, saveTeamFilter } from '../../utils/teamFilterPref'
import { ORG_FILTER_M_KEY, resolveOrgFilter, saveOrgFilter } from '../../utils/orgFilterPref'
import OrgOverdueStrip from '../dashboard/OrgOverdueStrip.vue'

const auth = useAuthStore()
const router = useRouter()

type DateMode = 'today' | 'tomorrow' | 'all' | 'overdue'

const loading = ref(false)
const tasks = ref<CareTask[]>([])
const elderNames = ref<Record<number, string>>({})
const dateMode = ref<DateMode>('today')
/** v5.20：逾期清单排序。oldest=最久优先（原班次日期升序，默认，v5.16 起的隐式口径）；newest=最近优先 */
const overdueSort = ref<'oldest' | 'newest'>('oldest')
/** v5.21：逾期截止日（本地今天作默认），只影响清单集合，摘要格仍按「早于今天」 */
const todayStr = (() => {
  const d = new Date()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
})()
const beforeDate = ref<string>(todayStr)
function pickBeforeDate(v: string | null) {
  beforeDate.value = v || todayStr
  load()
}
/** 模板用的薄封装：模板表达式里不写 TS 类型注解 */
function onBeforeDatePick(v: string | null) {
  pickBeforeDate(v)
}
/** 晚于今天的日期在控件层面就点不动（服务端还有一道 400） */
function blockFuture(d: Date) {
  return d.getTime() > Date.now()
}
/** 本地今天（用于提示块里的「最晚到今天 MM-DD」） */
function todayShort() {
  return todayStr.slice(5)
}
const statusFilter = ref<'' | 'PENDING' | 'DONE'>('')
/** 摘要条里的「逾期未做」：与本页「逾期」模式同一口径（overdue=true 的 total） */
const overdueCount = ref(0)
/** v5.26：其中「我名下」那一份（overdue=true&mine=true 的 total，服务端算，不受 200 条窗口影响） */
const myOverdueTotal = ref(0)
/** v5.26：逾期模式的范围开关（false=全部含抢单池，默认；true=只看我名下） */
const onlyMine = ref(false)
/** v5.34：班组筛选（空/未选 = 全部班组）。只收窄清单，摘要格与交班小结仍是全天口径 */
const teamFilter = ref<string | undefined>(undefined)
/** v5.34：班组目录（`GET /care-tasks/teams`，只给名字；拿不到就空着，不影响清单） */
const teamOptions = ref<string[]>([])
/** v5.39：院区筛选（undefined = 全部院区；`0` = 公共池，与 PC 同一口径）。只收窄清单 */
const orgId = ref<number | undefined>(undefined)
/** v5.43 派单维度筛选：空=不筛；none=还没派人、teamless=派了人但没编班组（与 `mine` / 班组互斥） */
const assigneeFilter = ref<'' | 'none' | 'teamless'>('')
/**
 * v5.55：非逾期模式的清单最多 100 条，`total` 是这一桶的总数。
 * 桶里多于本页时要在页面上说清「只看到这一页」——否则护理员做完这一页就以为活干完了。
 */
const bucketTotal = ref(0)

/** v5.39：院区目录（`GET /care-tasks/orgs`，带公共池 id=0；拿不到就空着） */
const orgOptions = ref<{ id: number; name: string; campus: boolean }[]>([])
/** v5.41：各院区逾期分布（只在逾期模式拉；口径与逾期清单同源，含 beforeDate） */
const orgSummary = ref<{ id: number; name: string; count: number }[]>([])
const orgSummaryDenied = ref<'' | '403' | 'fail'>('')
const orgSummaryLoading = ref(false)
/** v5.42：概览区的「各院区逾期」——不切逾期模式也想看见压力压在哪；口径固定「早于今天」 */
const homeSummary = ref<{ id: number; name: string; count: number }[]>([])
const homeDenied = ref<'' | '403' | 'fail'>('')
const homeLoading = ref(false)
/** v5.27：今日交班小结（只看我名下）；v5.28 多一个维度：按班次 / 按院区 */
const handover = ref<CareTaskHandover | null>(null)// v5.30：记住上次看的是哪个维度（移动端自己的 key，不和 PC 共用）
const handoverGroup = ref<'slot' | 'org' | 'team'>(readHandoverGroup(HANDOVER_GROUP_M_KEY))
const handoverLoading = ref(false)
/** 顶部蓝条提醒：进页面弹一次，点 × 后本次会话不再出现（切到逾期模式也会自动消失） */
const bannerDismissed = ref(false)

function fmt(d: Date) {
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${y}-${m}-${day}`
}

function shiftDate(): string | undefined {
  if (dateMode.value === 'all' || dateMode.value === 'overdue') return undefined
  const d = new Date()
  if (dateMode.value === 'tomorrow') d.setDate(d.getDate() + 1)
  return fmt(d)
}

const pendingCount = computed(() => tasks.value.filter((t) => t.status === 'PENDING').length)
const doneCount = computed(() => tasks.value.filter((t) => t.status === 'DONE').length)

/** 逾期清单里按「归属」拆数：我名下的 / 没人认领的 / 他人名下的（管理员视角才有） */
const overdueMine = computed(() => tasks.value.filter((t) => isMine(t)).length)
const overduePool = computed(() => tasks.value.filter((t) => t.executorId == null).length)
const overdueOthers = computed(() =>
  Math.max(0, tasks.value.length - overdueMine.value - overduePool.value),
)

const dateModeText = computed(() => {
  if (dateMode.value === 'all') return '全部日期'
  if (dateMode.value === 'overdue') return '逾期未做'
  return dateMode.value === 'today' ? '今日班次' : '明日班次'
})

/** 逾期模式那段提示（v5.26 拆成 computed：两种范围两种说法，避免模板里套太多分支） */
const overdueHint = computed(() => {
  // v5.56：这里以前只报「本页 N 条」，可摘要格报的是全量 total——同一屏两个数字各说一套。
  // 现在把层级写明：本页几条、全部共几条，归属拆分明确是「本页之内」的。
  const head = onlyMine.value
    ? `只看我名下：本页 ${tasks.value.length} 条逾期，我名下全部共 ${myOverdueTotal.value} 条（抢单池与同事的活都不在列）`
    : `逾期未做：本页 ${tasks.value.length} 条（全部共 ${overdueCount.value} 条），本页里我名下 ${overdueMine.value} 条、没人认领 ${overduePool.value} 条${overdueOthers.value > 0 ? `、他人名下 ${overdueOthers.value} 条` : ''}`
  return (
    head +
    `。口径：班次日期早于 ${beforeDate.value}（可改，最晚到今天 ${todayShort()}）、状态仍是「待执行」；这里不能再按日期 / 状态筛。` +
    `摘要格与工作台仍按「早于今天」统计。排序：${overdueSort.value === 'newest' ? '最近优先（原班次日期降序）' : '最久优先（原班次日期升序）'}。`
  )
})

/**
 * v5.55/v5.56：这一桶多于本页时把「只看到一页」说出来（PC 表头同一条口径，文案按手机窄屏缩短）。
 * 逾期模式单页 200 条、其它模式 100 条；相等 / 为 0 就不出现（那就是全部）。
 */
const pageHint = computed(() => {
  if (bucketTotal.value <= tasks.value.length) return ''
  if (dateMode.value === 'overdue') {
    const sortText = overdueSort.value === 'newest' ? '最近优先' : '最久优先'
    // v5.57：这张清单没有页码，刷新还是前 200 条——能「顶上来」靠的是补完即退出逾期口径
    return (
      `逾期清单共 ${bucketTotal.value} 条，本页只显示 ${tasks.value.length} 条（单页最多 200 条）；` +
      `排序是「${sortText}」，补完一条就少一条，刷新后后面的会顶上来。`
    )
  }
  const statusTail = statusFilter.value
    ? `，状态「${statusFilter.value === 'PENDING' ? '待执行' : '已完成'}」` +
      (dateMode.value === 'all' ? '、日期「全部」' : '')
    : ''
  return (
    `本页 ${tasks.value.length} 条，这一桶共 ${bucketTotal.value} 条（${dateModeText.value}${statusTail}）：` +
    '单页最多 100 条，先做完这一页，刷新一下再看下一批。上面两个小数字（待执行 / 已完成）只数这一页。'
  )
})

/** 空态文案（v5.26：只看我名下时要把「抢单池还在」说清楚，否则会以为活都没了） */const emptyText = computed(() => {
  const teamTail = teamFilter.value
    ? `（已按班组「${teamFilter.value}」筛；把「班组」下拉清空可看全部班组）`
    : ''
  const assigneeTail = assigneeFilter.value
    ? `（只看${assigneeFilter.value === 'none' ? '「未派单」' : '「执行人未编班组」'}；点筛选区那条「清回」可看全部）`
    : ''
  const orgTail = orgId.value !== undefined && orgId.value !== null
    ? `（已按院区「${orgLabel.value}」筛；把「院区」下拉清空可看全部院区）`
    : ''
  if (dateMode.value === 'overdue') {
    if (onlyMine.value) {
      const others = Math.max(0, overdueCount.value - myOverdueTotal.value)
      return `你名下没有班次日期早于 ${beforeDate.value} 的待执行任务；另有 ${others} 条逾期不在你名下（含待认领的抢单池），可切回「全部」看。` + teamTail + orgTail + assigneeTail
    }
    return `本范围内没有班次日期早于 ${beforeDate.value} 的待执行任务（摘要格仍按「早于今天」）。` + teamTail + orgTail + assigneeTail
  }
  return '这个班次你名下没有任务。若院区还没派单，可让管理员在「照护执行」里派给你。' + teamTail + orgTail + assigneeTail
})

/** v5.39：院区名（拿目录里的名字；核不上就回 `院区 #id`，与 PC 同一回退） */
const orgLabel = computed(() => {
  const hit = orgOptions.value.find((o) => o.id === orgId.value)
  return hit ? hit.name : `院区 #${orgId.value}`
})

const statusText: Record<string, string> = {
  PENDING: '待执行',
  DONE: '已完成',
  SKIPPED: '已跳过',
}

function nameOf(elderId: number) {
  return elderNames.value[elderId] || `长者 #${elderId}`
}

function isMine(t: CareTask) {
  return t.executorId != null && t.executorId === auth.userId
}

function isClaimable(t: CareTask) {
  return t.status === 'PENDING' && t.executorId == null
}

async function load() {
  loading.value = true
  try {
    // 逾期口径：只发 overdue=true，班次日期与状态都不带（后端互斥，带了直接 400）
    const res =
      dateMode.value === 'overdue'
        ? await listCareTasks({
            page: 1,
            size: 200,
            overdue: true,
            overdueSort: overdueSort.value,
            beforeDate: beforeDate.value,
            mine: onlyMine.value ? true : undefined,
            orgId: orgId.value,
            teamName: teamFilter.value || undefined,
            assignee: assigneeFilter.value || undefined,
          })
        : await listCareTasks({
            page: 1,
            size: 100,
            shiftDate: shiftDate(),
            status: statusFilter.value || undefined,
            orgId: orgId.value,
            teamName: teamFilter.value || undefined,
            assignee: assigneeFilter.value || undefined,
          })
    tasks.value = res.records
    // v5.55/v5.56：两种模式都记这一桶的总条数（逾期那份带当前筛选，报数要用它）
    bucketTotal.value = res.total
    // v5.41：分布条只在逾期模式有意义；切回别的模式就收起来，别留一条过期数字
    if (dateMode.value === 'overdue') {
      await loadOrgSummary()
    } else {
      orgSummary.value = []
    }
  } catch (e) {
    const err = e as ApiError
    ElMessage.error(err.message || '任务加载失败')
  } finally {
    loading.value = false
  }
}

/** v5.41：拉「各院区逾期」。失败只影响这一条（清单照常），403 与普通失败分开说 */
async function loadOrgSummary() {
  orgSummaryLoading.value = true
  try {
    orgSummary.value = await listOverdueByOrg({ beforeDate: beforeDate.value })
    orgSummaryDenied.value = ''
  } catch (e) {
    orgSummary.value = []
    orgSummaryDenied.value = (e as ApiError).code === 403 ? '403' : 'fail'
  } finally {
    orgSummaryLoading.value = false
  }
}

/** v5.42：概览区那条分布（不带 beforeDate = 服务端默认「早于今天」，与摘要格同一口径） */
async function loadHomeSummary() {
  homeLoading.value = true
  try {
    homeSummary.value = await listOverdueByOrg({})
    homeDenied.value = ''
  } catch (e) {
    homeSummary.value = []
    homeDenied.value = (e as ApiError).code === 403 ? '403' : 'fail'
  } finally {
    homeLoading.value = false
  }
}

/** v5.42：点概览区的院区标签 = 切到「逾期」模式 + 把院区筛到它（与 PC 首页同一语义）。
 *  这里不做「同值再点清回」——概览区的标签只会把你带到逾期清单，清回交给逾期模式里那条。 */
function goOverdueByOrg(id: number) {
  orgId.value = id
  orgFromMemo.value = false
  saveOrgFilter(ORG_FILTER_M_KEY, orgId.value)
  pickDate('overdue')
}

/** v5.41：点某个院区标签 = 把「院区」筛到它（再点同一个就清回全部院区），与交班行同一手势 */
function pickOverdueOrg(id: number) {
  orgId.value = orgId.value === id ? undefined : id
  orgFromMemo.value = false
  saveOrgFilter(ORG_FILTER_M_KEY, orgId.value)
  load()
}

/** 摘要条数字：与「逾期」模式同一份 where，切换日期模式也要跟着变 */
async function loadOverdueCount() {
  try {
    const res = await listCareTasks({ page: 1, size: 1, overdue: true })
    overdueCount.value = res.total
  } catch {
    // 数字拿不到不影响主流程：卡片区照常可用
  }
  try {
    // v5.26：同一份口径再收一层「我名下」，让护理员一眼知道这些逾期里有多少是自己的
    const res = await listCareTasks({ page: 1, size: 1, overdue: true, mine: true })
    myOverdueTotal.value = res.total
  } catch {
    // 「我名下」拿不到就退回不显示小字，主数字照旧
  }
}

/** v5.27：今日交班小结。拿不到（403 或网络）就整块不显示，不影响任务清单 */
async function loadHandover() {
  handoverLoading.value = true
  try {
    handover.value = await getCareHandover({
      shiftDate: todayStr,
      mine: true,
      groupBy: handoverGroup.value,
    })
  } catch {
    handover.value = null
  } finally {
    handoverLoading.value = false
  }
}

/** v5.28：切换摊开维度（按班次 / 按院区），切完立刻重拉，不换日期也不丢当前的筛选 */
function pickHandoverGroup(g: 'slot' | 'org' | 'team') {
  if (handoverGroup.value === g) return
  handoverGroup.value = g
  // 记下来：下次进护理工作台还是这个维度
  saveHandoverGroup(HANDOVER_GROUP_M_KEY, g)
  loadHandover()
}

/** 各维度各行合计都为 0 时页面上写一句「今天还没有任务」，不要一屏 0 让人以为坏了（文案随维度换） */
const handoverEmpty = computed(
  () => !handover.value || handover.value.rows.every((r) => r.total === 0),
)

/** 老人姓名一次取回建 map：任务接口只回 elderId，移动端要显示姓名与护理等级 */
async function loadElders() {
  try {
    const res = await listElders({ page: 1, size: 200 })
    const map: Record<number, string> = {}
    for (const e of res.records as Elder[]) {
      map[e.id] = e.name
    }
    elderNames.value = map
  } catch {
    // 拿不到姓名不影响主流程，卡片回落到「长者 #id」
  }
}

function pickSort(k: 'oldest' | 'newest') {
  if (overdueSort.value === k) return
  overdueSort.value = k
  load()
}

/** v5.26：逾期模式的范围开关；切模式时不清状态（回到逾期还是原来的选择），但只在逾期模式生效 */
function pickMine(v: boolean) {
  if (onlyMine.value === v) return
  onlyMine.value = v
  // v5.43：派单维度与「只看我名下」互斥（服务端同传 400）；切回我名下就把派单维度清掉
  if (v) assigneeFilter.value = ''
  load()
}

/** v5.34：班组目录。失败只清空、不弹错——下拉空着清单照样能用 */
async function loadTeamOptions() {
  try {
    teamOptions.value = await listCareTaskTeams()
  } catch {
    teamOptions.value = []
  }
}

/** v5.39：院区目录。失败只清空、不弹错——下拉空着清单照样能用 */
async function loadOrgOptions() {
  try {
    orgOptions.value = await listCareTaskOrgs()
  } catch {
    orgOptions.value = []
  }
}

/** v5.37：这次筛的班组是不是「上次记住的」——记忆回填是静的，要说出来并可一键清回
 *  v5.39：院区也记了，两条共用同一个提示条（两条提示条会打架） */
const teamFromMemo = ref(false)
const orgFromMemo = ref(false)

/** 提示条文案：把「被你记住的」那几项说清楚；一个都没回填时为空串（不渲染） */
const memoText = computed(() => {
  const parts: string[] = []
  if (orgFromMemo.value && orgId.value !== undefined && orgId.value !== null) parts.push(`院区「${orgLabel.value}」`)
  if (teamFromMemo.value && teamFilter.value) parts.push(`班组「${teamFilter.value}」`)
  if (!parts.length) return ''
  return `已按上次的筛选回填：${parts.join('、')}（本机记住的，不是你这次选的）`
})

/** v5.39：切院区就重拉清单。清空（`undefined` / 未选）= 全部院区 */
function onOrgChange(v: number | undefined) {
  orgId.value = v === null || v === undefined ? undefined : Number(v)
  orgFromMemo.value = false
  saveOrgFilter(ORG_FILTER_M_KEY, orgId.value)
  load()
}

/** v5.34：切班组就重拉清单。清空（`''` / 未选）= 全部班组 */
function onTeamChange(v: string | undefined) {
  teamFilter.value = v ? String(v) : undefined
  // v5.43：派单维度与班组互斥（服务端同传会 400），切班组就先把派单维度清掉
  assigneeFilter.value = ''
  teamFromMemo.value = false
  saveTeamFilter(TEAM_FILTER_M_KEY, teamFilter.value)
  load()
}

/**
 * v5.43 点交接班「按班组」那两行兜底桶 = 按「派单维度」筛清单（同值再点清回）。
 * 与班组互斥：要筛「未派单 / 执行人未编班组」，就得先把「班组」下拉清掉。
 */
function pickAssignee(b: 'none' | 'teamless') {
  assigneeFilter.value = assigneeFilter.value === b ? '' : b
  if (assigneeFilter.value) {
    teamFilter.value = undefined
    teamFromMemo.value = false
    saveTeamFilter(TEAM_FILTER_M_KEY, undefined)
    // 派单维度与「只看我名下」互斥：要看「未派单」就得把范围切回「全部（含抢单池）」
    onlyMine.value = false
  }
  load()
}

/** v5.43 清回派单维度（筛选区那条「清回」用） */
function clearAssignee() {
  assigneeFilter.value = ''
  load()
}

/** v5.37：一键清回（v5.39 起把院区一起清掉，两个 key 都清、只重拉一次） */
function clearMemos() {
  teamFilter.value = undefined
  orgId.value = undefined
  assigneeFilter.value = ''
  teamFromMemo.value = false
  orgFromMemo.value = false
  saveTeamFilter(TEAM_FILTER_M_KEY, undefined)
  saveOrgFilter(ORG_FILTER_M_KEY, undefined)
  load()
}

/** v5.35：交班块里点真班组行即把「班组」下拉切到它，再点一次清回全部班组。
 *  两行兜底桶（未派单 / 执行人未编班组）的 `team` 为空，天然不响应。
 *  v5.40：按院区那几行同样可点——服务端「按院区」是**以目录为底**建的（范围内组织 + 公共池 `id=0`
 *  固定排最后），每行都带 `orgId`，所以「公共池」那一行也能点、点它就筛 `orgId=0`；
 *  与班组同一手势：同值再点一下 = 清回全部院区。 */
function pickHandoverRow(r: CareTaskHandoverRow) {
  if (handoverGroup.value === 'team') {
    // v5.43：两行兜底桶（team=null）改走派单维度筛选，不再点了没反应
    if (!r.team) {
      if (r.bucket) pickAssignee(r.bucket)
      return
    }
    assigneeFilter.value = ''
    teamFilter.value = teamFilter.value === r.team ? undefined : r.team
    teamFromMemo.value = false
    saveTeamFilter(TEAM_FILTER_M_KEY, teamFilter.value)
    load()
    return
  }
  if (handoverGroup.value === 'org') {
    if (r.orgId === undefined || r.orgId === null) return
    orgId.value = orgId.value === r.orgId ? undefined : r.orgId
    orgFromMemo.value = false
    saveOrgFilter(ORG_FILTER_M_KEY, orgId.value)
    load()
  }
}

function pickDate(k: DateMode) {
  dateMode.value = k
  if (k === 'overdue') {
    // 逾期口径固定 PENDING + 早于今天，状态筛选在这里没有意义，顺手清掉
    statusFilter.value = ''
  } else {
    // v5.42：从逾期模式回来时概览那条要重拉——刚补做完的活不能还挂在分布上
    loadHomeSummary()
  }
  load()
}

async function refresh() {
  await load()
  await loadOverdueCount()
  await loadHomeSummary()
  await loadHandover()
}

async function claim(t: CareTask) {
  try {
    const r = await claimCareTask(t.id)
    ElMessage.success('已接单：' + nameOf(r.elderId))
    await refresh()
  } catch (e) {
    ElMessage.error((e as ApiError).message || '接单失败')
  }
}

async function done(t: CareTask) {
  try {
    const r = await doneCareTask(t.id, { source: 'APP' })
    ElMessage.success(`已完成，护理记录 #${r.recordId ?? '-'}`)
    await refresh()
  } catch (e) {
    ElMessage.error((e as ApiError).message || '完成失败')
  }
}

async function skip(t: CareTask) {
  try {
    await skipCareTask(t.id)
    ElMessage.success('已标记为跳过')
    await refresh()
  } catch (e) {
    ElMessage.error((e as ApiError).message || '跳过失败')
  }
}

function openDetail(t: CareTask) {
  router.push({ name: 'm-task-detail', params: { id: t.id } })
}

onMounted(async () => {
  // v5.36：目录先到，再决定「上次筛的班组」能不能回填——顺序反了，第一批清单会带着
  // 一个已改名/已解散的班组名发出去，服务端直接 400，看起来像页面坏了。
  // v5.39：院区同理（失效 id 直接 403），两个目录都拿到再回填。
  await loadTeamOptions()
  await loadOrgOptions()
  teamFilter.value = resolveTeamFilter(TEAM_FILTER_M_KEY, teamOptions.value)
  teamFromMemo.value = !!teamFilter.value
  orgId.value = resolveOrgFilter(ORG_FILTER_M_KEY, orgOptions.value.map((o) => o.id))
  orgFromMemo.value = !!orgId.value
  loadElders()
  loadOverdueCount()
  // v5.42：概览区那条分布，与清单并行拉（它只是提示，不参与主流程）
  loadHomeSummary()
  loadHandover()
  load()
})
</script>

<template>
  <div class="m-tasks">
    <section class="m-summary">
      <div class="m-sum-item">
        <div class="m-sum-num">{{ pendingCount }}</div>
        <div class="m-sum-label">待执行</div>
      </div>
      <div class="m-sum-item">
        <div class="m-sum-num">{{ doneCount }}</div>
        <div class="m-sum-label">已完成</div>
      </div>
      <button
        type="button"
        class="m-sum-item m-sum-btn"
        :class="{ on: dateMode === 'overdue' }"
        @click="pickDate('overdue')"
      >
        <div class="m-sum-num m-late-num">{{ overdueCount }}</div>
        <div class="m-sum-label">逾期未做</div>
        <div v-if="onlyMine || myOverdueTotal > 0" class="m-sum-sub">
          我名下 {{ myOverdueTotal }}
        </div>
      </button>
      <div v-if="dateMode !== 'overdue'" class="m-sum-tip">{{ dateModeText }}</div>
    </section>

    <div
      v-if="overdueCount > 0 && dateMode !== 'overdue' && !bannerDismissed"
      class="m-banner"
    >
      <span class="m-banner-text">你有 <b>{{ overdueCount }}</b> 条逾期未做（班次日期早于今天）。</span>
      <button type="button" class="m-banner-go" @click="pickDate('overdue')">去补做</button>
      <button type="button" class="m-banner-x" aria-label="关闭提醒" @click="bannerDismissed = true">×</button>
    </div>

    <org-overdue-strip
      v-if="overdueCount > 0 && dateMode !== 'overdue'"
      :rows="homeSummary"
      :denied="homeDenied"
      :loading="homeLoading"
      mode="home"
      @open="goOverdueByOrg"
    />

    <section v-if="handover" class="m-handover">
      <div class="m-handover-head">
        <div class="m-handover-title">今日交班小结（{{ handover.date }}）</div>
        <div class="m-handover-seg">
          <button
            type="button"
            class="m-handover-seg-btn"
            :class="{ on: handoverGroup === 'slot' }"
            @click="pickHandoverGroup('slot')"
          >
            按班次
          </button>
          <button
            type="button"
            class="m-handover-seg-btn"
            :class="{ on: handoverGroup === 'org' }"
            @click="pickHandoverGroup('org')"
          >
            按院区
          </button>
          <button
            type="button"
            class="m-handover-seg-btn"
            :class="{ on: handoverGroup === 'team' }"
            @click="pickHandoverGroup('team')"
          >
            按班组
          </button>
        </div>
      </div>
      <div class="m-handover-note">
        {{ handoverGroup === 'org' ? '按院区统计当天任务，只看我名下。点院区行即把下面的「院区」筛到它（「公共池」那行也能点，就是筛公共池），再点一次清回全部院区。' : handoverGroup === 'team' ? '按执行人所属班组统计，只看我名下（「未派单」「执行人未编班组」两行在只看我名下时恒为 0）。点班组行即把下面的「班组」筛到它，再点一次清回全部班组；「未派单」「执行人未编班组」不是班组，点它们按「未派单 / 未编班组」筛清单，再点一次清回。' : '按班次时段统计当天任务，只看我名下；末尾那个数是「今天之前仍欠的」。' }}
        上面摘要格的「待执行 / 已完成」只数当前这一页（最多 100 条）里有的，这里是整天的数，两者不一样是正常的。
      </div>
      <div v-if="handoverEmpty" class="m-handover-empty">
        {{ handoverGroup === 'org' ? '今天各院区还没有任务（下派后会出现在这里）。' : handoverGroup === 'team' ? '今天各班组还没有任务（下派后会出现在这里）。' : '今天各班次还没有任务（下派后会出现在这里）。' }}
      </div>
      <div
        v-for="r in handover.rows"
        v-else
        :key="String(r.slot ?? r.orgId ?? r.teamLabel)"
        class="m-handover-row"
        :class="{
          'm-handover-row-click':
            (handoverGroup === 'team' && (!!r.team || !!r.bucket)) ||
            (handoverGroup === 'org' && r.orgId !== undefined && r.orgId !== null),
          on:
            (handoverGroup === 'team' &&
              ((!!r.team && teamFilter === r.team) || (!!r.bucket && assigneeFilter === r.bucket))) ||
            (handoverGroup === 'org' && r.orgId !== undefined && r.orgId !== null && orgId === r.orgId),
        }"
        :role="
          (handoverGroup === 'team' && !!r.team) ||
          (handoverGroup === 'org' && r.orgId !== undefined && r.orgId !== null)
            ? 'button'
            : undefined
        "
        :tabindex="
          (handoverGroup === 'team' && !!r.team) ||
          (handoverGroup === 'org' && r.orgId !== undefined && r.orgId !== null)
            ? 0
            : undefined
        "
        @click="pickHandoverRow(r)"
        @keyup.enter="pickHandoverRow(r)"
      >
        <span class="m-handover-slot">{{ r.teamLabel || r.slot || r.orgName || '未定' }}</span>
        <span class="m-handover-nums">
          共 {{ r.total }} · 已完成 {{ r.done }} · 待执行 {{ r.pending }}
          <template v-if="r.skipped">· 已跳过 {{ r.skipped }}</template>
        </span>
      </div>
      <div v-if="handoverLoading" class="m-handover-loading">切换中…</div>
      <div class="m-handover-foot">今天之前仍欠 {{ handover.overdue }} 条</div>
    </section>

    <div class="m-filter-row">
      <div class="m-seg">
        <button
          v-for="m in [
            { k: 'today', t: '今天' },
            { k: 'tomorrow', t: '明天' },
            { k: 'all', t: '全部' },
            { k: 'overdue', t: '逾期' },
          ]"
          :key="m.k"
          type="button"
          class="m-seg-btn"
          :class="{ on: dateMode === m.k }"
          @click="pickDate(m.k as DateMode)"
        >
          {{ m.t }}
        </button>
      </div>
      <div class="m-seg" :class="{ 'm-seg-off': dateMode === 'overdue' }">
        <button
          v-for="s in [
            { k: '', t: '全部' },
            { k: 'PENDING', t: '待执行' },
            { k: 'DONE', t: '已完成' },
          ]"
          :key="s.k"
          type="button"
          class="m-seg-btn"
          :class="{ on: statusFilter === s.k }"
          :disabled="dateMode === 'overdue'"
          @click="statusFilter = s.k as '' | 'PENDING' | 'DONE'; load()"
        >
          {{ s.t }}
        </button>
      </div>
    </div>

    <div class="m-team-cut">
      <span class="m-team-cut-label">院区</span>
      <el-select
        v-model="orgId"
        clearable
        size="small"
        placeholder="全部院区"
        style="width: 132px"
        @change="onOrgChange"
      >
        <el-option v-for="o in orgOptions" :key="o.id" :label="o.name" :value="o.id" />
      </el-select>
      <span class="m-team-cut-note">只收窄清单；摘要格与交班小结仍是全天口径</span>
    </div>

    <div class="m-team-cut">
      <span class="m-team-cut-label">班组</span>
      <el-select
        v-model="teamFilter"
        clearable
        size="small"
        placeholder="全部班组"
        style="width: 132px"
        @change="onTeamChange"
      >
        <el-option v-for="t in teamOptions" :key="t" :label="t" :value="t" />
      </el-select>
      <span class="m-team-cut-note">只看该班组的人干的活；摘要格与交班小结仍是全天口径</span>
    </div>

    <div v-if="assigneeFilter" class="m-assignee-cut">
      <span class="m-assignee-text">只看：{{ assigneeFilter === 'none' ? '未派单（人还没派）' : '执行人未编班组' }}</span>
      <button type="button" class="m-assignee-btn" @click="clearAssignee">清回</button>
    </div>

    <div v-if="memoText" class="m-memo">
      <span class="m-memo-text">{{ memoText }}</span>
      <button type="button" class="m-memo-btn" @click="clearMemos">清回全部筛选</button>
    </div>

    <div v-if="dateMode === 'overdue'" class="m-seg m-sort-seg">
      <button class="m-seg-btn" :class="{ on: overdueSort === 'oldest' }" @click="pickSort('oldest')">
        最久优先
      </button>
      <button class="m-seg-btn" :class="{ on: overdueSort === 'newest' }" @click="pickSort('newest')">
        最近优先
      </button>
    </div>

    <div v-if="dateMode === 'overdue'" class="m-seg m-scope-seg">
      <button class="m-seg-btn" :class="{ on: !onlyMine }" @click="pickMine(false)">
        全部（含抢单池）
      </button>
      <button class="m-seg-btn" :class="{ on: onlyMine }" @click="pickMine(true)">
        只看我名下
      </button>
    </div>

    <div v-if="dateMode === 'overdue'" class="m-date-cut">
      <span class="m-date-cut-label">截止到</span>
      <el-date-picker
        :model-value="beforeDate"
        type="date"
        value-format="YYYY-MM-DD"
        size="small"
        :clearable="false"
        :disabled-date="blockFuture"
        @update:model-value="onBeforeDatePick"
      />
      <span class="m-date-cut-note">默认今天，只能往前改</span>
    </div>

    <org-overdue-strip
      v-if="dateMode === 'overdue'"
      :rows="orgSummary"
      :denied="orgSummaryDenied"
      :loading="orgSummaryLoading"
      :selected="orgId ?? null"
      mode="page"
      :page-label="'各院区逾期（截止 ' + beforeDate + '，点院区即筛，再点一次清回全部）：'"
      @open="pickOverdueOrg"
    />

    <div v-if="dateMode === 'overdue'" class="m-hint">{{ overdueHint }}</div>
    <div v-if="pageHint" class="m-page-hint">{{ pageHint }}</div>

    <div v-if="loading" class="m-empty">加载中…</div>
    <div v-else-if="tasks.length === 0" class="m-empty">{{ emptyText }}</div>

    <article
      v-for="t in tasks"
      :key="t.id"
      class="m-card"
      :class="'st-' + t.status.toLowerCase()"
      role="button"
      tabindex="0"
      @click="openDetail(t)"
      @keyup.enter="openDetail(t)"
    >
      <div class="m-card-top">
        <div class="m-card-elder">
          <span class="m-badge">{{ t.timeSlot || '未定' }}</span>
          <span class="m-card-name">{{ nameOf(t.elderId) }}</span>
        </div>
        <span class="m-chip" :class="'chip-' + t.status.toLowerCase()">{{ statusText[t.status] || t.status }}</span>
      </div>

      <div class="m-card-content">{{ t.content }}</div>

      <div class="m-card-meta">
        <span :class="{ 'm-late': dateMode === 'overdue' }">{{
          dateMode === 'overdue'
            ? (t.overdueDays ? `逾期 ${t.overdueDays} 天 · ${t.shiftDate}` : '逾期 · ' + t.shiftDate)
            : t.shiftDate
        }}</span>
        <span>{{ t.orgName || '租户公共池' }}</span>
        <span v-if="t.recordId">记录 #{{ t.recordId }}</span>
        <span v-else-if="t.executorId == null">未指派</span>
        <span v-else-if="isMine(t)">我的任务</span>
      </div>

      <div class="m-card-actions" @click.stop>
        <button v-if="isClaimable(t)" type="button" class="m-btn primary" @click="claim(t)">接单</button>
        <template v-else-if="isMine(t) && t.status === 'PENDING'">
          <button type="button" class="m-btn primary" @click="done(t)">直接完成</button>
          <button type="button" class="m-btn ghost" @click="skip(t)">跳过</button>
        </template>
        <span v-else-if="t.status === 'DONE'" class="m-muted">已生成护理记录</span>
        <span v-else-if="t.executorId != null && !isMine(t)" class="m-muted">在他人名下</span>
      </div>
    </article>
  </div>
</template>

<style scoped>
.m-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
  background: #fff;
  border-radius: 12px;
  padding: 14px 16px;
  box-shadow: 0 1px 2px rgba(31, 39, 51, 0.05);
}

.m-sum-item {
  min-width: 64px;
}

.m-sum-btn {
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  padding: 4px 8px;
  text-align: left;
  cursor: pointer;
  font: inherit;
  color: inherit;
}

.m-sum-btn.on {
  border-color: var(--ky-brand);
  background: #eef3ff;
}

.m-sum-num {
  font-size: 24px;
  font-weight: 700;
  line-height: 1.2;
}

.m-sum-num.m-late-num {
  color: #d9480f;
}

.m-sum-label {
  font-size: 13px;
  color: var(--ky-muted);
}

.m-sum-sub {
  margin-top: 2px;
  font-size: 12px;
  color: #d9480f;
}

.m-sum-tip {
  margin-left: auto;
  font-size: 13px;
  color: var(--ky-muted);
}

.m-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 10px 0 0;
  padding: 10px 12px;
  background: #eef3ff;
  border-left: 4px solid var(--ky-brand);
  border-radius: 10px;
  font-size: 14px;
  line-height: 1.6;
  color: var(--ky-ink);
}

.m-banner-text {
  flex: 1;
  min-width: 0;
  word-break: break-word;
}

.m-banner-text b {
  color: #d9480f;
}

.m-banner-go {
  flex: none;
  min-height: 36px;
  padding: 0 14px;
  border: none;
  border-radius: 8px;
  background: var(--ky-brand);
  color: #fff;
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
}

.m-banner-x {
  flex: none;
  width: 32px;
  min-height: 36px;
  border: none;
  background: transparent;
  color: var(--ky-muted);
  font-size: 20px;
  line-height: 1;
  cursor: pointer;
}

.m-handover {
  margin: 12px 0 0;
  padding: 12px 14px;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 1px 2px rgba(31, 39, 51, 0.05);
}

.m-handover-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.m-handover-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--ky-ink);
}

.m-handover-seg {
  display: flex;
  flex: 0 0 auto;
  gap: 6px;
}

.m-handover-seg-btn {
  padding: 4px 10px;
  font-size: 12px;
  color: var(--ky-muted);
  background: #f4f6f9;
  border: 1px solid transparent;
  border-radius: 999px;
  cursor: pointer;
}

.m-handover-seg-btn.on {
  color: #fff;
  background: var(--ky-brand);
  border-color: var(--ky-brand);
  font-weight: 600;
}

.m-handover-loading {
  margin-top: 8px;
  font-size: 12px;
  color: var(--ky-muted);
}

.m-handover-note {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--ky-muted);
}

.m-handover-empty {
  margin-top: 8px;
  font-size: 13px;
  color: var(--ky-muted);
}

.m-handover-row {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
  margin-top: 8px;
  font-size: 14px;
  line-height: 1.5;
}

.m-handover-row-click {
  padding: 10px 10px;
  margin: 4px -2px 0;
  border-radius: 10px;
  cursor: pointer;
}

.m-handover-row.on {
  background: #ecf5ff;
  box-shadow: inset 0 0 0 1px #bfd9ff;
}

.m-handover-slot {
  flex: 0 0 auto;
  min-width: 34px;
  font-weight: 600;
  color: var(--ky-brand);
}

.m-handover-nums {
  flex: 1 1 180px;
  word-break: break-word;
  color: var(--ky-ink);
}

.m-handover-foot {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed #e3e8ef;
  font-size: 13px;
  color: #d9480f;
}

.m-filter-row {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 12px 0;
}

.m-seg {
  display: flex;
  background: #fff;
  border-radius: 10px;
  padding: 4px;
  gap: 4px;
}

.m-seg-off {
  opacity: 0.55;
}

.m-seg-btn {
  flex: 1;
  min-height: 40px;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--ky-ink);
  font-size: 15px;
  cursor: pointer;
}

.m-seg-btn.on {
  background: var(--ky-brand);
  color: #fff;
  font-weight: 600;
}

.m-seg-btn:disabled {
  cursor: not-allowed;
}

.m-date-cut {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
}
.m-date-cut-label {
  font-size: 13px;
  color: #495057;
}
.m-date-cut-note {
  font-size: 12px;
  color: #868e96;
}
.m-team-cut {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}
.m-team-cut-label {
  font-size: 13px;
  color: #495057;
}
.m-team-cut-note {
  font-size: 12px;
  color: #868e96;
}
.m-assignee-cut {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
  padding: 6px 10px;
  border: 1px solid #dee2e6;
  border-radius: 6px;
  background: #f8f9fa;
}
.m-assignee-text {
  font-size: 13px;
  color: #495057;
}
.m-assignee-btn {
  margin-left: auto;
  padding: 2px 10px;
  font-size: 12px;
  color: #1971c2;
  background: #fff;
  border: 1px solid #a5d8ff;
  border-radius: 4px;
  cursor: pointer;
}
.m-sort-seg {
  margin-top: 10px;
}
.m-scope-seg {
  margin-top: 10px;
}

.m-hint {
  margin: 0 0 10px;
  padding: 10px 14px;
  background: #fff4e6;
  border-left: 4px solid #d9480f;
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.7;
  color: #8a3b0b;
}

/* v5.55：分页口径提示——不是告警，别再拿橙色，免得跟逾期那条抢注意力 */
.m-page-hint {
  margin: 0 0 10px;
  padding: 10px 14px;
  background: #f2f6ff;
  border-left: 4px solid var(--ky-brand);
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.7;
  color: #2b4a80;
}

.m-empty {
  margin: 16px 0;
  padding: 18px 16px;
  background: #fff;
  border-radius: 12px;
  color: var(--ky-muted);
  font-size: 14px;
  line-height: 1.7;
}

.m-card {
  background: #fff;
  border-radius: 12px;
  padding: 14px 16px 12px;
  margin-bottom: 10px;
  border-left: 4px solid var(--ky-brand);
  box-shadow: 0 1px 2px rgba(31, 39, 51, 0.05);
  cursor: pointer;
}

.m-card.st-done {
  border-left-color: #27a76a;
}

.m-card.st-skipped {
  border-left-color: #b6bfcc;
}

.m-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.m-card-elder {
  display: flex;
  align-items: center;
  gap: 8px;
}

.m-badge {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 6px;
  background: #eef3ff;
  color: var(--ky-brand);
}

.m-card-name {
  font-size: 17px;
  font-weight: 600;
}

.m-chip {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 999px;
  background: #eef3ff;
  color: var(--ky-brand);
}

.m-chip.chip-done {
  background: #e7f6ee;
  color: #1d8a56;
}

.m-chip.chip-skipped {
  background: #f0f2f5;
  color: #6b7785;
}

.m-card-content {
  margin: 10px 0 8px;
  font-size: 16px;
  line-height: 1.55;
  word-break: break-word;
}

.m-card-meta {
  display: flex;
  gap: 14px;
  font-size: 13px;
  color: var(--ky-muted);
}

.m-late {
  color: #d9480f;
  font-weight: 600;
}

.m-card-actions {
  display: flex;
  gap: 10px;
  margin-top: 12px;
}

.m-btn {
  min-height: 44px;
  padding: 0 18px;
  border-radius: 10px;
  font-size: 16px;
  border: 1px solid transparent;
  cursor: pointer;
}

.m-btn.primary {
  background: var(--ky-brand);
  color: #fff;
  flex: 1;
}

.m-btn.ghost {
  background: #fff;
  color: var(--ky-ink);
  border-color: #d8dfe8;
}

.m-muted {
  font-size: 13px;
  color: var(--ky-muted);
}
.m-memo {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin: 8px 2px 0;
  padding: 8px 10px;
  font-size: 13px;
  line-height: 1.5;
  color: #1d4ed8;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
}

.m-memo-text {
  flex: 1 1 180px;
  word-break: break-word;
}

.m-memo-btn {
  flex: 0 0 auto;
  padding: 4px 10px;
  font-size: 13px;
  color: #1d4ed8;
  background: #fff;
  border: 1px solid #93c5fd;
  border-radius: 6px;
  cursor: pointer;
}

</style>
