package com.company.project.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.company.project.domain.AccountRoles;
import com.company.project.service.UserService;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/** 把已校验的 Bearer 访问令牌转换为当前请求的认证身份。 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;
    private final UserService users;

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.users = null;
    }
    @org.springframework.beans.factory.annotation.Autowired
    public JwtAuthenticationFilter(JwtTokenProvider tokens, UserService users) {
        this.jwtTokenProvider = tokens;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 刷新令牌只用于换取新访问令牌，因此此处要求访问令牌。
        String token = extractToken(request);
        if (StringUtils.hasText(token) && jwtTokenProvider.validateToken(token)
                && !jwtTokenProvider.isRefreshToken(token) && !jwtTokenProvider.isParameterAccessToken(token)) {
            String username = jwtTokenProvider.getUsername(token);
            String role = jwtTokenProvider.getRole(token);
            if (users != null) {
                var current = users.findSessionAccountByUsername(username);
                if (current == null || !Integer.valueOf(1).equals(current.enabled())) {
                    filterChain.doFilter(request, response);
                    return;
                }
                role = current.role();
            }
            role = AccountRoles.canonical(role);
            if (role == null) {
                filterChain.doFilter(request, response);
                return;
            }
            List<SimpleGrantedAuthority> authorities = List.of(
                    new SimpleGrantedAuthority("ROLE_" + role));
            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(username, null, authorities);
            // 保存访问令牌到期时间，供持续推送连接在到期后关闭。
            authentication.setDetails(jwtTokenProvider.getExpiresAt(token));
            SecurityContextHolder.getContext().setAuthentication(authentication);
        }
        filterChain.doFilter(request, response);
    }

    private String extractToken(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}
