package com.kangyang.core.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * 定时任务的「同一时刻只跑一个实例」（v5.91）。
 *
 * <p>背景：三个 cron 任务在双实例部署下会各跑一遍。任务本身都幂等（重复跑不出错），但代价是
 * 「同一件事做两次」和「痕迹两条」——分开看每条都合理，合起来就答不上「今天到底跑了几次」。</p>
 *
 * <p>做法是 MySQL 会话锁 {@code GET_LOCK(name, 0)}：<b>不等锁</b>，拿不到就跳过本轮。不等是刻意的——
 * 定时任务的语义是「这一轮有人做就行」，排队等锁反而会让第二个实例在第一个跑完之后再做一遍，等于没解决。
 * 锁名带周期（{@code ...:2026-12-28}），于是：① 某条连接泄漏没释放锁，也只影响那一天，第二天自动换新锁名；
 * ② 跨天零点前后不会互相顶牛。</p>
 *
 * <p><b>只用 MySQL</b>：{@code GET_LOCK} 是 MySQL 的会话级命名锁，换 PostgreSQL 要改成
 * {@code pg_try_advisory_lock} 或租约表；这不是「数据库无关」的写法，是有意选的零迁移方案。</p>
 *
 * <p>锁在同一个连接上取、同一个连接上放：{@code GET_LOCK} 绑的是会话，不是事务——连接还回池里锁还挂着，
 * 所以释放必须写在 {@code finally} 里，且工作代码里再取的连接是<b>另一条</b>（池里不会只有一条）。</p>
 */
@Component
public class JobLease {

    private static final Logger log = LoggerFactory.getLogger(JobLease.class);

    private final JdbcTemplate jdbc;

    public JobLease(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 今天的周期键（{@code yyyy-MM-dd}），取自<b>数据库</b>的 {@code curdate()}。
     *
     * <p>不用应用时钟：两个实例的主机时间可能差几秒甚至几分钟，而「今天」这件事应该由唯一的事实源（库）回答，
     * 否则两台机器会在零点前后各跑一次。</p>
     */
    public String todayKey() {
        return jdbc.queryForObject("select date_format(curdate(), '%Y-%m-%d')", String.class);
    }

    /**
     * 本小时的周期键（{@code yyyy-MM-dd HH}），同样取自库的 {@code now()}（v5.92）——给「每小时跑一次」的任务用。
     *
     * <p>每小时都换键意味着锁名也每小时换：某小时的锁泄漏，最多挡住那一小时。</p>
     */
    public String hourKey() {
        return jdbc.queryForObject("select date_format(now(), '%Y-%m-%d %H')", String.class);
    }

    /**
     * 抢到锁就执行 {@code work}，抢不到什么也不做。
     *
     * @return {@code true} = 本实例执行了；{@code false} = 别的实例正在这一轮里，跳过
     */
    public boolean runExclusively(String leaseName, Runnable work) {
        Boolean ran = jdbc.execute((ConnectionCallback<Boolean>) con -> {
            boolean acquired = false;
            try (PreparedStatement ps = con.prepareStatement("select get_lock(?, 0)")) {
                ps.setString(1, leaseName);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        acquired = rs.getInt(1) == 1;
                    }
                }
            }
            if (!acquired) {
                return Boolean.FALSE;
            }
            try {
                work.run();
                return Boolean.TRUE;
            } finally {
                try (PreparedStatement ps = con.prepareStatement("select release_lock(?)")) {
                    ps.setString(1, leaseName);
                    ps.executeQuery();
                } catch (Exception e) {
                    // 释放失败最坏是这条连接一直占着今天的锁名：第二天换新锁名自动脱困，不该让任务本身失败
                    log.error("释放任务锁失败 lease={}（同一天的其它实例可能被挡到明天）", leaseName, e);
                }
            }
        });
        return Boolean.TRUE.equals(ran);
    }
}
