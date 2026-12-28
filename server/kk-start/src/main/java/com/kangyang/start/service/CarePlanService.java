package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CarePlan;
import com.kangyang.start.mapper.CarePlanMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * 照护计划。主键业务号 plan_no 属 §3.2.1 永久唯一白名单：裸唯一键、删掉也不允许重建同号。
 * items 是 JSON 数组（服务项目/频次/注意事项），服务端做格式校验后再落库。
 */
@Service
public class CarePlanService {

    private static final Set<String> STATUSES = Set.of("ACTIVE", "SUPERSEDED", "CLOSED");
    private static final Set<String> CARE_LEVELS = Set.of("自理", "半失能", "失能", "特级");
    private static final DateTimeFormatter NO_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final CarePlanMapper mapper;
    private final ElderService elderService;
    private final ObjectMapper json;

    public CarePlanService(CarePlanMapper mapper, ElderService elderService, ObjectMapper json) {
        this.mapper = mapper;
        this.elderService = elderService;
        this.json = json;
    }

    public PageResult<CarePlan> list(long page, long size, Long elderId, String status) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        LambdaQueryWrapper<CarePlan> w = new LambdaQueryWrapper<>();
        if (elderId != null && elderId > 0) {
            w.eq(CarePlan::getElderId, elderId);
        }
        if (status != null && !status.isBlank()) {
            w.eq(CarePlan::getStatus, status.trim());
        }
        w.orderByDesc(CarePlan::getEffectiveFrom).orderByDesc(CarePlan::getId);
        Page<CarePlan> req = new Page<>(p, s);
        mapper.selectPage(req, w);
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    public CarePlan get(long id) {
        return requirePlan(id);
    }

    @Transactional
    public CarePlan create(Cmd cmd) {
        if (cmd.elderId() == null || cmd.elderId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "elderId 不能为空");
        }
        elderService.requireElder(cmd.elderId());
        if (cmd.effectiveFrom() == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "effectiveFrom 不能为空");
        }
        checkRange(cmd.effectiveFrom(), cmd.effectiveTo());

        CarePlan p = new CarePlan();
        p.setTenantId(TenantContext.requireTenantId());
        p.setElderId(cmd.elderId());
        p.setPlanNo(cmd.planNo() == null || cmd.planNo().isBlank()
                ? "CP-" + LocalDateTime.now().format(NO_FMT) : requireText(cmd.planNo(), "planNo", 1, 64));
        p.setCareLevel(cmd.careLevel() == null || cmd.careLevel().isBlank() ? null
                : checkEnum(cmd.careLevel(), CARE_LEVELS, "careLevel", null));
        p.setItems(jsonArray(cmd.items()));
        p.setEffectiveFrom(cmd.effectiveFrom());
        p.setEffectiveTo(cmd.effectiveTo());
        p.setReviewerId(cmd.reviewerId());
        p.setStatus(cmd.status() == null || cmd.status().isBlank() ? "ACTIVE"
                : checkEnum(cmd.status(), STATUSES, "status", "ACTIVE"));
        p.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            mapper.insert(p);
        } catch (DuplicateKeyException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "计划编号已存在（编号永久不可复用）");
        }
        return p;
    }

    @Transactional
    public CarePlan update(long id, UpdateCmd cmd) {
        CarePlan p = requirePlan(id);
        LambdaUpdateWrapper<CarePlan> u = new LambdaUpdateWrapper<CarePlan>().eq(CarePlan::getId, id);
        boolean any = false;
        if (cmd.careLevel() != null) {
            u.set(CarePlan::getCareLevel, cmd.careLevel().isBlank() ? null
                    : checkEnum(cmd.careLevel(), CARE_LEVELS, "careLevel", null));
            any = true;
        }
        if (cmd.items() != null) {
            u.set(CarePlan::getItems, jsonArray(cmd.items()));
            any = true;
        }
        if (cmd.effectiveFrom() != null) {
            u.set(CarePlan::getEffectiveFrom, cmd.effectiveFrom());
            any = true;
        }
        if (cmd.effectiveTo() != null) {
            u.set(CarePlan::getEffectiveTo, cmd.effectiveTo());
            any = true;
        }
        if (cmd.status() != null && !cmd.status().isBlank()) {
            u.set(CarePlan::getStatus, checkEnum(cmd.status(), STATUSES, "status", null));
            any = true;
        }
        if (!any) {
            throw new BizException(ErrorCode.PARAM_INVALID, "没有可更新的字段");
        }
        LocalDate from = cmd.effectiveFrom() != null ? cmd.effectiveFrom() : p.getEffectiveFrom();
        LocalDate to = cmd.effectiveTo() != null ? cmd.effectiveTo() : p.getEffectiveTo();
        checkRange(from, to);
        u.set(CarePlan::getUpdatedBy, TenantContext.currentUserIdOrZero());
        mapper.update(null, u);
        return mapper.selectById(id);
    }

    /** 逻辑删除：deleted_at 写入后该行不再参与查询，但 plan_no 仍占号（白名单口径）。 */
    @Transactional
    public void delete(long id) {
        requirePlan(id);
        mapper.deleteById(id);
    }

    public CarePlan requirePlan(long id) {
        CarePlan p = mapper.selectById(id);
        if (p == null || p.getDeletedAt() != null) {
            throw new BizException(ErrorCode.NOT_FOUND, "照护计划不存在");
        }
        return p;
    }

    private void checkRange(LocalDate from, LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new BizException(ErrorCode.PARAM_INVALID, "effectiveTo 不能早于 effectiveFrom");
        }
    }

    private String jsonArray(Object v) {
        if (v == null) {
            return null;
        }
        String text;
        try {
            text = json.writeValueAsString(v);
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "items 不是合法 JSON");
        }
        if (!text.trim().startsWith("[")) {
            throw new BizException(ErrorCode.PARAM_INVALID, "items 必须是 JSON 数组");
        }
        return text;
    }

    private static String checkEnum(String v, Set<String> allowed, String field, String dft) {
        if (v == null || v.isBlank()) {
            if (dft == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
            }
            return dft;
        }
        String t = v.trim();
        if (!allowed.contains(t)) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 取值非法：" + t);
        }
        return t;
    }

    private static String requireText(String v, String field, int min, int max) {
        if (v == null || v.trim().length() < min) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空");
        }
        String t = v.trim();
        if (t.length() > max) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 超长（最多 " + max + "）");
        }
        return t;
    }

    public record Cmd(Long elderId, String planNo, String careLevel, Object items,
                      LocalDate effectiveFrom, LocalDate effectiveTo, Long reviewerId, String status) {
    }

    public record UpdateCmd(String careLevel, Object items, LocalDate effectiveFrom,
                            LocalDate effectiveTo, String status) {
    }
}
