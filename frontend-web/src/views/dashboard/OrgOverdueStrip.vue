<script setup lang="ts">
/**
 * 各院区逾期分布（v5.25）：首页入口 + 任务页那一行，**两处共用这一个渲染件**。
 *
 * <p>首页要回答的本来就是「今天该关注什么」，而「今天欠的活压在哪几个院区」是这里最该第一眼看见的一条；
 * 任务页要的是「点一下就按这个院区筛」。两者的差别只在文案与点击语义，所以只留一个组件、两种模式：</p>
 * <ul>
 *   <li>`mode='home'`：只显示与跳转（点院区 → 任务页逾期模式 + `orgId`）；有逾期的院区标红、0 条标灰。</li>
 *   <li>`mode='page'`：任务页上那一行，点标签 = 按该院区筛，再点同一个 = 清回全部（选中态交给父组件）。</li>
 * </ul>
 *
 * <p>两条已经踩过的窄屏坑写在这里，别再犯：① 标签不许塞进 flex 工具栏（会被压成 0 宽、点不到）；
 * ② `el-tag` 必须 `disable-transitions`——`el-zoom-in-center` 的进场过渡在后台标签页停在 `enter-from`，
 * 宽度是 0、`elementFromPoint` 永远命中父级容器。</p>
 */
import { computed } from 'vue'
import type { CareTaskOrgOverdue } from '../../api/types'

const props = withDefaults(
  defineProps<{
    rows: CareTaskOrgOverdue[] | null
    /** 拉取失败的原因：403 = 当前账号没有照护权限，fail = 其他失败 */
    denied?: '' | '403' | 'fail'
    loading?: boolean
    /** home = 首页入口（点即跳转）；page = 任务页筛选行（点即筛、再点清回全部） */
    mode?: 'home' | 'page'
    /** page 模式的前缀文案（含截止日），home 模式可为空 */
    pageLabel?: string
    /** page 模式的当前选中院区（null = 全部） */
    selected?: number | null
    /** 上方「逾期未做」的同一个数字；传 null 就不对账（page 模式不需要） */
    total?: number | null
  }>(),
  {
    denied: '',
    loading: false,
    mode: 'home',
    pageLabel: '',
    selected: null,
    total: null,
  },
)

const emit = defineEmits<{ (e: 'open', id: number): void }>()

const sum = computed(() => (props.rows ?? []).reduce((acc, r) => acc + (r.count ?? 0), 0))

/** 选中态与告警态都由这里给，父组件不再各写一套 type/effect */
function tagType(r: CareTaskOrgOverdue) {
  if (props.mode === 'page') return props.selected === r.id ? 'primary' : 'info'
  return r.count > 0 ? 'danger' : 'info'
}

function tagEffect(r: CareTaskOrgOverdue) {
  if (props.mode === 'page') return props.selected === r.id ? 'dark' : 'plain'
  return r.count > 0 ? 'dark' : 'plain'
}
</script>

<template>
  <div v-if="loading" class="ky-od ky-muted ky-small">院区逾期分布加载中…</div>
  <div v-else-if="rows && rows.length" class="ky-od" :class="{ 'ky-od-page': mode === 'page' }">
    <div class="ky-od-label ky-small">
      <span v-if="mode === 'page'" class="ky-muted">{{ pageLabel }}</span>
      <span v-else class="ky-od-title">各院区逾期</span>
      <span v-if="mode === 'home'" class="ky-muted">（今天欠的活压在哪；点院区去看该院区的逾期清单）</span>
      <span class="ky-od-sum">合计 {{ sum }} 条</span>
    </div>
    <div class="ky-od-tags">
      <el-tag
        v-for="r in rows"
        :key="r.id"
        class="ky-od-tag"
        size="small"
        :type="tagType(r)"
        :effect="tagEffect(r)"
        disable-transitions
        @click="emit('open', r.id)"
      >
        {{ r.name }} {{ r.count }}
      </el-tag>
    </div>
    <div v-if="total != null && sum !== total" class="ky-small ky-od-warn">
      {{ sum }} 条与上方「逾期未做 {{ total }}」不一致——两处本该同一口径，先把这个问题查掉再看数。
    </div>
    <div v-if="mode === 'home'" class="ky-muted ky-small ky-od-note">
      显示 0 的院区不是「不在统计里」，是今天真没漏项；「公共池（未指定院区）」是没有挂院区的任务。
    </div>
  </div>
  <div v-else-if="denied === '403'" class="ky-muted ky-small ky-od">
    当前账号没有照护权限（`data.care.manage` / `data.care.execute`），看不到院区逾期分布。
  </div>
  <div v-else-if="denied === 'fail'" class="ky-muted ky-small ky-od">院区逾期分布拉取失败（不影响上方数字）。</div>
</template>

<style scoped>
.ky-od {
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-blank);
}

/* 任务页那一行是贴在表格上方的，不要卡片感，保持紧凑 */
.ky-od-page {
  margin: 0 0 8px;
  padding: 0;
  border: 0;
  background: transparent;
}

.ky-od-label {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px;
}

.ky-od-title {
  font-weight: 600;
}

.ky-od-sum {
  margin-left: auto;
  font-weight: 600;
}

/* 标签单独一行、逐个不被压缩（v5.24 教训：挤进 flex 工具栏会被压成 0 宽） */
.ky-od-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin: 8px 0 0;
}

.ky-od-page .ky-od-tags {
  margin: 6px 0 0;
}

.ky-od-tag {
  flex: 0 0 auto;
  cursor: pointer;
}

.ky-od-warn {
  margin-top: 8px;
  color: #f56c6c;
}

.ky-od-note {
  margin-top: 8px;
}
</style>
