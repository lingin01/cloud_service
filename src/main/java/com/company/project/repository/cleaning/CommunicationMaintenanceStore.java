package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Source;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.company.project.repository.cleaning.SchemaJdbc.args;
import static com.company.project.repository.cleaning.SchemaJdbc.instant;
import static com.company.project.repository.cleaning.SchemaJdbc.time;

/** 操作审计同时保存每个来源最近一次维护意图及确认状态。 */
@Repository
public class CommunicationMaintenanceStore {
    private static final String TYPE = "PLC_COMMUNICATION_MAINTENANCE";
    private static final String SELECT = """
            SELECT operation_type,request_id,request_hash,
                   JSON_UNQUOTE(JSON_EXTRACT(after_value,'$.state')) AS maintenance_state,result_code,updated_at
            FROM operation_record
            """;

    public enum State { RUNNING, STOPPING, STOPPED, RESUMING }
    public enum Action { STOP, RESUME }
    public record Status(State state, String reason, String requestId, Instant updatedAt) {}
    public record RequestResult(Status receipt, Status current) {}
    public record SourceStatus(long systemId, long sourceId, String sourceCode, Status status) {}
    private record Entry(String type, String requestHash, Status status) {}

    private static final Status RUNNING = new Status(State.RUNNING, null, null, null);
    private static final RowMapper<Entry> ENTRY = (row, index) -> {
        String value = row.getString("maintenance_state");
        return new Entry(row.getString("operation_type"), row.getString("request_hash"),
                value == null ? null : new Status(State.valueOf(value), row.getString("result_code"),
                        row.getString("request_id"), instant(row.getObject("updated_at"))));
    };

    private final SchemaJdbc db;
    private final PlcPublishedConfigurationStore configurations;
    private final AlarmRuleStore alarmRules;

    public CommunicationMaintenanceStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper,
                                         PlcPublishedConfigurationStore configurations, AlarmRuleStore alarmRules) {
        this.db = new SchemaJdbc(jdbc, mapper);
        this.configurations = configurations;
        this.alarmRules = alarmRules;
    }

    public Status status(Source source) {
        requireModbus(source);
        return current(db, source.id());
    }

    public static void requireStopped(SchemaJdbc db, long sourceId) {
        if (current(db, sourceId).state() != State.STOPPED)
            throw new PageApiException(409, "PLC_COMMUNICATION_NOT_STOPPED", "请先取得该来源已停发的通信维护回执");
    }

    public List<SourceStatus> trackedSources() {
        return db.jdbc.query("""
                SELECT d.system_id,d.id,d.source_code,o.request_id,o.result_code,o.updated_at,
                       JSON_UNQUOTE(JSON_EXTRACT(o.after_value,'$.state')) AS maintenance_state
                FROM data_source d JOIN site_system s ON s.id=d.system_id
                JOIN operation_record o ON o.id=(SELECT a.id FROM operation_record a
                    WHERE a.target_type='SOURCE' AND a.target_id=d.id AND a.operation_type=:type
                    ORDER BY a.id DESC LIMIT 1)
                WHERE d.protocol='MODBUS_TCP' AND d.deleted=0 AND s.deleted=0
                """, args("type", TYPE), (row, index) -> new SourceStatus(row.getLong("system_id"), row.getLong("id"),
                row.getString("source_code"), new Status(State.valueOf(row.getString("maintenance_state")),
                row.getString("result_code"), row.getString("request_id"), instant(row.getObject("updated_at")))));
    }

    @Transactional
    public RequestResult request(Source source, String actionId, Action action, String actor, boolean activeInMemory) {
        requireModbus(source);
        String requestId = normalizeRequestId(actionId);
        String hash = hash(source, action, actor);
        db.lockSite(source.systemId());
        source = configurations.source(source.systemId(), source.id());
        requireModbus(source);
        var before = current(db, source.id());
        var replay = db.jdbc.query(SELECT + " WHERE request_id=:id", args("id", requestId), ENTRY)
                .stream().findFirst();
        if (replay.isPresent()) {
            var entry = replay.get();
            if (!TYPE.equals(entry.type()) || !hash.equals(entry.requestHash()))
                throw new PageApiException(409, "REQUEST_ID_CONFLICT", "请求编号已用于其他操作");
            return new RequestResult(entry.status(), before);
        }
        if (before.state() == State.STOPPING || before.state() == State.RESUMING && action == Action.RESUME)
            throw new PageApiException(409, "PLC_MAINTENANCE_IN_PROGRESS", "请等待当前通信维护申请完成");
        State state = before.state();
        String reason = null;
        Instant now = Instant.now();
        if (state == State.RESUMING) {
            updateProgress(new Status(State.STOPPED, "RESUME_CANCELLED", before.requestId(), now), true);
            state = State.STOPPED;
        }
        if (action == Action.STOP && state == State.RUNNING) {
            if (activeInMemory || activeRun(db, source.systemId())) reason = "SYSTEM_RUN_ACTIVE";
            else state = State.STOPPING;
        }
        if (action == Action.RESUME && state == State.STOPPED) {
            reason = resumeBlockReason(source);
            if (reason == null) state = State.RESUMING;
        }
        var after = new Status(state, reason == null ? waitingReason(state) : reason, requestId, now);
        String operationStatus = reason != null ? "FAILED" : waitingReason(state) == null ? "CONFIRMED" : "CREATED";
        long userId = db.id("SELECT id FROM user_account WHERE username=:u AND enabled=1 AND deleted=0", args("u", actor));
        insertRequest(source, action, actor, userId, hash, before, after, operationStatus);
        return new RequestResult(after, after);
    }

    /** 独立记录后端启动触发的恢复，保留原停发回执，且不能覆盖启动后新提交的维护操作。 */
    @Transactional
    public Status resumeAfterRestart(SourceStatus previousStop) {
        db.lockSite(previousStop.systemId());
        var current = current(db, previousStop.sourceId());
        if (current.state() != State.STOPPED || !Objects.equals(current.requestId(), previousStop.status().requestId()))
            return current;
        Source source = configurations.source(previousStop.systemId(), previousStop.sourceId());
        if (!"MODBUS_TCP".equals(source.protocol()) || resumeBlockReason(source) != null) return current;
        String actor = "后端启动自动恢复通信";
        var after = new Status(State.RESUMING, waitingReason(State.RESUMING), UUID.randomUUID().toString(), Instant.now());
        insertRequest(source, Action.RESUME, actor, null, hash(source, Action.RESUME, actor), current, after, "CREATED");
        return after;
    }

    private void insertRequest(Source source, Action action, String actor, Long userId, String hash,
                               Status before, Status after, String operationStatus) {
        String requestId = after.requestId();
        Instant now = after.updatedAt();
        try {
            db.jdbc.update("""
                INSERT INTO operation_record(operation_code,system_id,source_id,origin,operation_type,operator_user_id,
                    operator_name_snapshot,target_type,target_id,request_id,request_hash,requested_value,before_value,
                    after_value,requested_at,confirmed_at,status,execution_state,result_code,updated_at)
                VALUES(:code,:s,:d,'ADMIN',:type,:user,:actor,'SOURCE',:d,:request,:hash,:input,:before,:after,:now,
                    :confirmed,:status,'NOT_APPLICABLE',:reason,:now)
                """, args("code", "PLC-MAINT-" + requestId, "s", source.systemId(), "d", source.id(), "type", TYPE,
                "user", userId, "actor", actor, "request", requestId, "hash", hash,
                "input", db.json(Map.of("action", action)), "before", db.json(before), "after", db.json(after),
                "now", time(now), "confirmed", "CONFIRMED".equals(operationStatus) ? time(now) : null,
                "status", operationStatus, "reason", after.reason()));
        } catch (DuplicateKeyException e) {
            throw new PageApiException(409, "REQUEST_ID_CONFLICT", "请求编号已用于其他操作");
        }
    }

    @Transactional
    public Status complete(SourceStatus expected, boolean activeInMemory, Long adoptedMappingVersion) {
        db.lockSite(expected.systemId());
        var current = current(db, expected.sourceId());
        if (!Objects.equals(current.requestId(), expected.status().requestId())
                || current.state() != expected.status().state()) return current;
        if (current.state() == State.RESUMING) {
            Source source = configurations.source(expected.systemId(), expected.sourceId());
            var definition = configurations.current(source).definition();
            String unavailable = !source.enabled() || !siteEnabled(expected.systemId()) ? "PLC_SOURCE_DISABLED"
                    : definition == null ? "PLC_MAPPING_NOT_PUBLISHED" : null;
            if (unavailable != null) {
                var stopped = new Status(State.STOPPED, unavailable, current.requestId(), Instant.now());
                updateProgress(stopped, true);
                return stopped;
            }
            if (adoptedMappingVersion == null || !adoptedMappingVersion.equals(definition.device().getConfigurationVersion())
                    || !alarmRules.communicationReady(source.code(), adoptedMappingVersion,
                    alarmRules.savedRevision(source.systemId()))) return current;
        }
        boolean blocked = current.state() == State.STOPPING && (activeInMemory || activeRun(db, expected.systemId()));
        if (current.state() == State.STOPPING && !blocked && communicatedCommandPending(expected.sourceId()))
            return current;
        State next = current.state() == State.RESUMING || blocked ? State.RUNNING : State.STOPPED;
        Instant now = Instant.now();
        var after = new Status(next, blocked ? "SYSTEM_RUN_ACTIVE" : null, current.requestId(), now);
        updateProgress(after, blocked);
        return after;
    }

    private void updateProgress(Status status, boolean failed) {
        db.jdbc.update("""
                UPDATE operation_record SET after_value=:after,result_code=:reason,status=:status,
                    confirmed_at=:confirmed,updated_at=:now WHERE request_id=:request
                """, args("after", db.json(status), "reason", status.reason(), "status", failed ? "FAILED" : "CONFIRMED",
                "confirmed", failed ? null : time(status.updatedAt()), "now", time(status.updatedAt()),
                "request", status.requestId()));
    }

    private boolean communicatedCommandPending(long sourceId) {
        return db.id("""
                SELECT COUNT(*) FROM operation_record WHERE source_id=:d AND sent_at IS NOT NULL
                AND operation_type IN ('PARAMETER_WRITE','EMERGENCY_STOP')
                AND status IN ('SENT','ACKNOWLEDGED','UNCONFIRMED') AND expires_at>:now
                """, args("d", sourceId, "now", time(Instant.now()))) > 0;
    }

    private boolean siteEnabled(long systemId) {
        return db.id("SELECT COUNT(*) FROM site_system WHERE id=:s AND enabled=1 AND deleted=0", args("s", systemId)) > 0;
    }

    private String resumeBlockReason(Source source) {
        if (!source.enabled() || !siteEnabled(source.systemId())) return "PLC_SOURCE_DISABLED";
        return configurations.hasMapping(source.systemId(), source.id()) ? null : "PLC_MAPPING_NOT_PUBLISHED";
    }

    private static Status current(SchemaJdbc db, long sourceId) {
        return db.jdbc.query(SELECT + """
                WHERE target_type='SOURCE' AND target_id=:id AND operation_type=:type
                ORDER BY id DESC LIMIT 1
                """, args("id", sourceId, "type", TYPE), ENTRY).stream().map(Entry::status).findFirst().orElse(RUNNING);
    }

    private static boolean activeRun(SchemaJdbc db, long systemId) {
        return db.id("SELECT COUNT(*) FROM run_record WHERE system_id=:s AND state IN ('RUNNING','PAUSED') AND voided_at IS NULL",
                args("s", systemId)) > 0;
    }

    private static String waitingReason(State state) {
        return switch (state) {
            case STOPPING -> "WAITING_FOR_IN_FLIGHT_COMMUNICATION";
            case RESUMING -> "WAITING_FOR_CONFIGURATION_AND_RULES";
            default -> null;
        };
    }

    private static String normalizeRequestId(String id) {
        try {
            if (id == null) throw new IllegalArgumentException();
            String normalized = UUID.fromString(id).toString();
            if (!normalized.equalsIgnoreCase(id)) throw new IllegalArgumentException();
            return normalized;
        } catch (IllegalArgumentException e) {
            throw new PageApiException(400, "INVALID_REQUEST_ID", "通信维护请求编号必须是 UUID");
        }
    }

    private static String hash(Source source, Action action, String actor) {
        try {
            byte[] input = (TYPE + "\n" + source.systemId() + "\n" + source.id() + "\n" + action + "\n" + actor)
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireModbus(Source source) {
        if (!"MODBUS_TCP".equals(source.protocol()))
            throw new PageApiException(404, "PLC_SOURCE_NOT_FOUND", "该系统未登记此 PLC 来源");
    }
}
