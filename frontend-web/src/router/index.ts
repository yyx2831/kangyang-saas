import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { usePlatformStore } from '../stores/platform'
import { useBrandStore } from '../stores/brand'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('../views/LoginView.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    component: () => import('../layout/AppLayout.vue'),
    redirect: '/dashboard',
    children: [
      {
        path: 'dashboard',
        name: 'dashboard',
        component: () => import('../views/DashboardView.vue'),
        meta: { title: '工作台' },
      },
      {
        path: 'users',
        name: 'users',
        component: () => import('../views/UsersView.vue'),
        meta: { title: '账号管理', perm: 'core.user.manage' },
      },
      {
        path: 'roles',
        name: 'roles',
        component: () => import('../views/RolesView.vue'),
        meta: { title: '角色管理', perm: 'core.role.manage' },
      },
      {
        path: 'elders',
        name: 'elders',
        component: () => import('../views/EldersView.vue'),
        meta: { title: '长者档案', perm: 'data.elder.manage' },
      },
      {
        path: 'beds',
        name: 'beds',
        component: () => import('../views/BedsView.vue'),
        meta: { title: '床位管理', perm: 'data.bed.manage' },
      },
      {
        path: 'reports',
        name: 'reports',
        component: () => import('../views/ReportsView.vue'),
        meta: { title: '院区报表', perm: 'data.bed.manage' },
      },
      {
        path: 'care',
        name: 'care',
        component: () => import('../views/CareView.vue'),
        meta: { title: '照护执行', perm: 'data.care.manage' },
      },
    ],
  },
  {
    path: '/m',
    component: () => import('../layout/MobileLayout.vue'),
    redirect: '/m/tasks',
    children: [
      {
        path: 'tasks',
        name: 'm-tasks',
        component: () => import('../views/mobile/MyTasksView.vue'),
        meta: { title: '我的任务', perm: 'data.care.execute' },
      },
      {
        path: 'tasks/:id',
        name: 'm-task-detail',
        component: () => import('../views/mobile/TaskDetailView.vue'),
        meta: { title: '任务详情', perm: 'data.care.execute' },
      },
    ],
  },
  // 平台运营通道：独立登录、独立 token、独立壳，URL 前缀 /platform 就是通道边界
  {
    path: '/platform/login',
    name: 'platform-login',
    component: () => import('../views/PlatformLoginView.vue'),
    meta: { public: true, platformPublic: true, title: '平台登录' },
  },
  {
    path: '/platform',
    component: () => import('../layout/PlatformLayout.vue'),
    redirect: '/platform/tenants',
    meta: { platform: true },
    children: [
      {
        path: 'tenants',
        name: 'platform-tenants',
        component: () => import('../views/PlatformTenantsView.vue'),
        meta: { title: '租户管理' },
      },
      {
        path: 'audit',
        name: 'platform-audit',
        component: () => import('../views/PlatformAuditView.vue'),
        meta: { title: '审计日志' },
      },
      {
        // v5.6：登录锁定台账（只读，当前实例内存快照）
        path: 'login-locks',
        name: 'platform-login-locks',
        component: () => import('../views/PlatformLoginLocksView.vue'),
        meta: { title: '登录锁定' },
      },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' },
]
const router = createRouter({
  history: createWebHistory(),
  routes,
})

router.beforeEach((to) => {
  const meta = to.meta as { public?: boolean; perm?: string; platform?: boolean }

  // 平台通道优先判定：平台 token 进不了租户页，租户 token 也进不了平台页
  const isPlatformPath = to.path.startsWith('/platform')
  if (isPlatformPath) {
    const platform = usePlatformStore()
    if (meta.public) return true
    if (!platform.loggedIn) {
      return { path: '/platform/login', query: { redirect: to.fullPath } }
    }
    return true
  }

  const auth = useAuthStore()
  if (meta.public) {
    return true
  }
  if (!auth.loggedIn) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (meta.perm && !auth.hasPerm(meta.perm)) {
    ElMessage.warning(`没有权限访问该页面（需要 ${meta.perm}）`)
    return { path: '/dashboard' }
  }
  return true
})

router.afterEach((to) => {
  const meta = to.meta as { title?: string }
  // T1.4：title 跟随品牌包，不再写死「养老康养 SaaS」；favicon 与包变更时的 title 由 applyMeta() 负责。
  const brand = useBrandStore()
  document.title = meta.title ? `${meta.title} · ${brand.name}` : brand.name
})

export default router
