<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '../stores/auth'
import { useBrandStore } from '../stores/brand'

const auth = useAuthStore()
const brand = useBrandStore()
const router = useRouter()

function logout() {
  auth.logout()
  router.push('/login')
}
</script>

<template>
  <div class="m-shell">
    <header class="m-head">
      <div class="m-head-left">
        <img v-if="brand.logo" :src="brand.logo" class="m-logo" alt="" />
        <span v-else class="m-dot" />
        <span class="m-title">护理工作台</span>
      </div>
      <div class="m-head-right">
        <span class="m-user">{{ auth.displayName }}</span>
        <button class="m-link" type="button" @click="logout">退出</button>
      </div>
    </header>

    <main class="m-main">
      <router-view />
    </main>

    <footer class="m-foot">
      <span>{{ brand.name }} · 执行端</span>
    </footer>
  </div>
</template>

<style scoped>
.m-shell {
  min-height: 100%;
  display: flex;
  flex-direction: column;
  background: #f2f5f9;
}

.m-head {
  height: 54px;
  padding: 0 14px;
  background: #fff;
  border-bottom: 1px solid #e6ebf2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  position: sticky;
  top: 0;
  z-index: 10;
}

.m-head-left,
.m-head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.m-dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--ky-brand);
}

.m-logo {
  width: 20px;
  height: 20px;
  object-fit: contain;
}

.m-title {
  font-size: 16px;
  font-weight: 600;
}

.m-user {
  font-size: 14px;
  color: var(--ky-muted);
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.m-link {
  min-height: 36px;
  padding: 0 6px;
  border: none;
  background: transparent;
  color: var(--ky-brand);
  font-size: 14px;
  cursor: pointer;
}

.m-main {
  flex: 1;
  padding: 12px 12px 24px;
}

.m-foot {
  padding: 10px 14px 14px;
  font-size: 12px;
  color: var(--ky-muted);
  text-align: center;
}
</style>
