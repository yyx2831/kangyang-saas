package com.kangyang.start.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CareRecord;
import com.kangyang.start.mapper.CareRecordMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/**
 * 护理记录。禁删表（无 deleted_at）：不提供 update/delete，纠错一律新增一条更正记录。
 * record_no 由服务端按「CR+日期+当日序号」生成，唯一键 (tenant_id, record_no) 兜底。
 */
@Service
public class CareRecordService {

    private static final Set<String> CATEGORIES = Set.of("生活照料", "护理", "安全", "文娱");
    private static final Set<String> SOURCES = Set.of("APP", "WEB", "IMPORT");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final CareRecordMapper mapper;
    private final ElderService elderService;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public CareRecordService(CareRecordMapper mapper, ElderService elderService,
                             ObjectMapper json, JdbcTemplate jdbc) {
        this.mapper = mapper;
        this.elderService = elderService;
        this.json = json;
        this.jdbc = jdbc;
    }

    public PageResult<CareRecord> list(long page, long size, Long elderId, LocalDate shiftDate, Long taskId) {
        long p = Math.max(page, 1);
        long s = Math.min(Math.max(size, 1), 200);
        LambdaQueryWrapper<CareRecord> w = new LambdaQueryWrapper<>();
        if (elderId != null && elderId > 0) {
            w.eq(CareRecord::getElderId, elderId);
        }
        if (shiftDate != null) {
            w.eq(CareRecord::getShiftDate, shiftDate);
        }
        if (taskId != null && taskId > 0) {
            w.eq(CareRecord::getTaskId, taskId);
        }
        w.orderByDesc(CareRecord::getCreatedAt).orderByDesc(CareRecord::getId);
        Page<CareRecord> req = new Page<>(p, s);
        mapper.selectPage(req, w);
        return new PageResult<>(req.getTotal(), p, s, req.getRecords());
    }

    public CareRecord get(long id) {
        CareRecord r = mapper.selectById(id);
        if (r == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "护理记录不存在");
        }
        return r;
    }

    @Transactional
    public CareRecord create(Cmd cmd) {
        long elderId = requireElderId(cmd.elderId());
        elderService.requireElder(elderId);
        String content = requireText(cmd.content(), "content", 1, 4000);
        String category = cmd.category() == null || cmd.category().isBlank() ? null
                : checkEnum(cmd.category(), CATEGORIES, "category", null);
        String source = cmd.source() == null || cmd.source().isBlank() ? "WEB"
                : checkEnum(cmd.source(), SOURCES, "source", "WEB");

        CareRecord r = new CareRecord();
        r.setTenantId(TenantContext.requireTenantId());
        r.setElderId(elderId);
        r.setTaskId(cmd.taskId());
        r.setExecutorId(cmd.executorId() == null || cmd.executorId() <= 0
                ? TenantContext.currentUserIdOrZero() : cmd.executorId());
        r.setOrgId(cmd.orgId());
        r.setShiftDate(cmd.shiftDate() == null ? LocalDate.now() : cmd.shiftDate());
        r.setCategory(category);
        r.setContent(content);
        r.setAttachments(jsonArray(cmd.attachments()));
        r.setSource(source);
        r.setCreatedBy(TenantContext.currentUserIdOrZero());
        insertWithNo(r);
        return r;
    }

    /** 生成 record_no（CR + 日期 + 4 位当日序号）并插入；唯一键冲突重算一次。 */
    void insertWithNo(CareRecord r) {
        String prefix = "CR" + (r.getShiftDate() == null ? LocalDate.now() : r.getShiftDate()).format(DAY) + "-";
        for (int attempt = 0; attempt < 2; attempt++) {
            long today = jdbc.queryForObject(
                    "select count(*) from care_records where tenant_id = ? and record_no like ?",
                    Long.class, r.getTenantId(), prefix + "%");
            r.setRecordNo(prefix + String.format("%04d", today + 1 + attempt));
            try {
                mapper.insert(r);
                return;
            } catch (DuplicateKeyException e) {
                // 并发下同号被抢：重算一次，还失败就抛
            }
        }
        throw new BizException(ErrorCode.PARAM_INVALID, "记录号生成冲突，请重试");
    }

    private long requireElderId(Long elderId) {
        if (elderId == null || elderId <= 0) {
            throw new BizException(ErrorCode.PARAM_INVALID, "elderId 不能为空");
        }
        return elderId;
    }

    private String jsonArray(Object v) {
        if (v == null) {
            return null;
        }
        String text;
        try {
            text = json.writeValueAsString(v);
        } catch (RuntimeException e) {
            throw new BizException(ErrorCode.PARAM_INVALID, "attachments 不是合法 JSON");
        }
        if (!text.trim().startsWith("[")) {
            throw new BizException(ErrorCode.PARAM_INVALID, "attachments 必须是 JSON 数组");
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

    public record Cmd(Long elderId, Long taskId, Long executorId, Long orgId, LocalDate shiftDate,
                      String category, String content, Object attachments, String source) {
    }
}
