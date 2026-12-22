package com.company.project.presentation.web;

import com.company.project.domain.bo.ExportAccess;
import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.vo.page.PageResponses.*;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/** 适配页面导出请求和回执，下载只使用后台导出模块已经发布的文件。 */
@Component
public class DataExportPresentation {
    private final PageAccess access;
    public DataExportPresentation(PageAccess access) { this.access = access; }

    /** 校验可访问的系统和设备筛选，转换后提交后台导出任务。 */
    public ExportTaskResponse create(ExportCreateRequest request, Authentication auth) {
        requireBusinessType(request.exportType());
        return createTask(request, access.resolve(request.systemCode(), request.requestId(),
                businessPermission(request.exportType()), auth));
    }

    public ExportTaskResponse createDiagnostics(ExportCreateRequest request, Authentication auth) {
        if (!"RUN_SAMPLES".equals(request.exportType()))
            throw new PageApiException(400, "INVALID_EXPORT_TYPE", "采样诊断入口只接受 RUN_SAMPLES");
        return createTask(request, diagnosticScope(request.systemCode(), request.requestId(), auth));
    }

    private ExportTaskResponse createTask(ExportCreateRequest request, PageAccess.Resolved resolved) {
        if (request.filters().winchCode() != null) access.winch(resolved.system(), request.filters().winchCode());
        if (request.filters().deviceCode() != null) access.winch(resolved.system(), request.filters().deviceCode());
        var f=request.filters();var winch=f.winchCode()==null?null:access.winch(resolved.system(),f.winchCode());
        var device=f.deviceCode()==null?null:access.winch(resolved.system(),f.deviceCode());
        if(winch!=null&&device!=null&&!winch.winchCode().equals(device.winchCode()))throw new IllegalArgumentException("设备筛选互相冲突");
        var selection=new com.company.project.domain.bo.ExportTaskBo.Selection(
                f.startTime()==null?null:f.startTime().toInstant(),f.endTime()==null?null:f.endTime().toInstant(),f.recordCode(),f.recordCodes(),f.eventCodes(),
                f.winchCode(),f.deviceCode(),winch!=null?winch.winchId():device!=null?device.winchId():null,device!=null?device.groupNo():winch!=null?winch.groupNo():null,f.motionRole(),f.direction(),f.runResult(),f.levels(),
                f.period(),f.startDate(),f.endDate(),f.metric(),f.tensionMetric(),
                f.operationMode(),f.source(),f.deviceId(),f.componentId(),f.heightMin(),f.heightMax(),
                f.sampleIds() == null ? null : f.sampleIds().stream().map(DataExportPresentation::sampleId).toList(),
                f.sourceKey(), f.winchSlots());
        if (selection.winchSlots() != null && !resolved.system().winches().stream()
                .map(w -> w.groupNo()).toList().containsAll(selection.winchSlots()))
            throw new PageApiException(400, "INVALID_WINCH_SELECTION", "所选动力设备不属于当前系统");
        return response(exporter(resolved).create(request.requestId(),request.exportType(),request.unit(),selection));
    }

    public ExportListResponse list(ExportListQuery query, Authentication auth) {
        requireBusinessType(query.getExportType());
        var resolved = access.resolve(query.getSystemCode(), null, businessPermission(query.getExportType()), auth);
        return listTasks(query, businessExporter(resolved), query.getExportType());
    }

    public ExportListResponse listDiagnostics(ExportListQuery query, Authentication auth) {
        if (query.getExportType() != null && !"RUN_SAMPLES".equals(query.getExportType()))
            throw new PageApiException(400, "INVALID_EXPORT_TYPE", "采样诊断入口只查询 RUN_SAMPLES");
        return listTasks(query, exporter(diagnosticScope(query.getSystemCode(), null, auth)), "RUN_SAMPLES");
    }

    private ExportListResponse listTasks(ExportListQuery query, ExportAccess exporter, String type) {
        var page = exporter.list(type, query.getState(), (query.getPage() - 1) * query.getPageSize(), query.getPageSize());
        return new ExportListResponse(page.entries().stream().map(this::response).toList(),
                page.total(), query.getPage(), query.getPageSize());
    }

    public ExportTaskResponse task(String systemCode, String taskCode, Authentication auth) {
        return response(businessExporter(access.resolve(systemCode, null, "device:read", auth)).task(taskCode));
    }

    public ExportTaskResponse diagnosticTask(String systemCode, String taskCode, Authentication auth) {
        var exporter = exporter(diagnosticScope(systemCode, null, auth));
        return response(requireDiagnosticTask(exporter, taskCode));
    }

    public ResponseEntity<Resource> download(String systemCode, String taskCode, String fileCode, Authentication auth) {
        var exporter = businessExporter(access.resolve(systemCode, null, "device:read", auth));
        return downloadResponse(exporter.download(taskCode, fileCode));
    }

    public ResponseEntity<Resource> downloadDiagnostics(String systemCode, String taskCode, String fileCode,
                                                         Authentication auth) {
        var exporter = exporter(diagnosticScope(systemCode, null, auth));
        requireDiagnosticTask(exporter, taskCode);
        return downloadResponse(exporter.download(taskCode, fileCode));
    }

    private static ExportTaskBo requireDiagnosticTask(ExportAccess exporter, String taskCode) {
        var task = exporter.task(taskCode);
        if (!"RUN_SAMPLES".equals(task.exportType()))
            throw new PageApiException(404, "EXPORT_NOT_FOUND", "未找到此采样诊断任务");
        return task;
    }

    private PageAccess.Resolved diagnosticScope(String systemCode, String requestId, Authentication auth) {
        return access.resolve(systemCode, requestId, "diagnostics:read", auth);
    }

    private static String businessPermission(String type) {
        return "EXCEPTIONS".equals(type) ? "alarm:read" : "device:read";
    }

    private static void requireBusinessType(String type) {
        if ("RUN_SAMPLES".equals(type))
            throw new PageApiException(403, "DIAGNOSTIC_EXPORT_REQUIRED", "请使用超级管理员采样诊断导出入口");
    }

    /** 普通导出列表与文件均用业务权限，防止任务编号跨入口使用。 */
    private ExportAccess businessExporter(PageAccess.Resolved resolved) {
        var context = resolved.context();
        if (!context.permissions().contains("diagnostics:read")) return exporter(resolved);
        var permissions = new java.util.HashSet<>(context.permissions());
        permissions.remove("diagnostics:read");
        var scope = new CleaningOperationContext(context.requestId(), context.deviceId(), context.operatorId(), permissions);
        return exporter(new PageAccess.Resolved(resolved.system(), scope));
    }

    private static ResponseEntity<Resource> downloadResponse(ExportAccess.Download file) {
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.parseMediaType(file.mediaType())).contentLength(file.sizeBytes())
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,org.springframework.http.ContentDisposition.attachment()
                        .filename(file.fileName(),java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .body(new org.springframework.core.io.FileSystemResource(file.path()));
    }
    private ExportAccess exporter(PageAccess.Resolved resolved) {
        var exporter=access.exports(resolved);if(exporter==null)throw notReady();return exporter;
    }
    /** 将任务阶段、文件清单和筛选条件转换为页面回执。 */
    private ExportTaskResponse response(ExportTaskBo task) {
        var f=task.filters();
        var filters=new ExportSelection(f.startTime(),f.endTime(),f.recordCode(),f.recordCodes(),f.eventCodes(),f.winchCode(),f.deviceCode(),
                f.motionRole(),f.direction(),f.runResult(),f.levels(),f.period(),f.startDate(),f.endDate(),f.metric(),f.tensionMetric(),
                f.operationMode(),f.source(),f.deviceId() == null ? null : f.deviceId().toString(),
                f.componentId() == null ? null : f.componentId().toString(),f.heightMin(),f.heightMax(),
                f.sampleIds().stream().map(String::valueOf).toList(), f.sourceKey(), f.winchSlots());
        return new ExportTaskResponse(task.taskCode(),task.systemCode(),task.exportType(),task.state(),task.phase(),filters,task.unit(),task.columnVersion(),
                task.createdAt(),task.startedAt(),task.snapshotAt(),task.finishedAt(),task.processedRows(),task.outputRows(),
                task.files().stream().map(v->new ExportFile(v.fileCode(),v.fileName(),v.mediaType(),v.sizeBytes(),v.dataRows(),v.rowKind(),"SUCCESS".equals(task.state()) && task.hasCurrentFileTemplate())).toList(),
                task.tableCounts().stream().map(v->new ExportTableCount(v.tableName(),v.rowKind(),v.rows())).toList(),task.errorCode(),task.errorMessage());
    }

    private static Long sampleId(String id) {
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException invalid) {
            throw new PageApiException(400, "INVALID_SAMPLE_ID", "拉力记录编号超出有效范围");
        }
    }

    private PageApiException notReady() {
        return new PageApiException(503, "EXPORT_NOT_READY", "后台导出任务及完整文件存储尚未接通");
    }
}
