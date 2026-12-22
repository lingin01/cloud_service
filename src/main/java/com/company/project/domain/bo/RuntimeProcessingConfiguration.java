package com.company.project.domain.bo;

import java.time.Instant;
import java.util.Map;

/** 运行与普通点位日志读取同一份处理设置。 */
public record RuntimeProcessingConfiguration(Retention runRetention, FieldLog fieldLog) {
    public record Retention(int offlineRunRetentionMinutes, int recoveredDirectionWaitMinutes) {
        public Retention {
            if (offlineRunRetentionMinutes <= 0 || recoveredDirectionWaitMinutes <= 0)
                throw new IllegalArgumentException("等待时限必须为正整数分钟");
        }
    }

    public record FieldLog(boolean enabled, int snapshotIntervalSeconds) {
        public FieldLog {
            if (snapshotIntervalSeconds <= 0) throw new IllegalArgumentException("日志周期必须为正整数秒");
        }
    }

    public record Applied(long version, Instant appliedAt, RuntimeProcessingConfiguration values) { }

    public record Status(Applied applied, boolean loadFailed) { }

    public static RuntimeProcessingConfiguration fromRuntime(Map<String, Object> configuration) {
        var retention = configuration.get("runRetention") instanceof Map<?, ?> group ? group : Map.of();
        var log = configuration.get("fieldLog") instanceof Map<?, ?> group ? group : Map.of();
        int offline = readPositiveInteger(retention, "offlineRunRetentionMinutes", 30);
        int direction = readPositiveInteger(retention, "recoveredDirectionWaitMinutes", 30);
        int interval = readPositiveInteger(log, "snapshotIntervalSeconds", 5);
        return new RuntimeProcessingConfiguration(new Retention(offline, direction),
                new FieldLog(fieldLogEnabled(configuration, false), interval));
    }

    public static boolean fieldLogEnabled(Map<String, Object> configuration, boolean defaultValue) {
        if (configuration.get("fieldLog") instanceof Map<?, ?> log && log.get("enabled") instanceof Boolean enabled)
            return enabled;
        return configuration.get("ordinaryLogEnabled") instanceof Boolean enabled ? enabled : defaultValue;
    }

    private static int readPositiveInteger(Map<?, ?> group, String key, int defaultValue) {
        Object value = group.get(key);
        if (value == null) return defaultValue;
        if (value instanceof Number number) {
            try {
                int result = new java.math.BigDecimal(number.toString()).intValueExact();
                if (result > 0) return result;
            } catch (ArithmeticException invalid) {
                throw new IllegalArgumentException("处理设置要求正整数", invalid);
            }
        }
        throw new IllegalArgumentException("处理设置要求正整数");
    }
}
