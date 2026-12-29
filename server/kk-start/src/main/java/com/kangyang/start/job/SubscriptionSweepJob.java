package com.kangyang.start.job;

import com.kangyang.core.audit.SystemAuditWriter;
import com.kangyang.core.auth.LoginLockAuditor;
import com.kangyang.core.job.JobLease;
import com.kangyang.core.subscription.SubscriptionSweeper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 订阅到期清扫的定时入口。默认每小时第 5 分钟跑一次（错开整点，避免和整点报表类任务挤在一起）。
 *
 * <p>清扫本身幂等：某个租户已经被手动触发改过，下次跑只会扫到 0 条。失败不抛出（定时任务抛异常只会刷日志），
 * 记一条 warn 等下一轮。</p>
 *
 * <p>v5.92 起<b>单活</b>：按小时周期抢会话锁（{@link JobLease#hourKey()}，不等锁），另一个实例这一小时不会重跑。
 * 这里<b>只有锁这一层</b>——痕是按「有改动」才写的，没改动就没有痕可以当「这小时跑过」的判据；
 * 时钟差几秒的极小窗口里两台都跑，任务幂等、最多多一条痕，可接受。真要堵死得给「无改动」也留周期标记，
 * 那等于每小时往审计表里扔一行，噪声换严谨，不值。</p>
 *
 * <p>痕：{@code platform.maintenance.autoSweepSubscriptions}，由 {@link SystemAuditWriter} 写
 * （{@code operator_name=system-job}）；只在 {@code changed=true} 或出错时写，避免每小时一条无信息量的行。</p>
 */
@Component
public class SubscriptionSweepJob {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionSweepJob.class);

    /** 系统痕迹的动作名。 */
    public static final String ACTION = "platform.maintenance.autoSweepSubscriptions";

    /** 锁名前缀，后接小时周期键：某小时的锁泄漏只挡那一小时。 */
    public static final String LEASE_PREFIX = "kangyang.job.subs-sweep:";

    private final SubscriptionSweeper sweeper;
    private final SystemAuditWriter systemAudit;
    private final LoginLockAuditor lockAuditor;
    private final JobLease jobLease;
    private final boolean enabled;

    public SubscriptionSweepJob(SubscriptionSweeper sweeper,
                                SystemAuditWriter systemAudit,
                                LoginLockAuditor lockAuditor,
                                JobLease jobLease,
                                @Value("${kangyang.subscription.sweep-enabled:true}") boolean enabled) {
        this.sweeper = sweeper;
        this.systemAudit = systemAudit;
        this.lockAuditor = lockAuditor;
        this.jobLease = jobLease;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${kangyang.subscription.sweep-cron:0 5 * * * *}")
    public void run() {
        if (!enabled) {
            return;
        }
        String period;
        try {
            period = jobLease.hourKey();
        } catch (Exception e) {
            log.warn("定时清扫取周期键失败，本轮跳过", e);
            return;
        }
        boolean ran = jobLease.runExclusively(LEASE_PREFIX + period, () -> sweep(period));
        if (!ran) {
            log.info("定时清扫：另一实例正在执行，本轮跳过（{}）", period);
        }
    }

    private void sweep(String period) {
        Map<String, Object> after = new LinkedHashMap<>();
        try {
            SubscriptionSweeper.Report report = sweeper.sweep();
            if (report.changed()) {
                after.put("toGrace", report.toGrace());
                after.put("toExpired", report.toExpired());
                after.put("tenantsExpired", report.tenantsExpired());
                after.put("period", period);
                after.put("instance", lockAuditor.instanceId());
                log.info("定时清扫完成：宽限 {} / 过期 {} / 租户置过期 {}",
                        report.toGrace(), report.toExpired(), report.tenantsExpired());
                systemAudit.write(ACTION, "platform", "subscription", period, "SUCCESS", after);
            }
        } catch (Exception e) {
            after.put("error", e.getClass().getSimpleName());
            after.put("period", period);
            after.put("instance", lockAuditor.instanceId());
            log.warn("定时清扫失败，等下一轮重试", e);
            systemAudit.write(ACTION, "platform", "subscription", period, "ERROR", after);
        }
    }
}
