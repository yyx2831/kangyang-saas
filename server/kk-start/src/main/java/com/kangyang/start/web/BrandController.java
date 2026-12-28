package com.kangyang.start.web;

import com.kangyang.core.auth.BrandBootstrapGuard;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.tenant.TenantIgnore;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ClientIp;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.start.service.BrandService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 租户侧品牌接口（T1.2）。
 *
 * <p>两个端点、两种身份：{@code /bootstrap} 匿名（登录页换肤用，路径已在
 * {@code JwtAuthInterceptor.PUBLIC_PATHS} 里放行）；{@code GET /api/v1/brand} 走租户 token，
 * tenantId 一律从 {@link TenantContext} 取，<b>不接受任何租户参数</b>——塞伪造的 tenantId/tenantCode
 * 也只会拿到自己的包。</p>
 *
 * <p>这里<b>一个 {@code @Audit} 都不挂</b>：读路径写审计等于给匿名端点一个免费写放大（v5.7 结论），
 * 品牌链路只有平台侧 PUT 留痕。</p>
 */
@RestController
@RequestMapping("/api/v1/brand")
public class BrandController {

    private final BrandService brandService;
    private final BrandBootstrapGuard guard;

    public BrandController(BrandService brandService, BrandBootstrapGuard guard) {
        this.brandService = brandService;
        this.guard = guard;
    }

    /**
     * 登录页品牌预取（匿名，防租户枚举）。
     *
     * <p>限流先于一切：超限直接 429 + {@code Retry-After}，话术不透露阈值与剩余次数。
     * 缺参 / 非法字符 / 超长编码共用同一句 40001，不让「哪种错法」变成探测信道。</p>
     */
    @GetMapping("/bootstrap")
    @TenantIgnore
    public ResponseEntity<ApiResult<BrandService.BrandPackage>> bootstrap(
            @RequestParam(value = "tenantCode", required = false) String tenantCode,
            HttpServletRequest request) {
        long retryAfter = guard.acquire(ClientIp.of(request));
        if (retryAfter > 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(retryAfter))
                    .body(ApiResult.fail(ErrorCode.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试"));
        }
        return ResponseEntity.ok(ApiResult.ok(brandService.bootstrap(tenantCode)));
    }

    /** 登录后读取当前租户品牌包；与 bootstrap 共用同一份 {@code packageOf}，不会出现两套白标。 */
    @GetMapping
    public ApiResult<BrandService.BrandPackage> current() {
        return ApiResult.ok(brandService.packageOf(TenantContext.requireTenantId()));
    }
}
