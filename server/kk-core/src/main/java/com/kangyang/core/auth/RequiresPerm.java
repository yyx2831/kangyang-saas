package com.kangyang.core.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 权限点校验：标注的接口要求当前用户持有对应权限点（permissions.code）。
 * 权限点来自登录时写进 token 的 perms，请求内不查库。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequiresPerm {

    /** 如 core.user.manage；与 anyOf 二选一 */
    String value() default "";

    /** 任一命中即可，如 {"data.care.manage","data.care.execute"}；与 value 二选一 */
    String[] anyOf() default {};
}
