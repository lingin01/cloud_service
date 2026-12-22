package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.plc.*;
import java.time.*;
import java.util.Map;
import java.util.Objects;

import static com.company.project.domain.bo.plc.ParameterWriteInterlock.is;
import static com.company.project.service.cleaning.ParameterWriteWindow.point;

/** 仅供统计线程使用。读取本轮跟踪结果和同批现场反馈，不向 PLC 发起查询或写入。 */
final class ReportIdleWindow {
    private static final ZoneId SITE=ZoneId.of("Asia/Shanghai");
    private static final Duration RESERVE=Duration.ofMinutes(5);
    record Round(String session,boolean active,Instant arrived,Object settings,Instant previousEnd) {}

    static boolean allows(Device definition,PlcCollectionPolicy policy,PlcDeviceSnapshotBo status,Round round,
                          Object applied,Instant now,boolean dailyOnly) {
        var group=policy.group(PlcReadGroup.RUN_STATE);
        var cutoff=now.minusMillis(group.intervalMs()+policy.requestTimeoutMs());
        if (round==null || !group.enabled() || !ParameterWriteWindow.freshSnapshot(status,definition,cutoff,now)
                || !Objects.equals(round.session(),status.acquisition().sessionId())) return false;
        for (int slot=1;slot<=4;slot++) {
            if (!is(point(status,"winchUp",slot,cutoff,now),0)
                    || !is(point(status,"winchDown",slot,cutoff,now),0)) return false;
        }
        if (is(point(status,"systemUp",1,cutoff,now),1) || is(point(status,"systemDown",1,cutoff,now),1)) return false;
        var stage=AutomaticRunStage.decode(point(status,"automaticRunState",1,cutoff,now));
        var state=point(status,"systemState",1,cutoff,now);
        var cycle=point(status,"automaticCycleActive",1,cutoff,now);
        if (round.active()) {
            if (!dailyOnly || stage!=AutomaticRunStage.TOP_STAY || round.arrived()==null || round.arrived().isAfter(now)
                    || !(is(state,2) || is(state,7) || is(state,1)) || !(is(cycle,0) || is(cycle,1))) return false;
            var seconds=topSeconds(round.settings());
            var current=topSeconds(applied);
            if (seconds==null) return false;
            if (current!=null) seconds=Math.min(seconds,current);
            return !round.arrived().plusSeconds(seconds).isBefore(now.plus(RESERVE));
        }
        if (stage!=AutomaticRunStage.WAITING || !is(cycle,0) || !(is(state,2) || is(state,4))) return false;

        // 晚间只等现场停稳、结轮入库，不推算计划轮数。只避开已确认即将启动的几分钟。
        if (PlcParameterMapping.scheduleReadable(definition)) {
            var reading=ParameterWriteWindow.nextStartTime(definition,policy,status,now);
            if (reading==null) return !dailyOnly;
            var start=reading.scheduledFor().atZone(SITE).toInstant();
            if (reading.dateConfirmed() || start.plusSeconds(60).isAfter(now)) return !start.isBefore(now.plus(RESERVE));
            if (reading.scheduledFor().plusDays(1).atZone(SITE).toInstant().isBefore(now.plus(RESERVE))) return false;
        }
        if (!dailyOnly) return true;
        var interval=RoundWaitOpening.intervalSeconds(applied);
        if (round.previousEnd()!=null && interval!=null && interval>0) {
            var expected=round.previousEnd().plusSeconds(interval);
            if (expected.plusSeconds(60).isAfter(now)) return !expected.isBefore(now.plus(RESERVE));
        }
        if (!(applied instanceof CleaningSettingsBo settings) || settings.startTime()==null) return false;
        var start=now.atZone(SITE).toLocalDate().atTime(settings.startTime()).atZone(SITE).toInstant();
        return !start.plusSeconds(60).isAfter(now) || !start.isBefore(now.plus(RESERVE));
    }

    private static Integer topSeconds(Object applied) {
        if (applied instanceof CleaningSettingsBo settings) return settings.topDwellSeconds();
        if (applied instanceof Map<?,?> map && map.get("topDwellSeconds") instanceof Number value) return value.intValue();
        return null;
    }

    private ReportIdleWindow() {}
}
