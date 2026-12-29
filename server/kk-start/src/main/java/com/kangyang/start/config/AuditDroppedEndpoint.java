package com.kangyang.start.config;

import com.kangyang.core.audit.DroppedAuditStore;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计落盘告警通道（v5.75）：{@code GET /actuator/audit-dropped}，只读、免登录，给外部监控轮询。
 *
 * <p>为什么不用 {@code /actuator/health} 的 health group（原方案 A）：Boot 4 的默认组是「所有
 * contributor 的并集」，{@code management.endpoint.health.group.default.exclude} 实测不生效
 * （38090 临时实例验证：配了 exclude，{@code /actuator/health} 仍 503 DOWN）。也就是说任何会让
 * 自己 DOWN 的指标都会连带把 {@code /actuator/health} 拖成 503——而这条落盘记录只说明「有审计
 * 没写进库」，不代表服务不可用，拖垮就绪探针的代价太大。所以改成独立端点。</p>
 *
 * <p>判据：HTTP 200 + {@code alert=false} = 干净；HTTP 503 + {@code alert=true} = 文件里还有
 * 没回灌的审计，需要人处理。503 让最朴素的探针（只看状态码）也能告警。</p>
 *
 * <p>只读：只调 {@link DroppedAuditStore#stats(int)}，不写、不轮转、不清空、不回灌。</p>
 */
@Component
@Endpoint(id = "audit-dropped")
public class AuditDroppedEndpoint {

    private final DroppedAuditStore store;

    public AuditDroppedEndpoint(DroppedAuditStore store) {
        this.store = store;
    }

    @ReadOperation
    public WebEndpointResponse<Map<String, Object>> status() {
        // recent=1：顺手把最后一行取回来，好给出「最早/最近一条落在什么时候」
        Map<String, Object> stats = store.stats(1);
        long lines = num(stats.get("lines"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("alert", lines > 0);
        body.put("lines", lines);
        body.put("sizeBytes", num(stats.get("sizeBytes")));
        body.put("appendedInThisProcess", num(stats.get("appendedInThisProcess")));
        // 只回文件名，不回绝对路径：这个端点免登录，路径会带出本机目录结构（v5.76）
        body.put("fileName", fileNameOf(String.valueOf(stats.get("file"))));
        body.put("lastAt", lastAt(stats.get("recent")));
        body.put("expect", "lines == 0");
        if (stats.containsKey("error")) {
            body.put("error", String.valueOf(stats.get("error")));
        }
        int status = lines > 0 ? WebEndpointResponse.STATUS_SERVICE_UNAVAILABLE : WebEndpointResponse.STATUS_OK;
        return new WebEndpointResponse<>(body, status);
    }

    private static String fileNameOf(String path) {
        try {
            Path name = Paths.get(path).getFileName();
            return name == null ? "(unknown)" : name.toString();
        } catch (RuntimeException e) {
            return "(unknown)";
        }
    }

    /** 从最近一行 JSONL 里取 {@code "at":"..."}；取不到给空串（不猜时间）。 */
    private static String lastAt(Object recent) {
        if (!(recent instanceof List<?> list) || list.isEmpty()) {
            return "";
        }
        String line = String.valueOf(list.get(list.size() - 1));
        int from = line.indexOf("\"at\":\"");
        if (from < 0) {
            return "";
        }
        int start = from + 6;
        int end = line.indexOf('"', start);
        return end > start ? line.substring(start, end) : "";
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
