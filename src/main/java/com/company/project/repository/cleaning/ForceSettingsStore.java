package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.ForceDisplaySettings.*;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 保存独立云端显示规则。已有现场点位和参数读回保存链路保持原有职责。 */
@Repository
public class ForceSettingsStore {
    static final String KEY = "forceDisplaySettings";
    private static final String REQUEST = "forceSettingsRequest";
    private static final String OPERATION = "FORCE_DISPLAY_SETTINGS";
    private static final BigDecimal TWO = BigDecimal.valueOf(2);
    private static final BigDecimal STEP = BigDecimal.TEN;
    private static final BigDecimal MAX_UPPER = BigDecimal.valueOf(1400);
    private static final MarkerRange SENSOR_1400 = new MarkerRange(BigDecimal.valueOf(1410), BigDecimal.valueOf(1490),
            STEP, Distribution.UNIFORM_DISCRETE, BigDecimal.valueOf(1490).add(STEP));
    private final SchemaJdbc db;

    public ForceSettingsStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        db = new SchemaJdbc(jdbc, mapper);
    }

    public ForceDisplaySettings current(String source) {
        return settings(published(db.site(source)).config());
    }

    public Optional<ForceDisplaySettings> receipt(String source, String username, String requestId) {
        return db.one("""
                SELECT op.after_value FROM operation_record op JOIN user_account u ON u.id=op.operator_user_id
                WHERE op.system_id=:s AND op.request_id=:request AND op.operation_type=:type
                  AND u.username=:actor AND u.enabled=1 AND u.deleted=0
                """, args("s",db.site(source),"request",requestId,"type",OPERATION,"actor",username), ForceDisplaySettings.class);
    }

    public List<String> enabledSources(String source) {
        return enabledSources(db.site(source));
    }

    private List<String> enabledSources(long system) {
        return db.jdbc.queryForList("SELECT source_code FROM data_source WHERE system_id=:s AND enabled=1 AND deleted=0",
                args("s", system), String.class);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ForceDisplaySettings save(String source, String username, String requestId, long expectedVersion,
                                     BigDecimal lower, BigDecimal upper, Predicate<String> activeAutomaticRun) {
        if (lower.compareTo(BigDecimal.valueOf(40)) < 0 || lower.compareTo(upper) >= 0 || upper.compareTo(MAX_UPPER) > 0
                || lower.remainder(STEP).signum() != 0 || upper.remainder(STEP).signum() != 0)
            throw new PageApiException(400, "INVALID_FORCE_LIMITS", "拉力须满足 40 ≤ 下限 < 上限 ≤ 1400 kg，并按 10 kg 步长设置");
        long system = db.site(source);
        db.lockSite(system);
        long operator = db.id("SELECT id FROM user_account WHERE username=:name AND deleted=0 AND enabled=1",
                args("name", username));
        var submission = Map.of("baseVersion", expectedVersion, "sensorLowerKg", lower.longValueExact(),
                "sensorUpperKg", upper.longValueExact());
        var hash = requestHash(List.of(OPERATION, system, operator, expectedVersion, lower.longValueExact(), upper.longValueExact()));
        var priorOperation = db.jdbc.query("SELECT operation_type,request_hash,after_value FROM operation_record WHERE request_id=:request",
                args("request", requestId), (row, index) -> new Audit(row.getString(1), row.getString(2), row.getString(3)))
                .stream().findFirst();
        if (priorOperation.isPresent()) {
            var prior = priorOperation.orElseThrow();
            if (!OPERATION.equals(prior.type()) || !hash.equals(prior.hash())) throw reused();
            return db.read(prior.result(), ForceDisplaySettings.class);
        }
        List<Published> submitted = db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' AND JSON_UNQUOTE(JSON_EXTRACT(config_json,'$.forceSettingsRequest.id'))=:request
                ORDER BY version_no LIMIT 1
                """, args("s",system,"request",requestId), (r,n) -> new Published(r.getLong(1),db.map(r.getString(2))));
        if (!submitted.isEmpty()) {
            Map<?, ?> prior = (Map<?, ?>) submitted.get(0).config().get(REQUEST);
            ForceDisplaySettings stored = settings(submitted.get(0).config());
            if (stored == null || !Long.toString(operator).equals(String.valueOf(prior.get("operator")))
                    || !Long.toString(expectedVersion).equals(String.valueOf(prior.get("baseVersion")))
                    || lower.compareTo(stored.sensorLowerKg()) != 0 || upper.compareTo(stored.sensorUpperKg()) != 0) {
                throw reused();
            }
            return stored;
        }
        Published base = published(system);
        ForceDisplaySettings old = settings(base.config());
        long current = old == null ? 0 : old.version();
        if (expectedVersion != current) throw new PageApiException(409, "VERSION_CONFLICT", "显示参数已有更新，请重新加载");
        if (enabledSources(system).stream().anyMatch(activeAutomaticRun) || db.id("""
                SELECT COUNT(*) FROM run_record WHERE system_id=:s AND voided_at IS NULL
                  AND state IN ('RUNNING','PAUSED')
                """, args("s", system)) > 0) {
            throw new PageApiException(409, "RUN_IN_PROGRESS", "请在当前自动运行结束后修改显示参数");
        }
        var next = newRule(base.config(), old, current, lower, upper);
        boolean unchanged = sameRule(old, next);
        long configVersion = base.version();
        var now = time(Instant.now());
        if (!unchanged) {
            base.config().put(KEY, next);
            base.config().remove(REQUEST);
            configVersion = db.id("SELECT COALESCE(MAX(version_no),0)+1 FROM system_config_version WHERE system_id=:s",
                    args("s", system));
            db.jdbc.update("""
                    INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,created_at,
                         published_by,published_at,change_note)
                    VALUES(:s,:version,'PUBLISHED',:config,:operator,:at,:operator,:at,:note)
                    """, args("s",system,"version",configVersion,"config",db.json(base.config()),"operator",operator,
                    "at",now,"note","云端拉力显示参数修改"));
        }
        var saved = unchanged ? old : next;
        try {
            db.jdbc.update("""
                    INSERT INTO operation_record(operation_code,system_id,origin,operation_type,operator_user_id,
                        operator_name_snapshot,target_type,target_id,request_id,request_hash,requested_value,before_value,
                        after_value,requested_at,confirmed_at,status,execution_state,result_code,config_version_id,updated_at)
                    VALUES(:code,:s,'ADMIN',:type,:o,:actor,'SYSTEM',:s,:request,:hash,:body,:before,:after,
                        :at,:at,'CONFIRMED','NOT_APPLICABLE',:outcome,:version,:at)
                    """, args("code", "FORCE-" + UUID.randomUUID(), "s", system, "type", OPERATION, "o", operator,
                    "actor", username, "request", requestId, "hash", hash, "body", db.json(submission),
                    "before", db.json(old), "after", db.json(saved), "at", now,
                    "outcome", unchanged ? "FORCE_RULE_UNCHANGED" : "FORCE_RULE_SAVED", "version", db.version(system, configVersion)));
        } catch (DuplicateKeyException conflict) {
            throw reused();
        }
        return saved;
    }

    private ForceDisplaySettings newRule(Map<String,Object> config, ForceDisplaySettings old, long current,
                                         BigDecimal lower, BigDecimal upper) {
        String tier = upper.stripTrailingZeros().toPlainString();
        var configured = config.get("forceDisplayProfiles") instanceof Map<?,?> profiles
                && profiles.get(tier) instanceof Map<?,?> profile ? profile : Map.of();
        boolean sameTier = old != null && old.sensorUpperKg().compareTo(upper) == 0;
        boolean knownSensor = upper.compareTo(MAX_UPPER) == 0;
        var profileTrigger = optional(configured.get("upperTrigger"), UpperTrigger.class);
        var trigger = knownSensor ? UpperTrigger.AT_OR_ABOVE
                : profileTrigger != null ? profileTrigger : sameTier ? old.upperTrigger() : null;
        var sensor = knownSensor ? SENSOR_1400 : channelRule(configured, "sensorMarkerRange", sameTier ? old.sensorMarkerRange() : null,
                sameTier ? old.upperTrigger() : null, profileTrigger, trigger);
        var motor = channelRule(configured, "motorMarkerRange", sameTier ? old.motorMarkerRange() : null,
                sameTier ? old.upperTrigger() : null, profileTrigger, trigger);
        if (trigger == null || !usable(sensor, lower, upper)) throw missing(tier, "传感器");
        if (!usable(motor, lower.multiply(TWO), upper.multiply(TWO))) throw missing(tier, "电机");
        return new ForceDisplaySettings(Math.addExact(current, 1), lower, upper, trigger, LowerPolicy.FLOOR, sensor, motor);
    }

    private MarkerRange channelRule(Map<?,?> configured, String key, MarkerRange existing, UpperTrigger previousTrigger,
                                    UpperTrigger profileTrigger, UpperTrigger defaultTrigger) {
        boolean supplied = configured.containsKey(key);
        var range = supplied ? optional(configured.get(key), MarkerRange.class) : existing;
        if (range == null || supplied && range.triggerKg() == null) return null;
        var sourceTrigger = range.upperTrigger() != null ? range.upperTrigger()
                : supplied ? profileTrigger != null ? profileTrigger : defaultTrigger : previousTrigger;
        if (sourceTrigger == null) return null;
        var override = sourceTrigger == defaultTrigger ? null : sourceTrigger;
        return new MarkerRange(range.minimumKg(), range.maximumKg(), range.stepKg(), range.distribution(), range.triggerKg(), override);
    }

    private static boolean usable(MarkerRange range, BigDecimal lower, BigDecimal upper) {
        return range != null && range.minimumKg().compareTo(lower) >= 0
                && (range.triggerKg() == null ? upper : range.triggerKg()).compareTo(range.maximumKg()) > 0;
    }

    private static boolean sameRule(ForceDisplaySettings old, ForceDisplaySettings next) {
        return old != null && old.sensorLowerKg().compareTo(next.sensorLowerKg()) == 0
                && old.sensorUpperKg().compareTo(next.sensorUpperKg()) == 0 && old.upperTrigger() == next.upperTrigger()
                && old.lowerPolicy() == next.lowerPolicy()
                && sameRange(old.sensorMarkerRange(), next.sensorMarkerRange(), next.sensorUpperKg(), next.upperTrigger())
                && sameRange(old.motorMarkerRange(), next.motorMarkerRange(), next.motorUpperKg(), next.upperTrigger());
    }

    private static boolean sameRange(MarkerRange old, MarkerRange next, BigDecimal limit, UpperTrigger defaultTrigger) {
        return old != null && old.minimumKg().compareTo(next.minimumKg()) == 0 && old.maximumKg().compareTo(next.maximumKg()) == 0
                && old.stepKg().compareTo(next.stepKg()) == 0 && old.distribution() == next.distribution()
                && Objects.requireNonNullElse(old.upperTrigger(), defaultTrigger) == Objects.requireNonNullElse(next.upperTrigger(), defaultTrigger)
                && Objects.requireNonNullElse(old.triggerKg(), limit).compareTo(Objects.requireNonNullElse(next.triggerKg(), limit)) == 0;
    }

    private static PageApiException missing(String tier, String channel) {
        return new PageApiException(409, "FORCE_RULE_INCOMPLETE", tier + " kg 档缺少有效的" + channel + "触发及候选规则");
    }

    private static PageApiException reused() {
        return new PageApiException(409, "REQUEST_ID_REUSED", "请求编号已被其他修改使用");
    }

    private String requestHash(Object data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(db.json(data).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("无法计算拉力设置请求标识", unavailable);
        }
    }

    private Published published(long system) {
        return db.jdbc.query("""
                SELECT version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' ORDER BY version_no DESC LIMIT 1
                """, args("s",system), (r,n) -> new Published(r.getLong(1),db.map(r.getString(2))))
                .stream().findFirst()
                .orElseThrow(() -> new PageApiException(503, "CONFIGURATION_NOT_READY", "系统配置尚未发布"));
    }

    private ForceDisplaySettings settings(Map<String,Object> config) {
        Object value = config.get(KEY);
        if (!(value instanceof Map<?,?> raw)) return value == null ? null : db.mapper.convertValue(value, ForceDisplaySettings.class);
        return new ForceDisplaySettings(db.mapper.convertValue(raw.get("version"), Long.class),
                db.mapper.convertValue(raw.get("sensorLowerKg"), BigDecimal.class), db.mapper.convertValue(raw.get("sensorUpperKg"), BigDecimal.class),
                optional(raw.get("upperTrigger"), UpperTrigger.class), optional(raw.get("lowerPolicy"), LowerPolicy.class),
                optional(raw.get("sensorMarkerRange"), MarkerRange.class), optional(raw.get("motorMarkerRange"), MarkerRange.class));
    }

    private <T> T optional(Object value, Class<T> type) {
        try { return db.mapper.convertValue(value, type); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private record Published(long version, Map<String,Object> config) { }
    private record Audit(String type, String hash, String result) { }
}
