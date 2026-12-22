package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.TelemetrySample.DisplaySpeed;
import com.company.project.domain.bo.plc.AutomaticRunStage;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RoundFrameEvidence;
import com.company.project.service.cleaning.RunHistoryTracker.Motion;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

/** 历史计时只比较同一轴的连续实测值。不改写原码和单机方向，不参与控制。 */
final class RoundFrameAnalysis {
    static final String RULE = "COMMON_AXIS_TRAVEL_V5";
    static final String MISSING = "UNOBSERVED";
    private static final Duration WINDOW = Duration.ofSeconds(5);
    record Interval(Motion motion, Integer slot, String reason) {
        static Interval gap(String reason) { return new Interval(null, null, reason); }
        String kind() { return motion == null ? reason : motion.up() ? "UP" : motion.down() ? "DOWN" : "STOP"; }
    }
    private RoundFrameAnalysis() {}

    static boolean sameBatch(PlcDeviceSnapshotBo raw, TelemetrySample value) {
        return raw != null && value != null && raw.online() && raw.sequence() == value.sequence()
                && raw.sampledAt().equals(value.sampledAt()) && raw.deviceId().equals(value.deviceId())
                && raw.acquisition().sessionId() != null && raw.acquisition().mappingVersion() != null
                && (value.acquisitionSessionId() == null || raw.acquisition().sessionId().equals(value.acquisitionSessionId()))
                && raw.acquisition().readGroups().contains(PlcReadGroup.HEIGHT_SPEED);
    }

    static Interval compare(PlcDeviceSnapshotBo oldRaw, TelemetrySample before,
                            PlcDeviceSnapshotBo raw, TelemetrySample current) {
        if (!sameBatch(oldRaw,before) || !sameBatch(raw,current)) return Interval.gap("采集身份不完整或离线");
        if (!oldRaw.deviceId().equals(raw.deviceId()) || raw.sequence() <= oldRaw.sequence()
                || !AutomaticTravelTiming.sameAcquisition(oldRaw,raw,WINDOW)
                || !Objects.equals(before.forceRuleVersion(),current.forceRuleVersion()))
            return Interval.gap("序号、会话、版本或时间不连续");
        if (!AutomaticTravelTiming.motionEligible(before) || !AutomaticTravelTiming.motionEligible(current))
            return Interval.gap("非有效自动阶段");
        var directions = new ArrayList<>(RunHistoryTracker.motionBetween(before,current).directions());
        if (before.winches().size()!=directions.size()) return Interval.gap("参与设备变化");
        Integer first = null;
        for (int i=0;i<directions.size();i++) {
            var a=before.winches().get(i);
            var b=current.winches().get(i);
            if (!Objects.equals(a.winchId(),b.winchId())) return Interval.gap("轴映射变化");
            if (b.winchId()==null || b.winchId().isBlank()) continue;
            var start=ForceDetailRetention.heightPoint(oldRaw,before,a);
            var end=ForceDetailRetention.heightPoint(raw,current,b);
            if (start==null || end==null || !end.observedAt().isAfter(start.observedAt())
                    || Duration.between(start.observedAt(),end.observedAt()).compareTo(WINDOW)>0) {
                directions.set(i,MISSING);
                continue;
            }
            if (!ForceDetailRetention.plausible(a.heightMeters(),start.observedAt(),b.heightMeters(),end.observedAt()))
                return Interval.gap("高度突变");
            if (first==null) first=i+1;
        }
        if (first==null) return Interval.gap("无共同有效轴");
        var change=new Motion(List.copyOf(directions));
        if (before.winches().stream().anyMatch(w->change.up() && "DOWN".equals(w.direction())
                || change.down() && "UP".equals(w.direction()))) return Interval.gap("前帧反馈方向冲突");
        if (!change.agreesWith(before,current) || change.stopped() && !change.stoppedAt(current))
            return Interval.gap("位移与方向反馈不符");
        var stage=raw.points().stream().filter(p->"automaticRunState".equals(p.field())
                && SamplingEvidence.fresh(p,raw.sampledAt())).findFirst().map(p->AutomaticRunStage.decode(p.value())).orElse(null);
        if (change.up() && stage==AutomaticRunStage.DESCENDING || change.down() && stage==AutomaticRunStage.ASCENDING)
            return Interval.gap("与自动阶段冲突");
        return new Interval(change,first,null);
    }

    record SpeedResult(TelemetrySample local, List<RoundFrameEvidence.Axis> axes) {}

    static SpeedResult speeds(PlcDeviceSnapshotBo raw, TelemetrySample sample, Interval interval) {
        return speeds(null,raw,sample,interval);
    }

    static SpeedResult speeds(PlcDeviceSnapshotBo previous, PlcDeviceSnapshotBo raw, TelemetrySample sample, Interval interval) {
        var display=sample.speedDisplay();
        var local=new LinkedHashMap<String,DisplaySpeed>();
        var missing=new LinkedHashMap<String,String>();
        var axes=new ArrayList<RoundFrameEvidence.Axis>();
        var donor=ForceDetailRetention.referenceSlot(raw,sample);
        boolean batch=sameBatch(raw,sample);
        for (int i=0;i<sample.winches().size();i++) {
            var w=sample.winches().get(i);
            var id=w.winchId();
            if (id==null || id.isBlank() || display==null || !batch || !w.online()) continue;
            var speed=display.devices().get(id);
            if (speed==null || !speed.current() || speed.value()==null || speed.observedAt()==null
                    || speed.observedAt().isAfter(raw.sampledAt()) || speed.observedAt().isBefore(raw.sampledAt().minusSeconds(5))
                    || previous!=null && !speed.observedAt().isAfter(previous.sampledAt())
                    || sample.retainedRealtimeValues().contains(id+"/SPEED")) continue;
            boolean stopped="CONFIRMED_STOP".equals(speed.source()) && speed.value().signum()==0 && "STOP".equals(w.direction());
            boolean delta="HEIGHT_DELTA".equals(speed.source()) && interval.motion()!=null
                    && previous!=null && Objects.equals(speed.priorSequence(),previous.sequence())
                    && w.direction()!=null && w.direction().equals(interval.motion().directions().get(i));
            if (stopped || (delta || "MEASURED".equals(speed.source())) && speed.value().signum()>0
                    && speed.value().compareTo(BigDecimal.valueOf(15))<=0 && moving(w.direction()))
                local.put(id,speed);
        }
        for (int i=0;i<sample.winches().size();i++) {
            var w=sample.winches().get(i);
            var id=w.winchId();
            var height=ForceDetailRetention.heightPoint(raw,sample,w)==null?null:w.heightMeters();
            Integer slot=height==null?donor:Integer.valueOf(i+1);
            var effective=slot==null?null:sample.winches().get(slot-1).heightMeters();
            var own=local.get(id);
            BigDecimal speed=own==null?null:own.value();
            String source=own==null?"UNAVAILABLE":own.source();
            String reason=display==null || id==null?null:display.missingReasons().get(id);
            String references="";
            if (own==null && id!=null && !id.isBlank()) {
                var reference=height==null ? SameFrameSpeed.reference(raw,sample,i,local) : null;
                if (reference!=null && (interval.motion()==null || w.direction().equals(interval.kind()))) {
                    speed=reference.value();
                    source=reference.source();
                    references=reference.referenceSlot().toString();
                    reason=null;
                } else if (height!=null && batch && w.online() && moving(w.direction()) && interval.motion()!=null
                        && w.direction().equals(interval.kind()) && !"DIRECTION_CONFLICT".equals(reason)
                        && !"IMPLAUSIBLE_HEIGHT_DELTA".equals(reason)) {
                    var slots=new StringJoiner("+");
                    BigDecimal common=null;
                    boolean conflict=false;
                    int count=0;
                    for (int j=0;j<sample.winches().size();j++) {
                        var peer=sample.winches().get(j);
                        var observed=local.get(peer.winchId());
                        if (j==i || observed==null || !w.direction().equals(peer.direction())
                                || !w.direction().equals(interval.motion().directions().get(j))
                                || ForceDetailRetention.heightPoint(raw,sample,peer)==null) continue;
                        if (common!=null && common.compareTo(observed.value())!=0) conflict=true;
                        common=observed.value();
                        slots.add(Integer.toString(j+1));
                        count++;
                    }
                    if (!conflict && count>=2) {
                        speed=common;
                        source="SAME_FRAME_REFERENCE";
                        references=slots.toString();
                        reason=null;
                    } else reason=conflict?"SPEED_CONFLICT":"INSUFFICIENT_PEERS";
                } else if (reason==null) reason="NO_SPEED_EVIDENCE";
                missing.put(id,speed==null?reason:height==null?"NO_SPEED_EVIDENCE":"REFERENCE_DIAGNOSTIC_ONLY");
            }
            axes.add(new RoundFrameEvidence.Axis(height,slot,effective,speed,source,references,own==null?reason:null));
        }
        var winches=sample.winches().stream().map(w->w.withSpeed(local.containsKey(w.winchId())
                ?local.get(w.winchId()).value():null)).toList();
        var cleaned=sample.withWinches(winches).withSpeedDisplay(new TelemetrySample.SpeedDisplay(
                SamplingEvidence.average(local.values()),local,missing))
                .withStatisticsSpeeds(local.values().stream().map(DisplaySpeed::value).toList());
        return new SpeedResult(cleaned,List.copyOf(axes));
    }

    private static boolean moving(String direction) { return "UP".equals(direction) || "DOWN".equals(direction); }
}
