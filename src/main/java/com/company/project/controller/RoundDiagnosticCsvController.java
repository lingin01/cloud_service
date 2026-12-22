package com.company.project.controller;

import com.company.project.domain.AccountRoles;
import com.company.project.domain.Result;
import com.company.project.presentation.web.PageAccess;
import com.company.project.security.CurrentAccountRole;
import com.company.project.security.ParameterPageAccess;
import com.company.project.service.diagnostics.RoundCsvRecorder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;

@RestController
@RequestMapping("/api/super/systems/{systemCode}/round-diagnostic-csv")
public class RoundDiagnosticCsvController {
    private final PageAccess access;
    private final ParameterPageAccess passwords;
    private final RoundCsvRecorder recorder;
    public RoundDiagnosticCsvController(PageAccess access, ParameterPageAccess passwords, RoundCsvRecorder recorder) {
        this.access=access;
        this.passwords=passwords;
        this.recorder=recorder;
    }
    public record Update(@NotNull Boolean enabled) {}
    private String source(String system,String permission,Authentication auth) {
        if (!AccountRoles.SUPER.equals(CurrentAccountRole.require(auth))) throw new AccessDeniedException("仅超级管理员可访问诊断采集");
        return access.resolve(system,null,permission,auth).context().deviceId();
    }
    @GetMapping
    public Result<RoundCsvRecorder.Status> get(@PathVariable String systemCode,Authentication auth) {
        return Result.success(recorder.status(source(systemCode,"admin:read",auth)));
    }
    @PutMapping
    public Result<RoundCsvRecorder.Status> set(@PathVariable String systemCode,@Valid @RequestBody Update update,
            @RequestHeader(value=ParameterPageAccess.HEADER,required=false) String unlock,Authentication auth) throws IOException {
        String id=source(systemCode,"parameter:write",auth);
        passwords.require(id,auth,unlock);
        return Result.success(recorder.setEnabled(id,update.enabled()));
    }
}
