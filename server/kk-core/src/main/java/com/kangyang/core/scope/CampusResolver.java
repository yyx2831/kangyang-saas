package com.kangyang.core.scope;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 「组织 → 院区」归并 + 数据范围判定（床位、报表等「挂在物理节点上」的数据用）。
 *
 * <p>{@code beds.org_id} 可能指向楼层/房间，判定时必须先沿 {@code organizations.path}
 * 向上取最近的 {@code ORG}/{@code CAMPUS} 节点（见 {@link DataScope} 的约定），
 * 再与范围内的组织 id 精确比对；**不做 path 前缀放行**（绑机构根的账号会顺带看到其下所有院区）。</p>
 *
 * <p>与 {@code ElderService#orgIdOfBed} 同一口径；那边的实现写在服务里，本类把它抽出来给多个调用方复用。</p>
 */
@Component
public class CampusResolver {

    private final JdbcTemplate jdbc;
    private final DataScopeService scopeService;

    public CampusResolver(JdbcTemplate jdbc, DataScopeService scopeService) {
        this.jdbc = jdbc;
        this.scopeService = scopeService;
    }

    /** 组织 id 归到最近的机构/院区节点；节点本身不可见或不存在时返回 null */
    public Long campusOfOrg(long tenantId, Long orgId) {
        if (orgId == null) {
            return null;
        }
        List<Long> rows = jdbc.queryForList(
                "select (select o2.id from organizations o2 "
                        + "where o2.tenant_id = o.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and o.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id "
                        + "from organizations o where o.tenant_id = ? and o.id = ? and o.deleted_at is null",
                Long.class, tenantId, orgId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 床位 id 归到最近的机构/院区节点 */
    public Long campusOfBed(long tenantId, Long bedId) {
        if (bedId == null) {
            return null;
        }
        List<Long> rows = jdbc.queryForList(
                "select (select o2.id from organizations o2 "
                        + "where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ob.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as campus_id "
                        + "from beds b join organizations ob on ob.tenant_id = b.tenant_id and ob.id = b.org_id "
                        + "where b.tenant_id = ? and b.id = ? and b.deleted_at is null",
                Long.class, tenantId, bedId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 当前账号能不能看到某个组织（按归并后的院区 id 判定；查不到组织的 id 一律不放行） */
    public boolean allowsOrg(Long orgId) {
        if (orgId == null) {
            return false;
        }
        Long tenantId = TenantContext.requireTenantId();
        Long campus = campusOfOrg(tenantId, orgId);
        if (campus == null) {
            return false;
        }
        return scopeService.current().allows(campus);
    }

    /** 写操作闸门：不在范围内直接 403（话术带上业务含义，前端能直接展示） */
    public void ensureOrgInScope(Long orgId, String message) {
        if (!allowsOrg(orgId)) {
            throw new BizException(ErrorCode.FORBIDDEN, message);
        }
    }
}
