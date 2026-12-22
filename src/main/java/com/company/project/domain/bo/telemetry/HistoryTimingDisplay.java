package com.company.project.domain.bo.telemetry;

import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.CleaningSettingsBo;
import java.math.BigDecimal;
import java.util.Map;
import com.company.project.domain.bo.telemetry.RunHistoryBo.HistoricalTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;

/** 历史列表、单轮概况和两种导出使用同一份已归档用时。 */
public record HistoryTimingDisplay(String motion, String waiting) {
    public record Value(Long seconds, String explanation, String page) {
        public static Value reviewed(long seconds) {
            if (seconds < 0) throw new IllegalArgumentException("核定时长不能为负数");
            return new Value(seconds, "现场确认", duration(seconds));
        }
        public String exported() { return seconds == null ? "—" : duration(seconds); }
    }
    public record Values(Value motion, Value waiting) {}

    public record Breakdown(String motionSource, String waitSource, Long transferMillis, Long betweenRoundsMillis,
                            Long configuredIntervalSeconds, java.time.Instant completedFeedbackAt) {}

    public static Breakdown breakdown(Run run) {
        var values=resolve(run);
        var round=run.roundEvidence();
        var wait=round==null?null:round.waitEvidence();
        var opening=wait==null?null:wait.opening();
        var applied=run.configuration().get("settingsApplied");
        Long interval=applied instanceof CleaningSettingsBo settings?settings.intervalSeconds()
                :applied instanceof Map<?,?> settings?seconds(settings.get("intervalSeconds")):null;
        Long transfer=null;
        if (wait!=null) {
            var confirmed=wait.intervals().stream().filter(i->"TRANSFER".equals(i.kind())).toList();
            if (!confirmed.isEmpty() || wait.complete() && RoundEvidence.Wait.INTERVAL_AND_TRANSFER.equals(wait.basis()))
                transfer=RoundEvidence.unionDuration(confirmed).toMillis();
        }
        return new Breakdown(values.motion().explanation(),values.waiting().explanation(),transfer,
                opening!=null && "INTERVAL".equals(opening.basis())?opening.millis():null,valid(interval)?interval:null,
                round==null || round.completion()==null?null:round.completion().observedAt());
    }

    public static HistoryTimingDisplay from(Run run) {
        var values = resolve(run);
        return new HistoryTimingDisplay(values.motion().page(), values.waiting().page());
    }

    public static Values resolve(Run run) {
        var history = run.configuration().get(RunHistoryBo.HISTORICAL_TIMING_KEY);
        var timing = history instanceof HistoricalTiming value ? value : null;
        var round = run.roundEvidence();
        return new Values(motionValue(run, timing), waitValue(round == null ? null : round.waitEvidence(),
                timing, run.endedAt() != null, configuredWait(run.configuration().get("settingsApplied"))));
    }

    private static Value missing(String reason) {
        return new Value(null, reason, "记录不足".equals(reason) ? "— · 记录不足" : reason);
    }
    private static Value estimate(long seconds) {
        return new Value(seconds, "计划估算", "预计 " + duration(seconds));
    }

    private static Long configuredWait(Object applied) {
        Long interval;
        Long dwell;
        if (applied instanceof CleaningSettingsBo settings) {
            interval = settings.intervalSeconds();
            dwell = seconds(settings.topDwellSeconds());
        } else if (applied instanceof Map<?, ?> settings) {
            interval = seconds(settings.get("intervalSeconds"));
            dwell = seconds(settings.get("topDwellSeconds"));
        } else return null;
        if (!valid(interval) || !valid(dwell) || interval > Long.MAX_VALUE - dwell) return null;
        return interval + dwell;
    }

    private static Long seconds(Object value) {
        if (!(value instanceof Number number)) return null;
        try { return new BigDecimal(number.toString()).longValueExact(); }
        catch (NumberFormatException | ArithmeticException invalid) { return null; }
    }

    private static String configuredDuration(long seconds) {
        long hours = seconds / 3600, minutes = seconds % 3600 / 60, rest = seconds % 60;
        return (hours > 0 ? hours + "小时" : "") + (minutes > 0 ? minutes + "分" : "")
                + (rest > 0 || seconds == 0 ? rest + "秒" : "");
    }

    private static Value motionValue(Run run, HistoricalTiming timing) {
        if (RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())) return new Value(null, "仅上行归档", "—");
        if (run.endedAt() != null && timing != null && "MANUAL_REVIEW".equals(timing.motionBasis())
                && valid(timing.motionSeconds())) {
            String raw = run.motionDurationSeconds() == null || !WorkTiming.BASIS.equals(run.timingBasis()) ? ""
                    : "，原始运动 " + BigDecimal.valueOf(run.settledMotionMs(), 3).toPlainString() + " 秒";
            return new Value(timing.motionSeconds(), "人工核定" + raw, duration(timing.motionSeconds()));
        }
        Long seconds = run.motionDurationSeconds();
        if (seconds != null) {
            if (WorkTiming.PLAN_ESTIMATE.equals(run.timingBasis())) return estimate(seconds);
            if (Boolean.TRUE.equals(run.configuration().get("hasDataGap")))
                return new Value(seconds, "仅已采区间，记录不完整", "已采 " + duration(seconds));
            return new Value(seconds, "已确认", duration(seconds));
        }
        if (timing != null && valid(timing.motionSeconds())) {
            if ("ESTIMATED".equals(timing.motionBasis())) return estimate(timing.motionSeconds());
            if ("RECORDED".equals(timing.motionBasis()))
                return new Value(timing.motionSeconds(), "已记录", "已记录 " + duration(timing.motionSeconds()));
        }
        return missing("记录不足");
    }

    private static Value waitValue(RoundEvidence.Wait wait, HistoricalTiming timing, boolean ended, Long configured) {
        if (wait != null && wait.complete() && valid(wait.seconds()))
            return new Value(wait.seconds(), RoundEvidence.Wait.INTERVAL_AND_TRANSFER.equals(wait.basis())
                    ? "设定间隔与实际中转之和" : "已确认", duration(wait.seconds()));
        if (wait != null && RoundEvidence.Wait.INTERVAL_AND_TRANSFER.equals(wait.basis()) && wait.hasGap() && valid(wait.seconds()))
            return new Value(wait.seconds(), "设定间隔与已采中转之和，记录不完整", duration(wait.seconds()) + "（中转只计已采时段）");
        if (wait != null && "PENDING".equals(wait.state()))
            return missing(ended ? "整轮等待用时未核实" : wait.hasGap() ? "待结算 · 记录不完整" : "待结算");
        if (wait != null && "ESTIMATED".equals(wait.state()) && valid(wait.seconds()))
            return new Value(wait.seconds(), "估算", "估算 " + duration(wait.seconds()));
        // 仅旧档无等待观测时沿用设定值，不替代中转缺口。
        if (wait == null && configured != null)
            return new Value(configured, "设定间隔与顶部设定之和", configuredDuration(configured));
        if (timing != null && "ESTIMATED".equals(timing.waitBasis()) && valid(timing.waitSeconds()))
            return estimate(timing.waitSeconds());
        if (wait != null && "INTERVAL_UNKNOWN".equals(wait.state())) return missing("缺少开轮时的设定间隔");
        if (wait != null && "OPENING_UNKNOWN".equals(wait.state())) return missing("轮前间隔未确认");
        if (wait != null && "INCOMPLETE".equals(wait.state())) return missing("轮内等待记录不足");
        return missing(wait != null && wait.hasGap() ? "记录不完整" : "记录不足");
    }

    private static boolean valid(Long seconds) { return seconds != null && seconds >= 0; }

    private static String duration(long seconds) {
        long hours = seconds / 3600;
        return (hours == 0 ? "" : hours + "小时") + (seconds % 3600 / 60) + "分" + (seconds % 60) + "秒";
    }
}
