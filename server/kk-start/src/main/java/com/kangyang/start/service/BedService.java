package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Bed;
import com.kangyang.start.mapper.BedMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 床位。状态机很简单：IDLE（可分配）→ OCCUPIED（由入住流程写入）→ IDLE（退院/转床释放）。
 * 手工只能改 IDLE / MAINTENANCE，OCCUPIED 不允许手点——否则床位和档案会各说各话。
 *
 * <p>v3.5 起床位按**数据范围**收窄（与档案/任务同一套 {@code DataScope}）：床位是院区里的物理资源，
 * 一院区的管理员不该看到、更不该改二院区的床位。能否看全租户只取决于角色的 {@code data_scope_type=ALL}，
 * 不再靠「有 data.bed.manage 就豁免」——否则「院区管理员」这个角色永远只存在于名字里。
 * 床位/组织节点都先归到最近的 ORG/CAMPUS 再按 org id 精确比对（见 {@link CampusResolver}）。</p>
 */
@Service
public class BedService {

    private static final Set<String> MANUAL_STATUS = Set.of("IDLE", "MAINTENANCE");

    private final BedMapper bedMapper;
    private final DataScopeService scopeService;
    private final CampusResolver campusResolver;
    private final JdbcTemplate jdbc;

    public BedService(BedMapper bedMapper, DataScopeService scopeService,
                      CampusResolver campusResolver, JdbcTemplate jdbc) {
        this.bedMapper = bedMapper;
        this.scopeService = scopeService;
        this.campusResolver = campusResolver;
        this.jdbc = jdbc;
    }

    public PageResult<Bed> list(long page, long size, String status, String keyword) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        Page<Bed> req = new Page<>(p, s);
        LambdaQueryWrapper<Bed> w = new LambdaQueryWrapper<>();
        if (status != null && !status.isBlank()) {
            w.eq(Bed::getStatus, status.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            w.and(x -> x.like(Bed::getBedNo, kw).or().like(Bed::getRoomNo, kw));
        }
        applyScopeGuard(w);
        w.orderByAsc(Bed::getOrgId).orderByAsc(Bed::getBedNo);
        bedMapper.selectPage(req, w);
        fillOrgNames(req.getRecords());
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    public Bed get(long id) {
        Bed b = requireBed(id);
        ensureBedInScope(b);
        b.setOrgName(orgNameOfOrg(b.getOrgId()));
        return b;
    }

    @Transactional
    public Bed create(CreateCmd cmd) {
        if (cmd.orgId() == null || cmd.orgId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "orgId 不能为空");
        }
        campusResolver.ensureOrgInScope(cmd.orgId(), "该组织不属于你所在院区，不能在这里建床位");
        String bedNo = requireText(cmd.bedNo(), "bedNo", 1, 32);
        Bed b = new Bed();
        b.setTenantId(TenantContext.requireTenantId());
        b.setOrgId(cmd.orgId());
        b.setRoomNo(cmd.roomNo());
        b.setBedNo(bedNo);
        b.setBedType(cmd.bedType());
        b.setStatus("IDLE");
        b.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            bedMapper.insert(b);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID, "同一组织下床位号已存在：" + bedNo);
        }
        b.setOrgName(orgNameOfOrg(b.getOrgId()));
        return b;
    }

    @Transactional
    public Bed update(long id, UpdateCmd cmd) {
        Bed b = requireBed(id);
        ensureBedInScope(b);
        if (cmd.roomNo() != null) {
            b.setRoomNo(cmd.roomNo());
        }
        if (cmd.bedType() != null) {
            b.setBedType(cmd.bedType());
        }
        if (cmd.status() != null) {
            String st = cmd.status().trim();
            if (!MANUAL_STATUS.contains(st)) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "床位状态只能手工改为 IDLE 或 MAINTENANCE；OCCUPIED 由入住流程设置");
            }
            if ("OCCUPIED".equals(b.getStatus())) {
                throw new BizException(ErrorCode.PARAM_INVALID, "床位被占用中，先做转床或退院再改状态");
            }
            b.setStatus(st);
        }
        b.setUpdatedBy(TenantContext.currentUserIdOrZero());
        bedMapper.updateById(b);
        b.setOrgName(orgNameOfOrg(b.getOrgId()));
        return b;
    }

    /** 只有空闲床位能删；占用中删掉会让档案指向空床位 */
    @Transactional
    public void delete(long id) {
        Bed b = requireBed(id);
        ensureBedInScope(b);
        if ("OCCUPIED".equals(b.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "床位被占用中，不能删除");
        }
        bedMapper.deleteById(id);
    }

    public List<Bed> byIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return bedMapper.selectList(new LambdaQueryWrapper<Bed>().in(Bed::getId, ids));
    }

    Bed requireBed(long id) {
        Bed b = bedMapper.selectById(id);
        if (b == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "床位不存在：" + id);
        }
        return b;
    }

    // ---------------- 院区数据范围（v3.5） ----------------

    /**
     * 列表按范围收窄。做法：先算出「范围内院区」名下的床位 org 集合，再按 org_id 精确过滤；
     * 等价于「每张床位归到最近院区后比对」，但只扫一次、不逐行算。
     */
    private void applyScopeGuard(LambdaQueryWrapper<Bed> w) {
        DataScope scope = scopeService.current();
        if (scope.tenantWide() || scope.orgIds().isEmpty()) {
            return;
        }
        String ids = scope.orgIds().stream().filter(o -> o != null && o > 0)
                .map(String::valueOf).collect(Collectors.joining(","));
        if (ids.isEmpty()) {
            return;
        }
        w.apply("org_id in (select b4.org_id from beds b4 "
                + "join organizations bx on bx.tenant_id = b4.tenant_id and bx.id = b4.org_id "
                + "  and bx.deleted_at is null "
                + "where b4.tenant_id = {0} and b4.deleted_at is null and "
                + "(select o2.id from organizations o2 where o2.tenant_id = b4.tenant_id "
                + "  and o2.deleted_at is null and o2.type in ('ORG', 'CAMPUS') "
                + "  and bx.path like concat(o2.path, '%') "
                + "  order by length(o2.path) desc limit 1) in (" + ids + "))",
                TenantContext.requireTenantId());
    }

    /**
     * 单条床位的院区校验：跨院区一律 403（读和改都拦，改错院区床位是数据污染）。
     * v3.6 起对入住/转床开放：登记录入住时目标床位也要过这一关，否则院区管理员
     * 只要知道 bedId 就能把老人塞进别院区的床，把别院区的床位状态改脏。
     */
    public void ensureBedInScope(Bed b) {
        DataScope scope = scopeService.current();
        if (scope.tenantWide() || scope.orgIds().isEmpty()) {
            return;
        }
        Long campus = campusResolver.campusOfOrg(TenantContext.requireTenantId(), b.getOrgId());
        if (campus == null || !scope.allows(campus)) {
            throw new BizException(ErrorCode.FORBIDDEN, "该床位属于其他院区，不在你的数据范围");
        }
    }

    public void ensureBedInScope(long id) {
        ensureBedInScope(requireBed(id));
    }

    /** 批量补「床位 → 院区名」，避免列表逐行查库 */
    private void fillOrgNames(Collection<Bed> beds) {
        Map<Long, String> byOrg = new HashMap<>();
        for (Bed b : beds) {
            if (b.getOrgId() != null && !byOrg.containsKey(b.getOrgId())) {
                byOrg.put(b.getOrgId(), orgNameOfOrg(b.getOrgId()));
            }
        }
        for (Bed b : beds) {
            b.setOrgName(byOrg.get(b.getOrgId()));
        }
    }

    /** 组织名（展示用）：沿 path 取最近的机构/院区节点，避免显示「3 楼 302」而不是院区 */
    private String orgNameOfOrg(Long orgId) {
        if (orgId == null) {
            return null;
        }
        List<String> rows = jdbc.queryForList(
                "select (select o2.name from organizations o2 "
                        + "where o2.tenant_id = o.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and o.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as org_name "
                        + "from organizations o where o.tenant_id = ? and o.id = ? and o.deleted_at is null",
                String.class, TenantContext.requireTenantId(), orgId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String requireText(String v, String field, int min, int max) {
        if (v == null || v.isBlank()) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
        }
        String t = v.trim();
        if (t.length() < min || t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 长度需在 " + min + "–" + max);
        }
        return t;
    }

    public record CreateCmd(Long orgId, String roomNo, String bedNo, String bedType) {
    }

    public record UpdateCmd(String roomNo, String bedType, String status) {
    }
}
