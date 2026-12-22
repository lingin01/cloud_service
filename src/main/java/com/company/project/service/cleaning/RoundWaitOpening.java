package com.company.project.service.cleaning;

import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.telemetry.RoundEvidence.OpeningWait;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** 从实际端点出发时，按该次起步的已生效参数和上一轮到底后的观测归属轮前间隔。 */
final class RoundWaitOpening {
    private static final ZoneId SITE = ZoneId.of("Asia/Shanghai");
    private static final Duration SAMPLE_WINDOW = Duration.ofSeconds(5);
    record Standby(String previousRun, Instant endedAt, boolean hasGap) {
        Standby withGap() { return hasGap ? this : new Standby(previousRun, endedAt, true); }
    }

    static OpeningWait resolve(Instant started, Object applied, Standby standby) {
        LocalTime startTime;
        Long interval = intervalSeconds(applied);
        if (applied instanceof CleaningSettingsBo settings) {
            startTime = settings.startTime();
        } else if (applied instanceof Map<?,?> map && map.get("startTime") instanceof String time) {
            // 归档输入重新投递时，配置快照的对象字段由 JSON 还原成 Map。
            try { startTime = LocalTime.parse(time); }
            catch (DateTimeParseException invalid) { return unknown(); }
        } else return unknown();
        if (startTime == null) return unknown();
        var local = started.atZone(SITE);
        var timer = local.toLocalDate().atTime(startTime).atZone(SITE);
        if (timer.toInstant().isAfter(started)) timer = timer.minusDays(1);
        boolean timed = Duration.between(timer.toInstant(), started).compareTo(SAMPLE_WINDOW) <= 0;
        if (standby != null && started.isAfter(standby.endedAt()) && interval != null && interval > 0) {
            var actual = Duration.between(standby.endedAt(), started);
            var expected = Duration.ofSeconds(interval);
            boolean intervalDue = actual.minus(expected).abs().compareTo(SAMPLE_WINDOW) <= 0
                    || !standby.hasGap() && actual.compareTo(expected) >= 0;
            if (intervalDue && timed) return unknown();
            if (intervalDue && !timer.toInstant().isAfter(standby.endedAt()))
                return new OpeningWait("INTERVAL", standby.previousRun(), standby.endedAt(), actual.toMillis());
        }
        return timed ? new OpeningWait("TIMED_START", null, null, 0L) : unknown();
    }

    static Long intervalSeconds(Object applied) {
        if (applied instanceof CleaningSettingsBo settings) return settings.intervalSeconds();
        if (applied instanceof Map<?,?> settings && settings.get("intervalSeconds") instanceof Number seconds)
            return seconds.longValue();
        return null;
    }

    static OpeningWait unknown() { return new OpeningWait("UNCONFIRMED", null, null, null); }
    private RoundWaitOpening() {}
}
