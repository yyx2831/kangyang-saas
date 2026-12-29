package com.kangyang.core.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 审计落盘兜底（v5.71）：{@code audit_logs} 写不进去时，把这一条追加进本地 JSON Lines 文件，而不是只打一行日志。
 *
 * <p>为什么要有它：审计的价值是「事后能查」，而写库失败恰好发生在最需要审计的时刻——库被锁、
 * DDL 在跑、连接断了。只打日志等于这条记录随日志轮转一起消失，事后查不到「谁做了什么」。</p>
 *
 * <p>边界：只追加、不自动回灌（回库会把「库里原本没有」这件事抹掉，且没有幂等键，重放会重复）；
 * 平台侧 {@code GET /api/v1/platform/audit-dropped} 读条数与最近几行，由人决定怎么补。</p>
 *
 * <p>序列化手写：kk-core 不带 Jackson（那是 kk-start 的 web 层依赖），而这里只需要
 * 「一条扁平 map → 一行 JSON」，为它引一个数据库列化框架不值得。</p>
 */
@Component
public class DroppedAuditStore {

    private static final Logger log = LoggerFactory.getLogger(DroppedAuditStore.class);

    /** 单文件上限 8MB：超了滚成 {@code .1}（覆盖上一份）。POC 量级够用，不做多份滚动。 */
    private static final long MAX_BYTES = 8L * 1024 * 1024;

    private final Path file;
    private final AtomicLong appended = new AtomicLong();

    public DroppedAuditStore(@Value("${kangyang.audit.dropped-file:logs/audit-dropped.jsonl}") String path) {
        this.file = Paths.get(path).toAbsolutePath();
    }

    public Path path() {
        return file;
    }

    /** 本进程启动以来成功落盘的条数（文件里已有的条数另算，见 {@link #stats(int)}） */
    public long appendedCount() {
        return appended.get();
    }

    /** 追加一行 JSON。返回 {@code false} 表示文件也写不成——那时只剩日志，这条审计就算真丢了。 */
    public synchronized boolean append(Map<String, Object> row) {
        try {
            Files.createDirectories(file.getParent());
            rotateIfTooLarge();
            Files.writeString(file, jsonLine(row) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            appended.incrementAndGet();
            return true;
        } catch (IOException e) {
            log.error("审计落盘失败（这条审计将丢失）path={}", file, e);
            return false;
        }
    }

    private void rotateIfTooLarge() throws IOException {
        if (Files.exists(file) && Files.size(file) > MAX_BYTES) {
            Files.move(file, Paths.get(file + ".1"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * 只读统计：文件路径、是否存在、行数、字节数、最近 N 行原文。
     *
     * <p>返回原文而不是解析后的对象：文件里的行本来就是 JSON，前端/人可以直接看，
     * 也避免这里的字段与 {@code audit_logs} 表结构绑死。</p>
     */
    public Map<String, Object> stats(int recent) {
        int n = Math.max(0, Math.min(recent, 50));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", file.toString());
        m.put("appendedInThisProcess", appended.get());
        boolean exists = Files.exists(file);
        m.put("exists", exists);
        if (!exists) {
            m.put("lines", 0L);
            m.put("sizeBytes", 0L);
            m.put("recent", List.of());
            return m;
        }
        try {
            List<String> all = Files.readAllLines(file, StandardCharsets.UTF_8);
            m.put("lines", (long) all.size());
            m.put("sizeBytes", Files.size(file));
            List<String> tail = n == 0 ? List.of() : all.subList(Math.max(0, all.size() - n), all.size());
            m.put("recent", new ArrayList<>(tail));
        } catch (IOException e) {
            m.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return m;
    }

    // ---------------- 扁平 map → 一行 JSON ----------------

    private static String jsonLine(Map<String, Object> row) {
        StringBuilder sb = new StringBuilder(256).append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(escape(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v == null) {
                sb.append("null");
            } else if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                sb.append('"').append(escape(String.valueOf(v))).append('"');
            }
        }
        return sb.append('}').toString();
    }

    /** JSON 字符串转义：引号、反斜杠与全部控制字符（含换行，一行一条是 JSONL 的硬要求） */
    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
