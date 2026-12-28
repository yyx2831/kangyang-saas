package com.kangyang.core.scope;

import java.util.Set;

/**
 * 某一账号在当前租户内的数据范围（行级，组织维度）。
 *
 * <p>口径依据方案 §4.4：由角色 {@code data_scope_type} 决定拼接方式，多角色取并集；
 * {@code ALL} 命中即整租户可见（{@code tenantWide=true}）。</p>
 *
 * <p>{@code orgIds} 是「可定位到的院区集合」。为空且非 {@code tenantWide} 时有两种含义，
 * 调用方按 {@code types} 区分：{@code CUSTOM} 明细漏配 → 真的什么都看不到（只有公共池）；
 * 其它（{@code org_id = 0} 的全局语境）→ 已退化为 {@code tenantWide}，不会停在这里。
 * 这是 v3.7 定下的口径：漏配明细不许静默放大成全量。</p>
 *
 * <p>判定一律按组织 id 精确比对，与任务侧口径一致，不做路径前缀匹配：
 * 数据挂在「楼层/房间」等下级节点上时（如 {@code beds.org_id}），由调用方先把该节点
 * 向上归到最近的 {@code ORG}/{@code CAMPUS} 节点再取 id（见 ElderService#orgIdOfBed）。
 * 若直接用路径前缀，绑在机构根节点的账号会把其下所有子院区一并放行，父子不隔离。</p>
 *
 * <p>{@code allows(null)} 恒为真：未指定院区的数据视为「租户公共池」。</p>
 */
public record DataScope(Set<String> types, Set<Long> orgIds, boolean tenantWide) {

    /** 整租户可见（ALL 命中，或账号没绑定组织时的兼容口径） */
    public static DataScope tenantLevel() {
        return new DataScope(Set.of("ALL"), Set.of(), true);
    }

    /** 该组织下的数据当前账号能不能看到（orgId 为空 = 租户公共池，放行） */
    public boolean allows(Long orgId) {
        return tenantWide || orgId == null || orgIds.contains(orgId);
    }

    @Override
    public String toString() {
        return "DataScope{types=" + types + ", orgIds=" + orgIds + ", tenantWide=" + tenantWide + '}';
    }
}
