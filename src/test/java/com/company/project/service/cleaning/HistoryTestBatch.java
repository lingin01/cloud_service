package com.company.project.service.cleaning;

import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.plc.*;
import java.math.BigDecimal;
import java.util.*;

/** 为历史测试补齐真实采集时具备的会话、点表版本、同步模式和逐点时间。 */
final class HistoryTestBatch {
    static final ForceDisplaySettings FORCES = new ForceDisplaySettings(1L, BigDecimal.ONE, new BigDecimal("1500"),
            ForceDisplaySettings.UpperTrigger.ABOVE, ForceDisplaySettings.LowerPolicy.ACTUAL, null, null);

    private HistoryTestBatch() {}

    static PlcDeviceSnapshotBo travel(PlcDeviceSnapshotBo raw, int direction) {
        var points=raw.points().stream().map(p->{
            if (!Set.of("winchUp","winchDown").contains(p.field())) return p;
            boolean moving="winchUp".equals(p.field())?direction>0:direction<0;
            return new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),
                    p.winchId(),p.unit(),p.activeValue(),moving?BigDecimal.ONE:BigDecimal.ZERO,true);
        }).toList();
        return automatic(new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points));
    }

    static PlcDeviceSnapshotBo automatic(PlcDeviceSnapshotBo raw) {
        var at=raw.sampledAt();
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        for (var p:raw.points()) {
            if ("operationMode".equals(p.field())) continue;
            points.add(new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),
                    p.winchId(),p.unit(),p.activeValue(),p.value(),p.valid(),p.rawValue()==null?p.value():p.rawValue(),
                    p.observedAt()==null?at:p.observedAt()));
        }
        var mode=BigDecimal.ONE;
        points.add(new PlcDeviceSnapshotBo.Point("mode","operationMode",1,null,null,null,"",BigDecimal.ONE,mode,true,mode,at));
        var acquisition=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"history-test",1L,null,
                Set.of(PlcReadGroup.RUN_STATE,PlcReadGroup.HEIGHT_SPEED,PlcReadGroup.SENSOR_FORCE,PlcReadGroup.MOTOR_FORCE),null,1L);
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),at,points,true,at,acquisition);
    }
}
