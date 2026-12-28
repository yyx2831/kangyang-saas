package com.kangyang.start.job;

import com.kangyang.core.subscription.SubscriptionSweeper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 订阅到期清扫的定时入口。默认每小时第 5 分钟跑一次（错开整点，避免和整点报表类任务挤在一起）。
 *
 * <p>清扫本身幂等：某个租户已经被手动触发改过，下次跑只会扫到 0 条。失败不抛出（定时任务抛异常只会刷日志），
 * 记一条 warn 等下一轮。</p>
 */
@Component
public class SubscriptionSweepJob {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionSweepJob.class);

    private final SubscriptionSweeper sweeper;
    private final boolean enabled;

    public SubscriptionSweepJob(SubscriptionSweeper sweeper,
                                @Value("${kangyang.subscription.sweep-enabled:true}") boolean enabled) {
        this.sweeper = sweeper;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${kangyang.subscription.sweep-cron:0 5 * * * *}")
    public void run() {
        if (!enabled) {
            return;
        }
        try {
            SubscriptionSweeper.Report report = sweeper.sweep();
            if (report.changed()) {
                log.info("定时清扫完成：宽限 {} / 过期 {} / 租户置过期 {}",
                        report.toGrace(), report.toExpired(), report.tenantsExpired());
            }
        } catch (Exception e) {
            log.warn("定时清扫失败，等下一轮重试", e);
        }
    }
}
