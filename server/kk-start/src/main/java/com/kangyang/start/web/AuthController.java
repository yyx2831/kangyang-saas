package com.kangyang.start.web;

import com.kangyang.core.auth.AuthService;
import com.kangyang.core.exception.BizException;
import com.kangyang.core.web.ApiResult;
import com.kangyang.core.web.ErrorCode;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录与续期。请求体带租户编码（不是请求头），因为登录时还没有 token，不能靠 X-Tenant-Id 决定租户。
 *
 * <p>v3.4：{@code /refresh} 用当前 Bearer token 换一张新的（同租户同账号、权限点重新查），
 * 不新建 refresh token 表——旧 token 仍受版本戳约束，吊销后 refresh 直接 401。</p>
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ApiResult<AuthService.LoginResult> login(@RequestBody LoginRequest req,
                                                    jakarta.servlet.http.HttpServletRequest request) {
        return ApiResult.ok(authService.login(req.tenantCode(), req.username(), req.password(),
                com.kangyang.core.web.ClientIp.of(request)));
    }

    @PostMapping("/refresh")
    public ApiResult<AuthService.LoginResult> refresh(@RequestHeader("Authorization") String authorization) {
        return ApiResult.ok(authService.refresh(bearer(authorization)));
    }

    static String bearer(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "缺少 Authorization: Bearer <token>");
        }
        return authorization.substring(7).trim();
    }

    public record LoginRequest(String tenantCode, String username, String password) {
    }
}
