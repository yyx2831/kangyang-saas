package com.kangyang.core.idem;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;

/**
 * 幂等切面：先占位（idempotency_keys 上唯一键保证并发只有一个成功），再执行业务。
 * 占位成功 → 执行；唯一键冲突 → 判重复，抛 409。
 * 业务失败也保留占位，靠 expire_at 过期——宁可重复拒绝，也不重复落账。
 */
@Aspect
@Component
public class IdempotentAspect {

    private static final Logger log = LoggerFactory.getLogger(IdempotentAspect.class);

    private final JdbcTemplate jdbc;

    public IdempotentAspect(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Around("@annotation(idem)")
    public Object around(ProceedingJoinPoint pjp, Idempotent idem) throws Throwable {
        String key = idempotencyKey();
        if (key == null) {
            return pjp.proceed();
        }

        long tenantId = TenantContext.requireTenantId();
        String bizType = idem.bizType().isBlank()
                ? pjp.getSignature().toShortString()
                : idem.bizType();
        String requestHash = sha256(tenantId + "|" + bizType + "|" + key);

        try {
            jdbc.update("insert into idempotency_keys (tenant_id, biz_type, request_hash, expire_at) values (?,?,?,?)",
                    tenantId, bizType, requestHash, LocalDateTime.now().plusSeconds(idem.ttlSeconds()));
        } catch (DuplicateKeyException dup) {
            log.info("幂等命中 tenant={} bizType={} key={}", tenantId, bizType, key);
            throw new BizException(ErrorCode.IDEMPOTENT_REPLAY, "重复提交：key=" + key);
        }

        return pjp.proceed();
    }

    private String idempotencyKey() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            String k = req.getHeader("X-Idempotency-Key");
            return (k == null || k.isBlank()) ? null : k.trim();
        }
        return null;
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
