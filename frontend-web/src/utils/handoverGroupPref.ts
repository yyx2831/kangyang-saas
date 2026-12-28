/**
 * 交接班小结「上次看的是哪个维度」的本地记忆（v5.30）。
 *
 * 为什么单独放一个文件：PC（照护执行页）和移动端（护理工作台）是两块界面、两套使用场景，
 * 护士长在电脑上习惯看「按院区」，护理员在手机上习惯看「按班次」，共用一个 key 就会互相踩。
 * 所以两个 key 分仓，函数只做「读一个、写一个」，读不到 / 写不进（隐私模式、禁用存储）都退回默认 `slot`。
 * v5.31 多一个合法值 `team`（按班组）：值域仍收死，只认这三个里的两个非默认值，别把脏值透到接口。
 */
export const HANDOVER_GROUP_PC_KEY = 'ky_handover_group_pc'
export const HANDOVER_GROUP_M_KEY = 'ky_handover_group_m'

export type HandoverGroup = 'slot' | 'org' | 'team'

/** 只认 `org` / `team` 这两个值，其它（没存过、被改过、读不出来）一律回 `slot` */
export function readHandoverGroup(key: string): HandoverGroup {
  try {
    const v = localStorage.getItem(key)
    return v === 'org' || v === 'team' ? v : 'slot'
  } catch {
    return 'slot'
  }
}

export function saveHandoverGroup(key: string, group: HandoverGroup) {
  try {
    localStorage.setItem(key, group)
  } catch {
    // 存储不可用就算了：只是下次进来回到默认「按班次」，不弹错、不阻塞
  }
}
