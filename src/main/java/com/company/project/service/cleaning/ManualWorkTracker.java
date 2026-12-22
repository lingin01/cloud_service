package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation;
import com.company.project.domain.bo.plc.WorkTiming;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/** 有序状态批次确认手动工作段，模式或采集证据中断后重新起段。 */
final class ManualWorkTracker {
    private static final long MAX_GAP_MS = 5000;
    private final Map<String, Observed> sources = new HashMap<>();

    boolean settledForArchive(){return sources.values().stream().noneMatch(v->v.segment()!=null);}
    private enum Motion { MOVING, STOPPED, UNKNOWN }
    private record Evidence(OperationMode mode, Motion motion) { }
    private record Segment(String key, long startedMs, long observedThroughMs, boolean legacy) { }
    private record Observed(SystemWorkObservation frame, Evidence evidence, Segment segment, Legacy legacy) { }
    record Legacy(SystemWorkObservation frame, boolean latched) { }

    Optional<Legacy> observe(PlcDeviceSnapshotBo snapshot, String process, long cutoverMs, boolean legacyAutomatic,
                            Consumer<WorkTiming.Manual> settle) {
        var observation = SystemWorkObservation.from(snapshot, process);
        if (observation.isEmpty()) return Optional.empty();
        var frame = observation.get();
        var previous = sources.get(frame.source());
        if (previous != null && !frame.follows(previous.frame())) {
            return frame.equals(previous.frame()) ? Optional.ofNullable(previous.legacy()) : Optional.empty();
        }

        var evidence = evidence(snapshot);
        var before = previous == null ? null : previous.segment();
        boolean continuous = previous != null && frame.session().equals(previous.frame().session())
                && frame.timeMs() - previous.frame().timeMs() <= MAX_GAP_MS;
        var current = before;
        if (before != null && (!continuous || evidence.motion() != Motion.MOVING)) {
            long through = continuous && evidence.motion() == Motion.STOPPED
                    ? frame.timeMs() : before.observedThroughMs();
            finish(frame.source(), before, through, settle);
            current = null;
        }
        if (evidence.motion() == Motion.MOVING) {
            current = current == null ? start(frame, cutoverMs)
                    : new Segment(current.key(), current.startedMs(), frame.timeMs(), current.legacy());
        }

        var legacy = legacy(frame, evidence, previous, before, current, continuous, legacyAutomatic, cutoverMs);
        sources.put(frame.source(), new Observed(frame, evidence, current, legacy));
        return Optional.ofNullable(legacy);
    }

    void interrupt(String source, Consumer<WorkTiming.Manual> settle) {
        var current = sources.get(source);
        if (current == null || current.segment() == null) return;
        finish(source, current.segment(), current.segment().observedThroughMs(), settle);
        // 保留最后的批次身份，防止停发前已经确认的批次重放后重新起段。
        sources.put(source, new Observed(current.frame(), current.evidence(), null, null));
    }

    private static Segment start(SystemWorkObservation frame, long cutoverMs) {
        String identity = frame.source() + "\n" + frame.session() + "\n" + frame.sequence();
        var key = "MANUAL-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        return new Segment(key, frame.timeMs(), frame.timeMs(), frame.timeMs() < cutoverMs);
    }

    private static void finish(String source, Segment segment, long endMs, Consumer<WorkTiming.Manual> settle) {
        if (segment.legacy() || endMs <= segment.startedMs()) return;
        settle.accept(new WorkTiming.Manual(source, segment.key(),
                List.of(new SystemWorkObservation.Interval(segment.startedMs(), endMs))));
    }

    private static Legacy legacy(SystemWorkObservation frame, Evidence evidence, Observed previous,
                                 Segment before, Segment current, boolean continuous, boolean legacyAutomatic, long cutoverMs) {
        if (frame.timeMs() < cutoverMs) return new Legacy(frame, false);
        if ((current != null && current.legacy()) || (legacyAutomatic && evidence.mode() == OperationMode.AUTO))
            return new Legacy(frame, true);
        boolean leavingLegacyAuto = legacyAutomatic && previous != null && previous.legacy() != null
                && previous.evidence().mode() == OperationMode.AUTO;
        if ((before != null && before.legacy()) || leavingLegacyAuto) {
            var ending = continuous && evidence.mode() != null && evidence.motion() != Motion.UNKNOWN
                    ? SystemWorkObservation.State.STOPPED : SystemWorkObservation.State.UNKNOWN;
            return new Legacy(new SystemWorkObservation(frame.source(), frame.session(), frame.sequence(), frame.timeMs(), ending), true);
        }
        return null;
    }

    private static Evidence evidence(PlcDeviceSnapshotBo snapshot) {
        if (!snapshot.online()) return new Evidence(null, Motion.UNKNOWN);
        Map<String, BigDecimal> single = new HashMap<>();
        Map<Integer, BigDecimal> axesUp = new HashMap<>(), axesDown = new HashMap<>();
        var sampledAt = snapshot.sampledAt();
        var oldest = sampledAt.minusMillis(MAX_GAP_MS);
        for (var point : snapshot.points()) {
            if (!point.valid() || point.field() == null || point.value() == null || point.observedAt() == null || point.observedAt().isAfter(sampledAt)
                    || point.observedAt().isBefore(oldest)) continue;
            switch (point.field()) {
                case "winchUp" -> axesUp.put(point.index(), point.value());
                case "winchDown" -> axesDown.put(point.index(), point.value());
                default -> { if (point.index() == 1) single.put(point.field(), point.value()); }
            }
        }
        var mode = OperationMode.fromFeedback(single.get("operationMode"));
        if (mode == null) return new Evidence(null, Motion.UNKNOWN);
        if (mode == OperationMode.AUTO) return new Evidence(mode, Motion.STOPPED);
        var state = single.get("systemState");
        if (is(state, 2) || is(state, 4) || is(state, 5) || is(single.get("emergency"), 1) || is(single.get("fault"), 1))
            return new Evidence(mode, Motion.STOPPED);
        if (!is(state, 1) && !is(state, 3)) return new Evidence(mode, Motion.UNKNOWN);
        var up = single.get("systemUp");
        var down = single.get("systemDown");
        boolean moving = direction(up, down) || axesUp.entrySet().stream()
                .anyMatch(axis -> direction(axis.getValue(), axesDown.get(axis.getKey())))
                || axesDown.entrySet().stream().anyMatch(axis -> direction(axis.getValue(), axesUp.get(axis.getKey())));
        if (moving) return new Evidence(mode, Motion.MOVING);
        boolean directionsOff = is(up,0) && is(down,0)
                && axesUp.values().stream().allMatch(value -> is(value,0))
                && axesDown.values().stream().allMatch(value -> is(value,0));
        return new Evidence(mode, directionsOff ? Motion.STOPPED : Motion.UNKNOWN);
    }

    private static boolean direction(BigDecimal first, BigDecimal second) {
        return is(first, 1) && (second == null || is(second, 0))
                || is(second, 1) && (first == null || is(first,0));
    }

    private static boolean is(BigDecimal value, int expected) {
        return value != null && value.compareTo(BigDecimal.valueOf(expected)) == 0;
    }
}
