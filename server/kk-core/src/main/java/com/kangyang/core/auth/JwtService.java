package com.kangyang.core.auth;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.kangyang.core.web.ErrorCode;

/**
 * JWT 签发与解析：HS256，密钥来自配置（生产走环境变量，不入库）。
 * token 里带 tenantId / userId / 操作人名 / 权限点集合；不含任何敏感信息。
 */
@Component
public class JwtService {

    private final SecretKey key;
    private final long ttlSeconds;

    public JwtService(@Value("${kangyang.auth.jwt-secret}") String secret,
                      @Value("${kangyang.auth.ttl-seconds:7200}") long ttlSeconds) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("kangyang.auth.jwt-secret 必须至少 32 字节");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 签发 token。{@code platform=true} 时写 {@code plt=1} 且 {@code tid=0}：
     * 平台通道只用于 {@code /api/v1/platform/**}，拦截器会拒绝它访问任何租户接口。
     *
     * <p>v3.4：租户 token 额外带 {@code tv}/{@code uv}（租户版本、账号版本），拦截器逐请求比对，
     * 版本对不上即视为「已被吊销」；平台 token 不带版本戳，改由「账号启用 + 主体 ACTIVE」判定。</p>
     */
    public String issue(Long tenantId, Long userId, String operatorName, Set<String> perms, boolean platform,
                        long tenantVersion, long userVersion) {
        Instant now = Instant.now();
        var builder = Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("tid", platform ? 0L : tenantId)
                .claim("nm", operatorName)
                .claim("perms", perms == null ? List.of() : List.copyOf(perms))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)));
        if (platform) {
            builder.claim("plt", 1);
        } else {
            builder.claim("tv", tenantVersion).claim("uv", userVersion);
        }
        return builder.signWith(key).compact();
    }

    /** 解析结果：主体 + token 里带的版本戳（平台 token 两个版本都读 0，不参与比对）。 */
    public record Parsed(TenantContext.Principal principal, long tenantVersion, long userVersion) {
    }

    public TenantContext.Principal parse(String token) {
        return parseFull(token).principal();
    }

    public Parsed parseFull(String token) {
        try {
            Claims c = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            Object tidRaw = c.get("tid");
            if (!(tidRaw instanceof Number tid)) {
                throw new BizException(ErrorCode.UNAUTHORIZED, "token 缺少租户标识");
            }
            Long userId = Long.valueOf(c.getSubject());
            String name = c.get("nm", String.class);
            Set<String> perms = new HashSet<>();
            Object p = c.get("perms");
            if (p instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null) {
                        perms.add(String.valueOf(o));
                    }
                }
            }
            TenantContext.Principal principal = new TenantContext.Principal(tid.longValue(), userId, name, null, perms,
                    c.get("plt") != null);
            return new Parsed(principal, longClaim(c, "tv"), longClaim(c, "uv"));
        } catch (JwtException | IllegalArgumentException e) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "token 无效或已过期");
        }
    }

    private static long longClaim(Claims c, String name) {
        Object v = c.get(name);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }
}
