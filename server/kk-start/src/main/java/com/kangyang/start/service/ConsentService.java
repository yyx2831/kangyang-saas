package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.databind.ObjectMapper;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.entity.ConsentRecord;
import com.kangyang.start.mapper.ConsentRecordMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * 敏感个人信息单独同意台账（个保法要求）。
 * 只存"同意过什么、什么时候、哪版文本、hash 是多少"，不存敏感原文本身。
 * 撤销只写 revoked_at，行本身不删——撤销留痕是举证的一部分。
 */
@Service
public class ConsentService {

    private static final Set<String> SUBJECT_TYPES = Set.of("ELDER", "AGENT");
    private static final Set<String> CONSENT_TYPES = Set.of("HEALTH_INFO", "SENSITIVE", "REGULATOR");
    private static final Set<String> CHANNELS = Set.of("PAPER", "E_SIGN", "APP");

    private final ConsentRecordMapper mapper;
    private final ElderService elderService;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public ConsentService(ConsentRecordMapper mapper, ElderService elderService,
                          ObjectMapper json, JdbcTemplate jdbc) {
        this.mapper = mapper;
        this.elderService = elderService;
        this.json = json;
        this.jdbc = jdbc;
    }

    public List<ConsentRecord> list(Long elderId, String subjectType, String consentType) {
        LambdaQueryWrapper<ConsentRecord> w = new LambdaQueryWrapper<>();
        if (elderId != null && elderId > 0) {
            w.eq(ConsentRecord::getElderId, elderId);
        }
        if (subjectType != null && !subjectType.isBlank()) {
            w.eq(ConsentRecord::getSubjectType, subjectType.trim());
        }
        if (consentType != null && !consentType.isBlank()) {
            w.eq(ConsentRecord::getConsentType, consentType.trim());
        }
        w.orderByDesc(ConsentRecord::getConsentedAt).orderByDesc(ConsentRecord::getId);
        return mapper.selectList(w);
    }

    @Transactional
    public ConsentRecord create(Cmd cmd) {
        String subjectType = checkEnum(cmd.subjectType(), SUBJECT_TYPES, "subjectType", null);
        if (cmd.subjectId() == null || cmd.subjectId() <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "subjectId 不能为空");
        }
        long elderId = cmd.elderId() == null ? 0L : cmd.elderId();
        if ("AGENT".equals(subjectType) && elderId <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "代理人的同意必须指明 elderId");
        }
        if (elderId > 0) {
            elderService.requireElder(elderId);
        }
        String consentType = checkEnum(cmd.consentType(), CONSENT_TYPES, "consentType", null);
        String purpose = requireText(cmd.purpose(), "purpose", 1, 255);
        String version = requireText(cmd.consentVersion(), "consentVersion", 1, 32);

        ConsentRecord r = new ConsentRecord();
        r.setTenantId(TenantContext.requireTenantId());
        r.setSubjectType(subjectType);
        r.setSubjectId(cmd.subjectId());
        r.setElderId(elderId);
        r.setConsentType(consentType);
        r.setPurpose(purpose);
        r.setScope(jsonText(cmd.scope()));
        r.setConsentVersion(version);
        r.setConsentTextSnapshot(cmd.consentTextSnapshot());
        r.setConsentTextHash(cmd.consentTextHash() != null && !cmd.consentTextHash().isBlank()
                ? cmd.consentTextHash().trim()
                : sha256(cmd.consentTextSnapshot()));
        r.setConsentedAt(cmd.consentedAt() == null ? LocalDateTime.now() : cmd.consentedAt());
        r.setChannel(checkEnum(cmd.channel(), CHANNELS, "channel", null));
        r.setOperatorId(TenantContext.currentUserIdOrZero());
        r.setEvidencePath(cmd.evidencePath());
        mapper.insert(r);
        return r;
    }

    @Transactional
    public ConsentRecord revoke(long id) {
        ConsentRecord r = mapper.selectById(id);
        if (r == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "同意记录不存在：" + id);
        }
        if (r.getRevokedAt() != null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "该同意已撤销于 " + r.getRevokedAt());
        }
        jdbc.update("update consent_records set revoked_at = now(3) where tenant_id = ? and id = ?",
                TenantContext.requireTenantId(), id);
        r.setRevokedAt(LocalDateTime.now());
        return r;
    }

    private static String sha256(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String jsonText(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return json.writeValueAsString(v);
        } catch (Exception e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "scope 不是可序列化的 JSON 值");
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

    public record Cmd(String subjectType, Long subjectId, Long elderId, String consentType, String purpose,
                      Object scope, String consentVersion, String consentTextHash, String consentTextSnapshot,
                      LocalDateTime consentedAt, String channel, String evidencePath) {
    }
}
