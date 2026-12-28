package com.kangyang.core.web;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.exception.LoginLockedException;
import com.kangyang.core.exception.TenantRequiredException;
import com.kangyang.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpRequestMethodNotSupportedException;

/**
 * 全局异常：所有异常都落成 ApiResult，不让堆栈漏给前端。
 * HTTP 状态按错误码映射，业务码放 body 里，前端自己判断。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(TenantRequiredException.class)
    public ResponseEntity<ApiResult<Void>> onTenantRequired(TenantRequiredException e) {
        return ResponseEntity.badRequest()
                .body(ApiResult.fail(ErrorCode.TENANT_REQUIRED, e.getMessage()));
    }

    /**
     * 登录被临时锁定（v5.5）：429 + {@code Retry-After} 头 + body 里 {@code data.retryAfterSeconds}。
     *
     * <p>两处都给，是因为它们面向不同消费者：{@code Retry-After} 是 HTTP 标准（网关/脚本读它），
     * {@code data} 是前端读的——只给头，前端要么解析头（axios 里得专门拿），要么从话术里正则抠数字。</p>
     */
    @ExceptionHandler(LoginLockedException.class)
    public ResponseEntity<ApiResult<java.util.Map<String, Object>>> onLoginLocked(LoginLockedException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(e.getRetryAfterSeconds()))
                .body(new ApiResult<>(ErrorCode.TOO_MANY_REQUESTS.getCode(), e.getMessage(),
                        java.util.Map.of("retryAfterSeconds", e.getRetryAfterSeconds())));
    }

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResult<Void>> onBiz(BizException e) {
        ErrorCode ec = e.getErrorCode();
        return ResponseEntity.status(httpStatusOf(ec))
                .body(ApiResult.fail(ec, e.getMessage()));
    }


    /**
     * 查询参数类型不对（v5.29）：`?shiftDate=bad-date` 这类以前一路落到 500「服务内部错误」，
     * 前端只能看到 traceId，既不知道是自己传错还是服务挂了。类型转换失败是纯客户端问题，
     * 一律 400 + 指出哪个参数、哪个值、期望什么格式。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResult<Void>> onTypeMismatch(MethodArgumentTypeMismatchException e) {
        String name = e.getName();
        Object value = e.getValue();
        String expect = "日期要写成 2026-12-27 这样";
        if ("page".equals(name) || "size".equals(name) || "id".equals(name)) {
            expect = "这里要整数";
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResult.fail(ErrorCode.PARAM_INVALID,
                        "参数 " + name + " 的值「" + value + "」不合法（" + expect + "）"));
    }

    /** 禁删 / 只增不改的表被调了 PATCH 或 DELETE：这是 405，不该落到 500。 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResult<Void>> onMethod(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResult.fail(ErrorCode.METHOD_NOT_ALLOWED,
                        "该资源不支持 " + e.getMethod() + " 方法（不可变表只允许新增）"));
    }

    /**
     * 路径不存在：{@code NoResourceFoundException}（Spring 6.1+ 对「没有匹配的 handler 也没有静态资源」抛的）
     * **不**是 {@link ErrorResponseException} 的子类，必须单独接——只接父类它照样落到 500。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResult<Void>> onNoResource(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResult.fail(ErrorCode.NOT_FOUND, "接口不存在：" + e.getResourcePath()));
    }

    /**
     * Spring MVC 自己抛的 4xx（参数类型不对、缺必填参数…）：按它原本的状态码回，别兜成 500。
     *
     * <p>v4.7 起因：`GET /api/v1/audit-logs`（这个接口本来就不存在）落到 {@code NoResourceFoundException}，
     * 被下面的 {@code Exception → 500} 兜住，于是「路径写错」看起来像「服务崩了」，排查方向被带偏——
     * 谁也不会想到 500 的真相是 404。这一条把「不存在的接口」明确回成 404。</p>
     */
    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ApiResult<Void>> onSpring(ErrorResponseException e) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        if (status == null || !status.isError()) {
            status = HttpStatus.BAD_REQUEST;
        }
        ErrorCode ec = switch (status.value()) {
            case 400 -> ErrorCode.PARAM_INVALID;
            case 401 -> ErrorCode.UNAUTHORIZED;
            case 403 -> ErrorCode.FORBIDDEN;
            case 404 -> ErrorCode.NOT_FOUND;
            case 405 -> ErrorCode.METHOD_NOT_ALLOWED;
            default -> status.is4xxClientError() ? ErrorCode.BIZ_ERROR : ErrorCode.INTERNAL;
        };
        String detail = e.getBody().getDetail();
        String msg = detail != null && !detail.isBlank() ? detail : (e.getMessage() == null ? status.getReasonPhrase() : e.getMessage());
        return ResponseEntity.status(status).body(ApiResult.fail(ec, msg));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResult<Void>> onOther(Exception e) {
        String traceId = TenantContext.currentTraceId();
        log.error("未捕获异常 traceId={}", traceId, e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResult.fail(ErrorCode.INTERNAL, "服务内部错误，traceId=" + traceId));
    }

    private HttpStatus httpStatusOf(ErrorCode ec) {
        return switch (ec) {
            case PARAM_INVALID, TENANT_REQUIRED, BIZ_ERROR -> HttpStatus.BAD_REQUEST;
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case FORBIDDEN, ENTITLEMENT -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case METHOD_NOT_ALLOWED -> HttpStatus.METHOD_NOT_ALLOWED;
            case IDEMPOTENT_REPLAY -> HttpStatus.CONFLICT;
            case TOO_MANY_REQUESTS -> HttpStatus.TOO_MANY_REQUESTS;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
