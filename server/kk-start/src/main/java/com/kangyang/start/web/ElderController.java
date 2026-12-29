package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.idem.Idempotent;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.entity.Admission;
import com.kangyang.start.entity.Assessment;
import com.kangyang.start.entity.FeeBill;
import com.kangyang.start.entity.Payment;
import com.kangyang.start.service.AdmissionService;
import com.kangyang.start.service.AssessmentService;
import com.kangyang.start.service.ElderService;
import com.kangyang.start.service.FeeService;
import com.kangyang.start.service.PaymentService;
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
    private final PaymentService paymentService;

    public ElderController(ElderService elderService, AdmissionService admissionService,
                           AssessmentService assessmentService, FeeService feeService,
                           PaymentService paymentService) {
        this.elderService = elderService;
        this.admissionService = admissionService;
        this.assessmentService = assessmentService;
        this.feeService = feeService;
        this.paymentService = paymentService;
    }

    @GetMapping
    @RequiresPerm(anyOf = {"data.elder.manage", "data.care.execute"})
    // v5.87：不挂 @Audit —— 读路径点一次写一行，实测该 action 已在审计表 2,946 行（这是「谁刷新了清单」，不是「谁改了什么」）
    public ApiResult<PageResult<ElderService.ElderVO>> list(@RequestParam(defaultValue = "1") long page,
                                                            @RequestParam(defaultValue = "20") long size,
                                                            @RequestParam(required = false) String keyword,
                                                            @RequestParam(required = false) String status) {
        return ApiResult.ok(elderService.list(page, size, keyword, status));
    }

    @GetMapping("/{id}")
    @RequiresPerm(anyOf = {"data.elder.manage", "data.care.execute"})
    // v5.87：不挂 @Audit —— 读路径点一次写一行，实测该 action 已在审计表 5,404 行（这是「谁刷新了清单」，不是「谁改了什么」）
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
    @Audit(action = "elder.export", module = "data", resourceType = "elderly_profile", dedupeDaily = true)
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
    @Audit(action = "elder.contact.list", module = "data", resourceType = "elder_contact", dedupeDaily = true)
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
    @Audit(action = "elder.admission.list", module = "data", resourceType = "admission", dedupeDaily = true)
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
    @Audit(action = "elder.assessment.list", module = "data", resourceType = "assessment", dedupeDaily = true)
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
    @Audit(action = "elder.bill.list", module = "data", resourceType = "fee_bill", dedupeDaily = true)
    public ApiResult<List<FeeBill>> bills(@PathVariable long id) {
        return ApiResult.ok(feeService.listByElder(id));
    }

    /**
     * 单张账单导出 CSV（v7.7）：抬头 + 明细行 + 合计核对 + 注与提示。
     *
     * <p>与 {@code GET /elders/{id}/bills/{billId}} 同一份计算（直接复用 {@code FeeService#billCsv}），
     * 不另算一套。写审计 {@code elder.bill.export}——「给家属的那张单被带走」要能追溯；
     * {@code X-Report-Rows} 是明细行数（不含抬头与空行）。</p>
     */
    @GetMapping("/{id}/bills/{billId}/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.export", module = "data", resourceType = "fee_bill", dedupeDaily = true)
    public ResponseEntity<byte[]> exportBill(@PathVariable long id, @PathVariable long billId) {
        FeeService.CsvSheet sheet = feeService.billCsv(id, billId);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + sheet.fileName() + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }
    @GetMapping("/{id}/bills/{billId}")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.get", module = "data", resourceType = "fee_bill", dedupeDaily = true)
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

    /**
     * 出账一张账单（v5.79）：{@code DRAFT → ISSUED}，同时记下发出这一刻（{@code issued_at}）。
     *
     * <p>为什么和「生成」分开：生成只是把价算出来，出账是「发给家属、开始要钱」的对外承诺。
     * 合成一步以后就做不到「先批量算、隔天再发」。方案 §4.92 把收款拆成 vA/vB/vC，这是 vA。</p>
     *
     * <p>幂等靠状态：再点一次 → 200 + {@code repeat=true}，返回同一张且不改写 {@code issuedAt}。</p>
     */
    @PostMapping("/{id}/bills/{billId}/issue")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.issue", module = "data", resourceType = "fee_bill")
    public ApiResult<FeeService.IssueResult> issueBill(@PathVariable long id, @PathVariable long billId) {
        return ApiResult.ok(feeService.issue(id, billId));
    }

    /**
     * 冲正一张账单（v5.66）：出负数红冲单，原单置 CANCELLED。
     *
     * <p>原因走 query 而不是 body：无 body 的 POST 若被客户端带上
     * {@code application/x-www-form-urlencoded}，{@code @RequestBody} 会直接 500
     * （HttpMediaTypeNotSupportedException，2026-12-28 实测），这里与 generate 用 query 的写法保持一致。</p>
     *
     * <p>幂等靠状态：同一张原单第二次冲正 → 400（已 CANCELLED），不会出第二张。</p>
     */
    @PostMapping("/{id}/bills/{billId}/reverse")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.reverse", module = "data", resourceType = "fee_bill")
    public ApiResult<FeeService.ReverseResult> reverseBill(@PathVariable long id, @PathVariable long billId,
                                                           @RequestParam(required = false) String reason) {
        return ApiResult.ok(feeService.reverse(id, billId, reason));
    }

    // ---------------- 收款流水（v5.80 / §4.92 的 vB） ----------------

    @GetMapping("/{id}/bills/{billId}/payments")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "elder.bill.payment.list", module = "data", resourceType = "payment", dedupeDaily = true)
    public ApiResult<List<Payment>> payments(@PathVariable long id, @PathVariable long billId) {
        return ApiResult.ok(paymentService.list(id, billId));
    }

    /**
     * 收一笔钱（v5.80）：只能收已出账（ISSUED）的账单；钱够了账单自己变 SETTLED。
     *
     * <p>幂等靠唯一键：同回单号、同金额再录一次 → 200 + {@code repeat=true}，不新增记账；
     * 同回单号但金额不同 → 400（同一笔钱不要录两次，也不要把两笔不同金额塞进一个回单号）。
     * 现金没有回单号，不去重（来几笔就是几笔），但每笔都记操作人与时间。</p>
     */
    @PostMapping("/{id}/bills/{billId}/payments")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "payment.create", module = "data", resourceType = "payment")
    public ApiResult<PaymentService.CreateResult> createPayment(@PathVariable long id, @PathVariable long billId,
                                                               @RequestBody PaymentService.CreateCmd cmd) {
        return ApiResult.ok(paymentService.create(id, billId, cmd));
    }

    /**
     * 冲回一笔收款（v5.80）：记一条负数单、原收款置 REVERSED；若账单已结清而钱掉回应收之下，退回 ISSUED。
     *
     * <p>原因走 query，与 {@code /reverse} 同一个理由：无 body 的 POST 带 form-urlencoded 会让
     * {@code @RequestBody} 直接 500（v5.66 实测过的坑，不再踩一次）。</p>
     */
    @PostMapping("/{id}/bills/{billId}/payments/{paymentId}/reverse")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "payment.reverse", module = "data", resourceType = "payment")
    public ApiResult<PaymentService.ReverseResult> reversePayment(@PathVariable long id, @PathVariable long billId,
                                                                  @PathVariable long paymentId,
                                                                  @RequestParam(required = false) String reason) {
        return ApiResult.ok(paymentService.reverse(id, billId, paymentId, reason));
    }

    /**
     * 退一笔多收（v7.3）：给「已收 > 应收」的单记一条负数收款、钱退给家属；{@code refundAmount} 缺省 = 退全部多收。
     *
     * <p>与冲回的分界线：冲回是「这笔收错了」（原单置 REVERSED、负数单指向它），退款是「收多了要退」（原收款单原样保留、
     * 只加一条 {@code amount < 0} 的负数单）。回单号走独立键空间（{@code REF:}），与收款同号不串；
     * 退完多收后账龄里的 {@code overpaid} 与「多收待退」清单自己消失。</p>
     */
    @PostMapping("/{id}/bills/{billId}/refund")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "payment.refund", module = "data", resourceType = "payment")
    public ApiResult<PaymentService.RefundResult> refundPayment(@PathVariable long id, @PathVariable long billId,
                                                               @RequestBody PaymentService.RefundCmd cmd) {
        return ApiResult.ok(paymentService.refund(id, billId, cmd));
    }
}
