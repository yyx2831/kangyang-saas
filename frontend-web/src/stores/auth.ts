import { defineStore } from 'pinia'
import type { LoginResult } from '../api/types'
import { getBrand, login as loginApi } from '../api'
import { TOKEN_KEY, USER_KEY } from '../api/http'
import { useBrandStore, LAST_TENANT_KEY } from './brand'

function readUser(): LoginResult | null {
  const raw = localStorage.getItem(USER_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as LoginResult
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', {
  state: () => ({
    token: localStorage.getItem(TOKEN_KEY) ?? '',
    info: readUser(),
    tenantCode: 'DEMO',
  }),

  getters: {
    loggedIn: (s): boolean => !!s.token && !!s.info,
    perms: (s): string[] => s.info?.perms ?? [],
    displayName: (s): string => s.info?.realName || '未登录',
    tenantId: (s): number => s.info?.tenantId ?? 0,
    userId: (s): number => s.info?.userId ?? 0,
  },

  actions: {
    async login(tenantCode: string, username: string, password: string) {
      const result = await loginApi({ tenantCode, username, password })
      this.token = result.token
      this.info = result
      this.tenantCode = tenantCode
      localStorage.setItem(TOKEN_KEY, result.token)
      localStorage.setItem(USER_KEY, JSON.stringify(result))
      // T1.4：记下本次租户编码供登录页预取初值，并用 token 的 tid 拉正式品牌包写缓存
      // （登录页预取 persist=false 不写缓存；品牌接口失败静默，不阻断登录）。
      localStorage.setItem(LAST_TENANT_KEY, tenantCode)
      getBrand()
        .then((pkg) => useBrandStore().apply(pkg))
        .catch(() => {})
    },

    logout() {
      this.token = ''
      this.info = null
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(USER_KEY)
    },

    hasPerm(code: string): boolean {
      return this.perms.includes(code)
    },
  },
})
