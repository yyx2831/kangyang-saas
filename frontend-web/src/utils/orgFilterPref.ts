/** 院区筛选的记忆（v5.38 PC / v5.39 移动端）
 *
 *  与 `teamFilterPref` 同一套纪律：存储里的值要拿服务端目录（`GET /care-tasks/orgs`，
 *  数据范围内 + 公共池 `id=0`）核一遍再回填——院区会被停用、会被改名、`id` 会失效，
 *  直接拿去发请求就是 403/404 或者一张莫名其妙的 0 条清单。
 *
 *  v5.38 先只做 PC；v5.39 移动端补了院区下拉，于是有了 `_m` 姊妹 key（两端互不覆盖，
 *  与班组记忆同一约定）。
 */

export const ORG_FILTER_PC_KEY = 'ky_org_filter_pc'
export const ORG_FILTER_M_KEY = 'ky_org_filter_m'

/** 读回上次筛的院区 id；没存过 / 不是数字 / 读不出来一律 null */
export function readOrgFilter(key: string): number | null {
  try {
    const raw = localStorage.getItem(key)
    if (!raw) return null
    const n = Number(raw)
    return Number.isFinite(n) ? n : null
  } catch {
    return null
  }
}

/** 写回：清空（undefined / null / 非数）即删 key */
export function saveOrgFilter(key: string, v: number | null | undefined): void {
  try {
    if (typeof v === 'number' && Number.isFinite(v)) localStorage.setItem(key, String(v))
    else localStorage.removeItem(key)
  } catch {
    // 隐私模式 / 配额满：写不进就算了，筛选本身不受影响
  }
}

/** 用服务端目录裁决：id 在目录里才用；不在就丢弃并清 key。目录为空（这次没问到）时不动记忆。 */
export function resolveOrgFilter(key: string, ids: number[]): number | undefined {
  const v = readOrgFilter(key)
  if (v === null) return undefined
  if (!ids.length) return undefined
  if (ids.includes(v)) return v
  saveOrgFilter(key, undefined)
  return undefined
}
