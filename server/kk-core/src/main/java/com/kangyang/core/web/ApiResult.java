package com.kangyang.core.web;

/**
 * 统一响应体。所有接口只回这个壳，业务数据放 data。
 */
public class ApiResult<T> {

    private int code;
    private String message;
    private T data;

    public ApiResult() {
    }

    public ApiResult(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(ErrorCode.OK.getCode(), "ok", data);
    }

    public static ApiResult<Void> ok() {
        return new ApiResult<>(ErrorCode.OK.getCode(), "ok", null);
    }

    public static <T> ApiResult<T> fail(ErrorCode ec) {
        return new ApiResult<>(ec.getCode(), ec.getDefaultMessage(), null);
    }

    public static <T> ApiResult<T> fail(ErrorCode ec, String message) {
        return new ApiResult<>(ec.getCode(), message, null);
    }

    public int getCode() { return code; }
    public void setCode(int code) { this.code = code; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public T getData() { return data; }
    public void setData(T data) { this.data = data; }
}
