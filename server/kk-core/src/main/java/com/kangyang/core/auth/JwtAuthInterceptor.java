package com.kangyang.core.auth;

import com.kangyang.core.exception.BizException;
import com.kangyang.core.scope.EntitlementService;
import com.kangyang.core.tenant.TenantContext;
import com.kangyang.core.web.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Set;
import java.util.UUID;

/**
 * 鉴权拦截器：解析 Authorization: Bearer <token> → 写 TenantContext → 校验租户头一致性 → 校验 @RequiresPerm。
 * 除登录接口外，/api/** 一律必须带 token；不再接受"只填 X-Tenant-Id"的裸请求。
 *
 * <p>平台通道（{@code plt=1} 的 token）只能访问 {@code /api/v1/platform/**}；租户 token 也进不了平台接口。
 * 两条通道互斥，靠路径前缀判定——平台接口不做租户上下文，租户接口也不接受跨租户主体。</p>
 */
@Component
public class JwtAuthInterceptor implements HandlerInterceptor {

    public static final String H_AUTH = "Authorization";
    public static final String H_TENANT = "X-Tenant-Id";
    public static final String H_TRACE = "X-Trace-Id";
    private static final String PLATFORM_PREFIX = "/api/v1/platform/";
    // 匿名路径：两个登录端点 + T1 品牌预取（登录页换肤；按 tenantCode 读一行，实现见 T1.2，本卡只放行不拦 401）
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/v1/auth/login", "/api/v1/platform/auth/login", "/api/v1/brand/bootstrap");

    private final JwtService jwtService;
    private final EntitlementService entitlementService;
    private final TokenVersionService tokenVersionService;
    private final PermService permService;

    public JwtAuthInterceptor(JwtService jwtService, EntitlementService entitlementService,
                              TokenVersionService tokenVersionService, PermService permService) {
        this.jwtService = jwtService;
        this.entitlementService = entitlementService;
        this.tokenVersionService = tokenVersionService;
        this.permService = permService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (PUBLIC_PATHS.contains(request.getRequestURI())) {
            return true;
        }

        String auth = request.getHeader(H_AUTH);
        if (auth == null || !auth.startsWith("Bearer ")) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "缺少 Authorization: Bearer <token>");
        }
        JwtService.Parsed parsedToken = jwtService.parseFull(auth.substring(7).trim());
        TenantContext.Principal parsed = parsedToken.principal();

        String traceId = request.getHeader(H_TRACE);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }
        TenantContext.Principal principal = new TenantContext.Principal(
                parsed.tenantId(), parsed.userId(), parsed.operatorName(), traceId, parsed.perms(), parsed.platform());
        TenantContext.set(principal);

        // 平台通道与租户通道互斥：平台 token 只能打 /api/v1/platform/**，租户 token 打不进平台接口
        boolean platformPath = request.getRequestURI().startsWith(PLATFORM_PREFIX);
        if (principal.platform() != platformPath) {
            throw new BizException(ErrorCode.FORBIDDEN, principal.platform()
                    ? "平台账号不能访问租户接口"
                    : "租户账号不能访问平台接口");
        }

        // 版本戳校验（v3.4）：验签通过 ≠ 仍然有效。停租户 / 禁用账号 / 手动吊销都会让版本 +1，
        // 旧 token 的 tv/uv 立刻对不上 → 401。校验失败一律 401（不是 403），前端据此跳登录页。
        tokenVersionService.check(principal, parsedToken.tenantVersion(), parsedToken.userVersion());

        // 客户端可以带租户头，但必须与 token 一致；不一致说明在试探越权。平台通道不带租户头。
        String headerTenant = request.getHeader(H_TENANT);
        if (!principal.platform() && headerTenant != null && !headerTenant.isBlank()
                && !headerTenant.trim().equals(String.valueOf(principal.tenantId()))) {
            throw new BizException(ErrorCode.FORBIDDEN, "X-Tenant-Id 与 token 中的租户不一致");
        }

        // v5.2：权限点请求时现算，不再信 token 里那份签发时的快照。
        // 后果是「撤授权 / 加授权 / 改生效期」写库后**下一次请求**就按新权限判定，不用重登——
        // 之前要等重登，运营看到的「（重新登录后生效）」实际是「不知道什么时候生效」。
        // 平台通道没有租户权限点（平台端点也不挂 @RequiresPerm），沿用 claims 即可。
        if (!principal.platform()) {
            java.util.Set<String> livePerms = permService.permsOf(principal.tenantId(), principal.userId());
            principal = new TenantContext.Principal(principal.tenantId(), principal.userId(),
                    principal.operatorName(), principal.traceId(), livePerms, false);
            TenantContext.set(principal);
        }

        if (handler instanceof HandlerMethod hm) {
            RequiresPerm rp = hm.getMethodAnnotation(RequiresPerm.class);
            if (rp != null) {
                // 第一步：权限点（这个人能做什么）。value 单点；anyOf 任一命中；两者都没写属于配置错误，直接拒绝而不是放行
                String hit;
                if (!rp.value().isBlank()) {
                    if (!principal.hasPerm(rp.value())) {
                        throw new BizException(ErrorCode.FORBIDDEN, "缺少权限点：" + rp.value());
                    }
                    hit = rp.value();
                } else if (rp.anyOf().length > 0) {
                    hit = null;
                    for (String code : rp.anyOf()) {
                        if (principal.hasPerm(code)) {
                            hit = code;
                            break;
                        }
                    }
                    if (hit == null) {
                        throw new BizException(ErrorCode.FORBIDDEN, "缺少权限点：" + String.join(" 或 ", rp.anyOf()));
                    }
                } else {
                    throw new BizException(ErrorCode.INTERNAL, "@RequiresPerm 未指定权限点");
                }

                // 第二步：套餐权益（这个租户买了什么）。顺序固定：先判权限再判套餐，否则没买套餐的
                // 人连「缺少权限点」都看不到，报错信息指向错误的层。平台通道没有租户套餐，跳过。
                if (!principal.platform()) {
                    if (!entitlementService.allows(principal.tenantId(), hit)) {
                        throw new BizException(ErrorCode.ENTITLEMENT,
                                "套餐未包含该功能（" + hit + "），请联系平台升级套餐");
                    }
                }
            }
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        TenantContext.clear();
    }
}
