package com.kangyang.core.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 跨实例缓存代际号（v5.3）。
 *
 * <p>三处缓存（{@code PermService} 权限点、{@code EntitlementService} 权益、{@code TokenVersionService} token 版本）
 * 都是「进程内 Map + TTL + 同进程失效」。单实例没问题，多实例就变成：A 节点改授权，B 节点最长滞后一个 TTL
 * 才生效——「撤权立即生效」在 B 节点是不成立的。</p>
 *
 * <p><b>做法</b>：把「代际号」放进库（{@code cache_epochs}），缓存条目记下「算它时的代际号」，
 * 命中前先读库里的代际号比对：一致就用缓存，不一致就重算。写路径只做一件事——把代际号 +1。</p>
 *
 * <p><b>为什么不用 Redis pub/sub 或 MQ</b>：POC 只有一个 MySQL 容器，加一个 Redis 会抬高部署门槛；
 * 而且广播是「尽力送达」，丢一条就退化成本地 TTL，还要另做重连、降级、消息去重。
 * 库里的代际号是唯一真相，多实例天然一致、零丢失、零广播，代价是**每个读路径多一次单行主键查询**
 * （比每次重跑一遍 join SQL 便宜一个数量级）。</p>
 *
 * <p><b>为什么不需要 afterCommit 补刀</b>：代际号 +1 与业务写入在同一个事务里。未提交时别的实例读到旧代际号，
 * 与它自己算出的旧数据配对（自洽）；提交后读到新代际号就会重算；回滚则代际号一起回滚。
 * 这正好消灭了「提交前清缓存、并发读者把旧值回填」那个老坑——粒度和数据始终配对。</p>
 *
 * <p><b>TTL 仍然保留</b>：代际号只覆盖「别人改了」；「时间自己走到」（授权 {@code effective_from} 到点、
 * 订阅 {@code end_at} 到期）不会改变代际号，只能靠 TTL / 到期点对齐兜住。两者互补。</p>
 *
 * <p>scope 取值：{@code perm}（权限点）、{@code entitlement}（权益）、{@code version}（租户通道 token 版本）、
 * {@code platform}（平台通道主体）、{@code brand}（T1 品牌包；T1.1 起进白名单，写路径在 T1.2）。
 * 粒度是**租户级**——改一个人的授权会让同租户其他人的权限点缓存也重算一次，
 * 但只在「刚有人改权限」的瞬间，代价是一条 join SQL，换来实现极简、语义清楚。</p>
 */
@Component
public class CacheEpochService {

    public static final String PERM = "perm";
    public static final String ENTITLEMENT = "entitlement";
    public static final String VERSION = "version";
    public static final String PLATFORM = "platform";
    /** T1 品牌包（白标）代际号：T1.1 起进白名单；写路径由 T1.2 的 BrandService 与业务写入同事务 bump。 */
    public static final String BRAND = "brand";

    /** 平台通道没有租户，统一记 0（与 platform_subjects 的口径一致：users.tenant_id=0）。 */
    public static final long NO_TENANT = 0L;

    private static final Logger log = LoggerFactory.getLogger(CacheEpochService.class);

    private final JdbcTemplate jdbc;

    public CacheEpochService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 当前代际号；这一行还不存在（该租户从未改过任何东西）= 0。
     * 读路径每个请求都会走到这里，所以只查单行主键，不做 join。
     */
    public long epochOf(long tenantId, String scope) {
        try {
            Number n = jdbc.queryForObject(
                    "select epoch from cache_epochs where tenant_id = ? and scope = ?",
                    Number.class, tenantId, scope);
            return n == null ? 0L : n.longValue();
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            return 0L;
        }
    }

    /**
     * 一次读出该租户全部 scope 的代际号（缺行视为 0）。
     * 给「同一请求里要判两处缓存」的场景用（拦截器既要判权限点、又要判 token 版本），省一次往返。
     */
    public Map<String, Long> epochsOf(long tenantId) {
        Map<String, Long> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select scope, epoch from cache_epochs where tenant_id = ?", tenantId);
        for (Map<String, Object> row : rows) {
            Object ep = row.get("epoch");
            out.put(String.valueOf(row.get("scope")), ep instanceof Number n ? n.longValue() : 0L);
        }
        return out;
    }

    /**
     * 代际号 +1（写路径调用，与业务写入同一事务）。行不存在则插入为 1。
     * 返回 +1 之后的值，方便日志与冒烟断言直接看到「变了」。
     */
    public long bump(long tenantId, String scope) {
        jdbc.update(
                "insert into cache_epochs(tenant_id, scope, epoch) values(?, ?, 1) "
                        + "on duplicate key update epoch = epoch + 1, bumped_at = now(3)",
                tenantId, scope);
        long v = epochOf(tenantId, scope);
        log.debug("缓存代际号 +1：tenantId={} scope={} epoch={}", tenantId, scope, v);
        return v;
    }
}
