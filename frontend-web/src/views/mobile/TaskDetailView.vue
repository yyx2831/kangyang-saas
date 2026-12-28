<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../../stores/auth'
import { ApiError } from '../../api/http'
import { claimCareTask, doneCareTask, getCareTask, getElder, skipCareTask } from '../../api'
import type { CareTask, Elder } from '../../api/types'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const id = Number(route.params.id)
const task = ref<CareTask | null>(null)
const elder = ref<Elder | null>(null)
const loading = ref(false)
const submitting = ref(false)
const note = ref('')
const category = ref('生活照料')

const categories = ['生活照料', '护理', '安全', '文娱']

/** 本地日期串（YYYY-MM-DD），用于判断「这条任务是不是逾期」——口径与后端 overdue 一致：早于今天 + 仍待执行 */
function todayStr() {
  const d = new Date()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

const isOverdue = computed(() => {
  const t = task.value
  if (!t || t.status !== 'PENDING') return false
  return t.shiftDate < todayStr()
})

/**
 * 逾期天数：优先用服务端 `overdueDays`（v5.19 起列表与详情同一口径），
 * 拿不到（老数据 / 非逾期查询）才回退成本地算（今天 - 原班次日期）。只用于文案，不做业务判定。
 */
const overdueDays = computed(() => {
  const t = task.value
  if (!t || !isOverdue.value) return 0
  if (t.overdueDays != null) return t.overdueDays
  const d1 = new Date(t.shiftDate + 'T00:00:00')
  const d2 = new Date(todayStr() + 'T00:00:00')
  return Math.max(0, Math.round((d2.getTime() - d1.getTime()) / 86400000))
})

const statusText: Record<string, string> = {
  PENDING: '待执行',
  DONE: '已完成',
  SKIPPED: '已跳过',
}

function jsonText(v: unknown): string {
  if (v == null) return ''
  if (typeof v === 'string') return v
  if (Array.isArray(v)) return v.map((x) => String(x)).join('、')
  if (typeof v === 'object') {
    return Object.entries(v as Record<string, unknown>)
      .map(([k, val]) => `${k}：${Array.isArray(val) ? val.join('、') : String(val)}`)
      .join('；')
  }
  return String(v)
}

function isMine() {
  return !!task.value && task.value.executorId != null && task.value.executorId === auth.userId
}

async function load() {
  loading.value = true
  try {
    const t = await getCareTask(id)
    task.value = t
    try {
      elder.value = await getElder(t.elderId)
    } catch {
      elder.value = null
    }
  } catch (e) {
    ElMessage.error((e as ApiError).message || '任务加载失败')
  } finally {
    loading.value = false
  }
}

async function claim() {
  try {
    task.value = await claimCareTask(id)
    ElMessage.success('已接单')
  } catch (e) {
    ElMessage.error((e as ApiError).message || '接单失败')
  }
}

async function submitDone() {
  if (!task.value) return
  submitting.value = true
  try {
    const r = await doneCareTask(id, {
      note: note.value.trim() || undefined,
      category: category.value,
      source: 'APP',
    })
    task.value = r
    ElMessage.success(`已完成，护理记录 #${r.recordId ?? '-'}`)
  } catch (e) {
    ElMessage.error((e as ApiError).message || '完成失败')
  } finally {
    submitting.value = false
  }
}

async function skip() {
  try {
    task.value = await skipCareTask(id)
    ElMessage.success('已标记为跳过')
  } catch (e) {
    ElMessage.error((e as ApiError).message || '跳过失败')
  }
}

onMounted(load)
</script>

<template>
  <div class="m-detail">
    <button class="m-back" type="button" @click="router.push({ name: 'm-tasks' })">‹ 返回我的任务</button>

    <div v-if="loading" class="m-block">加载中…</div>

    <template v-else-if="task">
      <section class="m-block">
        <div class="m-detail-head">
          <div>
            <div class="m-detail-name">{{ elder ? elder.name : `长者 #${task.elderId}` }}</div>
            <div class="m-detail-sub">
              <span :class="{ 'm-late': isOverdue }">{{ isOverdue ? '逾期 · 原班次 ' + task.shiftDate : task.shiftDate }}</span>
              <span>{{ task.timeSlot || '时段未定' }}</span>
              <span>{{ statusText[task.status] || task.status }}</span>
            </div>
          </div>
        </div>
        <div v-if="isOverdue" class="m-late-tip">
          这条任务原班次是 {{ task.shiftDate }}，已逾期 {{ overdueDays }} 天。完成或跳过都会留在原班次日期上，不会挪到今天。
        </div>
        <div v-if="elder" class="m-elder-facts">
          <span>护理等级：{{ elder.careLevel || '未评估' }}</span>
          <span v-if="elder.gender">性别：{{ elder.gender }}</span>
          <span v-if="elder.age">年龄：{{ elder.age }}</span>
          <span v-if="jsonText(elder.allergies)" class="m-alert">过敏：{{ jsonText(elder.allergies) }}</span>
          <span v-if="jsonText(elder.chronicDiseases)">慢病：{{ jsonText(elder.chronicDiseases) }}</span>
        </div>
      </section>

      <section class="m-block">
        <div class="m-label">任务内容</div>
        <div class="m-content">{{ task.content }}</div>
        <div class="m-row">
          <span>院区</span>
          <span>{{ task.orgName || '租户公共池' }}</span>
        </div>
        <div class="m-row">
          <span>执行人</span>
          <span>{{ task.executorId == null ? '未指派' : task.executorId === auth.userId ? '我' : `#${task.executorId}` }}</span>
        </div>
        <div v-if="task.recordId" class="m-row">
          <span>护理记录</span>
          <span>#{{ task.recordId }}</span>
        </div>
      </section>

      <section v-if="task.status === 'PENDING' && task.executorId == null" class="m-block">
        <div class="m-tip">这条任务还没指派。接单后它会出现在你的待执行里。</div>
        <button class="m-btn primary full" type="button" @click="claim">接单</button>
      </section>

      <section v-else-if="task.status === 'PENDING' && isMine()" class="m-block">
        <div class="m-label">执行登记</div>
        <div class="m-tip">完成后会立即生成一条护理记录，记录只增不改，请如实填写。</div>
        <textarea
          v-model="note"
          class="m-textarea"
          rows="3"
          maxlength="200"
          placeholder="补充说明：老人反应、皮肤/进食情况、异常观察等"
        />
        <div class="m-cats">
          <button
            v-for="c in categories"
            :key="c"
            type="button"
            class="m-cat"
            :class="{ on: category === c }"
            @click="category = c"
          >
            {{ c }}
          </button>
        </div>
        <button class="m-btn primary full" type="button" :disabled="submitting" @click="submitDone">
          {{ submitting ? '提交中…' : '完成并生成护理记录' }}
        </button>
        <button class="m-btn ghost full" type="button" @click="skip">这条做不了，跳过</button>
      </section>

      <section v-else-if="task.status === 'DONE'" class="m-block m-done">
        这条任务已完成，护理记录 #{{ task.recordId ?? '-' }} 已入档。
      </section>

      <section v-else class="m-block">该任务已跳过，不在待办里。</section>
    </template>
  </div>
</template>

<style scoped>
.m-back {
  border: none;
  background: transparent;
  color: var(--ky-brand);
  font-size: 15px;
  min-height: 40px;
  padding: 0 4px;
  cursor: pointer;
}

.m-block {
  background: #fff;
  border-radius: 12px;
  padding: 16px;
  margin-bottom: 10px;
  box-shadow: 0 1px 2px rgba(31, 39, 51, 0.05);
  line-height: 1.6;
}

.m-detail-name {
  font-size: 22px;
  font-weight: 700;
}

.m-detail-sub {
  display: flex;
  gap: 12px;
  font-size: 13px;
  color: var(--ky-muted);
  margin-top: 4px;
}

.m-elder-facts {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed #e6ebf2;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 14px;
  color: var(--ky-ink);
}

.m-late-tip {
  margin-top: 10px;
  padding: 10px 12px;
  background: #fff4e6;
  border-left: 4px solid #d9480f;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.7;
  color: #8a3b0b;
}

.m-late {
  color: #d9480f;
  font-weight: 600;
}

.m-alert {
  color: #c2410c;
  font-weight: 600;
}

.m-label {
  font-size: 14px;
  color: var(--ky-muted);
  margin-bottom: 6px;
}

.m-content {
  font-size: 17px;
  font-weight: 600;
  word-break: break-word;
}

.m-row {
  display: flex;
  justify-content: space-between;
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed #e6ebf2;
  font-size: 14px;
  color: var(--ky-muted);
}

.m-tip {
  font-size: 14px;
  color: var(--ky-muted);
  margin-bottom: 10px;
}

.m-textarea {
  width: 100%;
  border: 1px solid #d8dfe8;
  border-radius: 10px;
  padding: 10px 12px;
  font-size: 16px;
  font-family: inherit;
  resize: vertical;
  min-height: 84px;
}

.m-cats {
  display: flex;
  gap: 8px;
  margin: 10px 0 12px;
  flex-wrap: wrap;
}

.m-cat {
  min-height: 40px;
  padding: 0 14px;
  border-radius: 999px;
  border: 1px solid #d8dfe8;
  background: #fff;
  font-size: 15px;
  cursor: pointer;
}

.m-cat.on {
  border-color: var(--ky-brand);
  background: #eef3ff;
  color: var(--ky-brand);
  font-weight: 600;
}

.m-btn {
  min-height: 46px;
  padding: 0 18px;
  border-radius: 10px;
  font-size: 16px;
  border: 1px solid transparent;
  cursor: pointer;
}

.m-btn.primary {
  background: var(--ky-brand);
  color: #fff;
}

.m-btn.ghost {
  background: #fff;
  color: var(--ky-ink);
  border-color: #d8dfe8;
}

.m-btn.full {
  width: 100%;
  margin-top: 10px;
}

.m-btn[disabled] {
  opacity: 0.6;
  cursor: default;
}

.m-done {
  color: #1d8a56;
  font-size: 15px;
}
</style>
