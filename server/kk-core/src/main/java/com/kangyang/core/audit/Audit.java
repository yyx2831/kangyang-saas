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

    /**
     * 读路径按「账号 + 动作 + 天」去重（v5.88）。默认 {@code false}——写类动作一条都不能省。
     *
     * <p>标真的读端点：同一账号、同一 action、同一自然日只写一条审计，靠 {@code audit_read_day}
     * 的 {@code INSERT IGNORE} 结果判定——插进去才算「今天第一次」。为什么不在 {@code audit_logs}
     * 上 count：十万行表没有合适的 (action, 当天, 账号) 索引，每次浏览都去 count 等于把审计问题
     * 换成性能问题。读路径的信噪比就在这里：审计要回答「谁改了哪张单、谁导出过台账」，
     * 不必回答「谁刷新了几次清单」。</p>
     */
    boolean dedupeDaily() default false;

    /**
     * 结果摘要取哪个值（v5.96）：一段 **SpEL 表达式**，方法**成功返回后**求值，根变量 {@code #result} 是返回值。
     * 默认空串 = 不落摘要（与 v5.96 之前的行为完全一致）。
     *
     * <p>为什么要有它：切面只记「谁、什么时候、对什么、成没成」，不记「这一次到底产生了什么」。
     * 手动触发的维护动作（清扫删了几行、快照记了几个租户几行）恰恰只产出数字，光有 {@code SUCCESS} 一行，
     * 事后翻审计只答得了「有人按过」，答不了「按出来的数对不对」。平台写类动作的 {@code after_digest}
     * 在 v5.96 之前一律 {@code null}，就是这个缺口。</p>
     *
     * <p>求值结果按 {@link SystemAuditWriter#toJson(Map)} 的形状落 {@code after_digest}：接受 {@link Map}
     * （键转字符串、值只留数字/字符串/null，日期时间转 ISO 字符串）或 Java record（按组件名取值）。
     * 求不出来、类型不认识、序列化后超 800 字符，一律**不落摘要**——审计留痕失败绝不能让业务请求跟着失败。</p>
     *
     * <p>写法示例（控制器返回 {@code ApiResult<T>}，业务数据在 {@code data}）：
     * {@code @Audit(action="...", after="#result.data")}。</p>
     */
    String after() default "";
}
