package com.company.project.domain.bo.telemetry;

import java.math.BigDecimal;
import java.util.List;

/** 与原始批次一起输出。参考速度仅用于诊断，不进入受限的历史速度来源列。 */
public record RoundFrameEvidence(String rule, String interval, Integer commonAxis, long millis,
                                 boolean legacyMovement, BigDecimal setting, List<Axis> axes) {
    public record Axis(BigDecimal ownHeight, Integer heightSource, BigDecimal effectiveHeight,
                       BigDecimal speed, String speedSource, String speedAxes, String missingReason) {}
}
