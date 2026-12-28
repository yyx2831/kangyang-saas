package com.kangyang.core.subscription;

import com.kangyang.core.scope.EntitlementService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 订阅到期清扫：把「靠查询侧兜底」的状态迁移真正落到表里。
 *
 * <p>{@code tenant_subscriptions.status} 的语义是 ACTIVE（服务中）→ GRACE（宽限中，仍可用）→ EXPIRED（已结束）。
 * 在这之前，判定只靠 {@code end_at}/{@code grace_until} 与当前时间比较，表里的 status 永远是 ACTIVE——
 * 于是「这家机构到底过期了没有」在列表和报表里看不出来，缓存也只在窗口到点后自然不命中。本类把三段迁移写实：</p>
 *
 * <ol>
 *   <li>ACTIVE 且 {@code end_at <= now} 且宽限期未过 → GRACE；</li>
 *   <li>ACTIVE 且 {@code end_at <= now} 且（无宽限或宽限期已过）→ EXPIRED；</li>
 *   <li>GRACE 且 {@code grace_until <= now} → EXPIRED。</li>
 * </ol>
 *
 * <p>转入 EXPIRED 的租户同时把 {@code tenants.status} 置 2（过期），但**只动原本是「1 正常」的**——
 * 运营手动停用（0）的租户不该被清扫任务顺手改成「过期」，那是两件不同的事。</p>
 *
 * <p>缓存失效用 {@link EntitlementService#invalidateAfterCommit}：这个方法跑在事务里，
 * 事务内就清缓存会让并发读者把「未提交的旧状态」重新缓存住（坑 28）；提交后再清即可，
 * 中间那一瞬读到旧快照也只是「多放行一个请求」，与 TTL 兜底同一量级。</p>
 */
@Component
public class SubscriptionSweeper {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionSweeper.class);

    private final JdbcTemplate jdbc;
    private final EntitlementService entitlementService;
    private final com.kangyang.core.auth.TokenVersionService tokenVersionService;

    public SubscriptionSweeper(JdbcTemplate jdbc, EntitlementService entitlementService,
                               com.kangyang.core.auth.TokenVersionService tokenVersionService) {
        this.jdbc = jdbc;
        this.entitlementService = entitlementService;
        this.tokenVersionService = tokenVersionService;
    }

    /** 清扫结果：各段迁移条数 + 受影响的租户（便于运维看清楚这次到底动了谁）。 */
    public record Report(int toGrace, int toExpired, int tenantsExpired, int tenantsGraceExtended,
                         List<Long> tenantIds) {

        public boolean changed() {
            return toGrace + toExpired + tenantsExpired + tenantsGraceExtended > 0;
        }

        /** 给 JSON 用：record 的 {@code changed()} 不是 JavaBean getter，Jackson 不会自动序列化。 */
        public boolean isChanged() {
            return changed();
        }
    }

    @Transactional
    public Report sweep() {
        return sweep(LocalDateTime.now());
    }

    /** 可注入时间：冒烟里需要把「现在」固定住，避免整点定时任务抢跑把数据改掉。 */
    @Transactional
    public Report sweep(LocalDateTime now) {
        Timestamp ts = Timestamp.valueOf(now);
        Set<Long> touched = new LinkedHashSet<>();
        List<Long> expiredTenants = new ArrayList<>();

        int toGrace = 0;
        int tenantsGraceExtended = 0;
        for (Map<String, Object> row : jdbc.queryForList("""
                select id, tenant_id, grace_until from tenant_subscriptions
                 where status = 'ACTIVE' and deleted_at is null
                   and end_at is not null and end_at <= ?
                   and grace_until is not null and grace_until > ?
                 order by id
                """, ts, ts)) {
            if (moveTo(row, "GRACE")) {
                toGrace++;
                long tenantId = tenantId(row);
                touched.add(tenantId);
                // 顺延租户到期日到宽限期末：登录校验读的是 tenants.expire_at，
                // 不顺延的话「宽限期里还能用」只对已登录的人成立，用户一掉线重新登录就被「服务已到期」挡回去。
                tenantsGraceExtended += jdbc.update("""
                        update tenants set expire_at = ?, updated_by = 0, updated_at = current_timestamp(3)
                         where id = ? and status = 1 and deleted_at is null
                        """, row.get("grace_until"), tenantId);
            }
        }

        int toExpired = 0;
        for (Map<String, Object> row : jdbc.queryForList("""
                select id, tenant_id, end_at, grace_until from tenant_subscriptions
                 where status in ('ACTIVE', 'GRACE') and deleted_at is null
                   and (end_at is not null and end_at <= ?)
                   and (grace_until is null or grace_until <= ?)
                 order by id
                """, ts, ts)) {
            if (moveTo(row, "EXPIRED")) {
                toExpired++;
                long tenantId = tenantId(row);
                touched.add(tenantId);
                expiredTenants.add(tenantId);
                // 到期日的「真实值」是 end_at（不是宽限期末）：GRACE 期间为了能重新登录顺延过的，这里要落回去
                jdbc.update("""
                        update tenants set expire_at = ?, updated_by = 0, updated_at = current_timestamp(3)
                         where id = ? and status = 1 and deleted_at is null
                        """, coalesce(row.get("end_at"), row.get("grace_until"), ts), tenantId);
            }
        }

        // 宽限期单独兜一层：即便某条 GRACE 订阅的 end_at 为空（历史数据），宽限期过了也要转 EXPIRED
        for (Map<String, Object> row : jdbc.queryForList("""
                select id, tenant_id, end_at, grace_until from tenant_subscriptions
                 where status = 'GRACE' and deleted_at is null
                   and grace_until is not null and grace_until <= ?
                 order by id
                """, ts)) {
            if (moveTo(row, "EXPIRED")) {
                toExpired++;
                long tenantId = tenantId(row);
                touched.add(tenantId);
                expiredTenants.add(tenantId);
                jdbc.update("""
                        update tenants set expire_at = ?, updated_by = 0, updated_at = current_timestamp(3)
                         where id = ? and status = 1 and deleted_at is null
                        """, coalesce(row.get("end_at"), row.get("grace_until"), ts), tenantId);
            }
        }

        int tenantsExpired = 0;
        if (!expiredTenants.isEmpty()) {
            for (Long id : new LinkedHashSet<>(expiredTenants)) {
                int changed = jdbc.update("""
                        update tenants set status = 2, updated_by = 0, updated_at = current_timestamp(3)
                         where id = ? and status = 1 and deleted_at is null
                        """, id);
                tenantsExpired += changed;
                if (changed > 0) {
                    // v3.4：租户被清扫成「过期」的同一时刻吊销其全部 token，
                    // 否则「定时任务扫成过期」到「用户下次登录被拦」之间还有 2 小时可用窗口。
                    tokenVersionService.bumpTenant(id);
                }
            }
        }

        for (Long id : touched) {
            entitlementService.invalidateAfterCommit(id);
        }
        for (Long id : new LinkedHashSet<>(expiredTenants)) {
            tokenVersionService.invalidateTenantAfterCommit(id);
        }

        Report report = new Report(toGrace, toExpired, tenantsExpired, tenantsGraceExtended,
                new ArrayList<>(touched));
        if (report.changed()) {
            log.info("订阅清扫：转宽限 {} 条（顺延租户到期日 {} 个）/ 转过期 {} 条 / 租户置过期 {} 个，涉及租户 {}",
                    toGrace, tenantsGraceExtended, toExpired, tenantsExpired, touched);
        } else {
            log.debug("订阅清扫：无到期项");
        }
        return report;
    }

    /** 只在状态确实需要变时才写，返回是否真的更新了一行（并发下另一实例可能已经改过）。 */
    private boolean moveTo(Map<String, Object> row, String status) {
        int updated = jdbc.update("""
                update tenant_subscriptions set status = ?, updated_by = 0, updated_at = current_timestamp(3)
                 where id = ? and status in ('ACTIVE', 'GRACE')
                """, status, ((Number) row.get("id")).longValue());
        return updated > 0;
    }

    private static long tenantId(Map<String, Object> row) {
        return ((Number) row.get("tenant_id")).longValue();
    }

    private static Object coalesce(Object a, Object b, Object c) {
        if (a != null) {
            return a;
        }
        return b != null ? b : c;
    }
}
