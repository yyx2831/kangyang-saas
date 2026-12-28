package com.kangyang.core.tenant;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记"平台通道"接口：不要求租户标识，SQL 也不会被自动加 tenant_id 条件。
 * 只能用在平台级表（tenants / plans / platform_* 等），落到租户表就是越权，见 §3.3 白名单。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface TenantIgnore {
}
