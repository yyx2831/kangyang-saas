package com.kangyang.core.exception;

/**
 * 没带租户标识（或不在平台通道却想跨租户）时抛出，由全局处理器转 400。
 */
public class TenantRequiredException extends RuntimeException {
    public TenantRequiredException(String message) {
        super(message);
    }
}
