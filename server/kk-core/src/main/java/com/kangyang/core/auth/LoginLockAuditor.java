package com.kangyang.core.auth;

import com.kangyang.core.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.LocalDate;

/**
 * 登录锁定事件审计（v5.7）：一次锁定写一行 {@code auth.login.lock}，跨实例、可追溯。
 *
 * <p>v5.5/v5.6 刻意不写审计，理由是「失败写库＝给攻击者一个免费的写放大」。v5.6 做台账时才发现这个理由
 * 只对了一半：租户登录确实一行不写，但<b>平台登录本来就挂着 {@code @Audit}</code> —— 每次失败都落一行
 * ERROR（实测 v5.6 前已累积 226 条）。所以本版不是「从 0 到 1 加写库」，而是<b>把写放大从「每次失败一行」
 * 缩成「每次锁定一行」</b>，并给登录端点标上 {@code skipOnError}。</p>
 *
 * <p>三个必须一起成立的设计：</p>
 * <ol>
 *   <li><b>一次锁定只写一条</b>：只由 {@code bump} 返回 true 的那一次触发——同一条锁期间再撞多少次都不写；</li>
 *   <li><b>每分钟上限</b>（默认 20 条）：万一整片网段被扫、几十个账号同时被锁，审计表也不会被一秒钟灌满。
 *       超出上限的事件<b>丢弃但计数</b>（{@link #dropped()}，台账页显示「超频丢弃 N 条」），不做静默；</li>
 *   <li><b>条目内容只放脱敏摘要</b>：维度、租户编码、用户名、<b>打码后的</b> IP、失败次数、锁秒数、原因。
 *       完整 IP 不进审计（与 v5.6 台账同一条口径）。</li>
 * </ol>
 *
 * <p>{@code tenant_id} 固定写 <b>0</b>：登录发生在拿到 token 之前，没有可信的租户上下文；登录安全事件本来
 * 就归平台平面（运营要跨租户看「谁在被打」），写 0 才出现在平台审计页（{@code auditCond} 只查 0）。</p>
 *
 * <p>JSON 手写而不引 Jackson：{@code kk-core} 的依赖里没有 Jackson（它在 {@code kk-start}），为了四个字符串
 * 引一整个序列化库不划算——但转义必须自己做对，否则用户名里的引号会把 {@code after_digest} 写坏。</p>
 */
@Component
public class LoginLockAuditor {

    private static final Logger log = LoggerFactory.getLogger(LoginLockAuditor.class);

    /** 审计动作名：一次锁定一行。 */
    public static final String ACTION = "auth.login.lock";

    private final JdbcTemplate jdbc;
    private final int maxPerMinute;
    private final int retainYears;
    /**
     * 实例标识（v5.8）：同一份审计表被多台实例写，汇总时得能分清「这把锁是哪台机器锁的」。
     * 配置 {@code kangyang.instance.id} 优先（部署时写 {@code kk-38080} 这类有意义的名字）；
     * 留空则用运行时 {@code pid@host}——不配也能区分，只是名字不好看。
     */
    private final String instanceId;

    /** 当前这一分钟（毫秒窗口）的写入计数与累计丢弃数，只在 {@code synchronized} 里读写。 */
    private long windowStartMs = 0L;
    private int countInWindow = 0;
    private int droppedTotal = 0;

    public LoginLockAuditor(JdbcTemplate jdbc,
                            @Value("${kangyang.auth.login-guard.audit-max-per-minute:20}") int maxPerMinute,
                            @Value("${kangyang.audit.retain-years:6}") int retainYears,
                            @Value("${kangyang.instance.id:}") String configuredInstanceId) {
        this.jdbc = jdbc;
        this.maxPerMinute = Math.max(1, maxPerMinute);
        this.retainYears = retainYears;
        this.instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
                ? ManagementFactory.getRuntimeMXBean().getName()
                : configuredInstanceId.trim();
    }

    /** 本实例标识（写进审计明细的 {@code instance} 字段，也回给台账页）。 */
    public String instanceId() {
        return instanceId;
    }

    /**
     * 记一次锁定。{@code dimension} 取 {@code ACCOUNT} / {@code IP}；{@code ipMasked} 必须是<b>已打码</b>的地址。
     */
    public void onLock(String dimension, String tenantCode, String username, String ipMasked,
                       int failures, long lockSeconds, String reason) {
        if (!allow()) {
            return;
        }
        try {
            jdbc.update("""
                    insert into audit_logs
                      (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                       after_digest, result, ip, trace_id, retain_until)
                    values (0, null, null, ?, 'auth', 'login_lock', null, ?, 'DENIED', ?, ?, ?)
                    """,
                    ACTION,
                    digest(instanceId, dimension, tenantCode, username, ipMasked, failures, lockSeconds, reason),
                    ipMasked,
                    TenantContext.currentTraceId(),
                    LocalDate.now().plusYears(retainYears));
        } catch (Exception e) {
            // 审计写失败只打日志，绝不影响登录流程（和 AuditAspect 同一条原则）
            log.warn("锁定事件审计写入失败 dimension={} tenant={} user={}", dimension, tenantCode, username, e);
        }
    }

    /** 本实例因超频被丢弃的条数（只增不减，重启归零），给台账页显示。 */
    public int dropped() {
        synchronized (this) {
            return droppedTotal;
        }
    }

    /** 分钟窗口令牌：放行 +1 并返回 true；超限则 +1 丢弃并返回 false。 */
    private boolean allow() {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - windowStartMs >= 60_000L) {
                windowStartMs = now;
                countInWindow = 0;
            }
            if (countInWindow >= maxPerMinute) {
                droppedTotal++;
                return false;
            }
            countInWindow++;
            return true;
        }
    }

    private static String digest(String instance, String dimension, String tenantCode, String username,
                                 String ipMasked, int failures, long lockSeconds, String reason) {
        return "{\"instance\":" + str(instance)
                + ",\"dimension\":" + str(dimension)
                + ",\"tenantCode\":" + str(tenantCode)
                + ",\"username\":" + str(username)
                + ",\"ipMasked\":" + str(ipMasked)
                + ",\"failures\":" + failures
                + ",\"lockSeconds\":" + lockSeconds
                + ",\"reason\":" + str(reason) + "}";
    }

    private static String str(String s) {
        return s == null ? "null" : "\"" + esc(s) + "\"";
    }

    /** JSON 字符串转义：反斜杠、引号、以及所有 0x00–0x1F 控制字符。 */
    private static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
