package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;

/** 供跨模块测试生成与采集流程一致的工程量。 */
public final class TestDeviceConverter {
    private final CleaningDeviceConverter delegate = new CleaningDeviceConverter();

    public TelemetrySample toRealtime(PlcDeviceSnapshotBo raw, TelemetrySample previous) {
        return delegate.toRealtime(raw,previous);
    }

    public TelemetrySample toRealtime(PlcDeviceSnapshotBo raw, TelemetrySample previous, PlcAccessProperties.Device config) {
        return delegate.toRealtime(raw,previous,config);
    }
}
