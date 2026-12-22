package com.company.project.dto.plc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import com.company.project.domain.bo.plc.PlcAcquisition;

/** 网络采集 DTO：每点独立质量，倍率只在网络测点映射阶段使用一次。 */
public record PlcReadSnapshotDto(String deviceId, boolean online, long sequence,
                                 Instant sampledAt, List<PointValue> points,
                                 boolean operationModeAligned, Instant operationModeObservedAt,
                                 PlcAcquisition acquisition) {
    public PlcReadSnapshotDto {
        points = List.copyOf(points);
        if (acquisition == null) acquisition = PlcAcquisition.LEGACY;
    }
    public PlcReadSnapshotDto(String deviceId, boolean online, long sequence, Instant sampledAt, List<PointValue> points,
            boolean operationModeAligned, Instant operationModeObservedAt) {
        this(deviceId, online, sequence, sampledAt, points, operationModeAligned, operationModeObservedAt, PlcAcquisition.LEGACY);
    }
    public PlcReadSnapshotDto(String deviceId, boolean online, long sequence, Instant sampledAt, List<PointValue> points) {
        this(deviceId, online, sequence, sampledAt, points, false, null);
    }
    /** 仅供点位变化记录的补充读点，不能参与整机或控制状态判定。 */
    public static boolean eventField(String field) {
        return field!=null && field.startsWith("fieldEvent_");
    }

    /** 独立轮询并始终记录变化的三个现场输入。它们不参与故障判定。 */
    public static boolean fastInput(String symbol) {
        if (symbol == null) return false;
        return switch (symbol.strip().toUpperCase(java.util.Locale.ROOT)) {
            case "X0", "X2", "X3" -> true;
            default -> false;
        };
    }

    public boolean eventOnly() {
        return !points.isEmpty() && points.stream().allMatch(point->eventField(point.field()));
    }

    public record PointValue(String pointId, String field, int index, String ropeId, String sensorId,
            String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid, BigDecimal rawValue,
            Instant observedAt, com.company.project.domain.bo.plc.PlcPointEvidence evidence) {
        public com.company.project.domain.bo.plc.PlcReadGroup readGroup(PlcAcquisition.Group category) {
            if (evidence!=null) return evidence.group();
            return "emergencyWriteValue".equals(field) ? com.company.project.domain.bo.plc.PlcReadGroup.EMERGENCY_FEEDBACK
                    : com.company.project.domain.bo.plc.PlcReadGroup.legacy(field,category);
        }
        public PointValue(String pointId,String field,int index,String ropeId,String sensorId,
                          String winchId,String unit,BigDecimal activeValue,BigDecimal value,boolean valid,
                          BigDecimal rawValue,Instant observedAt) {
            this(pointId,field,index,ropeId,sensorId,winchId,unit,activeValue,value,valid,rawValue,observedAt,null);
        }
        public PointValue(String pointId, String field, int index, String ropeId, String sensorId,
                String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid, BigDecimal rawValue) {
            this(pointId, field, index, ropeId, sensorId, winchId, unit, activeValue, value, valid, rawValue, null);
        }
        public PointValue(String pointId, String field, int index, String ropeId, String sensorId,
                String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid) {
            this(pointId, field, index, ropeId, sensorId, winchId, unit, activeValue, value, valid, null);
        }
    }
}
