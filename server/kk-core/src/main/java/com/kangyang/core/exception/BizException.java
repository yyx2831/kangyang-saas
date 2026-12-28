package com.kangyang.core.exception;

import com.kangyang.core.web.ErrorCode;

/**
 * 业务异常。不要用 RuntimeException 兜业务错误，否则全局处理器无法区分 500 和 4xx。
 */
public class BizException extends RuntimeException {

    private final ErrorCode errorCode;

    public BizException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public BizException(String message) {
        this(ErrorCode.BIZ_ERROR, message);
    }

    public ErrorCode getErrorCode() { return errorCode; }
}
