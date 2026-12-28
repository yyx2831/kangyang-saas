package com.kangyang.core.exception;

/**
 * 登录被临时锁定（v5.5）。单独一种异常而不复用 {@link BizException}，因为 429 还要带
 * {@code Retry-After} 响应头，前端按钮要据此显示倒计时——这个秒数是协议层信息，不该塞进话术里让前端去猜。
 */
public class LoginLockedException extends RuntimeException {

    private final long retryAfterSeconds;

    public LoginLockedException(long retryAfterSeconds) {
        super("登录尝试次数过多，已临时锁定，请 " + retryAfterSeconds + " 秒后再试");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
