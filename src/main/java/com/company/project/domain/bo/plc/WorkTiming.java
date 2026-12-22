package com.company.project.domain.bo.plc;

import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 有现场证据的工作区间，使用采样的 Unix 毫秒并按半开区间结算。 */
public final class WorkTiming {
    public static final String BASIS = "CONFIRMED_MOTION";
    public static final String PLAN_ESTIMATE = "ESTIMATED_FROM_PLAN";

    private WorkTiming() {}

    public record Automatic(List<Interval> motionIntervals, List<Interval> workIntervals) {
        public Automatic {
            motionIntervals = union(motionIntervals);
            var work = new ArrayList<>(Objects.requireNonNull(workIntervals));
            work.addAll(motionIntervals);
            workIntervals = union(work);
        }

        public long motionMs() {
            return motionIntervals.stream().mapToLong(interval -> interval.endMs() - interval.startMs()).sum();
        }
    }

    public record Manual(String source, String segmentKey, List<Interval> intervals) {
        public Manual {
            if (source == null || source.isBlank() || segmentKey == null || segmentKey.isBlank())
                throw new IllegalArgumentException("手动工作段缺少来源或段编号");
            intervals = union(intervals);
        }
    }

    private static List<Interval> union(List<Interval> intervals) {
        var ordered = Objects.requireNonNull(intervals).stream()
                .sorted(Comparator.comparingLong(Interval::startMs)).toList();
        var merged = new ArrayList<Interval>();
        for (var interval : ordered) {
            if (interval.endMs() <= interval.startMs())
                throw new IllegalArgumentException("工作区间结束时间须晚于开始时间");
            if (merged.isEmpty() || merged.get(merged.size() - 1).endMs() < interval.startMs()) {
                merged.add(interval);
            } else {
                int last = merged.size() - 1;
                var previous = merged.get(last);
                merged.set(last, new Interval(previous.startMs(), Math.max(previous.endMs(), interval.endMs())));
            }
        }
        return List.copyOf(merged);
    }
}
