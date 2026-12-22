package com.company.project.vo.cleaning;
import java.math.BigDecimal;
/** 兼容参数查询响应。间隔用秒，速度用米/分钟。 */
public record CleaningSettingsVo(String deviceId, String state, Long version, SettingsVo settings) {
    public record SettingsVo(String startTime, Long intervalSeconds, BigDecimal groupSpeedMetersPerMinute,Integer topDwellSeconds,
                             BigDecimal downSpeedMetersPerMinute) {
        public SettingsVo(String startTime, Long intervalSeconds, BigDecimal speed, Integer dwell) {
            this(startTime, intervalSeconds, speed, dwell, null);
        }
        public SettingsVo(String startTime, Long intervalSeconds, BigDecimal speed) {
            this(startTime, intervalSeconds, speed, null);
        }
    }
}
