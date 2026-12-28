/** 班组筛选的记忆（v5.36）
 *
 *  与 v5.30 的「交接班维度」同一个思路：本地存储只认一个合法值，其余当没选过；
 *  但班组名是**租户自己维护**的数据，会改名、会没人、会被清空——所以读回来之后
 *  必须拿服务端目录核一遍，核不上就丢弃（否则下次进页面第一批清单直接 400
 *  「本租户没有叫「X」的执行侧班组」，看起来像页面坏了）。
 *
 *  PC 与移动端各一个 key：同一台电脑上两个人（管理侧看 PC、护理员看手机）不该互相覆盖。
 *  也刻意不把 `?teamName=` 写进 URL——手机上没有复制链接回填的场景（v5.34 的决定）。
 */

export const TEAM_FILTER_PC_KEY = 'ky_team_filter_pc'
export const TEAM_FILTER_M_KEY = 'ky_team_filter_m'

/** 读回上次筛的班组名；没存过 / 空串 / 读不出来一律返回空串 */
export function readTeamFilter(key: string): string {
  try {
    const v = localStorage.getItem(key)
    return v && v.trim() ? v.trim() : ''
  } catch {
    return ''
  }
}

/** 写回：清空即删 key（不落空串，免得下次读到 '' 又要多判一次「这算不算有值」） */
export function saveTeamFilter(key: string, v: string | undefined | null): void {
  try {
    const s = v ? String(v).trim() : ''
    if (s) localStorage.setItem(key, s)
    else localStorage.removeItem(key)
  } catch {
    // 隐私模式 / 配额满：写不进就算了，筛选本身不受影响
  }
}

/** 用服务端目录裁决记忆值：目录里有才用；没有就丢弃并清 key。
 *  目录本身拉失败（空数组）时**不动**记忆值——那不是「班组不存在」，是「这次没问到」。 */
export function resolveTeamFilter(key: string, names: string[]): string | undefined {
  const v = readTeamFilter(key)
  if (!v) return undefined
  if (!names.length) return undefined
  if (names.includes(v)) return v
  saveTeamFilter(key, undefined)
  return undefined
}
