package com.company.project.dto.cleaning;
import java.math.BigDecimal;
/** 三项运行配置的 HTTP 对象；单位在字段名中明确。 */
public record CleaningSettingsDto(String startTime,
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=CleaningSettingsDto.StrictLong.class) Long intervalSeconds,
        BigDecimal groupSpeedMetersPerMinute,
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=com.company.project.domain.bo.plc.AlarmRules.StrictInteger.class)
        Integer topDwellSeconds, BigDecimal downSpeedMetersPerMinute) {
    public CleaningSettingsDto(String startTime, Long intervalSeconds, BigDecimal speed, Integer dwell) {
        this(startTime, intervalSeconds, speed, dwell, null);
    }
    public CleaningSettingsDto(String startTime, Long intervalSeconds, BigDecimal speed) {
        this(startTime, intervalSeconds, speed, null);
    }
    public static final class StrictLong extends com.fasterxml.jackson.databind.JsonDeserializer<Long> {
        @Override public Long deserialize(com.fasterxml.jackson.core.JsonParser parser,
                com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
            return parser.hasToken(com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT)
                    ? parser.getLongValue() : (Long)context.handleUnexpectedToken(Long.class,parser);
        }
    }
}
