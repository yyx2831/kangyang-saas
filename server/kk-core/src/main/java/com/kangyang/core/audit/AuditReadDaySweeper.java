package com.kangyang.core.audit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * 读路径审计去重标记（{@code audit_read_day}）的保留清扫（v5.89）。
 *
 * <p>这张表不是审计数据，只是「某账号某天已经记过某个读动作」的标记——它的价值只到当天为止：
 * 跨天之后，去重键里的 {@code day} 已经换了，老行除了占空间没有别的用途。所以它不跟
 * {@code audit_logs} 的 `retain-years`（6 年）走，默认只留 {@code read-day-retain-days}（30）天：
 * 留一点余量是为了「某天到底谁看过清单」这种临时排查还能查得到，而不是为了合规。</p>
 *
 * <p>删除条件写成 {@code day < keepFrom}：{@code keepFrom} 那一天本身要保留，即「最近 30 天含今天」。
 * 少写一个等号就会把当天的标记删掉，等于当晚之后所有读动作又各写一条审计——这是这张表最容易犯的错。</p>
 *
 * <p>清扫是幂等的：没有老行时返回 {@code purged=0}，不报错。</p>
 */
@Component
public class AuditReadDaySweeper {

    private final JdbcTemplate jdbc;
    private final int retainDays;

    public AuditReadDaySweeper(JdbcTemplate jdbc,
                               @Value("${kangyang.audit.read-day-retain-days:30}") int retainDays) {
        this.jdbc = jdbc;
        // 配成 0 或负数时按 1 处理：留 0 天等于「每次清扫都把今天删了」，会把去重整个废掉
        this.retainDays = retainDays < 1 ? 1 : retainDays;
    }

    /**
     * 删掉 {@code retainDays} 天之前的标记行。返回删除条数、沿用天数与保留起点（便于对账）。
     */
    public Report purge() {
        LocalDate keepFrom = LocalDate.now().minusDays(retainDays);
        int purged = jdbc.update("delete from audit_read_day where day < ?", keepFrom);
        return new Report(purged, retainDays, keepFrom.toString());
    }

    public record Report(int purged, int retainDays, String keepFrom) {
    }
}
