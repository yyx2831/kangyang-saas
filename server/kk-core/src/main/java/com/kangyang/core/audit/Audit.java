package com.kangyang.core.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 审计埋点：标注的接口每次调用都往 audit_logs 落一行。
 * 只记摘要，不落敏感原文（§3.3 日志脱敏）。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Audit {

    /** 动作名，如 user.list / org.create */
    String action();

    String module() default "";

    String resourceType() default "";

    /**
     * 对象 id 取第几个入参（从 0 起）：{@code @Audit(resourceType="tenant", resourceIdArg=0)} 会把第一个
     * {@code long id} 写进 {@code audit_logs.resource_id}。
     *
     * <p>用「位置」而不是「参数名」：参数名依赖编译期 {@code -parameters}，换个构建工具就静默取不到，
     * 位置在签名上看得见、改方法签名时会立刻编译失败提醒你同步。默认 {@code -1} = 不落对象 id
     * （列表类、聚合类动作没有单一对象）。</p>
     */
    int resourceIdArg() default -1;

    /**
     * 失败时是否跳过写库（v5.7）。默认 {@code false}（保持 v1 以来「失败也留痕」的行为）。
     *
     * <p>唯一该标 {@code true} 的是<b>登录</b>：登录失败是攻击者能无限制造的输入，每失败一次写一行
     * 等于给撞库者一个免费的写放大（实测：v5.6 前 {@code platform.login} 的 ERROR 行已累积 226 条）。
     * 失败留痕改由「锁定事件」承担——一次锁定才写一行，且带每分钟上限（见 {@code LoginLockAuditor}）。</p>
     */
    boolean skipOnError() default false;
}
