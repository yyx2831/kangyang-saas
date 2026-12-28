-- seed_l0.sql : L0 最小种子，空库也能起界面
-- 只插 1 租户 / 1 组织 / 1 机构管理员 / 1 角色 / 1 权限点 / 1 菜单 / 1 模块 / 1 套餐 / 1 订阅
-- 说明：password_hash 是占位哈希，不能登录；正式账号由注册或初始化流程生成。
-- 幂等性：本脚本只用于空库首次初始化，重复执行会撞唯一键（活跃分支），不要重复跑。

SET NAMES utf8mb4;

INSERT INTO plans (id, code, name) VALUES (1, 'BASIC', '基础版');

INSERT INTO tenants (id, code, name) VALUES (1, 'DEMO', '示范养老机构');

INSERT INTO organizations (id, tenant_id, path, name, type)
VALUES (1, 1, '/1/', '示范养老机构', 'ORG');

INSERT INTO users (id, tenant_id, username, password_hash, real_name)
VALUES (1, 1, 'admin', '$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy', '机构管理员');

INSERT INTO roles (id, tenant_id, code, name)
VALUES (1, 1, 'ORG_ADMIN', '机构管理员');

INSERT INTO permissions (id, module_code, code, name, type)
VALUES (1, 'core', 'core.user.manage', '用户管理', 'BUTTON');

INSERT INTO role_permissions (role_id, permission_id) VALUES (1, 1);

INSERT INTO menu_nodes (id, menu_key, name, route)
VALUES (1, 'dashboard', '工作台', '/dashboard');

INSERT INTO menu_grants (id, tenant_id, menu_node_id, role_id) VALUES (1, 1, 1, 1);

INSERT INTO modules (id, code, name, current_version)
VALUES (1, 'core', '内核', '1.0.0');

INSERT INTO tenant_modules (id, tenant_id, module_id, installed_version)
VALUES (1, 1, 1, '1.0.0');

INSERT INTO tenant_subscriptions (id, tenant_id, plan_id, status, start_at)
VALUES (1, 1, 1, 'ACTIVE', CURRENT_TIMESTAMP(3));
