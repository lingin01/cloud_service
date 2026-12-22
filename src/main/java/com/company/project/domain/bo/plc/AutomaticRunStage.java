package com.company.project.domain.bo.plc;

import java.math.BigDecimal;

/** D200 独立自动阶段。 */
public enum AutomaticRunStage {
    WAITING, ASCENDING, TOP_STAY, DESCENDING;

    public static AutomaticRunStage decode(BigDecimal value) {
        if (value == null) return null;
        for (var stage : values()) {
            if (value.compareTo(BigDecimal.valueOf(stage.ordinal())) == 0) return stage;
        }
        return null;
    }
}
