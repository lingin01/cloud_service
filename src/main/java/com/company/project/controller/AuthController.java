package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.dto.account.AccountRequests.LoginRequest;
import com.company.project.dto.account.AccountRequests.RefreshRequest;
import com.company.project.presentation.web.AccountWebPresentation;
import com.company.project.vo.account.AccountResponses.TokenResponse;
import com.company.project.vo.account.AccountResponses.UserInfoResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 登录认证、令牌刷新及当前账号信息接口。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AccountWebPresentation presentation;

    public AuthController(AccountWebPresentation presentation) { this.presentation = presentation; }

    /**
     * 验证账号和密码，返回访问令牌、刷新凭据及登录有效期。
     * <p>请求：POST /api/auth/login。</p>
     *
     * @param body 用户名和密码
     * @return 访问令牌、刷新凭据及以秒表示的访问令牌有效期
     */
    @PostMapping("/login")
    public Result<TokenResponse> login(@Valid @RequestBody LoginRequest body) {
        return presentation.login(body);
    }

    /**
     * 访问令牌到期前后，客户端都可以凭仍然有效的刷新令牌换取新的访问令牌。
     * <p>请求：POST /api/auth/refresh。</p>
     *
     * @param body 请求体中的 refreshToken
     * @return 新的访问令牌及其有效期，响应中的 refreshToken 为 null，客户端继续使用原刷新令牌
     */
    @PostMapping("/refresh")
    public Result<TokenResponse> refresh(@Valid @RequestBody RefreshRequest body) {
        return presentation.refresh(body);
    }

    /**
     * 查询当前登录账号的资料、角色、权限及可访问的系统。
     * <p>请求：GET /api/auth/user-info。</p>
     *
     * @param authentication 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 当前账号资料、角色、权限及可访问系统
     */
    @GetMapping("/user-info")
    public Result<UserInfoResponse> userInfo(Authentication authentication) {
        return presentation.userInfo(authentication);
    }

    /**
     * 返回退出登录回执，由客户端清除本地登录凭据。
     * <p>请求：POST /api/auth/logout。</p>
     *
     * @param authentication 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 退出登录操作回执
     */
    @PostMapping("/logout")
    public Result<Void> logout(Authentication authentication) {
        return presentation.logout(authentication);
    }
}
