package com.company.project.domain.bo;

import java.math.BigDecimal;

/** 模式来自有效的现场标准字段，显示初始默认不代表现场事实。 */
public enum OperationMode {
    MANUAL(0), AUTO(1);

    private final int code;

    OperationMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static OperationMode fromFeedback(BigDecimal value) {
        if (value == null) return null;
        if (value.compareTo(BigDecimal.ZERO) == 0) return MANUAL;
        if (value.compareTo(BigDecimal.ONE) == 0) return AUTO;
        return null;
    }
}
