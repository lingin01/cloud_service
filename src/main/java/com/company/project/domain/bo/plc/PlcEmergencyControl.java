package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties.DataType;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.Optional;

/** 急停正式配置的只读摘要，与调度器共用操作读回点规则。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PlcEmergencyControl(Long mappingVersion, boolean writeConfigured, boolean writeEnabled, String writeSymbol,
                                  BigDecimal triggerValue, boolean readbackConfigured, String readbackSymbol,
                                  ReadbackMode readbackMode, boolean independentStopConfirmationConfigured) {
    private static final String SYMBOL = "M15";
    public enum ReadbackMode { ON_OPERATION }

    public static PlcEmergencyControl describe(Device device, PlcCollectionPolicy policy) {
        if (device == null) return new PlcEmergencyControl(null, false, false, null, null, false, null, null, false);
        var write = device.getEmergencyStop();
        boolean configured = supportsCommandReadback(write) && write.getDataType() == DataType.BOOLEAN
                && write.getValue() != null && write.getValue().compareTo(BigDecimal.ONE) == 0;
        var readback = readbackPoint(device).filter(point -> configured && policy.group(PlcReadGroup.EMERGENCY_FEEDBACK).enabled());
        return new PlcEmergencyControl(device.getConfigurationVersion(), configured,
                configured && write.isEnabled() && device.isWritesEnabled(), configured ? SYMBOL : null,
                configured ? write.getValue() : null, readback.isPresent(), readback.map(Point::getSymbol).orElse(null),
                readback.isPresent() ? ReadbackMode.ON_OPERATION : null,
                device.isConfirmEmergencyStopped() && !device.getEmergencyStopSlots().isEmpty());
    }

    public static Optional<Point> readbackPoint(Device device) {
        var write = device.getEmergencyStop();
        if (!supportsCommandReadback(write) || !write.isEnabled()) return Optional.empty();
        var point = new Point();
        point.setEnabled(true);
        point.setId("m15-write-readback");
        point.setSymbol(SYMBOL);
        point.setAddress(write.getAddress());
        point.setFunctionCode(1);
        point.setDataType(DataType.BOOLEAN);
        point.setField("emergencyWriteValue");
        point.setReadGroupKey(PlcReadGroup.EMERGENCY_FEEDBACK);
        return Optional.of(point);
    }

    private static boolean supportsCommandReadback(Point write) {
        return write != null && write.getFunctionCode() == 5 && Integer.valueOf(15).equals(write.getAddress());
    }
}
