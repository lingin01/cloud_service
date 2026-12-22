package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo.Status;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.service.cleaning.RunHistoryTracker.Motion;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.WorkTiming;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 当前轮的实际运动、折返和终点证据。沿用原方向和高度的实测口径。 */
final class AutomaticTravelTiming {
    enum End {
        BOTTOM, TOP;
        End opposite() { return this == BOTTOM ? TOP : BOTTOM; }
        String leavingDirection() { return this == BOTTOM ? "UP" : "DOWN"; }
    }

    static final String RULE_VERSION = "MEASURED_BOTTOM_UP_TRAVEL_V4";
    private static final Duration FINAL_STOP = Duration.ofMinutes(2);
    private final End start;
    private final Instant startedAt;
    private final List<Interval> motion = new ArrayList<>();
    private final List<Interval> pendingStop = new ArrayList<>();
    private final List<Interval> confirmedStop = new ArrayList<>();
    // 配置只提供行程尺度。实际开轮位置、折返点高度按本轮各轴读数确定。
    private static final BigDecimal END_ZONE = new BigDecimal("0.125");
    private static final BigDecimal RETURN_TOLERANCE = new BigDecimal("0.02");
    private final Map<String,BigDecimal> origin = new LinkedHashMap<>();
    private final Map<String,BigDecimal> furthest = new LinkedHashMap<>();
    private BigDecimal nominalSpan;
    private boolean hasMotion;
    private boolean pivotReached;
    private boolean pivotStopped;
    private boolean returning;
    private boolean abnormal;
    private Instant stoppedAtStart;

    record State(End start, List<Interval> motion, List<Interval> pendingStop, List<Interval> confirmedStop,
                 Map<String,BigDecimal> origin, Map<String,BigDecimal> furthest, BigDecimal nominalSpan,
                 boolean hasMotion, boolean pivotReached, boolean pivotStopped, boolean returning,
                 boolean abnormal, Instant stoppedAtStart) {}

    AutomaticTravelTiming(End start, Instant startedAt) {
        this.start = start;
        this.startedAt = startedAt;
    }

    State checkpoint() {
        return new State(start,List.copyOf(motion),List.copyOf(pendingStop),List.copyOf(confirmedStop),
                Map.copyOf(origin),Map.copyOf(furthest),nominalSpan,hasMotion,pivotReached,pivotStopped,returning,abnormal,stoppedAtStart);
    }

    void restore(State state) {
        motion.addAll(state.motion());
        pendingStop.addAll(state.pendingStop());
        confirmedStop.addAll(state.confirmedStop());
        origin.putAll(state.origin());
        furthest.putAll(state.furthest());
        nominalSpan=state.nominalSpan();
        hasMotion=state.hasMotion();
        pivotReached=state.pivotReached();
        pivotStopped=state.pivotStopped();
        returning=state.returning();
        abnormal=state.abnormal();
        stoppedAtStart=state.stoppedAtStart();
    }

    static End candidate(BigDecimal height, BigDecimal bottom, BigDecimal top) {
        if (height == null || height.signum() < 0 || bottom == null || top == null || top.compareTo(bottom) <= 0) return null;
        var margin = top.subtract(bottom).multiply(END_ZONE);
        if (height.subtract(bottom).abs().compareTo(margin) <= 0) return End.BOTTOM;
        if (height.subtract(top).abs().compareTo(margin) <= 0) return End.TOP;
        return null;
    }

    void anchor(TelemetrySample parked, BigDecimal bottom, BigDecimal top) {
        if (parked == null || bottom == null || top == null || top.compareTo(bottom) <= 0) return;
        nominalSpan = top.subtract(bottom);
        for (var axis : parked.winches()) {
            if (axis.winchId() == null || axis.winchId().isBlank() || !axis.heightValid() || axis.heightMeters()==null) continue;
            origin.put(axis.winchId(), axis.heightMeters());
            furthest.put(axis.winchId(), axis.heightMeters());
        }
    }

    End observedEnd(TelemetrySample sample, End candidate) {
        if (candidate == null || origin.isEmpty()) return candidate;
        // 开轮缺测的轴没有实测起点，恢复后仍参与端点一致性判断，不推算它的起始高度。
        if (!RunHistoryTracker.participants(sample).containsAll(origin.keySet())) return null;
        for (var axis : sample.winches()) {
            if (!origin.containsKey(axis.winchId()) || !axis.heightValid() || axis.heightMeters()==null) continue;
            var travel = axis.heightMeters().subtract(origin.get(axis.winchId()));
            if (start == End.TOP) travel = travel.negate();
            if (candidate == start && travel.abs().compareTo(nominalSpan.multiply(RETURN_TOLERANCE)) > 0
                    || candidate != start && travel.signum() <= 0) return null;
        }
        return candidate;
    }

    void recordEndpoints(Map<String,Object> configuration) {
        if (origin.isEmpty()) return;
        configuration.put("departureHeightsM", Map.copyOf(origin));
        if (pivotReached && returning) configuration.put("turnaroundHeightsM", Map.copyOf(furthest));
    }

    boolean hasMotion() { return hasMotion; }
    boolean returning() { return returning; }
    boolean pivotReached() { return pivotReached; }
    boolean abnormal() { return abnormal; }
    boolean startsAtTop() { return start == End.TOP; }
    boolean atTurnaround(End end) { return end == start.opposite(); }

    static boolean departs(End from, Motion motion, TelemetrySample before, TelemetrySample current, boolean previouslyLevel) {
        return from == End.BOTTOM && motionEligible(before) && motionEligible(current)
                && (previouslyLevel || before.winches().stream().filter(w -> w.winchId()!=null && !w.winchId().isBlank())
                        .allMatch(w -> "STOP".equals(w.direction())))
                && motion.agreesWith(before,current) && motion.up()
                && current.winches().stream().anyMatch(w -> "UP".equals(w.direction()));
    }

    AutomaticRunLifecycle.Direction expectedDirection() {
        var direction = returning || pivotStopped ? start.opposite().leavingDirection() : start.leavingDirection();
        return AutomaticRunLifecycle.Direction.valueOf(direction);
    }

    WorkTiming.Automatic result() { return new WorkTiming.Automatic(motion, confirmedStop); }

    void lostContinuity() { stoppedAtStart = null; }

    /** 系统同段仅计一次。终端减速时本帧可已报待机，前一帧仍须处于有效自动阶段。 */
    Interval movement(Instant previousAt, Instant now, TelemetrySample previous, TelemetrySample current,
                      Motion change) {
        if (!motionEligible(previous) || !motionEligible(current) || change.stopped()
                || !change.agreesWith(previous,current)) return null;
        hasMotion = true;
        var interval = interval(previousAt, now);
        if (interval != null) append(motion, interval);
        return interval;
    }

    String observe(End beforeEnd, End end, Motion change, TelemetrySample previous,
                   TelemetrySample current, boolean endedByField) {
        if (!motionEligible(previous) || !motionEligible(current) || !change.agreesWith(previous,current)) {
            lostContinuity();
            return null;
        }
        beforeEnd = observedEnd(previous, beforeEnd);
        end = observedEnd(current, end);
        if (!returning) for (var axis : current.winches()) {
            if (axis.heightValid() && axis.heightMeters()!=null && origin.containsKey(axis.winchId())) furthest.merge(axis.winchId(), axis.heightMeters(),
                    start == End.BOTTOM ? BigDecimal::max : BigDecimal::min);
        }
        boolean stopped = change.stoppedAt(current);
        boolean outgoing = start == End.BOTTOM ? change.up() : change.down();
        boolean incoming = start == End.BOTTOM ? change.down() : change.up();
        if (outgoing && !incoming) {
            if (!returning && pivotStopped) {
                // 高处停顿后继续同向运动，先前的暂停不属于本次折返停留。
                pendingStop.clear();
                pivotStopped=false;
            }
            if (returning && end != start) {
                abnormal = true;
                if (!pivotReached) returning = false;
            }
            if (!returning && end == start.opposite()) pivotReached = true;
        }
        if (!returning && hasMotion && end == start.opposite() && stopped) {
            pivotReached = true;
            pivotStopped = true;
            if (beforeEnd == end && change.stoppedAt(previous)) {
                var dwell = interval(previous.sampledAt(), current.sampledAt());
                if (dwell != null) append(pendingStop, dwell);
            }
        }
        if (incoming && !outgoing && !returning) {
            returning = true;
            if (pivotReached) pendingStop.forEach(interval -> append(confirmedStop, interval));
            pendingStop.clear();
        }
        if (!returning || end != start || !stopped) {
            stoppedAtStart = null;
            return null;
        }
        if (stoppedAtStart == null) stoppedAtStart = current.sampledAt();
        if (!endedByField && (current.status()==null || Status.STANDBY != current.status().systemStatus()
                || !"D201".equals(current.status().source()))
                && Duration.between(stoppedAtStart, current.sampledAt()).compareTo(FINAL_STOP) < 0) return null;
        return pivotReached ? "TRAVEL_COMPLETED" : "EARLY_RETURN";
    }

    static boolean sameAcquisition(PlcDeviceSnapshotBo previous, PlcDeviceSnapshotBo current, Duration window) {
        if (previous == null || !previous.online() || !current.online()) return false;
        var before = previous.acquisition();
        var after = current.acquisition();
        var elapsed = Duration.between(previous.sampledAt(), current.sampledAt());
        return !elapsed.isNegative() && !elapsed.isZero() && elapsed.compareTo(window) <= 0
                && Objects.equals(before.sessionId(), after.sessionId())
                && Objects.equals(before.mappingVersion(), after.mappingVersion())
                && Objects.equals(before.policyVersion(), after.policyVersion());
    }

    static boolean motionEligible(TelemetrySample sample) {
        var status = sample == null ? null : sample.status();
        return status != null && sample.operationMode() == OperationMode.AUTO && status.online() && status.statusValid()
                && !status.emergencyActive()
                && (status.systemStatus() == Status.RUNNING || status.systemStatus() == Status.STANDBY
                    || status.systemStatus() == Status.TOP_WAIT);
    }

    private Interval interval(Instant previousAt, Instant now) {
        long begin = Math.max(previousAt.toEpochMilli(), startedAt.toEpochMilli());
        return now.toEpochMilli() <= begin ? null : new Interval(begin, now.toEpochMilli());
    }

    /** 区间按采样时间追加，合并相邻证据可避免长运行按原采样频率占用内存。 */
    private static void append(List<Interval> values, Interval interval) {
        int lastIndex = values.size() - 1;
        if (lastIndex < 0 || values.get(lastIndex).endMs() < interval.startMs()) values.add(interval);
        else {
            var last = values.get(lastIndex);
            values.set(lastIndex, new Interval(last.startMs(), Math.max(last.endMs(), interval.endMs())));
        }
    }
}
