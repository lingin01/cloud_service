package com.company.project.domain.bo.plc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Runtime 发布的不可变业务可读设备快照，不暴露 Socket 或协议字节。 */
public record PlcDeviceSnapshotBo(String deviceId, boolean online, long sequence,
        Instant sampledAt, List<Point> points, boolean operationModeAligned, Instant operationModeObservedAt,
        PlcAcquisition acquisition) {
    public PlcDeviceSnapshotBo {
        points = List.copyOf(points);
        if (acquisition == null) acquisition = PlcAcquisition.LEGACY;
    }
    public PlcDeviceSnapshotBo(String deviceId, boolean online, long sequence, Instant sampledAt, List<Point> points,
            boolean operationModeAligned, Instant operationModeObservedAt) {
        this(deviceId, online, sequence, sampledAt, points, operationModeAligned, operationModeObservedAt, PlcAcquisition.LEGACY);
    }
    public PlcDeviceSnapshotBo(String deviceId, boolean online, long sequence, Instant sampledAt, List<Point> points) {
        this(deviceId, online, sequence, sampledAt, points, false, null);
    }
    public record Point(String pointId, String field, int index, String ropeId, String sensorId,
                        String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid, BigDecimal rawValue,
                        Instant observedAt) {
        public Point(String pointId, String field, int index, String ropeId, String sensorId,
                String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid, BigDecimal rawValue) {
            this(pointId, field, index, ropeId, sensorId, winchId, unit, activeValue, value, valid, rawValue, null);
        }
        public Point(String pointId, String field, int index, String ropeId, String sensorId,
                String winchId, String unit, BigDecimal activeValue, BigDecimal value, boolean valid) {
            this(pointId, field, index, ropeId, sensorId, winchId, unit, activeValue, value, valid, null);
        }
    }
}
