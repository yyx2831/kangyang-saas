/** 派单维度筛选的记忆（v5.54，PC）
 *
 *  与 `orgFilterPref` / `teamFilterPref` 同一套纪律，但这里没有「服务端目录」可核：
 *  派单维度只有两个固定值（`none` 未派单 / `teamless` 执行人未编班组），
 *  所以「核一遍」= 只认这两个字面量，读到别的（旧版本写的、手改的脏值）一律丢弃并清 key。
 *
 *  只记「看哪个维度」本身，不记状态 / 日期 / 老人：状态是点未派单时的副作用（可还原），
 *  日期与老人是本次选择——把它们一起记住，刷新后的第一屏会跟上次离开时长得一样，
 *  却没人说得清为什么，v5.37 起「记忆回填必须说出来」的纪律就废了。
 */

export const ASSIGNEE_FILTER_PC_KEY = 'ky_assignee_filter_pc'

export type AssigneeFilterValue = '' | 'none' | 'teamless'

/** 读回上次筛的派单维度；没存过 / 不是这两个值 / 读不出来一律 null */
export function readAssigneeFilter(key: string): 'none' | 'teamless' | null {
  try {
    const raw = localStorage.getItem(key)
    return raw === 'none' || raw === 'teamless' ? raw : null
  } catch {
    return null
  }
}

/** 写回：清空（'' / null / undefined / 非法值）即删 key */
export function saveAssigneeFilter(key: string, v: string | null | undefined): void {
  try {
    if (v === 'none' || v === 'teamless') localStorage.setItem(key, v)
    else localStorage.removeItem(key)
  } catch {
    // 隐私模式 / 配额满：写不进就算了，筛选本身不受影响
  }
}

/** 用白名单裁决：只认 none / teamless，认不上就丢弃并清 key（返回 '' = 不回填） */
export function resolveAssigneeFilter(key: string): AssigneeFilterValue {
  const v = readAssigneeFilter(key)
  if (v === null) {
    // 存了但不是白名单值：顺手清掉，免得每次刷新都读一遍脏值
    try {
      const raw = localStorage.getItem(key)
      if (raw !== null) saveAssigneeFilter(key, undefined)
    } catch {
      // 读不出来就不动
    }
    return ''
  }
  return v
}
