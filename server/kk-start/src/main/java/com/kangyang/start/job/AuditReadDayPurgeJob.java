package com.kangyang.start.job;

import com.kangyang.core.audit.AuditReadDaySweeper;
import com.kangyang.core.audit.SystemAuditWriter;
import com.kangyang.core.auth.LoginLockAuditor;
import com.kangyang.core.job.JobLease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 读路径审计标记的保留清扫（v5.89）。默认每天 03:10 跑一次——放在凌晨，不和报表、订阅清扫抢同一个整点。
 *
 * <p>只删 {@code audit_read_day}（去重标记），不碰 {@code audit_logs}（真审计）：删审计要单独立规矩，
 * 不夹带在「顺手清理」里。</p>
 *
 * <p>v5.90 起留系统审计痕（{@code platform.maintenance.autoPurgeReadDay}）；v5.91 起<b>一天只由一台实例真跑</b>：
 * 先抢会话锁（{@link JobLease}，不等锁、拿不到就跳过），抢到再看「今天是不是已经有 SUCCESS 痕」——
 * 有就跳过。前者防「同一秒两台机器一起开跑」，后者防「时钟差几秒、前一台已跑完、后一台又跑一遍」。</p>
 *
 * <p>于是现在是<b>一天一条痕</b>，只由真正执行的那台留；跳过的实例只打一行 info，不写痕。
 * 这修正了 v5.90 的口径（那时双实例各跑各的，一天两条）。</p>
 *
 * <p>失败不抛出：定时任务抛异常只会刷日志，记一条 {@code ERROR} 痕等下一轮。</p>
 */
@Component
public class AuditReadDayPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(AuditReadDayPurgeJob.class);

    /** 系统痕迹的动作名：平台审计页可按 action 过滤，前缀与其他维护任务一致。 */
    public static final String ACTION = "platform.maintenance.autoPurgeReadDay";

    /** 锁名前缀，后接周期键（{@code yyyy-MM-dd}）：某天泄漏的锁不会卡住第二天。 */
    public static final String LEASE_PREFIX = "kangyang.job.audit-read-day:";

    private final AuditReadDaySweeper sweeper;
    private final SystemAuditWriter systemAudit;
    private final LoginLockAuditor lockAuditor;
    private final JobLease jobLease;
    private final boolean enabled;

    public AuditReadDayPurgeJob(AuditReadDaySweeper sweeper,
                                SystemAuditWriter systemAudit,
                                LoginLockAuditor lockAuditor,
                                JobLease jobLease,
                                @Value("${kangyang.audit.read-day-purge-enabled:true}") boolean enabled) {
        this.sweeper = sweeper;
        this.systemAudit = systemAudit;
        this.lockAuditor = lockAuditor;
        this.jobLease = jobLease;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${kangyang.audit.read-day-purge-cron:0 10 3 * * *}")
    public void run() {
        if (!enabled) {
            return;
        }
        String period;
        try {
            period = jobLease.todayKey();
        } catch (Exception e) {
            // 取不到周期键说明库判断不了「今天跑过没有」，这一轮直接跳过等下一轮
            log.warn("读路径标记清扫取周期键失败，本轮跳过", e);
            return;
        }
        boolean ran = jobLease.runExclusively(LEASE_PREFIX + period, () -> {
            if (systemAudit.recordedToday(ACTION)) {
                log.info("读路径标记清扫今天已执行过，本轮跳过（{}）", period);
                return;
            }
            purge();
        });
        if (!ran) {
            log.info("读路径标记清扫：另一实例正在执行，本轮跳过（{}）", period);
        }
    }

    /** 真正干活：删除 + 留痕。异常只降级为 ERROR 痕，不往外抛。 */
    private void purge() {
        String result = "SUCCESS";
        Map<String, Object> after = new LinkedHashMap<>();
        try {
            AuditReadDaySweeper.Report report = sweeper.purge();
            after.put("purged", report.purged());
            after.put("retainDays", report.retainDays());
            after.put("keepFrom", report.keepFrom());
            after.put("instance", lockAuditor.instanceId());
            log.info("读路径标记清扫完成：删除 {} 行，保留 {} 天（自 {} 起）",
                    report.purged(), report.retainDays(), report.keepFrom());
        } catch (Exception e) {
            result = "ERROR";
            after.put("error", e.getClass().getSimpleName());
            after.put("instance", lockAuditor.instanceId());
            log.warn("读路径标记清扫失败，等下一轮重试", e);
        }
        // 实例名进 resource_id：这一条痕回答「今天是谁跑的」
        systemAudit.write(ACTION, "platform", "audit_read_day",
                lockAuditor.instanceId(), result, after);
    }
}
