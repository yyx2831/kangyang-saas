<script setup lang="ts">
import { onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { ApiError } from '../api/http'
import { brandBootstrap } from '../api'
import { useBrandStore, LAST_TENANT_KEY } from '../stores/brand'

const auth = useAuthStore()
const brand = useBrandStore()
const router = useRouter()
const route = useRoute()

const loading = ref(false)
/** 登录被临时锁定的剩余秒数（v5.5）：>0 时按钮禁用并显示倒计时 */
const lockLeft = ref(0)
let lockTimer: number | undefined

const form = reactive({
  tenantCode: localStorage.getItem(LAST_TENANT_KEY) || 'DEMO',
  username: 'admin',
  password: '',
})

// T1.4：输完 tenantCode 即预取品牌包（300ms 防抖、不写缓存、失败静默）；
// submit() 的登录逻辑与 429 锁定倒计时一行不改。
let prefetchTimer: number | undefined
watch(
  () => form.tenantCode,
  (code) => {
    if (prefetchTimer !== undefined) window.clearTimeout(prefetchTimer)
    const c = code.trim()
    if (!c) return
    prefetchTimer = window.setTimeout(() => {
      brandBootstrap(c)
        .then((pkg) => brand.apply(pkg, false))
        .catch(() => {
          // 静默：拿不到就用兜底默认包，绝不据此处提示「租户不存在」
        })
    }, 300)
  },
  { immediate: true },
)

function startCountdown(seconds: number) {
  lockLeft.value = Math.max(1, Math.floor(seconds))
  if (lockTimer !== undefined) window.clearInterval(lockTimer)
  lockTimer = window.setInterval(() => {
    lockLeft.value = Math.max(0, lockLeft.value - 1)
    if (lockLeft.value === 0 && lockTimer !== undefined) {
      window.clearInterval(lockTimer)
      lockTimer = undefined
    }
  }, 1000)
}

onUnmounted(() => {
  if (lockTimer !== undefined) window.clearInterval(lockTimer)
  if (prefetchTimer !== undefined) window.clearTimeout(prefetchTimer)
})

async function submit() {
  if (lockLeft.value > 0) {
    ElMessage.warning(`已临时锁定，${lockLeft.value} 秒后可再试`)
    return
  }
  if (!form.tenantCode.trim() || !form.username.trim()) {
    ElMessage.warning('租户编码和用户名不能为空')
    return
  }
  if (!form.password) {
    ElMessage.warning('请输入密码')
    return
  }
  loading.value = true
  try {
    await auth.login(form.tenantCode.trim(), form.username.trim(), form.password)
    ElMessage.success('登录成功')
    // 纯执行侧账号（护理员）直接进移动端任务页；管理侧照旧进工作台
    const isExecutorOnly = auth.hasPerm('data.care.execute') && !auth.hasPerm('data.care.manage')
    const redirect = (route.query.redirect as string) || (isExecutorOnly ? '/m/tasks' : '/dashboard')
    await router.push(redirect)
  } catch (e) {
    const err = e as ApiError
    if (err.code === 42900) {
      startCountdown(err.retryAfter ?? 300)
    }
    ElMessage.error(err.message || '登录失败')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="ky-login">
    <div class="ky-login-card">
      <h1 class="ky-login-title">{{ brand.name }}</h1>
      <p class="ky-muted ky-login-sub">{{ brand.login.subtitle || '后台管理 · L0 内核' }}</p>

      <el-alert
        v-if="lockLeft > 0"
        type="warning"
        :closable="false"
        show-icon
        class="ky-login-lock"
        title="登录已临时锁定"
        :description="`连续登录失败次数过多，请 ${lockLeft} 秒后再试。等待期间不必重复点击。`"
      />

      <el-form @submit.prevent="submit">
        <el-form-item label="租户编码">
          <el-input v-model="form.tenantCode" placeholder="DEMO" autocomplete="off" />
        </el-form-item>
        <el-form-item label="用户名">
          <el-input v-model="form.username" placeholder="admin" autocomplete="username" />
        </el-form-item>
        <el-form-item label="密码">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="开发账号：Kangyang@123"
            autocomplete="current-password"
            show-password
            @keyup.enter="submit"
          />
        </el-form-item>
        <el-button
          type="primary"
          :loading="loading"
          :disabled="lockLeft > 0"
          class="ky-login-btn"
          @click="submit"
        >
          {{ lockLeft > 0 ? `${lockLeft} 秒后可再试` : '登录' }}
        </el-button>
      </el-form>

      <p class="ky-muted ky-login-hint">
        开发账号：DEMO/admin 或 T2/t2admin，密码 Kangyang@123；DEMO/staff1 为护理员（执行端，进来自动跳 /m/tasks）；
        DEMO/t1staff 无角色，用于验证 403。
      </p>
      <p class="ky-login-hint">
        <router-link to="/platform/login" class="ky-link">平台运营入口（跨租户）→</router-link>
      </p>
    </div>
  </div>
</template>

<style scoped>
.ky-login {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  /* 底色/卡片色都走品牌 token：暗色模式下不能留白底，否则浅色标题压白卡几乎看不见 */
  background: var(--ky-bg);
}

.ky-login-card {
  width: 400px;
  background: var(--ky-card);
  color: var(--ky-ink);
  border-radius: 14px;
  padding: 28px 28px 22px;
  box-shadow: var(--ky-shadow);
}

.ky-login-title {
  margin: 0;
  font-size: 22px;
  color: var(--ky-ink);
}

.ky-login-sub {
  margin: 6px 0 20px;
  font-size: 14px;
}

.ky-login-btn {
  width: 100%;
  height: 42px;
  font-size: 16px;
}

.ky-login-hint {
  margin: 16px 0 0;
  font-size: 13px;
  line-height: 1.6;
}

.ky-login-lock {
  margin-bottom: 16px;
}

.ky-link {
  color: var(--ky-brand);
  text-decoration: none;
}
</style>
