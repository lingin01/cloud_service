package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.AccountRoles;
import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.SystemQuery;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.ForceSettingsStore;
import com.company.project.security.ParameterPageAccess;
import com.company.project.security.CurrentAccountRole;
import com.company.project.security.RolePermissionService;
import com.company.project.service.CleaningStatisticsService;
import com.company.project.service.CleaningService;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping({"/api/normal/parameter-settings/force-limits", "/api/advanced/parameter-settings/force-limits",
        "/api/super/parameter-settings/force-limits", "/api/command-center/parameter-settings/force-limits"})
public class ForceSettingsController {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ForceSettingsController.class);
    private final PageAccess access;
    private final ParameterPageAccess password;
    private final ForceSettingsStore store;
    private final CleaningStatisticsService statistics;
    private final CleaningService cleaning;

    public ForceSettingsController(PageAccess access, ParameterPageAccess password, ForceSettingsStore store,
                                   CleaningStatisticsService statistics, CleaningService cleaning) {
        this.access = access;
        this.password = password;
        this.store = store;
        this.statistics = statistics;
        this.cleaning = cleaning;
    }

    @GetMapping
    public Result<Limits> read(@Valid @ModelAttribute SystemQuery query, Authentication auth,
                               @RequestParam(required=false) String requestId,
                               @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String token) {
        if (requestId != null && !requestId.matches("[A-Za-z0-9._-]{1,128}"))
            throw new PageApiException(400,"INVALID_REQUEST","请求编号格式无效");
        var ctx = access.resolve(query.getSystemCode(),requestId,RolePermissionService.MANAGE_PARAMETER_CONFIG,auth).context();
        password.require(ctx.deviceId(),auth,token);
        if (requestId != null && AccountRoles.SUPER.equals(CurrentAccountRole.require(auth))) {
            var prior = store.receipt(ctx.deviceId(),ctx.operatorId(),requestId);
            if (prior.isPresent()) {
                var saved = prior.orElseThrow();
                boolean loaded = refreshStatus(ctx.deviceId(), saved.version(), false);
                return Result.success(view(saved, new SaveReceipt(requestId,"SAVED",loaded ? "REFRESHED" : "PENDING")));
            }
        }
        return Result.success(view(store.current(ctx.deviceId()), null));
    }

    @PutMapping
    public Result<Limits> update(@Valid @RequestBody Update request, Authentication auth,
                                 @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String token) {
        var ctx = access.resolve(request.systemCode(),request.requestId(),RolePermissionService.MANAGE_PARAMETER_CONFIG,auth).context();
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new org.springframework.security.access.AccessDeniedException("只有超级管理员可以保存拉力设置");
        password.require(ctx.deviceId(),auth,token);
        password.requireForceConfirmation(ctx.deviceId(), request.confirmationPassword());
        long version;
        try { version = Long.parseLong(request.expectedVersion()); }
        catch (NumberFormatException invalid) { throw new PageApiException(400,"INVALID_VERSION","配置版本无效"); }
        var saved = cleaning.withAutomaticRunState(() -> store.save(ctx.deviceId(),ctx.operatorId(),ctx.requestId(),version,
                request.sensorLowerKg(),request.sensorUpperKg(), cleaning::hasActiveAutomaticRun));
        boolean refreshed = refreshStatus(ctx.deviceId(), saved.version(), true);
        return Result.success(view(saved, new SaveReceipt(ctx.requestId(), "SAVED", refreshed ? "REFRESHED" : "PENDING")));
    }

    private boolean refreshStatus(String source, long version, boolean refresh) {
        try {
            if (!statistics.runtimeEnabled()) return false;
            var sources = new java.util.LinkedHashSet<String>();
            sources.add(source);
            sources.addAll(store.enabledSources(source));
            boolean loaded = true;
            for (var active : sources) loaded &= sourceRefreshed(active, version, refresh);
            return loaded;
        } catch (RuntimeException unavailable) {
            log.warn("拉力规则已保存，运行配置刷新状态暂不可用，异常类型 {}", unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean sourceRefreshed(String source, long version, boolean refresh) {
        try {
            if (refresh) statistics.refreshRuntimeConfiguration(source);
            var runtime = statistics.runtimeConfiguration(source).get("forceDisplaySettings");
            var rule = ForceDisplaySettings.fromConfiguration(runtime);
            return rule != null && rule.version() == version;
        } catch (RuntimeException unavailable) {
            log.warn("拉力规则已保存，来源 {} 的刷新待核对，异常类型 {}", source, unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private static Limits view(ForceDisplaySettings saved, SaveReceipt receipt) {
        if (saved == null) return new Limits("0",null,null,null,null,true,"拉力上下限尚未配置",true,null);
        var message = receipt != null && "PENDING".equals(receipt.refreshStatus())
                ? "云端展示规则已保存，运行配置刷新待核对" : "云端展示配置已保存";
        return new Limits(Long.toString(saved.version()),saved.sensorLowerKg(),saved.sensorUpperKg(),
                saved.motorLowerKg(),saved.motorUpperKg(),true,message,true,receipt);
    }

    public record Limits(String version, BigDecimal sensorLowerKg, BigDecimal sensorUpperKg,
                         BigDecimal motorLowerKg, BigDecimal motorUpperKg, boolean canEdit, String message,
                         boolean confirmationPasswordRequired, SaveReceipt receipt) { }

    public record SaveReceipt(String requestId, String saveStatus, String refreshStatus) { }

    public record Update(@NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,64}") String systemCode,
                         @NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,128}") String requestId,
                         @NotBlank @Pattern(regexp="[0-9]{1,19}") String expectedVersion,
                         @NotNull @DecimalMin("40") @DecimalMax("1400") @Digits(integer=4,fraction=6) BigDecimal sensorLowerKg,
                         @NotNull @DecimalMin("40") @DecimalMax("1400") @Digits(integer=4,fraction=6) BigDecimal sensorUpperKg,
                         @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) @NotBlank @Size(max=72) String confirmationPassword) {
        @Override public String toString() { return "ForceSettingsUpdate[systemCode=" + systemCode + ", requestId=" + requestId + "]"; }
    }
}
