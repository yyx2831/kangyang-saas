package com.kangyang.core.tenant;

import com.kangyang.core.exception.TenantRequiredException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.UUID;

/**
 * 租户拦截器：从请求头取租户与操作人，写进 TenantContext；请求结束必清。
 * 带 @TenantIgnore 的接口（平台通道）跳过，且不要求租户标识。
 */
@Component
public class TenantInterceptor implements HandlerInterceptor {

    public static final String H_TENANT = "X-Tenant-Id";
    public static final String H_USER = "X-User-Id";
    public static final String H_OPERATOR = "X-Operator";
    public static final String H_TRACE = "X-Trace-Id";

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod hm) {
            boolean skip = hm.hasMethodAnnotation(TenantIgnore.class)
                    || AnnotatedElementUtils.hasAnnotation(hm.getBeanType(), TenantIgnore.class);
            if (skip) {
                return true;
            }
        }

        String rawTenant = request.getHeader(H_TENANT);
        if (rawTenant == null || rawTenant.isBlank()) {
            throw new TenantRequiredException("缺少请求头 " + H_TENANT);
        }
        long tenantId;
        try {
            tenantId = Long.parseLong(rawTenant.trim());
        } catch (NumberFormatException e) {
            throw new TenantRequiredException(H_TENANT + " 不是合法数字：" + rawTenant);
        }
        if (tenantId <= 0) {
            throw new TenantRequiredException(H_TENANT + " 必须为正数：" + rawTenant);
        }

        long userId = 0L;
        String rawUser = request.getHeader(H_USER);
        if (rawUser != null && !rawUser.isBlank()) {
            try {
                userId = Long.parseLong(rawUser.trim());
            } catch (NumberFormatException e) {
                throw new TenantRequiredException(H_USER + " 不是合法数字：" + rawUser);
            }
        }

        String operator = request.getHeader(H_OPERATOR);
        String traceId = request.getHeader(H_TRACE);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        TenantContext.set(new TenantContext.Principal(tenantId, userId, operator, traceId, java.util.Set.of()));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        TenantContext.clear();
    }
}
