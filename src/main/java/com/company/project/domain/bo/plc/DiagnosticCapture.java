package com.company.project.domain.bo.plc;

import com.company.project.dto.plc.PlcReadSnapshotDto;

/** 采集线程只负责按需提供原始快照。 */
public interface DiagnosticCapture {
    boolean enabled(String deviceId);
    void observe(PlcReadSnapshotDto snapshot);
}
