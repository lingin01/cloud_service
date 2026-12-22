package com.company.project.domain.bo.plc;

import com.company.project.domain.bo.OperationMode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 整机计时只消费有序状态反馈与断连边沿。 */
public record SystemWorkObservation(String source, String session, long sequence, long timeMs, State state) {
    private static final long MAX_INTERVAL_MS = 5000;
    public enum State { WORKING, STOPPED, RESETTING, UNKNOWN }
    public record Interval(long startMs, long endMs) { }

    public static Optional<SystemWorkObservation> from(PlcDeviceSnapshotBo snapshot, String process) {
        var acquisition = snapshot.acquisition();
        boolean stateGroup = acquisition.readGroups().contains(PlcReadGroup.RUN_STATE);
        boolean runtimeGroup = acquisition.group() == PlcAcquisition.Group.RUNTIME
                || acquisition.group() == PlcAcquisition.Group.LEGACY;
        if (acquisition.sessionId() == null || snapshot.sampledAt() == null || !runtimeGroup
                || snapshot.online() && !stateGroup) return Optional.empty();
        String session = process + "/" + acquisition.sessionId() + "/"
                + acquisition.mappingVersion() + "/" + acquisition.policyVersion();
        var state = snapshot.online() ? classify(snapshot) : State.UNKNOWN;
        return Optional.of(new SystemWorkObservation(snapshot.deviceId(),session,snapshot.sequence(),
                snapshot.sampledAt().toEpochMilli(),state));
    }

    public boolean follows(SystemWorkObservation previous) {
        return session.equals(previous.session)
                ? sequence > previous.sequence && timeMs >= previous.timeMs
                : timeMs > previous.timeMs;
    }

    public boolean continuousWith(SystemWorkObservation previous) {
        return session.equals(previous.session) && sequence > previous.sequence && timeMs >= previous.timeMs
                && timeMs - previous.timeMs <= MAX_INTERVAL_MS && state != State.UNKNOWN && previous.state != State.UNKNOWN;
    }

    public Optional<Interval> workSince(SystemWorkObservation previous) {
        if (previous == null || !continuousWith(previous) || previous.state != State.WORKING || timeMs <= previous.timeMs)
            return Optional.empty();
        return Optional.of(new Interval(previous.timeMs,timeMs));
    }

    private static State classify(PlcDeviceSnapshotBo snapshot) {
        Map<String, BigDecimal> values = new HashMap<>();
        boolean moving = false;
        for (var point : snapshot.points()) {
            if (!point.valid() || point.value() == null || !recent(point.observedAt(),snapshot.sampledAt())) continue;
            if (point.index() == 1) values.put(point.field(),point.value());
            if (is(point.value(),1) && ("winchUp".equals(point.field()) || "winchDown".equals(point.field())
                    || "systemUp".equals(point.field()) || "systemDown".equals(point.field()))) moving = true;
        }
        BigDecimal system = values.get("systemState");
        if (is(system,5)) return State.RESETTING;
        if (is(system,2) || is(system,4) || is(values.get("emergency"),1)) return State.STOPPED;
        var mode = OperationMode.fromFeedback(values.get("operationMode"));
        if (is(system,3)) return mode == OperationMode.MANUAL && moving ? State.WORKING : State.STOPPED;
        if (!is(system,1)) return State.UNKNOWN;
        if (mode == OperationMode.MANUAL) {
            return !moving && is(values.get("systemUp"),0) && is(values.get("systemDown"),0)
                    ? State.STOPPED : State.WORKING;
        }
        if (mode != OperationMode.AUTO) return State.UNKNOWN;
        var active = values.get("automaticCycleActive");
        if (is(active,0)) return State.STOPPED;
        var stage = AutomaticRunStage.decode(values.get("automaticRunState"));
        if (stage == AutomaticRunStage.WAITING && !moving) return State.STOPPED;
        if (moving || is(active,1) || stage == AutomaticRunStage.ASCENDING
                || stage == AutomaticRunStage.TOP_STAY || stage == AutomaticRunStage.DESCENDING) return State.WORKING;
        return State.UNKNOWN;
    }

    private static boolean recent(Instant point, Instant snapshot) {
        return point != null && !point.isAfter(snapshot) && !point.isBefore(snapshot.minusMillis(MAX_INTERVAL_MS));
    }

    private static boolean is(BigDecimal value, int code) {
        return value != null && value.compareTo(BigDecimal.valueOf(code)) == 0;
    }
}
