package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.presentation.web.DataExportPresentation;
import com.company.project.vo.page.PageResponses.*;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 导出任务入口。下载只接受稳定文件编号，不接收客户端路径或 SQL。 */
@RestController
@RequestMapping({"/api/normal/exports", "/api/advanced/exports",
        "/api/super/exports", "/api/command-center/exports"})
public class DataExportController {
    private final DataExportPresentation presentation;

    /** 单轮弹窗使用独立路径，避免旧服务忽略设备选择后生成全量文件。 */
    @PostMapping("/single-run")
    public ResponseEntity<Result<ExportTaskResponse>> singleRun(@Valid @RequestBody ExportCreateRequest request,
                                                                Authentication auth) {
        if (!com.company.project.domain.bo.ExportTaskBo.isRunWorkbook(request.exportType()))
            throw new com.company.project.domain.exception.PageApiException(400, "INVALID_EXPORT_TYPE", "请选择简洁版或明细版");
        return create(request, auth);
    }
    public DataExportController(DataExportPresentation presentation) { this.presentation = presentation; }

    /**
     * 按筛选条件创建运行归档、异常或周期统计导出任务，由后台生成CSV或ZIP文件。
     * <p>请求：POST /api/command-center/exports。</p>
     *
     * @param request 系统编号、幂等请求号、导出类型及对应筛选条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return HTTP 202受理响应及可继续查询的导出任务信息
     */
    @PostMapping
    public ResponseEntity<Result<ExportTaskResponse>> create(@Valid @RequestBody ExportCreateRequest request, Authentication auth) {
        return ResponseEntity.accepted().body(Result.success(presentation.create(request, auth)));
    }

    /**
     * 分页查询当前账号在指定系统创建的导出任务及生成状态。
     * <p>请求：GET /api/command-center/exports。</p>
     *
     * @param query 系统编号、导出类型、任务状态及分页条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 当前账号可查询的导出任务列表、总条数和分页信息
     */
    @GetMapping
    public Result<ExportListResponse> list(@Valid @ModelAttribute ExportListQuery query, Authentication auth) {
        return Result.success(presentation.list(query, auth));
    }

    /**
     * 按任务编号查询导出处理状态、生成结果和已发布文件信息。
     * <p>请求：GET /api/command-center/exports/{taskCode}。</p>
     *
     * @param taskCode 导出任务编号
     * @param query 导出任务所属系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 任务处理状态、进度、生成文件及失败原因
     */
    @GetMapping("/{taskCode}")
    public Result<ExportTaskResponse> task(@PathVariable String taskCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return Result.success(presentation.task(query.getSystemCode(), taskCode, auth));
    }

    /**
     * 按任务编号和文件编号下载已完整生成且当前账号有权访问的导出文件。
     * <p>请求：GET /api/command-center/exports/{taskCode}/files/{fileCode}。</p>
     *
     * @param taskCode 导出任务编号
     * @param fileCode 任务中已发布的稳定文件编号
     * @param query 导出任务所属系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 带文件名、内容类型和长度的导出文件响应体
     */
    @GetMapping("/{taskCode}/files/{fileCode}")
    public ResponseEntity<Resource> download(@PathVariable String taskCode, @PathVariable String fileCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return presentation.download(query.getSystemCode(), taskCode, fileCode, auth);
    }
}
