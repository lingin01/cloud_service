package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.repository.cleaning.HistoricalCalculations;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.WorkTiming;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 从归属明确的原始批次回放运动。筛选后的拉力点不作为行程证据。 */
public final class HistoricalWorkEvidence implements HistoricalCalculations.Automatic {
    private static final Duration MAX_GAP = Duration.ofSeconds(5);
    private final Device calibration;
    private final Long mapping;
    private final Long policy;
    private final boolean encoderReferenceKnown;
    private final Instant start;
    private final Instant end;
    private final Set<Integer> archivedSlots = new HashSet<>();
    private final CleaningDeviceConverter converter = new CleaningDeviceConverter();
    private final List<Interval> motion = new ArrayList<>();
    private final List<Interval> work = new ArrayList<>();
    private Frame previous;
    private AutomaticTravelTiming segment;
    private AutomaticTravelTiming.End initialEnd;
    private boolean anchored;
    private boolean broken;
    private boolean wentUp;
    private boolean wentDown;
    private Instant firstEvidence;
    private Instant lastEvidence;

    public HistoricalWorkEvidence(Instant start, Instant end, Device calibration, Long mapping, Long policy,
                                  boolean encoderReferenceKnown) {
        this.start = start;
        this.end = end;
        this.calibration = calibration;
        this.mapping = mapping;
        this.policy = policy;
        this.encoderReferenceKnown = encoderReferenceKnown;
        archivedSlots.addAll(calibration.getEncoderBottomCounts().keySet());
        archivedSlots.addAll(calibration.getVerifiedLowestEncoderCounts().keySet());
    }

    private record Frame(Capture capture, TelemetrySample sample, AutomaticTravelTiming.End endpoint) { }

    public void accept(Capture capture) {
        var raw = capture.snapshot();
        var at = raw.sampledAt();
        if (at.isBefore(start.minus(MAX_GAP)) || at.isAfter(end.plus(MAX_GAP))) return;
        if (previous!=null && !previous.sample().sampledAt().isBefore(end)) return;
        if (!raw.online()) { interrupt(at); return; }
        var group = raw.acquisition().group();
        if (group != PlcAcquisition.Group.RUNTIME && group != PlcAcquisition.Group.LEGACY) {
            if (group == PlcAcquisition.Group.ALARM && raw.points().stream().anyMatch(point -> fresh(point, at)
                    && Set.of("fault", "emergency").contains(point.field()) && point.value().compareTo(BigDecimal.ONE) == 0))
                interrupt(at);
            return;
        }
        if (raw.acquisition().stateOnly()) {
            if (raw.points().stream().anyMatch(point -> fresh(point, at) && "operationMode".equals(point.field())
                    && OperationMode.fromFeedback(point.value()) != OperationMode.AUTO)) interrupt(at);
            else if (raw.points().stream().anyMatch(point -> fresh(point, at) && "systemState".equals(point.field())
                    && !eligibleStatus(point.value()))) interrupt(at);
            return;
        }
        if (group != PlcAcquisition.Group.LEGACY && !raw.acquisition().readGroups().contains(PlcReadGroup.HEIGHT_SPEED)) return;
        if (firstEvidence == null || at.isBefore(firstEvidence)) firstEvidence = at;
        if (lastEvidence == null || at.isAfter(lastEvidence)) lastEvidence = at;
        var current = frame(capture);
        if (current == null) { interrupt(at); return; }
        if (previous != null && !continuous(previous, current)) interrupt(at);
        if (previous == null || !at.isAfter(start) && current.endpoint()!=null && stopped(current.sample())) {
            begin(current);
            return;
        }
        var change = RunHistoryTracker.motionBetween(previous.sample(), current.sample());
        if (!change.agreesWith(previous.sample(), current.sample())) {
            interrupt(at);
            begin(current);
            return;
        }
        var moved = segment.movement(previous.sample().sampledAt(), at, previous.sample(), current.sample(), change);
        if (moved != null && moved.startMs() < end.toEpochMilli()) {
            wentUp |= change.up();
            wentDown |= change.down();
        }
        segment.observe(previous.endpoint(), current.endpoint(), change,
                previous.sample(), current.sample(), false);
        previous = current;
    }

    private Frame frame(Capture capture) {
        var raw = capture.snapshot();
        var acq = raw.acquisition();
        if (mapping == null || !mapping.equals(acq.mappingVersion()) || acq.sessionId() == null
                || policy != null && !policy.equals(acq.policyVersion())) return null;
        var points = raw.points().stream().filter(point -> fresh(point, raw.sampledAt()))
                .filter(point -> encoderReferenceKnown || !"encoderCount".equals(point.field())
                        || calibration.getVerifiedLowestEncoderCounts().containsKey(point.index())).toList();
        if (points.stream().noneMatch(point -> "systemState".equals(point.field()) && point.index() == 1
                && eligibleStatus(point.value()))) return null;
        var modes = points.stream().filter(point -> point.index()==1 && "operationMode".equals(point.field()))
                .map(point -> OperationMode.fromFeedback(point.value())).distinct().toList();
        if (modes.size()!=1 || modes.get(0)!=OperationMode.AUTO
                || acq.group()!=PlcAcquisition.Group.LEGACY && !raw.operationModeAligned()) return null;
        var clean = new PlcDeviceSnapshotBo(raw.deviceId(), true, raw.sequence(), raw.sampledAt(), points,
                raw.operationModeAligned(), raw.operationModeObservedAt(), acq);
        var sample = converter.toRealtime(clean, previous == null ? null : previous.sample(), calibration)
                .withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
        if (!AutomaticTravelTiming.motionEligible(sample) || !RunHistoryTracker.validPosition(sample)) return null;
        var expected = acq.expectedRopeSensors().keySet();
        if (archivedSlots.isEmpty() && expected.isEmpty() || !RunHistoryTracker.participants(sample).containsAll(expected)) return null;
        for (int slot : archivedSlots) if (slot < 1 || slot > sample.winches().size()
                || sample.winches().get(slot-1).winchId().isBlank()) return null;
        if (sample.winches().stream().anyMatch(w -> !w.winchId().isBlank()
                && !Set.of("UP", "DOWN", "STOP").contains(w.direction()))) return null;
        return new Frame(capture, sample, RunHistoryTracker.endpoint(sample, calibration.getHeightMin(), calibration.getHeightMax()));
    }

    private static boolean fresh(PlcDeviceSnapshotBo.Point point, Instant at) {
        return point.valid() && point.field()!=null && point.value()!=null && point.observedAt()!=null
                && !point.observedAt().isAfter(at) && !point.observedAt().isBefore(at.minus(MAX_GAP));
    }

    private static boolean eligibleStatus(BigDecimal value) {
        return value.compareTo(BigDecimal.ONE)==0 || value.compareTo(BigDecimal.valueOf(2))==0;
    }

    private static boolean continuous(Frame before, Frame after) {
        return before.capture().process().equals(after.capture().process())
                && after.capture().snapshot().sequence() > before.capture().snapshot().sequence()
                && AutomaticTravelTiming.sameAcquisition(before.capture().snapshot(), after.capture().snapshot(), MAX_GAP)
                && RunHistoryTracker.participants(before.sample()).equals(RunHistoryTracker.participants(after.sample()));
    }

    private void begin(Frame current) {
        if (!broken && !current.sample().sampledAt().isAfter(start)) {
            initialEnd = current.endpoint();
            anchored = initialEnd != null && stopped(current.sample());
        }
        var endpoint = current.endpoint()==null ? AutomaticTravelTiming.End.BOTTOM : current.endpoint();
        segment = new AutomaticTravelTiming(endpoint, start);
        segment.anchor(current.sample(),calibration.getHeightMin(),calibration.getHeightMax());
        previous = current;
    }

    private static boolean stopped(TelemetrySample sample) {
        return sample.winches().stream().filter(w -> !w.winchId().isBlank()).allMatch(w -> "STOP".equals(w.direction()));
    }

    private void interrupt(Instant at) {
        if (!at.isBefore(start) && !at.isAfter(end)) broken = true;
        if (segment != null) add(segment.result());
        segment = null;
        previous = null;
    }

    private void add(WorkTiming.Automatic intervals) {
        clip(intervals.motionIntervals(), motion);
        clip(intervals.workIntervals(), work);
    }

    private void clip(List<Interval> input, List<Interval> output) {
        for (var window : input) {
            long from = Math.max(start.toEpochMilli(), window.startMs());
            long to = Math.min(end.toEpochMilli(), window.endMs());
            if (from < to) output.add(new Interval(from,to));
        }
    }

    public Result finish() {
        boolean reachedEnd = previous!=null && !previous.sample().sampledAt().isBefore(end)
                && segment.observedEnd(previous.sample(),previous.endpoint())==initialEnd && stopped(previous.sample());
        boolean complete = anchored && !broken && wentUp && wentDown && reachedEnd && segment.pivotReached();
        if (segment != null) add(segment.result());
        String reason = complete ? null : mapping==null ? "ARCHIVED_MAPPING_MISSING" : firstEvidence==null ? "NO_RAW_FRAMES"
                : broken ? "DISCONTINUOUS_OR_INVALID_FRAMES" : !anchored ? "START_ENDPOINT_UNVERIFIED"
                : !wentUp ? "UPWARD_EVIDENCE_MISSING" : !wentDown ? "DOWNWARD_EVIDENCE_MISSING" : "RETURN_ENDPOINT_UNVERIFIED";
        return new Result(complete,reason,firstEvidence,lastEvidence,new WorkTiming.Automatic(motion,work));
    }

    public static final class ManualReplay implements HistoricalCalculations.Manual {
        private final ManualWorkTracker tracker = new ManualWorkTracker();
        private final List<Interval> intervals = new ArrayList<>();
        public void accept(Capture capture) {
            tracker.observe(capture.snapshot(),capture.process(),Long.MIN_VALUE,false,segment -> intervals.addAll(segment.intervals()));
        }
        public List<Interval> finish(String source) {
            tracker.interrupt(source,segment -> intervals.addAll(segment.intervals()));
            return List.copyOf(intervals);
        }
    }
}
