package com.company.project.domain.bo;
import java.math.BigDecimal;
import java.time.LocalTime;

/** 下行速度、顶部停留在旧配置或不完整的现场观测中可能为空。 */
public record CleaningSettingsBo(LocalTime startTime, Long intervalSeconds,
        BigDecimal groupSpeedMetersPerMinute,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Integer topDwellSeconds,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) BigDecimal downSpeedMetersPerMinute) {
    public CleaningSettingsBo(LocalTime startTime, Long intervalSeconds, BigDecimal upSpeed, Integer topDwellSeconds) {
        this(startTime, intervalSeconds, upSpeed, topDwellSeconds, null);
    }
    public CleaningSettingsBo(LocalTime startTime, Long intervalSeconds, BigDecimal groupSpeedMetersPerMinute) {
        this(startTime, intervalSeconds, groupSpeedMetersPerMinute, null);
    }
    public static final int MAX_INTERVAL_MINUTES = 7 * 24 * 60;

    public boolean hasCoreValues() {
        return startTime != null && intervalSeconds != null && groupSpeedMetersPerMinute != null;
    }

    public static CleaningSettingsBo defaults() {
        return new CleaningSettingsBo(LocalTime.of(8,30),10800L,new BigDecimal("5"));
    }

    /** 对比编辑前后的有效读数。相同数值的重复采集不构成变更。 */
    public static String observedVersion(CleaningSettingsBo value) {
        if (value == null) return "empty";
        return String.join("/", value.startTime == null ? "-" : value.startTime.withSecond(0).withNano(0).toString(),
                java.util.Objects.toString(value.intervalSeconds, "-"), decimal(value.groupSpeedMetersPerMinute),
                java.util.Objects.toString(value.topDwellSeconds, "-"), decimal(value.downSpeedMetersPerMinute));
    }

    private static String decimal(BigDecimal speed) {
        return speed == null ? "-" : speed.stripTrailingZeros().toPlainString();
    }

    public boolean matches(CleaningSettingsBo other) {
        return matchesRequested(other) && java.util.Objects.equals(topDwellSeconds, other.topDwellSeconds)
                && (downSpeedMetersPerMinute != null || other.downSpeedMetersPerMinute == null);
    }

    public static boolean sameStartMinute(LocalTime a, LocalTime b) {
        return a!=null && b!=null && a.getHour()==b.getHour() && a.getMinute()==b.getMinute();
    }

    /** 本次请求省略顶部停留时，现场已有值不参与该请求的确认。 */
    public boolean matchesRequested(CleaningSettingsBo other) {
        return other != null && hasCoreValues() && other.hasCoreValues() && sameStartMinute(startTime, other.startTime)
                && intervalSeconds.equals(other.intervalSeconds)
                && groupSpeedMetersPerMinute.compareTo(other.groupSpeedMetersPerMinute) == 0
                && (downSpeedMetersPerMinute == null || other.downSpeedMetersPerMinute != null
                    && downSpeedMetersPerMinute.compareTo(other.downSpeedMetersPerMinute) == 0)
                && (topDwellSeconds == null || topDwellSeconds.equals(other.topDwellSeconds));
    }
}
