package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.presentation.web.PlcDiagnosticQueryService;
import com.company.project.presentation.web.SuperBehaviorLogQueryService;
import com.company.project.repository.cleaning.ForceDataQueries;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
public class PlcDiagnosticController {
    private static final String CODE="[A-Za-z0-9._:-]{1,64}";
    private final PlcDiagnosticQueryService diagnostics;
    private final SuperBehaviorLogQueryService logs;

    public PlcDiagnosticController(PlcDiagnosticQueryService diagnostics,SuperBehaviorLogQueryService logs) {
        this.diagnostics=diagnostics;
        this.logs=logs;
    }

    @GetMapping("/api/super/field-points/realtime")
    public Result<PlcDiagnosticQueryService.Diagnostic> realtime(
            @RequestParam @Pattern(regexp=CODE) String systemCode,
            @RequestParam(required=false) @Pattern(regexp=CODE) String sourceCode,
            @RequestParam(required=false) PlcReadGroup group,
            @RequestParam(required=false) @Pattern(regexp=CODE) String deviceCode,
            @RequestParam(required=false) @Pattern(regexp="[A-Za-z0-9._:-]{1,128}") String pointId,
            Authentication auth) {
        return Result.success(diagnostics.realtime(systemCode,sourceCode,group,deviceCode,pointId,auth));
    }

    @GetMapping("/api/super/behavior-logs/{id}")
    public Result<ForceDataQueries.BehaviorDetail> detail(@PathVariable @Positive long id,
            @RequestParam @Pattern(regexp=CODE) String systemCode,@RequestParam(required=false) PlcReadGroup group,
            Authentication auth) {
        return Result.success(logs.detail(systemCode,id,group,auth));
    }
}
