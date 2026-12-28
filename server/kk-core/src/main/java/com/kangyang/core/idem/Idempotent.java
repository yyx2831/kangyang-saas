package com.kangyang.core.idem;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 幂等：客户端带 X-Idempotency-Key 请求头，同一租户同一 key 只执行一次。
 * 不带 header 时不做幂等，按普通请求执行。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Idempotent {

    String bizType() default "";

    int ttlSeconds() default 600;
}
