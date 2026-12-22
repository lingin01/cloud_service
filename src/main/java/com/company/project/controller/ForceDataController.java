package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.presentation.web.ForceDisplayQueryService;
import com.company.project.presentation.web.ForceDisplayQueryService.*;
import com.company.project.presentation.web.SuperBehaviorLogQueryService;
import com.company.project.presentation.web.SuperForceDiagnosticService;
import com.company.project.repository.cleaning.ForceDataQueries.*;
import com.company.project.repository.cleaning.ForceManagementData;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 公开展示口径与超级管理员诊断、现场日志分别接入。 */
@RestController
public class ForceDataController {
    private final ForceDisplayQueryService display;
    private final SuperBehaviorLogQueryService logs;
    private final SuperForceDiagnosticService diagnostics;
    // Acquire before the transactional service borrows a database connection. Never queue HTTP threads.
    private final java.util.concurrent.Semaphore forceReaders=new java.util.concurrent.Semaphore(2);
    private Result<ManagementPage> management(ManagementQuery query,Authentication auth,boolean totals){
        if(!forceReaders.tryAcquire())throw new com.company.project.domain.exception.PageApiException(
                429,"FORCE_QUERY_BUSY","拉力查询繁忙，请稍后重试");
        try{return Result.success(display.managementPage(query,auth,totals));}
        finally{forceReaders.release();}
    }

    public ForceDataController(ForceDisplayQueryService display, SuperBehaviorLogQueryService logs,
                               SuperForceDiagnosticService diagnostics) {
        this.display = display;
        this.logs = logs;
        this.diagnostics = diagnostics;
    }

    @GetMapping({"/api/normal/devices", "/api/advanced/devices", "/api/super/devices"})
    public Result<DeviceChoices> devices(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.devices(query, auth));
    }

    @GetMapping("/api/command-center/data-management/devices")
    public Result<ForceManagementData.Options> managementOptions(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.managementOptions(query, auth));
    }

    @GetMapping("/api/command-center/data-management/force-readings")
    public Result<ManagementPage> forceReadings(@Valid @ModelAttribute ManagementQuery query, Authentication auth) {
        return management(query,auth,false);
    }

    @GetMapping("/api/command-center/data-management/force-readings/dates")
    public Result<CollectionDates> forceReadingDates(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.managementDates(query, auth, false));
    }

    @GetMapping("/api/command-center/data-management/device-force-totals/dates")
    public Result<CollectionDates> deviceForceTotalDates(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.managementDates(query, auth, true));
    }

    @GetMapping("/api/command-center/data-management/force-readings/filter-options")
    public Result<ManagementFilterOptions> forceReadingFilterOptions(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.managementFilterOptions(query,auth,false));
    }

    @GetMapping("/api/command-center/data-management/device-force-totals/filter-options")
    public Result<ManagementFilterOptions> deviceForceTotalFilterOptions(@Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.managementFilterOptions(query,auth,true));
    }

    @GetMapping("/api/command-center/data-management/device-force-totals")
    public Result<ManagementPage> deviceForceTotals(@Valid @ModelAttribute ManagementQuery query, Authentication auth) {
        return management(query,auth,true);
    }

    @GetMapping({"/api/normal/forces", "/api/advanced/forces", "/api/super/forces",
            "/api/command-center/data-management/forces"})
    public Result<Paged<ForceRow>> forces(@Valid @ModelAttribute ForceQuery query, Authentication auth) {
        return Result.success(display.forces(query, auth));
    }

    @GetMapping({"/api/normal/forces/{id}", "/api/advanced/forces/{id}", "/api/super/forces/{id}",
            "/api/command-center/data-management/forces/{id}"})
    public Result<ForceRow> force(@PathVariable long id, @Valid @ModelAttribute Scope query, Authentication auth) {
        return Result.success(display.force(id, query, auth));
    }

    @GetMapping({"/api/normal/force-series", "/api/advanced/force-series", "/api/super/force-series",
            "/api/command-center/data-management/force-series"})
    public Result<SeriesResponse> forceSeries(@Valid @ModelAttribute ForceQuery query, Authentication auth) {
        return Result.success(display.forceSeries(query, auth));
    }

    @GetMapping({"/api/normal/totals", "/api/advanced/totals", "/api/super/totals",
            "/api/command-center/data-management/totals"})
    public Result<Paged<TotalRow>> totals(@Valid @ModelAttribute TotalQuery query, Authentication auth) {
        return Result.success(display.totals(query, auth));
    }

    @GetMapping({"/api/normal/total-series", "/api/advanced/total-series", "/api/super/total-series",
            "/api/command-center/data-management/total-series"})
    public Result<SeriesResponse> totalSeries(@Valid @ModelAttribute TotalQuery query, Authentication auth) {
        return Result.success(display.totalSeries(query, auth));
    }

    @GetMapping({"/api/super/behavior-logs", "/api/command-center/data-management/behavior-logs"})
    public Result<SuperBehaviorLogQueryService.BehaviorPage> behavior(@Valid @ModelAttribute BehaviorQuery query, Authentication auth) {
        return Result.success(logs.pageLogs(query, auth));
    }

    @GetMapping("/api/super/force-diagnostics")
    public Result<Paged<ForceDiagnosticRow>> forceDiagnostics(@Valid @ModelAttribute ForceQuery query, Authentication auth) {
        return Result.success(diagnostics.pageForces(query, auth));
    }
}
