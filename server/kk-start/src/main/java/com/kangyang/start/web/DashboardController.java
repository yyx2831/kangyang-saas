package com.kangyang.start.web;

import com.kangyang.core.web.ApiResult;
import com.kangyang.start.service.DashboardService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 业务工作台（v5.15）。一屏给「今日待办 / 已完成 / 逾期未做 / 床位与在住 / 近 7 天动静」。
 *
 * <p>不设 {@code @RequiresPerm}：和档案、床位、任务这些读接口一样，靠「登录 + 数据范围过滤」收口——
 * 工作台本身不新增任何越界可见的信息，只是把各页已有的数字摆在一屏。
 * 所以无 data.bed.manage 的护理员登录后看到的是自己名下与本院区抢单池的任务数、以及范围内院区的床位。</p>
 */
@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/overview")
    public ApiResult<Map<String, Object>> overview() {
        return ApiResult.ok(dashboardService.overview());
    }
}
