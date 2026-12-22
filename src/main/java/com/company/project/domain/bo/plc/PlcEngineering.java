package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties;
import java.math.*;

/** 正式采集与现场原值对照共用工程换算，原始计数仍独立保留。 */
public final class PlcEngineering {
    private PlcEngineering() { }
    /** 从底部标定计数计算相对位移，并按卷筒转数分段换算。 */
    public static BigDecimal height(BigDecimal count,BigDecimal bottom) {
        // 现场约定：编码器原始计数0跳过换算；非零计数恰好等于底部标定仍是有效位置。
        if(count==null||bottom==null||count.signum()==0)return null;
        BigDecimal rev=count.subtract(bottom).divide(BigDecimal.valueOf(8192),MathContext.DECIMAL128);
        if(rev.compareTo(BigDecimal.valueOf(12))<=0)return rev.multiply(new BigDecimal("1.043"));
        if(rev.compareTo(BigDecimal.valueOf(24))<=0)return new BigDecimal("12.516").add(rev.subtract(BigDecimal.valueOf(12)).multiply(new BigDecimal("1.1069")));
        return new BigDecimal("25.7988").add(rev.subtract(BigDecimal.valueOf(24)).multiply(new BigDecimal("1.171")));
    }
    /** 没有实际最低位证据时继续使用已发布的参考标定。 */
    public static BigDecimal height(PlcAccessProperties.Device device,int slot,BigDecimal count) {
        BigDecimal bottom=device.getEncoderBottomCounts().get(slot);
        BigDecimal lowest = device.getVerifiedLowestEncoderCounts().get(slot);
        if (lowest != null && lowest.signum() != 0) {
            BigDecimal origin = bottom == null ? lowest : bottom;
            BigDecimal atSample = height(count, origin);
            BigDecimal atLowest = height(lowest, origin);
            return atSample == null ? null : device.getVerifiedLowestHeight().add(atSample.subtract(atLowest));
        }
        BigDecimal relative=height(count,bottom);
        return relative==null?null:relative.add(device.getEncoderReferenceHeight());
    }

    public static boolean hasHeightCalibration(PlcAccessProperties.Device device, int slot) {
        return device != null && (device.getEncoderBottomCounts().containsKey(slot)
                || device.getVerifiedLowestEncoderCounts().containsKey(slot));
    }
    public static String position(BigDecimal height,BigDecimal min,BigDecimal max) {
        if(height==null)return null;
        if(min!=null&&height.compareTo(min)<=0)return "最低位置";
        if(max!=null&&height.compareTo(max)>=0)return "最高位置";
        return "当前位置";
    }
    /** 按传动换算系数、力臂和配置除数将转矩幅值折算成等效公斤力。 */
    public static BigDecimal torqueKg(BigDecimal raw,BigDecimal divisor) {
        return raw==null?null:raw.abs().multiply(new BigDecimal("0.35")).multiply(new BigDecimal("163.0883"))
                .divide(new BigDecimal("9.80665").multiply(new BigDecimal("0.16")).multiply(divisor),MathContext.DECIMAL128);
    }

    public static BigDecimal steadyDisplaySpeed(BigDecimal speed,BigDecimal height,BigDecimal min,BigDecimal max,BigDecimal setting) {
        if(speed==null||height==null||min==null||max==null||setting==null||speed.signum()<=0
                ||height.compareTo(min.add(BigDecimal.ONE))<=0||height.compareTo(max.subtract(BigDecimal.ONE))>=0)
            return speed;
        var shortfall=setting.subtract(speed);
        return shortfall.signum()>0&&shortfall.compareTo(new BigDecimal("0.5"))<=0?setting:speed;
    }
}
