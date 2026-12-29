package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Bed;
import com.kangyang.start.service.BedService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 床位组。状态只允许手工切 IDLE / MAINTENANCE；OCCUPIED 一律由入住流程写。 */
@RestController
@RequestMapping("/api/v1/beds")
public class BedController {

    private final BedService bedService;

    public BedController(BedService bedService) {
        this.bedService = bedService;
    }

    @GetMapping
    @RequiresPerm("data.bed.manage")
    @Audit(action = "bed.list", module = "data", resourceType = "bed", dedupeDaily = true)
    public ApiResult<PageResult<Bed>> list(@RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "20") long size,
                                          @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String keyword) {
        return ApiResult.ok(bedService.list(page, size, status, keyword));
    }

    @GetMapping("/{id}")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "bed.get", module = "data", resourceType = "bed", dedupeDaily = true)
    public ApiResult<Bed> get(@PathVariable long id) {
        return ApiResult.ok(bedService.get(id));
    }

    @PostMapping
    @RequiresPerm("data.bed.manage")
    @Idempotent(bizType = "bed.create", ttlSeconds = 120)
    @Audit(action = "bed.create", module = "data", resourceType = "bed")
    public ApiResult<Bed> create(@RequestBody BedService.CreateCmd cmd) {
        return ApiResult.ok(bedService.create(cmd));
    }

    @PatchMapping("/{id}")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "bed.update", module = "data", resourceType = "bed")
    public ApiResult<Bed> update(@PathVariable long id, @RequestBody BedService.UpdateCmd cmd) {
        return ApiResult.ok(bedService.update(id, cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "bed.delete", module = "data", resourceType = "bed")
    public ApiResult<Void> delete(@PathVariable long id) {
        bedService.delete(id);
        return ApiResult.ok();
    }
}
