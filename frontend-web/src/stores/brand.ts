import { defineStore } from 'pinia'
import type { BrandLogin, BrandPackage } from '../api/types'
import { toCssVars, toDataset } from '../utils/themeTokens'

export const BRAND_CACHE_KEY = 'ky_brand_cache'
export const LAST_TENANT_KEY = 'ky_last_tenant_code'

/** 缓存条目：包 + 它的 themeVersion。版本号跟着包走，避免把旧包当新包用。 */
interface CachedBrand {
  themeVersion: number
  pkg: BrandPackage
}

function readCache(): BrandPackage | null {
  try {
    const raw = localStorage.getItem(BRAND_CACHE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as CachedBrand
    if (!parsed || typeof parsed.themeVersion !== 'number' || !parsed.pkg) return null
    return parsed.pkg
  } catch {
    return null
  }
}

function applyMeta(pkg: BrandPackage) {
  document.title = pkg.platformName
  if (pkg.faviconUrl) {
    let link = document.querySelector<HTMLLinkElement>('link[rel="icon"]')
    if (!link) {
      link = document.createElement('link')
      link.rel = 'icon'
      document.head.appendChild(link)
    }
    link.href = pkg.faviconUrl
  }
}

export const useBrandStore = defineStore('brand', {
  state: () => ({ package: readCache(), appliedVersion: 0 }),

  getters: {
    name: (s) => s.package?.platformName ?? '养老康养 SaaS',
    logo: (s) => s.package?.logoUrl ?? null,
    // T1.4：显式标注类型，模板里读 brand.login.subtitle 才不会被推成 BrandLogin | {}。
    login: (s): BrandLogin => s.package?.login ?? {},
    cssVars: (s) => s.package?.cssVars ?? {},
  },

  actions: {
    /** 唯一的注入口：把品牌包写进 `:root` 与 dataset，并同步 title / favicon。 */
    apply(pkg: BrandPackage, persist = true) {
      const root = document.documentElement
      for (const [k, v] of Object.entries(toCssVars(pkg))) root.style.setProperty(k, v)
      for (const [k, v] of Object.entries(toDataset(pkg))) root.dataset[k] = v
      // Element Plus 2.x 暗色：html.dark 类 + theme-chalk/dark/css-vars.css
      root.classList.toggle('dark', root.dataset.theme === 'dark')
      applyMeta(pkg)
      this.package = pkg
      this.appliedVersion = pkg.themeVersion
      if (persist) {
        const entry: CachedBrand = { themeVersion: pkg.themeVersion, pkg }
        localStorage.setItem(BRAND_CACHE_KEY, JSON.stringify(entry))
      }
    },

    /** 平台台登录后必须调（否则会看到上一个租户的 Logo）；登录页预取不写缓存，所以这里连缓存一起清。 */
    clear() {
      localStorage.removeItem(BRAND_CACHE_KEY)
      this.package = null
      this.appliedVersion = 0
    },
  },
})
