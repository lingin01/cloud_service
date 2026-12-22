package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.FieldLog;
import com.company.project.domain.bo.RuntimeProcessingConfiguration.Retention;
import com.company.project.domain.exception.PageApiException;
import com.company.project.security.ParameterPageAccess;
import com.company.project.service.cleaning.RuntimeProcessingSettingsService;
import com.company.project.service.cleaning.RuntimeProcessingSettingsService.View;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/super/systems/{systemCode}/processing-settings")
public class RuntimeProcessingSettingsController {
    private final RuntimeProcessingSettingsService service;

    public RuntimeProcessingSettingsController(RuntimeProcessingSettingsService service) {
        this.service = service;
    }

    @GetMapping
    public Result<View> get(@PathVariable String systemCode, Authentication auth) {
        return Result.success(service.current(systemCode, auth));
    }

    @PutMapping
    public Result<View> put(@PathVariable String systemCode, @Valid @RequestBody Update request,
                            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String unlock,
                            Authentication auth) {
        return Result.success(service.save(systemCode,auth,unlock,request.requestId(),request.version(),
                request.runRetention().settings(),request.fieldLog().settings()));
    }

    public record Update(@NotBlank @Pattern(regexp = "[A-Za-z0-9._-]{1,128}") String requestId,
                         @NotNull JsonNode expectedVersion, @NotNull @Valid RetentionUpdate runRetention,
                         @NotNull @Valid FieldLogUpdate fieldLog) {
        long version() {
            if (!expectedVersion.isIntegralNumber() || !expectedVersion.canConvertToLong() || expectedVersion.longValue() < 0)
                throw invalid("配置版本必须为非负整数");
            return expectedVersion.longValue();
        }
    }

    public record RetentionUpdate(@NotNull JsonNode offlineRunRetentionMinutes,
                                  @NotNull JsonNode recoveredDirectionWaitMinutes) {
        Retention settings() {
            return new Retention(positive(offlineRunRetentionMinutes,"断连轮次保留时限必须为正整数分钟"),
                    positive(recoveredDirectionWaitMinutes,"恢复后方向等待时限必须为正整数分钟"));
        }
    }

    public record FieldLogUpdate(@NotNull JsonNode enabled, @NotNull JsonNode snapshotIntervalSeconds) {
        FieldLog settings() {
            if (!enabled.isBoolean()) throw invalid("日志开关必须为布尔值");
            return new FieldLog(enabled.booleanValue(),positive(snapshotIntervalSeconds,"日志留样间隔必须为正整数秒"));
        }
    }

    private static int positive(JsonNode value, String message) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0) throw invalid(message);
        return value.intValue();
    }

    private static PageApiException invalid(String message) {
        return new PageApiException(400,"INVALID_PROCESSING_SETTINGS",message);
    }
}
