package com.company.project.domain.bo;

/** 用户业务状态与运动方向分开；手动模式统一显示检修，通信在线不等于状态有效。 */
public record SystemRealtimeStatusBo(Status systemStatus, boolean online, boolean statusValid,
        boolean emergencyActive, String faultCode, String direction, String source,java.util.Map<String,java.math.BigDecimal> plcValues,
        java.util.Set<Integer> activePlcFaultCodes, boolean configuredAlarmRules,
        java.util.List<AlarmObject> activeAlarmObjects) {
    public static final String DISCONNECT_DEBOUNCE_SOURCE = "PLC_DISCONNECT_DEBOUNCE";

    public SystemRealtimeStatusBo {
        plcValues=plcValues==null?java.util.Map.of():java.util.Map.copyOf(plcValues);
        activePlcFaultCodes=activePlcFaultCodes==null?java.util.Set.of():java.util.Set.copyOf(activePlcFaultCodes);
        activeAlarmObjects=activeAlarmObjects==null?java.util.List.of():java.util.List.copyOf(activeAlarmObjects);
    }
    public record AlarmObject(int faultCode, int winchSlot, String objectType, String objectCode, String objectName,
                              String deviceCode, String deviceName, String title, String severity,
                              String sensorCode, boolean tensionAlarm) {}

    public SystemRealtimeStatusBo(Status status,boolean online,boolean valid,boolean emergency,String fault,String direction,
            String source,java.util.Map<String,java.math.BigDecimal> plcValues,java.util.Set<Integer> faults) {
        this(status,online,valid,emergency,fault,direction,source,plcValues,faults,false,java.util.List.of());
    }
    public SystemRealtimeStatusBo(Status status,boolean online,boolean valid,boolean emergency,String fault,String direction,String source,
                                  java.util.Map<String,java.math.BigDecimal> plcValues) {
        this(status,online,valid,emergency,fault,direction,source,plcValues,java.util.Set.of());
    }
    public SystemRealtimeStatusBo(Status status,boolean online,boolean valid,boolean emergency,String fault,String direction,String source) {
        this(status,online,valid,emergency,fault,direction,source,java.util.Map.of());
    }
    public SystemRealtimeStatusBo(Status status,boolean online,boolean valid,boolean emergency,String fault,String direction) {
        this(status,online,valid,emergency,fault,direction,"LEGACY");
    }
    public SystemRealtimeStatusBo withPlcValues(java.util.Map<String,java.math.BigDecimal> values) {
        return new SystemRealtimeStatusBo(systemStatus,online,statusValid,emergencyActive,faultCode,direction,source,
                values,activePlcFaultCodes,configuredAlarmRules,activeAlarmObjects);
    }
    public SystemRealtimeStatusBo withConfiguredAlarmObjects(java.util.List<AlarmObject> objects) {
        return new SystemRealtimeStatusBo(systemStatus,online,statusValid,emergencyActive,faultCode,direction,source,
                plcValues,activePlcFaultCodes,true,objects);
    }
    public enum Status {
        STANDBY, RUNNING, MAINTENANCE, FAULT, OFFLINE, RESETTING, TOP_WAIT;

        public Status forDisplay() {
            return this == RESETTING ? RUNNING : this == TOP_WAIT ? STANDBY : this;
        }

        public static Status fromD201(int code) {
            return switch (code) {
                case 1 -> RUNNING;
                case 2 -> STANDBY;
                case 3 -> MAINTENANCE;
                case 4 -> FAULT;
                case 5 -> RESETTING;
                case 7 -> TOP_WAIT;
                default -> null;
            };
        }

        public String textZh() {
            return switch (this) {
                case STANDBY -> "待机"; case RUNNING -> "运行"; case MAINTENANCE -> "检修";
                case FAULT -> "故障"; case OFFLINE -> "离线"; case RESETTING -> "复位中";
                case TOP_WAIT -> "顶部等待";
            };
        }
    }
}
