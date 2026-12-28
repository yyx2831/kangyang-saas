package com.kangyang.core.auth;

import com.kangyang.core.exception.LoginLockedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 登录失败限流（v5.5）：防「拿一个密码字典慢慢撞」。
 *
 * <p>两条独立的路子，任一条触发都锁：</p>
 * <ol>
 *   <li><b>账号维度</b>（{@code 租户编码 + 用户名}）：默认 5 次失败 / 5 分钟窗口 → 锁 5 分钟。
 *       这是主力，撞库必然集中在同一个账号上；</li>
 *   <li><b>来源维度</b>（客户端 IP）：默认 40 次失败 / 5 分钟窗口 → 锁 5 分钟。
 *       挡「一个 IP 换着账号试」，阈值比账号维度高一个量级，因为同一个 NAT 后面的真实用户会互相连累。</li>
 * </ol>
 *
 * <p><b>键用「输入的原文」而不是库里的结果</b>：租户不存在 / 账号不存在 / 密码错三种情况落在同一个键上、
 * 同一个 401 话术（`AuthService#unauthorized` 本来就是统一的）。若只对「存在的账号」计数，
 * 计数行为本身就变成账号枚举的旁路——被限流说明账号存在，这比 401 统一话术泄露得更多。</p>
 *
 * <p><b>锁定时先判锁、再校验密码</strong>：锁着就直接 429，连 BCrypt 都不跑——既省 CPU（撞库是 CPU 攻击），
 * 也不给「锁定期间用正确密码试试」留探测面。所以 {@link #ensureNotLocked} 必须在 service 的第一行。</p>
 *
 * <p><b>只在内存里</b>，和 v5.3 的 `cache_epochs` 不同：这是「本进程正在挨打」的短期状态，跨实例共享没有意义
 * （A 实例被撞的计数拿到 B 实例去也不该锁 B 的正常用户），也不该每次失败写一次库。代价是
 * <b>多实例下每个实例各算一份</b>：同一 IP 打两个实例，实际能试的次数翻倍。这是已知边界，文档里明说。</p>
 *
 * <p><b>成功即清零</b>：真实用户打错一次再登对，不该留尾巴；同时把 IP 计数也清掉，
 * 否则「本地反复跑冒烟」会把同一 IP 的失败累积到阈值（本轮冒烟就踩过这个坑）。</p>
 *
 * <p><b>v5.7 起，锁定那一刻会落一行审计</b>（{@code auth.login.lock}，见 {@link LoginLockAuditor}）：
 * 一条锁只写一条、每分钟有上限、IP 先打码。内存台账（v5.6）回答「此刻谁被锁」，
 * 审计回答「过去谁被锁过」——重启即空的那份快照，靠这份持久记录补齐。</p>
 */
@Service
public class LoginGuard {

    private static final Logger log = LoggerFactory.getLogger(LoginGuard.class);

    /** 内存上限：超过就直接清一遍过期项；仍超则整体清空（宁可少锁几个人，也不能吃光堆）。 */
    private static final int MAX_ENTRIES = 10_000;

    /** 只用于台账打码：能匹配上就按 IPv4 处理，匹配不上按「其他来源」截断。 */
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");

    private final boolean enabled;
    private final int maxFailures;
    private final int ipMaxFailures;
    private final long windowNanos;
    private final long lockNanos;
    private final long lockSeconds;
    /** 锁定事件审计（v5.7）：用 ObjectProvider 取，拿不到就退化成「只打日志」（不影响限流本身）。 */
    private final ObjectProvider<LoginLockAuditor> auditor;

    private final ConcurrentHashMap<String, Bucket> map = new ConcurrentHashMap<>();

    public LoginGuard(@Value("${kangyang.auth.login-guard.enabled:true}") boolean enabled,
                      @Value("${kangyang.auth.login-guard.max-failures:5}") int maxFailures,
                      @Value("${kangyang.auth.login-guard.window-seconds:300}") long windowSeconds,
                      @Value("${kangyang.auth.login-guard.lock-seconds:300}") long lockSeconds,
                      @Value("${kangyang.auth.login-guard.ip-max-failures:40}") int ipMaxFailures,
                      ObjectProvider<LoginLockAuditor> auditor) {
        this.enabled = enabled;
        this.maxFailures = Math.max(1, maxFailures);
        this.ipMaxFailures = Math.max(1, ipMaxFailures);
        this.windowNanos = Math.max(1, windowSeconds) * 1_000_000_000L;
        this.lockNanos = Math.max(1, lockSeconds) * 1_000_000_000L;
        this.lockSeconds = Math.max(1, lockSeconds);
        this.auditor = auditor;
        if (!enabled) {
            log.warn("登录限流已关闭（kangyang.auth.login-guard.enabled=false）：仅限本地调试，生产必须开");
        }
    }

    /** 锁着就抛 {@link LoginLockedException}（带剩余秒数），没锁直接返回。必须在校验密码之前调用。 */
    public void ensureNotLocked(String tenantCode, String username, String clientIp) {
        if (!enabled) {
            return;
        }
        probe(accountKey(tenantCode, username));
        // 平台通道不判来源锁（v5.6）：见 isPlatform 的说明
        if (!isPlatform(tenantCode)) {
            probe(ipKey(clientIp));
        }
    }

    /** 记一次「凭据类失败」（租户/账号不存在、密码错都算）。返回是否本次触发锁定，仅供日志。 */
    public boolean recordFailure(String tenantCode, String username, String clientIp, String reason) {
        if (!enabled) {
            return false;
        }
        long now = System.nanoTime();
        sweepIfNeeded(now);
        boolean accountLocked = bump(accountKey(tenantCode, username), maxFailures, now);
        boolean ipLocked = !isPlatform(tenantCode) && bump(ipKey(clientIp), ipMaxFailures, now);
        if (accountLocked || ipLocked) {
            log.warn("登录失败达到阈值，已锁定 {} 秒：tenant={} user={} ip={} 原因={} 账号锁={} 来源锁={}",
                    lockSeconds, tenantCode, username, clientIp, reason, accountLocked, ipLocked);
            auditLock(accountLocked, ipLocked, tenantCode, username, clientIp, reason);
        } else {
            log.debug("登录失败：tenant={} user={} ip={} 原因={}", tenantCode, username, clientIp, reason);
        }
        return accountLocked || ipLocked;
    }

    /**
     * 锁定事件落审计（v5.7）：<b>只在这一次把桶锁上时写</b>（{@code bump} 返回 true 天然保证一条锁一行），
     * 且带每分钟上限。IP 一律传打码后的形态——审计里的 IP 和台账里看到的是同一个口径。
     */
    private void auditLock(boolean accountLocked, boolean ipLocked, String tenantCode, String username,
                           String clientIp, String reason) {
        LoginLockAuditor a = auditor.getIfAvailable();
        if (a == null) {
            return;
        }
        String masked = maskIp(clientIp);
        String tenant = isPlatform(tenantCode) ? null : tenantCode;
        if (accountLocked) {
            a.onLock("ACCOUNT", tenant, username, masked, maxFailures, lockSeconds, reason);
        }
        if (ipLocked) {
            a.onLock("IP", null, null, masked, ipMaxFailures, lockSeconds, reason);
        }
    }

    /** 登录成功：账号键与来源键一起清零，不留尾巴（平台通道只清账号键，见 {@link #isPlatform}）。 */
    public void recordSuccess(String tenantCode, String username, String clientIp) {
        if (!enabled) {
            return;
        }
        map.remove(accountKey(tenantCode, username));
        // 平台通道不进来源计数，成功时也不去动来源键（那个键属于租户通道的撞库账）
        if (!isPlatform(tenantCode)) {
            map.remove(ipKey(clientIp));
        }
    }

    /** 剩余锁定秒数（同一套键，只读），给测试/文档核对用；没锁返回 0。 */
    public long lockLeftSeconds(String tenantCode, String username, String clientIp) {
        if (!enabled) {
            return 0;
        }
        long now = System.nanoTime();
        long a = leftOf(accountKey(tenantCode, username), now);
        return isPlatform(tenantCode) ? a : Math.max(a, leftOf(ipKey(clientIp), now));
    }

    /**
     * 平台通道（没有租户编码）只走账号维度、<b>不进来源维度</b>（v5.6）。
     *
     * <p>原因是做台账时才看见的一个真缺陷：来源锁对同 IP 的人是连坐的，而运营<b>往往和攻击者同出口</b>
     * （同一个办公网 / 同一台机器）。若平台通道也判来源锁，一旦租户侧被撞满 40 次，运营就被锁在门外——
     * 「最需要看台账的时候进不去」，而这正是台账存在的前提。平台账号只有几个，账号维度 5 次足够拦；
     * 撞「不存在的平台账号」没有收益（401 统一话术，拿不到任何信息）。</p>
     */
    private boolean isPlatform(String tenantCode) {
        return tenantCode == null || tenantCode.isBlank();
    }

    /**
     * 只读快照（v5.6）：当前**被锁**的桶 + 阈值配置回显，给平台台账页看。
     *
     * <p><b>只读是硬约束</b>：不清理过期条目、不重置窗口、不动 {@code failures}、也不
     * {@code remove} 任何键。观测一旦有副作用，读者就改变了被观测对象——这一条和 v5.4 的
     * `cache` 块同源（那边更狠：顺序一颠倒，面板会被自己的读操作修好）。</p>
     *
     * <p>两个刻意的取舍：① <b>只列锁定中的桶</b>，不列「错了几次还没到阈值」的——那是风声，不是事故，
     * 列出来只会制造噪音；② <b>IP 打码</b>：IPv4 保留前两段（{@code 127.0.*.*}），够运营判断「是不是同一来源」，
     * 又不至于把一整份来源地址摆在大屏上。</p>
     */
    public Map<String, Object> snapshot() {
        long now = System.nanoTime();
        List<Map<String, Object>> locks = new ArrayList<>();
        int lockedAccounts = 0;
        int lockedIps = 0;
        for (Map.Entry<String, Bucket> entry : map.entrySet()) {
            int failures;
            long left;
            synchronized (entry.getValue()) {
                failures = entry.getValue().failures;
                left = entry.getValue().lockLeftSeconds(now);
            }
            if (left <= 0L) {
                continue;
            }
            String key = entry.getKey();
            Map<String, Object> row = new LinkedHashMap<>();
            if (key.startsWith("a|")) {
                // 键是 `a|租户编码大写|用户名小写`，split limit=3 才不会被用户名里的竖线带跑
                String[] parts = key.split("\\|", 3);
                String tenant = parts.length > 1 ? parts[1] : "";
                String user = parts.length > 2 ? parts[2] : "";
                lockedAccounts++;
                row.put("dimension", "ACCOUNT");
                row.put("tenantCode", tenant);
                row.put("username", user);
                row.put("ipMasked", null);
            } else {
                lockedIps++;
                row.put("dimension", "IP");
                row.put("tenantCode", null);
                row.put("username", null);
                row.put("ipMasked", maskIp(key.length() > 2 ? key.substring(2) : ""));
            }
            row.put("failures", failures);
            row.put("lockLeftSeconds", left);
            locks.add(row);
        }
        // 剩余锁定时间长的排前面：运营最该关注「刚被锁、还要等最久」的那些
        locks.sort((a, b) -> Long.compare((Long) b.get("lockLeftSeconds"), (Long) a.get("lockLeftSeconds")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("accountMaxFailures", maxFailures);
        out.put("ipMaxFailures", ipMaxFailures);
        out.put("windowSeconds", windowNanos / 1_000_000_000L);
        out.put("lockSeconds", lockSeconds);
        out.put("entries", map.size());
        out.put("lockedAccounts", lockedAccounts);
        out.put("lockedIps", lockedIps);
        // 超频丢弃数（v5.7）：锁定事件审计有每分钟上限，丢了多少必须看得见，不做静默
        LoginLockAuditor a = auditor.getIfAvailable();
        out.put("droppedAudits", a == null ? 0 : a.dropped());
        out.put("locks", locks);
        return out;
    }

    /** IPv4 保留前两段；其他形态（IPv6 / 空 / 解析不出）截断后加 `***`，都不给完整地址。 */
    private String maskIp(String ip) {
        if (ip == null || ip.isBlank() || "-".equals(ip)) {
            return "未知来源";
        }
        String t = ip.trim();
        if (IPV4.matcher(t).matches()) {
            String[] parts = t.split("\\.");
            return parts[0] + "." + parts[1] + ".*.*";
        }
        return (t.length() <= 6 ? t : t.substring(0, 6)) + "***";
    }

    private void probe(String key) {
        Bucket b = map.get(key);
        if (b == null) {
            return;
        }
        long now = System.nanoTime();
        long left;
        synchronized (b) {
            left = b.lockLeftSeconds(now);
        }
        if (left > 0) {
            throw new LoginLockedException(left);
        }
    }

    private long leftOf(String key, long now) {
        Bucket b = map.get(key);
        if (b == null) {
            return 0;
        }
        synchronized (b) {
            return b.lockLeftSeconds(now);
        }
    }

    /** 命中 +1；到阈值就开锁。返回 true 表示「这一次把它锁上了」。 */
    private boolean bump(String key, int threshold, long now) {
        Bucket b = map.computeIfAbsent(key, k -> new Bucket(now));
        synchronized (b) {
            // 锁已释放：从零开始，不能带着「锁定前的 5 次」继续算（否则解封后再错一次就立刻再锁）
            if (b.lockUntilNanos > 0L && b.lockUntilNanos <= now) {
                b.failures = 0;
                b.lockUntilNanos = 0L;
                b.windowStartNanos = now;
            } else if (b.lockUntilNanos <= now && b.windowStartNanos + windowNanos <= now) {
                // 没锁过（或锁已清）但窗口过期：重新开一窗，避免「昨天错一次 + 今天错四次」被一起算进去
                b.failures = 0;
                b.windowStartNanos = now;
            }
            if (b.failures >= threshold) {
                // 阈值已到但还没开锁（理论上不该出现，防御性处理）：直接补一把锁
                b.lockUntilNanos = now + lockNanos;
                return true;
            }
            b.failures++;
            if (b.failures >= threshold) {
                b.lockUntilNanos = now + lockNanos;
                return true;
            }
            return false;
        }
    }

    private void sweepIfNeeded(long now) {
        if (map.size() < MAX_ENTRIES) {
            return;
        }
        Iterator<Map.Entry<String, Bucket>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Bucket b = it.next().getValue();
            boolean dead;
            synchronized (b) {
                dead = b.lockUntilNanos <= now && b.windowStartNanos + windowNanos <= now;
            }
            if (dead) {
                it.remove();
            }
        }
        if (map.size() >= MAX_ENTRIES) {
            log.warn("登录限流计数表已满（{} 条），整体清空：宁可少锁，也不吃光堆", map.size());
            map.clear();
        }
    }

    /** 账号键：平台通道用 {@code P}（没有租户编码），租户通道用大写的租户编码。 */
    private String accountKey(String tenantCode, String username) {
        String tenant = isPlatform(tenantCode) ? "P" : tenantCode.trim().toUpperCase(Locale.ROOT);
        String user = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return "a|" + tenant + "|" + user;
    }

    private String ipKey(String clientIp) {
        return "i|" + (clientIp == null || clientIp.isBlank() ? "-" : clientIp.trim());
    }

    /** 一个键的计数与锁定状态。字段只在持锁时读写。 */
    private static final class Bucket {
        private int failures;
        private long windowStartNanos;
        private long lockUntilNanos;

        private Bucket(long now) {
            this.failures = 0;
            this.windowStartNanos = now;
            this.lockUntilNanos = 0L;
        }

        private long lockLeftSeconds(long now) {
            if (lockUntilNanos <= now) {
                return 0L;
            }
            long leftMs = (lockUntilNanos - now) / 1_000_000L;
            return Math.max(1L, (leftMs + 999L) / 1000L);
        }
    }
}
