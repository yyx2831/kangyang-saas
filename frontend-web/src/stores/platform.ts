import { defineStore } from 'pinia'
import type { PlatformLoginResult } from '../api/types'
import { platformLogin } from '../api'
import { PLATFORM_TOKEN_KEY, PLATFORM_SUBJECT_KEY } from '../api/http'
import { useBrandStore } from './brand'

function readSubject(): PlatformLoginResult | null {
  const raw = localStorage.getItem(PLATFORM_SUBJECT_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as PlatformLoginResult
  } catch {
    return null
  }
}

/**
 * 平台运营通道的登录态，与租户 store 完全分仓：
 * 同一个浏览器可以「一个人是租户管理员、另开标签是平台运营」，两边互不把 token 顶掉。
 */
export const usePlatformStore = defineStore('platform', {
  state: () => ({
    token: localStorage.getItem(PLATFORM_TOKEN_KEY) ?? '',
    subject: readSubject(),
  }),

  getters: {
    loggedIn: (s): boolean => !!s.token && !!s.subject,
    displayName: (s): string => s.subject?.realName || '未登录',
    subjectType: (s): string => s.subject?.subjectType || '',
  },

  actions: {
    async login(username: string, password: string) {
      const result = await platformLogin({ username, password })
      this.token = result.token
      this.subject = result
      localStorage.setItem(PLATFORM_TOKEN_KEY, result.token)
      localStorage.setItem(PLATFORM_SUBJECT_KEY, JSON.stringify(result))
      // T1.4：平台通道不消费租户品牌包，登录成功后清掉上一份（设计稿 §3.4），
      // 否则平台台会看到上一个租户的 Logo / 主色。
      useBrandStore().clear()
    },

    logout() {
      this.token = ''
      this.subject = null
      localStorage.removeItem(PLATFORM_TOKEN_KEY)
      localStorage.removeItem(PLATFORM_SUBJECT_KEY)
    },
  },
})
