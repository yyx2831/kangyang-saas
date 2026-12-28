package com.kangyang.core.web;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 取客户端来源地址（v5.5 登录限流的来源维度用它做键）。
 *
 * <p>顺序：{@code X-Forwarded-For} 第一段 → {@code X-Real-IP} → {@code getRemoteAddr()}。
 * 这两个头都能被客户端自己伪造，所以它只适合「内网 / 有可信网关改写」的场景；本案是 PoC，
 * 直连 38080，{@code getRemoteAddr()} 就是真实来源。真上反向代理时要确认代理**覆盖**而不是追加这两个头，
 * 否则攻击者塞一个假 IP 就能绕开来源限流（账号维度仍然拦得住）。</p>
 */
public final class ClientIp {

    private ClientIp() {
    }

    public static String of(HttpServletRequest req) {
        if (req == null) {
            return "-";
        }
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            // 只看最左边一段：它是原始客户端，右边是代理链
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String real = req.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) {
            return real.trim();
        }
        String remote = req.getRemoteAddr();
        return remote == null || remote.isBlank() ? "-" : remote;
    }
}
