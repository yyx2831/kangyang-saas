package com.kangyang.core.scope;

import com.kangyang.core.tenant.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据范围解析器（组织维度的行级范围）。
 *
 * <p>数据来源：{@code user_roles}（账号在哪个组织担任角色，0 = 全局语境）、
 * {@code roles.data_scope_type}、{@code organizations.path}（物化路径，用于 UPWARD 下级）、
 * {@code data_scope_details}（CUSTOM 允许的组织集合）。</p>
 *
 * <p>规则（§4.4）：{@code ALL} → 整租户；{@code ORG}/{@code SELF} → 账号绑定的组织本身；
 * {@code UPWARD} → 绑定组织的下级（{@code path LIKE '前缀%'}）；{@code CUSTOM} →
 * {@code data_scope_details} 里的组织集合（**不含账号绑定组织**，明细就是全部范围）。多角色**并集**，
 * 任一 {@code ALL} 即放大到整租户。</p>
 *
 * <p>没有绑定组织（{@code org_id} 全为 0）且未命中 {@code ALL}、也没有 {@code CUSTOM} 角色时，
 * 返回租户级可见——这是老账号的兼容口径，避免"加了个范围就全体失明"。新账号应按院区绑定
 * {@code user_roles.org_id}，否则等于没设范围。</p>
 *
 * <p>v3.7 起 {@code CUSTOM} 但明细为空返回**空范围**（不是租户级）：漏配明细等于什么都看不到，
 * 只剩 {@code org_id} 为空的租户公共池可见。这是刻意选的失败方向，别改回去。</p>
 */
@Component
public class DataScopeService {

    private final JdbcTemplate jdbc;

    public DataScopeService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 当前请求账号的数据范围；无上下文时返回租户级（调用方另有拦截器兜底） */
    public DataScope current() {
        Long tenantId = TenantContext.currentTenantIdOrNull();
        long userId = TenantContext.currentUserIdOrZero();
        if (tenantId == null || userId <= 0) {
            return DataScope.tenantLevel();
        }
        return resolve(tenantId, userId);
    }

    public DataScope resolve(long tenantId, long userId) {
        // v4.2：一次查出全部授权行（带生效期），在 Java 内按生效期过滤。
        // **为什么不把时间窗写进 where**：本方法有「查不到行 → 退化成租户级可见」的兼容口径，
        // 若在 SQL 里过滤，「授权全部过期」就会变成「一行都没有」→ 整租户可见，把范围放大——
        // 过期应当是收紧而不是放开。因此在下面显式区分「从来没有授权」与「有授权但都不在生效期」。
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select r.id as role_id, r.data_scope_type as scope_type, ur.org_id as org_id, o.path as path, "
                        + "ur.effective_from as eff_from, ur.effective_to as eff_to "
                        + "from user_roles ur "
                        + "join roles r on r.id = ur.role_id and r.tenant_id = ur.tenant_id "
                        + "  and r.deleted_at is null and r.status = 1 "
                        + "left join organizations o on o.tenant_id = ur.tenant_id and o.id = ur.org_id "
                        + "  and o.deleted_at is null "
                        + "where ur.tenant_id = ? and ur.user_id = ?",
                tenantId, userId);
        if (rows.isEmpty()) {
            return DataScope.tenantLevel();
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        List<Map<String, Object>> active = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            if (activeAt(row.get("eff_from"), row.get("eff_to"), now)) {
                active.add(row);
            }
        }
        if (active.isEmpty()) {
            // 有授权，但此刻一条都不在生效期（全过期或全是未来到期）：明确空范围。
            // 也不能走下面「visible 为空 → CUSTOM 判断」的兜底——那是给「授权在有效期但没绑组织」用的。
            return new DataScope(Set.of(), Set.of(), false);
        }

        Set<String> types = new HashSet<>();
        Set<Long> visible = new HashSet<>();
        Set<Long> customRoleIds = new HashSet<>();
        List<String> upwardPaths = new ArrayList<>();
        for (Map<String, Object> row : active) {
            String type = str(row.get("scope_type"));
            types.add(type);
            Long orgId = num(row.get("org_id"));
            Long roleId = num(row.get("role_id"));
            if ("CUSTOM".equals(type)) {
                // CUSTOM 的范围就是明细集合本身，**不并入账号绑定组织**：
                // 否则明细只能放大、不能收窄（绑一院区的机动护理员永远看得到一院区，
                // 把明细改成只留二院区也挡不住）——那是「班组/院区收窄」的正相反方向。
                if (roleId != null) {
                    customRoleIds.add(roleId);
                }
                continue;
            }
            if (orgId != null && orgId > 0) {
                visible.add(orgId);
            }
            String path = str(row.get("path"));
            if ("UPWARD".equals(type) && path != null && !path.isBlank()) {
                upwardPaths.add(path);
            }
        }
        if (types.contains("ALL")) {
            return DataScope.tenantLevel();
        }

        boolean hasCustom = types.contains("CUSTOM");
        if (hasCustom && !customRoleIds.isEmpty()) {
            String in = String.join(",", java.util.Collections.nCopies(customRoleIds.size(), "?"));
            List<Object> args = new ArrayList<>(customRoleIds);
            visible.addAll(jdbc.queryForList(
                    "select org_id from data_scope_details where role_id in (" + in + ")",
                    Long.class, args.toArray()));
        }
        for (String path : upwardPaths) {
            visible.addAll(jdbc.queryForList(
                    "select id from organizations where tenant_id = ? and deleted_at is null "
                            + "and path like concat(?, '%')",
                    Long.class, tenantId, path));
        }

        if (visible.isEmpty()) {
            // v3.7 分两种情况，别一锅端：
            // ① 有 CUSTOM 角色但明细一条都没有 → 明确「什么都看不到」（空范围，只剩租户公共池）。
            //    否则「配了 CUSTOM 忘了选组织」＝静默全量，是最坏的失败模式。
            // ② 一个组织都没绑（org_id=0 的全局语境）且没有任何 CUSTOM → 兼容老账号，退化租户级。
            if (hasCustom) {
                return new DataScope(Set.copyOf(types), Set.of(), false);
            }
            return DataScope.tenantLevel();
        }
        return new DataScope(Set.copyOf(types), Set.copyOf(visible), false);
    }

    /** 某账号绑定的组织（供派单目录、建单兜底组织使用）；没有返回空集 */
    public Set<Long> orgsOfUser(long tenantId, long userId) {
        List<Long> ids = jdbc.queryForList(
                "select distinct org_id from user_roles where tenant_id = ? and user_id = ? and org_id > 0 "
                        + "and (effective_from is null or effective_from <= now(3)) "
                        + "and (effective_to is null or effective_to > now(3)) "
                        + "order by org_id",
                Long.class, tenantId, userId);
        return new HashSet<>(ids);
    }

    /** 某账号的单一组织（取最小 id），没有返回 null */
    public Long primaryOrgOfUser(long tenantId, long userId) {
        List<Long> ids = jdbc.queryForList(
                "select org_id from user_roles where tenant_id = ? and user_id = ? and org_id > 0 "
                        + "and (effective_from is null or effective_from <= now(3)) "
                        + "and (effective_to is null or effective_to > now(3)) "
                        + "order by org_id limit 1",
                Long.class, tenantId, userId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ---------- v4.2 生效期判定 ----------

    /** 左闭右开：{@code from} 含、{@code to} 不含；任一端为 NULL 表示该端不限 */
    public static boolean activeAt(Object fromRaw, Object toRaw, java.time.LocalDateTime now) {
        java.time.LocalDateTime from = timeOf(fromRaw);
        java.time.LocalDateTime to = timeOf(toRaw);
        if (from != null && now.isBefore(from)) {
            return false;
        }
        return to == null || now.isBefore(to);
    }

    /** 驱动把 DATETIME(3) 给成 LocalDateTime / Timestamp / String 都可能，两种以上都认 */
    public static java.time.LocalDateTime timeOf(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof java.time.LocalDateTime t) {
            return t;
        }
        if (o instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        String s = String.valueOf(o).trim().replace('T', ' ');
        if (s.isEmpty()) {
            return null;
        }
        if (s.length() > 19) {
            s = s.substring(0, Math.min(23, s.length()));
        }
        try {
            return java.time.LocalDateTime.parse(s,
                    java.time.format.DateTimeFormatter.ofPattern(s.contains(".") ? "yyyy-MM-dd HH:mm:ss.SSS" : "yyyy-MM-dd HH:mm:ss"));
        } catch (java.time.format.DateTimeParseException e) {
            // 只到分钟或带时区的脏格式，交给调用方按「无限制」处理，别让范围解析整个炸掉
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long num(Object o) {
        if (o == null) {
            return null;
        }
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
