package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.databind.ObjectMapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.Assessment;
import com.kangyang.start.mapper.AssessmentMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 能力/风险评估。同一 (类型, 量表, 量表版本) 下 versionNo 自增，历史记录不可改。
 * 换版量表必须换 scaleVersion，否则历史分数不可比——唯一键就是拦这件事的。
 */
@Service
public class AssessmentService {

    private static final Set<String> TYPES = Set.of("ABILITY", "SAFETY");
    private static final Set<String> PURPOSES = Set.of("ASSESSMENT", "REVIEW", "IMPORT");
    private static final Set<String> SOURCES = Set.of("NEW", "IMPORT");

    private final AssessmentMapper assessmentMapper;
    private final ElderService elderService;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public AssessmentService(AssessmentMapper assessmentMapper, ElderService elderService,
                             ObjectMapper json, JdbcTemplate jdbc) {
        this.assessmentMapper = assessmentMapper;
        this.elderService = elderService;
        this.json = json;
        this.jdbc = jdbc;
    }

    public List<Assessment> listByElder(long elderId, String assessmentType) {
        elderService.requireElder(elderId);
        LambdaQueryWrapper<Assessment> w = new LambdaQueryWrapper<Assessment>()
                .eq(Assessment::getElderId, elderId);
        if (assessmentType != null && !assessmentType.isBlank()) {
            w.eq(Assessment::getAssessmentType, assessmentType.trim());
        }
        w.orderByDesc(Assessment::getAssessedAt).orderByDesc(Assessment::getId);
        List<Assessment> rows = assessmentMapper.selectList(w);
        // v5.59：① 等级来源以库里 level_source 为准（AUTO 的绿标、MANUAL 的灰标）；
        //        ② 历史上等级留空的记录不再静默空着——能算的给「建议」（明确标注未落库），算不了的说明为什么
        for (Assessment a : rows) {
            a.setLevelAuto("AUTO".equals(a.getLevelSource()));
            if (a.getLevel() == null || a.getLevel().isBlank()) {
                String suggest = LevelRule.judge(a.getScaleCode(), a.getScore());
                a.setLevelRule(suggest == null
                        ? LevelRule.noRule(a.getScaleCode())
                        : "建议：" + suggest + "（按 " + LevelRule.RULE + " 算，未落库）");
            } else if (a.getLevelAuto()) {
                a.setLevelRule(LevelRule.RULE);
            }
        }
        return rows;
    }

    @Transactional
    public Assessment create(long elderId, Cmd cmd) {
        elderService.requireElder(elderId);
        String type = checkEnum(cmd.assessmentType(), TYPES, "assessmentType", null);
        String scaleCode = requireText(cmd.scaleCode(), "scaleCode", 1, 64);
        String scaleVersion = requireText(cmd.scaleVersion(), "scaleVersion", 1, 32);
        String purpose = checkEnum(cmd.purpose(), PURPOSES, "purpose", "ASSESSMENT");
        String source = checkEnum(cmd.source(), SOURCES, "source", "NEW");

        int next = nextVersion(elderId, type, scaleCode, scaleVersion);
        Assessment a = new Assessment();
        a.setTenantId(TenantContext.requireTenantId());
        a.setElderId(elderId);
        a.setAssessmentType(type);
        a.setScaleCode(scaleCode);
        a.setScaleVersion(scaleVersion);
        a.setPurpose(purpose);
        a.setVersionNo(next);
        a.setAssessorId(cmd.assessorId() == null ? TenantContext.currentUserIdOrZero() : cmd.assessorId());
        a.setAssessedAt(cmd.assessedAt() == null ? LocalDateTime.now() : cmd.assessedAt());
        a.setScore(cmd.score() == null ? null : new BigDecimal(cmd.score()));
        // v5.59：等级留空且量表有分档规则 → 按总分自动判定（人工填了就不动，量表的加权口径比一刀切准）
        String manualLevel = cmd.level() == null ? null : cmd.level().trim();
        if (manualLevel == null || manualLevel.isEmpty()) {
            String auto = LevelRule.judge(scaleCode, a.getScore());
            if (auto != null) {
                a.setLevel(auto);
                a.setLevelSource("AUTO");
                a.setLevelAuto(true);
                a.setLevelRule(LevelRule.RULE);
            } else {
                a.setLevel(null);
                a.setLevelRule(LevelRule.noRule(scaleCode));
            }
        } else {
            a.setLevel(manualLevel);
            a.setLevelSource("MANUAL");
        }
        a.setRiskItems(jsonText(cmd.riskItems()));
        a.setConclusion(cmd.conclusion());
        a.setValidUntil(cmd.validUntil());
        a.setSource(source);
        a.setCreatedBy(TenantContext.currentUserIdOrZero());
        try {
            assessmentMapper.insert(a);
        } catch (DuplicateKeyException dup) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "同一量表版本的第 " + next + " 版已存在，请重试（并发提交）");
        }
        return a;
    }

    private int nextVersion(long elderId, String type, String scaleCode, String scaleVersion) {
        Integer max = jdbc.queryForObject(
                "select coalesce(max(version_no), 0) from assessments " +
                        "where tenant_id = ? and elder_id = ? and assessment_type = ? and scale_code = ? and scale_version = ?",
                Integer.class, TenantContext.requireTenantId(), elderId, type, scaleCode, scaleVersion);
        return (max == null ? 0 : max) + 1;
    }

    private String jsonText(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "riskItems 不是可序列化的 JSON 值");
        }
    }

    private static String checkEnum(String v, Set<String> allowed, String field, String dft) {
        if (v == null || v.isBlank()) {
            if (dft == null) {
                throw new BizException(ErrorCode.PARAM_INVALID, field + " 不能为空，只能是 " + allowed);
            }
            return dft;
        }
        String t = v.trim();
        if (!allowed.contains(t)) {
            throw new BizException(ErrorCode.PARAM_INVALID, field + " 只能是 " + allowed);
        }
        return t;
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

    public record Cmd(String assessmentType, String scaleCode, String scaleVersion, String purpose,
                      Long assessorId, LocalDateTime assessedAt, String score, String level,
                      Object riskItems, String conclusion, LocalDate validUntil, String source) {
    }
}
