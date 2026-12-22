package com.company.project.domain.bo;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;

/** 数据库生效版本的一份不可变快照。未确认的自动展示策略保持空。 */
public record ForceDisplaySettings(long version, BigDecimal sensorLowerKg, BigDecimal sensorUpperKg,
                                   UpperTrigger upperTrigger, LowerPolicy lowerPolicy,
                                   MarkerRange sensorMarkerRange, MarkerRange motorMarkerRange) {
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    public ForceDisplaySettings {
        if (version < 1) throw new IllegalArgumentException("拉力配置版本必须为正整数");
        validateKg(sensorLowerKg, "传感器下限");
        validateKg(sensorUpperKg, "传感器上限");
        if (sensorLowerKg.compareTo(sensorUpperKg) >= 0)
            throw new IllegalArgumentException("传感器下限必须小于上限");
        validateKg(sensorUpperKg.multiply(TWO), "电机上限");
    }

    public BigDecimal motorLowerKg() {
        return sensorLowerKg.multiply(TWO);
    }

    public BigDecimal motorUpperKg() {
        return sensorUpperKg.multiply(TWO);
    }

    /** 兼容 JDBC 配置快照读取为 JSON 对象的情况。 */
    public static ForceDisplaySettings fromConfiguration(Object value) {
        if (value == null) return null;
        if (value instanceof ForceDisplaySettings settings) return settings;
        if (!(value instanceof Map<?, ?> fields)) throw new IllegalArgumentException("拉力配置格式无效");
        var version = decimal(fields.get("version"));
        if (version == null) throw new IllegalArgumentException("拉力配置缺少版本");
        return new ForceDisplaySettings(version.longValueExact(), decimal(fields.get("sensorLowerKg")),
                decimal(fields.get("sensorUpperKg")), constant(UpperTrigger.class, fields.get("upperTrigger")),
                constant(LowerPolicy.class, fields.get("lowerPolicy")),
                MarkerRange.from(fields.get("sensorMarkerRange")), MarkerRange.from(fields.get("motorMarkerRange")));
    }

    private static BigDecimal decimal(Object value) {
        return value == null ? null : new BigDecimal(value.toString());
    }

    private static <T extends Enum<T>> T constant(Class<T> type, Object value) {
        return value == null ? null : Enum.valueOf(type, value.toString());
    }

    private static void validateKg(BigDecimal value, String field) {
        if (value == null || value.signum() < 0 || value.stripTrailingZeros().scale() > 6
                || value.compareTo(new BigDecimal("100000000000000")) >= 0)
            throw new IllegalArgumentException(field + "须为可存储的非负公斤数，最多六位小数");
    }

    public enum UpperTrigger { AT_OR_ABOVE, ABOVE }
    public enum LowerPolicy { FLOOR, ACTUAL }
    public enum Distribution { UNIFORM_DISCRETE }

    /** 离散候选必须包含两个以上不同的允许值，不能把固定上限配成随机区间。 */
    public record MarkerRange(BigDecimal minimumKg, BigDecimal maximumKg, BigDecimal stepKg,
                              Distribution distribution, BigDecimal triggerKg, UpperTrigger upperTrigger) {
        public MarkerRange(BigDecimal minimumKg, BigDecimal maximumKg, BigDecimal stepKg, Distribution distribution) {
            this(minimumKg, maximumKg, stepKg, distribution, null, null);
        }

        public MarkerRange(BigDecimal minimumKg, BigDecimal maximumKg, BigDecimal stepKg,
                           Distribution distribution, BigDecimal triggerKg) {
            this(minimumKg, maximumKg, stepKg, distribution, triggerKg, null);
        }

        public MarkerRange {
            validateKg(minimumKg, "随机区间最小值");
            validateKg(maximumKg, "随机区间最大值");
            validateKg(stepKg, "随机区间步长");
            if (minimumKg.compareTo(maximumKg) >= 0 || stepKg.signum() <= 0 || distribution == null
                    || maximumKg.subtract(minimumKg).remainder(stepKg).signum() != 0)
                throw new IllegalArgumentException("随机标识须配置可整分的非空离散区间、正步长和分布");
            if (triggerKg != null) {
                validateKg(triggerKg, "展示触发值");
                if (triggerKg.compareTo(maximumKg) <= 0)
                    throw new IllegalArgumentException("展示触发值必须高于候选最大值");
            }
        }

        public BigInteger candidateCount() {
            return maximumKg.subtract(minimumKg).divideToIntegralValue(stepKg).toBigIntegerExact().add(BigInteger.ONE);
        }

        private static MarkerRange from(Object value) {
            if (value == null) return null;
            if (value instanceof MarkerRange range) return range;
            if (!(value instanceof Map<?, ?> fields)) throw new IllegalArgumentException("随机区间配置格式无效");
            return new MarkerRange(decimal(fields.get("minimumKg")), decimal(fields.get("maximumKg")),
                    decimal(fields.get("stepKg")), constant(Distribution.class, fields.get("distribution")),
                    decimal(fields.get("triggerKg")), constant(UpperTrigger.class, fields.get("upperTrigger")));
        }
    }
}
