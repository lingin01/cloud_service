package com.company.project.controller;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcEmergencyControl;
import com.company.project.domain.exception.PageApiException;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.presentation.web.PageAccess;
import com.company.project.repository.cleaning.PlcCollectionPolicyStore;
import com.company.project.security.CurrentAccountRole;
import com.company.project.security.ParameterPageAccess;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/advanced", "/api/super", "/api/admin"})
public class PlcCollectionPolicyController {
    private final PlcCollectionPolicyStore store;
    private final PlcDeviceService devices;
    private final PageAccess access;
    private final ParameterPageAccess password;

    public PlcCollectionPolicyController(PlcCollectionPolicyStore store, PlcDeviceService devices,
            PageAccess access, ParameterPageAccess password) {
        this.store = store;
        this.devices = devices;
        this.access = access;
        this.password = password;
    }

    @GetMapping("/systems/{systemId}/sources/{sourceId}/collection-policy")
    public Result<View> get(@PathVariable String systemId, @PathVariable String sourceId, Authentication auth) {
        requireSuper(auth);
        var source = store.binding(systemId, sourceId);
        requireSource(access.resolve(source.systemCode(), null, "admin:read", auth), source.sourceCode());
        var published = store.configurationView(source);
        return Result.success(view(source.sourceCode(), published.savedPolicy(), published.emergencyControl()));
    }

    @PutMapping("/systems/{systemId}/sources/{sourceId}/collection-policy")
    public Result<View> put(@PathVariable String systemId, @PathVariable String sourceId, @Valid @RequestBody Update request,
            Authentication auth, @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String unlock) {
        requireSuper(auth);
        var source = store.binding(systemId, sourceId);
        var context = access.resolve(source.systemCode(), request.requestId(), "parameter:write", auth);
        requireSource(context, source.sourceCode());
        password.require(source.sourceCode(), auth, unlock);
        PlcCollectionPolicyStore.PublishedPolicy saved;
        try {
            boolean legacyPeriodsOnly = request.groups() == null || request.groups().isEmpty();
            if (legacyPeriodsOnly && (request.runtimeIntervalMs() == null || request.alarmIntervalMs() == null || request.controlIdleIntervalMs() == null))
                throw new IllegalArgumentException("请提供具体读取组或完整旧版周期");
            var policy = new PlcCollectionPolicy(
                    request.runtimeIntervalMs() == null ? 0 : request.runtimeIntervalMs(),
                    request.alarmIntervalMs() == null ? 0 : request.alarmIntervalMs(),
                    request.controlIdleIntervalMs() == null ? 0 : request.controlIdleIntervalMs(),
                    request.controlVerifyIntervalMs(), request.requestTimeoutMs(), request.groups());
            saved = store.save(source, context.context().operatorId(), request.requestId(), request.expectedVersion(), policy, legacyPeriodsOnly);
        } catch (IllegalArgumentException invalid) {
            throw new PageApiException(400, "INVALID_COLLECTION_POLICY", invalid.getMessage());
        }
        devices.publishPolicy(source.sourceCode(), saved.policy(), saved.version());
        return Result.success(view(source.sourceCode(), saved, null));
    }

    @GetMapping("/collection-policy/sources")
    public Result<java.util.List<SourceRef>> sources(@RequestParam String systemCode, Authentication auth) {
        requireSuper(auth);
        var resolved = access.resolve(systemCode, null, "admin:read", auth);
        return Result.success(store.sources(resolved.system().systemCode()).stream()
                .filter(binding -> binding.sourceCode().equals(resolved.context().deviceId()))
                .map(binding -> new SourceRef(Long.toString(binding.systemId()), Long.toString(binding.sourceId()),
                        binding.sourceCode())).toList());
    }

    public record SourceRef(String systemId, String sourceId, String sourceCode) {}

    private static void requireSuper(Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new PageApiException(403, "FORBIDDEN", "只有超级管理员可以访问采集设置");
    }


    private static void requireSource(PageAccess.Resolved context, String source) {
        if (!source.equals(context.context().deviceId()))
            throw new PageApiException(404, "PLC_SOURCE_NOT_FOUND", "该现场来源不在当前授权范围");
    }

    private View view(String source, PlcCollectionPolicyStore.PublishedPolicy saved, PlcEmergencyControl emergencyControl) {
        var active = devices.appliedPolicy(source).orElse(null);
        Long requested = saved == null ? (active == null ? null : active.version()) : Long.valueOf(saved.version());
        return new View(saved == null ? 0 : saved.version(), saved == null ? null : saved.policy(), active,
                devices.connection(source).orElse(null), requested == null ? List.of() : devices.firstSamples(source, requested),
                emergencyControl);
    }

    public record View(long savedVersion, PlcCollectionPolicy savedPolicy, PlcDeviceService.AppliedPolicy applied,
                       PlcDeviceService.ConnectionStatus connection, List<PlcDeviceService.FirstSample> firstSamples,
                       @JsonInclude(JsonInclude.Include.NON_NULL) PlcEmergencyControl emergencyControl) {}
    public record Update(@NotBlank @Pattern(regexp="[A-Za-z0-9._-]{1,128}") String requestId, @NotNull @Min(0) Long expectedVersion,
            Long runtimeIntervalMs, Long alarmIntervalMs, Long controlIdleIntervalMs,
            @NotNull Long controlVerifyIntervalMs, @NotNull Integer requestTimeoutMs, java.util.List<PlcCollectionPolicy.GroupConfig> groups) {}
}
