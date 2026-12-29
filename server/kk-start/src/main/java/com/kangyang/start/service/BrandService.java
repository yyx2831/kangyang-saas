package com.kangyang.start.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.kangyang.core.cache.CacheEpochService;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 品牌与主题（白标）链路（T1.2）：把 {@code tenant_brands} 接成可读可配、各端即时生效的服务端主体。
 *
 * <p><b>三条不变量</b>（契约 {@code docs/contracts/brand-theme.yaml} 的 description 段落是权威）：</p>
 * <ol>
 *   <li><b>防枚举</b>：匿名 {@code bootstrap} 对「不存在 / 停用 / 无品牌包 / 有包」四种租户态回<b>同一套字段、
 *       同一 200、同一话术</b>，只值不同；不回显 tenantCode，不回任何存在性标志。</li>
 *   <li><b>派生只在服务端</b>：色阶、{@code onPrimary}、语义色全部在这里算，前端只把结果铺进 {@code :root}；
 *       预览与保存<b>共用同一个 {@link #derive}</b>，不允许「预览合规、保存却回退」两套账。</li>
 *   <li><b>写路径一个事务</b>：写活跃行 → 回写 {@code contrast_passed} → {@code bump(tenantId, "brand")}，
 *       不需要 afterCommit 补刀（代际号与业务写入同事务）。</li>
 * </ol>
 *
 * <p><b>themeVersion 就是 brand 代际号</b>：T1 不改表、无新迁移，而 {@code tenant_brands} 没有版本列，
 * 所以品牌包版本取 {@code cache_epochs(scope=brand)} 的代际号——它本来就是「这个租户的品牌包变过几次」，
 * PUT 一次 +1、preview 不动、跨实例天然一致，正好满足契约里 themeVersion 的全部语义。</p>
 *
 * <p><b>缓存</b>：按 tenant 缓存<b>整份品牌包</b>（不只缓存 colors，否则名称与色阶会互相矛盾），
 * TTL 默认 60 秒（{@code kangyang.brand.cache.ttl-seconds}），命中前先比库里的代际号，不一致即重算。</p>
 */
@Service
public class BrandService {

    private static final Logger log = LoggerFactory.getLogger(BrandService.class);

    /** 内置默认主色「暖阳」（对白底 5.20:1，达标有余量）。回退与「查不到品牌包」都落在它身上。 */
    static final String DEFAULT_PRIMARY = "#C2410C";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern TENANT_CODE = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Pattern HEX = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    /** bootstrap 的参数错误只有这一句：缺参与非法字符共用，避免「哪种错法」本身变成探测信道。 */
    private static final String BOOTSTRAP_PARAM_MESSAGE = "参数不合法：tenantCode 缺失或含非法字符";

    private static final String NOTE_PREVIEW = "本接口只读，一条配置都不会被改动";
    private static final String NOTE_SAVED = "已保存：各端下一个请求即生效，不发版；对比度未达标时已回退";

    /** 缓存条目上限：正常租户量远小于此值，超过说明有租户 id 泄漏，整表清空即可。 */
    private static final int MAX_CACHE_ENTRIES = 5000;

    /** cssVars 的白名单枚举：主题级定制的全部可配空间，不给自定义 CSS/HTML/脚本。 */
    private static final Map<String, Set<String>> CSS_VAR_ENUMS = Map.of(
            "preset", Set.of("WARM_DAWN", "BAMBOO", "OCEAN", "HIGH_CONTRAST", "MIDNIGHT", "CUSTOM"),
            "radius", Set.of("SMALL", "MEDIUM", "LARGE"),
            "density", Set.of("COMPACT", "COMFORT", "LOOSE"),
            "fontScale", Set.of("NORMAL", "LARGE", "XLARGE"),
            "fontFamily", Set.of("SYSTEM", "SERIF", "ROUNDED"),
            "shadow", Set.of("FLAT", "SOFT", "GLASS"),
            "motion", Set.of("OFF", "REDUCED", "FULL"),
            "loginLayout", Set.of("SPLIT", "CENTER", "FULLSCREEN", "BRAND_WALL"),
            "sidebarStyle", Set.of("SOLID", "GLASS", "THIN_LINE"),
            "darkMode", Set.of("LIGHT", "DARK", "AUTO"));
    private static final Set<String> CSS_VAR_BOOLEANS = Set.of("glass");
    private static final List<String> LOGIN_KEYS = List.of("welcomeText", "subtitle", "backgroundUrl", "illustrationUrl");

    private static final Map<String, Object> DEFAULT_CSS_VARS;
    private static final Map<String, String> SEMANTIC_BASE;
    private static final Map<String, String> SEMANTIC_HIGH_CONTRAST;

    static {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("preset", "WARM_DAWN");
        vars.put("radius", "MEDIUM");
        vars.put("density", "COMFORT");
        vars.put("fontScale", "NORMAL");
        vars.put("fontFamily", "SYSTEM");
        vars.put("shadow", "SOFT");
        vars.put("motion", "REDUCED");
        vars.put("glass", Boolean.FALSE);
        vars.put("loginLayout", "SPLIT");
        vars.put("sidebarStyle", "SOLID");
        vars.put("darkMode", "LIGHT");
        DEFAULT_CSS_VARS = java.util.Collections.unmodifiableMap(vars);

        Map<String, String> base = new LinkedHashMap<>();
        base.put("success", "#1F8A4C");
        base.put("warning", "#B26A00");
        base.put("danger", "#C62828");
        base.put("info", "#2F6FED");
        SEMANTIC_BASE = java.util.Collections.unmodifiableMap(base);

        Map<String, String> hc = new LinkedHashMap<>();
        hc.put("success", "#0B6B2F");
        hc.put("warning", "#8A4B00");
        hc.put("danger", "#A31515");
        hc.put("info", "#1D4ED8");
        SEMANTIC_HIGH_CONTRAST = java.util.Collections.unmodifiableMap(hc);
    }

    private final JdbcTemplate jdbc;
    private final CacheEpochService epochs;
    /**
     * 只用于读写库里的 JSON 列（colors / css_vars / login_config），不参与 HTTP 序列化——
     * 响应体走 Spring Boot 4 自带的 Jackson 3 转换器。自己 new 一个而不是注入，
     * 是为了不让「内核用哪套 ObjectMapper」这种装配问题波及品牌链路。
     */
    private final ObjectMapper mapper = new ObjectMapper();
    private final long ttlNanos;
    private final String defaultPlatformName;
    private final Map<Long, Entry> cache = new ConcurrentHashMap<>();

    public BrandService(JdbcTemplate jdbc, CacheEpochService epochs,
                        @Value("${kangyang.brand.cache.ttl-seconds:60}") long ttlSeconds,
                        @Value("${kangyang.brand.default.platform-name:康养 SaaS}") String defaultPlatformName) {
        this.jdbc = jdbc;
        this.epochs = epochs;
        this.ttlNanos = Math.max(1, ttlSeconds) * 1_000_000_000L;
        this.defaultPlatformName = defaultPlatformName;
    }

    // ================= 对外 API =================

    /** 登录后读取当前租户品牌包（tenantId 一律从上下文取，不接受任何租户参数）。 */
    public BrandPackage packageOf(long tenantId) {
        long epoch = epochs.epochOf(tenantId, CacheEpochService.BRAND);
        Entry cached = cache.get(tenantId);
        long now = System.nanoTime();
        if (cached != null && cached.epoch == epoch && now < cached.expireAtNanos) {
            return cached.pkg;
        }
        if (cached != null) {
            cache.remove(tenantId, cached);
        }
        BrandPackage pkg = buildPackage(tenantId, epoch);
        put(tenantId, new Entry(pkg, now + ttlNanos, epoch));
        return pkg;
    }

    /**
     * 匿名登录页预取：按 tenantCode 归一化后限定单行。
     * 四种租户态（不存在 / 停用 / 无品牌包 / 有包）回同一套字段与同一话术，只值不同。
     */
    public BrandPackage bootstrap(String tenantCode) {
        String code = tenantCode == null ? "" : tenantCode.trim().toUpperCase(Locale.ROOT);
        if (!TENANT_CODE.matcher(code).matches()) {
            throw new BizException(ErrorCode.PARAM_INVALID, BOOTSTRAP_PARAM_MESSAGE);
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, status from tenants where code = ? and deleted_at is null limit 1", code);
        if (rows.isEmpty()) {
            return defaultPackage(0L);
        }
        Map<String, Object> tenant = rows.get(0);
        // tenants.status 是 tinyint(1)，JDBC 会映射成 Boolean 而不是 Number——这里必须走 truthy，
        // 否则所有合法租户都被判成「停用」，bootstrap 永远回 version=0 的默认包（B10/B45 抓到的两套白标）。
        if (!truthy(tenant.get("status"))) {
            return defaultPackage(0L);
        }
        return packageOf(((Number) tenant.get("id")).longValue());
    }

    /** 平台侧读取配置：白标包 + 内部状态（contrastPassed / status / updatedBy / updatedAt）。只读、不写审计。 */
    public BrandConfig configOf(long tenantId) {
        requireTenant(tenantId);
        long epoch = epochs.epochOf(tenantId, CacheEpochService.BRAND);
        Map<String, Object> row = activeRow(tenantId);
        if (row == null) {
            BrandPackage pkg = defaultPackage(epoch);
            return new BrandConfig(pkg.platformName(), pkg.logoUrl(), pkg.faviconUrl(), pkg.colors(),
                    pkg.cssVars(), pkg.login(), pkg.themeVersion(), false, 1, null, null);
        }
        String primary = storedPrimary(row);
        return new BrandConfig(
                text(row.get("platform_name"), defaultPlatformName),
                url(row.get("logo_url")),
                url(row.get("favicon_url")),
                colorsMap(primary, String.valueOf(cssVarsOf(readJson(row.get("css_vars"))).get("preset"))),
                cssVarsOf(readJson(row.get("css_vars"))),
                loginOf(readJson(row.get("login_config"))),
                epoch,
                truthy(row.get("contrast_passed")),
                // 同上：status 是 tinyint(1)，读出来可能是 Boolean，用 truthy 归一
                truthy(row.get("status")) ? 1 : 0,
                row.get("updated_by") == null ? null : ((Number) row.get("updated_by")).longValue(),
                fmt(row.get("updated_at")));
    }

    /**
     * 只读预演：与 PUT 共用同一份 {@link #derive}，不写库、不写审计、不 bump、不改 themeVersion。
     * 返回的包带「假如保存后会变成的版本号」（当前代际号 +1），这样它与真保存后的 config 逐字段可比。
     */
    public Map<String, Object> preview(long tenantId, BrandUpdateCmd cmd) {
        requireTenant(tenantId);
        Derived d = derive(cmd, tenantId);
        long nextVersion = epochs.epochOf(tenantId, CacheEpochService.BRAND) + 1;
        // 契约字段名是 package，而 package 是 Java 关键字、不能做 record 组件名，所以这里用 Map 装。
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("package", d.toPackage(nextVersion));
        out.put("validation", d.validation());
        out.put("note", NOTE_PREVIEW);
        return out;
    }

    /** 保存：写活跃行 + 回写对比度结论 + 同事务 bump 代际号。 */
    @Transactional
    public BrandUpdateResult update(long tenantId, BrandUpdateCmd cmd) {
        requireTenant(tenantId);
        Derived d = derive(cmd, tenantId);
        long operator = TenantContext.currentUserIdOrZero();
        String colorsJson = writeJson(Map.of("primary", d.effectivePrimary()));
        String cssVarsJson = writeJson(d.cssVars());
        String loginJson = writeJson(d.login());
        int contrastPassed = d.validation().passed() ? 1 : 0;

        Long rowId = activeRowId(tenantId);
        if (rowId == null) {
            jdbc.update("insert into tenant_brands(tenant_id, platform_name, logo_url, favicon_url, colors,"
                            + " css_vars, login_config, contrast_passed, status, created_by, updated_by)"
                            + " values(?,?,?,?,?,?,?,?,1,?,?)",
                    tenantId, d.platformName(), d.logoUrl(), d.faviconUrl(), colorsJson, cssVarsJson, loginJson,
                    contrastPassed, operator, operator);
        } else {
            jdbc.update("update tenant_brands set platform_name = ?, logo_url = ?, favicon_url = ?, colors = ?,"
                            + " css_vars = ?, login_config = ?, contrast_passed = ?, status = 1, updated_by = ?"
                            + " where id = ?",
                    d.platformName(), d.logoUrl(), d.faviconUrl(), colorsJson, cssVarsJson, loginJson,
                    contrastPassed, operator, rowId);
        }
        long version = epochs.bump(tenantId, CacheEpochService.BRAND);
        cache.remove(tenantId);

        BrandConfig config = new BrandConfig(d.platformName(), d.logoUrl(), d.faviconUrl(), d.colors(),
                d.cssVars(), d.login(), version, d.validation().passed(), 1, operator,
                LocalDateTime.now().format(TS));
        return new BrandUpdateResult(config, d.validation(), NOTE_SAVED);
    }

    // ================= 校验与派生（preview 与 PUT 共用这一份） =================

    private Derived derive(BrandUpdateCmd cmd, long tenantId) {
        if (cmd == null) {
            throw param("body", "请求体不能为空");
        }
        String name = cmd.platformName() == null ? null : cmd.platformName().trim();
        if (name == null || name.isEmpty()) {
            throw param("platformName", "不能为空");
        }
        if (name.length() > 128) {
            throw param("platformName", "最长 128 个字符");
        }
        String logoUrl = checkUrl("logoUrl", cmd.logoUrl(), 255);
        String faviconUrl = checkUrl("faviconUrl", cmd.faviconUrl(), 255);

        Map<String, Object> colorsIn = cmd.colors();
        if (colorsIn == null || colorsIn.get("primary") == null) {
            throw param("colors.primary", "不能为空");
        }
        for (String key : colorsIn.keySet()) {
            if (!"primary".equals(key)) {
                throw param("colors." + key, "不可写（其余颜色由服务端派生）");
            }
        }
        Object rawPrimary = colorsIn.get("primary");
        if (!(rawPrimary instanceof String s)) {
            throw param("colors.primary", "必须是 #RRGGBB 形式的字符串");
        }
        String submitted = s.trim().toUpperCase(Locale.ROOT);
        if (!HEX.matcher(submitted).matches()) {
            throw param("colors.primary", "必须是 #RRGGBB 形式的十六进制颜色");
        }

        Map<String, Object> cssVars = validateCssVars(cmd.cssVars());
        Map<String, Object> login = validateLogin(cmd.login());

        double ratio = ContrastChecker.ratio(submitted, ContrastChecker.ON_LIGHT);
        boolean passed = ratio >= ContrastChecker.MIN_RATIO;
        String effective = submitted;
        boolean fallbackApplied = false;
        List<String> warnings = new ArrayList<>();
        if (!passed) {
            String previous = previousPrimary(tenantId);
            effective = previous != null && ContrastChecker.passesOnWhite(previous) ? previous : DEFAULT_PRIMARY;
            fallbackApplied = true;
            warnings.add("品牌色对比度 " + ContrastChecker.round2(ratio) + ":1 未达 4.5:1，已回退为 " + effective);
        }
        String onPrimary = ContrastChecker.onPrimary(effective);
        double onRatio = ContrastChecker.ratio(onPrimary, effective);
        if (onRatio < ContrastChecker.MIN_RATIO) {
            warnings.add("主色上的文字色对比度 " + ContrastChecker.round2(onRatio) + ":1 未达 4.5:1，请调整主色深浅");
        }
        if (fallbackApplied) {
            log.warn("品牌主色对比度未达标，已回退：tenantId={} submitted={} ratio={} fallback={}",
                    tenantId, submitted, ContrastChecker.round2(ratio), effective);
        }

        BrandValidation validation = new BrandValidation(ContrastChecker.round2(ratio), passed, fallbackApplied,
                List.copyOf(warnings));
        return new Derived(name, logoUrl, faviconUrl, effective,
                colorsMap(effective, String.valueOf(cssVars.get("preset"))), cssVars, login, validation);
    }

    private Map<String, Object> validateCssVars(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>(DEFAULT_CSS_VARS);
        if (in == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (CSS_VAR_BOOLEANS.contains(key)) {
                if (!(value instanceof Boolean b)) {
                    throw param("cssVars." + key, "必须是布尔值");
                }
                out.put(key, b);
                continue;
            }
            Set<String> allowed = CSS_VAR_ENUMS.get(key);
            if (allowed == null) {
                throw param("cssVars." + key, "不在可配置白名单内");
            }
            if (!(value instanceof String s) || !allowed.contains(s)) {
                throw param("cssVars." + key, "取值必须是 " + String.join(" / ", allowed) + " 之一");
            }
            out.put(key, s);
        }
        return out;
    }

    private Map<String, Object> validateLogin(Map<String, Object> in) {
        Map<String, Object> out = defaultLogin();
        if (in == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : in.entrySet()) {
            String key = e.getKey();
            if (!LOGIN_KEYS.contains(key)) {
                throw param("login." + key, "不在可配置白名单内");
            }
            Object value = e.getValue();
            if (value == null) {
                continue;
            }
            if (!(value instanceof String s)) {
                throw param("login." + key, "必须是字符串");
            }
            String t = s.trim();
            if (t.isEmpty()) {
                continue;
            }
            int max = "welcomeText".equals(key) ? 64 : "subtitle".equals(key) ? 96 : 255;
            if (key.endsWith("Url")) {
                out.put(key, checkUrl("login." + key, t, max));
            } else {
                if (t.length() > max) {
                    throw param("login." + key, "最长 " + max + " 个字符");
                }
                out.put(key, t);
            }
        }
        return out;
    }

    /** URL 白名单：只接受平台侧上传返回的站内相对路径（以 {@code /} 开头且非 {@code //}）。 */
    private String checkUrl(String field, String value, int max) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        if (t.isEmpty()) {
            return null;
        }
        if (t.length() > max) {
            throw param(field, "最长 " + max + " 个字符");
        }
        if (!t.startsWith("/") || t.startsWith("//")) {
            throw param(field, "只接受平台侧上传返回的站内相对路径（以 / 开头）");
        }
        return t;
    }

    // ================= 组装 =================

    private BrandPackage buildPackage(long tenantId, long themeVersion) {
        Map<String, Object> row = activeRow(tenantId);
        if (row == null || !truthy(row.get("status"))) {
            return defaultPackage(themeVersion);
        }
        Map<String, Object> cssVars = cssVarsOf(readJson(row.get("css_vars")));
        return new BrandPackage(
                text(row.get("platform_name"), defaultPlatformName),
                url(row.get("logo_url")),
                url(row.get("favicon_url")),
                colorsMap(storedPrimary(row), String.valueOf(cssVars.get("preset"))),
                cssVars,
                loginOf(readJson(row.get("login_config"))),
                themeVersion);
    }

    private BrandPackage defaultPackage(long themeVersion) {
        return new BrandPackage(defaultPlatformName, null, null,
                colorsMap(DEFAULT_PRIMARY, String.valueOf(DEFAULT_CSS_VARS.get("preset"))),
                new LinkedHashMap<>(DEFAULT_CSS_VARS),
                defaultLogin(),
                themeVersion);
    }

    private static Map<String, Object> defaultLogin() {
        Map<String, Object> login = new LinkedHashMap<>();
        login.put("welcomeText", "欢迎登录");
        login.put("subtitle", null);
        login.put("backgroundUrl", null);
        login.put("illustrationUrl", null);
        return login;
    }

    /** 主色 → 完整派生色：色阶 / onPrimary / 语义色。不达标的主色在这里回退，不让坏值下发到端上。 */
    private static Map<String, Object> colorsMap(String primary, String preset) {
        String effective = ContrastChecker.passesOnWhite(primary) ? primary : DEFAULT_PRIMARY;
        Map<String, Object> colors = new LinkedHashMap<>();
        colors.put("primary", effective);
        colors.put("onPrimary", ContrastChecker.onPrimary(effective));
        colors.put("light3", ContrastChecker.mix(effective, ContrastChecker.ON_LIGHT, 0.30));
        colors.put("light5", ContrastChecker.mix(effective, ContrastChecker.ON_LIGHT, 0.50));
        colors.put("light7", ContrastChecker.mix(effective, ContrastChecker.ON_LIGHT, 0.70));
        colors.put("light8", ContrastChecker.mix(effective, ContrastChecker.ON_LIGHT, 0.80));
        colors.put("light9", ContrastChecker.mix(effective, ContrastChecker.ON_LIGHT, 0.90));
        colors.put("dark2", ContrastChecker.mix(effective, "#000000", 0.20));
        colors.put("semantic", new LinkedHashMap<>(
                "HIGH_CONTRAST".equals(preset) ? SEMANTIC_HIGH_CONTRAST : SEMANTIC_BASE));
        return colors;
    }

    private Map<String, Object> cssVarsOf(Map<String, Object> stored) {
        Map<String, Object> out = new LinkedHashMap<>(DEFAULT_CSS_VARS);
        if (stored == null) {
            return out;
        }
        for (Map.Entry<String, Object> e : stored.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (CSS_VAR_BOOLEANS.contains(key)) {
                if (value instanceof Boolean b) {
                    out.put(key, b);
                }
                continue;
            }
            Set<String> allowed = CSS_VAR_ENUMS.get(key);
            if (allowed != null && value instanceof String s && allowed.contains(s)) {
                out.put(key, s);
            }
        }
        return out;
    }

    private Map<String, Object> loginOf(Map<String, Object> stored) {
        Map<String, Object> out = defaultLogin();
        if (stored == null) {
            return out;
        }
        for (String key : LOGIN_KEYS) {
            Object value = stored.get(key);
            if (value instanceof String s && !s.isBlank()) {
                out.put(key, s);
            }
        }
        return out;
    }

    // ================= 读库 =================

    private Map<String, Object> activeRow(long tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, platform_name, logo_url, favicon_url, colors, css_vars, login_config,"
                        + " contrast_passed, status, updated_by, updated_at"
                        + " from tenant_brands where tenant_id = ? and deleted_at is null limit 1", tenantId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long activeRowId(long tenantId) {
        List<Long> ids = jdbc.queryForList(
                "select id from tenant_brands where tenant_id = ? and deleted_at is null limit 1", Long.class, tenantId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private String previousPrimary(long tenantId) {
        Map<String, Object> row = activeRow(tenantId);
        return row == null ? null : storedPrimary(row);
    }

    private String storedPrimary(Map<String, Object> row) {
        Map<String, Object> colors = readJson(row.get("colors"));
        Object primary = colors == null ? null : colors.get("primary");
        if (primary instanceof String s) {
            String t = s.trim().toUpperCase(Locale.ROOT);
            if (HEX.matcher(t).matches()) {
                return t;
            }
        }
        return DEFAULT_PRIMARY;
    }

    private void requireTenant(long tenantId) {
        Integer n = jdbc.queryForObject("select count(*) from tenants where id = ? and deleted_at is null",
                Integer.class, tenantId);
        if (n == null || n == 0) {
            throw new BizException(ErrorCode.NOT_FOUND, "租户不存在（id=" + tenantId + "）");
        }
    }

    // ================= 小工具 =================

    private void put(long tenantId, Entry entry) {
        if (cache.size() >= MAX_CACHE_ENTRIES && !cache.containsKey(tenantId)) {
            cache.clear();
            log.warn("品牌包缓存条目数达到上限 {}，已整体清空（正常租户量应远小于该值）", MAX_CACHE_ENTRIES);
        }
        cache.put(tenantId, entry);
    }

    private Map<String, Object> readJson(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        String s = String.valueOf(raw);
        if (s.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            log.warn("品牌包 JSON 列解析失败，按默认值处理：{}", e.getMessage());
            return null;
        }
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new BizException(ErrorCode.BIZ_ERROR, "品牌配置序列化失败：" + e.getMessage());
        }
    }

    private static BizException param(String field, String reason) {
        return new BizException(ErrorCode.PARAM_INVALID, "参数不合法：" + field + " " + reason);
    }

    private static String text(Object v, String fallback) {
        if (v == null) {
            return fallback;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static String url(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static boolean truthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() != 0;
        }
        return false;
    }

    private static String fmt(Object v) {
        if (v instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime().format(TS);
        }
        if (v instanceof LocalDateTime ldt) {
            return ldt.format(TS);
        }
        return v == null ? null : String.valueOf(v);
    }

    // ================= 数据形状 =================

    /** 白标包：匿名 bootstrap 与登录后 GET /brand 的唯一响应体，字段集合恒定，不含任何内部状态。 */
    public record BrandPackage(String platformName, String logoUrl, String faviconUrl,
                               Map<String, Object> colors, Map<String, Object> cssVars,
                               Map<String, Object> login, long themeVersion) {
    }

    /** 平台侧配置视图 = 白标包 + 内部状态（不出现在租户/匿名响应里）。 */
    public record BrandConfig(String platformName, String logoUrl, String faviconUrl,
                              Map<String, Object> colors, Map<String, Object> cssVars,
                              Map<String, Object> login, long themeVersion,
                              boolean contrastPassed, int status, Long updatedBy, String updatedAt) {
    }

    /** 服务端对比度校验结论（唯一裁决，前端只做镜像预览）。 */
    public record BrandValidation(double contrastRatio, boolean passed, boolean fallbackApplied,
                                  List<String> warnings) {
    }

    /** 平台侧可写字段；PUT 与 preview 共用，校验器只有一份。 */
    public record BrandUpdateCmd(String platformName, String logoUrl, String faviconUrl,
                                 Map<String, Object> colors, Map<String, Object> cssVars,
                                 Map<String, Object> login) {
    }

    /** 保存结果；与 preview 共用同一份 validation 值。 */
    public record BrandUpdateResult(BrandConfig config, BrandValidation validation, String note) {
    }

    private record Derived(String platformName, String logoUrl, String faviconUrl, String effectivePrimary,
                           Map<String, Object> colors, Map<String, Object> cssVars, Map<String, Object> login,
                           BrandValidation validation) {

        BrandPackage toPackage(long themeVersion) {
            return new BrandPackage(platformName, logoUrl, faviconUrl, colors, cssVars, login, themeVersion);
        }
    }

    /** 缓存条目：整份品牌包 + 到期时刻（monotonic 纳秒）+ 算它时的代际号。 */
    private record Entry(BrandPackage pkg, long expireAtNanos, long epoch) {
    }
}
