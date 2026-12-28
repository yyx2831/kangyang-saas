package com.kangyang.start.service;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.web.ErrorCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 跨实例锁定汇总（v5.8，只读）：把审计表里的 {@code auth.login.lock} 聚成「近 N 分钟谁被锁、哪台实例锁的」。
 *
 * <p>为什么要有这一屏：v5.6 的台账是<b>本进程内存</b>的快照，双实例各看各的、重启归零；v5.7 让每次锁定落一行审计，
 * 审计表就成了唯一的<b>跨实例</b>事实源。但「表里有数据」不等于「运营看得见」——要自己去审计页按动作名筛、
 * 再逐行读 JSON，事故里没人这么干。所以这里只做一件事：<b>把同一份数据按几个常用维度数一遍</b>。</p>
 *
 * <p>三条口径：</p>
 * <ol>
 *   <li><b>只读</b>：{@link #summary} 不写审计、不写任何表。观测不改变任何东西（与 v5.6 / v5.7 同一条原则）；
 *       导出 {@link #csv} 除外——它本身是「把证据交出去」的动作，由控制器上的 {@code @Audit} 留痕；</li>
 *   <li><b>不说「哪个实例」就当没标</b>：v5.7 之前的行没有 {@code instance} 字段，一律归「(未标注)」，
 *       不猜、不按时间反推——猜错比留白更糟；</li>
 *   <li><b>JSON 里的 {@code null} 与「键不存在」分开处理</b>：MySQL 的 {@code ->>} 对 JSON {@code null}
 *       返回字符串 {@code 'null'}（v5.7 踩过），所以统一用 {@code nullif(..., 'null')} 归一化，
 *       再把「平台通道」的 {@code tenantCode=null} 显示成「(平台通道)」。</li>
 * </ol>
 *
 * <p>v5.9 加了两件：<b>三个维度的等值筛选</b>（实例 / 维度 / 租户）与 <b>CSV 导出</b>。筛选是「在已数好的结果里
 * 收窄」——{@code total} 与三份分布一起收窄（三者必须自洽），而 {@code facets} 始终按<b>未筛选</b>的口径给一遍，
 * 否则前端下拉选中「DEMO」之后其它租户就消失了，用户再也切不回去。</p>
 */
@Service
public class PlatformLockEventService {

    /** 与 {@code LoginLockAuditor.ACTION} 同一个值：服务端只读这一种动作。 */
    private static final String ACTION = "auth.login.lock";

    /** v5.7 之前（以及未配置实例 id 的旧行）没有实例字段，统一归这里。 */
    private static final String UNLABELED = "(未标注)";

    /** 维度字段缺失时的标签（理论上不会发生：审计写入必带 dimension）。 */
    private static final String UNKNOWN_DIMENSION = "(未知)";

    /** 平台通道的 {@code tenantCode} 是 JSON null，给人看要写「(平台通道)」。 */
    private static final String PLATFORM_CHANNEL = "(平台通道)";

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 预设档（「近 N 分钟」）的上限：再长的「近 N 分钟」已经不是事故视图，该去审计页按日期查。 */
    private static final int MAX_PRESET_MINUTES = 1440;

    /**
     * 自定义区间的上限（v5.12）：24 小时 → 7 天。理由是「按周对账」这件事本身就要 7 天——
     * v5.11 把窗口扩成「从几点到几点」之后，最想要的那一段（上周一 00:00 到上周日 23:59）正好 10079 分钟，
     * 卡在 1440 就等于把唯一的业务用法挡在门外。再往前（月级、季级）仍请到审计页按日期查。
     */
    private static final int MAX_CUSTOM_MINUTES = 10080;

    /**
     * 自定义区间的时间入参格式（v5.11）：前端 date-picker 给的是 ISO {@code 2026-12-27T07:00:00}，
     * 人手敲的多半是空格写法；两种都收，只认「本地时间」，不做时区换算（部署只有一个时区）。
     */
    private static final List<DateTimeFormatter> INPUT_FMTS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

    /** 导出文件名里的时间片段：冒号不能进文件名，用紧凑写法 */
    private static final DateTimeFormatter FILE_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");

    /** 单次导出上限：超过就截断并在尾注写明（不静默截断）。拆分导出也共用这个「总行数」上限。 */
    private static final int CSV_MAX = 2000;

    /** 按实例拆包的文件数上限：pack 里塞几百个 CSV 已经没人会打开，该先用实例筛选收窄。 */
    private static final int SPLIT_MAX_FILES = 200;

    /** 导出表头逐字写死：Excel 里直接认列名，改一个字都会让别人的透视表断掉 */
    private static final String CSV_HEADER = "ID,时间,实例,维度,租户,用户名,IP,失败次数,锁定秒数,原因";

    private final JdbcTemplate jdbc;

    public PlatformLockEventService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 近 {@code minutes} 分钟的锁定事件汇总，可再按实例 / 维度 / 租户收窄。
     *
     * @param minutes    统计窗口（分钟），越界自动夹到 1..1440，<b>回显夹后的值</b>，前端照回显显示
     * @param limit      事件明细条数，夹到 1..100
     * @param offset     明细起始偏移（v5.14 分页：第 2 页起从这里跳），负数当 0，<b>回显夹后的值</b>
     * @param instance   可选：实例名等值筛选（传 {@code (未标注)} 可只看 v5.7 之前的行）
     * @param dimension  可选：{@code ACCOUNT} / {@code IP}
     * @param tenantCode 可选：租户编码；传 {@code (平台通道)} 看平台登录通道
     */
    public Map<String, Object> summary(Window w, int limit, int offset,
                                       String instance, String dimension, String tenantCode) {
        int l = Math.min(Math.max(limit, 1), 100);
        int o = Math.max(offset, 0);
        Cond c = cond(w, instance, dimension, tenantCode);

        Long total = jdbc.queryForObject("select count(*) from audit_logs" + c.where, Long.class, c.args.toArray());
        long t = total == null ? 0L : total;
        List<Map<String, Object>> evs = events(c.where, c.args, l, o);

        Map<String, Object> vo = new LinkedHashMap<>();
        vo.put("minutes", w.minutes());
        vo.put("custom", w.custom());
        vo.put("limit", l);
        vo.put("offset", o);
        vo.put("from", FMT.format(w.from()));
        vo.put("to", FMT.format(w.to()));
        vo.put("total", t);
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("instance", trimToNull(instance));
        filters.put("dimension", trimToNull(dimension));
        filters.put("tenantCode", trimToNull(tenantCode));
        vo.put("filters", filters);
        vo.put("instances", group(c.where, c.args, "instance", UNLABELED));
        vo.put("dimensions", group(c.where, c.args, "dimension", UNKNOWN_DIMENSION));
        vo.put("tenants", group(c.where, c.args, "tenantCode", PLATFORM_CHANNEL));
        // 分面：三个下拉的候选永远按「未筛选」口径给一遍，否则选中一个值之后别的选项就消失了
        Cond wide = cond(w, null, null, null);
        Map<String, Object> facets = new LinkedHashMap<>();
        facets.put("instances", group(wide.where, wide.args, "instance", UNLABELED));
        facets.put("dimensions", group(wide.where, wide.args, "dimension", UNKNOWN_DIMENSION));
        facets.put("tenants", group(wide.where, wide.args, "tenantCode", PLATFORM_CHANNEL));
        vo.put("facets", facets);
        vo.put("hasMore", (long) o + evs.size() < t);
        vo.put("events", evs);
        return vo;
    }

    /** v5.13 老签名（只看第 1 页）：明细从 0 开始。 */
    public Map<String, Object> summary(Window w, int limit,
                                       String instance, String dimension, String tenantCode) {
        return summary(w, limit, 0, instance, dimension, tenantCode);
    }

    /** v5.8 老签名的兼容入口：按「近 N 分钟」。 */
    public Map<String, Object> summary(int minutes, int limit,
                                       String instance, String dimension, String tenantCode) {
        return summary(window(minutes), limit, 0, instance, dimension, tenantCode);
    }

    /**
     * 一次查询的窗口：统一成 {@code [from, to]} 两个时刻，外加回显用的分钟数。
     * {@code custom=false} 表示「近 N 分钟」（to 取请求时刻），{@code true} 表示运营自己给的头尾。
     */
    public record Window(LocalDateTime from, LocalDateTime to, int minutes, boolean custom) {
    }

    /** 按「近 N 分钟」取窗口，越界夹到 1..1440（v5.8 的老口径）。 */
    public Window window(int minutes) {
        int m = clampMinutes(minutes);
        LocalDateTime now = LocalDateTime.now().withNano(0);
        return new Window(now.minusMinutes(m), now, m, false);
    }

    /**
     * 自定义区间（v5.11）：{@code [from, to]}。to 缺省＝现在，晚于现在就夹到现在；
     * 跨度上限 7 天（v5.12 从 24 小时放宽——「按周对账」本身就要一整周）。
     */
    public Window customWindow(String from, String to) {
        if (trimToNull(from) == null) {
            throw new BizException(ErrorCode.PARAM_INVALID, "自定义区间必须给 from（起始时间）；只想要「到某刻为止」请把 from 往前挪");
        }
        LocalDateTime now = LocalDateTime.now().withNano(0);
        LocalDateTime f = parseTime(from, "from");
        LocalDateTime t = trimToNull(to) == null ? now : parseTime(to, "to");
        if (t.isAfter(now)) {
            t = now; // 未来时间没有意义：直接夹到现在，不报错（回显夹后的值）
        }
        if (!t.isAfter(f)) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "to 必须晚于 from（收到 " + FMT.format(f) + " → " + FMT.format(t) + "）");
        }
        long span = Duration.between(f, t).toMinutes();
        if (span > MAX_CUSTOM_MINUTES) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "自定义区间最长 " + MAX_CUSTOM_MINUTES + " 分钟（7 天），收到 " + span
                            + " 分钟；更早的历史请到审计日志页按日期查");
        }
        return new Window(f, t, (int) Math.max(span, 1), true);
    }

    /** 两个入口合一：给了 from 或 to 就走自定义，都没给就按 minutes。 */
    public Window windowOf(int minutes, String from, String to) {
        return trimToNull(from) == null && trimToNull(to) == null ? window(minutes) : customWindow(from, to);
    }

    private static LocalDateTime parseTime(String raw, String field) {
        String s = raw.trim();
        for (DateTimeFormatter f : INPUT_FMTS) {
            try {
                return LocalDateTime.parse(s, f);
            } catch (DateTimeParseException ignored) {
                // 换下一种格式再试
            }
        }
        throw new BizException(ErrorCode.PARAM_INVALID,
                field + " 的时间格式不认识：" + s + "（要 2026-12-27T07:00:00 或 2026-12-27 07:00:00）");
    }

    /** 给控制器回显用的夹后窗口（导出文件名要用它，避免「说 60 分钟、文件名写 0」）。 */
    public int clampMinutes(int minutes) {
        return Math.min(Math.max(minutes, 1), MAX_PRESET_MINUTES);
    }

    /**
     * 导出 CSV：与汇总同一份筛选、同一份 where，一行一条事件。
     *
     * <p>带 UTF-8 BOM（Excel 直接双击不乱码）、尾注写清筛选与截断，格式与
     * {@code platform-audit-*.csv}（v4.8）保持一致——同一个团队看两份表不该有两种读法。</p>
     */
    public String csv(Window w, String instance, String dimension, String tenantCode) {
        Cond c = cond(w, instance, dimension, tenantCode);
        Long total = jdbc.queryForObject("select count(*) from audit_logs" + c.where, Long.class, c.args.toArray());
        List<Map<String, Object>> rows = events(c.where, c.args, CSV_MAX, 0);
        return csvText(rows, null, total == null ? 0 : total, w, instance, dimension, tenantCode);
    }

    /** 一份 CSV 正文：BOM + 表头 + 行 + 尾注。{@code note} 非空时多写一行（按实例拆分时写「本文件是哪一段」）。 */
    private String csvText(List<Map<String, Object>> rows, String note, long total,
                           Window w, String instance, String dimension, String tenantCode) {
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append(CSV_HEADER).append('\n');
        for (Map<String, Object> r : rows) {
            sb.append(csvCell(r.get("id"))).append(',')
                    .append(csvCell(r.get("createdAt"))).append(',')
                    .append(csvCell(r.get("instance"))).append(',')
                    .append(csvCell(r.get("dimension"))).append(',')
                    .append(csvCell(r.get("tenantCode") == null ? PLATFORM_CHANNEL : r.get("tenantCode"))).append(',')
                    .append(csvCell(r.get("username"))).append(',')
                    .append(csvCell(r.get("ipMasked"))).append(',')
                    .append(csvCell(r.get("failures"))).append(',')
                    .append(csvCell(r.get("lockSeconds"))).append(',')
                    .append(csvCell(r.get("reason"))).append('\n');
        }
        if (note != null) {
            sb.append("# 本文件：").append(note).append('\n');
        }
        sb.append("# 筛选：").append(describe(w, instance, dimension, tenantCode)).append('\n');
        sb.append("# 匹配共 ").append(total).append(" 条，本文件按 id 倒序含 ").append(rows.size()).append(" 条");
        if (note == null && total > rows.size()) {
            sb.append("（**已截断**：单次最多 ").append(CSV_MAX).append(" 条，请把窗口缩小后分批导出）");
        }
        sb.append('\n');
        sb.append("# 实例「(未标注)」= v5.7 之前的行没有 instance 字段；租户「(平台通道)」= 平台登录通道（tenantCode 为 null）\n");
        sb.append(w.custom()
                ? "# 自定义区间按「起止时刻」查（上界宽容 1 秒：created_at 是毫秒精度）；最长 7 天（10080 分钟）\n"
                : "# 窗口上限：预设档 24 小时（1440 分钟）、自定义区间 7 天（10080 分钟）；更早的历史请到审计日志页按日期查\n");
        return sb.toString();
    }

    /**
     * 按实例拆包导出（v5.13）：同一份 where / 同一批行，按「实例」分桶，每个实例一份 CSV，
     * 外加一份 {@code 00-index.csv} 索引（实例、条数、文件名），整体压成一个 zip。
     *
     * <p>为什么需要它：一次 7 天窗口导出来，10 台实例的行混在一张表里，交给不同的值班人只能手工拆；
     * 拆包的<b>总量</b>仍受 {@code CSV_MAX} 约束（是「同一批行换个装法」，不是「导更多」）。</p>
     */
    public SplitPack exportZip(Window w, String instance, String dimension, String tenantCode) {
        Cond c = cond(w, instance, dimension, tenantCode);
        Long totalObj = jdbc.queryForObject("select count(*) from audit_logs" + c.where, Long.class, c.args.toArray());
        long total = totalObj == null ? 0 : totalObj;
        List<Map<String, Object>> rows = events(c.where, c.args, CSV_MAX, 0);

        // 按实例分桶（LinkedHashMap 只为稳住顺序，最终按条数降序重排）
        Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String key = String.valueOf(r.get("instance"));
            buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        List<Map.Entry<String, List<Map<String, Object>>>> ordered = new ArrayList<>(buckets.entrySet());
        ordered.sort((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()));
        if (ordered.size() > SPLIT_MAX_FILES) {
            throw new BizException(ErrorCode.PARAM_INVALID,
                    "按实例拆最多 " + SPLIT_MAX_FILES + " 个文件（当前 " + ordered.size()
                            + " 个实例），请先用「实例」筛选收窄");
        }

        List<String> names = new ArrayList<>();
        for (int i = 0; i < ordered.size(); i++) {
            names.add(String.format("%02d-%s.csv", i + 1, safeName(ordered.get(i).getKey())));
        }

        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            // 索引：先给「拆成了什么」，再给每份明细——拿到包的人先看这张
            StringBuilder idx = new StringBuilder("\uFEFF");
            idx.append("序号,实例,条数,文件\n");
            for (int i = 0; i < ordered.size(); i++) {
                idx.append(i + 1).append(',')
                        .append(csvCell(ordered.get(i).getKey())).append(',')
                        .append(ordered.get(i).getValue().size()).append(',')
                        .append(csvCell(names.get(i))).append('\n');
            }
            idx.append("# 筛选：").append(describe(w, instance, dimension, tenantCode)).append('\n');
            idx.append("# 匹配共 ").append(total).append(" 条，本次共拆 ")
                    .append(ordered.size()).append(" 个实例文件 + 本索引\n");
            putEntry(zos, "00-index.csv", idx.toString());

            for (int i = 0; i < ordered.size(); i++) {
                String key = ordered.get(i).getKey();
                putEntry(zos, names.get(i), csvText(ordered.get(i).getValue(),
                        "实例「" + key + "」（" + ordered.get(i).getValue().size() + " 条）",
                        total, w, instance, dimension, tenantCode));
            }
            zos.finish();
            return new SplitPack(bos.toByteArray(), ordered.size() + 1, rows.size());
        } catch (IOException e) {
            throw new IllegalStateException("按实例拆包导出失败", e);
        }
    }

    /** 拆包导出结果：{@code body} 是 zip 字节，{@code files} = 实例文件数 + 1 份索引，{@code rows} = 数据行数（不含表头与注释） */
    public record SplitPack(byte[] body, int files, int rows) {
    }

    private static void putEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    /** 文件名安全化：中文标签落成英文、其余非 {@code [A-Za-z0-9._-]} 一律压成单个连字符 */
    private static String safeName(String label) {
        if (UNLABELED.equals(label)) {
            return "unlabeled";
        }
        String s = label.replaceAll("[^A-Za-z0-9._-]+", "-").replaceAll("-{2,}", "-");
        s = s.replaceAll("^-|-$", "");
        return s.isEmpty() ? "instance" : s;
    }

    /** 按实例拆包的文件名：`…-split.zip`；窗口与筛选口径与单份 CSV 完全一致 */
    public String splitZipFileName(Window w, String instance, String dimension, String tenantCode) {
        return csvFileName(w, instance, dimension, tenantCode).replace(".csv", "-split.zip");
    }

    /** v5.9 老签名的兼容入口：按「近 N 分钟」。 */
    public String csv(int minutes, String instance, String dimension, String tenantCode) {
        return csv(window(minutes), instance, dimension, tenantCode);
    }

    /** 导出文件名：窗口写成「60m」，有筛选时加 `-filtered`，便于多份并存 */
    public String csvFileName(Window w, String instance, String dimension, String tenantCode) {
        boolean filtered = trimToNull(instance) != null || trimToNull(dimension) != null || trimToNull(tenantCode) != null;
        String base = w.custom()
                ? "platform-lock-events-custom-" + FILE_FMT.format(w.from()) + "-" + FILE_FMT.format(w.to())
                : "platform-lock-events-" + w.minutes() + "m";
        return base + (filtered ? "-filtered" : "") + ".csv";
    }

    /** v5.9 老签名的兼容入口：按「近 N 分钟」。 */
    public String csvFileName(int minutes, String instance, String dimension, String tenantCode) {
        return csvFileName(window(minutes), instance, dimension, tenantCode);
    }

    /** 筛选的人话描述：写进 CSV 尾注，让拿到文件的人知道这是一份筛过的表 */
    private static String describe(Window w, String instance, String dimension, String tenantCode) {
        List<String> parts = new ArrayList<>();
        parts.add(w.custom()
                ? "自定义区间 " + FMT.format(w.from()) + " 至 " + FMT.format(w.to()) + "（" + w.minutes() + " 分钟）"
                : "窗口近 " + w.minutes() + " 分钟（" + FMT.format(w.from()) + " 起，止 " + FMT.format(w.to()) + "）");
        if (trimToNull(instance) != null) {
            parts.add("实例=" + instance.trim());
        }
        if (trimToNull(dimension) != null) {
            parts.add("维度=" + dimension.trim());
        }
        if (trimToNull(tenantCode) != null) {
            parts.add("租户=" + tenantCode.trim());
        }
        return String.join("；", parts);
    }

    /**
     * 一份 where：窗口 + 可选等值筛选。筛选用 {@code coalesce(nullif(...,'null'), 标签) = ?} 与分布同一口径，
     * 所以「传标签值本身」（如 {@code (未标注)}、{@code (平台通道)}）也能筛到，不需要另开一套语义。
     */
    private static Cond cond(Window w, String instance, String dimension, String tenantCode) {
        StringBuilder sb = new StringBuilder(" where tenant_id = 0 and action = ? and created_at >= ? and created_at <= ?");
        List<Object> args = new ArrayList<>();
        args.add(ACTION);
        args.add(Timestamp.valueOf(w.from()));
        // created_at 是 datetime(3)：上界宽容 1 秒，避免「本秒内刚写的行」被秒截断漏掉
        args.add(Timestamp.valueOf(w.to().plusSeconds(1)));
        appendFilter(sb, args, "instance", UNLABELED, instance);
        appendFilter(sb, args, "dimension", UNKNOWN_DIMENSION, dimension);
        appendFilter(sb, args, "tenantCode", PLATFORM_CHANNEL, tenantCode);
        return new Cond(sb.toString(), args, w.from());
    }

    private static void appendFilter(StringBuilder w, List<Object> args, String key, String nullLabel, String value) {
        String v = trimToNull(value);
        if (v == null) {
            return;
        }
        w.append(" and coalesce(nullif(after_digest->>'$.").append(key).append("', 'null'), ?) = ?");
        args.add(nullLabel);
        args.add(v);
    }

    /**
     * 按明细里的一个字段分组计数。{@code nullif(...)} 把 JSON {@code null} 归成 SQL NULL，再 {@code coalesce} 成标签；
     * 「键不存在」本来就会是 SQL NULL，两条路径合并到同一个标签里。
     */
    private List<Map<String, Object>> group(String where, List<Object> args, String key, String nullLabel) {
        List<Object> sqlArgs = new ArrayList<>();
        sqlArgs.add(nullLabel);
        sqlArgs.addAll(args);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select coalesce(nullif(after_digest->>'$." + key + "', 'null'), ?) as k, count(*) as c"
                        + " from audit_logs" + where + " group by k order by c desc, k asc",
                sqlArgs.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", r.get("k"));
            item.put("count", ((Number) r.get("c")).intValue());
            out.add(item);
        }
        return out;
    }

    /**
     * 明细一页：按 id 倒序，从 {@code offset} 起取 {@code limit} 条（v5.14 分页）。
     * 把 JSON 拆成平铺字段，前端不用再自己 parse。
     */
    private List<Map<String, Object>> events(String where, List<Object> args, int limit, int offset) {
        List<Object> sqlArgs = new ArrayList<>(args);
        sqlArgs.add(limit);
        sqlArgs.add(offset);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select id, created_at, ip,"
                        + " after_digest->>'$.instance' as inst,"
                        + " after_digest->>'$.dimension' as dim,"
                        + " after_digest->>'$.tenantCode' as tcode,"
                        + " after_digest->>'$.username' as uname,"
                        + " after_digest->>'$.ipMasked' as ipm,"
                        + " after_digest->>'$.failures' as fails,"
                        + " after_digest->>'$.lockSeconds' as locksec,"
                        + " after_digest->>'$.reason' as rsn"
                        + " from audit_logs" + where + " order by id desc limit ? offset ?",
                sqlArgs.toArray());
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.get("id"));
            item.put("createdAt", timeText(r.get("created_at")));
            item.put("instance", orUnlabeled(r.get("inst")));
            item.put("dimension", jsonNullToNull(r.get("dim")));
            item.put("tenantCode", jsonNullToNull(r.get("tcode")));
            item.put("username", jsonNullToNull(r.get("uname")));
            item.put("ipMasked", jsonNullToNull(r.get("ipm")));
            item.put("failures", toInt(r.get("fails")));
            item.put("lockSeconds", toInt(r.get("locksec")));
            item.put("reason", jsonNullToNull(r.get("rsn")));
            out.add(item);
        }
        return out;
    }

    private static String orUnlabeled(Object v) {
        String s = jsonNullToNull(v);
        return s == null ? UNLABELED : s;
    }

    /** 租户列给人看：JSON null（平台登录通道）写成「(平台通道)」 */
    private static String tenantText(Object v) {
        String s = jsonNullToNull(v);
        return s == null ? PLATFORM_CHANNEL : s;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /** CSV 单元格：含逗号 / 双引号 / 换行时用双引号包裹并把内部引号翻倍 */
    private static String csvCell(Object v) {
        if (v == null) {
            return "";
        }
        String s = String.valueOf(v);
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /**
     * 时间统一给 {@code yyyy-MM-dd HH:mm:ss}：{@code queryForList} 出来的是 {@link Timestamp}，
     * Jackson 会把它序列化成带 {@code T} 的 ISO 串，前端按「月-日 时:分」截取就会切错位。
     */
    private static String timeText(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp ts) {
            return FMT.format(ts.toLocalDateTime());
        }
        if (v instanceof LocalDateTime ldt) {
            return FMT.format(ldt);
        }
        return String.valueOf(v);
    }

    /** MySQL {@code ->>} 对 JSON null 返回字符串 {@code 'null'}：这里统一还原成真正的 null。 */
    private static String jsonNullToNull(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return "null".equals(s) ? null : s;
    }

    private static Integer toInt(Object v) {
        String s = jsonNullToNull(v);
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 一份筛选出来的 where + 绑定参数 + 窗口起点 */
    private static final class Cond {
        final String where;
        final List<Object> args;
        final LocalDateTime from;

        Cond(String where, List<Object> args, LocalDateTime from) {
            this.where = where;
            this.args = args;
            this.from = from;
        }
    }
}
