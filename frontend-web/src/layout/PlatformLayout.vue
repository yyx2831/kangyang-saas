<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { usePlatformStore } from '../stores/platform'

const platform = usePlatformStore()
const router = useRouter()
const route = useRoute()

// 菜单高亮跟着实际路由走，加页面时不用再改这里
const active = computed(() => route.path)

async function logout() {
  try {
    await ElMessageBox.confirm('确定退出平台运营登录？', '提示', { type: 'warning' })
  } catch {
    return
  }
  platform.logout()
  ElMessage.success('已退出')
  router.push('/platform/login')
}
</script>

<template>
  <el-container class="ky-shell">
    <el-aside width="208px" class="ky-aside">
      <!-- 平台通道不消费租户品牌包：登录后由 stores/platform.ts 调 brand.clear() 回落固定主题（设计稿 §3.4） -->
      <div class="ky-brand">
        <span class="ky-brand-dot ky-brand-dot--platform" />
        平台运营台
      </div>
      <el-menu :default-active="active" router class="ky-menu">
        <el-menu-item index="/platform/tenants">租户管理</el-menu-item>
        <el-menu-item index="/platform/audit">审计日志</el-menu-item>
        <el-menu-item index="/platform/login-locks">登录锁定</el-menu-item>
      </el-menu>
      <div class="ky-aside-foot ky-muted">跨租户运营 · 不进业务数据</div>
    </el-aside>

    <el-container>
      <el-header class="ky-header">
        <div class="ky-muted">平台通道 · 主体 {{ platform.subjectType }}</div>
        <div class="ky-header-right">
          <span>{{ platform.displayName }}</span>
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

/* 平台平面换个色，避免和租户台看混 */
.ky-brand-dot--platform {
  background: #7a5af8;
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
