package com.company.project.domain.bo;

import java.math.BigDecimal;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

/** 罐体→清洗系统→PLC/圆环/卷扬机/牵引索/传感器的稳定业务身份。 */
public record CleaningSystemTopologyBo(String tankId, String cleaningSystemId,
                                       String deviceId, String ringId,
                                       BigDecimal ringOwnWeightKilograms,
                                       List<Winch> winches) {
    public CleaningSystemTopologyBo {
        winches = winches == null ? List.of() : List.copyOf(winches);
    }

    /** 校验实际配置的身份唯一性，不限制四台设备或每台两个传感器。 */
    public void requireCurrentSiteShape() {
        if (blank(cleaningSystemId) || blank(deviceId) || blank(ringId) || winches.isEmpty()) {
            throw new IllegalArgumentException("清洗系统必须包含现场来源、圆环和至少一台动力设备");
        }
        Set<String> winchIds = new HashSet<>();
        Set<String> ropeIds = new HashSet<>();
        Set<String> sensorIds = new HashSet<>();
        for (Winch winch : winches) {
            if (blank(winch.winchId()) || !winchIds.add(winch.winchId()) || winch.ropes().isEmpty()) {
                throw new IllegalArgumentException("动力设备必须有唯一绑定身份和实际传感器集合");
            }
            for (Rope rope : winch.ropes()) {
                if (blank(rope.ropeId()) || blank(rope.tensionSensorId())
                        || !ropeIds.add(rope.ropeId()) || !sensorIds.add(rope.tensionSensorId())) {
                    throw new IllegalArgumentException("钢绳及传感器绑定身份必须分别唯一");
                }
            }
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public record Winch(String winchId, List<Rope> ropes) {
        public Winch {
            ropes = ropes == null ? List.of() : List.copyOf(ropes);
        }
    }

    public record Rope(String ropeId, String tensionSensorId) {
    }
}
