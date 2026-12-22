package com.company.project.domain;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 账号角色及迁移期间的旧编码。 */
public final class AccountRoles {
    public static final String NORMAL = "NORMAL";
    public static final String ADVANCED = "ADVANCED";
    public static final String SUPER = "SUPER";
    private static final Map<String, String> NAMES = Map.of(
            NORMAL, "正常用户", ADVANCED, "高级管理员", SUPER, "超级管理员");

    private AccountRoles() { }

    public static String canonical(String code) {
        if (code == null) return null;
        return switch (code) {
            case NORMAL, "VIEWER" -> NORMAL;
            case ADVANCED, "ADMIN", "OPERATOR" -> ADVANCED;
            case SUPER -> SUPER;
            default -> null;
        };
    }

    public static String requireCanonical(String code) {
        String role = canonical(code);
        if (role == null || !role.equals(code)) throw new IllegalArgumentException("无效的角色编码");
        return role;
    }

    public static String name(String code) { return code == null ? null : NAMES.getOrDefault(code, ""); }

    public static List<String> matchingCodes(String keyword) {
        String normalized = keyword.toLowerCase(Locale.ROOT);
        return NAMES.entrySet().stream()
                .filter(entry -> entry.getValue().toLowerCase(Locale.ROOT).contains(normalized))
                .map(Map.Entry::getKey).toList();
    }
}
