package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 从同批已存展示力和采集时的绑定证据生成设备总力。 */
final class DeviceForceTotalStore {
    private final SchemaJdbc db;

    DeviceForceTotalStore(SchemaJdbc db) {
        this.db = db;
    }

    record Frame(long system, long source, String sourceCode, String session, long sequence) { }
    record Counts(int sensor, int servo, int missingSensor, int missingServo, int framesWithoutEvidence) { }
    private record Context(long version, Long run, LocalDateTime at, String direction, String segment,
                           BigDecimal height, BigDecimal selectedHeight, BigDecimal speed) { }
    private record Reading(long device, String winch, String name, String component, String group,
                           BigDecimal actual, BigDecimal display, boolean valid, boolean invalid, Context context) { }
    private record Force(BigDecimal actual,BigDecimal display,boolean partial) {}

    Counts project(Frame frame, PlcDeviceSnapshotBo raw, boolean persist) {
        if (raw == null || !raw.online() || raw.sequence() != frame.sequence()
                || !frame.sourceCode().equals(raw.deviceId()) || raw.sampledAt() == null
                || raw.acquisition().readGroups().isEmpty() || raw.acquisition().sessionId()==null
                || !Objects.equals(frame.session(),raw.acquisition().sessionId()))
            return new Counts(0, 0, 0, 0, 1);
        if (persist) db.lockSite(frame.system());
        var totals=new ArrayList<Map<String,Object>>();
        var affectedDays=new TreeSet<java.time.LocalDate>();
        var mappings = expectedSensors(frame, raw);
        var readings = db.jdbc.query("""
                SELECT p.device_id, w.runtime_key winch, c.runtime_key component, p.metric_code, p.read_group_key,
                       p.display_value, p.actual_value, p.quality, p.quality_reason, p.config_version_id, p.run_id, p.sampled_at,
                       p.direction, p.segment_id, p.context_height_m, p.selected_height_m, p.speed_mpm,
                       COALESCE(JSON_UNQUOTE(JSON_EXTRACT(p.object_name_snapshot,'$.deviceName')),w.device_name) device_name
                FROM component_sample p
                JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
                JOIN device_component c ON c.id=p.component_id AND c.device_id=p.device_id
                WHERE p.system_id=:system AND p.source_id=:source AND p.source_session=:session AND p.sample_seq=:seq
                  AND p.sample_origin='MEASURED' AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.unit='kg'
                ORDER BY p.device_id,p.id
                """, args("system",frame.system(),"source",frame.source(),"session",frame.session(),"seq",frame.sequence()),
                (r,n) -> {
                    String expectedGroup = "ROPE_FORCE".equals(r.getString("metric_code")) ? "SENSOR_FORCE" : "MOTOR_FORCE";
                    var context = new Context(r.getLong("config_version_id"), r.getObject("run_id", Long.class),
                            r.getObject("sampled_at", LocalDateTime.class), r.getString("direction"), r.getString("segment_id"),
                            r.getBigDecimal("context_height_m"), r.getBigDecimal("selected_height_m"), r.getBigDecimal("speed_mpm"));
                    return new Reading(r.getLong("device_id"),r.getString("winch"),r.getString("device_name"),
                            r.getString("component"),expectedGroup,r.getBigDecimal("actual_value"),r.getBigDecimal("display_value"),
                            expectedGroup.equals(r.getString("read_group_key")) && "GOOD".equals(r.getString("quality"))
                                    && r.getBigDecimal("actual_value") != null, expectedGroup.equals(r.getString("read_group_key"))
                                    && "INVALID".equals(r.getString("quality")) && ("SENSOR_FAULT".equals(r.getString("quality_reason")) || "INVALID_READING".equals(r.getString("quality_reason"))), context);
                });
        int sensor = 0, servo = 0, missingSensor = 0, missingServo = 0;
        var devices = readings.stream().collect(Collectors.groupingBy(Reading::device, LinkedHashMap::new, Collectors.toList()));
        for (var rows : devices.values()) {
            if (raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE)) {
                var ropes = rows.stream().filter(row -> "SENSOR_FORCE".equals(row.group())).toList();
                var required = mappings.getOrDefault(rows.get(0).winch(), Set.of());
                Force value = sensorTotal(ropes, required, raw);
                if (value == null) missingSensor++; else sensor++;
                if (persist && (!ropes.isEmpty() || !required.isEmpty())) {
                    totals.add(total(frame, raw, ropes.isEmpty() ? rows.get(0) : ropes.get(0), "SENSOR_FORCE", "SENSOR_TOTAL", value));
                }
            }
            if (raw.acquisition().readGroups().contains(PlcReadGroup.MOTOR_FORCE)) {
                var motors = rows.stream().filter(row -> "MOTOR_FORCE".equals(row.group())).toList();
                Force value = motors.size() == 1 && usable(motors.get(0))
                        && sameTime(motors.get(0).context(), raw)
                        && observed(raw, motors.get(0).winch(), null, "winchTorque")
                        ? new Force(motors.get(0).actual(),motors.get(0).display(),false) : null;
                if (value == null) missingServo++; else servo++;
                if (persist && !motors.isEmpty()) {
                    totals.add(total(frame, raw, motors.get(0), "MOTOR_FORCE", "SERVO_TOTAL", value));
                }
            }
        }
        if (persist) {
            // 唯一索引按系统、设备、来源、会话、序号排列。限定本次实际覆盖的设备，避免每帧扫描全站合力表。
            if (!totals.isEmpty()) {
                var devicesChanged=totals.stream().map(row->row.get("device_id")).distinct().toList();
                affectedDays.addAll(db.jdbc.query("""
                        SELECT DISTINCT CAST(sampled_at + INTERVAL '8' HOUR AS DATE) FROM device_force_total
                        WHERE system_id=:system AND device_id IN (:devices) AND source_id=:source
                          AND source_session=:session AND sample_seq=:seq
                        """,args("system",frame.system(),"devices",devicesChanged,"source",frame.source(),
                        "session",frame.session(),"seq",frame.sequence()),(r,n)->r.getObject(1,java.time.LocalDate.class)));
            }
            db.putGroup("device_force_total",totals,"system_id","device_id","source_id","source_session","sample_seq","total_source");
            affectedDays.add(raw.sampledAt().atZone(BUSINESS_ZONE).toLocalDate());
            new ForceCollectionDayStore(db).changed(frame.system(),affectedDays);
        }
        return new Counts(sensor, servo, missingSensor, missingServo, 0);
    }

    private Map<String, Set<String>> expectedSensors(Frame frame, PlcDeviceSnapshotBo raw) {
        var captured = raw.acquisition().expectedRopeSensors();
        if (!captured.isEmpty() || raw.acquisition().mappingVersion() == null
                || !raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE)) return captured;
        var versions = db.jdbc.queryForList("""
                SELECT config_json FROM system_config_version
                WHERE system_id=:system AND version_no=:mapping AND status='PUBLISHED'
                """, args("system",frame.system(),"mapping",raw.acquisition().mappingVersion()), String.class);
        if (versions.isEmpty()) return Map.of();
        var points = db.read(versions.get(0), JsonNode.class).path("plcSources")
                .path(Long.toString(frame.source())).path("points");
        Map<String, Set<String>> expected = new HashMap<>();
        for (var point : points) {
            var winch = point.path("winchId");
            var sensor = point.path("sensorId");
            if (point.path("enabled").asBoolean() && "ropeTension".equals(point.path("field").asText())
                    && winch.isTextual() && sensor.isTextual() && !winch.asText().isBlank() && !sensor.asText().isBlank()) {
                expected.computeIfAbsent(winch.asText(), unused -> new HashSet<>()).add(sensor.asText());
            }
        }
        return expected;
    }

    private static Force sensorTotal(List<Reading> rows, Set<String> required, PlcDeviceSnapshotBo raw) {
        if (required.size()!=2 || rows.size() != required.size()) return null;
        var remaining = new HashSet<>(required);
        BigDecimal actual = BigDecimal.ZERO;
        BigDecimal display = BigDecimal.ZERO;
        int good = 0;
        for (var row : rows) {
            var first = rows.get(0).context();
            var current = row.context();
            if (!remaining.remove(row.component()) || !sameTime(current,raw)
                    || first.version()!=current.version() || !java.util.Objects.equals(first.run(),current.run())
                    || !java.util.Objects.equals(first.segment(),current.segment()) || !java.util.Objects.equals(first.direction(),current.direction())
                    || !java.util.Objects.equals(first.height(),current.height()) || !java.util.Objects.equals(first.speed(),current.speed())) return null;
            if (row.invalid()) continue;
            if (!usable(row) || !observed(raw,row.winch(),row.component(),"ropeTension")) return null;
            actual = actual.add(row.actual());
            display = display.add(row.display());
            good++;
        }
        return good==0 ? null : new Force(actual,display,good<required.size());
    }

    private static boolean usable(Reading row) {
        return row.valid() && row.actual()!=null && row.display()!=null;
    }

    private static boolean sameTime(Context context, PlcDeviceSnapshotBo raw) {
        return Duration.between(context.at().toInstant(ZoneOffset.UTC), raw.sampledAt()).abs().compareTo(Duration.ofMillis(1)) < 0;
    }

    private static boolean observed(PlcDeviceSnapshotBo raw, String winch, String sensor, String field) {
        var points = raw.points().stream().filter(point -> field.equals(point.field()) && winch.equals(point.winchId())
                && (sensor == null || sensor.equals(point.sensorId()))).limit(2).toList();
        if (points.size() != 1) return false;
        var point = points.get(0);
        return point.valid() && point.value()!=null && point.observedAt()!=null && !point.observedAt().isAfter(raw.sampledAt())
                && Duration.between(point.observedAt(),raw.sampledAt()).compareTo(Duration.ofSeconds(5))<=0;
    }

    private Map<String,Object> total(Frame frame, PlcDeviceSnapshotBo raw, Reading row, String group, String kind, Force value) {
        Context c = row.context();
        return row("system_id",frame.system(),"device_id",row.device(),"source_id",frame.source(),
                "source_session",frame.session(),"sample_seq",frame.sequence(),"config_version_id",c.version(),
                "mapping_version",raw.acquisition().mappingVersion(),"read_group_key",group,"run_id",c.run(),
                "total_source",kind,"sampled_at",c.at(),"direction",c.direction(),"segment_id",c.segment(),
                "height_m",ForceReadingPrecision.height(c.height()),"speed_mpm",ForceReadingPrecision.speed(c.speed()),
                "actual_kg",value==null?null:value.actual(),"display_kg",value==null?null:value.display(),
                "quality",value == null ? "MISSING" : value.partial() ? "PARTIAL" : "GOOD","device_name",row.name());
    }
}
