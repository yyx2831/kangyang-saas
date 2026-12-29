package com.kangyang.start.web;

import com.kangyang.core.audit.Audit;
import com.kangyang.core.auth.LoginGuard;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.subscription.SubscriptionSweeper;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ErrorCode;
import com.kangyang.core.web.PageResult;
import com.kangyang.start.service.AuditReplayService;
import com.kangyang.start.service.AuditRetentionService;
import com.kangyang.start.service.BrandService;
import com.kangyang.start.service.PlatformAuthService;
import com.kangyang.start.service.PlatformLockEventService;
import com.kangyang.start.service.MaintenanceJobOverviewService;
import com.kangyang.start.service.OccupancySnapshotService;
import com.kangyang.start.service.PlatformTenantService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 平台运营通道接口。
 *
 * <p>整个 {@code /api/v1/platform/**} 只接受 {@code plt=1} 的平台 token（租户 token 进来一律 403），
 * 平台 token 也出不去租户接口——两条通道在 {@code JwtAuthInterceptor} 里按路径前缀互斥。</p>
 *
 * <p>这里不加 {@code @RequiresPerm}：平台主体没有权限点体系，登录时校验 {@code platform_subjects}
 * 有效期就够了。租户维度的聚合权限（{@code platform_tenant_grants}）后续按 scope_type 接。</p>
 */
@RestController
@RequestMapping("/api/v1/platform")
public class PlatformController {

    private final PlatformAuthService platformAuthService;
    private final PlatformTenantService platformTenantService;
    private final PlatformLockEventService platformLockEventService;
    private final SubscriptionSweeper subscriptionSweeper;
    private final LoginGuard loginGuard;
    private final BrandService brandService;
    private final com.kangyang.core.audit.DroppedAuditStore droppedAuditStore;
    private final AuditReplayService auditReplayService;
    private final com.kangyang.core.audit.AuditReadDaySweeper auditReadDaySweeper;
    private final MaintenanceJobOverviewService maintenanceJobOverviewService;
    private final OccupancySnapshotService occupancySnapshotService;
    private final AuditRetentionService auditRetentionService;

    public PlatformController(PlatformAuthService platformAuthService,
                              PlatformTenantService platformTenantService,
                              PlatformLockEventService platformLockEventService,
                              SubscriptionSweeper subscriptionSweeper,
                              LoginGuard loginGuard,
                              BrandService brandService,
                              com.kangyang.core.audit.DroppedAuditStore droppedAuditStore,
                              AuditReplayService auditReplayService,
                              com.kangyang.core.audit.AuditReadDaySweeper auditReadDaySweeper,
                              MaintenanceJobOverviewService maintenanceJobOverviewService,
                              OccupancySnapshotService occupancySnapshotService,
                              AuditRetentionService auditRetentionService) {
        this.platformAuthService = platformAuthService;
        this.platformTenantService = platformTenantService;
        this.platformLockEventService = platformLockEventService;
        this.subscriptionSweeper = subscriptionSweeper;
        this.loginGuard = loginGuard;
        this.brandService = brandService;
        this.droppedAuditStore = droppedAuditStore;
        this.auditReplayService = auditReplayService;
        this.auditReadDaySweeper = auditReadDaySweeper;
        this.maintenanceJobOverviewService = maintenanceJobOverviewService;
        this.occupancySnapshotService = occupancySnapshotService;
        this.auditRetentionService = auditRetentionService;
    }

    @PostMapping("/auth/login")
    @Audit(action = "platform.login", module = "platform", resourceType = "platform_subject", skipOnError = true)
    public ApiResult<PlatformAuthService.LoginResult> login(@RequestBody LoginCmd cmd,
                                                             jakarta.servlet.http.HttpServletRequest request) {
        return ApiResult.ok(platformAuthService.login(cmd.username(), cmd.password(),
                com.kangyang.core.web.ClientIp.of(request)));
    }

    /** 平台 token 续期（v3.4）：主体已撤销/账号已禁用时同样 401，不会签出可用 token。 */
    @PostMapping("/auth/refresh")
    @Audit(action = "platform.refresh", module = "platform", resourceType = "platform_subject")
    public ApiResult<PlatformAuthService.LoginResult> refresh(@RequestHeader("Authorization") String authorization) {
        return ApiResult.ok(platformAuthService.refresh(AuthController.bearer(authorization)));
    }

    /** 手动吊销租户全部 token（v3.4）：不改状态，只让已签发的 JWT 立刻失效。 */
    @PostMapping("/tenants/{id}/revoke-tokens")
    @Audit(action = "platform.tenant.revoke_tokens", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> revokeTokens(@PathVariable long id) {
        return ApiResult.ok(platformTenantService.revokeTokens(id));
    }

    /**
     * 开通租户：一次事务内建租户行、顶层组织、机构管理员角色与 7 个管理面权限点、管理员账号、角色绑定。
     * 未传 {@code adminPassword} 时生成 12 位随机密码，明文只在本次响应里返回一次。
     */
    @PostMapping("/tenants")
    @Audit(action = "platform.tenant.create", module = "platform", resourceType = "tenant")
    public ApiResult<Map<String, Object>> create(@RequestBody PlatformTenantService.CreateCmd cmd) {
        return ApiResult.ok(platformTenantService.create(cmd));
    }

    /**
     * 套餐目录：开通表单的「套餐」下拉数据源。两档差异（功能名称）直接给出来，运营不用背。
     */
    @GetMapping("/plans")
    @Audit(action = "platform.plan.list", module = "platform", resourceType = "plan")
    public ApiResult<List<Map<String, Object>>> plans() {
        return ApiResult.ok(platformTenantService.listPlans());
    }

    /** 功能目录（单项）：权益覆盖表单的下拉数据源。 */
    @GetMapping("/features")
    @Audit(action = "platform.feature.list", module = "platform", resourceType = "feature")
    public ApiResult<List<Map<String, Object>>> features() {
        return ApiResult.ok(platformTenantService.listFeatures());
    }

    @GetMapping("/tenants")
    @Audit(action = "platform.tenant.list", module = "platform", resourceType = "tenant")
    public ApiResult<PageResult<Map<String, Object>>> list(@RequestParam(defaultValue = "1") long page,
                                                         @RequestParam(defaultValue = "20") long size,
                                                         @RequestParam(required = false) String keyword,
                                                         @RequestParam(required = false) Integer status) {
        return ApiResult.ok(platformTenantService.list(page, size, keyword, status));
    }

    @GetMapping("/tenants/{id}")
    @Audit(action = "platform.tenant.get", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> get(@PathVariable long id) {
        return ApiResult.ok(platformTenantService.get(id));
    }

    @PatchMapping("/tenants/{id}/status")
    @Audit(action = "platform.tenant.status", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> updateStatus(@PathVariable long id, @RequestBody StatusCmd cmd) {
        return ApiResult.ok(platformTenantService.updateStatus(id, cmd.status(), cmd.remark()));
    }

    /**
     * 换套餐 / 续约：原地改订阅行（{@code planCode}）或延长到期日（{@code extendTo}），不动租户状态。
     * 续约会同步 {@code tenants.expire_at}，否则「订阅续了但登录仍报服务已到期」。
     */
    @PutMapping("/tenants/{id}/subscription")
    @Audit(action = "platform.tenant.subscription", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> updateSubscription(@PathVariable long id,
                                                             @RequestBody PlatformTenantService.SubscriptionCmd cmd) {
        return ApiResult.ok(platformTenantService.updateSubscription(id, cmd));
    }

    /** 权益快照：套餐 + 有效覆盖 + 最终功能集，与拦截器同一口径。 */
    @GetMapping("/tenants/{id}/entitlements")
    // v5.87：不挂 @Audit —— 读路径点一次写一行，实测该 action 已在审计表 2,186 行（这是「谁刷新了清单」，不是「谁改了什么」）
    public ApiResult<Map<String, Object>> entitlements(@PathVariable long id) {
        return ApiResult.ok(platformTenantService.entitlements(id));
    }

    /**
     * 换档影响预演（v5.1）：只读。回答「如果换成这个套餐，会掉哪些功能、哪些人的授权行落在那上面」，
     * 一条数据都不改——降档不替运营决定「谁该被清掉」。
     */
    @GetMapping("/tenants/{id}/plan-impact")
    @Audit(action = "platform.tenant.plan-impact", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> planImpact(@PathVariable long id,
                                                     @RequestParam(required = false) String planCode) {
        return ApiResult.ok(platformTenantService.planImpact(id, planCode));
    }

    /** 租户级权益微调：多给一项或关掉一项，同一功能原地覆盖。 */
    @PostMapping("/tenants/{id}/overrides")
    @Audit(action = "platform.tenant.override.upsert", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> upsertOverride(@PathVariable long id,
                                                         @RequestBody PlatformTenantService.OverrideCmd cmd) {
        return ApiResult.ok(platformTenantService.upsertOverride(id, cmd));
    }

    /** 撤销覆盖（软删），权益回落套餐本身。 */
    @DeleteMapping("/tenants/{id}/overrides/{overrideId}")
    @Audit(action = "platform.tenant.override.delete", module = "platform", resourceType = "tenant", resourceIdArg = 0)
    public ApiResult<Map<String, Object>> deleteOverride(@PathVariable long id, @PathVariable long overrideId) {
        return ApiResult.ok(platformTenantService.deleteOverride(id, overrideId));
    }

    /**
     * 登录锁定台账（v5.6，只读）：当前**这个实例**内存里被锁的账号与来源 IP + 阈值配置回显。
     *
     * <p>为什么加在平台平面：锁定是跨租户的运营事故（平台账号被撞开等于整个平面易手），
     * 而且租户侧看不到别人的锁。为什么<b>不加 {@code @Audit}</code>：运营在事故中会高频刷新这一页，
     * 每次写一行审计等于给审计表灌水，而本端点不改变任何东西、也没有「导出敏感数据」的风险——
     * 这和 v5.5「429 不写审计」是同一条原则：别让观测变成写放大。</p>
     *
     * <p>多实例部署时每实例各给一份（各自进程内存），<b>数字不同是正常的</b>，不做跨实例聚合。</p>
     */
    @GetMapping("/auth/login-locks")
    public ApiResult<Map<String, Object>> loginLocks() {
        return ApiResult.ok(loginGuard.snapshot());
    }

    /**
     * 跨实例锁定汇总（v5.8，只读）：把审计表里近 N 分钟的 {@code auth.login.lock} 按实例 / 维度 / 租户数一遍，
     * 外加最近若干条明细。
     *
     * <p>它补的正是 {@code /auth/login-locks} 的短处：那份快照只看得到<b>本进程</b>内存。审计表是双实例共享的，
     * 所以「另一台机器上锁了谁」只有在这条路径上才看得见。同样<b>不加 {@code @Audit}</code>：
     * 事故里运营会反复刷新，观测动作不该变成写放大。</p>
     *
     * <p>参数越界不报 400，直接夹到合法区间并<b>回显夹后的值</b>（{@code minutes} 1..1440、{@code limit} 1..100、
     * {@code offset} 负数当 0）——前端照着回显显示「近 N 分钟」，不会出现「你说 0 分钟、我按 0 算」。
     * {@code offset} 是 v5.14 的明细分页偏移（翻页按钮从这里跳；超过 total 就回空列表 + {@code hasMore=false}）。
     * {@code instance} 字段缺失的历史行（v5.7 之前）一律归「(未标注)」，不按时间反推。</p>
     */
    @GetMapping("/auth/lock-events")
    public ApiResult<Map<String, Object>> lockEvents(@RequestParam(defaultValue = "60") int minutes,
                                                     @RequestParam(defaultValue = "20") int limit,
                                                     @RequestParam(defaultValue = "0") int offset,
                                                     @RequestParam(required = false) String from,
                                                     @RequestParam(required = false) String to,
                                                     @RequestParam(required = false) String instance,
                                                     @RequestParam(required = false) String dimension,
                                                     @RequestParam(required = false) String tenantCode) {
        PlatformLockEventService.Window w = platformLockEventService.windowOf(minutes, from, to);
        return ApiResult.ok(platformLockEventService.summary(w, limit, offset, instance, dimension, tenantCode));
    }

    /**
     * 锁定事件导出 CSV（v5.9）：与汇总同一份筛选、同一份 where，一行一条事件。
     *
     * <p>与汇总端点不同，这里<b>写审计</b>（{@code platform.lock.export}）：导出是「把安全证据交出去」的动作，
     * 「谁把锁定记录导走过」本身就该被追溯——与 v4.8 审计导出的口径一致。因此它<b>不是</b>纯观测端点，
     * 反复点击会在审计表里留行；汇总端点仍然一行不写。</p>
     */
    @GetMapping("/auth/lock-events/export")
    @Audit(action = "platform.lock.export", module = "platform", resourceType = "login_lock")
    public ResponseEntity<byte[]> exportLockEvents(@RequestParam(defaultValue = "60") int minutes,
                                                   @RequestParam(required = false) String from,
                                                   @RequestParam(required = false) String to,
                                                   @RequestParam(required = false) String instance,
                                                   @RequestParam(required = false) String dimension,
                                                   @RequestParam(required = false) String tenantCode,
                                                   @RequestParam(required = false) String splitBy) {
        PlatformLockEventService.Window w = platformLockEventService.windowOf(minutes, from, to);
        // v5.13：splitBy 目前只认 instance（按实例拆 zip）。给别的值直接 400，而不是「当成不拆」——
        // 前端写错参数时，静默返回一份混在一起的 CSV 比报错更难发现。
        if (splitBy != null && !splitBy.isBlank()) {
            if (!"instance".equals(splitBy.trim())) {
                throw new BizException(ErrorCode.PARAM_INVALID,
                        "splitBy 只支持 instance（收到 " + splitBy.trim() + "）；不拆就直接不带这个参数");
            }
            PlatformLockEventService.SplitPack pack =
                    platformLockEventService.exportZip(w, instance, dimension, tenantCode);
            return ResponseEntity.ok()
                    .contentType(new MediaType("application", "zip"))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"" + platformLockEventService.splitZipFileName(w, instance, dimension, tenantCode) + "\"")
                    .header("X-Export-Files", String.valueOf(pack.files()))
                    .header("X-Export-Rows", String.valueOf(pack.rows()))
                    .body(pack.body());
        }
        String csv = platformLockEventService.csv(w, instance, dimension, tenantCode);
        String filename = platformLockEventService.csvFileName(w, instance, dimension, tenantCode);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Report-Rows", String.valueOf(csv.split("\n").length))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 平台侧审计日志：只含平台通道自己的操作（租户 id = 0），用于「谁在什么时候把哪家机构停用了」这类追溯。
     * 租户内部的业务审计不属于平台平面，这里查不到也不该能查。
     */
    @GetMapping("/audit-logs")
    @Audit(action = "platform.audit.list", module = "platform", resourceType = "audit_log")
    public ApiResult<PageResult<Map<String, Object>>> auditLogs(@RequestParam(defaultValue = "1") long page,
                                                               @RequestParam(defaultValue = "20") long size,
                                                               @RequestParam(required = false) String action,
                                                               @RequestParam(required = false) String result,
                                                               @RequestParam(required = false) String from,
                                                               @RequestParam(required = false) String to,
                                                               @RequestParam(required = false) Boolean targetDead) {
        return ApiResult.ok(platformTenantService.auditLogs(page, size, action, result, from, to, targetDead));
    }

    /**
     * 审计导出 CSV（v4.8）：与页面同一份筛选，一行一条记录。写审计（`platform.audit.export`）——
     * 「谁把审计台的数据导走过」本身就是要被追溯的动作，不能自己导出自己时留空白。
     */
    @GetMapping("/audit-logs/export")
    @Audit(action = "platform.audit.export", module = "platform", resourceType = "audit_log")
    public ResponseEntity<byte[]> exportAuditLogs(@RequestParam(required = false) String action,
                                                  @RequestParam(required = false) String result,
                                                  @RequestParam(required = false) String from,
                                                  @RequestParam(required = false) String to,
                                                  @RequestParam(required = false) Boolean targetDead) {
        String csv = platformTenantService.auditLogsCsv(action, result, from, to, targetDead);
        String filename = platformTenantService.auditExportFileName(from, to, targetDead);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Report-Rows", String.valueOf(csv.split("\n").length))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 审计落盘兜底（v5.71）：{@code audit_logs} 写不进去的那些记录，被追加在本地 JSON Lines 里，这里读条数与最近几行。
     *
     * <p>不写审计：它本身就是「审计写不进库」时的旁观窗口，写进去只会不停触发同一条失败路径，
     * 把真正的告警刷掉。</p>
     */
    @GetMapping("/audit-dropped")
    public ApiResult<Map<String, Object>> auditDropped(@RequestParam(defaultValue = "5") int recent) {
        return ApiResult.ok(droppedAuditStore.stats(recent));
    }

    /**
     * 审计落盘的人工回灌（v5.77）：把写库失败时落到 JSONL 的审计补写进 {@code audit_logs}。
     *
     * <p>不自动回灌：落盘行没有唯一键，自动重放会重复；这里按 {@code (trace_id, action)} 判重，
     * 已存在的行跳过并归档。{@code dryRun=true} 只看条数、不动库也不动文件。</p>
     */
    @PostMapping("/audit-dropped/replay")
    @Audit(action = "platform.audit.replay", module = "platform", resourceType = "audit_dropped")
    public ApiResult<Map<String, Object>> auditDroppedReplay(@RequestParam(defaultValue = "false") boolean dryRun) {
        return ApiResult.ok(auditReplayService.replay(dryRun));
    }

    /**
     * 死语境视图（v4.7）：哪些「已被停用 / 已过期 / 已删除 / 已不存在」的机构，审计台上还留着指向它的操作记录。
     *
     * <p>不写审计：它是翻页时的辅助汇总，写进去每分钟几十条 `platform.audit.dead_summary`，
     * 反而把真正要追溯的动作挤出第一页。</p>
     */
    @GetMapping("/audit-logs/dead-summary")
    public ApiResult<Map<String, Object>> auditDeadSummary(@RequestParam(defaultValue = "30") int limit) {
        return ApiResult.ok(platformTenantService.auditDeadSummary(limit));
    }

    /**
     * 维护任务总览（v5.93）：三个 cron 的开关、周期、周期键、判据与「最近一次真的跑了没有」，全部只读。
     *
     * <p>不挂 {@code @Audit}：这一屏会被反复刷新（同 v5.6 台账的理由，写进去只会自己制造噪声）。
     * 它要回答的问题是「不登机器、不看 yml，怎么知道今晚快照记没记、清扫开没开」——数据只有两处来源：
     * 启动时读到的配置 + {@code audit_logs} 里该任务的最近一条痕；没有痕就回 {@code lastRun=null}，
     * 不拿 cron 倒推一个「本该跑过」的时间填上去。</p>
     */
    @GetMapping("/maintenance/jobs")
    public ApiResult<Map<String, Object>> maintenanceJobs() {
        return ApiResult.ok(maintenanceJobOverviewService.overview());
    }

    /**
     * 审计到期只读台账（v5.98）：每年多少行会到期、现在过期多少、最早最晚到期日、表占多大——<b>只统计，不删</b>。
     *
     * <p>每条审计都带 {@code retain_until = created_at + 6 年}，可到期后怎么处置一直没定（AGENTS 规则 116：
     * 删真审计须单独立规矩并经用户批准）。没有这一屏，「要不要清理、从哪一年开始清」只能靠猜；
     * 有了它，讨论至少建立在实测数字上。响应里带一句 {@code deletionPolicy}，把这条口径写在接口本身，
     * 免得后来的人以为这里只差一个 {@code DELETE}。</p>
     *
     * <p>不挂 {@code @Audit}：这一屏会被反复刷新（同 v5.6 台账、v5.93 总览的理由）。</p>
     */
    @GetMapping("/audit-retention")
    public ApiResult<Map<String, Object>> auditRetention() {
        return ApiResult.ok(auditRetentionService.report());
    }

    /**
     * 审计到期处置的「批次预演」（v6.4，只读）：这一批会归档多少行、ID 区间、由哪些动作构成、粗估多大，
     * <b>不写文件、不删一行</b>。
     *
     * <p>规矩还没立（AGENTS 规则 116），但「要批准一个删除，先得看清会删掉哪一批」——所以先把边界算出来，
     * 删除入口继续不存在。三个口径（只取已到期、一次只算一批、先归档校验再删）写在响应 {@code guards} 里。</p>
     *
     * <p>{@code maxRows} 只接受 1..50000：给 0 或负数等于「删 0 行」这种假动作，给 100 万等于
     * 「一把删光」——两种都不该被这个端点默默接受，直接 400 让人把边界写清楚。</p>
     *
     * <p>不挂 {@code @Audit}：同台账，会被反复调（含边看边改 maxRows）。</p>
     */
    @GetMapping("/audit-retention/purge-plan")
    public ApiResult<Map<String, Object>> auditRetentionPurgePlan(
            @RequestParam(name = "maxRows", defaultValue = "5000") int maxRows) {
        if (maxRows < 1 || maxRows > 50000) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "maxRows 须在 1..50000 之间（收到 " + maxRows + "）：一次只预演一批");
        }
        return ApiResult.ok(auditRetentionService.purgePlan(maxRows));
    }

    /**
     * 手动跑一次读路径标记清扫（v5.89）。定时任务每天 03:10 跑，运维在「要腾空间、或刚改完保留天数」时用它。
     *
     * <p>只删 {@code audit_read_day} 的老行，不碰 {@code audit_logs}。幂等：没有老行时 {@code purged=0}。
     * 写审计 {@code platform.maintenance.purgeReadDay}——这是**写类**动作，不去重。v5.96 起摘要进 {@code after_digest}
 * （{@code after="#result.data"}，落 {@code {purged, retainDays, keepFrom}}）。</p>
     */
    @PostMapping("/maintenance/purge-read-day")
    @Audit(action = "platform.maintenance.purgeReadDay", module = "platform", resourceType = "audit_read_day",
                    after = "#result.data")
    public ApiResult<com.kangyang.core.audit.AuditReadDaySweeper.Report> purgeReadDay() {
        return ApiResult.ok(auditReadDaySweeper.purge());
    }

    /**
     * 手动把所有正常租户的「今天」在住/床位快照记一遍（v5.95）。
     *
     * <p>另外两个 cron 都有平台手动入口（订阅清扫、标记清扫），在住快照此前只有租户侧
     * {@code POST /reports/occupancy/snapshot}（要在某个租户语境里、只覆盖该租户与本人数据范围）。
     * 运维刚补录了床位或调了归属、想让今天的快照立刻跟上时，没法从平台侧一次做全量——这个端点补上。</p>
     *
     * <p><b>不接单活锁、也不查「今天跑过没有」</b>：手动的语义是「现在再记一次」，被「今天已执行过」挡住就点不动了。
     * 幂等交给 {@code on duplicate key update}：同一天同一院区原地更新，不会多出行来；
     * 与 23:55 的 cron 撞上也只是重算一遍同样的真实状态。</p>
     *
     * <p>写审计 {@code platform.maintenance.snapshotOccupancy}（写类动作，不去重），摘要落 {@code after_digest}
 * （v5.96：{@code after="#result.data"}，即 {@code {date, tenants, written}}）。</p>
     */
    @PostMapping("/maintenance/snapshot-occupancy")
    @Audit(action = "platform.maintenance.snapshotOccupancy", module = "platform", resourceType = "occupancy_snapshot",
                    after = "#result.data")
    public ApiResult<java.util.Map<String, Object>> snapshotOccupancy() {
        return ApiResult.ok(occupancySnapshotService.recordAllTenants(java.time.LocalDate.now()));
    }

    /**
     * 手动跑一次订阅到期清扫。定时任务按小时跑，运维在「刚给某家机构改完到期日、想立刻看到过期落地」时用它，
     * 免得等下一轮。清扫幂等，重复调不会重复迁移。
     */
    @PostMapping("/maintenance/sweep-subscriptions")
    @Audit(action = "platform.maintenance.sweep", module = "platform", resourceType = "subscription",
                    after = "#result.data")
    public ApiResult<SubscriptionSweeper.Report> sweepSubscriptions() {
        return ApiResult.ok(subscriptionSweeper.sweep());
    }

    /**
     * 平台侧读取租户品牌配置（T1.2）：白标包 + 内部状态（contrastPassed / status / updatedBy / updatedAt）。
     * 只读、不写审计；租户不存在回 40400。
     */
    @GetMapping("/tenants/{id}/brand")
    public ApiResult<BrandService.BrandConfig> brand(@PathVariable long id) {
        return ApiResult.ok(brandService.configOf(id));
    }

    /**
     * 平台侧保存品牌配置（T1.2）：一次事务内写活跃行 + 回写对比度结论 + {@code bump(tenantId, "brand")}。
     *
     * <p>{@code skipOnError = true}：请求体是运营与攻击者都能无限制造的输入，校验失败（40001）也留痕的话
     * 等于给这条端点一个免费写放大（v5.7 结论）。成功才留痕，{@code resource_id} 落租户 id。</p>
     */
    @PutMapping("/tenants/{id}/brand")
    @Audit(action = "platform.tenant.brand.update", module = "platform", resourceType = "tenant",
            resourceIdArg = 0, skipOnError = true)
    public ApiResult<BrandService.BrandUpdateResult> updateBrand(@PathVariable long id,
                                                                 @RequestBody BrandService.BrandUpdateCmd cmd) {
        return ApiResult.ok(brandService.update(id, cmd));
    }

    /**
     * 品牌配置只读预演（T1.2）：与 PUT 共用同一份 validate + derive，
     * 不写库、不写审计、不 bump 代际号、不改 themeVersion（守 v5.1「预演与真换档不能两套账」）。
     */
    @PostMapping("/tenants/{id}/brand/preview")
    public ApiResult<Map<String, Object>> previewBrand(@PathVariable long id,
                                                       @RequestBody BrandService.BrandUpdateCmd cmd) {
        return ApiResult.ok(brandService.preview(id, cmd));
    }

    public record LoginCmd(String username, String password) {
    }

    public record StatusCmd(int status, String remark) {
    }
}
