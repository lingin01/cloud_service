package com.company.project.vo.cleaning;
import java.time.Instant;
/** 旧设备接口的命令回执，包含查询标识、处理状态和相关时间。 */
public record CleaningCommandVo(String requestId, String commandId, String deviceId,
        String type, String state, String code, String message,
        Instant createdAt, Instant expiresAt, Instant updatedAt) { }
