package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.company.project.repository.cleaning.SchemaJdbc.args;

/** 兼容读取旧事件的处置快照。新事件已有完整的触发时规则快照。 */
@Repository
public class AlarmPopupStore {
    private final SchemaJdbc db;

    public AlarmPopupStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        db = new SchemaJdbc(jdbc, mapper);
    }

    public Map<String, Popup> forEvents(String source, List<String> codes) {
        if (codes.isEmpty()) return Map.of();
        Map<String, Popup> result = new LinkedHashMap<>();
        db.jdbc.query("""
                SELECT e.event_code,
                       JSON_EXTRACT(e.guidance_snapshot,'$.popup'),
                       JSON_EXTRACT(e.guidance_snapshot,'$.guidance_steps'),
                       NULLIF(JSON_UNQUOTE(JSON_EXTRACT(e.guidance_snapshot,'$.contact_phone')),'null'),
                       NULLIF(JSON_UNQUOTE(JSON_EXTRACT(e.guidance_snapshot,'$.contact_name')),'null')
                FROM alarm_event e
                JOIN data_source d ON d.system_id=e.system_id
                WHERE d.source_code=:source AND e.event_code IN (:codes)
                """, args("source",source,"codes",codes), (org.springframework.jdbc.core.RowCallbackHandler) rows -> {
            String config = rows.getString(2);
            if (config == null) return;
            var node = db.read(config,JsonNode.class);
            String type = text(node,"type");
            if (!"SERIOUS".equals(type) && !"RECOVERABLE".equals(type)) return;
            var duration = node.path("dismissAfterMs");
            boolean auto = "RECOVERABLE".equals(type) && node.path("autoDismiss").isBoolean()
                    && node.path("autoDismiss").booleanValue() && duration.isIntegralNumber()
                    && duration.canConvertToInt() && duration.intValue() > 0;
            String guidance = text(node,"handlingText");
            if (guidance == null && rows.getString(3) != null) {
                JsonNode steps = db.read(rows.getString(3),JsonNode.class);
                if (steps.isTextual()) steps = db.read(steps.asText(),JsonNode.class);
                if (steps.isArray()) {
                    var lines = new java.util.ArrayList<String>();
                    for (JsonNode step : steps) if (step.isTextual() && !step.asText().isBlank()) lines.add(step.asText());
                    if (!lines.isEmpty()) guidance = String.join("\n",lines);
                }
            }
            result.put(rows.getString(1),new Popup(type,text(node,"reason"),guidance,rows.getString(4),rows.getString(5),
                    auto,auto ? duration.intValue() : null));
        });
        return Map.copyOf(result);
    }

    private static String text(JsonNode node,String field) {
        var value = node.path(field);
        return value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    public record Popup(String type,String reason,String handlingText,String contactPhone,
                        String contactName,boolean autoDismiss,Integer dismissAfterMs) {
        public Popup(String type,String reason,String handlingText,String contactPhone,boolean autoDismiss,Integer dismissAfterMs) {
            this(type,reason,handlingText,contactPhone,null,autoDismiss,dismissAfterMs);
        }
    }
}
