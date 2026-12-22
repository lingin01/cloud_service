package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailSpeedBasis;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** 两条采样消费路径按采样身份复用质量、前点及本机速度。 */
final class SamplingEvidence {
    private static final Duration MAX_GAP = Duration.ofSeconds(5);
    private static final BigDecimal STILL = new BigDecimal("0.005");
    private static final BigDecimal LIMIT = new BigDecimal("15");
    private static final BigDecimal SIXTY = BigDecimal.valueOf(60);
    private static final int BATCH_LIMIT = 8192;

    record Speed(BigDecimal value, DetailSpeedBasis basis, Instant at, Long priorSequence, Instant priorAt,
                 AppliedForceSpeed applied, String reason) {}
    record Batch(String session, long sequence, Instant at) {
        static Batch from(PlcDeviceSnapshotBo raw) {
            return new Batch(raw.acquisition().sessionId(), raw.sequence(), raw.sampledAt());
        }
        boolean newerThan(Batch other) {
            return other == null || !at.isBefore(other.at) && (Objects.equals(session, other.session)
                    ? sequence > other.sequence : at.isAfter(other.at));
        }
    }
    private record Key(String source, Long mapping, Long policy, Batch batch) {}
    private record Position(BigDecimal height, Instant at, long sequence, String direction, boolean moving) {}
    private record Source(Batch batch, Long mapping, Long policy, Map<String, Position> axes) {}
    private record Result(Map<String, Speed> speeds, boolean suspect) {}
    private record ForceKey(String source, Long mapping, OperationMode mode, Long rule) {}
    private record ForceGroup(Batch batch, TelemetrySample sample) {}

    private final Map<Key, Result> results = new LinkedHashMap<>();
    private final Map<String, Source> sources = new HashMap<>();
    private final Map<ForceKey, ForceGroup> groups = new LinkedHashMap<>();

    synchronized TelemetrySample resolve(PlcDeviceSnapshotBo raw, TelemetrySample sample,
                                         PlcAccessProperties.Device mapping, AppliedForceSpeed applied) {
        if (raw.acquisition().mappingVersion() == null && (mapping == null || raw.acquisition().sessionId() == null
                || mapping.getPoints().stream().noneMatch(p -> p.isEnabled() && "winchSpeed".equals(p.getField())))) return sample;
        Batch batch = Batch.from(raw);
        var key = new Key(raw.deviceId(), raw.acquisition().mappingVersion(), raw.acquisition().policyVersion(), batch);
        Result resolved = results.get(key);
        if (resolved == null) {
            var source = sources.get(raw.deviceId());
            boolean newest = batch.newerThan(source == null ? null : source.batch());
            boolean continuous = newest && source != null && batch.session() != null
                    && Objects.equals(source.policy(),raw.acquisition().policyVersion())
                    && batch.session().equals(source.batch().session()) && Objects.equals(source.mapping(), raw.acquisition().mappingVersion());
            boolean suspect = allZero(raw, mapping);
            Map<String, Position> positions = new HashMap<>();
            Map<String, Speed> speeds = new LinkedHashMap<>();
            if (raw.online() && !suspect && mapping != null) {
                for (int i = 0; i < sample.winches().size(); i++) {
                    var winch = sample.winches().get(i);
                    if (winch.winchId() == null || winch.winchId().isBlank()) continue;
                    var prior = continuous ? source.axes().get(winch.winchId()) : null;
                    speeds.put(winch.winchId(), speed(raw, winch.winchId(), i + 1, mapping, applied, prior, positions));
                }
            }
            if (newest) sources.put(raw.deviceId(), new Source(batch, raw.acquisition().mappingVersion(), raw.acquisition().policyVersion(), positions));
            resolved = new Result(Map.copyOf(speeds), suspect);
            if (results.size() >= BATCH_LIMIT) results.remove(results.keySet().iterator().next());
            results.put(key, resolved);
        }
        boolean suspect = resolved.suspect();
        if (suspect) sample = withoutForces(sample);
        var display = new LinkedHashMap<String, TelemetrySample.DisplaySpeed>();
        var missing = new LinkedHashMap<String, String>();
        for (var entry : resolved.speeds().entrySet()) {
            Speed speed = entry.getValue();
            if (speed.value() != null) display.put(entry.getKey(),
                    new TelemetrySample.DisplaySpeed(speed.value(), speed.at(), true, speed.basis().name(),
                            speed.priorSequence(), speed.priorAt(), speed.applied()));
            else missing.put(entry.getKey(), speed.reason());
        }
        var axes = sample.winches().stream().map(winch -> {
            var speed = display.get(winch.winchId());
            if (speed == null && winch.winchId()!=null && !winch.winchId().isBlank())
                missing.putIfAbsent(winch.winchId(),suspect?"SUSPECT_ZERO_BATCH":raw.online()?"NO_SPEED_EVIDENCE":"PLC_OFFLINE");
            return winch.withSpeed(speed == null ? null : speed.value());
        }).toList();
        return sample.withWinches(axes).withSpeedDisplay(new TelemetrySample.SpeedDisplay(average(display.values()), display, missing))
                .withStatisticsSpeeds(axes.stream().filter(w -> display.containsKey(w.winchId())
                        && !"APPLIED_SETTING".equals(display.get(w.winchId()).source())).map(TelemetrySample.WinchSample::speed).toList());
    }

    synchronized boolean replaceForces(PlcDeviceSnapshotBo raw) {
        var result = results.get(new Key(raw.deviceId(), raw.acquisition().mappingVersion(), raw.acquisition().policyVersion(), Batch.from(raw)));
        return result != null && (!raw.online() || result.suspect());
    }

    synchronized TelemetrySample trustedForces(PlcDeviceSnapshotBo raw, TelemetrySample sample) {
        var key = new ForceKey(raw.deviceId(), raw.acquisition().mappingVersion(), sample.effectiveOperationMode(), sample.forceRuleVersion());
        var group = groups.get(key);
        Batch batch = Batch.from(raw);
        if (!raw.online()) {
            return groups.entrySet().stream().filter(e -> key.source().equals(e.getKey().source())
                            && Objects.equals(key.mapping(),e.getKey().mapping())
                            && (key.mode()==null || key.mode()==e.getKey().mode())
                            && (key.rule()==null || Objects.equals(key.rule(),e.getKey().rule()))
                            && !e.getValue().batch().at().isAfter(batch.at()))
                    .map(Map.Entry::getValue).max(Comparator.comparing(g -> g.batch().at())).map(ForceGroup::sample).orElse(null);
        }
        var expected = raw.acquisition().expectedRopeSensors();
        var ropes = sample.ropes().stream().filter(r -> r.sensorId() != null && !r.sensorId().isBlank()).toList();
        if (raw.online() && !replaceForces(raw) && sample.operationMode() != null && !expected.isEmpty()
                && raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE)
                && ropes.size() == expected.values().stream().mapToInt(Set::size).sum()
                && expected.entrySet().stream().allMatch(entry -> entry.getValue().stream().allMatch(sensor ->
                        ropes.stream().anyMatch(rope -> entry.getKey().equals(rope.winchId()) && sensor.equals(rope.sensorId())
                                && rope.valid() && rope.displayTensionKg() != null && rope.observedAt() != null)))
                && batch.newerThan(group == null ? null : group.batch())) {
            group = new ForceGroup(batch, sample);
            groups.put(key, group);
            if (groups.size() > 256) groups.remove(groups.keySet().iterator().next());
        }
        return group != null && !group.batch().at().isAfter(batch.at()) ? group.sample() : null;
    }

    static TelemetrySample withoutForces(TelemetrySample sample) {
        var ropes = sample.ropes().stream().map(r -> new TelemetrySample.RopeSample(r.ropeId(), r.sensorId(), r.winchId(),
                null, false, null, null)).toList();
        return sample.withRopeValidity(ropes).withWinches(sample.winches().stream()
                .map(TelemetrySample.WinchSample::withoutRopeForce).toList());
    }

    /** Keep only measured, mapped force channels when a partial position frame contributes to a running round. */
    static TelemetrySample currentRoundForces(PlcDeviceSnapshotBo raw, TelemetrySample sample) {
        var groups=raw.acquisition().readGroups();
        var ropes=sample.ropes().stream().map(r->{
            if (groups.contains(PlcReadGroup.SENSOR_FORCE) && r.valid() && r.tension()!=null && r.displayTensionKg()!=null
                    && r.sensorId()!=null && !r.sensorId().isBlank() && r.winchId()!=null && !r.winchId().isBlank()
                    && currentChannel(raw,"ropeTension",r.winchId(),r.sensorId(),r.observedAt())) return r;
            return new TelemetrySample.RopeSample(r.ropeId(),r.sensorId(),r.winchId(),null,false);
        }).toList();
        var winches=sample.winches().stream().map(w->{
            if (groups.contains(PlcReadGroup.MOTOR_FORCE) && w.torqueValid() && w.torqueKg()!=null && w.displayTorqueKg()!=null
                    && w.winchId()!=null && !w.winchId().isBlank()
                    && currentChannel(raw,"winchTorque",w.winchId(),null,null)) return w;
            return new TelemetrySample.WinchSample(w.winchId(),w.heightMeters(),w.speed(),w.tensionAverage(),w.online(),
                    w.running(),w.faultCode(),null,false,w.heightValid(),w.speedValid(),w.status(),w.direction(),
                    w.validTensionCount(),null,null);
        }).toList();
        return sample.withForceReadings(ropes,winches);
    }

    private static boolean currentChannel(PlcDeviceSnapshotBo raw,String field,String axis,String sensor,Instant observedAt) {
        Point match=null;
        for (var point:raw.points()) {
            if (!field.equals(point.field()) || !axis.equals(point.winchId()) || sensor!=null && !sensor.equals(point.sensorId())) continue;
            if (match!=null) return false;
            match=point;
        }
        return fresh(match,raw.sampledAt()) && (observedAt==null || observedAt.equals(match.observedAt()));
    }

    static TelemetrySample.DisplaySpeed average(Collection<TelemetrySample.DisplaySpeed> values) {
        if (values.isEmpty()) return null;
        var sum = values.stream().map(TelemetrySample.DisplaySpeed::value).reduce(BigDecimal.ZERO, BigDecimal::add);
        var at = values.stream().map(TelemetrySample.DisplaySpeed::observedAt).max(Instant::compareTo).orElseThrow();
        String first = values.iterator().next().source();
        String source = values.stream().allMatch(v -> first.equals(v.source())) ? first : "MIXED";
        return new TelemetrySample.DisplaySpeed(sum.divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL128), at, true, source);
    }

    private static boolean allZero(PlcDeviceSnapshotBo raw, PlcAccessProperties.Device mapping) {
        if (!raw.online() || mapping == null || !raw.acquisition().readGroups().containsAll(
                Set.of(PlcReadGroup.SENSOR_FORCE, PlcReadGroup.HEIGHT_SPEED))) return false;
        var enabled = mapping.getPoints().stream().filter(PlcAccessProperties.Point::isEnabled).toList();
        for (String field : List.of("ropeTension", "encoderCount")) {
            var expected = enabled.stream().filter(p -> field.equals(p.getField())).toList();
            if (expected.isEmpty() || !expected.stream().allMatch(config -> raw.points().stream().filter(p ->
                    Objects.equals(config.getId(), p.pointId()) && field.equals(p.field()) && config.getIndex() == p.index()
                            && Objects.equals(config.getWinchId(), p.winchId()) && Objects.equals(config.getSensorId(), p.sensorId())
                            && Objects.equals(config.getRopeId(), p.ropeId()) && fresh(p, raw.sampledAt())
                            && p.rawValue() != null && p.rawValue().signum() == 0).count()==1)) return false;
        }
        return true;
    }

    private static Speed speed(PlcDeviceSnapshotBo raw, String axis, int slot, PlcAccessProperties.Device mapping,
                               AppliedForceSpeed applied, Position prior, Map<String, Position> positions) {
        var encoder = point(raw, "encoderCount", slot, axis);
        var direct = directSpeed(raw, mapping, slot, axis);
        String direction = direction(raw, slot, axis);
        BigDecimal height = encoder == null ? null : com.company.project.domain.bo.plc.PlcEngineering.height(mapping,slot,encoder.value());
        Instant at = height == null ? null : encoder.observedAt();
        if (at == null || prior != null && (!at.isAfter(prior.at()) || Duration.between(prior.at(), at).compareTo(MAX_GAP) > 0))
            prior = null;
        var delta = prior == null || height == null ? null : height.subtract(prior.height());
        boolean comparable = prior != null && direction.equals(prior.direction()) && delta != null;
        boolean still = comparable && delta.abs().compareTo(STILL) <= 0;
        boolean stopped = still && "STOP".equals(direction);
        boolean advancing = comparable && ("UP".equals(direction) && delta.compareTo(STILL) > 0
                || "DOWN".equals(direction) && delta.compareTo(STILL.negate()) < 0);
        boolean reversed = comparable && ("UP".equals(direction) && delta.compareTo(STILL.negate()) < 0
                || "DOWN".equals(direction) && delta.compareTo(STILL) > 0);
        BigDecimal estimated = advancing ? delta.abs().multiply(SIXTY).divide(
                BigDecimal.valueOf(Duration.between(prior.at(), at).toNanos(), 9), MathContext.DECIMAL128) : null;
        boolean implausible = estimated != null && !positive(estimated);
        if (implausible) estimated = null;
        boolean provenMoving = estimated != null || still && prior.moving() && !"STOP".equals(direction);
        if (height != null) positions.put(axis, new Position(height, at, raw.sequence(), direction, provenMoving));
        BigDecimal value = direct != null && "m/min".equals(direct.unit()) ? direct.value() : null;
        if (value != null && value.signum()==0 && "STOP".equals(direction)
                && (delta == null || delta.abs().compareTo(STILL)<=0)) {
            return new Speed(BigDecimal.ZERO, DetailSpeedBasis.CONFIRMED_STOP, direct.observedAt(),
                    prior==null?null:prior.sequence(),prior==null?null:prior.at(),null,null);
        }
        if (!stopped && !reversed && positive(value) && (estimated == null || value.subtract(estimated).abs()
                .compareTo(new BigDecimal("0.5").max(estimated.multiply(new BigDecimal("0.25")))) <= 0))
            return new Speed(value, DetailSpeedBasis.MEASURED, direct.observedAt(), null, null, null, null);
        if (estimated != null) return new Speed(estimated, DetailSpeedBasis.HEIGHT_DELTA, at, prior.sequence(), prior.at(), null, null);
        if (stopped) return new Speed(BigDecimal.ZERO, DetailSpeedBasis.CONFIRMED_STOP, at, prior.sequence(), prior.at(), null, null);
        if (provenMoving && applied != null && positive(applied.value()) && applied.observedAt() != null
                && applied.observedAt().isBefore(at))
            return new Speed(applied.value(), DetailSpeedBasis.APPLIED_SETTING, at, prior.sequence(), prior.at(), applied, null);
        return unavailable(reversed ? "DIRECTION_CONFLICT" : implausible ? "IMPLAUSIBLE_HEIGHT_DELTA" : "NO_SPEED_EVIDENCE");
    }

    private static Speed unavailable(String reason) {
        return new Speed(null, DetailSpeedBasis.UNAVAILABLE, null, null, null, null, reason);
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0 && value.compareTo(LIMIT) <= 0;
    }

    static String direction(PlcDeviceSnapshotBo raw, int slot, String axis) {
        var up = point(raw, "winchUp", slot, axis);
        var down = point(raw, "winchDown", slot, axis);
        if (up == null || down == null) return "UNKNOWN";
        boolean u = up.value().compareTo(up.activeValue() == null ? BigDecimal.ONE : up.activeValue()) == 0;
        boolean d = down.value().compareTo(down.activeValue() == null ? BigDecimal.ONE : down.activeValue()) == 0;
        return u && d ? "UNKNOWN" : u ? "UP" : d ? "DOWN" : "STOP";
    }

    private static Point point(PlcDeviceSnapshotBo raw, String field, int index, String axis) {
        return raw.points().stream().filter(p -> field.equals(p.field()) && p.index() == index
                && axis.equals(p.winchId()) && fresh(p, raw.sampledAt())).findFirst().orElse(null);
    }

    private static Point directSpeed(PlcDeviceSnapshotBo raw, PlcAccessProperties.Device mapping, int slot, String axis) {
        if (!raw.acquisition().readGroups().contains(PlcReadGroup.HEIGHT_SPEED)) return null;
        var point = point(raw, "winchSpeed", slot, axis);
        if (point == null) return null;
        return mapping.getPoints().stream().anyMatch(p -> p.isEnabled() && p.getIndex()==slot && axis.equals(p.getWinchId())
                && "winchSpeed".equals(p.getField()) && Objects.equals(point.pointId(), p.getId())
                && p.getDataType()==PlcAccessProperties.DataType.INT16 && Objects.equals(p.getAddress(),84+slot)
                && p.getFunctionCode()==3 && "m/min".equals(p.getUnit()))
                ? point : null;
    }

    static boolean fresh(Point point, Instant at) {
        return point!=null && point.valid() && point.value() != null && point.observedAt() != null && !point.observedAt().isAfter(at)
                && Duration.between(point.observedAt(), at).compareTo(MAX_GAP) <= 0;
    }
}
