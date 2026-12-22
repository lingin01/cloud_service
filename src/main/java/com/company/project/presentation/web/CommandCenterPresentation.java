package com.company.project.presentation.web;

import com.company.project.domain.Result;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.StoredSettingsBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.EmergencyStopParam;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.service.CleaningLobbyService;
import com.company.project.security.RolePermissionService;
import com.company.project.vo.page.PageResponses.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 适配命令中心页面的查询、操作和回执，系统访问与业务处理经清洗大厅。 */
@Component
public class CommandCenterPresentation {
    private final CleaningLobbyService lobby;
    private final PageAccess access;
    private final PageSnapshotConverter snapshots;
    private final HistoryPageQueries historyQueries;
    private final WinchAveragePageQueries winchAverages;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.repository.device.DeviceManager deviceManager;

    public CommandCenterPresentation(CleaningLobbyService lobby, PageAccess access, PageSnapshotConverter snapshots) {
        this.lobby = lobby;
        this.access = access;
        this.snapshots = snapshots;
        this.historyQueries=new HistoryPageQueries(lobby,access);
        this.winchAverages=new WinchAveragePageQueries(access);
    }

    /** 经系统访问校验读取最新快照，与首页推送使用同一入口。 */
    public HomeSnapshot homeSnapshot(String systemCode, Authentication auth) {

        ////查询最近一次实时快照。
        var resolved = access.resolve(systemCode, null, "device:read", auth);

        var snapshot = snapshots.home(resolved.system(), lobby.queryRealtime(resolved.context()),
                lobby.lastMeasuredHeights(resolved.context()));
        var view = snapshot.toBuilder();
        lobby.nextStartTime(resolved.context()).ifPresent(reading -> {
            var scheduled = reading.scheduledFor();
            view.nextStartTime(scheduled.toLocalTime().toString()).nextStartDate(reading.dateConfirmed() ? scheduled.toLocalDate().toString() : null)
                    .nextStartTimeRetained(reading.retained() || !Boolean.TRUE.equals(snapshot.online()));
        });
        lobby.savedStartTime(resolved.context())
                .or(() -> deviceManager == null ? java.util.Optional.empty()
                        : deviceManager.appliedStartTime(resolved.context().deviceId()))
                .ifPresent(time -> view.startTime(time.withSecond(0).withNano(0).toString()));
        return view.build();
    }

    /** 将急停命令状态映射为 HTTP 受理、拒绝或服务不可用。 */
    public ResponseEntity<Result<CommandReceipt>> emergencyStop(EmergencyStopRequest request, Authentication auth) {
        var resolved=access.resolve(request.systemCode(),request.requestId(),RolePermissionService.REQUEST_EMERGENCY_STOP,auth);
        var result=lobby.emergencyStop(new EmergencyStopParam(resolved.context(),request.reason(),request.clientRealtimeState()));
        int status=switch(result.state()) {
            case CREATED, QUEUED -> 202;
            case REJECTED -> "SEND_QUEUE_FULL".equals(result.code())?429:409;
            case BLOCKED -> 503;
            default -> 200;
        };
        var response=receipt(request.systemCode(),result);
        return ResponseEntity.status(status).body(status<400?Result.success(response):new Result<>(status,result.message(),response));
    }

    public CommandReceipt command(String systemCode, String commandCode, Authentication auth) {
        var resolved = access.resolve(systemCode, null, "device:read", auth);
        var command = lobby.queryOperationByCommandCode(resolved.context(), commandCode)
                .orElseThrow(() -> new PageApiException(404, "COMMAND_NOT_FOUND", "该系统中不存在此命令"));
        return receipt(systemCode, command);
    }

    public CommandReceipt commandByRequest(String systemCode,String requestId,Authentication auth, boolean includeParameterReadback) {
        if (!requestId.matches("[A-Za-z0-9._-]{1,128}"))
            throw new PageApiException(400,"INVALID_REQUEST_ID","操作请求编号格式不正确");
        var resolved=access.resolve(systemCode,null,"device:read",auth);
        var command=lobby.queryOperation(resolved.context(),requestId)
                .orElseThrow(()->new PageApiException(404,"COMMAND_NOT_FOUND","该系统中不存在此操作请求"));
        return receipt(systemCode,command,includeParameterReadback);
    }

    /** 回执阶段区分已受理、待确认和现场反馈已确认。 */
    private CommandReceipt receipt(String systemCode, CleaningCommandStatusBo command) {
        return receipt(systemCode, command, false);
    }

    private CommandReceipt receipt(String systemCode, CleaningCommandStatusBo command, boolean includeParameterReadback) {
        boolean emergency="emergency_stop".equals(command.type());
        boolean parameters="update_cleaning_parameters".equals(command.type());
        String code=command.code()==null?"":command.code();
        boolean confirmed=Set.of("PLC_EMERGENCY_WRITE_READBACK_CONFIRMED","PLC_EMERGENCY_STOP_OBSERVED",
                "PLC_EMERGENCY_STOP_CONFIRMED","PLC_EMERGENCY_STOP_CONFIRMED_NO_WRITE_REPLY","PLC_SETTINGS_READBACK_CONFIRMED").contains(code);
        boolean acknowledged=command.transport()!=null ? command.transport().acknowledged() : Set.of("PLC_EMERGENCY_WRITE_CONFIRMED", "PLC_SETTINGS_WRITTEN_STORAGE_PENDING").contains(code);
        boolean sent=command.transport()!=null ? command.transport().sent() : acknowledged || confirmed || Set.of("PLC_EMERGENCY_SENT_NO_REPLY", "PLC_WRITE_UNCONFIRMED").contains(code);
        boolean notSent=!sent && (command.transport()!=null || command.state()==CleaningCommandStatusBo.State.BLOCKED
                || command.state()==CleaningCommandStatusBo.State.REJECTED);
        String phase=confirmed?"FEEDBACK_CONFIRMED":notSent?"NOT_SENT":acknowledged?"WRITE_CONFIRMED":sent?"SENT":
                switch(command.state()) {
                    case CREATED -> "ACCEPTED";
                    case QUEUED -> "QUEUED";
                    default -> "OUTCOME_UNKNOWN";
                };
        var transport=command.transport();
        var plan=transport==null?null:transport.parameterWrites();
        var evidence=includeParameterReadback&&parameters?command.parameterFeedback():null;
        ParameterReadback readback=evidence==null?null:new ParameterReadback(evidence.sampledAt(),
                evidence.quality()!=null?evidence.quality():evidence.readings().size()==8
                        && evidence.readings().stream().allMatch(r -> "GOOD".equals(r.quality()))?"GOOD":"INCOMPLETE");
        String operationStatus=command.awaitingParameterReadback()?"AWAITING_READBACK":command.state().name();
        return new CommandReceipt(systemCode, command.requestId(), command.commandId(), operationStatus,
                phase, sent, acknowledged, !emergency && confirmed, command.message(), command.createdAt(), command.updatedAt(),
                command.code(), confirmed,parameters&&transport!=null?transport.confirmedWrites():null,
                parameters&&plan!=null?plan.writes().size():null,readback,
                parameters&&transport!=null&&transport.parameterDispatchConfirmed(),
                parameters&&transport!=null&&transport.parameterDispatchBlocked());
    }

    /** 合并单机当前状态、参数、阈值及北京时间当日的运行统计。 */
    public WinchDetailResponse winchDetail(WinchQuery query, Authentication auth) {
        var resolved=access.resolve(query.getSystemCode(),null,"device:read",auth);
        var configured=access.winch(resolved.system(),query.getWinchCode());
        var settings=lobby.storedSettings(resolved.context());
        var displaySettings=settings==null?null:settings.applied()!=null && settings.applied().groupSpeedMetersPerMinute()!=null?settings.applied()
                :settings.saved()!=null?settings.saved():CleaningSettingsBo.defaults();
        var latest=lobby.queryRealtime(resolved.context());
        var home=snapshots.detailSnapshot(resolved.system(),latest,lobby.lastMeasuredHeights(resolved.context()));
        var winch=home.winches().stream().filter(w->w.winchCode().equals(query.getWinchCode())).findFirst().orElseThrow();
        var reader=winchDetailHistory(resolved);
        var today=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var start=today.atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant();
        var end=today.plusDays(1).atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant();
        var runtime=reader==null?null:reader.runtimeSummary(configured.winchId(),start,end);
        boolean workReady = runtime != null && runtime.hasWorkEvidence();
        return WinchDetailResponse.builder().systemCode(query.getSystemCode()).winch(winch)
                .maintenanceAt(reader==null?null:reader.lastMaintenanceAt(configured.winchId()).orElse(null))
                .sensors(home.sensors().stream().filter(s->query.getWinchCode().equals(s.winchCode())).toList()).currentHeight(winch.currentHeight())
                .currentMode(PageSnapshotConverter.operationMode(latest.orElse(null)))
                .setSpeedMPerMinute(displaySettings==null?null:displaySettings.groupSpeedMetersPerMinute())
                .configurationVersion(settings==null||settings.appliedVersion()==null?null:settings.appliedVersion().toString())
                .todayCompletedCount(runtime==null?null:Long.valueOf(runtime.todayCompletedCount())).countBasis("M106_STARTED_DAY")
                .countText("按本轮开始日统计").runningHours(!workReady?null:java.math.BigDecimal.valueOf(runtime.motionMillis())
                        .divide(java.math.BigDecimal.valueOf(3600000),4,java.math.RoundingMode.HALF_UP))
                .motionCoverage(workReady?"CONFIRMED_SYSTEM_WORK_INTERVALS":"NO_CONFIRMED_SYSTEM_WORK_EVIDENCE")
                .torqueForce(new Measurement(winch.torqueForce(),"kg","电机等效拉力",null,null))
                .thresholdSettings(thresholdSettings(lobby.thresholds(resolved.context(),configured.winchId())))
                .statisticsState(workReady?"READY":"NOT_BUILT").notices(home.notices())
                .updatedAt(home.updatedAt()).asOf(Instant.now()).build();
    }

    private static ThresholdSettings thresholdSettings(com.company.project.domain.bo.StoredThresholdsBo stored) {
        if (stored==null) return null;
        return new ThresholdSettings(Long.toString(stored.savedVersion()),thresholdValues(stored.saved()),
                stored.appliedVersion()==null?null:stored.appliedVersion().toString(),
                stored.appliedVersion()==null?null:thresholdValues(stored.applied()),
                stored.state(),stored.commandCode(),null,"kg");
    }

    private static List<Threshold> thresholdValues(List<com.company.project.domain.bo.StoredThresholdsBo.Value> values) {
        return values.stream().map(v->new Threshold(v.sensorCode(),v.alarmThresholdKg(),v.safetyValueKg())).toList();
    }

    /** 历史未启用或正在恢复时，详情仍返回已授权设备的实时信息。 */
    private HistoryReader winchDetailHistory(PageAccess.Resolved resolved) {
        try {
            return lobby.history(resolved.context());
        } catch (PageApiException failure) {
            if (Set.of("HISTORY_NOT_READY", "HISTORY_RECOVERING").contains(failure.errorCode())) return null;
            throw failure;
        }
    }

    public WinchTrendResponse winchTrend(WinchTrendQuery query, Authentication auth) {
        return historyQueries.trend(query,auth);
    }

    public WinchAverageResponse winchAverages(WinchAverageQuery query, Authentication auth, String requestId) {
        return winchAverages.query(query,auth,requestId);
    }

    public ArchiveResponse archive(ArchiveQuery query, Authentication auth) {
        return new ArchivePageQueries(lobby,access).query(query,auth);
    }

    public RunListResponse historyList(RunListQuery query, Authentication auth) {
        return historyQueries.list(query,auth);
    }

    public RunDetailResponse historyDetail(RunDetailQuery query, Authentication auth) {
        return historyQueries.detail(query,auth);
    }

    public SamplePointResponse historyPoint(SamplePointQuery query, Authentication auth) {
        return historyQueries.point(query,auth);
    }

    /** 读取平台保存值和 PLC 生效值，同时返回当前编辑限制。 */
    public ParameterSettingsResponse parameterSettings(String systemCode, Authentication auth) {
        var resolved=access.resolve(systemCode,null,RolePermissionService.WRITE_RUN_PARAMETERS,auth);
        var stored=readSettings(resolved);
        return settingsResponse(systemCode,resolved.context().deviceId(),stored,
                lobby.parameterEditBlockedReason(resolved.context()),null);
    }

    /** 解析版本并把页面分钟转换成业务秒，再交给大厅保存和下发。 */
    public ResponseEntity<Result<ParameterSettingsResponse>> updateParameters(ParameterUpdateRequest request, Authentication auth) {
        var resolved=access.resolve(request.systemCode(),request.requestId(),RolePermissionService.WRITE_RUN_PARAMETERS,auth);
        long version;
        try {version=Long.parseLong(request.expectedVersion());}
        catch(NumberFormatException invalid){throw new PageApiException(400,"INVALID_VERSION","配置版本格式无效");}
        var value=new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.parse(request.startTime()),
                Math.multiplyExact(request.intervalMinutes().longValue(),60L),request.speedMPerMinute(),
                request.effectiveTopDwellSeconds(),request.downSpeedMPerMinute());
        try {
            var result=request.expectedObservedVersion()==null ? lobby.saveSettings(resolved.context(),version,value)
                    : lobby.saveSettings(new com.company.project.domain.param.cleaning.SettingsUpdateParam(
                            resolved.context(),version,value,request.expectedObservedVersion()));
            if(result==null)throw unavailableSettings();
            var command=result.receipt();
            String code=command==null?null:command.code();
            int http=command==null?200:switch(command.state()) {
                case REJECTED -> "SEND_QUEUE_FULL".equals(code)?429:409;
                case BLOCKED -> 503;
                default -> 200;
            };
            var response=settingsResponse(request.systemCode(),resolved.context().deviceId(),result,
                    lobby.parameterEditBlockedReason(resolved.context()),http>=400?code:null);
            return ResponseEntity.status(http).body(http<400?Result.success(response):new Result<>(http,response.message(),response));
        } catch (org.springframework.dao.OptimisticLockingFailureException conflict) {
            var current=readSettings(resolved);
            String message=switch (java.util.Objects.toString(conflict.getMessage(),"")) {
                case "现场参数已变化，请核对最新读数后再提交" -> "现场参数已变化，请核对最新读数后再提交";
                case "已有运行参数保存正在等待现场确认" -> "已有运行参数保存正在等待现场确认";
                default -> "配置已被修改，请核对最新保存值";
            };
            var settings=new StoredSettingsBo(current.savedVersion(),current.saved(),current.appliedVersion(),
                    current.applied(),current.state(),message,request.requestId(),null,null,current.observations());
            var response=settingsResponse(request.systemCode(),resolved.context().deviceId(),settings,
                    lobby.parameterEditBlockedReason(resolved.context()),"CONFIGURATION_VERSION_CONFLICT");
            return ResponseEntity.status(409).body(new Result<>(409,message,response));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw unavailableSettings();
        }
    }

    private StoredSettingsBo readSettings(PageAccess.Resolved resolved) {
        try {
            var stored=lobby.storedSettings(resolved.context());
            if (stored==null) throw unavailableSettings();
            return stored;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            throw unavailableSettings();
        }
    }

    private PageApiException unavailableSettings() {
        return new PageApiException(503,"PARAMETER_SETTINGS_UNCONFIRMED","当前系统已保存的运行参数暂时无法确认，请稍后重新读取。");
    }

    private ParameterSettingsResponse settingsResponse(String systemCode,String deviceId,
            StoredSettingsBo stored,String writeBlockedReason,String errorCode) {
        if (deviceManager!=null)
            stored=deviceManager.displaySettings(deviceId,stored,java.time.Instant.now()).orElse(stored);
        var saved=stored.saved();var applied=stored.applied();
        Settings savedView=settingsView(saved);
        Settings appliedView=settingsView(applied);
        var observations = new java.util.LinkedHashMap<String, StoredSettingsBo.Observation>();
        stored.observations().forEach((key, evidence) -> observations.put(switch (key) {
            case "intervalSeconds" -> "intervalMinutes";
            case "groupSpeedMetersPerMinute" -> "speedMPerMinute";
            case "downSpeedMetersPerMinute" -> "downSpeedMPerMinute";
            default -> key;
        }, evidence));
        var operation=stored.receipt();
        String state=stored.state()==null?"NOT_READY":stored.state();
        String apply=operation==null?state:switch (operation.state()) {
            case CREATED, QUEUED -> "PENDING";
            case UNCONFIRMED -> operation.awaitingParameterReadback()?"PENDING":"UNCONFIRMED";
            case REJECTED, BLOCKED, FAILED -> "FAILED";
            case SUCCEEDED -> state;
        };
        return ParameterSettingsResponse.builder().systemCode(systemCode).savedVersion(saved==null?null:Long.toString(stored.savedVersion()))
                .fullParameterSubmission("plc-001".equals(deviceId) || deviceManager!=null && deviceManager.activeDevice(deviceId)
                        .map(device -> device.getParameterCommit()!=null).orElse(false))
                .topDwellMapped(deviceManager != null && deviceManager.topDwellMapped(systemCode,deviceId))
                .topDwellReadbackQuality(deviceManager == null ? "MISSING" : deviceManager.topDwellReadbackQuality(deviceId))
                .savedSettings(savedView).appliedVersion(stored.appliedVersion()==null?null:stored.appliedVersion().toString())
                .appliedSettings(appliedView).appliedObservations(observations).startTime(savedView==null?null:savedView.startTime())
                .intervalMinutes(savedView==null?null:savedView.intervalMinutes()).speedMPerMinute(savedView==null?null:savedView.speedMPerMinute())
                .requestId(stored.requestId()).commandCode(stored.commandCode())
                .applyStatus(apply).message(operation==null?stored.message():operation.message())
                .observedVersion(CleaningSettingsBo.observedVersion(applied))
                .canEdit(true).canAttemptWrite(saved!=null && writeBlockedReason==null)
                .writeBlockedReason(saved==null ? "尚未确认上次成功保存的运行参数" : writeBlockedReason)
                .errorCode(errorCode).receipt(operation==null?null:receipt(systemCode,operation,true)).asOf(Instant.now()).build();
    }

    private static Settings settingsView(CleaningSettingsBo value) {
        if (value==null) return null;
        return new Settings(value.startTime()==null?null:value.startTime().withSecond(0).withNano(0).toString(),
                value.intervalSeconds()==null?null:Math.toIntExact(value.intervalSeconds()/60),
                value.groupSpeedMetersPerMinute(),value.topDwellSeconds(),value.downSpeedMetersPerMinute());
    }

    /** 校验传感器范围，提交平台阈值及保存版本。 */
    public ThresholdApplyResponse updateThresholds(ThresholdUpdateRequest request, Authentication auth) {
        var resolved = access.resolve(request.systemCode(), request.requestId(), "device:write", auth);
        var winch = access.winch(resolved.system(), request.winchCode());
        Set<String> configured = winch.sensors().stream().map(s -> s.sensorCode()).collect(Collectors.toSet());
        Set<String> requested = request.thresholds().stream().map(ThresholdValue::sensorCode).collect(Collectors.toSet());
        if (!configured.equals(requested)) throw new PageApiException(400, "SENSOR_MISMATCH", "必须提交该设备配置的两路传感器阈值");
        long version;
        try {version=Long.parseLong(request.expectedVersion());}catch(NumberFormatException invalid){throw new PageApiException(400,"INVALID_VERSION","阈值版本无效");}
        // 写请求沿用吨；数据库及所有响应中的阈值使用公斤。
        var values=request.thresholds().stream().map(v->new com.company.project.domain.bo.StoredThresholdsBo.Value(v.sensorCode(),
                v.alarmThreshold().movePointRight(3),v.safetyValue().movePointRight(3))).toList();
        var saved=lobby.saveThresholds(resolved.context(),winch.winchId(),version,values);
        if(saved==null)throw new PageApiException(503,"THRESHOLD_MAPPING_NOT_READY","阈值存储尚未启用");
        return new ThresholdApplyResponse(request.systemCode(),request.winchCode(),request.requestId(),saved.commandCode(),"SAVED",
                Long.toString(saved.savedVersion()),saved.appliedVersion()==null?null:saved.appliedVersion().toString(),
                saved.appliedVersion()==null?null:thresholdValues(saved.applied()),
                saved.appliedVersion()==null?"UNCONFIRMED":"LAST_CONFIRMED","平台已保存，现场点位未配置时不下发",false,"kg");
    }

    private void requireWinch(WinchQuery query, Authentication auth) {
        var resolved = access.resolve(query.getSystemCode(), null, "device:read", auth);
        access.winch(resolved.system(), query.getWinchCode());
    }

    private PageApiException historyNotReady() {
        return new PageApiException(503, "HISTORY_NOT_READY", "生产上行记录、曲线及游标查询尚未接通");
    }
}
