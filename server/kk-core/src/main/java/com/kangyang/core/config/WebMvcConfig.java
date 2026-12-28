package com.kangyang.core.config;

import com.kangyang.core.auth.JwtAuthInterceptor;
import com.kangyang.core.tenant.TenantInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * mode=jwt（默认）：必须带 Bearer token，租户与权限点都从 token 来。
 * mode=header：仅本地联调用，直接信 X-Tenant-Id，不做鉴权——不要在生产开。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final TenantInterceptor tenantInterceptor;
    private final JwtAuthInterceptor jwtAuthInterceptor;
    private final String mode;

    public WebMvcConfig(TenantInterceptor tenantInterceptor,
                        JwtAuthInterceptor jwtAuthInterceptor,
                        @Value("${kangyang.auth.mode:jwt}") String mode) {
        this.tenantInterceptor = tenantInterceptor;
        this.jwtAuthInterceptor = jwtAuthInterceptor;
        this.mode = mode;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if ("header".equalsIgnoreCase(mode)) {
            registry.addInterceptor(tenantInterceptor).addPathPatterns("/api/**");
        } else {
            registry.addInterceptor(jwtAuthInterceptor).addPathPatterns("/api/**");
        }
    }
}
