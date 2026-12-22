package com.company.project.domain.bo.telemetry;

import java.time.Instant;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;

/** 同轮的现场阶段、完成标志和等待证据随采样身份一起持久化。 */
public record RoundEvidence(String runCode, Instant startedAt, long revision, List<Phase> phases,
                            Observation completion, Observation completionFrom, boolean phaseGap, Instant trajectoryEndedAt, Wait waitEvidence) {
    public RoundEvidence { phases = List.copyOf(phases); }
    public record Observation(String session, Long mappingVersion, long sequence, int segment, Instant observedAt, int raw) {}
    public record Phase(Observation observation, boolean afterGap) {}
    public record SampleRef(String session, Long mappingVersion, long sequence) {}
    public record Interval(Instant start, Instant end, String kind, SampleRef startSample, SampleRef endSample) {
        public Interval(Instant start, Instant end, String kind) { this(start,end,kind,null,null); }
    }
    public record OpeningWait(String basis, String previousRun, Instant previousEnd, Long millis) {}
    public static Duration unionDuration(List<Interval> values) {
        Instant from = null, through = null;
        Duration sum = Duration.ZERO;
        for (var value : values.stream().sorted(Comparator.comparing(Interval::start)).toList()) {
            if (!value.end().isAfter(value.start())) continue;
            if (through == null || value.start().isAfter(through)) {
                if (from != null) sum = sum.plus(Duration.between(from, through));
                from = value.start();
                through = value.end();
            } else if (value.end().isAfter(through)) through = value.end();
        }
        return from == null ? sum : sum.plus(Duration.between(from, through));
    }

    public record Wait(List<Interval> intervals, Instant openedAt, Instant observedThrough, Instant settledAt,
                       boolean hasGap, String state, Long seconds, SampleRef observedSample, OpeningWait opening,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String basis) {
        public static final String INTERVAL_AND_TRANSFER = "CONFIGURED_INTERVAL_OBSERVED_TRANSFER";
        public Wait(List<Interval> intervals, Instant openedAt, Instant observedThrough, Instant settledAt,
                    boolean hasGap, String state, Long seconds, SampleRef observedSample, OpeningWait opening) {
            this(intervals,openedAt,observedThrough,settledAt,hasGap,state,seconds,observedSample,opening,null);
        }
        public Wait(List<Interval> intervals, Instant openedAt, Instant observedThrough, Instant settledAt,
                    boolean hasGap, String state, Long seconds, SampleRef observedSample) {
            this(intervals,openedAt,observedThrough,settledAt,hasGap,state,seconds,observedSample,null);
        }
        public Wait(List<Interval> intervals, Instant openedAt, Instant observedThrough, Instant settledAt,
                    boolean hasGap, String state, Long seconds) {
            this(intervals,openedAt,observedThrough,settledAt,hasGap,state,seconds,null);
        }
        public Wait {
            intervals = List.copyOf(intervals);
            // 旧站点等待触发器会把同一个区间合计统一标成 ESTIMATED。
            if (INTERVAL_AND_TRANSFER.equals(basis) && !hasGap && settledAt != null && seconds != null
                    && "ESTIMATED".equals(state)) state = "SETTLED";
        }
        public boolean complete() { return "SETTLED".equals(state) && !hasGap; }
    }
}
