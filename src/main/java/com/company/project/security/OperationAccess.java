package com.company.project.security;

import com.company.project.domain.param.cleaning.CleaningOperationContext;
import org.springframework.security.core.Authentication;

/** 操作授权后仅向业务服务暴露经过校验的设备上下文。 */
public interface OperationAccess {
    Authorized resolve(String systemCode, String requestId, String permission, Authentication auth);
    interface Authorized {
        CleaningOperationContext context();
    }
}
