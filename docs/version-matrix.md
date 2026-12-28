# 版本矩阵（实测，2026-12-26）

由 `server/pom.xml` 的真实构建产物（fat jar 内 `BOOT-INF/lib`）反向读出，不是抄文档。

## 实测矩阵

| 组件 | 实测版本 | 说明 |
|---|---|---|
| JDK | 17.0.21.1（Microsoft OpenJDK） | 本机已装；Maven 默认绑的却是 JDK 8，见坑 2 |
| Maven | 3.9.10 | 全局安装，非 wrapper |
| Spring Boot | 4.2.0 | BOM 统一管理，OSS 至 2027-12-31 |
| Spring Framework | 7.1.0 | 由 Boot 4.2 BOM 带出 |
| Tomcat embed | 11.0.27 | Boot 4 默认容器 |
| MyBatis-Plus | 3.5.16（`mybatis-plus-spring-boot4-starter`） | Boot 4 专用 starter |
| MyBatis / mybatis-spring | 3.5.19 / 4.0.0 | MP 传递依赖 |
| mysql-connector-j | 26.10.0 | Boot BOM 管理（注意版本号已进入 26.x 序列） |
| Flyway | 12.11.0 + `flyway-mysql` 12.11.0 | MySQL 支持已从 core 拆出，必须单独加 |
| MySQL | 8.0.19（容器 `jeecg-boot-mysql:latest`） | 8.0 系列，非 8.4 LTS |
| Redis | 5.0（容器 `registry.cn-hangzhou.aliyuncs.com/jeecgdocker/redis:5.0`） | 本机离线，官方 tag 拉不到 |

## 验证路径（已跑通）

空库 `kangyang_poc` → 应用启动时 Flyway 自动迁移 → 39 张业务表 → 灌 `seed_l0.sql` → `/poc/tenants` 返回 `{"id":1,"code":"DEMO","name":"示范养老机构","status":1}`。

关键输出：

- Flyway：`Successfully validated 2 migrations` → `Migrating to version "1 - l0 core"` → `"2 - l1a profile"`，`flyway_schema_history` 2 行。
- `/poc/db`：`{"database":"kangyang_poc","serverVersion":"8.0.19","tableCount":40,"flywayHistory":2}`（40 = 39 业务表 + 历史表）。
- `/actuator/health`：`UP`。
- `/poc/tenants`：seed 前 `[]`，seed 后返回 DEMO 租户，字段下划线→驼峰映射正常。

## 三个必须记住的坑

1. **Boot 4 把自动配置拆成独立模块**：只加 `flyway-core` 不会触发迁移，必须加 `spring-boot-starter-flyway`（内含 `spring-boot-flyway`）。同理 Boot 4 的 Web starter 叫 `spring-boot-starter-webmvc`，不是老的 `spring-boot-starter-web`。
2. **本机全局 `JAVA_HOME` 就指向 JDK 8**（`D:\Eclipse Adoptium\jdk-8.0.432.6-hotspot`），`mvn` 会跟着用 8，`spring-boot-maven-plugin` 直接抛 `UnsupportedClassVersionError: class file version 61.0 ... up to 52.0`。所以不能"有 JAVA_HOME 就用"，必须校验版本：`scripts/build.ps1` 读 `$JDK\release` 里的 `JAVA_VERSION="17`，挑不到就报错，不静默降级。
3. **`TINYINT(1)` 在 MySQL 8.0.19 上会刷 deprecation 警告**（`Integer display width is deprecated`，SQL State HY000 / Error Code 1681）。不阻断，但 8.4 之后显示宽度彻底移除，布尔语义要靠 `BOOLEAN` 别名显式表达 —— 迁移脚本里的 `TINYINT(1)` 是技术债，下一版迁移时统一改 `BOOLEAN`（等价存储，不影响现有数据）。

## 未验证 / 风险

- **JeecgBoot 与 Boot 4 不共存**：JeecgBoot 主线依赖 Boot 3.x 的 starter，迁移到 Boot 4 需要它自己先升级。二者只能选一个：走 Boot 4.2（本 PoC 已证明可行，代价是放弃 JeecgBoot 的代码生成与低代码页面）；或留在 Boot 3.x（3.5 OSS 已于 2026-06-30 结束，等于从停维分支起步，方案 §1.2 明确否决）。**结论：Boot 4.2 路径成立，JeecgBoot 只能当参考实现，不引入依赖。**
- MySQL 8.4 LTS 未测；容器只有 8.0.19。8.4 的差异点已知有：`mysql_native_password` 默认关闭（当前 compose 已显式开启，迁移时要改 `caching_sha2_password`）、`TINYINT(1)` 显示宽度移除。
- 前端矩阵（Vue 3 / Vite / uni-app）：v5.62 起有首轮实测（in-app browser 684×727：租户登录页浅色 / 平台登录页 / 平台租户台 / 品牌配置弹窗 / 深色模式登录页 / `/m/tasks` 移动端），但 **417 精确视口（in-app browser 无 setViewport）、长辈模式 `fontScale=LARGE`、`prefers-reduced-motion` 仍未实测**；后端部分见上。
- 只验证了「空库从零迁移」，未验证「已有库增量升级」（V3 之后才有意义）。
