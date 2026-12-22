package com.company.project.security;

import com.company.project.domain.AccountRoles;
import org.springframework.stereotype.Service;

import java.util.Set;

/** 提供业务操作权限集合，供账号接口和清洗设备接口使用。 */
@Service
public class RolePermissionService {
    public static final String WRITE_RUN_PARAMETERS = "parameter:run:write";
    public static final String REQUEST_EMERGENCY_STOP = "emergency-stop:request";
    public static final String MANAGE_PARAMETER_CONFIG = "parameter:configuration:manage";

    private static final Set<String> NORMAL = Set.of("device:read", "alarm:read", "user:read",
            WRITE_RUN_PARAMETERS, REQUEST_EMERGENCY_STOP);
    private static final Set<String> ADVANCED = Set.of("device:read", "alarm:read", "user:read", "admin:read",
            "parameter:write", WRITE_RUN_PARAMETERS, REQUEST_EMERGENCY_STOP);
    private static final Set<String> SUPER = Set.of("device:read", "device:write", "device:delete",
            "alarm:read", "alarm:write", "alarm:delete", "user:read", "user:write", "user:delete",
            "admin:read", "diagnostics:read", "field-log:read", "parameter:write", WRITE_RUN_PARAMETERS,
            REQUEST_EMERGENCY_STOP, MANAGE_PARAMETER_CONFIG);

    public Set<String> getPermissions(String roleCode) {
        String role = AccountRoles.canonical(roleCode);
        if (role == null) return Set.of();
        return switch (role) {
            case AccountRoles.NORMAL -> NORMAL;
            case AccountRoles.ADVANCED -> ADVANCED;
            case AccountRoles.SUPER -> SUPER;
            default -> Set.of();
        };
    }

    /** 判断给定权限是否在该角色对应的业务权限集合中。 */
    public boolean hasPermission(String roleCode, String permission) {
        Set<String> permissions = getPermissions(roleCode);
        return permissions.contains(permission);
    }
}
