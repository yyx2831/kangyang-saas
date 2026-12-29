package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CarePlan;
import com.kangyang.start.service.CarePlanService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 照护计划组。plan_no 永久唯一：删了也不许重建同号。 */
@RestController
@RequestMapping("/api/v1/care-plans")
public class CarePlanController {

    private final CarePlanService planService;

    public CarePlanController(CarePlanService planService) {
        this.planService = planService;
    }

    @GetMapping
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.plan.list", module = "data", resourceType = "care_plan", dedupeDaily = true)
    public ApiResult<PageResult<CarePlan>> list(@RequestParam(defaultValue = "1") long page,
                                               @RequestParam(defaultValue = "20") long size,
                                               @RequestParam(required = false) Long elderId,
                                               @RequestParam(required = false) String status) {
        return ApiResult.ok(planService.list(page, size, elderId, status));
    }

    @GetMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.plan.get", module = "data", resourceType = "care_plan", dedupeDaily = true)
    public ApiResult<CarePlan> get(@PathVariable long id) {
        return ApiResult.ok(planService.get(id));
    }

    @PostMapping
    @RequiresPerm("data.care.manage")
    @Idempotent(bizType = "care.plan.create", ttlSeconds = 120)
    @Audit(action = "care.plan.create", module = "data", resourceType = "care_plan")
    public ApiResult<CarePlan> create(@RequestBody CarePlanService.Cmd cmd) {
        return ApiResult.ok(planService.create(cmd));
    }

    @PatchMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.plan.update", module = "data", resourceType = "care_plan")
    public ApiResult<CarePlan> update(@PathVariable long id, @RequestBody CarePlanService.UpdateCmd cmd) {
        return ApiResult.ok(planService.update(id, cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.plan.delete", module = "data", resourceType = "care_plan")
    public ApiResult<Void> delete(@PathVariable long id) {
        planService.delete(id);
        return ApiResult.ok();
    }
}
