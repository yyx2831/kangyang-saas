package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.service.OccupancySnapshotService;
import com.kangyang.start.service.ReportService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 报表组（v3.5 起）。只读聚合，权限沿用 data.bed.manage——报表的第一屏就是「床位够不够用」，
 * 院区管理员拿到床位管理权限即应能看到本院区的占用与在住。
 *
 * <p>v3.6 加时间区间（`from`/`to`，yyyy-MM-dd，to 当天含）与 CSV 导出。
 * 区间只作用于任务（按创建时间）与入住/退院（按办理时间）；床位与在住是当前快照，
 * 响应里的 `range.scope` 会把这句话带回前端，避免被误读成「历史床位快照」。</p>
 *
 * <p>v3.9 加趋势：`/campus-trend` 按日/周分桶，区间必填（趋势没有区间就不成立），
 * 权限同样复用 data.bed.manage，未新增功能码。</p>
 *
 * <p>v4.5 趋势加「按院区并列」（`campuses`）与 `/campus-trend/export` CSV 导出。</p>
 *
 * <p>v4.6 加在住快照的两个写入口（`POST /occupancy-snapshot` 记今天、`POST /occupancy-snapshot/backfill`
 * 回填历史）；读侧仍是同一个 `/campus-trend`，每桶多一个 `residentSource` 说明在住数是实测、回填还是反推。</p>
 */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    private final ReportService reportService;
    private final OccupancySnapshotService occupancyService;

    public ReportController(ReportService reportService, OccupancySnapshotService occupancyService) {
        this.reportService = reportService;
        this.occupancyService = occupancyService;
    }

    @GetMapping("/campus-overview")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "report.campus", module = "data", resourceType = "report", dedupeDaily = true)
    public ApiResult<Map<String, Object>> campusOverview(@RequestParam(required = false) String from,
                                                         @RequestParam(required = false) String to) {
        return ApiResult.ok(reportService.campusOverview(from, to));
    }

    /** 趋势：按日/周分桶的在住曲线与任务完成率，from/to 必填、groupBy 只支持 DAY/WEEK */
    @GetMapping("/campus-trend")
    @RequiresPerm("data.bed.manage")
    // v5.87：不挂 @Audit —— 读路径点一次写一行，实测该 action 已在审计表 2,911 行（这是「谁刷新了清单」，不是「谁改了什么」）
    public ApiResult<Map<String, Object>> campusTrend(@RequestParam(required = false) String from,
                                                      @RequestParam(required = false) String to,
                                                      @RequestParam(required = false) String groupBy,
                                                      @RequestParam(required = false) Long orgId) {
        return ApiResult.ok(reportService.campusTrend(from, to, groupBy, orgId));
    }

    /** CSV 导出：与页面同一份聚合结果，UTF-8 带 BOM，Excel 双击即可打开 */
    @GetMapping("/campus-overview/export")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "report.campus.export", module = "data", resourceType = "report", dedupeDaily = true)
    public ResponseEntity<byte[]> exportCampusOverview(@RequestParam(required = false) String from,
                                                       @RequestParam(required = false) String to) {
        String csv = reportService.campusOverviewCsv(from, to);
        String filename = reportService.exportFileName(from, to);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Report-Rows", String.valueOf(csv.split("\n").length))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    /** 趋势 CSV 导出（v4.5）：竖表，一行 = 一个桶 × 一个范围（合计行 + 每个院区） */
    @GetMapping("/campus-trend/export")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "report.campus.trend.export", module = "data", resourceType = "report", dedupeDaily = true)
    public ResponseEntity<byte[]> exportCampusTrend(@RequestParam(required = false) String from,
                                                    @RequestParam(required = false) String to,
                                                    @RequestParam(required = false) String groupBy,
                                                    @RequestParam(required = false) Long orgId) {
        String csv = reportService.campusTrendCsv(from, to, groupBy, orgId);
        String filename = reportService.trendExportFileName(from, to, groupBy, orgId);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Report-Rows", String.valueOf(csv.split("\n").length))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 记录「今天」的在住/床位快照（v4.6）：只覆盖调用者数据范围内的院区。
     * 与定时任务的写入同一段逻辑（`source=SNAPSHOT`），重复点只是原地更新。
     */
    @PostMapping("/occupancy-snapshot")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "report.occupancy.record", module = "data", resourceType = "report")
    public ApiResult<Map<String, Object>> recordOccupancySnapshot() {
        return ApiResult.ok(occupancyService.recordToday());
    }

    /**
     * 回填历史在住快照（v4.6）：按入住/退院流水反推逐日写 `BACKFILL` 行。
     * `to` 必须早于今天；已有实测行的日期不会被覆盖。
     */
    @PostMapping("/occupancy-snapshot/backfill")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "report.occupancy.backfill", module = "data", resourceType = "report")
    public ApiResult<Map<String, Object>> backfillOccupancySnapshot(@RequestParam(required = false) String from,
                                                                   @RequestParam(required = false) String to) {
        return ApiResult.ok(occupancyService.backfill(from, to));
    }
}
