package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.CareTask;
import com.kangyang.start.service.CareTaskService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 照护任务组。完成动作会生成护理记录，二者同一事务。
 * 读 + 完成 + 跳过 + 接单：manage（管理侧）或 execute（护理员）任一权限点即可，
 * 数据范围在 service 层收窄；建任务与删除只有 manage 能做。
 */
@RestController
@RequestMapping("/api/v1/care-tasks")
public class CareTaskController {

    private final CareTaskService taskService;

    public CareTaskController(CareTaskService taskService) {
        this.taskService = taskService;
    }

    @GetMapping
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    // v5.87：不挂 @Audit —— 读路径点一次写一行，实测该 action 已在审计表 11,852 行（这是「谁刷新了清单」，不是「谁改了什么」）
    public ApiResult<PageResult<CareTask>> list(@RequestParam(defaultValue = "1") long page,
                                               @RequestParam(defaultValue = "20") long size,
                                               @RequestParam(required = false)
                                               @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate shiftDate,
                                               @RequestParam(required = false) Long elderId,
                                               @RequestParam(required = false) Long executorId,
                                               @RequestParam(required = false) String status,
                                               @RequestParam(required = false) Boolean overdue,
                                               @RequestParam(required = false) String overdueSort,
                                               @RequestParam(required = false) String beforeDate,
                                               @RequestParam(required = false) Long orgId,
                                               @RequestParam(required = false) Boolean mine,
                                               @RequestParam(required = false) String teamName,
                                               @RequestParam(required = false) String assignee) {
        return ApiResult.ok(taskService.list(page, size, shiftDate, elderId, executorId, status, overdue,
                overdueSort, beforeDate, orgId, mine, teamName, assignee));
    }

    /**
     * 任务清单导出 CSV（v5.22）：筛选与 `GET` 完全同一份（`overdue` + `overdueSort` + `beforeDate` 都认），
     * 权限跟列表同档（manage / execute 任一）——能看的人就能拿走，不能看的人给了 URL 也 403。
     * 导出写审计：整张清单被导走是要能追溯的动作。
     */
    @GetMapping("/export")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.export", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ResponseEntity<byte[]> export(@RequestParam(required = false)
                                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate shiftDate,
                                         @RequestParam(required = false) Long elderId,
                                         @RequestParam(required = false) Long executorId,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) Boolean overdue,
                                         @RequestParam(required = false) String overdueSort,
                                         @RequestParam(required = false) String beforeDate,
                                         @RequestParam(required = false) Long orgId,
                                         @RequestParam(required = false) Boolean mine,
                                         @RequestParam(required = false) String teamName,
                                         @RequestParam(required = false) String assignee) {
        CareTaskService.CsvSheet sheet = taskService.careTasksCsv(
                shiftDate, elderId, executorId, status, overdue, overdueSort, beforeDate, orgId, mine, teamName,
                assignee);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + taskService.exportFileName(shiftDate, overdue, beforeDate) + "\"")
                .header("X-Export-Files", "1")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /** 逾期按院区分布（v5.24）：逾期清单上方「各院区逾期」那一行；口径与清单同源（含 beforeDate） */
    @GetMapping("/overdue-summary")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.overdueSummary", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> overdueSummary(
            @RequestParam(required = false) String beforeDate) {
        return ApiResult.ok(taskService.overdueByOrg(beforeDate));
    }

    /** 院区下拉（v5.23）：只给数据范围内的组织 + 「公共池（未指定院区）」 */
    /**
     * 交接班小结（v5.27）：某一天按时段或院区摊开（`groupBy=slot|org`，默认 slot），
     * 每行给 已完成 / 待执行 / 已跳过，另附「今日之前仍欠多少」。只读聚合，不改任何任务状态。
     */
    @GetMapping("/handover")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.handover", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<Map<String, Object>> handover(@RequestParam(required = false)
                                                   @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate shiftDate,
                                                   @RequestParam(required = false) Boolean mine,
                                                   @RequestParam(required = false) Long executorId,
                                                   @RequestParam(required = false) String groupBy) {
        // 交接班小结只认 mine（「我自己名下的」）。传了 executorId 而静默忽略，会让人以为拿到的是「某个人的班」，所以直接 400。
        if (executorId != null) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "交接班小结不接受 executorId（要看「我自己名下的」请用 mine=true；要看某个人的任务明细请查任务清单）");
        }
        return ApiResult.ok(taskService.handover(shiftDate, mine, groupBy));
    }

    @GetMapping("/orgs")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.orgs", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> orgs() {
        return ApiResult.ok(taskService.orgs());
    }

    /**
     * 班组下拉（v5.33）：本租户执行侧班组名（去重、升序），供「按班组」行点击后把筛选带进清单。
     * 与 `/orgs` 的区别：这里只给名字（`List<String>`），不给人数——人数会随筛选变。
     */
    @GetMapping("/teams")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.teams", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<List<String>> teams() {
        return ApiResult.ok(taskService.teams());
    }

    /** 派单下拉：本租户可执行人员 */
    @GetMapping("/executors")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.task.executors", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<List<Map<String, Object>>> executors() {
        return ApiResult.ok(taskService.executors());
    }

    /**
     * 批量派单（v5.44）：把「未派单」的待执行任务整批派给一个人。
     * 只有 manage 能做（护理员派不了活）；整批全或无，任何一条不合格整批 400 并点名到「任务 #id（老人）」。
     * 审计留痕 `care.task.bulkAssign`——一次派一批是能追溯的动作。
     */
    @PostMapping("/bulk-assign")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.task.bulkAssign", module = "data", resourceType = "care_task")
    public ApiResult<Map<String, Object>> bulkAssign(@RequestBody CareTaskService.BulkAssignCmd cmd) {
        return ApiResult.ok(taskService.bulkAssign(cmd));
    }

    @GetMapping("/{id}")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.get", module = "data", resourceType = "care_task", dedupeDaily = true)
    public ApiResult<CareTask> get(@PathVariable long id) {
        return ApiResult.ok(taskService.get(id));
    }

    @PostMapping
    @RequiresPerm("data.care.manage")
    @Idempotent(bizType = "care.task.create", ttlSeconds = 120)
    @Audit(action = "care.task.create", module = "data", resourceType = "care_task")
    public ApiResult<CareTask> create(@RequestBody CareTaskService.Cmd cmd) {
        return ApiResult.ok(taskService.create(cmd));
    }

    /** 接单：未指派任务认领给自己；并发两人只有一人成功 */
    @PostMapping("/{id}/claim")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.claim", module = "data", resourceType = "care_task")
    public ApiResult<CareTask> claim(@PathVariable long id) {
        return ApiResult.ok(taskService.claim(id));
    }

    @PostMapping("/{id}/done")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.done", module = "data", resourceType = "care_task")
    public ApiResult<CareTask> done(@PathVariable long id,
                                    @RequestBody(required = false) CareTaskService.DoneCmd cmd) {
        return ApiResult.ok(taskService.done(id, cmd));
    }

    @PostMapping("/{id}/skip")
    @RequiresPerm(anyOf = {"data.care.manage", "data.care.execute"})
    @Audit(action = "care.task.skip", module = "data", resourceType = "care_task")
    public ApiResult<CareTask> skip(@PathVariable long id) {
        return ApiResult.ok(taskService.skip(id));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("data.care.manage")
    @Audit(action = "care.task.delete", module = "data", resourceType = "care_task")
    public ApiResult<Void> delete(@PathVariable long id) {
        taskService.delete(id);
        return ApiResult.ok();
    }
}
