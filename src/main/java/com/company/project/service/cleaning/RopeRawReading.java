package com.company.project.service.cleaning;

import java.math.BigDecimal;

/** 八路拉力传感器的有符号原始读数。缺少原码的旧记录不以 kg 数值代替。 */
enum RopeRawReading {
    MINUS_1000("异常码 -1000"), ZERO("原值为零"), LOW("小于 10"), HIGH("大于 20000"), NORMAL("正常");

    final String label;
    RopeRawReading(String label) { this.label=label; }

    static RopeRawReading classify(BigDecimal raw) {
        if (raw.compareTo(BigDecimal.valueOf(-1000))==0) return MINUS_1000;
        if (raw.signum()==0) return ZERO;
        if (raw.compareTo(BigDecimal.TEN)<0) return LOW;
        if (raw.compareTo(BigDecimal.valueOf(20000))>0) return HIGH;
        return NORMAL;
    }

    static boolean invalid(BigDecimal raw) {
        return raw!=null && classify(raw)!=NORMAL;
    }
}
