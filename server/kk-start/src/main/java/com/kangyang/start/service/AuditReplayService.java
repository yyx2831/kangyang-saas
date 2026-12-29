package com.kangyang.start.service;

import com.kangyang.core.audit.DroppedAuditStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审计落盘的人工回灌（v5.77）：把 {@code logs/audit-dropped.jsonl} 里那些「写库失败时落下来」的记录补写进
 * {@code audit_logs}。
 *
 * <p>为什么是「人工触发」而不是定时回灌：v5.71 定过边界——回灌会把「库里原本没有这条」这件事抹掉，
 * 而落盘行没有唯一键，自动重放会重复。所以回灌只由人点，且带幂等判据。</p>
 *
 * <p>幂等判据：{@code (trace_id, action)} 在 {@code audit_logs} 里已经存在 → 视为已入库，跳过并归档
 * （同一请求同一动作只会有一次审计，trace 由入口生成、跟着整条请求走）。没有 trace 的行无法判重，
 * 一律不回灌、留在文件里等人工看。</p>
 *
 * <p>归档：成功入库（或判为已存在）的行从主文件移出，追加进 {@code <主文件>.replayed.jsonl}；
 * 主文件只留「没处理掉的」。这样 `/actuator/audit-dropped` 的 {@code lines} 会随处理降到 0，
 * 告警才会归零——否则文件里的历史行会让它永远 503。</p>
 *
 * <p>解析手写：本项目不带 Jackson（Boot 4 的 JSON 栈与旧包名不兼容，v5.7 起就是手写），
 * 而落盘行是本项目自己写的扁平 JSON，取十几个已知键用字符串索引足够，且不引框架。</p>
 */
@Service
public class AuditReplayService {

    private static final Logger log = LoggerFactory.getLogger(AuditReplayService.class);

    private final DroppedAuditStore store;
    private final JdbcTemplate jdbc;
    private final int retainYears;

    public AuditReplayService(DroppedAuditStore store, JdbcTemplate jdbc,
                              @Value("${kangyang.audit.retain-years:6}") int retainYears) {
        this.store = store;
        this.jdbc = jdbc;
        this.retainYears = retainYears;
    }

    /**
     * @param dryRun 只算不写：不插入、不动文件，用来看「这次回灌会补几条、跳过几条」
     */
    public Map<String, Object> replay(boolean dryRun) {
        Path main = store.path();
        Path archive = Paths.get(main.toString() + ".replayed.jsonl");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("file", fileNameOf(main));
        out.put("replayedFile", fileNameOf(archive));

        // 与 DroppedAuditStore.append 的 synchronized(this) 互斥：回灌期间不许有新行插进来，
        // 否则「读到的行」和「重写回的行」不是同一份
        synchronized (store) {
            List<String> lines = readLines(main);
            out.put("scanned", lines.size());
            int inserted = 0;
            int skippedExisting = 0;
            int skippedNoTrace = 0;
            int failed = 0;
            List<String> kept = new ArrayList<>();
            List<String> done = new ArrayList<>();
            List<String> errors = new ArrayList<>();

            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                String traceId = field(line, "traceId");
                String action = field(line, "action");
                if (traceId.isEmpty() || action.isEmpty()) {
                    skippedNoTrace++;
                    kept.add(line);
                    continue;
                }
                boolean exists;
                try {
                    exists = existsInDb(traceId, action);
                } catch (Exception e) {
                    failed++;
                    errors.add(action + " :: 查重失败 " + brief(e.getMessage()));
                    kept.add(line);
                    continue;
                }
                if (exists) {
                    skippedExisting++;
                    done.add(line);
                    continue;
                }
                if (dryRun) {
                    inserted++;
                    kept.add(line);
                    continue;
                }
                try {
                    insert(line, traceId, action);
                    inserted++;
                    done.add(line);
                } catch (Exception e) {
                    failed++;
                    errors.add(action + " :: " + e.getClass().getSimpleName() + " :: " + brief(e.getMessage()));
                    kept.add(line);
                }
            }

            if (!dryRun) {
                // 归档按 (trace|action) 去重：人工重复触发、或把归档行贴回主文件再回灌时，
                // 归档不会越滚越大
                appendArchive(archive, done, archivedKeys(archive));
                rewriteMain(main, kept);
            }

            out.put("inserted", inserted);
            out.put("skippedExisting", skippedExisting);
            out.put("skippedNoTrace", skippedNoTrace);
            out.put("failed", failed);
            out.put("remainingLines", kept.size());
            out.put("errors", errors);
            if (!errors.isEmpty()) {
                log.warn("审计回灌有失败行 remain={} failed={} 首条={}", kept.size(), failed, errors.get(0));
            }
            return out;
        }
    }

    private static String fileNameOf(Path p) {
        Path name = p.getFileName();
        return name == null ? "(unknown)" : name.toString();
    }

    private static List<String> readLines(Path main) {
        try {
            if (!Files.exists(main)) {
                return List.of();
            }
            return Files.readAllLines(main, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("审计回灌读文件失败 path={}", main, e);
            return List.of();
        }
    }

    private boolean existsInDb(String traceId, String action) {
        Integer n = jdbc.queryForObject(
                "select count(*) from audit_logs where trace_id = ? and action = ?", Integer.class, traceId, action);
        return n != null && n > 0;
    }

    /** 字段与 {@code AuditAspect} 写库那套同名，回灌不用再猜语义 */
    private void insert(String line, String traceId, String action) {
        LocalDateTime createdAt = createdAtOf(field(line, "at"));
        jdbc.update("""
                insert into audit_logs
                  (tenant_id, operator_id, operator_name, action, module_code, resource_type, resource_id,
                   result, ip, user_agent, trace_id, retain_until, created_at)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                num(field(line, "tenantId")),
                num(field(line, "operatorId")),
                nullable(field(line, "operatorName")),
                action,
                nullable(field(line, "moduleCode")),
                nullable(field(line, "resourceType")),
                nullable(field(line, "resourceId")),
                nullable(field(line, "result")),
                nullable(field(line, "ip")),
                nullable(field(line, "userAgent")),
                traceId,
                createdAt.toLocalDate().plusYears(retainYears),
                createdAt);
    }

    /** 落盘行的 {@code at} 是 UTC 的 ISO Instant；表列是本地 datetime(3)，要换成本地时区再写 */
    private static LocalDateTime createdAtOf(String at) {
        if (!at.isEmpty()) {
            try {
                return LocalDateTime.ofInstant(Instant.parse(at), ZoneId.systemDefault());
            } catch (Exception ignored) {
                // 解析不了就退回「现在」，至少不让这一行写不进去
            }
        }
        return LocalDateTime.now();
    }

    /**
     * 从一行扁平 JSON 里取指定键的值。只处理本项目自己写的形状（`"k":"v"` / `"k":123` / `null`）：
     * 字符串按第一个未转义的双引号收尾，转义字符原样保留下一个字符（落盘里只有 `\n`、`\"` 这类）。
     */
    private static String field(String line, String key) {
        String needle = "\"" + key + "\":";
        int i = line.indexOf(needle);
        if (i < 0) {
            return "";
        }
        int p = i + needle.length();
        while (p < line.length() && line.charAt(p) == ' ') {
            p++;
        }
        if (p >= line.length()) {
            return "";
        }
        char c = line.charAt(p);
        if (c == '"') {
            StringBuilder sb = new StringBuilder();
            for (int k = p + 1; k < line.length(); k++) {
                char ch = line.charAt(k);
                if (ch == '\\' && k + 1 < line.length()) {
                    sb.append(line.charAt(k + 1));
                    k++;
                    continue;
                }
                if (ch == '"') {
                    break;
                }
                sb.append(ch);
            }
            return sb.toString();
        }
        int e = p;
        while (e < line.length() && line.charAt(e) != ',' && line.charAt(e) != '}') {
            e++;
        }
        String raw = line.substring(p, e).trim();
        return raw.equals("null") ? "" : raw;
    }

    private static void appendArchive(Path archive, List<String> done, Set<String> already) {
        if (done.isEmpty()) {
            return;
        }
        try {
            if (archive.getParent() != null) {
                Files.createDirectories(archive.getParent());
            }
            StringBuilder sb = new StringBuilder();
            for (String l : done) {
                String key = keyOf(l);
                if (!key.isEmpty() && already.contains(key)) {
                    continue;
                }
                sb.append(l).append('\n');
                if (!key.isEmpty()) {
                    already.add(key);
                }
            }
            Files.writeString(archive, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("归档已回灌审计失败 path={}", archive, e);
        }
    }

    private static Set<String> archivedKeys(Path archive) {
        Set<String> keys = new LinkedHashSet<>();
        if (!Files.exists(archive)) {
            return keys;
        }
        for (String l : readLines(archive)) {
            String k = keyOf(l);
            if (!k.isEmpty()) {
                keys.add(k);
            }
        }
        return keys;
    }

    private static String keyOf(String line) {
        String traceId = field(line, "traceId");
        String action = field(line, "action");
        return traceId.isEmpty() || action.isEmpty() ? "" : traceId + "|" + action;
    }

    /** 先写临时文件再替换：中途崩掉也不会留下半个 JSONL */
    private static void rewriteMain(Path main, List<String> kept) {
        try {
            Path tmp = Paths.get(main.toString() + ".tmp");
            StringBuilder sb = new StringBuilder();
            for (String l : kept) {
                sb.append(l).append('\n');
            }
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(tmp, main, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("重写落盘主文件失败 path={}", main, e);
        }
    }

    private static String nullable(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static long num(String s) {
        if (s == null || s.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 120 ? s : s.substring(0, 120);
    }
}
