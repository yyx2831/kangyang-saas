package com.kangyang.core.web;

/**
 * 错误码。业务码与 HTTP 状态分开：HTTP 表达协议层，code 表达业务层。
 */
public enum ErrorCode {

    OK(0, "ok"),
    PARAM_INVALID(40001, "参数不合法"),
    TENANT_REQUIRED(40003, "缺少租户标识"),
    UNAUTHORIZED(40100, "未认证"),
    FORBIDDEN(40300, "无权访问"),
    ENTITLEMENT(40301, "套餐未包含该功能"),
    NOT_FOUND(40400, "资源不存在"),
    METHOD_NOT_ALLOWED(40501, "方法不允许"),
    IDEMPOTENT_REPLAY(40901, "重复提交"),
    TOO_MANY_REQUESTS(42900, "尝试次数过多"),
    BIZ_ERROR(50001, "业务处理失败"),
    INTERNAL(50000, "服务内部错误");

    private final int code;
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public int getCode() { return code; }
    public String getDefaultMessage() { return defaultMessage; }
}
