package com.company.project.repository.device;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import java.util.Optional;

/** 只供页面读取。不参与写入许可、命令回执或历史结轮。 */
public interface DisplayReadings {
    // 重连后尚未采到该组时 batch 为空，不能将上一个连接的值当作当前读数。
    record View(boolean online, PlcDeviceSnapshotBo batch) {}
    Optional<View> latest(String deviceId, PlcReadGroup group);
}
