package com.company.project.domain.bo.plc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.function.BiFunction;

/** 使用同一批PLC状态确认参数写入时四台设备确实处于待机。 */
public final class ParameterWriteInterlock {
    private ParameterWriteInterlock() {}
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    /** 总故障位和自动轮次位须为 0，系统状态不得为运行、检修或故障，四台方向位均须确认清零。 */
    public static boolean standby(BiFunction<String, Integer, BigDecimal> value) {
        if (!is(value.apply("fault", 1), 0) || !is(value.apply("automaticCycleActive", 1), 0)) return false;
        BigDecimal system = value.apply("systemState", 1);
        // D201无有效枚举时，通过四台方向位和总故障反馈确认停稳。
        if (is(system, 1) || is(system, 3) || is(system, 4) || is(system, 5)) return false;
        return allStopped(value);
    }

    private static boolean allStopped(BiFunction<String, Integer, BigDecimal> value) {
        for (int slot = 1; slot <= 4; slot++) {
            if (!is(value.apply("winchUp", slot), 0)
                    || !is(value.apply("winchDown", slot), 0)) return false;
        }
        return true;
    }

    /** 五项参数在受理、写参数和提交 M20 时使用同一组状态规则。 */
    public static String blockedReason(BiFunction<String,Integer,BigDecimal> value, boolean activeRun,
                                       Instant scheduleObservedAt, Instant now) {
        var stage = AutomaticRunStage.decode(value.apply("automaticRunState", 1));
        var cycle = value.apply("automaticCycleActive", 1);
        if (!is(value.apply("fault", 1), 0)) return "设备存在故障或故障反馈无效，请在现场状态确认后提交";
        if (!is(value.apply("systemState", 1), 2) || !allStopped(value))
            return "设备尚未确认停稳，请在设备停稳并确认非运行后提交";
        if (stage == AutomaticRunStage.TOP_STAY) {
            if (!is(cycle, 0) && !is(cycle, 1)) return "顶部停留状态待确认，请稍后提交";
        } else if (activeRun || stage != AutomaticRunStage.WAITING || !is(cycle, 0)) {
            return "设备尚未进入待机或顶部停留状态，请稍后提交";
        }
        var next = nextStart(value.apply("nextStartHour", 1), value.apply("nextStartMinute", 1), scheduleObservedAt, now);
        if (next == null) return "下次启动时间待确认，请稍后提交";
        if (Duration.between(now, next.toInstant()).compareTo(Duration.ofMinutes(5)) <= 0)
            return "下次启动时间为 " + next.toLocalTime() + "，已进入启动前 5 分钟";
        return null;
    }

    /** D20/D21 只有时分，同批观测当日已过的时刻无法确定下一次启动日期。 */
    public static java.time.ZonedDateTime nextStart(BigDecimal hourValue, BigDecimal minuteValue,
                                                    Instant observedAt, Instant now) {
        var hour = component(hourValue, 23);
        var minute = component(minuteValue, 59);
        if (hour == null || minute == null || observedAt == null || observedAt.isAfter(now)) return null;
        var next = observedAt.atZone(BUSINESS_ZONE).toLocalDate().atTime(LocalTime.of(hour, minute)).atZone(BUSINESS_ZONE);
        return next.toInstant().isAfter(now) ? next : null;
    }

    private static Integer component(BigDecimal value, int maximum) {
        if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(maximum)) > 0
                || value.stripTrailingZeros().scale() > 0) return null;
        return value.intValue();
    }

    public static boolean is(BigDecimal value, int expected) {
        return value != null && value.compareTo(BigDecimal.valueOf(expected)) == 0;
    }
}
