import axios, { type AxiosRequestConfig } from 'axios'
import type { ApiResult } from './types'

export const TOKEN_KEY = 'ky_token'
export const USER_KEY = 'ky_user'
/** 平台运营通道的独立凭证，和租户 token 分仓存放：一个浏览器里两套登录互不覆盖 */
export const PLATFORM_TOKEN_KEY = 'ky_platform_token'
export const PLATFORM_SUBJECT_KEY = 'ky_platform_subject'

export class ApiError extends Error {
  code: number
  /** 429 时服务端给的「还有多少秒」：登录按钮要据此显示倒计时（v5.5 登录限流） */
  retryAfter?: number
  constructor(code: number, message: string, retryAfter?: number) {
    super(message)
    this.code = code
    this.retryAfter = retryAfter
    this.name = 'ApiError'
  }
}

/** /platform/** 是平台通道，其余一律按租户通道取 token */
export function isPlatformUrl(url?: string): boolean {
  return !!url && url.startsWith('/platform/')
}

const client = axios.create({ baseURL: '/api/v1', timeout: 15000 })

client.interceptors.request.use((cfg) => {
  const key = isPlatformUrl(cfg.url) ? PLATFORM_TOKEN_KEY : TOKEN_KEY
  const token = localStorage.getItem(key)
  if (token) {
    cfg.headers.set('Authorization', `Bearer ${token}`)
  }
  return cfg
})

/**
 * 用旧 token 换一张新的（v3.4）。走 client 而不是 request，避免 401 → refresh → 401 的递归。
 * 换不到（token 已被吊销 / 账号停用 / 网络问题）返回 false，调用方按原 401 处理。
 */
async function tryRefresh(platform: boolean): Promise<boolean> {
  try {
    const resp = await client.post<ApiResult<{ token: string }>>(
      platform ? '/platform/auth/refresh' : '/auth/refresh',
    )
    const body = resp.data
    if (body.code !== 0 || !body.data?.token) return false
    localStorage.setItem(platform ? PLATFORM_TOKEN_KEY : TOKEN_KEY, body.data.token)
    return true
  } catch {
    return false
  }
}

type RetryCfg = AxiosRequestConfig & { _retried?: boolean }

/**
 * 所有接口统一走这里：业务 code != 0 一律抛 ApiError。
 * 401 时先尝试用 refresh 续一次（只重放一次，失败即清 token）；续期成功用户无感，
 * 续期失败说明 token 被吊销/账号被停用，调用方跳对应登录页。
 */
/**
 * 下载类接口（目前是报表 CSV，v3.6）。不能用 `request`，因为返回体不是 ApiResult：
 * 直接拿 blob，从 Content-Disposition 取文件名，再用临时 <a> 触发浏览器下载。
 * 401 同样先续一次（与 request 同一套 token 失效语义），续不上抛「登录状态已失效」。
 */
export async function download(url: string, params?: Record<string, unknown>): Promise<void> {
  const attempt = async () => client.get<Blob>(url, { params, responseType: 'blob' })
  let resp
  try {
    resp = await attempt()
  } catch (e: unknown) {
    const err = e as { response?: { status?: number; data?: Blob } }
    if (err.response?.status === 401) {
      const platform = isPlatformUrl(url)
      const key = platform ? PLATFORM_TOKEN_KEY : TOKEN_KEY
      if (localStorage.getItem(key) && (await tryRefresh(platform))) {
        resp = await attempt()
      } else {
        if (platform) {
          localStorage.removeItem(PLATFORM_TOKEN_KEY)
          localStorage.removeItem(PLATFORM_SUBJECT_KEY)
        } else {
          localStorage.removeItem(TOKEN_KEY)
          localStorage.removeItem(USER_KEY)
        }
        throw new ApiError(401, '登录状态已失效，请重新登录')
      }
    } else {
      const msg = err.response?.data instanceof Blob ? await err.response.data.text() : ''
      throw new ApiError(err.response?.status ?? -1, msg || '下载失败')
    }
  }
  const disp = String(resp.headers['content-disposition'] ?? '')
  const m = /filename="?([^";]+)"?/.exec(disp)
  const name = m ? m[1] : 'download.csv'
  const blobUrl = URL.createObjectURL(resp.data)
  const a = document.createElement('a')
  a.href = blobUrl
  a.download = name
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(blobUrl)
}

export async function request<T>(cfg: AxiosRequestConfig): Promise<T> {
  try {
    const resp = await client.request<ApiResult<T>>(cfg)
    const body = resp.data
    if (body.code !== 0) {
      throw new ApiError(body.code, body.message || '业务处理失败')
    }
    return body.data
  } catch (e: unknown) {
    if (e instanceof ApiError) throw e
    const axiosErr = e as { response?: { status?: number; data?: ApiResult<unknown> }; message?: string }
    if (axiosErr.response?.status === 401) {
      const platform = isPlatformUrl(cfg.url)
      const key = platform ? PLATFORM_TOKEN_KEY : TOKEN_KEY
      const isAuthCall = !!cfg.url && (cfg.url.includes('/auth/login') || cfg.url.includes('/auth/refresh'))
      if (!isAuthCall && !(cfg as RetryCfg)._retried && localStorage.getItem(key)) {
        if (await tryRefresh(platform)) {
          return request<T>({ ...cfg, _retried: true } as RetryCfg)
        }
      }
      if (platform) {
        localStorage.removeItem(PLATFORM_TOKEN_KEY)
        localStorage.removeItem(PLATFORM_SUBJECT_KEY)
      } else {
        localStorage.removeItem(TOKEN_KEY)
        localStorage.removeItem(USER_KEY)
      }
    }
    const code = axiosErr.response?.data?.code ?? axiosErr.response?.status ?? -1
    const msg = axiosErr.response?.data?.message ?? axiosErr.message ?? '网络异常'
    // 429 的 body 里还有 data.retryAfterSeconds；拿不到就留给调用方用默认值
    const payload = axiosErr.response?.data?.data as { retryAfterSeconds?: number } | undefined
    const retryAfter = typeof payload?.retryAfterSeconds === 'number' ? payload.retryAfterSeconds : undefined
    throw new ApiError(code, msg, retryAfter)
  }
}
