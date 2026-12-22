package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.FieldPointLog.*;
import com.company.project.domain.bo.plc.PlcReadGroup;

import java.time.Instant;
import java.time.LocalTime;
import java.util.*;
import java.util.function.Consumer;

/** One per PLC, owned by the historical event writer. Never waits or changes a live reading. */
final class ScheduleLog {
    private static final int STABLE_SECONDS=3, MAX_GAP_SECONDS=2, QUIET_SECONDS=30, WINDOW_SECONDS=300;
    record Pair(String hourId,PointObservation hour,String minuteId,PointObservation minute) {
        Instant at() { return hour.observedAt().isAfter(minute.observedAt())?hour.observedAt():minute.observedAt(); }
        int minutes() {
            try {
                int h=Integer.parseInt(hour.rawValue()), m=Integer.parseInt(minute.rawValue());
                return h>=0 && h<24 && m>=0 && m<60 ? h*60+m : -1;
            } catch (NumberFormatException invalid) { return -1; }
        }
        boolean matches(Pair p) {
            return hourId.equals(p.hourId) && minuteId.equals(p.minuteId);
        }
        Pair continuing(Pair old) {
            return new Pair(hourId,hour.continuedFrom(old.hour,false),minuteId,minute.continuedFrom(old.minute,false));
        }
    }

    private Pair reference,last,confirmed;
    private GroupSnapshot frame;
    private String phase;
    private Instant firstEdge;
    private int first,min,max;
    private long edges;
    private boolean split;
    private long receivedNanos;

    boolean pending() { return edges>0; }
    boolean idle() { return last!=null && System.nanoTime()-receivedNanos>30_000_000_000L; }

    void reset(String source,String reason,Consumer<FieldPointLog> out) {
        finish(source,reason,out);
        last=reference=confirmed=null;
        frame=null;
        phase=null;
        split=false;
    }

    // Only compare fresh readings from the same RUN_STATE batch, never a cached hour with a new minute.
    void observe(String source,GroupSnapshot group,Pair pair,String stage,Map<String,PointObservation> before,
                 Map<String,PointObservation> after,Consumer<FieldPointLog> out) {
        if (frame!=null && group.batchObservedAt().isBefore(frame.batchObservedAt())) return;
        if (frame!=null && (!Objects.equals(group.session(),frame.session())
                || !Objects.equals(group.mappingVersion(),frame.mappingVersion()) || !Objects.equals(group.version(),frame.version())))
            reset(source,"会话或配置切换",out);
        if (frame!=null && group.sequence()<=frame.sequence()) return;
        if (pair==null || pair.minutes()<0) {
            reset(source,"排程读数缺失或无效",out);
            return;
        }
        if (last!=null && (!pair.hour().observedAt().isAfter(last.hour().observedAt())
                || !pair.minute().observedAt().isAfter(last.minute().observedAt()))) {
            if (stage!=null && phase!=null && !phase.equals(stage)) reset(source,"运行阶段切换",out);
            return;
        }
        if (last!=null && (!pair.matches(last) || pair.hour().observedAt().isAfter(last.hour().observedAt().plusSeconds(MAX_GAP_SECONDS))
                || pair.minute().observedAt().isAfter(last.minute().observedAt().plusSeconds(MAX_GAP_SECONDS))))
            reset(source,"观测不连续",out);

        receivedNanos=System.nanoTime();
        frame=group;
        if (last==null) {
            reference=last=pair;
            phase=stage;
            after.put(pair.hourId(),pair.hour());
            after.put(pair.minuteId(),pair.minute());
            return;
        }
        int next=pair.minutes(),prev=last.minutes();
        if (next!=prev) {
            if (edges==0) {
                firstEdge=pair.at();
                first=min=max=prev;
            }
            edges++;
            min=Math.min(min,next);
            max=Math.max(max,next);
            last=pair;
        } else last=pair.continuing(last);

        boolean stable=!last.hour().observedAt().isBefore(last.hour().since().plusSeconds(STABLE_SECONDS))
                && !last.minute().observedAt().isBefore(last.minute().since().plusSeconds(STABLE_SECONDS));
        if (stable) {
            boolean change=reference.minutes()!=next;
            if (change) {
                changed(last.hourId(),reference.hour(),last.hour(),before,after);
                changed(last.minuteId(),reference.minute(),last.minute(),before,after);
            }
            confirmed=reference=last;
            // A clean transition is already represented by the point change.
            if (change && edges==1 && !split) edges=0;
            // Brief returns to the same setting belong to one window, even if they last three seconds.
            if (change || !last.at().isBefore(last.hour().since().plusSeconds(QUIET_SECONDS))) {
                if (split && edges==0 && !change) {
                    firstEdge=last.hour().since();
                    first=min=max=next;
                    emit(source,"分段后恢复稳定",out);
                } else finish(source,"已稳定",out);
                split=false;
            }
        }
        boolean boundary=stage!=null && phase!=null && !phase.equals(stage);
        if (stage!=null) phase=stage;
        if (pending() && (boundary || !pair.at().isBefore(firstEdge.plusSeconds(WINDOW_SECONDS)))) {
            finish(source,boundary?"运行阶段切换":"分段记录",out);
            split=!stable;
        }
    }

    private static void changed(String id,PointObservation old,PointObservation now,
                                Map<String,PointObservation> before,Map<String,PointObservation> after) {
        if (old.rawValue().equals(now.rawValue())) return;
        before.put(id,old);
        after.put(id,now);
    }

    private static String clock(int minutes) { return LocalTime.of(minutes/60,minutes%60).toString(); }

    private void finish(String source,String reason,Consumer<FieldPointLog> out) {
        if (!pending()) return;
        emit(source,reason,out);
    }

    private void emit(String source,String reason,Consumer<FieldPointLog> out) {
        var summary=new ScheduleSummary(firstEdge,last.at(),edges,clock(first),clock(min),clock(max),clock(last.minutes()),
                confirmed==null?null:clock(confirmed.minutes()),reason);
        var values=Map.of(last.hourId(),last.hour(),last.minuteId(),last.minute());
        var group=new GroupSnapshot(frame.session(),frame.sequence(),frame.version(),last.at(),
                frame.points().stream().filter(p->values.containsKey(p.pointId())).toList(),
                frame.interpreted().stream().filter(p->values.containsKey(p.pointId())).toList(),
                frame.mappingVersion(),frame.batchObservedAt());
        out.accept(new FieldPointLog(source,frame.session(),frame.sequence(),frame.version(),last.at(),
                "SCHEDULE_FLUCTUATION",Map.of(),values,Map.of(PlcReadGroup.RUN_STATE,group),
                frame.mappingVersion(),Set.of(PlcReadGroup.RUN_STATE),null,summary));
        edges=0;
    }
}
