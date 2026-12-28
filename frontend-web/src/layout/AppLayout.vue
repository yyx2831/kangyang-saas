<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { useBrandStore } from '../stores/brand'

const auth = useAuthStore()
const brand = useBrandStore()
const route = useRoute()
const router = useRouter()

const active = computed(() => route.path)
const menus = computed(() =>
  [
    { path: '/dashboard', title: '工作台', perm: '' },
    { path: '/elders', title: '长者档案', perm: 'data.elder.manage' },
    { path: '/beds', title: '床位管理', perm: 'data.bed.manage' },
    { path: '/reports', title: '院区报表', perm: 'data.bed.manage' },
    { path: '/care', title: '照护执行', perm: 'data.care.manage' },
    { path: '/users', title: '账号管理', perm: 'core.user.manage' },
    { path: '/roles', title: '角色管理', perm: 'core.role.manage' },
  ].filter((m) => !m.perm || auth.hasPerm(m.perm)),
)

async function logout() {
  try {
    await ElMessageBox.confirm('确定退出登录？', '提示', { type: 'warning' })
  } catch {
    return
  }
  auth.logout()
  ElMessage.success('已退出')
  router.push('/login')
}
</script>

<template>
  <el-container class="ky-shell">
    <el-aside width="208px" class="ky-aside">
      <div class="ky-brand">
        <img v-if="brand.logo" :src="brand.logo" class="ky-brand-logo" alt="" />
        <span v-else class="ky-brand-dot" />
        {{ brand.name }}
      </div>
      <el-menu :default-active="active" router class="ky-menu">
        <el-menu-item v-for="m in menus" :key="m.path" :index="m.path">{{ m.title }}</el-menu-item>
      </el-menu>
      <div class="ky-aside-foot ky-muted">租户 {{ auth.tenantId }}</div>
    </el-aside>

    <el-container>
      <el-header class="ky-header">
        <div class="ky-muted">当前租户 {{ auth.tenantCode }} · 用户 {{ auth.userId }}</div>
        <div class="ky-header-right">
          <span>{{ auth.displayName }}</span>
          <el-button text type="primary" @click="logout">退出</el-button>
        </div>
      </el-header>
      <el-main class="ky-main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.ky-shell {
  height: 100%;
}

.ky-aside {
  background: #fff;
  border-right: 1px solid #e8ebf0;
  display: flex;
  flex-direction: column;
}

.ky-brand {
  height: 56px;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 16px;
  font-weight: 600;
  font-size: 16px;
  border-bottom: 1px solid #e8ebf0;
}

.ky-brand-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: var(--ky-brand);
}

.ky-brand-logo {
  width: 22px;
  height: 22px;
  object-fit: contain;
}

.ky-menu {
  border-right: none;
  flex: 1;
}

.ky-aside-foot {
  padding: 12px 16px;
  font-size: 13px;
}

.ky-header {
  height: 56px;
  background: #fff;
  border-bottom: 1px solid #e8ebf0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 14px;
}

.ky-header-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.ky-main {
  padding: 0;
  overflow: auto;
}
</style>
