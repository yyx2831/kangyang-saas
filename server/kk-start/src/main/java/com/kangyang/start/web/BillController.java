package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.RequiresPerm;
import com.kangyang.core.web.ApiResult;
import com.kangyang.start.service.FeeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * v5.61：月度账目汇总，只读。
 *
 * <p>为什么不挂在 {@code /elders/{id}} 下：这不是某一位老人的数据，而是「这个月你这个范围里出了多少账」。
 * 权限点沿用 {@code data.elder.manage}（与账单列表/明细同一个），不新增权限点。</p>
 */
@RestController
@RequestMapping("/api/v1/bills")
public class BillController {

    private final FeeService feeService;

    public BillController(FeeService feeService) {
        this.feeService = feeService;
    }

    /** {@code period} 可空（空 = 当前月），传了只认 {@code YYYY-MM} */
    @GetMapping("/summary")
    @RequiresPerm("data.elder.manage")
    @Audit(action = "bill.summary", module = "data", resourceType = "fee_bill")
    public ApiResult<FeeService.Summary> summary(@RequestParam(required = false) String period) {
        return ApiResult.ok(feeService.summary(period));
    }
}
