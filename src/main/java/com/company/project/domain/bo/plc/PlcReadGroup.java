package com.company.project.domain.bo.plc;

import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import java.util.Set;

/** 点表读取组，业务路由类别由组固定。 */
public enum PlcReadGroup {
    RUN_STATE(Group.RUNTIME), SENSOR_FORCE(Group.RUNTIME), MOTOR_FORCE(Group.RUNTIME), HEIGHT_SPEED(Group.RUNTIME),
    RUN_PARAMETERS(Group.CONTROL), POSITION_LIMITS(Group.CONTROL), EMERGENCY_FEEDBACK(Group.CONTROL),
    FAULT_STATUS(Group.ALARM);

    private final Group category;
    PlcReadGroup(Group category) { this.category = category; }
    public Group category() { return category; }
    public boolean measurement() { return this == SENSOR_FORCE || this == MOTOR_FORCE || this == HEIGHT_SPEED; }

    private static final Set<String> HEIGHT_FIELDS = Set.of("encoderCount", "axisRunSeconds", "winchHeight", "ringHeight", "winchSpeed", "groupSpeed");
    private static final Set<String> PARAMETER_FIELDS = Set.of("settingsStartTimeRaw", "settingsIntervalRaw", "settingsSpeed", "settingsTopDwellRaw", "settingsStartSecond");
    private static final Set<String> ALARM_FIELDS = Set.of("fault", "faultCode", "winchFault", "encoderFault", "motorEnableFaultCode", "motorRunningFaultCode");

    /** 旧点表在首次加载时按既有字段兼容，新点表直接声明读取组。 */
    public static PlcReadGroup legacy(String field, Group legacyGroup) {
        if (field == null) return legacyGroup == Group.ALARM ? FAULT_STATUS : RUN_STATE;
        if (HEIGHT_FIELDS.contains(field)) return HEIGHT_SPEED;
        if (PARAMETER_FIELDS.contains(field) || PlcParameterMapping.isReadField(field)) return RUN_PARAMETERS;
        if (ALARM_FIELDS.contains(field)) return FAULT_STATUS;
        return switch (field) {
            case "ropeTension" -> SENSOR_FORCE;
            case "winchTorque" -> MOTOR_FORCE;
            case "settingsUpperPositionRaw", "settingsLowerPositionRaw" -> POSITION_LIMITS;
            case "emergency" -> EMERGENCY_FEEDBACK;
            default -> RUN_STATE;
        };
    }
}
