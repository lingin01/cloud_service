package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.domain.exception.PageApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/** 页面接口的公开错误协议；原有设备接口保持自己的兼容响应。 */
@Order(-1)
@RestControllerAdvice(assignableTypes = {CommandCenterController.class, AlarmEventController.class,
        DataExportController.class, SuperDiagnosticExportController.class, AuthController.class, ReadOnlyUserController.class,
        UserController.class, SystemArchiveController.class, DeviceManagementController.class, ForceDataController.class,
        ForceSettingsController.class, TravelDraftController.class, PlcDiagnosticController.class, AlarmRuleController.class,
        RuntimeProcessingSettingsController.class, RoundDiagnosticCsvController.class,
        PlcCollectionPolicyController.class, PlcPointCatalogController.class})
public class PageWebExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(PageWebExceptionHandler.class);
    public record ErrorData(String errorCode) {}

    @ExceptionHandler(PageApiException.class)
    public ResponseEntity<Result<ErrorData>> pageError(PageApiException error) {
        return failure(error.status(), error.errorCode(), error.getMessage());
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Result<ErrorData>> unauthenticated(AuthenticationException error) {
        return failure(401, "UNAUTHENTICATED", "请重新登录");
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Result<ErrorData>> forbidden(AccessDeniedException error) {
        return failure(403, "FORBIDDEN", "账号不可用或没有相应权限");
    }

    /** 区分一般输入错误和日期范围缺失，供页面展示对应提示。 */
    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class})
    public ResponseEntity<Result<ErrorData>> validation(BindException error) {
        if (error.getTarget() instanceof com.company.project.presentation.web.ForceDisplayQueryService.ManagementQuery
                && (error.hasFieldErrors("fromAt") || error.hasFieldErrors("toAt")))
            return failure(400, "INVALID_RANGE", "采集起止时间格式不正确");
        String errorCode = error.getBindingResult().getAllErrors().stream()
                .anyMatch(e -> e.getDefaultMessage() != null && e.getDefaultMessage().startsWith("RANGE_INCOMPLETE"))
                ? "RANGE_INCOMPLETE" : "INVALID_REQUEST";
        String message = error.getBindingResult().getAllErrors().stream()
                .map(e -> e.getDefaultMessage()).filter(m -> m != null).sorted().findFirst().orElse("请求参数不正确");
        return failure(400, errorCode, message);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<Result<ErrorData>> malformed(Exception error) {
        return failure(400, "INVALID_REQUEST", "请求参数格式不正确");
    }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public ResponseEntity<Result<ErrorData>> duplicate(org.springframework.dao.DuplicateKeyException error) {
        return failure(409,"DUPLICATE_ARCHIVE","档案编号或部件槽位已被占用");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<ErrorData>> invalid(IllegalArgumentException error) {
        return failure(400, "INVALID_REQUEST", error.getMessage());
    }
    /** 参数版本已改变时返回冲突，提示页面重新获取版本。 */
    @ExceptionHandler(org.springframework.dao.OptimisticLockingFailureException.class)
    public ResponseEntity<Result<ErrorData>> versionConflict(Exception error) {
        return failure(409,"CONFIGURATION_VERSION_CONFLICT","配置已被修改，请读取最新版本后重试");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Result<ErrorData>> responseStatus(ResponseStatusException error) {
        return failure(error.getStatusCode().value(), "REQUEST_FAILED", error.getReason());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<ErrorData>> unexpected(Exception error, HttpServletResponse servletResponse) {
        // 容器可能在事件流首帧发出后分派超时，此时响应头和正文都已提交。
        if (error instanceof AsyncRequestTimeoutException && servletResponse.isCommitted()) return null;
        if (error instanceof org.springframework.web.ErrorResponse response) {
            return failure(response.getStatusCode().value(), "INVALID_REQUEST", "请求方法或格式不受支持");
        }
        log.error("页面请求处理失败，异常类型 {}", error.getClass().getSimpleName());
        log.debug("页面请求异常详情", error);
        return failure(500, "INTERNAL_ERROR", "服务暂时无法完成请求");
    }

    /** 保持 HTTP 状态、响应码和页面错误代码一致。 */
    private ResponseEntity<Result<ErrorData>> failure(int status, String code, String message) {
        return ResponseEntity.status(status).body(new Result<>(status, message, new ErrorData(code)));
    }
}
