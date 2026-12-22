package com.company.project.config;

import com.company.project.security.JwtAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.core.annotation.Order;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;

@Configuration //这是一个配置类
@EnableWebSecurity // 启用安全登录功能（登录、权限、拦截）
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    }

    @Bean
    // 业务接口使用无状态认证，登录和刷新开放，管理路径需要管理角色。
    @Order(1)
    public SecurityFilterChain cleaningSecurityFilterChain(HttpSecurity http) throws Exception {
        // 路径匹配不依赖 MVC 容器，兼容现有非 Web 启动上下文测试。
        return http.securityMatcher(new OrRequestMatcher(
                        new AntPathRequestMatcher("/api/cleaning/**"),
                        new AntPathRequestMatcher("/api/command-center/**"),
                        new AntPathRequestMatcher("/api/auth/**"),
                        new AntPathRequestMatcher("/api/admin/**"),
                        new AntPathRequestMatcher("/api/users"),
                        new AntPathRequestMatcher("/api/normal/**"),
                        new AntPathRequestMatcher("/api/advanced/**"),
                        new AntPathRequestMatcher("/api/super/**")))
                .csrf(csrf -> csrf.disable())
                .cors(cors -> {})
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // SSE异步收尾沿用已通过鉴权的请求；首次请求仍必须登录。
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(new AntPathRequestMatcher("/api/auth/login", "POST"),
                                new AntPathRequestMatcher("/api/auth/refresh", "POST")).permitAll()
                        .requestMatchers(new AntPathRequestMatcher("/api/*/parameter-settings/force-limits"),
                                new AntPathRequestMatcher("/api/*/parameter-settings/travel-draft"),
                                new AntPathRequestMatcher("/api/*/collection-policy/sources"),
                                new AntPathRequestMatcher("/api/*/systems/*/sources/*/collection-policy"),
                                new AntPathRequestMatcher("/api/admin/user/**"),
                                new AntPathRequestMatcher("/api/command-center/field-lab/**"),
                                new AntPathRequestMatcher("/api/command-center/data-management/behavior-logs/**"),
                                new AntPathRequestMatcher("/api/cleaning/devices/*/statistics")).hasRole("SUPER")
                        .requestMatchers(
                                new AntPathRequestMatcher("/api/advanced/parameter-settings/password", "PUT"),
                                new AntPathRequestMatcher("/api/normal/parameter-settings/password", "PUT"),
                                new AntPathRequestMatcher("/api/advanced/winch/tension-thresholds", "PUT"),
                                new AntPathRequestMatcher("/api/normal/winch/tension-thresholds", "PUT"),
                                new AntPathRequestMatcher("/api/advanced/systems/**", "PUT")).denyAll()
                        .requestMatchers(new AntPathRequestMatcher("/api/cleaning/devices/*/emergency-stop", "POST"),
                                new AntPathRequestMatcher("/api/cleaning/devices/*/settings", "PUT"),
                                new AntPathRequestMatcher("/api/command-center/emergency-stop", "POST"),
                                new AntPathRequestMatcher("/api/command-center/parameter-settings", "PUT"))
                        .hasAnyRole("NORMAL", "ADVANCED", "SUPER")
                        .requestMatchers(new AntPathRequestMatcher("/api/normal/**")).hasRole("NORMAL")
                        .requestMatchers(new AntPathRequestMatcher("/api/advanced/**")).hasRole("ADVANCED")
                        .requestMatchers(new AntPathRequestMatcher("/api/super/**")).hasRole("SUPER")
                        .requestMatchers(new AntPathRequestMatcher("/api/admin/systems/**", "PUT")).hasRole("SUPER")
                        .requestMatchers(new AntPathRequestMatcher("/api/admin/**")).hasAnyRole("ADVANCED", "SUPER")
                        .anyRequest().authenticated())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, error) -> {
                            response.setStatus(401);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"code\":401,\"message\":\"请先登录\",\"data\":{\"errorCode\":\"UNAUTHENTICATED\"}}");
                        })
                        .accessDeniedHandler((request, response, error) -> {
                            response.setStatus(403);
                            response.setContentType("application/json;charset=UTF-8");
                            response.getWriter().write("{\"code\":403,\"message\":\"当前账号没有相应权限\",\"data\":{\"errorCode\":\"FORBIDDEN\"}}");
                        }))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean
    // 其余路径交给后备安全链，允许访问。
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> {})
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());

        return http.build();
    }

    @Bean
    public static PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
