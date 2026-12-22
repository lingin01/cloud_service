package com.company.project.domain.bo.plc;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 已发布点位引用、告警场景及运行侧采用的规则集。 */
public final class AlarmRules {
    private AlarmRules() {}

    public record Key(@NotBlank String sourceId, @NotBlank String codePointId,
                      @JsonDeserialize(using=StrictInteger.class) @NotNull @Positive Integer faultCode) {}

    public record Rule(@NotBlank String sourceId, @NotBlank @Size(max=100) String codePointId,
                       @JsonDeserialize(using=StrictInteger.class) @NotNull @Positive Integer faultCode, @NotNull Boolean enabled,
                       @NotBlank @Size(max=200) String title, @NotBlank String objectType,
                       String targetId, @Size(max=100) String detailPointId,
                       @Size(max=100) Map<@Pattern(regexp="-?[0-9]{1,10}") String,@NotBlank @Size(max=200) String> detailLabels,
                       @NotNull @Size(min=1,max=12) List<@NotNull @Valid Scenario> scenarios,
                       @Size(max=20) List<@NotBlank @Size(max=300) String> steps,
                       @Size(max=100) String contactName, @Size(max=64) String contactPhone,
                       Long mappingVersion, @Size(max=100) String measurementPointId) {
        public Rule {
            detailLabels = detailLabels == null ? Map.of() : Map.copyOf(detailLabels);
            scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
            steps = steps == null ? List.of() : List.copyOf(steps);
        }
        public Key key() { return new Key(sourceId, codePointId, faultCode); }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Scenario(@NotBlank @Size(max=64) String id, @NotNull @Valid Trigger trigger,
                           @NotNull @Valid ClearWhen clearWhen, @Pattern(regexp="NOTICE|SERIOUS") @NotNull String severity,
                           @Pattern(regexp="UNTIL_CLEAR|TIMED") String displayMode,
                           @JsonDeserialize(using=StrictInteger.class) @Positive Integer dismissAfterMs) {}
    public record Trigger(@NotBlank @Size(max=100) String pointId,
                          @JsonDeserialize(using=StrictInteger.class) @NotNull Integer equalsValue, Boolean requireRunningRound) {}
    public record ClearWhen(@Pattern(regexp="POINT_EQUALS|ROUND_END") @NotNull String kind,
                            @NotBlank @Size(max=100) String pointId,
                            @JsonDeserialize(using=StrictInteger.class) Integer equalsValue) {}

    public record Target(String objectCode, String objectName, String deviceCode, String deviceName, int winchSlot,
                         String sensorCode) {
        public Target(String objectCode, String objectName, String deviceCode, String deviceName, int winchSlot) {
            this(objectCode,objectName,deviceCode,deviceName,winchSlot,null);
        }
    }
    public record Effective(long systemId, String systemCode, Long version, List<Rule> rules,
                            boolean switched, Long mappingVersion, Map<Key,Target> targets) {}

    public static final class StrictInteger extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return parser.hasToken(JsonToken.VALUE_NUMBER_INT) ? parser.getIntValue()
                    : (Integer) context.handleUnexpectedToken(Integer.class,parser);
        }
    }
}
