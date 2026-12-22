package com.company.project.domain.bo;

import java.math.BigDecimal;

/** 已完成工程换算后的力值，内部统一以 kg 表示。 */
public final class ForceValues {
    private static final BigDecimal MIN_DISPLAY_KG = BigDecimal.valueOf(40);
    private static final BigDecimal MAX_DISPLAY_KG = BigDecimal.valueOf(1300);

    private ForceValues() { }

    public static BigDecimal actualKg(BigDecimal signedKg) {
        return signedKg == null ? null : signedKg.abs();
    }

    public static BigDecimal displayKg(BigDecimal actualKg) {
        return actualKg == null ? null : actualKg(actualKg).max(MIN_DISPLAY_KG).min(MAX_DISPLAY_KG);
    }
    /** 历史特批实测展示由运行记录保存；不会改变其他轮次或实时首页的限幅。 */
    public static BigDecimal displayKg(BigDecimal value, TelemetrySample sample) {
        return sample != null && sample.actualForceDisplay() ? actualKg(value) : displayKg(value);
    }
}
