package com.company.project.domain.bo;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 拉力管理、运行详情与文件共用的业务数值精度。 */
public final class ForceReadingPrecision {
    private ForceReadingPrecision() { }

    public static BigDecimal kilograms(BigDecimal value) { return scale(value, 2); }
    public static BigDecimal height(BigDecimal value) { return scale(value, 2); }
    public static BigDecimal nonnegativeSpeed(BigDecimal value) { return value == null || value.signum() < 0 ? null : value; }
    public static BigDecimal speed(BigDecimal value) { return scale(nonnegativeSpeed(value), 1); }
    public static BigDecimal tonnes(BigDecimal kg) { return kg == null ? null : scale(kg.movePointLeft(3), 2); }

    private static BigDecimal scale(BigDecimal value, int digits) {
        return value == null ? null : value.setScale(digits, RoundingMode.HALF_UP);
    }
}
