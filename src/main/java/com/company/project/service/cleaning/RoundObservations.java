package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo.Status;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.AutomaticRunStage;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RoundEvidence;
import com.company.project.domain.bo.telemetry.RoundEvidence.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** 按观测段追加现场变化，在原轮上累计有连续采集证据的等待区间。 */
final class RoundObservations {
    private static final Duration CONTINUITY = Duration.ofSeconds(5);

    record Checkpoint(String source, RoundEvidence active, RoundEvidence ended, RoundWaitOpening.Standby standby) {
        Checkpoint(String source, RoundEvidence active, RoundEvidence ended) { this(source,active,ended,null); }
    }

    private final String run;
    private final Instant started;
    private final List<Phase> phases = new ArrayList<>();
    private final List<Interval> waits = new ArrayList<>();
    private Observation completion;
    private Observation completionFrom;
    private SamplingEvidence.Batch statusBatch;
    private Long statusMapping, statusPolicy;
    private Integer phase;
    private Observation lastZero;
    private int segment;
    private boolean phaseGap;
    private boolean phaseBreak;
    private Instant ended;
    private String waitKind;
    private Instant waitStart;
    private Instant waitThrough;
    private Instant waitSettled;
    private SampleRef beforeEvidence;
    private SampleRef currentEvidence;
    private SamplingEvidence.Batch measurement;
    private Long measurementMapping, measurementPolicy;
    private boolean waitGap;
    private long revision;
    private final OpeningWait opening;
    private String waitState = "PENDING";
    private Long waitSeconds;
    private String waitBasis;

    RoundObservations(String run, Instant started) {
        this(run, started, RoundWaitOpening.unknown());
    }

    RoundObservations(String run, Instant started, OpeningWait opening) {
        this.run = run;
        this.started = started;
        this.opening = opening;
    }

    RoundObservations(RoundEvidence saved) {
        this(saved.runCode(), saved.startedAt(), saved.waitEvidence().opening());
        phases.addAll(saved.phases());
        waits.addAll(saved.waitEvidence().intervals());
        completion = saved.completion();
        completionFrom = saved.completionFrom();
        ended = saved.trajectoryEndedAt();
        waitGap = saved.waitEvidence().hasGap();
        waitSettled = saved.waitEvidence().settledAt();
        waitState = saved.waitEvidence().state();
        waitSeconds = saved.waitEvidence().seconds();
        waitBasis = saved.waitEvidence().basis();
        beforeEvidence = saved.waitEvidence().observedSample();
        phaseGap = saved.phaseGap();
        revision = saved.revision();
        if (waitSettled == null) {
            waitGap = true;
            phaseGap = true;
            revision++;
        }
    }

    void status(PlcDeviceSnapshotBo raw) {
        if (ended != null || raw.sampledAt().isBefore(started)) return;
        var batch = SamplingEvidence.Batch.from(raw);
        if (!batch.newerThan(statusBatch)) return;
        if (!raw.online() || !Objects.equals(statusMapping, raw.acquisition().mappingVersion()) && statusBatch != null
                || statusBatch != null && (!continuous(statusBatch, batch) || !Objects.equals(statusPolicy,raw.acquisition().policyVersion()))) breakPhase();
        statusBatch = batch;
        statusPolicy = raw.acquisition().policyVersion();
        statusMapping = raw.acquisition().mappingVersion();
        if (!raw.online()) return;
        var stagePoint = point(raw, "automaticRunState");
        var stage = stagePoint == null ? null : AutomaticRunStage.decode(stagePoint.value());
        if (stage == null) {
            markPhaseGap();
        } else if (phase == null || stage.ordinal() != phase) {
            var observation = observation(raw, stagePoint.observedAt(), stage.ordinal());
            phases.add(new Phase(observation, phaseBreak));
            phase = stage.ordinal();
            phaseBreak = false;
            revision++;
        }
        var completed = point(raw, "cycleCompleted");
        Boolean bit = completed == null ? null : bit(completed.value());
        if (completion == null && Boolean.TRUE.equals(bit) && lastZero != null
                && completed.observedAt().isAfter(lastZero.observedAt()) && !completed.observedAt().isBefore(started)) {
            completion = observation(raw, completed.observedAt(), 1);
            completionFrom = lastZero;
            revision++;
        }
        if (Boolean.FALSE.equals(bit) && !completed.observedAt().isBefore(started)) {
            if (lastZero == null) revision++;
            lastZero = observation(raw, completed.observedAt(), 0);
        } else lastZero = null;
    }

    private Observation observation(PlcDeviceSnapshotBo raw, Instant at, int value) {
        return new Observation(raw.acquisition().sessionId(), raw.acquisition().mappingVersion(), raw.sequence(), segment, at, value);
    }

    private void breakPhase() {
        segment++;
        lastZero = null;
        markPhaseGap();
    }

    private void markPhaseGap() {
        if (!phaseBreak) {
            phaseGap = true;
            phaseBreak = true;
            phase = null;
            revision++;
        }
    }

    void measurement(PlcDeviceSnapshotBo raw, TelemetrySample sample, boolean stopped, boolean moving, boolean atTurnaround) {
        if (ended != null || raw.sampledAt().isBefore(started)) return;
        var batch = SamplingEvidence.Batch.from(raw);
        if (!batch.newerThan(measurement)) return;
        boolean uninterrupted = continuous(measurement, batch) && Objects.equals(measurementPolicy,raw.acquisition().policyVersion()) && Objects.equals(measurementMapping, raw.acquisition().mappingVersion());
        if (measurement == null ? raw.sampledAt().isAfter(started) : !uninterrupted) gap();
        measurement = batch;
        measurementPolicy = raw.acquisition().policyVersion();
        measurementMapping = raw.acquisition().mappingVersion();
        currentEvidence = new SampleRef(batch.session(),measurementMapping,batch.sequence());
        if (!raw.online()) {
            gap();
            return;
        }
        var status = sample.status();
        boolean eligible = AutomaticTravelTiming.motionEligible(sample);
        boolean exit = sample.operationMode() == OperationMode.MANUAL || status != null && status.statusValid()
                && (status.emergencyActive() || status.systemStatus() == Status.FAULT
                || status.systemStatus() == Status.MAINTENANCE || status.systemStatus() == Status.RESETTING);
        Instant at = raw.sampledAt();
        var category = eligible && stopped ? (atTurnaround ? "TRANSFER" : "PAUSE") : null;
        if (category != null) {
            observe(category, at);
        } else if (moving && eligible) {
            close();
        } else if (exit || !eligible || !moving && !stopped || waitKind != null) {
            gap();
        }
    }

    void end(Instant at, Long configuredIntervalSeconds) {
        if (ended != null) return;
        if (measurement == null || !measurement.at().equals(at)) gap();
        close();
        ended = waitSettled = at;
        if (configuredIntervalSeconds == null || configuredIntervalSeconds < 0) {
            waitState = "INTERVAL_UNKNOWN";
        } else {
            var transfer = unionDuration(waits.stream().filter(value -> "TRANSFER".equals(value.kind())).toList());
            waitSeconds = configuredIntervalSeconds + transfer.plusMillis(500).toSeconds();
            waitState = waitGap ? "ESTIMATED" : "SETTLED";
            waitBasis = Wait.INTERVAL_AND_TRANSFER;
        }
        revision++;
    }

    Instant currentTransferStart() { return "TRANSFER".equals(waitKind) ? waitStart : null; }

    private void observe(String kind, Instant at) {
        if (!kind.equals(waitKind)) {
            close();
            waitStart = at;
            waitKind = kind;
        } else add(waitThrough, at, kind);
        waitThrough = at;
        beforeEvidence = currentEvidence;
        revision++;
    }

    private void close() {
        if (waitKind == null) return;
        waitKind = null;
        waitStart = null;
        waitThrough = null;
        revision++;
    }

    void gap() {
        if (waitSettled != null) return;
        if (!waitGap) {
            waitGap = true;
            revision++;
        }
        close();
    }

    void interrupt() {
        breakPhase();
        gap();
    }

    Observation continuousCompletion() {
        return completion != null && statusBatch != null && completion.segment()==segment
                && Objects.equals(completion.session(),statusBatch.session())
                && Objects.equals(completion.mappingVersion(),statusMapping) ? completion : null;
    }

    private void add(Instant start, Instant end, String kind) {
        if (start == null || !end.isAfter(start)) return;
        int last = waits.size() - 1;
        if (last >= 0 && waits.get(last).kind().equals(kind) && waits.get(last).end().equals(start))
            waits.set(last, new Interval(waits.get(last).start(), end, kind, waits.get(last).startSample(), currentEvidence));
        else waits.add(new Interval(start, end, kind, beforeEvidence, currentEvidence));
    }

    RoundEvidence snapshot() {
        return new RoundEvidence(run, started, revision, phases, completion, completion == null ? lastZero : completionFrom, phaseGap, ended,
                new Wait(waits, waitStart, waitThrough, waitSettled, waitGap, waitState, waitSeconds, beforeEvidence, opening, waitBasis));
    }

    static Duration unionDuration(List<Interval> values) { return RoundEvidence.unionDuration(values); }

    private static boolean continuous(SamplingEvidence.Batch before, SamplingEvidence.Batch after) {
        return before != null && before.session() != null && before.session().equals(after.session())
                && after.sequence()>before.sequence() && after.at().isAfter(before.at()) && Duration.between(before.at(), after.at()).compareTo(CONTINUITY) <= 0;
    }

    private static PlcDeviceSnapshotBo.Point point(PlcDeviceSnapshotBo raw, String field) {
        return raw.points().stream().filter(p -> field.equals(p.field()) && p.index() == 1
                && SamplingEvidence.fresh(p, raw.sampledAt())).findFirst().orElse(null);
    }

    private static Boolean bit(BigDecimal value) {
        if (value == null) return null;
        if (value.compareTo(BigDecimal.ZERO) == 0) return false;
        return value.compareTo(BigDecimal.ONE) == 0 ? true : null;
    }
}
