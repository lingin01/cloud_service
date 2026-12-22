package com.company.project.controller;

import com.company.project.domain.Result;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.presentation.web.CommandCenterPresentation;
import com.company.project.presentation.web.HomeStreamPresentation;
import com.company.project.presentation.web.PageAccess;
import com.company.project.security.ParameterPageAccess;
import com.company.project.security.RolePermissionService;
import com.company.project.vo.page.PageResponses.*;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 页面入口只负责 HTTP 绑定；测量、状态与操作规则不放进 Controller。 */
@RestController
@RequestMapping({"/api/normal", "/api/advanced",
        "/api/super", "/api/command-center"})
public class CommandCenterController {
    private final CommandCenterPresentation presentation;
    private final HomeStreamPresentation stream;
    private final PageAccess access;
    private final ParameterPageAccess parameterAccess;

    public CommandCenterController(CommandCenterPresentation presentation, HomeStreamPresentation stream,
                                   PageAccess access, ParameterPageAccess parameterAccess) {
        this.presentation = presentation;
        this.stream = stream;
        this.access = access;
        this.parameterAccess = parameterAccess;
    }

    /**
     * 查询指定系统的实时状态、四台动力设备及八路传感器读数，供首页展示。
     * <p>请求：GET /api/command-center/home。</p>
     *
     * @param query 需要查看实时数据的系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 系统状态、四台动力设备及八路传感器的最新实时视图
     */
    @GetMapping("/home")
    public Result<HomeSnapshot> home(@Valid @ModelAttribute SystemQuery query, Authentication auth,
            @RequestParam(value = "stallProbe", required = false) String stallProbe) {
        var snapshot = presentation.homeSnapshot(query.getSystemCode(), auth);
        HomeStallDiagnostics.record(stallProbe, snapshot);
        return Result.success(snapshot);
    }

    /**
     * 持续推送指定系统的完整实时视图，供首页实时刷新。
     * <p>请求：GET /api/command-center/home/stream。</p>
     *
     * @param query 需要订阅实时视图的系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 持续输出完整实时视图的服务端事件流连接
     */
    @GetMapping(value = "/home/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter homeStream(@Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return stream.subscribe(query.getSystemCode(), auth);
    }

    /**
     * 申请向指定系统的PLC下发远程急停并返回操作回执，现场停止状态需另行确认。
     * <p>请求：POST /api/command-center/emergency-stop。</p>
     *
     * @param request 系统编号、幂等请求号及远程急停申请信息
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 急停操作回执；是否已停止须结合现场反馈判断
     */
    @PostMapping("/emergency-stop")
    public ResponseEntity<Result<CommandReceipt>> emergencyStop(
            @Valid @RequestBody EmergencyStopRequest request, Authentication auth) {
        return presentation.emergencyStop(request, auth);
    }

    /**
     * 按操作编号查询远程命令或配置保存操作的处理状态与回执。
     * <p>请求：GET /api/command-center/commands/{commandCode}。</p>
     *
     * @param commandCode 需要查询的操作编号
     * @param query 操作所属系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 指定操作的当前处理状态、反馈信息和时间
     */
    @GetMapping("/commands/{commandCode}")
    public Result<CommandReceipt> command(@PathVariable String commandCode,
            @Valid @ModelAttribute SystemQuery query, Authentication auth) {
        return Result.success(presentation.command(query.getSystemCode(), commandCode, auth));
    }

    /** 首次响应丢失时按原申请号查询，无发送副作用。 */
    @GetMapping("/commands/by-request/{requestId}")
    public Result<CommandReceipt> commandByRequest(@PathVariable String requestId,
            @Valid @ModelAttribute SystemQuery query, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        boolean readParameterEvidence = token != null && !token.isBlank();
        if (readParameterEvidence) {
            var context = access.resolve(query.getSystemCode(), null, RolePermissionService.WRITE_RUN_PARAMETERS, auth).context();
            parameterAccess.require(context.deviceId(), auth, token);
        }
        return Result.success(presentation.commandByRequest(query.getSystemCode(), requestId, auth, readParameterEvidence));
    }

    /**
     * 查询一台动力设备的实时读数、参数和阈值版本，以及当日运行统计。
     * <p>请求：GET /api/command-center/winch/detail。</p>
     *
     * @param query 系统编号及动力设备公开编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 单机实时数据、已保存和已生效配置，以及当日运行统计
     */
    @GetMapping("/winch/detail")
    public Result<WinchDetailResponse> winchDetail(@Valid @ModelAttribute WinchQuery query, Authentication auth) {
        return Result.success(presentation.winchDetail(query, auth));
    }

    /**
     * 按单次运行或日、月、季度、半年、年查看动力设备的高度对比曲线及周期次数。
     * <p>请求：GET /api/command-center/winch/tension/trend。</p>
     *
     * @param query 系统及动力设备编号、运行或周期选择、高度和时间筛选条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 按统一高度对齐的曲线、统计次数和参与样本信息
     */
    @GetMapping("/winch/tension/trend")
    public ResponseEntity<Result<WinchTrendResponse>> winchTrend(@Valid @ModelAttribute WinchTrendQuery query, Authentication auth) {
        var trend=presentation.winchTrend(query,auth);
        var result=Result.success(trend);
        if (trend.units().stream().anyMatch(unit->"STATISTICS_PENDING".equals(unit.emptyReason())))
            return ResponseEntity.accepted().header("Retry-After","5").body(result);
        return ResponseEntity.ok(result);
    }

    /** 查询详情所选来源已发布的日、月或年平均曲线。 */
    @GetMapping("/winch/tension/average-comparison")
    public Result<WinchAverageResponse> winchAverages(@Valid @ModelAttribute WinchAverageQuery query, Authentication auth,
            @RequestHeader(value="X-Request-Id",required=false) String requestedId,
            jakarta.servlet.http.HttpServletResponse response) {
        String requestId=requestedId!=null && requestedId.matches("[A-Za-z0-9._:-]{1,80}")
                ?requestedId:java.util.UUID.randomUUID().toString();
        response.setHeader("X-Request-Id",requestId);
        return Result.success(presentation.winchAverages(query,auth,requestId));
    }

    /**
     * 保存本台动力设备两路传感器的阈值及平台版本，当前不自动下发PLC。
     * <p>请求：PUT /api/command-center/winch/tension-thresholds。</p>
     *
     * @param request 系统和动力设备编号、幂等请求号、预期版本及两路传感器阈值
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 阈值保存状态、保存版本及操作编号
     */
    @PutMapping("/winch/tension-thresholds")
    public Result<ThresholdApplyResponse> updateThresholds(
            @Valid @RequestBody ThresholdUpdateRequest request, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        var ctx = access.resolve(request.systemCode(), request.requestId(), "device:write", auth).context();
        parameterAccess.require(ctx.deviceId(), auth, token);
        throw new com.company.project.domain.exception.PageApiException(409, "THRESHOLD_SETTINGS_MOVED",
                "请在参数设置页维护拉力上下限");
    }

    /**
     * 查询拉力或速度的历史变化，并与其他时段、上一轮或历史平均数据进行比较。
     * <p>请求：GET /api/command-center/archive。</p>
     *
     * @param query 系统和设备选择、统计指标、时间区间及比较方式
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 历史趋势、区间比较或高度对比数据
     */
    @GetMapping("/archive")
    public Result<ArchiveResponse> archive(@Valid @ModelAttribute ArchiveQuery query, Authentication auth) {
        return Result.success(presentation.archive(query, auth));
    }

    /**
     * 按开始时间及运行结果分页查询系统M106整轮历史记录。
     * <p>请求：GET /api/command-center/history/list。</p>
     *
     * @param query 系统编号、开始时间范围、运行结果和分页条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return M106运行记录列表、结果、总条数及分页信息
     */
    @GetMapping("/history/list")
    public Result<RunListResponse> historyList(@Valid @ModelAttribute RunListQuery query, Authentication auth) {
        return Result.success(presentation.historyList(query, auth));
    }

    /**
     * 查询一轮运行的摘要、各动力设备高度曲线和关联异常事件，支持分批读取。
     * <p>请求：GET /api/command-center/history/detail。</p>
     *
     * @param query 系统及运行编号、详情视图、设备和采样分页条件
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 单轮运行摘要、各设备曲线、采样分页和关联事件
     */
    @GetMapping("/history/detail")
    public Result<RunDetailResponse> historyDetail(@Valid @ModelAttribute RunDetailQuery query, Authentication auth) {
        return Result.success(presentation.historyDetail(query, auth));
    }

    /**
     * 按历史记录和采样键查询同一保存批次各动力设备的高度、速度与拉力。
     * <p>请求：GET /api/command-center/history/point。</p>
     *
     * @param query 系统编号、运行编号及保存批次的采样键
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 同一保存批次各动力设备和传感器的读数
     */
    @GetMapping("/history/point")
    public Result<SamplePointResponse> historyPoint(@Valid @ModelAttribute SamplePointQuery query, Authentication auth) {
        return Result.success(presentation.historyPoint(query, auth));
    }

    /**
     * 读取系统运行参数的平台保存值、现场已确认生效值及各自版本。
     * <p>请求：GET /api/command-center/parameter-settings。</p>
     *
     * @param query 需要读取参数的系统编号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 平台保存值、现场已确认生效值、各自版本及操作状态
     */
    @GetMapping("/parameter-settings")
    public Result<ParameterSettingsResponse> parameterSettings(@Valid @ModelAttribute SystemQuery query, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        parameterAccess.require(access.resolve(query.getSystemCode(), null, "device:read", auth).context().deviceId(), auth, token);
        return Result.success(presentation.parameterSettings(query.getSystemCode(), auth));
    }

    /** 校验设置密码，签发当前账号和系统专用的临时解锁令牌。 */
    @PostMapping("/parameter-settings/unlock")
    public Result<java.util.Map<String, String>> unlockParameters(@Valid @RequestBody ParameterUnlockRequest request, Authentication auth) {
        var resolved = access.resolve(request.systemCode(), null, "device:read", auth);
        return Result.success(java.util.Map.of("accessToken", parameterAccess.unlock(
                resolved.context().deviceId(), auth.getName(), request.password())));
    }

    /** 修改当前系统的设置密码，原解锁令牌随即失效。 */
    @PutMapping("/parameter-settings/password")
    public Result<Boolean> changeParameterPassword(@Valid @RequestBody ParameterPasswordRequest request, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        var resolved = access.resolve(request.systemCode(), null, "device:write", auth);
        parameterAccess.changePassword(resolved.context().deviceId(), auth, token, request.password());
        return Result.success(true);
    }

    /**
     * 保存系统启动时间、运行间隔和设定速度，并提交参数下发任务，返回保存及现场确认状态。
     * <p>请求：PUT /api/command-center/parameter-settings。</p>
     *
     * @param request 系统编号、幂等请求号、预期版本、启动时刻、间隔分钟数和速度
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 保存版本、已确认生效版本及下发处理状态；保存成功不等于现场已生效
     */
    @PutMapping("/parameter-settings")
    public ResponseEntity<Result<ParameterSettingsResponse>> updateParameters(
            @Valid @RequestBody ParameterUpdateRequest request, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        parameterAccess.require(access.resolve(request.systemCode(),request.requestId(),
                RolePermissionService.WRITE_RUN_PARAMETERS,auth).context().deviceId(),auth,token);
        return presentation.updateParameters(request,auth);
    }
}
