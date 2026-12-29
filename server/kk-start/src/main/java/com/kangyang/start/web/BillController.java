package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.service.FeeService;
import com.kangyang.start.service.PaymentService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * v5.61：月度账目汇总，只读。
 *
 * <p>为什么不挂在 {@code /elders/{id}} 下：这不是某一位老人的数据，而是「这个月你这个范围里出了多少账」。
 * 权限点沿用 {@code data.elder.manage}（与账单列表/明细同一个），不新增权限点。</p>
 *
 * <p>v5.67：<b>不写审计</b>。汇总是在账单表上的一次只读聚合，页面刷新、切账期、切换院区都会打一次；
 * 每打一次落一行 {@code audit_logs} 等于用浏览行为淹没审计表（v5.61–v5.66 期间实测已积累数十行
 * {@code bill.summary}）。汇总本身可由 {@code fee_bills}/{@code bill_items} 复算核对，
 * 不承担「谁改了什么」的留痕职责；<b>写操作</b>（出账、冲正）仍然由 {@code ElderController} 上的
 * {@code @Audit} 留痕。真要追踪「谁看了多少钱」，正确做法是按 (账号, 天, 账期) 去重，
 * 不属于本版。</p>
 *
 * <p>v5.82：汇总增加 CSV 导出（{@code GET /summary/export}）。<b>导出写审计</b>——
 * 与 {@code /summary} 不同：整张对账表被拿走是要能追溯的动作（同 {@code care.task.export} 的取舍）。
 * 只读查询不写、下载写，一条线划在「带走」上。</p>

 *
 * <p>v7.4：退款台账（{@code GET /refunds} 与 {@code /refunds/export}）。退款单在收款流水里也能看到，
 * 但流水按账期组织、分组合计只算有效收款，「退了多少、退给谁、这张单还剩多少多收」得另起一张表；
 * 口径见 {@code PaymentService#refundLedger}。查询不写审计、导出写——同 {@code /summary} 那条线。</p>

 *
 * <p>v7.6：批量退款（{@code POST /refunds/batch}）。不传 `ids` 时退当前账期 `GET /bills/aging` 的 
 * {@code overpaidBills}（只含有档案的多收单）；逐张调用单张退款、单张失败只记该条 error，**不整体回滚**——
 * 每张单的退款都独立成立（自己的负数单、自己的审计行、自己的状态推进），硬套一个大事务等于「一张不对整批白退」。</p>
 */
@RestController
@RequestMapping("/api/v1/bills")
public class BillController {

    private final FeeService feeService;
    private final PaymentService paymentService;

    public BillController(FeeService feeService, PaymentService paymentService) {
        this.feeService = feeService;
        this.paymentService = paymentService;
    }

    /**
     * {@code period} 可空（空 = 当前月），传了只认 {@code YYYY-MM}；
     * {@code operator}（v7.14）空／纯空白 = 不筛，{@code __none__} = 只看没记操作人的凭证。
     * 筛人只收窄收款，不收窄账单（账单上没有经手人）——口径写进响应的 {@code statusNote}。
     *
     * <p>{@code orgId}（v7.15）空 = 不筛；传了只看这个院区。<b>与筛人相反：院区在账上，所以账和钱一起收窄</b>
     * （应收、张数、老人数、已收、各分组都只剩这个院区那一份）。两层可叠加；范围外／不存在的院区
     * 不报错、整表回 0 行，回显的 {@code orgId}／{@code orgName} 仍是传进来的那个。</p>
     */
    @GetMapping("/summary")
    @RequiresPerm("data.elder.manage")
    public ApiResult<FeeService.Summary> summary(@RequestParam(required = false) String period,
                                                 @RequestParam(required = false) String operator,
                                                 @RequestParam(required = false) Long orgId) {
        return ApiResult.ok(feeService.summary(period, operator, orgId));
    }

    /**
     * 应收账款账龄（v6.5，只读）：把「还没收到的钱」按欠了多久分桶（未到期／0–30／31–60／61–90／90+）。
     *
     * <p>与 {@code /summary} 的唯一口径差别：**只认已出账（ISSUED）**——草稿还没到期、CANCELLED 的原单
     * 已被负数冲正单抵掉。账龄桶只含仍有未收余额的单；单张多收不进账龄、单独计入 {@code overpaid}。
     * v6.6 补 {@code worstOffenders}：只列已过期且仍有未收的单，按逾期天数降序取前 {@code topN} 条。
     * 不挂 {@code @Audit}：同 {@code /summary}，页面刷新会打很多次。</p>
     *
     * @param asOf 观察日（{@code yyyy-MM-dd}，缺省今天）；给它是为了让「40 天前欠着」可复现
     * @param topN 催收清单条数（1..100，缺省 20）；给 0 或 101 是「要一张空表」或「要全表」，两种都该明说
     *
     * <p><b>v7.16 补权限点</b>：这个端点从 v6.5 起一直没挂 {@code @RequiresPerm}，而拦截器对「无注解」的
     * 处理方法只验 token、连套餐权益都跳过——于是任何持 token 的账号（含 {@code t1staff} 这种一线账号）
     * 都能把整张应收／逾期／催收名单拉走，名单里带老人姓名、院区、欠款金额。契约 {@code l2-bill.yaml}
     * 从 v6.5 起就写着 403，代码这边从来没发生过。与 {@code /aging/export}、{@code /summary} 同一个权限点。</p>
     */
    @GetMapping("/aging")
    @RequiresPerm("data.elder.manage")
    public ApiResult<FeeService.AgingResult> aging(@RequestParam(required = false) String asOf,
                                                  @RequestParam(required = false) Integer topN) {
        return ApiResult.ok(feeService.aging(asOf, resolveTopN(topN)));
    }

    /**
     * 账龄导出 CSV（v6.7）：与 {@code GET /aging} 同一份计算，段 = 表头口径／合计／五桶／按院区／
     * 按护理档／多收／催收清单（含「共 N 张，这里显示前 M 张」）。权限与 {@code /aging} 同档；
     * 导出写审计（整张欠款名单被带走要能追溯），{@code /aging} 自己仍是只读不写。
     */
    @GetMapping("/aging/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "bill.aging.export", module = "data", resourceType = "fee_bill", dedupeDaily = true)
    public ResponseEntity<byte[]> exportAging(@RequestParam(required = false) String asOf,
                                              @RequestParam(required = false) Integer topN) {
        FeeService.CsvSheet sheet = feeService.agingCsv(asOf, resolveTopN(topN));
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + sheet.fileName() + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /**
     * 汇总导出 CSV（v5.82）：与 {@code GET /summary} 同一份计算，段 = 表头口径／合计／按院区／按护理档／按经手人。
     * 权限与 {@code /summary} 同档；{@code X-Report-Rows} 给明细行数（合计 + 各分组行），便于核对。
     * v7.14 起导出跟随 {@code operator}，v7.15 起再跟随 {@code orgId}（表头区多一行「筛选：院区，id 名字」）。
     */
    @GetMapping("/summary/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "bill.summary.export", module = "data", resourceType = "fee_bill", dedupeDaily = true)
    public ResponseEntity<byte[]> exportSummary(@RequestParam(required = false) String period,
                                                @RequestParam(required = false) String operator,
                                                @RequestParam(required = false) Long orgId) {
        FeeService.CsvSheet sheet = feeService.summaryCsv(period, operator, orgId);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + sheet.fileName() + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /**
     * 收款流水（v5.83）：某账期的全部收款单（含被冲回的原单与负数冲回单）。只读、不写审计——
     * 与 {@code /summary} 同一条线（页面刷新会打很多次）；导出才写。
     *
     * @param page     第几页（v7.10，从 1 开始，默认 1）
     * @param pageSize 每页条数（v7.10，默认 200、最大 500）
     * @param operator 经手人（v7.12）：精确匹配；传 __none__ 只看没记操作人的单
     */
    @GetMapping("/payments")
    @RequiresPerm("data.elder.manage")
    public ApiResult<PaymentService.Flow> payments(@RequestParam(required = false) String period,
                                                   @RequestParam(required = false) Long orgId,
                                                   @RequestParam(required = false) Integer page,
                                                   @RequestParam(required = false) Integer pageSize,
                                                   @RequestParam(required = false) String operator) {
        return ApiResult.ok(paymentService.flow(period, orgId, page, pageSize, operator));
    }

    /** 收款流水导出 CSV（v5.83）：与 {@code /payments} 同一份计算，导出写审计（整张流水被带走要能追溯） */
    @GetMapping("/payments/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "bill.payment.flow.export", module = "data", resourceType = "payment", dedupeDaily = true)
    public ResponseEntity<byte[]> exportPayments(@RequestParam(required = false) String period,
                                                 @RequestParam(required = false) Long orgId,
                                                 @RequestParam(required = false) String operator) {
        FeeService.CsvSheet sheet = paymentService.flowCsv(period, orgId, operator);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + sheet.fileName() + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /**
     * 批量退款（v7.6）：把当前账期的多收待退清单一次退完，或按给定 {@code ids} 逐张退。
     * 每张单各调一次 {@code PaymentService#refund}，单张失败只记该条的 {@code error}，**不整体回滚**。
     * 一次最多 200 张；{@code method} 必填（钱怎么出去的要能对上）。
     */
    @PostMapping("/refunds/batch")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "payment.refund.batch", module = "data", resourceType = "payment")
    public ApiResult<PaymentService.BatchRefundResult> batchRefund(
            @RequestBody PaymentService.BatchRefundCmd cmd) {
        return ApiResult.ok(paymentService.batchRefund(cmd));
    }

    /**
     * 退款台账（v7.4，只读）：某账期（可空 = 全部）、某院区（可空）、退款发生日期区间内的全部退款单，
     * 每行带原单应收／当前净收／累计已退／剩余多收／账单状态。不写审计——同 {@code /summary}。
     *
     * @param from {@code yyyy-MM-dd}，退款发生时间下界（含）
     * @param to   {@code yyyy-MM-dd}，退款发生时间上界（含当天）
     * @param page 第几页（v7.9，从 1 开始，默认 1）
     * @param pageSize 每页条数（v7.9，默认 200、最大 500）
     * @param operator 经手人（v7.11）：精确匹配；传 {@code __none__} 只看没记操作人的单
     */
    @GetMapping("/refunds")
    @RequiresPerm("data.elder.manage")
    public ApiResult<PaymentService.RefundLedger> refunds(@RequestParam(required = false) String period,
                                                         @RequestParam(required = false) Long orgId,
                                                         @RequestParam(required = false) String from,
                                                         @RequestParam(required = false) String to,
                                                         @RequestParam(required = false) Integer page,
                                                         @RequestParam(required = false) Integer pageSize,
                                                         @RequestParam(required = false) String operator) {
        return ApiResult.ok(paymentService.refundLedger(period, orgId, from, to, page, pageSize, operator));
    }

    /** 退款台账导出 CSV（v7.4）：与 {@code /refunds} 同一份计算；导出写审计（退钱的名单被带走要能追溯） */
    @GetMapping("/refunds/export")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "bill.refund.export", module = "data", resourceType = "payment", dedupeDaily = true)
    public ResponseEntity<byte[]> exportRefunds(@RequestParam(required = false) String period,
                                                @RequestParam(required = false) Long orgId,
                                                @RequestParam(required = false) String from,
                                                @RequestParam(required = false) String to,
                                                @RequestParam(required = false) String operator) {
        FeeService.CsvSheet sheet = paymentService.refundLedgerCsv(period, orgId, from, to, operator);
        byte[] body = ("\uFEFF" + sheet.text()).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "text/csv;charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + sheet.fileName() + "\"")
                .header("X-Report-Rows", String.valueOf(sheet.rows()))
                .body(body);
    }

    /** topN 的唯一解析口（{@code /aging} 与 {@code /aging/export} 共用——两处各写一遍判断迟早走岔） */
    private static int resolveTopN(Integer topN) {
        if (topN == null) {
            return 20;
        }
        if (topN < 1 || topN > 100) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "topN 须在 1..100 之间（收到 " + topN + "）：给 0 是要一张空表、给 101 是要全表，都不算催收清单");
        }
        return topN;
    }
}
