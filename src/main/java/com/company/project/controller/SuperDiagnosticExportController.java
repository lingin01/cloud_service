package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.dto.page.PageRequests.ExportCreateRequest;
import com.company.project.dto.page.PageRequests.ExportListQuery;
import com.company.project.dto.page.PageRequests.SystemQuery;
import com.company.project.presentation.web.DataExportPresentation;
import com.company.project.vo.page.PageResponses.ExportListResponse;
import com.company.project.vo.page.PageResponses.ExportTaskResponse;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/super/diagnostic-exports")
public class SuperDiagnosticExportController {
    private final DataExportPresentation exports;

    public SuperDiagnosticExportController(DataExportPresentation exports) {
        this.exports = exports;
    }

    @PostMapping
    public ResponseEntity<Result<ExportTaskResponse>> create(@Valid @RequestBody ExportCreateRequest request,
                                                             Authentication auth) {
        return ResponseEntity.accepted().body(Result.success(exports.createDiagnostics(request, auth)));
    }

    @GetMapping
    public Result<ExportListResponse> list(@Valid @ModelAttribute ExportListQuery query, Authentication auth) {
        return Result.success(exports.listDiagnostics(query, auth));
    }

    @GetMapping("/{taskCode}")
    public Result<ExportTaskResponse> task(@PathVariable String taskCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return Result.success(exports.diagnosticTask(query.getSystemCode(), taskCode, auth));
    }

    @GetMapping("/{taskCode}/files/{fileCode}")
    public ResponseEntity<Resource> download(@PathVariable String taskCode, @PathVariable String fileCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return exports.downloadDiagnostics(query.getSystemCode(), taskCode, fileCode, auth);
    }
}
