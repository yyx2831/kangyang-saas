<script setup lang="ts">
import { onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { usePlatformStore } from '../stores/platform'
import { ApiError } from '../api/http'

const platform = usePlatformStore()
const router = useRouter()

const loading = ref(false)
/** 登录被临时锁定的剩余秒数（v5.5）：>0 时按钮禁用并显示倒计时 */
const lockLeft = ref(0)
let lockTimer: number | undefined

const form = reactive({ username: 'platform', password: '' })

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
})

async function submit() {
  if (lockLeft.value > 0) {
    ElMessage.warning(`已临时锁定，${lockLeft.value} 秒后可再试`)
    return
  }
  if (!form.username.trim()) {
    ElMessage.warning('请输入平台账号')
    return
  }
  if (!form.password) {
    ElMessage.warning('请输入密码')
    return
  }
  loading.value = true
  try {
    await platform.login(form.username.trim(), form.password)
    ElMessage.success('平台登录成功')
    await router.push('/platform/tenants')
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
      <h1 class="ky-login-title">平台运营台</h1>
      <p class="ky-muted ky-login-sub">跨租户运营 · 租户开通与启停</p>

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
        <el-form-item label="平台账号">
          <el-input v-model="form.username" placeholder="platform" autocomplete="off" />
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
          {{ lockLeft > 0 ? `${lockLeft} 秒后可再试` : '登录平台' }}
        </el-button>
      </el-form>

      <p class="ky-muted ky-login-hint">
        平台账号不带租户编码，也不进租户权限点体系；平台账号碰租户接口会被 403 挡下，反之亦然。<br />
        开发账号：platform，密码 Kangyang@123。
      </p>
      <p class="ky-login-hint">
        <router-link to="/login" class="ky-link">← 返回租户登录</router-link>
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
  background: linear-gradient(160deg, #f1eeff 0%, #f7f9fc 60%, #fff 100%);
}

.ky-login-card {
  width: 400px;
  background: #fff;
  border-radius: 14px;
  padding: 28px 28px 22px;
  box-shadow: 0 8px 30px rgba(31, 39, 51, 0.1);
}

.ky-login-title {
  margin: 0;
  font-size: 22px;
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
  margin: 14px 0 0;
  font-size: 13px;
  line-height: 1.6;
}

.ky-link {
  color: var(--ky-brand);
  text-decoration: none;
}
</style>
