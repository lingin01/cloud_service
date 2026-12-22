package com.company.project.security;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.exception.PageApiException;
import org.springframework.security.core.Authentication;

/** 角色路由由服务端当前认证身份决定。 */
public final class CurrentAccountRole {
    private CurrentAccountRole() { }

    public static String require(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getName())) {
            throw new PageApiException(401, "UNAUTHENTICATED", "请先登录");
        }
        for (var authority : authentication.getAuthorities()) {
            String value = authority.getAuthority();
            if (value == null || !value.startsWith("ROLE_")) continue;
            String role = AccountRoles.canonical(value.substring(5));
            if (role != null) return role;
        }
        throw new PageApiException(403, "FORBIDDEN", "当前账号没有相应权限");
    }
}
