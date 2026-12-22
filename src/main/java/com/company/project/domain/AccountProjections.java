package com.company.project.domain;

import java.time.LocalDateTime;

/** 按用途读取账号数据，认证摘要只供密码校验使用。 */
public final class AccountProjections {
    private AccountProjections() { }

    public record SessionAccount(Long id, String username, String role, Integer enabled) { }

    public record AuthenticationAccount(Long id, String username, String passwordHash,
                                        String role, Integer enabled) { }

    public record PasswordAccount(Long id, Integer enabled, String passwordHash) { }

    public record DirectoryAccount(Long id, String username, String displayName,
                                   LocalDateTime lastLoginAt, LocalDateTime createdAt) { }

    public record ManagedAccount(Long id, String username, String realName, String roleCode,
                                 Integer status, LocalDateTime lastLoginAt, LocalDateTime createTime) { }
}
