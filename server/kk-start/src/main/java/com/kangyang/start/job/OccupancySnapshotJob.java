package com.kangyang.start.job;

import com.kangyang.start.service.OccupancySnapshotService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;

/**
 * 在住/床位按日快照的定时入口（v4.6）。默认每天 23:55 记一次「当天末刻」的真实状态。
 *
 * <p>放在 23:55 而不是零点：所谓「某天的在住」是那天下班时的状态，零点记会把昨天的尾巴算进今天。
 * 只处理状态正常（`status=1`）的租户；失败不抛出，记 warn 等下一轮（快照缺一天不影响读取，趋势会退回流水反推）。</p>
 */
@Component
public class OccupancySnapshotJob {

    private static final Logger log = LoggerFactory.getLogger(OccupancySnapshotJob.class);

    private final OccupancySnapshotService snapshotService;
    private final boolean enabled;

    public OccupancySnapshotJob(OccupancySnapshotService snapshotService,
                               @Value("${kangyang.report.occupancy-enabled:true}") boolean enabled) {
        this.snapshotService = snapshotService;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${kangyang.report.occupancy-cron:0 55 23 * * *}")
    public void run() {
        if (!enabled) {
            return;
        }
        try {
            Map<String, Object> report = snapshotService.recordAllTenants(LocalDate.now());
            log.info("在住快照完成：{} 个租户、{} 行（{}）", report.get("tenants"), report.get("written"), report.get("date"));
        } catch (Exception e) {
            log.warn("在住快照失败，等下一轮重试（趋势会退回流水反推）", e);
        }
    }
}
