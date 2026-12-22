package com.company.project.presentation.web;

import com.company.project.dto.cleaning.*;
import com.company.project.domain.AccountRoles;
import com.company.project.domain.bo.*;
import com.company.project.domain.param.cleaning.*;
import com.company.project.vo.cleaning.*;
import com.company.project.service.UserService;
import com.company.project.security.RolePermissionService;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import java.time.LocalTime;
import java.util.Optional;

/** 用户侧 DTO/Param/VO 转换集中在表示层，Controller 和大厅不逐字段搬运。 */
@Component
public class CleaningWebConverter {
    private final UserService users;
    private final RolePermissionService permissions;
    public CleaningWebConverter(UserService users, RolePermissionService permissions) {
        this.users = users; this.permissions = permissions;
    }
    /** 从认证账号和当前权限创建业务上下文，设备编号和请求号来自本次访问。 */
    public CleaningOperationContext context(String deviceId, String requestId, Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getName()))
            throw new AuthenticationCredentialsNotFoundException("请先登录");
        // 每次读取实际账号状态，禁用用户或变更权限后不能沿用 JWT 中的旧角色。
        var user = users.findSessionAccountByUsername(authentication.getName());
        String role = user == null ? null : AccountRoles.canonical(user.role());
        if (role == null || !Integer.valueOf(1).equals(user.enabled()))
            throw new AccessDeniedException("账号不可用，请联系管理员");
        // 长连接只在最初认证的角色下继续有效。角色变化后客户端需重新建立订阅。
        var authorities = authentication.getAuthorities();
        if (authorities.stream().anyMatch(authority -> authority.getAuthority().startsWith("ROLE_"))
                && authorities.stream().noneMatch(authority -> ("ROLE_" + role).equals(authority.getAuthority())))
            throw new AccessDeniedException("账号角色已变化，请重新进入系统");
        return new CleaningOperationContext(requestId, deviceId, user.username(), permissions.getPermissions(role));
    }
    public EmergencyStopParam emergency(String deviceId, EmergencyStopDto dto, Authentication auth) {
        if (dto.reason() != null && dto.reason().length() > 512) throw new IllegalArgumentException("急停说明过长");
        return new EmergencyStopParam(context(deviceId,dto.requestId(),auth),dto.reason(),dto.clientRealtimeState());
    }
    /** 兼容接口要求完整的三项参数和预期版本，业务校验由清洗服务完成。 */
    public SettingsUpdateParam settings(String deviceId, SettingsUpdateDto dto, Authentication auth) {
        if (dto.settings() == null || dto.expectedVersion() == null)
            throw new IllegalArgumentException("缺少配置或当前版本");
        var value = dto.settings();
        if (value.startTime()==null || !value.startTime().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))
            throw new IllegalArgumentException("启动时间格式应为 HH:mm");
        LocalTime time=LocalTime.parse(value.startTime());
        return new SettingsUpdateParam(context(deviceId, dto.requestId(), auth), dto.expectedVersion(),
                new CleaningSettingsBo(time, value.intervalSeconds(), value.groupSpeedMetersPerMinute(),
                        value.topDwellSeconds(), value.downSpeedMetersPerMinute()));
    }
    public CleaningCommandVo commandVo(CleaningCommandStatusBo bo) {
        return new CleaningCommandVo(bo.requestId(), bo.commandId(), bo.deviceId(),
                bo.type(), bo.state().name(), bo.code(), bo.message(), bo.createdAt(), bo.expiresAt(),
                bo.updatedAt());
    }
    public CleaningSettingsVo settingsVo(CleaningSettingsViewBo bo) {
        var s = bo.settings();
        return new CleaningSettingsVo(bo.deviceId(), bo.state(), bo.version(), s == null ? null :
                new CleaningSettingsVo.SettingsVo(s.startTime().toString(), s.intervalSeconds(),
                        s.groupSpeedMetersPerMinute(),s.topDwellSeconds(),s.downSpeedMetersPerMinute()));
    }
    /** 有无采集快照分别生成响应，读数及有效性沿用业务快照。 */
    public CleaningRealtimeVo realtimeVo(String deviceId, Optional<TelemetrySample> sample) {
        if (sample.isEmpty()) return new CleaningRealtimeVo(deviceId, false, "尚未取得设备实时数据", null);
        var s = sample.get();
        var status = s.status();
        var display = status == null ? null : status.systemStatus().forDisplay();
        var statusVo = display == null ? null : new CleaningRealtimeVo.StatusVo(display.name(),
                display.textZh(), status.online(), status.statusValid(), status.emergencyActive(),
                status.faultCode(), status.direction());
        return new CleaningRealtimeVo(deviceId, true, "已取得设备实时数据", new CleaningRealtimeVo.DataVo(
                s.sequence(), s.sampledAt(), null, s.groupAverageSpeed(),
                s.groupAverageHeight(), s.heightSpread(),
                s.ropes().stream().map(r -> new CleaningRealtimeVo.RopeVo(r.ropeId(), r.sensorId(), r.winchId(),
                        r.valid() ? r.displayTensionKg() : null, r.valid())).toList(),
                s.winches().stream().map(w -> {
                    String winchStatus = displayStatusCode(w.status());
                    return new CleaningRealtimeVo.WinchVo(w.winchId(), w.heightMeters(), w.speed(),
                            null, w.online(), w.running(), w.faultCode(), w.torqueValid() ? w.displayTorqueKg() : null,
                            w.torqueValid(), w.heightValid(), w.speedValid(), winchStatus, statusText(winchStatus),
                            w.direction(), w.validTensionCount());
                }).toList(),
                statusVo, s.ringHeightMeters(), s.heightValid(), s.validTensionCount(),
                s.validSpeedCount(), s.groupSpeedMetersPerMinute(), "kg", "m/min", "m"));
    }
    static String displayStatusCode(String status) {
        if (SystemRealtimeStatusBo.Status.TOP_WAIT.name().equals(status)) return "STANDBY";
        var resetting = SystemRealtimeStatusBo.Status.RESETTING;
        return resetting.name().equals(status) ? resetting.forDisplay().name() : status;
    }

    private static String statusText(String status) {
        if (status == null) return "状态未确认";
        return switch (status) {
            case "STANDBY" -> "待机"; case "RUNNING" -> "运行"; case "MAINTENANCE" -> "检修";
            case "FAULT" -> "故障"; case "OFFLINE" -> "离线"; default -> "状态未确认";
        };
    }
    public CleaningStatisticsVo statisticsVo(com.company.project.domain.bo.statistics.CleaningStatisticsBo source) {
        return new CleaningStatisticsVo(source.deviceId(),source.scope(),source.acceptedSamples(),source.firstSampleAt(),
                source.lastSampleAt(),source.metrics().stream().map(m->new CleaningStatisticsVo.MetricVo(m.metric(),m.targetId(),
                m.unit(),m.validSamples(),m.minimum(),m.maximum(),m.sampleAverage())).toList());
    }
}
