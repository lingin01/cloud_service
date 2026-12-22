package com.company.project.service.lobby;

import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsViewBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.*;
import com.company.project.service.CleaningService;
import com.company.project.service.CleaningLobbyService;
import com.company.project.service.CleaningSafetyService;
import com.company.project.security.RolePermissionService;
import org.springframework.stereotype.Service;
import java.util.Optional;

/** 用户请求先检查权限再委派，设备快照和写应答由内部接入层提交。 */
@Service
public class CleaningLobbyServiceImpl implements CleaningLobbyService {
    private final CleaningService cleaning;
    private final CleaningSafetyService safety;
    private final com.company.project.service.CleaningStatisticsService statistics;

    public CleaningLobbyServiceImpl(CleaningService cleaning, CleaningSafetyService safety, com.company.project.service.CleaningStatisticsService statistics) {
        this.cleaning = cleaning;
        this.safety = safety;
        this.statistics = statistics;
    }

    @Override
    public CleaningCommandStatusBo emergencyStop(EmergencyStopParam request) {
        // 写入前检查操作权限、目标 PLC 和客户端请求编号。
        safety.verifyEmergencyStop(request.context());
        verifySourceAccess(request.context());
        return cleaning.emergencyStop(request);
    }

    @Override
    public CleaningCommandStatusBo updateSettings(SettingsUpdateParam request) {
        safety.verifySettingsChange(request.context());
        verifySourceAccess(request.context());
        return cleaning.updateSettings(request);
    }

    @Override
    public Optional<TelemetrySample> queryRealtime(CleaningOperationContext context) {
        safety.verifyRead(context);
        return cleaning.displaySample(context.deviceId());
    }

    @Override public Optional<com.company.project.domain.bo.plc.NextStartReading> nextStartTime(CleaningOperationContext context) {
        safety.verifyRead(context);
        return cleaning.nextStartTime(context.deviceId());
    }

    @Override public Optional<java.time.LocalTime> savedStartTime(CleaningOperationContext context) {
        safety.verifyRead(context);
        var saved = statistics.runtimeConfiguration(context.deviceId()).get("settingsSaved");
        return saved instanceof com.company.project.domain.bo.CleaningSettingsBo settings
                ? Optional.ofNullable(settings.startTime()) : Optional.empty();
    }

    @Override public java.util.Map<String,com.company.project.domain.bo.LastMeasuredHeight> lastMeasuredHeights(CleaningOperationContext context) {
        safety.verifyRead(context);
        return cleaning.lastMeasuredHeights(context.deviceId());
    }

    @Override
    public CleaningSettingsViewBo querySettings(CleaningOperationContext context) {
        safety.verifyRead(context);
        verifySourceAccess(context);
        return cleaning.settings(context.deviceId());
    }

    @Override
    public Optional<CleaningCommandStatusBo> queryOperation(CleaningOperationContext context, String requestId) {
        safety.verifyRead(context);
        verifySourceAccess(context);
        return cleaning.operation(context.deviceId(), requestId);
    }
    @Override public Optional<CleaningCommandStatusBo> queryOperationByCommandCode(CleaningOperationContext context, String commandCode) {
        safety.verifyRead(context);
        verifySourceAccess(context);
        return cleaning.operationByCommandCode(context.deviceId(), commandCode);
    }

    private void verifySourceAccess(CleaningOperationContext context) {
        var system=cleaning.pageSystems().stream().filter(candidate->candidate.deviceId().equals(context.deviceId())).findFirst()
                .orElseThrow(()->new PageApiException(404,"SYSTEM_NOT_FOUND","未找到该设备所属系统"));
        safety.verifyPageSystem(context,system);
    }
    /** 接收设备接入层已转换的事实，直接进入清洗业务。 */
    @Override public void acceptDeviceSnapshot(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot) {
        cleaning.acceptDeviceSnapshot(snapshot);
    }
    @Override public void acceptRealtimeSnapshot(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot) {
        cleaning.acceptRealtimeSnapshot(snapshot);
    }
    /** 将设备返回的写应答交给清洗业务继续处理。 */
    @Override public void acceptDeviceWriteResult(com.company.project.domain.bo.plc.PlcOperationResultBo result) {
        cleaning.acceptDeviceWriteResult(result);
    }
    @Override public com.company.project.domain.bo.statistics.CleaningStatisticsBo queryStatistics(CleaningOperationContext context) {
        safety.verifyRead(context);
        return statistics.statistics(context.deviceId());
    }
    /** 先检查页面权限，再确认该账号可访问指定系统。 */
    @Override public com.company.project.domain.bo.page.PageSystemBo pageSystem(CleaningOperationContext context,
            String systemCode, String permission) {
        safety.verifyPagePermission(context, permission);
        var system = cleaning.pageSystem(systemCode);
        safety.verifyPageSystem(context, system);
        return system;
    }
    /** 只返回当前账号可访问的系统。 */
    @Override public java.util.List<com.company.project.domain.bo.page.PageSystemBo> pageSystems(CleaningOperationContext context) {
        return cleaning.pageSystems().stream().filter(system -> safety.canReadPageSystem(context, system)).toList();
    }
    @Override public com.company.project.domain.bo.telemetry.HistoryReader history(CleaningOperationContext context) {
        safety.verifyRead(context);return statistics.history(context.deviceId());
    }
    @Override public com.company.project.domain.bo.ExportAccess exports(CleaningOperationContext context) {
        safety.verifyRead(context);return statistics.exports(context);
    }
    @Override public com.company.project.domain.bo.StoredSettingsBo storedSettings(CleaningOperationContext context) {
        safety.verifyRead(context);return statistics.storedSettings(context.deviceId());
    }
    /** 先给出账号权限限制，有写权限时再返回现场待机限制。 */
    @Override public String parameterEditBlockedReason(CleaningOperationContext context) {
        if (!context.permissions().contains(RolePermissionService.WRITE_RUN_PARAMETERS)) {
            safety.verifyRead(context);
            return "当前账号只有查看权限";
        }
        return cleaning.parameterEditBlockedReason(context.deviceId());
    }
    @Override public com.company.project.domain.bo.StoredThresholdsBo thresholds(CleaningOperationContext context,String winchId) {
        safety.verifyRead(context);return statistics.thresholds(context.deviceId(),winchId);
    }
    @Override public com.company.project.domain.bo.StoredThresholdsBo saveThresholds(CleaningOperationContext context,String winchId,long version,
            java.util.List<com.company.project.domain.bo.StoredThresholdsBo.Value> values) {
        safety.verifyPagePermission(context,"device:write");return cleaning.saveStoredThresholds(context,winchId,version,values);
    }
    @Override public com.company.project.domain.bo.StoredSettingsBo saveSettings(CleaningOperationContext context,long version,
            com.company.project.domain.bo.CleaningSettingsBo value) {
        return saveSettings(new SettingsUpdateParam(context,version,value));
    }
    @Override public com.company.project.domain.bo.StoredSettingsBo saveSettings(SettingsUpdateParam request) {
        var context=request.context();
        safety.verifySettingsChange(context);
        verifySourceAccess(context);
        return cleaning.saveStoredSettings(request);
    }
}
