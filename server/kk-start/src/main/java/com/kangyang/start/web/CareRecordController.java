package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CareRecord;
import com.kangyang.start.service.CareRecordService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** 护理记录组。只增不改：刻意不提供 PATCH / DELETE，纠错走新增更正记录。 */
@RestController
@RequestMapping("/api/v1/care-records")
public class CareRecordController {

    private final CareRecordService recordService;

    public CareRecordController(CareRecordService recordService) {
        this.recordService = recordService;
    }

    @GetMapping
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.record.list", module = "data", resourceType = "care_record", dedupeDaily = true)
    public ApiResult<PageResult<CareRecord>> list(@RequestParam(defaultValue = "1") long page,
                                                 @RequestParam(defaultValue = "20") long size,
                                                 @RequestParam(required = false) Long elderId,
                                                 @RequestParam(required = false)
                                                 @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate shiftDate,
                                                 @RequestParam(required = false) Long taskId) {
        return ApiResult.ok(recordService.list(page, size, elderId, shiftDate, taskId));
    }

    @GetMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.record.get", module = "data", resourceType = "care_record", dedupeDaily = true)
    public ApiResult<CareRecord> get(@PathVariable long id) {
        return ApiResult.ok(recordService.get(id));
    }

    @PostMapping
    @RequiresPerm("data.care.manage")
    @Idempotent(bizType = "care.record.create", ttlSeconds = 120)
    @Audit(action = "care.record.create", module = "data", resourceType = "care_record")
    public ApiResult<CareRecord> create(@RequestBody CareRecordService.Cmd cmd) {
        return ApiResult.ok(recordService.create(cmd));
    }
}
