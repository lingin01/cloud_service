package com.company.project.service.cleaning;
import com.company.project.domain.bo.*;
import com.company.project.domain.param.cleaning.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
/** 校验清洗操作的业务参数，构造交给命令服务的请求。 */
final class CleaningOperationPlanner {
    /** 空白原因使用默认文案，保证审计始终有急停原因。 */
    CleaningCommand emergencyStop(EmergencyStopParam request) {
        String reason=request.reason()==null || request.reason().isBlank()?"用户急停":request.reason();
        return command(request.context(),"emergency_stop",Map.of("reason",reason));
    }
    /** 校验版本、启动时间、间隔和速度。PLC 编码由命令服务根据点位配置完成。 */
    CleaningCommand updateSettings(SettingsUpdateParam request) {
        var s=request.settings();
        if (request.expectedVersion()<0 || s==null || s.startTime()==null
                || s.intervalSeconds()==null || s.intervalSeconds()<=0)
            throw new IllegalArgumentException("请提供当前配置版本、开始时间及有效运行间隔");
        // 业务对象以秒存间隔，业务上限按分钟定义。
        if (s.intervalSeconds()%60!=0) throw new IllegalArgumentException("运行间隔须为整数分钟");
        if (s.intervalSeconds() > CleaningSettingsBo.MAX_INTERVAL_MINUTES * 60L)
            throw new IllegalArgumentException("运行间隔最多为7天");
        if (s.topDwellSeconds() != null && (s.topDwellSeconds()<60 || s.topDwellSeconds()%60!=0 || s.topDwellSeconds()/60>32767))
            throw new IllegalArgumentException("顶部停留须为 1～32767 整数分钟");
        if ("plc-001".equals(request.context().deviceId()) || s.downSpeedMetersPerMinute()!=null) {
            if (s.topDwellSeconds()==null) throw new IllegalArgumentException("请填写顶部停留时间");
            BigDecimal down=s.downSpeedMetersPerMinute();
            if (down==null || down.compareTo(BigDecimal.ONE)<0 || down.compareTo(BigDecimal.TEN)>0 || down.stripTrailingZeros().scale()>0)
                throw new IllegalArgumentException("下行速度须为 1～10 整数米/分");
        }
        if (s.groupSpeedMetersPerMinute()==null || s.groupSpeedMetersPerMinute().compareTo(BigDecimal.ONE)<0
                || s.groupSpeedMetersPerMinute().compareTo(BigDecimal.TEN)>0 || s.groupSpeedMetersPerMinute().stripTrailingZeros().scale()>0)
            throw new IllegalArgumentException("设定速度须为 1～10 整数米/分");
        // 页面和业务对象约定到分钟，PLC 所需的当天秒数在下发时换算。
        if (s.startTime().getSecond()!=0 || s.startTime().getNano()!=0)
            throw new IllegalArgumentException("启动时间仅支持小时和分钟");
        var parameters = new LinkedHashMap<String,Object>();
        parameters.put("expectedVersion",request.expectedVersion());
        parameters.put("settings",s);
        if (request.expectedObservedVersion()!=null) parameters.put("expectedObservedVersion",request.expectedObservedVersion());
        return command(request.context(),"update_cleaning_parameters",parameters);
    }
    /** 保留客户端请求编号以便识别重试，同时生成平台操作编号和 30 秒有效期。 */
    private CleaningCommand command(CleaningOperationContext context,String type,Map<String,Object> payload) {
        Instant now=Instant.now();
        return new CleaningCommand(UUID.randomUUID().toString(),context.deviceId(),type,payload,now,
                context.requestId(),context.operatorId(),now.plusSeconds(30));
    }
}
