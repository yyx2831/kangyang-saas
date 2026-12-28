package com.kangyang.start.service;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务工作台（v5.15）：一屏答「今天该关注什么」。
 *
 * <p>这一屏**不新造口径**，只把已有的读端拼起来，避免工作台与业务页数字各说一套：</p>
 * <ul>
 *   <li>床位、在住、近 7 天入住/退房/任务分布 → 直接调 {@link ReportService#campusOverview}（同一个院区总览，
 *   连 `range.scope` 那句口径说明都原样带回）；</li>
 *   <li>今日待办 / 已完成 / 已跳过 / 逾期未执行 → 直接调 {@link CareTaskService#countByStatus} 与
 *   {@link CareTaskService#countOverdue}，与任务列表**同一份 where**（含执行侧「我名下 + 本院区抢单池」）。</li>
 * </ul>
 *
 * <p>区间固定为「近 7 天（含今天）」：运营看的是这一周在动什么，而不是全量累计。
 * 数据范围由被调用的服务各自裁决，这里不再套一层。</p>
 */
@Service
public class DashboardService {

    private static final int WINDOW_DAYS = 7;

    private final ReportService reportService;
    private final CareTaskService careTaskService;

    public DashboardService(ReportService reportService, CareTaskService careTaskService) {
        this.reportService = reportService;
        this.careTaskService = careTaskService;
    }

    public Map<String, Object> overview() {
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(WINDOW_DAYS - 1);

        Map<String, Object> report = reportService.campusOverview(from.toString(), today.toString());

        Map<String, Object> todayPart = new LinkedHashMap<>();
        todayPart.put("shiftDate", today.toString());
        todayPart.put("pending", careTaskService.countByStatus(today, "PENDING"));
        todayPart.put("done", careTaskService.countByStatus(today, "DONE"));
        todayPart.put("skipped", careTaskService.countByStatus(today, "SKIPPED"));
        todayPart.put("overdue", careTaskService.countOverdue(today));

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("from", from.toString());
        range.put("to", today.toString());
        range.put("days", WINDOW_DAYS);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", today.toString());
        out.put("range", range);
        out.put("today", todayPart);
        out.put("report", report);
        return out;
    }
}
