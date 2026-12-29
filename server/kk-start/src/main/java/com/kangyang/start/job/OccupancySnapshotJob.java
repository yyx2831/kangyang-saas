package com.kangyang.start.job;

import com.kangyang.core.audit.SystemAuditWriter;
import com.kangyang.core.auth.LoginLockAuditor;
import com.kangyang.core.job.JobLease;
import com.kangyang.start.service.OccupancySnapshotService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 在住/床位按日快照的定时入口（v4.6）。默认每天 23:55 记一次「当天末刻」的真实状态。
 *
 * <p>放在 23:55 而不是零点：所谓「某天的在住」是那天下班时的状态，零点记会把昨天的尾巴算进今天。
 * 只处理状态正常（{@code status=1}）的租户；失败不抛出，记 warn 等下一轮（快照缺一天不影响读取，趋势会退回流水反推）。</p>
 *
 * <p>v5.92 起<b>单活 + 留痕</b>：两层判据与读路径标记清扫同一套——按天抢会话锁（不等锁），抢到再查
 * 「今天有没有 {@code SUCCESS} 痕」，有就跳过。痕 {@code platform.maintenance.autoOccupancySnapshot}
 * <b>每轮都写</b>（含 0 租户），一天一条，回答「今晚快照到底记了没有」。</p>
 *
 * <p>为什么快照「每轮都写」而订阅清扫只在有改动时写：快照的价值恰恰是「连续」——缺一天的趋势要退回流水反推，
 * 所以「今晚跑没跑」必须能查；而订阅清扫的产出会体现在订阅状态上，没改动本来就没话要说。</p>
 */
@Component
public class OccupancySnapshotJob {

    private static final Logger log = LoggerFactory.getLogger(OccupancySnapshotJob.class);

    /** 系统痕迹的动作名。 */
    public static final String ACTION = "platform.maintenance.autoOccupancySnapshot";

    /** 锁名前缀，后接天周期键。 */
    public static final String LEASE_PREFIX = "kangyang.job.occupancy-snapshot:";

    private final OccupancySnapshotService snapshotService;
    private final SystemAuditWriter systemAudit;
    private final LoginLockAuditor lockAuditor;
    private final JobLease jobLease;
    private final boolean enabled;

    public OccupancySnapshotJob(OccupancySnapshotService snapshotService,
                                SystemAuditWriter systemAudit,
                                LoginLockAuditor lockAuditor,
                                JobLease jobLease,
                                @Value("${kangyang.report.occupancy-enabled:true}") boolean enabled) {
        this.snapshotService = snapshotService;
        this.systemAudit = systemAudit;
        this.lockAuditor = lockAuditor;
        this.jobLease = jobLease;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${kangyang.report.occupancy-cron:0 55 23 * * *}")
    public void run() {
        if (!enabled) {
            return;
        }
        String period;
        try {
            period = jobLease.todayKey();
        } catch (Exception e) {
            log.warn("在住快照取周期键失败，本轮跳过", e);
            return;
        }
        boolean ran = jobLease.runExclusively(LEASE_PREFIX + period, () -> {
            if (systemAudit.recordedToday(ACTION)) {
                log.info("在住快照今天已执行过，本轮跳过（{}）", period);
                return;
            }
            snapshot(period);
        });
        if (!ran) {
            log.info("在住快照：另一实例正在执行，本轮跳过（{}）", period);
        }
    }

    private void snapshot(String period) {
        String result = "SUCCESS";
        Map<String, Object> after = new LinkedHashMap<>();
        try {
            Map<String, Object> report = snapshotService.recordAllTenants(LocalDate.now());
            after.put("tenants", report.get("tenants"));
            after.put("written", report.get("written"));
            after.put("date", report.get("date"));
            after.put("period", period);
            after.put("instance", lockAuditor.instanceId());
            log.info("在住快照完成：{} 个租户、{} 行（{}）", report.get("tenants"), report.get("written"), report.get("date"));
        } catch (Exception e) {
            result = "ERROR";
            after.put("error", e.getClass().getSimpleName());
            after.put("period", period);
            after.put("instance", lockAuditor.instanceId());
            log.warn("在住快照失败，等下一轮重试（趋势会退回流水反推）", e);
        }
        // 实例名进 resource_id：这一条痕回答「今晚是谁记的」
        systemAudit.write(ACTION, "platform", "occupancy_snapshot",
                lockAuditor.instanceId(), result, after);
    }
}
