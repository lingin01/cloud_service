package com.company.project.controller;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.domain.exception.PageApiException;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore;
import com.company.project.repository.cleaning.ManagementArchiveStore;
import com.company.project.repository.cleaning.ManagementArchiveStore.*;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import com.company.project.security.CurrentAccountRole;
import com.company.project.service.CleaningService;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/super/management", "/api/advanced/management"})
public class DeviceManagementController {
    private final ManagementArchiveStore archive;
    private final PlcPublishedConfigurationStore configurations;
    private final PlcAccessProperties properties;
    private final PlcDeviceService devices;
    private final CommunicationMaintenanceStore maintenance;
    private final CleaningService cleaning;

    public DeviceManagementController(ManagementArchiveStore archive, PlcPublishedConfigurationStore configurations,
                                      PlcAccessProperties properties, PlcDeviceService devices,
                                      CommunicationMaintenanceStore maintenance, CleaningService cleaning) {
        this.archive = archive;
        this.configurations = configurations;
        this.properties = properties;
        this.devices = devices;
        this.maintenance = maintenance;
        this.cleaning = cleaning;
    }

    @GetMapping("/systems")
    public Result<List<SystemRow>> systems(Authentication auth) {
        return Result.success(archive.systems().stream().filter(system -> authorized(system, auth)).toList());
    }

    @PostMapping("/systems")
    public Result<String> addSystem(@Valid @RequestBody SystemInput value, Authentication auth) {
        requireSuper(auth);
        return Result.success(archive.createSystem(value));
    }

    @PutMapping("/systems/{system}")
    public Result<Void> saveSystem(@PathVariable long system, @Valid @RequestBody SystemInput value, Authentication auth) {
        requireSuper(auth);
        archive.updateSystem(system,value);
        return Result.success();
    }

    @DeleteMapping("/systems/{system}")
    public Result<Void> deleteSystem(@PathVariable long system, Authentication auth) {
        requireSuper(auth);
        archive.deleteSystem(system);
        return Result.success();
    }

    @GetMapping("/systems/{system}/devices")
    public Result<List<DeviceRow>> devices(@PathVariable long system, Authentication auth) {
        requireSystem(system, auth);
        return Result.success(archive.devices(system));
    }

    @PostMapping("/systems/{system}/devices")
    public Result<String> addDevice(@PathVariable long system, @Valid @RequestBody DeviceInput value, Authentication auth) {
        requireSuper(auth);
        return Result.success(archive.createDevice(system,value));
    }

    @PutMapping("/systems/{system}/devices/{device}")
    public Result<Void> saveDevice(@PathVariable long system,@PathVariable long device,
                                   @Valid @RequestBody DeviceInput value, Authentication auth) {
        requireSuper(auth);
        archive.updateDevice(system,device,value);
        return Result.success();
    }

    @DeleteMapping("/systems/{system}/devices/{device}")
    public Result<Void> deleteDevice(@PathVariable long system,@PathVariable long device, Authentication auth) {
        requireSuper(auth);
        archive.deleteDevice(system,device);
        return Result.success();
    }

    @GetMapping("/systems/{system}/devices/{device}/components")
    public Result<List<ComponentRow>> components(@PathVariable long system,@PathVariable long device, Authentication auth) {
        requireSystem(system, auth);
        return Result.success(archive.components(system,device));
    }

    @PostMapping("/systems/{system}/devices/{device}/components")
    public Result<String> addComponent(@PathVariable long system,@PathVariable long device,
                                       @Valid @RequestBody ComponentInput value, Authentication auth) {
        requireSuper(auth);
        return Result.success(archive.createComponent(system,device,value));
    }

    @PutMapping("/systems/{system}/devices/{device}/components/{part}")
    public Result<Void> saveComponent(@PathVariable long system,@PathVariable long device,@PathVariable long part,
                                      @Valid @RequestBody ComponentInput value, Authentication auth) {
        requireSuper(auth);
        archive.updateComponent(system,device,part,value);
        return Result.success();
    }

    @DeleteMapping("/systems/{system}/devices/{device}/components/{part}")
    public Result<Void> deleteComponent(@PathVariable long system,@PathVariable long device,@PathVariable long part,
                                        Authentication auth) {
        requireSuper(auth);
        archive.deleteComponent(system,device,part);
        return Result.success();
    }

    @GetMapping("/systems/{system}/sources")
    public Result<List<SourceRow>> sources(@PathVariable long system, Authentication auth) {
        requireSystem(system, auth);
        return Result.success(archive.sources(system));
    }

    @PostMapping("/systems/{system}/sources")
    public Result<String> addSource(@PathVariable long system,@Valid @RequestBody SourceInput value, Authentication auth) {
        requireSuper(auth);
        return Result.success(archive.createSource(system,value));
    }

    @PutMapping("/systems/{system}/sources/{source}")
    public Result<Void> saveSource(@PathVariable long system,@PathVariable long source,
                                   @Valid @RequestBody SourceInput value, Authentication auth) {
        requireSuper(auth);
        archive.updateSource(system,source,value);
        return Result.success();
    }

    @DeleteMapping("/systems/{system}/sources/{source}")
    public Result<Void> deleteSource(@PathVariable long system,@PathVariable long source, Authentication auth) {
        requireSuper(auth);
        archive.deleteSource(system,source);
        return Result.success();
    }

    @GetMapping("/systems/{system}/sources/{source}/configuration")
    public Result<ConfigurationView> configuration(@PathVariable long system,@PathVariable long source, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        var item = configurations.source(system,source);
        var published = configurations.current(item);
        var appliedVersion = devices.appliedMappingVersion(item.code()).orElse(null);
        var firstRead = appliedVersion != null && published.definition() != null
                && appliedVersion.equals(published.definition().device().getConfigurationVersion())
                ? devices.firstMappingRead(item.code(), appliedVersion).orElse(null) : null;
        return Result.success(new ConfigurationView(published, appliedVersion,
                devices.connection(item.code()).orElse(null), firstRead));
    }

    @GetMapping("/systems/{system}/sources/{source}/communication-maintenance")
    public Result<CommunicationMaintenanceStore.Status> communicationMaintenance(@PathVariable long system,
            @PathVariable long source, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        return Result.success(maintenance.status(configurations.source(system, source)));
    }

    @PutMapping("/systems/{system}/sources/{source}/communication-maintenance")
    public Result<CommunicationMaintenanceStore.Status> requestCommunicationMaintenance(@PathVariable long system,
            @PathVariable long source, @Valid @RequestBody CommunicationAction value, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        if (!properties.isDatabaseConfiguration() || !properties.isEnabled())
            throw new PageApiException(409, "PLC_MAINTENANCE_UNAVAILABLE", "当前服务未启用数据库 PLC 调度");
        var target = configurations.source(system, source);
        return Result.success(devices.requestMaintenance(target.code(), () -> maintenance.request(target,
                value.requestId(), value.action(), auth.getName(), cleaning.hasActiveAutomaticRun(target.code()))));
    }

    public record CommunicationAction(@NotBlank String requestId, @NotNull CommunicationMaintenanceStore.Action action) {}

    /** 提取旧点表供管理员核对；发布前采集器不使用这份预览。 */
    @GetMapping("/systems/{system}/sources/{source}/legacy-configuration")
    public Result<PlcPublishedConfigurationStore.Definition> legacyConfiguration(
            @PathVariable long system,@PathVariable long source, Authentication auth) {
        requireSuper(auth);
        var item = configurations.source(system,source);
        var existing = properties.getDevices().stream().filter(value -> item.code().equals(value.getId())).findFirst()
                .orElseThrow(() -> new PageApiException(404,"LEGACY_MAPPING_NOT_FOUND","未找到该来源的旧点表"));
        var editor = new PlcAccessProperties.Device();
        org.springframework.beans.BeanUtils.copyProperties(existing, editor);
        var points = new java.util.ArrayList<>(existing.getPoints());
        if (points.stream().noneMatch(point -> "automaticRunState".equals(point.getField()))) {
            var phase = new PlcAccessProperties.Point();
            phase.setId("automatic-run-stage");
            phase.setSymbol("D200");
            phase.setAddress(200);
            phase.setEnabled(true);
            phase.setDataType(PlcAccessProperties.DataType.INT16);
            phase.setField("automaticRunState");
            phase.setReadGroupKey(com.company.project.domain.bo.plc.PlcReadGroup.RUN_STATE);
            points.add(phase);
        }
        editor.setPoints(points);
        return Result.success(new PlcPublishedConfigurationStore.Definition(editor,null));
    }

    @GetMapping("/systems/{system}/sources/{source}/configuration-draft")
    public Result<PlcPublishedConfigurationStore.Draft> draft(
            @PathVariable long system,@PathVariable long source,Authentication auth) {
        requireSuper(auth);
        return Result.success(configurations.draft(configurations.source(system,source),auth.getName()).orElse(null));
    }

    @PutMapping("/systems/{system}/sources/{source}/configuration-draft")
    public Result<PlcPublishedConfigurationStore.Draft> saveDraft(@PathVariable long system,@PathVariable long source,
                                                                 @Valid @RequestBody Publish value,Authentication auth) {
        requireSuper(auth);
        return Result.success(configurations.saveDraft(system,source,value.expectedVersion(),auth.getName(),
                value.note(),value.definition()));
    }

    @PutMapping("/systems/{system}/sources/{source}/configuration")
    public Result<PlcPublishedConfigurationStore.PublicationView> publish(@PathVariable long system,@PathVariable long source,
                                                                          @Valid @RequestBody Publish value, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        return Result.success(configurations.publish(system,source,value.expectedVersion(),auth.getName(),value.note(),
                value.definition()));
    }

    @PutMapping("/systems/{system}/sources/{source}/run-parameter-mapping")
    public Result<PlcPublishedConfigurationStore.PublicationView> publishRunParameterMapping(@PathVariable long system,
            @PathVariable long source, @Valid @RequestBody ExpectedVersion value, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        var sourceCode = configurations.source(system, source).code();
        var template = properties.getDevices().stream().filter(device -> sourceCode.equals(device.getId())).findFirst()
                .orElseThrow(() -> new PageApiException(409, "PARAMETER_TEMPLATE_UNAVAILABLE", "请加载该现场柜的参数点表模板"));
        return Result.success(configurations.publishRunParameterMapping(system, source, value.expectedVersion(), auth.getName(), template));
    }

    @PutMapping("/systems/{system}/sources/{source}/run-parameter-defaults")
    public Result<PlcPublishedConfigurationStore.ParameterDefault> initializeParameterDefault(@PathVariable long system,
            @PathVariable long source, @Valid @RequestBody ExpectedVersion value, Authentication auth) {
        requireSuper(auth);
        requireSystem(system, auth);
        return Result.success(configurations.initializeParameterDefault(system, source, value.expectedVersion(), auth.getName()));
    }

    public record ExpectedVersion(@NotNull @PositiveOrZero Long expectedVersion) {}

    public record Publish(@NotNull @PositiveOrZero Long expectedVersion, @Size(max=500) String note,
                          @NotNull PlcPublishedConfigurationStore.Definition definition) {
        public Publish {
            if (definition != null && definition.device() == null) throw new IllegalArgumentException("缺少 PLC 来源定义");
        }
    }

    public record ConfigurationView(PlcPublishedConfigurationStore.View published,
                                    @JsonInclude(JsonInclude.Include.ALWAYS) Long appliedVersion,
                                    PlcDeviceService.ConnectionStatus connection,
                                    @JsonInclude(JsonInclude.Include.ALWAYS) PlcDeviceService.FirstRead firstRead) {}

    private void requireSystem(long system, Authentication auth) {
        if (archive.systems().stream().noneMatch(row -> row.id().equals(Long.toString(system)) && authorized(row,auth)))
            throw new PageApiException(404,"SYSTEM_NOT_FOUND","找不到已授权系统");
    }

    private static boolean authorized(SystemRow system, Authentication auth) {
        return AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)) || system.allowedUsernames().contains("*")
                || system.allowedUsernames().contains(auth.getName());
    }

    private static void requireSuper(Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth)))
            throw new AccessDeniedException("只有超级管理员可以维护后台档案");
    }
}
