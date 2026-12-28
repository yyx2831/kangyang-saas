/**
 * 批量派单「上次派给谁」的记忆（v5.46，v5.47 改成按院区各记一个）
 *
 *  护士长一天要派几十单，九成是派给同一个班组里的同一个人；每次开批量条都要重新
 *  点开下拉、输名字找一圈，这是纯摩擦。所以把「上一次成功派给的执行人」记在本地。
 *
 *  和班组记忆（v5.36）同一个口径：**记住的 id 必须回来用服务端目录核一遍**。
 *  执行人目录会变——账号停用、权限被收回、院里换了人——核不上就丢弃并清 key，
 *  否则会拿一个已经不存在的 id 去预填下拉，看着像「下拉坏了」。
 *
 *  只记 id，不记名字：名字要用当前目录现拼，否则改名之后显示的还是旧名。
 *  目录本身拉失败（空数组）时**不动**记忆值——那不是「人没了」，是「这次没问到」。
 *
 *  v5.47：一个值不够用。本院区派王护理、二院区派李护理，记一个值会互相覆盖，
 *  每换院区都得改回来。改成 `{ bucket: id }` 的小映射，bucket 就是当前院区筛选：
 *  `"all"`（全部院区）/ `"0"`（公共池）/ `"1"` `"4"`（具体院区）。
 *  一个 bucket 只留最后一次成功的那个，不记人名单。
 */

export const BULK_ASSIGNEE_KEY = 'ky_bulk_assignee_pc'

export type AssigneePrefMap = Record<string, number>

/** 记忆桶：全部院区用 'all'，其余用院区 id 的字符串（0 = 公共池） */
export function bucketKey(orgId: number | undefined | null): string {
  return orgId === undefined || orgId === null ? 'all' : String(orgId)
}

function isPosInt(v: unknown): v is number {
  return typeof v === 'number' && Number.isInteger(v) && v > 0
}

/** 读回整张表；v5.46 的单值格式（"13"）按「全部院区」迁移过来；坏数据一律当空表 */
export function readAssigneePrefs(): AssigneePrefMap {
  try {
    const raw = localStorage.getItem(BULK_ASSIGNEE_KEY)
    if (!raw) return {}
    const t = raw.trim()
    if (!t) return {}
    if (t.startsWith('{')) {
      const o = JSON.parse(t) as Record<string, unknown>
      const out: AssigneePrefMap = {}
      for (const k of Object.keys(o)) {
        const n = Number(o[k])
        if (isPosInt(n)) out[k] = n
      }
      return out
    }
    const n = Number(t)
    return isPosInt(n) ? { all: n } : {}
  } catch {
    return {}
  }
}

/** 写回：空表即删 key（不落 `{}`，免得下次读到还要多判一次「这算不算有值」） */
export function writeAssigneePrefs(prefs: AssigneePrefMap): void {
  try {
    const keys = Object.keys(prefs)
    if (!keys.length) localStorage.removeItem(BULK_ASSIGNEE_KEY)
    else localStorage.setItem(BULK_ASSIGNEE_KEY, JSON.stringify(prefs))
  } catch {
    // 隐私模式 / 配额满：写不进就算了，派单本身不受影响
  }
}

/**
 * 用服务端执行人目录裁决整张表：桶里那个 id 目录没了就删掉这个桶。
 * 目录是空数组时**原样返回**——那不是「人没了」，是「这次没问到」。
 */
export function pruneAssigneePrefs(prefs: AssigneePrefMap, ids: number[]): AssigneePrefMap {
  if (!ids.length) return prefs
  const out: AssigneePrefMap = {}
  for (const k of Object.keys(prefs)) {
    if (ids.includes(prefs[k])) out[k] = prefs[k]
  }
  return out
}

/** 记一次成功的派单：返回新表（不改入参） */
export function withAssigneePref(
  prefs: AssigneePrefMap,
  bucket: string,
  id: number | undefined | null,
): AssigneePrefMap {
  const out: AssigneePrefMap = { ...prefs }
  if (isPosInt(id)) out[bucket] = id
  else delete out[bucket]
  return out
}
