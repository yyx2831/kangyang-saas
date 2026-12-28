package com.kangyang.core.tenant;

import java.util.Set;

/**
 * 平台级表白名单：没有 tenant_id 列，SQL 不加租户条件。
 * 清单按真库 information_schema 实测得出（39 张表里 13 张无 tenant_id），
 * 新增表若漏登记，租户插件会给它拼 tenant_id 条件 → 直接报 Unknown column，属于"显式失败"，不要改成静默跳过。
 */
public final class PlatformTables {

    private PlatformTables() {
    }

    private static final Set<String> TABLES = Set.of(
            "data_scope_details",
            "feature_catalog",
            "menu_nodes",
            "module_versions",
            "modules",
            "permissions",
            "plan_features",
            "plans",
            "platform_subjects",
            "platform_tenant_grants",
            "role_permissions",
            "tenants",
            "ui_schemas"
    );

    public static boolean isPlatform(String tableName) {
        if (tableName == null) {
            return false;
        }
        String name = tableName.trim().toLowerCase();
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            name = name.substring(dot + 1);
        }
        if (name.startsWith("`") && name.endsWith("`") && name.length() > 1) {
            name = name.substring(1, name.length() - 1);
        }
        return TABLES.contains(name);
    }

    public static Set<String> all() {
        return TABLES;
    }
}
