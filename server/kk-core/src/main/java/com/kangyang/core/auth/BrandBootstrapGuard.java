package com.kangyang.core.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 匿名品牌预取限流（T1.2）：{@code GET /api/v1/brand/bootstrap} 是登录页换肤用的匿名端点，
 * 限流是为了压住「拿它当租户编码探测器」的用法。
 *
 * <p>与 v5.5 的 {@link LoginGuard} 同脉：<b>纯内存桶、不写库、不引 Redis</b>。
 * 代价是多实例下每个实例各算一份（同一 IP 打两个实例能试的次数翻倍），这是已知边界，
 * 与 LoginGuard 一致，不在这里假装解决。</p>
 *
 * <p><b>只回秒数、不回阈值</b>：话术里不透露「一分钟 60 次」也不透露剩余次数——
 * 阈值一旦变成响应内容，攻击者就能二分出精确边界，限流本身变成枚举信道的放大器。</p>
 */
@Service
public class BrandBootstrapGuard {

    private static final Logger log = LoggerFactory.getLogger(BrandBootstrapGuard.class);

    /** 内存上限：超过先清过期项，仍超则整体清空（宁可少限几个来源，也不吃光堆）。 */
    private static final int MAX_ENTRIES = 10_000;

    private final boolean enabled;
    private final int maxPerMinute;
    private final long windowNanos;
    private final ConcurrentHashMap<String, Bucket> map = new ConcurrentHashMap<>();

    public BrandBootstrapGuard(@Value("${kangyang.brand.bootstrap.rate-limit.enabled:true}") boolean enabled,
                               @Value("${kangyang.brand.bootstrap.rate-limit.max-per-minute:60}") int maxPerMinute) {
        this.enabled = enabled;
        this.maxPerMinute = Math.max(1, maxPerMinute);
        this.windowNanos = 60L * 1_000_000_000L;
        if (!enabled) {
            log.warn("匿名品牌预取限流已关闭（kangyang.brand.bootstrap.rate-limit.enabled=false）：仅限本地调试，生产必须开");
        }
    }

    /**
     * 记一次来源访问。
     *
     * @return {@code 0} = 放行；{@code >0} = 需要等待的秒数（调用方回 429 + {@code Retry-After}）
     */
    public long acquire(String clientIp) {
        if (!enabled) {
            return 0L;
        }
        long now = System.nanoTime();
        sweepIfNeeded(now);
        String key = clientIp == null || clientIp.isBlank() ? "-" : clientIp.trim();
        Bucket b = map.computeIfAbsent(key, k -> new Bucket(now));
        synchronized (b) {
            if (b.windowStartNanos + windowNanos <= now) {
                b.windowStartNanos = now;
                b.count = 0;
            }
            b.count++;
            if (b.count <= maxPerMinute) {
                return 0L;
            }
            long leftNanos = b.windowStartNanos + windowNanos - now;
            return Math.max(1L, (leftNanos + 999_999_999L) / 1_000_000_000L);
        }
    }

    /** 只读回显：阈值与当前条目数，给平台侧观测用；不清理、不重置、不动计数。 */
    public Map<String, Object> inspect() {
        return Map.of("enabled", enabled, "maxPerMinute", maxPerMinute, "entries", map.size());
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
                dead = b.windowStartNanos + windowNanos <= now;
            }
            if (dead) {
                it.remove();
            }
        }
        if (map.size() >= MAX_ENTRIES) {
            log.warn("匿名品牌预取限流计数表已满（{} 条），整体清空：宁可少限，也不吃光堆", map.size());
            map.clear();
        }
    }

    /** 一个来源的固定窗口计数。字段只在持锁时读写。 */
    private static final class Bucket {
        private long windowStartNanos;
        private int count;

        private Bucket(long now) {
            this.windowStartNanos = now;
            this.count = 0;
        }
    }
}
