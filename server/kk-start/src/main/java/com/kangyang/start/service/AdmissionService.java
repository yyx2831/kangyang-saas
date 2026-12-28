package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.Admission;
import com.kangyang.start.entity.Bed;
import com.kangyang.start.entity.ElderlyProfile;
import com.kangyang.start.mapper.AdmissionMapper;
import com.kangyang.start.mapper.BedMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 入住 / 转床 / 暂离 / 退院。admissions 只记流水，档案状态与床位状态在这里一处收敛：
 * 入住 → 床位 OCCUPIED、档案 IN_CARE + current_bed_id；退院 → 床位 IDLE、档案 LEFT + 清空床位。
 * 一旦两处不一致，档案页和床位页就会对不上，所以联动只允许走这里。
 *
 * <p>v3.6 起加**院区范围**：v3.5 只收了床位管理（列表/改/删/建），入住这条写路径是漏的——
 * 院区管理员只要知道 elderId、bedId，就能把别院区的老人转走、把老人塞进别院区的床。
 * 判定口径与床位一致：**不因「有 data.bed.manage」豁免**，只看 `data_scope_type`；
 * 老人按其当前床位归院区，无床位（新入院 / 已退院）按租户公共池放行；目标床位必须在范围，
 * 因此**跨院区转床默认禁止**，机构管理员（ALL）不受限。</p>
 */
@Service
public class AdmissionService {

    private final AdmissionMapper admissionMapper;
    private final BedMapper bedMapper;
    private final ElderService elderService;
    private final BedService bedService;
    private final DataScopeService scopeService;
    private final CampusResolver campusResolver;

    public AdmissionService(AdmissionMapper admissionMapper, BedMapper bedMapper,
                            ElderService elderService, BedService bedService,
                            DataScopeService scopeService, CampusResolver campusResolver) {
        this.admissionMapper = admissionMapper;
        this.bedMapper = bedMapper;
        this.elderService = elderService;
        this.bedService = bedService;
        this.scopeService = scopeService;
        this.campusResolver = campusResolver;
    }

    public List<Admission> listByElder(long elderId) {
        ElderlyProfile e = elderService.requireElder(elderId);
        ensureElderInScope(e);
        return admissionMapper.selectList(new LambdaQueryWrapper<Admission>()
                .eq(Admission::getElderId, elderId)
                .orderByDesc(Admission::getOperatedAt)
                .orderByDesc(Admission::getId));
    }

    @Transactional
    public Admission admit(long elderId, long toBedId, String reason) {
        ElderlyProfile e = elderService.requireElder(elderId);
        ensureElderInScope(e);
        if ("DECEASED".equals(e.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "已身故档案不能办理入住");
        }
        if (e.getCurrentBedId() != null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该老人已在住（床位 " + e.getCurrentBedId() + "），转床请走转床操作");
        }
        bedService.ensureBedInScope(toBedId);
        Bed bed = bedService.requireBed(toBedId);
        if (!"IDLE".equals(bed.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "床位不是空闲状态：" + bed.getStatus());
        }
        occupy(bed);
        elderService.patchStayState(elderId, "IN_CARE", toBedId, LocalDateTime.now(), null);
        followCampus(elderId, toBedId);
        return record(elderId, "ADMISSION", null, toBedId, reason);
    }

    @Transactional
    public Admission transfer(long elderId, long toBedId, String reason) {
        ElderlyProfile e = elderService.requireElder(elderId);
        ensureElderInScope(e);
        Long fromId = e.getCurrentBedId();
        if (fromId == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该老人当前没有床位，转床前先办理入住");
        }
        if (fromId == toBedId) {
            throw new BizException(ErrorCode.PARAM_INVALID, "目标床位就是当前床位");
        }
        bedService.ensureBedInScope(toBedId);
        Bed to = bedService.requireBed(toBedId);
        if (!"IDLE".equals(to.getStatus())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "目标床位不是空闲状态：" + to.getStatus());
        }
        Bed from = bedService.requireBed(fromId);
        release(from);
        occupy(to);
        elderService.patchStayState(elderId, null, toBedId, null, null);
        followCampus(elderId, toBedId);
        return record(elderId, "TRANSFER", fromId, toBedId, reason);
    }

    /** 暂离（外出就医等）：床位继续占着，档案状态不变 */
    @Transactional
    public Admission leave(long elderId, String reason) {
        ElderlyProfile e = elderService.requireElder(elderId);
        ensureElderInScope(e);
        Long fromId = e.getCurrentBedId();
        if (fromId == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该老人当前没有床位，无法办理暂离");
        }
        return record(elderId, "LEAVE", fromId, null, reason);
    }

    @Transactional
    public Admission discharge(long elderId, String reason) {
        ElderlyProfile e = elderService.requireElder(elderId);
        ensureElderInScope(e);
        Long fromId = e.getCurrentBedId();
        if (fromId == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该老人当前没有床位，无法办理退院");
        }
        release(bedService.requireBed(fromId));
        elderService.patchStayState(elderId, "LEFT", null, null, LocalDateTime.now());
        return record(elderId, "DISCHARGE", fromId, null, reason);
    }

    /**
     * 老人是否在可见院区：v3.8 起按档案归属（org_id 优先、床位推导兜底）判定，与档案读路径同一口径。
     * 归属为空按公共池放行（新入院、刚建档、存量未回填且无床位）。
     * 这里**不看 data.elder.manage**——入住动作的权限点是 data.bed.manage，
     * 若沿用档案侧「有 manage 豁免」的口径，院区管理员只要同时有档案权限就能越院区搬人。
     */
    private void ensureElderInScope(ElderlyProfile e) {
        DataScope scope = scopeService.current();
        if (scope.tenantWide()) {
            return;
        }
        Long campus = elderService.orgIdOf(e);
        if (campus == null) {
            return;
        }
        if (!scope.allows(campus)) {
            throw new BizException(ErrorCode.FORBIDDEN, "该长者档案属于其他院区，不在你的数据范围");
        }
    }

    /** 入住/转床后把档案归属改写到目标床位院区；床位院区解析不到时保持原值，不把归属抹成公共池 */
    private void followCampus(long elderId, long toBedId) {
        Long campus = campusResolver.campusOfBed(TenantContext.requireTenantId(), toBedId);
        if (campus != null) {
            elderService.patchOrgId(elderId, campus);
        }
    }

    private void occupy(Bed bed) {
        bed.setStatus("OCCUPIED");
        bed.setUpdatedBy(TenantContext.currentUserIdOrZero());
        bedMapper.updateById(bed);
    }

    private void release(Bed bed) {
        bed.setStatus("IDLE");
        bed.setUpdatedBy(TenantContext.currentUserIdOrZero());
        bedMapper.updateById(bed);
    }

    private Admission record(long elderId, String type, Long fromBedId, Long toBedId, String reason) {
        Admission a = new Admission();
        a.setTenantId(TenantContext.requireTenantId());
        a.setElderId(elderId);
        a.setType(type);
        a.setFromBedId(fromBedId);
        a.setToBedId(toBedId);
        a.setReason(reason);
        a.setStatus("DONE");
        a.setOperatorId(TenantContext.currentUserIdOrZero());
        a.setOperatedAt(LocalDateTime.now());
        a.setCreatedBy(TenantContext.currentUserIdOrZero());
        admissionMapper.insert(a);
        return a;
    }
}
