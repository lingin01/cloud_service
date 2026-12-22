package com.company.project.presentation.web;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.domain.AccountProjections.SessionAccount;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.account.AccountRequests.*;
import com.company.project.security.JwtTokenProvider;
import com.company.project.security.RolePermissionService;
import com.company.project.service.CleaningLobbyService;
import com.company.project.service.UserService;
import com.company.project.vo.account.AccountResponses.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/** 账号 HTTP 适配，不将用户管理混入清洗命令业务。 */
@Component
public class AccountWebPresentation {
    private final UserService users;
    private final JwtTokenProvider tokens;
    private final RolePermissionService roles;
    private final CleaningLobbyService lobby;

    /** 注入账号查询、令牌、权限及清洗系统查询所需的组件。 */
    public AccountWebPresentation(UserService users, JwtTokenProvider tokens,
                                  RolePermissionService roles, CleaningLobbyService lobby) {
        this.users = users;
        this.tokens = tokens;
        this.roles = roles;
        this.lobby = lobby;
    }

    /** 调用账号服务验证密码并取得访问令牌，再签发刷新令牌。 */
    public Result<TokenResponse> login(LoginRequest request) {
        String token = users.login(request.username(), request.password());
        return Result.success(tokenResponse(token, tokens.generateRefreshToken(request.username())));
    }

    /** 校验刷新令牌和账号状态，再使用账号当前的角色签发访问令牌。 */
    public Result<TokenResponse> refresh(RefreshRequest request) {
        if (!tokens.validateToken(request.refreshToken()) || !tokens.isRefreshToken(request.refreshToken())) {
            throw new PageApiException(401, "INVALID_REFRESH_TOKEN", "刷新凭据无效");
        }
        SessionAccount user = enabledUser(tokens.getUsername(request.refreshToken()));
        String role = AccountRoles.canonical(user.role());
        if (role == null) throw new PageApiException(403, "INVALID_ACCOUNT_ROLE", "账号角色不可用");
        String accessToken = tokens.generateToken(user.username(), role);
        // 当前没有刷新凭据轮换存储，null 表示继续保留原有效刷新凭据。
        return Result.success(tokenResponse(accessToken, null));
    }

    /** 组装当前账号资料、角色、权限和可访问系统，只有一个系统时将它作为默认系统。 */
    public Result<UserInfoResponse> userInfo(Authentication authentication) {
        SessionAccount user = currentUser(authentication);
        Set<String> permissions = permissions(user);
        var context = new CleaningOperationContext(null, null, user.username(), permissions);
        var systems = lobby.pageSystems(context).stream()
                .map(system -> new AuthorizedSystem(system.systemCode(), system.systemName())).toList();
        String currentSystem = systems.size() == 1 ? systems.get(0).systemCode() : null;
        return Result.success(new UserInfoResponse(String.valueOf(user.id()), user.username(),
                roleCodes(user), permissions, systems, currentSystem));
    }

    /** 清除本次请求的认证上下文，并提示客户端清除本地令牌。 */
    public Result<Void> logout(Authentication authentication) {
        currentUser(authentication);
        SecurityContextHolder.clearContext();
        return new Result<>(200, "请清除本地令牌以退出；已签发令牌在到期前仍有效", null);
    }

    /** 组装令牌响应，将配置中的访问令牌时长从毫秒换算为秒。 */
    private TokenResponse tokenResponse(String token, String refreshToken) {
        long seconds = tokens.getExpiration() / 1000;
        if (seconds <= 0) throw new PageApiException(503, "AUTH_CONFIGURATION_NOT_READY", "登录有效期配置未就绪");
        return new TokenResponse(token, refreshToken, seconds, "SECONDS");
    }

    /** 从认证上下文取得用户名，并加载当前启用的账号。 */
    private SessionAccount currentUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getName())) {
            throw new PageApiException(401, "UNAUTHENTICATED", "请先登录");
        }
        return enabledUser(authentication.getName());
    }

    /** 按用户名查找账号，并拦截不存在或已停用的账号。 */
    private SessionAccount enabledUser(String username) {
        SessionAccount user = users.findSessionAccountByUsername(username);
        if (user == null) throw new PageApiException(401, "ACCOUNT_NOT_FOUND", "账号不存在，请重新登录");
        if (!Integer.valueOf(1).equals(user.enabled())) {
            throw new PageApiException(403, "ACCOUNT_DISABLED", "账号不可用，请联系管理员");
        }
        if (AccountRoles.canonical(user.role()) == null) {
            throw new PageApiException(403, "INVALID_ACCOUNT_ROLE", "账号角色不可用");
        }
        return user;
    }

    /** 获取账号对应的业务操作权限。 */
    private Set<String> permissions(SessionAccount user) {
        return roles.getPermissions(user.role());
    }

    /** 将账号的单个角色编码转成页面响应所需的列表。 */
    private List<String> roleCodes(SessionAccount user) {
        String role = AccountRoles.canonical(user.role());
        return role == null ? List.of() : List.of(role);
    }

}
