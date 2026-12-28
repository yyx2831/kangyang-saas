package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.kangyang.core.crypto.FieldCipher;
import com.kangyang.core.crypto.Masks;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.CampusResolver;
import com.kangyang.core.scope.DataScope;
import com.kangyang.core.scope.DataScopeService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.ElderContact;
import com.kangyang.start.entity.ElderlyProfile;
import com.kangyang.start.mapper.ElderContactMapper;
import com.kangyang.start.mapper.ElderlyProfileMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 长者档案 + 紧急联系人。
 * <p>
 * 敏感字段（身份证、手机号）落库前用 FieldCipher 加密，响应只出脱敏值；
 * 编辑时传 null 表示"不改"，避免把掩码当新值写回去。
 */
@Service
public class ElderService {

    private static final Set<String> GENDERS = Set.of("MALE", "FEMALE", "UNKNOWN");
    private static final Set<String> STATUSES = Set.of("IN_CARE", "LEFT", "DECEASED");
    private static final Set<String> CARE_LEVELS = Set.of("自理", "半失能", "失能", "特级");

    /** 档案管理权限点：持有它的人（机构管理员/护士长）读档案不受院区收窄，与照护任务的口径一致 */
    private static final String P_MANAGE = "data.elder.manage";
    /** 在住档案的归属随床位走：单条 PATCH 与批量置公共池共用同一句，改话术只改这里 */
    private static final String MSG_STAY_LOCKED = "该档案在住，归属随床位走：请先转床或退院再改归属";

    private final ElderlyProfileMapper elderMapper;
    private final ElderContactMapper contactMapper;
    private final ObjectMapper json;
    private final FieldCipher cipher;
    private final JdbcTemplate jdbc;
    private final DataScopeService scopeService;
    private final CampusResolver campusResolver;

    public ElderService(ElderlyProfileMapper elderMapper, ElderContactMapper contactMapper,
                        ObjectMapper json, FieldCipher cipher, JdbcTemplate jdbc,
                        DataScopeService scopeService, CampusResolver campusResolver) {
        this.elderMapper = elderMapper;
        this.contactMapper = contactMapper;
        this.json = json;
        this.cipher = cipher;
        this.jdbc = jdbc;
        this.scopeService = scopeService;
        this.campusResolver = campusResolver;
    }

    // ---------------- 档案 ----------------

    public PageResult<ElderVO> list(long page, long size, String keyword, String status) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        Page<ElderlyProfile> req = new Page<>(p, s);
        LambdaQueryWrapper<ElderlyProfile> w = elderCond(keyword, status);
        w.orderByDesc(ElderlyProfile::getId);
        elderMapper.selectPage(req, w);
        List<ElderlyProfile> records = req.getRecords();
        Map<Long, String> orgNames = orgNamesByIds(records);
        Map<Long, String> bedOrgs = bedOrgNames(records);
        List<ElderVO> rows = records.stream()
                .map(x -> toVo(x, orgNameOf(x, orgNames, bedOrgs))).toList();
        return new PageResult<>(req.getTotal(), p, s, rows);
    }

    /**
     * 档案列表与导出**共用同一份筛选条件**（v4.9）：两边各拼一次迟早漂移，
     * 最后账面对不上——"页面看到 N 条、导出只有 M 条"是最难查的那类问题。
     */
    private LambdaQueryWrapper<ElderlyProfile> elderCond(String keyword, String status) {
        LambdaQueryWrapper<ElderlyProfile> w = new LambdaQueryWrapper<>();
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            // 手机号存的是密文，like 匹配不到明文；按姓名与院内编号搜
            w.and(x -> x.like(ElderlyProfile::getName, kw)
                    .or().like(ElderlyProfile::getElderNo, kw));
        }
        if (status != null && !status.isBlank()) {
            w.eq(ElderlyProfile::getStatus, status.trim());
        }
        applyScopeGuard(w);
        return w;
    }

    // ---------------- 批量导出与置回公共池（v4.9） ----------------

    /** 单次导出硬上限：再多请收窄条件分批导 */
    public static final int EXPORT_MAX = 2000;

    /** 单次批量置公共池上限 */
    public static final int BULK_MAX = 200;

    /**
     * 档案导出。刻意**要求 data.elder.manage**（比列表的 anyOf 更严）：列表是逐页翻，
     * 导出是一次性把整表拿走，护理员执行侧不该有这个口子。
     * 身份证与手机号**一律不导**：它们只做页面掩码展示，不随导出扩散。
     */
    public CsvSheet eldersCsv(String keyword, String status) {
        // 总数与行分开查：条件对象带 limit 后不能再拿来 count
        long total = elderMapper.selectCount(elderCond(keyword, status));
        LambdaQueryWrapper<ElderlyProfile> w = elderCond(keyword, status);
        w.orderByDesc(ElderlyProfile::getId);
        w.last("limit " + EXPORT_MAX);
        List<ElderlyProfile> records = elderMapper.selectList(w);
        Map<Long, String> orgNames = orgNamesByIds(records);
        Map<Long, String> bedOrgs = bedOrgNames(records);
        StringBuilder sb = new StringBuilder();
        sb.append("ID,院内编号,姓名,性别,出生日期,年龄,状态,护理等级,归属院区,当前床位ID,入住时间,建档时间\n");
        for (ElderlyProfile p : records) {
            sb.append(csvCell(p.getId())).append(',')
                    .append(csvCell(p.getElderNo())).append(',')
                    .append(csvCell(p.getName())).append(',')
                    .append(csvCell(genderText(p.getGender()))).append(',')
                    .append(csvCell(p.getBirthDate())).append(',')
                    .append(csvCell(ageText(p.getBirthDate()))).append(',')
                    .append(csvCell(statusText(p.getStatus()))).append(',')
                    .append(csvCell(p.getCareLevel())).append(',')
                    .append(csvCell(poolName(orgNameOf(p, orgNames, bedOrgs)))).append(',')
                    .append(csvCell(p.getCurrentBedId())).append(',')
                    .append(csvCell(fmtTime(p.getAdmittedAt()))).append(',')
                    .append(csvCell(fmtTime(p.getCreatedAt()))).append('\n');
        }
        sb.append("# 筛选条件：").append(describeFilter(keyword, status)).append('\n');
        sb.append("# 匹配共 ").append(total).append(" 条，按 id 倒序导出 ").append(records.size()).append(" 条");
        if (total > records.size()) {
            sb.append("（已截断：单次上限 ").append(EXPORT_MAX).append(" 条，请收窄条件后分批导出）");
        }
        sb.append('\n');
        sb.append("# 状态口径：在住 / 离院 / 身故；归属院区写「公共池」表示未归属院区（org_id 为空）\n");
        sb.append("# 不含身份证与手机号：敏感字段只做页面掩码展示，不随导出扩散\n");
        return new CsvSheet(sb.toString(), records.size());
    }

    /** 导出文件名：租户 + 状态档 + 分钟时间戳，分批导时不会互相覆盖 */
    public String exportFileName(String status) {
        String s = (status == null || status.isBlank()) ? "all" : status.trim().toLowerCase();
        return "elders-" + TenantContext.requireTenantId() + "-" + s + "-"
                + LocalDateTime.now().format(TS_MINUTE) + ".csv";
    }

    /**
     * 批量置回公共池（org_id = null）。语义与单条 PATCH 的 {@code orgId = 0} 同一份：
     * 在住档案归属随床位走；本来就在公共池不算失败（计入 skipped 并继续）。
     * 整批**全或无**——批量"成功一半"是最难核对的账，宁可整批退回让人收窄选择。
     */
    @Transactional
    public BulkPoolResult bulkToPool(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_INVALID, "ids 不能为空");
        }
        if (ids.size() > BULK_MAX) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "单次最多 " + BULK_MAX + " 条（本次 " + ids.size() + " 条）");
        }
        List<Long> uniq = new ArrayList<>();
        for (Long id : ids) {
            if (id == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, "ids 不能含空值");
            }
            if (!uniq.contains(id)) {
                uniq.add(id);
            }
        }
        List<ElderlyProfile> rows = new ArrayList<>();
        for (Long id : uniq) {
            rows.add(requireElder(id));
        }
        // 先整批校验完再写：出错时库还没动，报错信息也指名是哪一条
        for (ElderlyProfile p : rows) {
            ensureInScope(p);
            if (p.getCurrentBedId() != null) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "档案 #" + p.getId() + "（" + p.getName() + "）" + MSG_STAY_LOCKED);
            }
        }
        int cleared = 0;
        int skipped = 0;
        for (ElderlyProfile p : rows) {
            if (p.getOrgId() == null) {
                skipped++;
                continue;
            }
            clearToPool(p.getId());
            cleared++;
        }
        return new BulkPoolResult(uniq.size(), cleared, skipped);
    }

    /** 置回公共池的唯一写口：单条 PATCH 的 0 分支与批量共用，避免两处各写一份 null */
    public void clearToPool(long elderId) {
        patchOrgId(elderId, null);
    }

    private static final DateTimeFormatter TS_MINUTE = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    /** CSV 单元格：逗号 / 双引号 / 换行才加引号，内部引号翻倍 */
    private static String csvCell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        if (s.isEmpty()) {
            return "";
        }
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static String genderText(String g) {
        if (g == null) {
            return "";
        }
        return switch (g) {
            case "MALE" -> "男";
            case "FEMALE" -> "女";
            case "UNKNOWN" -> "未知";
            default -> g;
        };
    }

    private static String statusText(String s) {
        if (s == null) {
            return "";
        }
        return switch (s) {
            case "IN_CARE" -> "在住";
            case "LEFT" -> "离院";
            case "DECEASED" -> "身故";
            default -> s;
        };
    }

    private static String ageText(LocalDate birth) {
        return birth == null ? "" : String.valueOf(Period.between(birth, LocalDate.now()).getYears());
    }

    private static String fmtTime(LocalDateTime t) {
        return t == null ? "" : t.toLocalDate() + " " + String.format("%02d:%02d", t.getHour(), t.getMinute());
    }

    /** 归属列的空值统一写「公共池」，与页面表格一致（页面也是这个字面） */
    private static String poolName(String orgName) {
        return (orgName == null || orgName.isBlank()) ? "公共池" : orgName;
    }

    private static String describeFilter(String keyword, String status) {
        String kw = (keyword == null || keyword.isBlank()) ? "全部" : keyword.trim();
        String st = (status == null || status.isBlank()) ? "全部" : statusText(status.trim());
        return "keyword=" + kw + "；status=" + st;
    }

    public ElderVO get(long id) {
        ElderlyProfile p = requireElder(id);
        ensureInScope(p);
        return toVo(p, orgNameOf(p));
    }

    @Transactional
    public ElderVO create(CreateCmd cmd) {
        String elderNo = requireText(cmd.elderNo(), "elderNo", 1, 64);
        String name = requireText(cmd.name(), "name", 1, 64);
        ElderlyProfile p = new ElderlyProfile();
        p.setTenantId(TenantContext.requireTenantId());
        p.setElderNo(elderNo);
        p.setName(name);
        p.setGender(checkEnum(cmd.gender(), GENDERS, "gender", "UNKNOWN"));
        p.setBirthDate(checkBirth(cmd.birthDate()));
        applySensitive(p, cmd.idCard(), cmd.phone());
        p.setAddress(cmd.address());
        p.setBloodType(cmd.bloodType());
        p.setAllergies(jsonText(cmd.allergies(), "allergies"));
        p.setMedicalHistory(jsonText(cmd.medicalHistory(), "medicalHistory"));
        p.setChronicDiseases(jsonText(cmd.chronicDiseases(), "chronicDiseases"));
        p.setStatus(checkEnum(cmd.status(), STATUSES, "status", "IN_CARE"));
        p.setCareLevel(checkEnum(cmd.careLevel(), CARE_LEVELS, "careLevel", null));
        p.setOrgId(resolveCreateOrg(cmd.orgId()));
        p.setRemark(cmd.remark());
        p.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            elderMapper.insert(p);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID, "院内编号已存在：" + elderNo);
        }
        return toVo(p, orgNameOf(p));
    }

    @Transactional
    public ElderVO update(long id, UpdateCmd cmd) {
        ElderlyProfile p = requireElder(id);
        ensureInScope(p);
        if (cmd.name() != null) {
            p.setName(requireText(cmd.name(), "name", 1, 64));
        }
        if (cmd.gender() != null) {
            p.setGender(checkEnum(cmd.gender(), GENDERS, "gender", null));
        }
        if (cmd.birthDate() != null) {
            p.setBirthDate(checkBirth(cmd.birthDate()));
        }
        if (cmd.idCard() != null || cmd.phone() != null) {
            applySensitive(p, cmd.idCard(), cmd.phone());
        }
        if (cmd.address() != null) {
            p.setAddress(cmd.address());
        }
        if (cmd.bloodType() != null) {
            p.setBloodType(cmd.bloodType());
        }
        if (cmd.allergies() != null) {
            p.setAllergies(jsonText(cmd.allergies(), "allergies"));
        }
        if (cmd.medicalHistory() != null) {
            p.setMedicalHistory(jsonText(cmd.medicalHistory(), "medicalHistory"));
        }
        if (cmd.chronicDiseases() != null) {
            p.setChronicDiseases(jsonText(cmd.chronicDiseases(), "chronicDiseases"));
        }
        if (cmd.status() != null) {
            p.setStatus(checkEnum(cmd.status(), STATUSES, "status", null));
        }
        if (cmd.careLevel() != null) {
            p.setCareLevel(checkEnum(cmd.careLevel(), CARE_LEVELS, "careLevel", null));
        }
        if (cmd.remark() != null) {
            p.setRemark(cmd.remark());
        }
        if (cmd.orgId() != null) {
            applyOrgChange(p, cmd.orgId());
        }
        p.setUpdatedBy(TenantContext.currentUserIdOrZero());
        elderMapper.updateById(p);
        return toVo(p, orgNameOf(p));
    }

    /** 逻辑删除；联系人跟着逻辑删除，否则会留一批指向"不存在的老人"的联系人 */
    @Transactional
    public void delete(long id) {
        ElderlyProfile p = requireElder(id);
        ensureInScope(p);
        elderMapper.deleteById(id);
        jdbc.update("update elder_contacts set deleted_at = now(3) where tenant_id = ? and elder_id = ? and deleted_at is null",
                TenantContext.requireTenantId(), id);
    }

    public ElderlyProfile requireElder(long id) {
        ElderlyProfile p = elderMapper.selectById(id);
        if (p == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "老人档案不存在：" + id);
        }
        return p;
    }

    /**
     * 入住流程改档案状态时用。必须走 UpdateWrapper：updateById 会跳过 null 字段，
     * 而"退院清空床位"恰恰要写 current_bed_id = null，用实体更新会静默失败。
     */
    public void patchStayState(long elderId, String status, Long currentBedId,
                               LocalDateTime admittedAt, LocalDateTime dischargedAt) {
        requireElder(elderId);
        LambdaUpdateWrapper<ElderlyProfile> uw = new LambdaUpdateWrapper<ElderlyProfile>()
                .eq(ElderlyProfile::getId, elderId)
                .set(ElderlyProfile::getCurrentBedId, currentBedId)
                .set(ElderlyProfile::getUpdatedBy, TenantContext.currentUserIdOrZero());
        if (status != null) {
            uw.set(ElderlyProfile::getStatus, status);
        }
        if (admittedAt != null) {
            uw.set(ElderlyProfile::getAdmittedAt, admittedAt);
        }
        if (dischargedAt != null) {
            uw.set(ElderlyProfile::getDischargedAt, dischargedAt);
        }
        elderMapper.update(null, uw);
    }

    /**
     * 入住/转床时把档案归属改写成目标床位的院区（v3.8）。
     * 退院**不清空**：人离院但档案仍归原院区，本院区要能查历史与报表；清空后档案会退化成全院可见的公共池。
     */
    public void patchOrgId(long elderId, Long orgId) {
        elderMapper.update(null, new LambdaUpdateWrapper<ElderlyProfile>()
                .eq(ElderlyProfile::getId, elderId)
                .set(ElderlyProfile::getOrgId, orgId)
                .set(ElderlyProfile::getUpdatedBy, TenantContext.currentUserIdOrZero()));
    }

    // ---------------- 联系人 ----------------

    public List<ContactVO> contactsOf(long elderId) {
        ElderlyProfile p = requireElder(elderId);
        ensureInScope(p);
        List<ElderContact> rows = contactMapper.selectList(new LambdaQueryWrapper<ElderContact>()
                .eq(ElderContact::getElderId, elderId)
                .orderByDesc(ElderContact::getIsEmergency)
                .orderByAsc(ElderContact::getPriority)
                .orderByAsc(ElderContact::getId));
        return rows.stream().map(this::toContactVo).toList();
    }

    @Transactional
    public ContactVO createContact(long elderId, ContactCmd cmd) {
        requireElder(elderId);
        ElderContact c = new ElderContact();
        c.setTenantId(TenantContext.requireTenantId());
        c.setElderId(elderId);
        c.setName(requireText(cmd.name(), "name", 1, 64));
        c.setRelation(cmd.relation());
        if (cmd.phone() != null && !cmd.phone().isBlank()) {
            c.setPhone(cipher.encrypt(cmd.phone().trim()));
        }
        c.setIsEmergency(cmd.isEmergency() == null ? 0 : checkFlag(cmd.isEmergency(), "isEmergency"));
        c.setPriority(cmd.priority() == null ? 0 : cmd.priority());
        contactMapper.insert(c);
        return toContactVo(c);
    }

    @Transactional
    public ContactVO updateContact(long elderId, long contactId, ContactCmd cmd) {
        requireElder(elderId);
        ElderContact c = requireContact(elderId, contactId);
        if (cmd.name() != null) {
            c.setName(requireText(cmd.name(), "name", 1, 64));
        }
        if (cmd.relation() != null) {
            c.setRelation(cmd.relation());
        }
        if (cmd.phone() != null) {
            c.setPhone(cmd.phone().isBlank() ? null : cipher.encrypt(cmd.phone().trim()));
        }
        if (cmd.isEmergency() != null) {
            c.setIsEmergency(checkFlag(cmd.isEmergency(), "isEmergency"));
        }
        if (cmd.priority() != null) {
            c.setPriority(cmd.priority());
        }
        contactMapper.updateById(c);
        return toContactVo(c);
    }

    @Transactional
    public void deleteContact(long elderId, long contactId) {
        requireElder(elderId);
        requireContact(elderId, contactId);
        contactMapper.deleteById(contactId);
    }

    private ElderContact requireContact(long elderId, long contactId) {
        ElderContact c = contactMapper.selectById(contactId);
        if (c == null || !Objects.equals(c.getElderId(), elderId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "联系人不存在：" + contactId);
        }
        return c;
    }

    // ---------------- 转换与校验 ----------------

    private ElderVO toVo(ElderlyProfile p, String orgName) {
        String plainPhone = null;
        String plainIdCard = null;
        try {
            plainPhone = cipher.decrypt(p.getPhone());
            plainIdCard = cipher.decrypt(p.getIdCard());
        } catch (IllegalStateException ignore) {
            // 密钥不匹配时宁可展示空掩码，也不要抛 500 把整页列表拖垮
        }
        String idMask = p.getIdCardMask() != null ? p.getIdCardMask() : Masks.idCard(plainIdCard);
        Integer age = p.getBirthDate() == null ? null
                : Period.between(p.getBirthDate(), LocalDate.now()).getYears();
        return new ElderVO(p.getId(), p.getElderNo(), p.getName(), p.getGender(), p.getBirthDate(), age,
                idMask, Masks.phone(plainPhone), p.getAddress(), p.getBloodType(),
                jsonTree(p.getAllergies()), jsonTree(p.getMedicalHistory()), jsonTree(p.getChronicDiseases()),
                p.getStatus(), p.getCurrentBedId(), p.getOrgId(), orgName, p.getCareLevel(),
                p.getAdmittedAt(), p.getDischargedAt(), p.getRemark(), p.getCreatedAt());
    }

    // ---------------- 归属与院区数据范围（执行侧） ----------------

    /**
     * 档案归属的院区节点 id：{@code org_id} 优先；为空时按当前床位推导（V5 未回填的存量兜底）；
     * 两者都空 = 租户公共池（返回 null，{@link DataScope#allows} 对 null 放行）。
     * 入住/转床时由 AdmissionService 把 org_id 跟随目标床位院区改写，因此不会长期存在两套值。
     */
    public Long orgIdOf(ElderlyProfile p) {
        return p.getOrgId() != null ? p.getOrgId() : orgIdOfBed(p.getCurrentBedId());
    }

    /**
     * 建档归属：{@code orgId = 0} 表示**显式公共池**；{@code orgId > 0} 须存在且在本人范围；
     * 不传时按本人绑定组织兜底——但看全租户的账号（tenantWide，如机构管理员）不传就留公共池，
     * 因为它没法「猜」你想归哪个院区（想归属请显式指定），这样也保住了 v3.7 前「admin 建档落公共池」的既有语义。
     */
    private Long resolveCreateOrg(Long requested) {
        long tid = TenantContext.requireTenantId();
        if (requested != null) {
            if (requested == 0L) {
                return null;
            }
            return requireOrgInScope(tid, requested);
        }
        if (scopeService.current().tenantWide()) {
            return null;
        }
        Long mine = scopeService.primaryOrgOfUser(tid, TenantContext.currentUserIdOrZero());
        return mine == null ? null : campusResolver.campusOfOrg(tid, mine);
    }

    /** 改归属：0 = 置回公共池；>0 须存在且在范围内；在住档案的归属随床位走，不许改成与床位院区冲突的值 */
    private void applyOrgChange(ElderlyProfile p, Long targetOrgId) {
        long tid = TenantContext.requireTenantId();
        if (targetOrgId == 0L) {
            if (p.getCurrentBedId() != null) {
                throw new BizException(ErrorCode.PARAM_INVALID, MSG_STAY_LOCKED);
            }
            p.setOrgId(null);
            return;
        }
        Long campus = requireOrgInScope(tid, targetOrgId);
        Long bedCampus = p.getCurrentBedId() == null ? null : campusResolver.campusOfBed(tid, p.getCurrentBedId());
        if (bedCampus != null && !bedCampus.equals(campus)) {
            throw new BizException(ErrorCode.PARAM_INVALID, MSG_STAY_LOCKED);
        }
        p.setOrgId(campus);
    }

    /** 归属组织校验：不存在/停用 400、不在数据范围 403，通过后统一归并到 ORG/CAMPUS 节点 id */
    private Long requireOrgInScope(long tenantId, Long orgId) {
        Long campus = campusResolver.campusOfOrg(tenantId, orgId);
        if (campus == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "归属组织不存在或已停用：" + orgId);
        }
        if (!scopeService.current().allows(campus)) {
            throw new BizException(ErrorCode.FORBIDDEN, "该组织不在你的数据范围：" + orgId);
        }
        return campus;
    }

    /** 无 manage 权限时才收窄；有 manage（机构管理员/护士长）读档案不限院区，与任务侧口径一致 */
    private void applyScopeGuard(LambdaQueryWrapper<ElderlyProfile> w) {
        if (TenantContext.hasPerm(P_MANAGE)) {
            return;
        }
        DataScope scope = scopeService.current();
        if (scope.tenantWide() || scope.orgIds().isEmpty()) {
            return;
        }
        List<String> orgIdList = new ArrayList<>();
        for (Long id : scope.orgIds()) {
            if (id != null) {
                orgIdList.add(String.valueOf(id));
            }
        }
        if (orgIdList.isEmpty()) {
            return;
        }
        // v3.8：org_id 是本轮起的归属真相，直接精确比对；org_id 为空（公共池 / V5 未回填的存量）
        // 再退回按床位判：无床位的公共池放行，有床位的按「床位所属组织的最近院区节点」判。
        // 坑 40：床位判定**先在 JdbcTemplate 里算成 id 集合**再拼 in，别把带 order by/limit 的标量子查询
        //        塞进 LambdaQueryWrapper.apply——MyBatis-Plus 分页会拿 JSqlParser 重写 SQL，那种形状会在 ORDER 处解析失败（500）。
        String ids = String.join(",", orgIdList);
        List<Long> bedsInScope = bedsInScope(TenantContext.requireTenantId(), ids);
        // 口径：(归属在范围 或 归属为空) 且 (归属非空 或 无床位 或 床位在范围)
        // 结构上只用「括号 OR 组 由 AND 连接」，别叠三层 or/and 嵌套——jsqlparser 5.0 对深嵌套的
        // ID 条件会在末尾 ORDER BY 处解析失败（坑 40）
        StringBuilder sql = new StringBuilder("((org_id in (").append(ids).append(") or org_id is null)");
        sql.append(" and (org_id is not null or current_bed_id is null");
        if (!bedsInScope.isEmpty()) {
            List<String> bedIdList = new ArrayList<>();
            for (Long id : bedsInScope) {
                bedIdList.add(String.valueOf(id));
            }
            sql.append(" or current_bed_id in (").append(String.join(",", bedIdList)).append(")");
        }
        sql.append("))");
        w.apply(sql.toString());
    }

    /** 数据范围内（按床位归并院区）的床位 id；orgIdCsv 是已校验过的数字串 */
    private List<Long> bedsInScope(long tenantId, String orgIdCsv) {
        return jdbc.queryForList(
                "select b.id from beds b "
                        + "join organizations ob on ob.tenant_id = b.tenant_id and ob.id = b.org_id "
                        + "where b.tenant_id = ? and b.deleted_at is null and "
                        + "(select o2.id from organizations o2 where o2.tenant_id = b.tenant_id "
                        + " and o2.deleted_at is null and o2.type in ('ORG', 'CAMPUS') "
                        + " and ob.path like concat(o2.path, '%') "
                        + " order by length(o2.path) desc limit 1) in (" + orgIdCsv + ")",
                Long.class, tenantId);
    }

    /** 单条档案的院区校验：跨院区 403（无 manage 才判）；公共池（归属与床位都空）放行 */
    private void ensureInScope(ElderlyProfile p) {
        if (TenantContext.hasPerm(P_MANAGE)) {
            return;
        }
        DataScope scope = scopeService.current();
        if (!scope.allows(orgIdOf(p))) {
            throw new BizException(ErrorCode.FORBIDDEN, "该长者档案属于其他院区，不在你的数据范围");
        }
    }

    /** 床位归属的院区节点 id：沿所在组织路径向上取最近的 ORG/CAMPUS 节点（床位挂在楼层/房间也归到院区） */
    private Long orgIdOfBed(Long bedId) {
        if (bedId == null) {
            return null;
        }
        List<Long> rows = jdbc.queryForList(
                "select (select o2.id from organizations o2 "
                        + "where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "  and o2.type in ('ORG', 'CAMPUS') and ob.path like concat(o2.path, '%') "
                        + "  order by length(o2.path) desc limit 1) as org_id "
                        + "from beds b join organizations ob on ob.tenant_id = b.tenant_id and ob.id = b.org_id "
                        + "where b.tenant_id = ? and b.id = ? and b.deleted_at is null",
                Long.class, TenantContext.requireTenantId(), bedId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 床位所属组织名（展示用）：沿 path 取最近的机构/院区节点，避免显示「3 楼 302」而不是院区 */
    private String bedOrgName(Long bedId) {
        if (bedId == null) {
            return null;
        }
        List<String> rows = jdbc.queryForList(
                "select (select o2.name from organizations o2 "
                        + " where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "   and o.path like concat(o2.path, '%') and o2.type in ('ORG', 'CAMPUS') "
                        + " order by length(o2.path) desc limit 1) as org_name "
                        + "from beds b join organizations o on o.tenant_id = b.tenant_id and o.id = b.org_id "
                        + "where b.tenant_id = ? and b.id = ? and b.deleted_at is null",
                String.class, TenantContext.requireTenantId(), bedId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 单条档案的院区展示名：org_id 有值取组织名，否则退回床位推导（与读写判定同一优先级） */
    private String orgNameOf(ElderlyProfile p) {
        if (p.getOrgId() != null) {
            String name = orgNameById(p.getOrgId());
            if (name != null) {
                return name;
            }
        }
        return bedOrgName(p.getCurrentBedId());
    }

    private static String orgNameOf(ElderlyProfile p, Map<Long, String> orgNames, Map<Long, String> bedOrgs) {
        if (p.getOrgId() != null) {
            String name = orgNames.get(p.getOrgId());
            if (name != null) {
                return name;
            }
        }
        return p.getCurrentBedId() == null ? null : bedOrgs.get(p.getCurrentBedId());
    }

    /** 组织 id → 院区名（沿 path 归到最近的机构/院区节点，容错 org_id 被手工写成楼层） */
    private String orgNameById(Long orgId) {
        List<String> rows = jdbc.queryForList(
                "select (select o2.name from organizations o2 "
                        + " where o2.tenant_id = o.tenant_id and o2.deleted_at is null "
                        + "   and o.path like concat(o2.path, '%') and o2.type in ('ORG', 'CAMPUS') "
                        + " order by length(o2.path) desc limit 1) as org_name "
                        + "from organizations o where o.tenant_id = ? and o.id = ? and o.deleted_at is null",
                String.class, TenantContext.requireTenantId(), orgId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 批量取「org_id → 院区名」 */
    private Map<Long, String> orgNamesByIds(Collection<ElderlyProfile> profiles) {
        Map<Long, String> out = new HashMap<>();
        List<Long> orgIds = new ArrayList<>();
        for (ElderlyProfile p : profiles) {
            if (p.getOrgId() != null) {
                orgIds.add(p.getOrgId());
            }
        }
        if (orgIds.isEmpty()) {
            return out;
        }
        String in = String.join(",", java.util.Collections.nCopies(orgIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(TenantContext.requireTenantId());
        args.addAll(orgIds);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select o.id as org_id, (select o2.name from organizations o2 "
                        + " where o2.tenant_id = o.tenant_id and o2.deleted_at is null "
                        + "   and o.path like concat(o2.path, '%') and o2.type in ('ORG', 'CAMPUS') "
                        + " order by length(o2.path) desc limit 1) as org_name "
                        + "from organizations o "
                        + "where o.tenant_id = ? and o.deleted_at is null and o.id in (" + in + ")",
                args.toArray());
        for (Map<String, Object> row : rows) {
            Object orgId = row.get("org_id");
            Object name = row.get("org_name");
            if (orgId != null && name != null) {
                out.put(((Number) orgId).longValue(), String.valueOf(name));
            }
        }
        return out;
    }

    /** 批量取「床位 → 院区名」，避免列表逐行查库 */
    private Map<Long, String> bedOrgNames(Collection<ElderlyProfile> profiles) {
        Map<Long, String> out = new HashMap<>();
        List<Long> bedIds = new ArrayList<>();
        for (ElderlyProfile p : profiles) {
            if (p.getCurrentBedId() != null) {
                bedIds.add(p.getCurrentBedId());
            }
        }
        if (bedIds.isEmpty()) {
            return out;
        }
        String in = String.join(",", java.util.Collections.nCopies(bedIds.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(TenantContext.requireTenantId());
        args.addAll(bedIds);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select b.id as bed_id, (select o2.name from organizations o2 "
                        + " where o2.tenant_id = b.tenant_id and o2.deleted_at is null "
                        + "   and o.path like concat(o2.path, '%') and o2.type in ('ORG', 'CAMPUS') "
                        + " order by length(o2.path) desc limit 1) as org_name "
                        + "from beds b join organizations o on o.tenant_id = b.tenant_id and o.id = b.org_id "
                        + "where b.tenant_id = ? and b.deleted_at is null and b.id in (" + in + ")",
                args.toArray());
        for (Map<String, Object> row : rows) {
            Object bedId = row.get("bed_id");
            Object name = row.get("org_name");
            if (bedId != null && name != null) {
                out.put(((Number) bedId).longValue(), String.valueOf(name));
            }
        }
        return out;
    }

    private ContactVO toContactVo(ElderContact c) {
        String plain = null;
        try {
            plain = cipher.decrypt(c.getPhone());
        } catch (IllegalStateException ignore) {
            // 同上
        }
        return new ContactVO(c.getId(), c.getElderId(), c.getName(), c.getRelation(),
                Masks.phone(plain), c.getIsEmergency(), c.getPriority(), c.getCreatedAt());
    }

    private JsonNode jsonTree(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return json.readTree(text);
        } catch (Exception e) {
            return null;
        }
    }

    private String jsonText(Object v, String field) {
        if (v == null) {
            return null;
        }
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不是可序列化的 JSON 值");
        }
    }

    private void applySensitive(ElderlyProfile p, String idCard, String phone) {
        if (idCard != null && !idCard.isBlank()) {
            String v = idCard.trim();
            if (v.contains("*")) {
                throw new BizException(ErrorCode.PARAM_INVALID, "身份证不能提交掩码值；不修改请留空");
            }
            p.setIdCard(cipher.encrypt(v));
            p.setIdCardMask(Masks.idCard(v));
        }
        if (phone != null && !phone.isBlank()) {
            String v = phone.trim();
            if (v.contains("*")) {
                throw new BizException(ErrorCode.PARAM_INVALID, "手机号不能提交掩码值；不修改请留空");
            }
            p.setPhone(cipher.encrypt(v));
        }
    }

    private static LocalDate checkBirth(LocalDate d) {
        if (d != null && d.isAfter(LocalDate.now())) {
            throw new BizException(ErrorCode.PARAM_INVALID, "出生日期不能晚于今天");
        }
        return d;
    }

    private static String checkEnum(String v, Set<String> allowed, String field, String dft) {
        if (v == null || v.isBlank()) {
            return dft;
        }
        String t = v.trim();
        if (!allowed.contains(t)) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 只能是 " + allowed);
        }
        return t;
    }

    private static int checkFlag(Integer v, String field) {
        if (v != 0 && v != 1) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 只能是 0 或 1");
        }
        return v;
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

    public record CreateCmd(String elderNo, String name, String gender, LocalDate birthDate,
                            String idCard, String phone, String address, String bloodType,
                            Object allergies, Object medicalHistory, Object chronicDiseases,
                            String status, String careLevel, String remark, Long orgId) {
    }

    public record UpdateCmd(String name, String gender, LocalDate birthDate, String idCard, String phone,
                            String address, String bloodType, Object allergies, Object medicalHistory,
                            Object chronicDiseases, String status, String careLevel, String remark,
                            Long orgId) {
    }

    public record ContactCmd(String name, String relation, String phone, Integer isEmergency, Integer priority) {
    }

    public record ElderVO(Long id, String elderNo, String name, String gender, LocalDate birthDate, Integer age,
                          String idCardMask, String phoneMask, String address, String bloodType,
                          JsonNode allergies, JsonNode medicalHistory, JsonNode chronicDiseases,
                          String status, Long currentBedId, Long orgId, String orgName, String careLevel,
                          LocalDateTime admittedAt, LocalDateTime dischargedAt, String remark,
                          LocalDateTime createdAt) {
    }

    public record ContactVO(Long id, Long elderId, String name, String relation, String phoneMask,
                            Integer isEmergency, Integer priority, LocalDateTime createdAt) {
    }

    /** 导出结果：正文 + 数据行数（行数直接给 X-Report-Rows，不让 Controller 去数行） */
    public record CsvSheet(String text, int rows) {
    }

    /** 批量置公共池结果：requested 去重后条数 / cleared 实际清掉 / skipped 本来就在公共池 */
    public record BulkPoolResult(int requested, int cleared, int skipped) {
    }
}
