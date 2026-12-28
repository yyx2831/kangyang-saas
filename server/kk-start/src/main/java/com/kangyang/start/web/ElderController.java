package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Admission;
import com.kangyang.start.entity.Assessment;
import com.kangyang.start.entity.FeeBill;
import com.kangyang.start.service.AdmissionService;
import com.kangyang.start.service.AssessmentService;
import com.kangyang.start.service.ElderService;
import com.kangyang.start.service.FeeService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 长者档案组：档案 + 联系人 + 入住流水 + 评估，按"一位老人"聚在同一路径下。
 * 权限点按动作分：档案/联系人 data.elder.manage，入住 data.bed.manage，评估 data.assess.manage。
 */
@RestController
@RequestMapping("/api/v1/elders")
public class ElderController {

    private final ElderService elderService;
    private final AdmissionService admissionService;
    private final AssessmentService assessmentService;
    private final FeeService feeService;

    public ElderController(ElderService elderService, AdmissionService admissionService,
                           AssessmentService assessmentService, FeeService feeService) {
        this.elderService = elderService;
        this.admissionService = admissionService;
        this.assessmentService = assessmentService;
        this.feeService = feeService;
    }

    @GetMapping
    @RequiresPerm(anyOf = {"data.elder.manage", "data.care.execute"})
    @Audit(action = "elder.list", module = "data", resourceType = "elderly_profile")
    public ApiResult<PageResult<ElderService.ElderVO>> list(@RequestParam(defaultValue = "1") long page,
                                                            @RequestParam(defaultValue = "20") long size,
                                                            @RequestParam(required = false) String keyword,
                                                            @RequestParam(required = false) String status) {
        return ApiResult.ok(elderService.list(page, size, keyword, status));
    }

    @GetMapping("/{id}")
    @RequiresPerm(anyOf = {"data.elder.manage", "data.care.execute"})
    @Audit(action = "elder.get", module = "data", resourceType = "elderly_profile")
    public ApiResult<ElderService.ElderVO> get(@PathVariable long id) {
        return ApiResult.ok(elderService.get(id));
    }

    @PostMapping
    @RequiresPerm("data.elder.manage")
    @Idempotent(bizType = "elder.create", ttlSeconds = 120)
    @Audit(action = "elder.create", module = "data", resourceType = "elderly_profile")
    public ApiResult<ElderService.ElderVO> create(@RequestBody ElderService.CreateCmd cmd) {
        return ApiResult.ok(elderService.create(cmd));
    }

    @PatchMapping("/{id}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.update", module = "data", resourceType = "elderly_profile")
    public ApiResult<ElderService.ElderVO> update(@PathVariable long id, @RequestBody ElderService.UpdateCmd cmd) {
        return ApiResult.ok(elderService.update(id, cmd));
    }

    @DeleteMapping("/{id}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.delete", module = "data", resourceType = "elderly_profile")
    public ApiResult<Void> delete(@PathVariable long id) {
        elderService.delete(id);
        return ApiResult.ok();
    }

    /** 档案导出 CSV（v4.9）：要求 data.elder.manage，比列表的 anyOf 更严——一次性拿走整表 */
    @GetMapping("/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.export", module = "data", resourceType = "elderly_profile")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) String status) {
        ElderService.CsvSheet sheet = elderService.eldersCsv(keyword, status);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + elderService.exportFileName(status) + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /** 批量置回公共池（v4.9）：整批全或无，在住档案归属随床位走 */
    @PostMapping("/bulk-public-pool")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bulk.public-pool", module = "data", resourceType = "elderly_profile")
    public ApiResult<ElderService.BulkPoolResult> bulkToPool(@RequestBody BulkPoolCmd cmd) {
        return ApiResult.ok(elderService.bulkToPool(cmd == null ? null : cmd.ids()));
    }

    // ---------------- 联系人 ----------------

    @GetMapping("/{id}/contacts")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.contact.list", module = "data", resourceType = "elder_contact")
    public ApiResult<List<ElderService.ContactVO>> contacts(@PathVariable long id) {
        return ApiResult.ok(elderService.contactsOf(id));
    }

    @PostMapping("/{id}/contacts")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.contact.create", module = "data", resourceType = "elder_contact")
    public ApiResult<ElderService.ContactVO> addContact(@PathVariable long id,
                                                        @RequestBody ElderService.ContactCmd cmd) {
        return ApiResult.ok(elderService.createContact(id, cmd));
    }

    @PatchMapping("/{id}/contacts/{cid}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.contact.update", module = "data", resourceType = "elder_contact")
    public ApiResult<ElderService.ContactVO> updateContact(@PathVariable long id, @PathVariable long cid,
                                                           @RequestBody ElderService.ContactCmd cmd) {
        return ApiResult.ok(elderService.updateContact(id, cid, cmd));
    }

    @DeleteMapping("/{id}/contacts/{cid}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.contact.delete", module = "data", resourceType = "elder_contact")
    public ApiResult<Void> deleteContact(@PathVariable long id, @PathVariable long cid) {
        elderService.deleteContact(id, cid);
        return ApiResult.ok();
    }

    // ---------------- 入住流水 ----------------

    @GetMapping("/{id}/admissions")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "elder.admission.list", module = "data", resourceType = "admission")
    public ApiResult<List<Admission>> admissions(@PathVariable long id) {
        return ApiResult.ok(admissionService.listByElder(id));
    }

    @PostMapping("/{id}/admissions")
    @RequiresPerm("data.bed.manage")
    @Audit(action = "elder.admission.create", module = "data", resourceType = "admission")
    public ApiResult<Admission> addAdmission(@PathVariable long id, @RequestBody AdmissionCmd cmd) {
        String type = cmd.type() == null ? "" : cmd.type().trim();
        return ApiResult.ok(switch (type) {
            case "ADMISSION" -> admissionService.admit(id, requireBed(cmd.toBedId()), cmd.reason());
            case "TRANSFER" -> admissionService.transfer(id, requireBed(cmd.toBedId()), cmd.reason());
            case "LEAVE" -> admissionService.leave(id, cmd.reason());
            case "DISCHARGE" -> admissionService.discharge(id, cmd.reason());
            default -> throw new com.kangyang.core.exception.BizException(
                    com.kangyang.core.web.ErrorCode.PARAM_INVALID,
                    "type 只能是 ADMISSION / TRANSFER / LEAVE / DISCHARGE");
        });
    }

    private static long requireBed(Long bedId) {
        if (bedId == null || bedId <= 0) {
            throw new com.kangyang.core.exception.BizException(
                    com.kangyang.core.web.ErrorCode.PARAM_INVALID, "该操作需要 toBedId");
        }
        return bedId;
    }

    public record AdmissionCmd(String type, Long toBedId, String reason) {
    }

    // ---------------- 评估 ----------------

    @GetMapping("/{id}/assessments")
    @RequiresPerm("data.assess.manage")
    @Audit(action = "elder.assessment.list", module = "data", resourceType = "assessment")
    public ApiResult<List<Assessment>> assessments(@PathVariable long id,
                                                   @RequestParam(required = false) String type) {
        return ApiResult.ok(assessmentService.listByElder(id, type));
    }

    @PostMapping("/{id}/assessments")
    @RequiresPerm("data.assess.manage")
    @Idempotent(bizType = "assessment.create", ttlSeconds = 120)
    @Audit(action = "elder.assessment.create", module = "data", resourceType = "assessment")
    public ApiResult<Assessment> addAssessment(@PathVariable long id, @RequestBody AssessmentService.Cmd cmd) {
        return ApiResult.ok(assessmentService.create(id, cmd));
    }

    /** 批量置公共池请求体 */
    public record BulkPoolCmd(List<Long> ids) {
    }

    // ---------------- 费用账单（v5.60 / L2 最小纵切） ----------------

    @GetMapping("/{id}/bills")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.list", module = "data", resourceType = "fee_bill")
    public ApiResult<List<FeeBill>> bills(@PathVariable long id) {
        return ApiResult.ok(feeService.listByElder(id));
    }

    @GetMapping("/{id}/bills/{billId}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.get", module = "data", resourceType = "fee_bill")
    public ApiResult<FeeBill> bill(@PathVariable long id, @PathVariable long billId) {
        return ApiResult.ok(feeService.getOfElder(id, billId));
    }

    /** 生成某月账单：period=YYYY-MM。同老人同月幂等，返回体带 repeat 说明「是新建还是早就出过」 */
    @PostMapping("/{id}/bills/generate")
    @RequiresPerm("data.elder.manage")
    @Idempotent(bizType = "fee.bill.generate", ttlSeconds = 120)
    @Audit(action = "elder.bill.generate", module = "data", resourceType = "fee_bill")
    public ApiResult<FeeService.GenResult> generateBill(@PathVariable long id,
                                                        @RequestParam String period) {
        return ApiResult.ok(feeService.generate(id, period));
    }
}
