package com.company.project.domain.bo.telemetry;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/** 采样和历史存储共用的选点格式。 */
public final class SharedHeightSelection {
    private SharedHeightSelection() {}
    public static final String RULE = "COMMON_UP_V1";
    public record Point(BigDecimal height,BigDecimal measuredHeight,int referenceSlot,String session,
                        long sequence,Instant at,Map<String,BigDecimal> ropes,BigDecimal total) {}
}
