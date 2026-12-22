package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** 定点归属独立于逐米窗口，窗口封口、参考轴变化和重连不能重复选点。 */
final class RoundStops {
    record Input(boolean opening, boolean bottom, boolean top, boolean descending, String active) {}
    record State(String run, Map<Integer,SavedFrame> candidates, Set<Integer> bottom, Set<Integer> top, boolean returning,
                 Instant ascentEnd) {}
    record Result(State state, List<SavedFrame> frames) {}

    static Result select(State prior, Input input, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                         String owner, List<SavedFrame> frames) {
        if (input==null) return new Result(null,frames);
        var selected=ascent(prior,frames);
        var candidates=new TreeMap<Integer,SavedFrame>();
        var bottom=new TreeSet<Integer>();
        var top=new TreeSet<Integer>();
        Instant ascentEnd=null;
        boolean returning=input.descending();
        if (prior!=null && Objects.equals(input.active(),prior.run())) {
            bottom.addAll(prior.bottom());
            top.addAll(prior.top());
            returning|=prior.returning();
            ascentEnd=prior.ascentEnd();
        }
        if (prior!=null && prior.run()==null && (input.bottom() || input.opening())) {
            prior.candidates().forEach((slot,frame)->{
                if (slot<=sample.winches().size()
                        && Objects.equals(frame.sample().winches().get(slot-1).winchId(),sample.winches().get(slot-1).winchId())
                        && raw.sequence()>frame.sequence() && AutomaticTravelTiming.sameAcquisition(frame.raw(),raw,Duration.ofSeconds(5))
                        && Objects.equals(frame.sample().forceRuleVersion(),sample.forceRuleVersion())) {
                    if (input.opening() && owner!=null && bottom.add(slot)) selected.add(frame.withRun(owner));
                    else if (input.bottom()) candidates.put(slot,frame);
                }
            });
        }
        if (input.bottom() || input.top() && !returning && owner!=null) {
            var measured=SamplingEvidence.currentRoundForces(raw,sample);
            for (int slot=1;slot<=sample.winches().size();slot++) {
                if (top.contains(slot)) continue;
                var point=stationary(raw,measured,slot,input.bottom()?null:owner);
                if (point==null) continue;
                if (input.bottom()) candidates.put(slot,point);
                else if (top.add(slot)) selected.add(point);
            }
        }
        if (ascentEnd==null && (returning || input.top())) ascentEnd=raw.sampledAt();
        var state=new State(input.active(),Map.copyOf(candidates),Set.copyOf(bottom),Set.copyOf(top),returning,ascentEnd);
        if (selected.isEmpty()) return new Result(state,List.of());
        // 四台同批只提交一次，沿用原采样时间和序号，重试时使用相同的采集身份。
        record Batch(String owner,String key) {}
        var batches=new LinkedHashMap<Batch,SavedFrame>();
        selected.stream().sorted(Comparator.comparing(SavedFrame::sampledAt).thenComparingLong(SavedFrame::sequence))
                .forEach(f->batches.merge(new Batch(f.recordCode(),f.sampleKey()),f,RunHistoryBo::mergeFrames));
        return new Result(state,List.copyOf(batches.values()));
    }

    // 折返或结算时仍可能封口上一个上行窗口，按窗口所属轮次过滤。
    static List<SavedFrame> ascent(State prior,List<SavedFrame> frames) {
        var selected=new ArrayList<SavedFrame>();
        // 本轮端点统一选取。未能确认开轮的中途停稳只属于独立拉力观测。
        for (var frame:frames) {
            if (prior!=null && prior.run()!=null && prior.run().equals(frame.recordCode())
                    && prior.ascentEnd()!=null && !frame.sampledAt().isBefore(prior.ascentEnd())) continue;
            var points=new TreeMap<Integer,DetailPoint>();
            frame.detailPoints().forEach((slot,point)->{
                if (point.motion()==DetailMotion.UP || frame.recordCode()==null && point.motion()==DetailMotion.MOTION_STOP)
                    points.put(slot,point);
            });
            if (!points.isEmpty()) selected.add(new SavedFrame(frame.sampleKey(),frame.recordCode(),frame.sequence(),
                    frame.sampledAt(),frame.selections(),frame.raw(),frame.sample(),points));
        }
        return selected;
    }

    private static SavedFrame stationary(PlcDeviceSnapshotBo raw,TelemetrySample sample,int slot,String run) {
        var w=sample.winches().get(slot-1);
        if (!w.online() || w.winchId()==null || w.winchId().isBlank() || !"STOP".equals(w.direction())) return null;
        var speed=sample.speedDisplay()==null?null:sample.speedDisplay().devices().get(w.winchId());
        if (speed!=null && (!"CONFIRMED_STOP".equals(speed.source()) || speed.value()==null || speed.value().signum()!=0)) return null;
        if (w.speedValid() && w.speed()!=null && w.speed().signum()!=0) return null;
        Integer reference=ForceDetailRetention.heightPoint(raw,sample,w)==null
                ?ForceDetailRetention.referenceSlot(raw,sample):Integer.valueOf(slot);
        if (reference==null) return null;
        var axis=sample.winches().get(reference-1);
        var height=ForceDetailRetention.heightPoint(raw,sample,axis);
        var sensors=new TreeSet<String>();
        for (var rope:sample.ropes()) if (w.winchId().equals(rope.winchId()) && rope.valid()
                && rope.tension()!=null && rope.displayTensionKg()!=null && rope.sensorId()!=null) sensors.add(rope.sensorId());
        boolean motor=w.torqueValid() && w.torqueKg()!=null && w.displayTorqueKg()!=null;
        if (!motor && sensors.isEmpty()) return null;
        var motion=run==null?DetailMotion.BOTTOM_STOP:DetailMotion.TOP_STOP;
        String key=raw.acquisition().sessionId()+":"+raw.sequence();
        var segment=UUID.nameUUIDFromBytes((key+"/"+slot+"/"+motion).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var detail=new DetailPoint(segment.toString(),null,motion,axis.heightMeters(),BigDecimal.ZERO,
                DetailSpeedBasis.CONFIRMED_STOP,sensors,motor,height.observedAt(),
                speed==null?null:speed.priorSequence(),speed==null?null:speed.priorObservedAt(),
                raw.acquisition().mappingVersion(),RunHistoryBo.INDEPENDENT_DETAIL_RULE,null,reference);
        return new SavedFrame(key,run,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample,Map.of(slot,detail));
    }
}
