package com.company.project.service.command;

import com.company.project.config.PlcAccessProperties;
import com.company.project.config.PlcAccessProperties.*;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.PlcOperationBo;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.message.Message;
import com.company.project.infrastructure.plc.ModbusTcpCodec;
import com.company.project.repository.device.DeviceManager;
import java.math.BigDecimal;
import java.util.*;

/** 下行转换集中在类中；业务主流程不散落 PLC 地址、倍率或时间编码。 */
final class PlcCommandEncoder {
    public static final class NotReady extends IllegalStateException {
        private final String code;
        public NotReady(String code) { super(code); this.code = code; }
        public String code() { return code; }
    }
    private final DeviceManager devices;
    public PlcCommandEncoder(DeviceManager devices) { this.devices = devices; }
    public int capacity() { return devices.commandCapacity(); }
    public Message<PlcOperationBo> prepare(CleaningCommand command) {
        return prepare(command, null);
    }
    /** 根据设备实际写点、版本和单位准备完整命令，完成后才交给队列。 */
    public Message<PlcOperationBo> prepare(CleaningCommand command, Long persistedVersion) {
        Device device = devices.activeDevice(command.deviceId())
                .orElseThrow(() -> new NotReady("PLC_DOWNLINK_NOT_READY"));
        if (!device.isWritesEnabled()) throw new NotReady("PLC_WRITES_DISABLED");
        List<PlcOperationBo.Write> writes = new ArrayList<>();
        CleaningSettingsBo settings = null;
        long version = 0;
        if ("emergency_stop".equals(command.type())) {
            // 急停目标和值来自点表，正式点表使用 M15 写 1。
            Point point = device.getEmergencyStop();
            if (point == null || !point.isEnabled() || point.getValue() == null)
                throw new NotReady("PLC_EMERGENCY_POINT_NOT_READY");
            PlcAccessProperties.validatePoint(point, true);
            writes.add(write(point, point.getValue()));
        } else if ("update_cleaning_parameters".equals(command.type())) {
            Object supplied = command.parameters().get("settings");
            Object expected = command.parameters().get("expectedVersion");
            if (!(supplied instanceof CleaningSettingsBo value) || !(expected instanceof Number number))
                throw new IllegalArgumentException("缺少配置业务对象或版本");
            settings = value; version = number.longValue();
            if (persistedVersion == null && device.getConfigurationVersion() == null) throw new NotReady("PLC_CONFIGURATION_VERSION_NOT_READY");
            if (PlcParameterMapping.isInteger(device)) {
                if (device.getConfigurationVersion()==null || !PlcParameterMapping.writable(device))
                    throw new NotReady("PLC_SETTINGS_POINT_NOT_READY");
                writes.addAll(PlcParameterMapping.writes(value));
            } else {
                if (PlcParameterMapping.requiresIntegerLayout(device) || value.downSpeedMetersPerMinute()!=null)
                    throw new NotReady("PLC_SETTINGS_LAYOUT_CHANGED");
                // 兼容其他来源已有的运行参数布局。
                var fields = new ArrayList<>(List.of("startTime", "intervalSeconds", "groupSpeedMetersPerMinute"));
                if (value.topDwellSeconds() != null) {
                    if (!com.company.project.domain.bo.plc.PlcSettingsCodec.topDwellMapped(device))
                        throw new NotReady("PLC_TOP_DWELL_NOT_MAPPED");
                    fields.add("topDwellSeconds");
                }
                for (String field : fields) {
                    Point p = device.getParameters().stream().filter(x -> x.isEnabled() && field.equals(x.getField()))
                            .findFirst().orElseThrow(() -> new NotReady("PLC_SETTINGS_POINT_NOT_READY"));
                    PlcAccessProperties.validatePoint(p, true);
                    BigDecimal business;
                    try {
                        business = com.company.project.domain.bo.plc.PlcSettingsCodec.encode(field,p.getEncoding(),value);
                    } catch (ArithmeticException invalid) {
                        throw new IllegalArgumentException("PLC参数无法由当前时间单位表示：" + field, invalid);
                    }
                    writes.add(write(p, business));
                }
            }
        } else throw new IllegalArgumentException("当前只支持急停和清洗参数修改");
        PlcOperationBo operation = new PlcOperationBo(command.requestId(), command.commandId(), device.getId(), command.type(), command.expiresAt(), version,
                persistedVersion == null ? device.getConfigurationVersion() : persistedVersion, settings, writes, device.getConfigurationVersion());
        // 急停优先于参数下发，同优先级在缓冲区按进入顺序处理。
        return Message.create(command.requestId(), device.getId(), Message.Type.PLC_OPERATION,
                operation.emergency() ? 100 : 10, command.expiresAt(), operation);
    }

    /** 线圈接受 0 或 1，寄存器写值由配置的数据类型和倍率决定。 */
    private static PlcOperationBo.Write write(Point p, BigDecimal value) {
        if (p.getFunctionCode() == 5) {
            if (value.compareTo(BigDecimal.ZERO) != 0 && value.compareTo(BigDecimal.ONE) != 0)
                throw new IllegalArgumentException("线圈写值必须明确为 0 或 1");
            return new PlcOperationBo.Write(5, p.getAddress(), List.of(), value.signum() != 0);
        }
        try{return new PlcOperationBo.Write(p.getFunctionCode(), p.getAddress(), ModbusTcpCodec.encode(p, value), null);}
        catch(ArithmeticException invalid){throw new IllegalArgumentException("PLC参数无法由当前寄存器类型表示："+p.getSymbol(),invalid);}
    }
}
