package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import java.math.BigDecimal;
import java.util.*;

/** 生成页面实时视图，保留本批有效性并标记哪些显示值来自上一批。 */
final class RealtimeEncoderFilter {
    private RealtimeEncoderFilter() { }

    private static String ropeKey(TelemetrySample.RopeSample rope) {
        return "FORCE/" + rope.winchId() + "/" + rope.sensorId() + "/" + rope.ropeId();
    }
    private static boolean canKeepDisplay(TelemetrySample current, TelemetrySample previous, String key) {
        if (current.status()!=null && !current.status().online())
            return previous.retainedRealtimeValues().contains(key)
                    || previous.operationMode()!=null && previous.systemDisplayTension()!=null;
        return current.effectiveOperationMode() == previous.effectiveOperationMode()
                && (previous.operationMode() == current.effectiveOperationMode() || previous.retainedRealtimeValues().contains(key));
    }
    /** 用同一台设备的上一份页面视图补齐本批允许保留的显示值。 */
    static TelemetrySample project(TelemetrySample current,TelemetrySample previous,TelemetrySample forcePrior) {
        if(previous==null||!Objects.equals(current.deviceId(),previous.deviceId()))return current;
        boolean offline=current.status()!=null&&!current.status().online();
        Map<String,TelemetrySample.WinchSample> old=new LinkedHashMap<>();
        previous.winches().forEach(w->old.put(w.winchId(),w));
        if (offline && forcePrior!=null) {
            for (var w : forcePrior.winches()) {
                var prior = old.get(w.winchId());
                if (w.heightValid() && w.heightMeters()!=null && (prior==null || prior.heightMeters()==null
                        || !prior.heightValid() && !previous.retainedRealtimeValues().contains(w.winchId()+"/HEIGHT")))
                    old.put(w.winchId(),w);
            }
        }
        Map<String,TelemetrySample.WinchSample> oldMotors=new HashMap<>();
        if(forcePrior!=null) forcePrior.winches().forEach(w->oldMotors.put(w.winchId(),w));
        Set<String> retained=new HashSet<>(current.retainedRealtimeValues());List<TelemetrySample.WinchSample> winches=new ArrayList<>();
        for(var w:current.winches()) {
            var before=old.get(w.winchId());BigDecimal height=w.heightMeters(),speed=w.speed();
            String heightKey = w.winchId() + "/HEIGHT";
            if ((!w.heightValid() || height==null) && before!=null && before.heightMeters()!=null
                    && (before.heightValid() || previous.retainedRealtimeValues().contains(heightKey))) {
                height=before.heightMeters();
                retained.add(heightKey);
            }
            // 在线且业务方向为停止时，页面只使用本批速度。
            if(before!=null&&!w.speedValid()&&speed==null&&before.speed()!=null&&(offline||!"STOP".equals(w.direction()))) {
                speed=before.speed();retained.add(w.winchId()+"/SPEED");
            }
            BigDecimal motor = w.torqueKg();
            BigDecimal displayMotor = w.displayTorqueKg();
            String motorKey = w.winchId() + "/MOTOR_FORCE";
            var oldMotor = oldMotors.get(w.winchId());
            if (oldMotor != null && (!w.torqueValid() || displayMotor==null) && oldMotor.displayTorqueKg() != null
                    && canKeepDisplay(current, forcePrior, motorKey)) {
                motor = oldMotor.torqueKg();
                displayMotor = oldMotor.displayTorqueKg();
                retained.add(motorKey);
            }
            winches.add(new TelemetrySample.WinchSample(w.winchId(),height,speed,w.tensionAverage(),w.online(),w.running(),
                    w.faultCode(),motor,w.torqueValid(),w.heightValid(),w.speedValid(),w.status(),w.direction(),
                    w.validTensionCount(),displayMotor,w.signedTorqueKg()));
        }
        if (offline) {
            var present = new HashSet<String>();
            winches.forEach(w -> present.add(w.winchId()));
            for (var w : old.values()) {
                String key = w.winchId()+"/HEIGHT";
                if (present.contains(w.winchId()) || w.heightMeters()==null
                        || !(w.heightValid() || previous.retainedRealtimeValues().contains(key))) continue;
                retained.add(key);
                winches.add(new TelemetrySample.WinchSample(w.winchId(),w.heightMeters(),null,null,false,false,
                        w.faultCode(),null,false,false,false,"OFFLINE","UNKNOWN",0));
            }
        }
        BigDecimal ring=current.ringHeightMeters();
        if ((!current.heightValid() || ring==null) && previous.ringHeightMeters()!=null
                && (previous.heightValid() || previous.retainedRealtimeValues().contains("SYSTEM/HEIGHT"))) {
            ring=previous.ringHeightMeters();retained.add("SYSTEM/HEIGHT");
        }
        // 缺失的组均值随对应的保留显示值回退，已经算出的本批均值继续使用。
        BigDecimal averageSpeed=current.groupAverageSpeed(),averageHeight=current.groupAverageHeight();
        if(averageSpeed==null&&retained.stream().anyMatch(k->k.endsWith("/SPEED"))&&previous.groupAverageSpeed()!=null) {
            averageSpeed=previous.groupAverageSpeed();retained.add("SYSTEM/SPEED");
        }
        if(averageHeight==null&&retained.stream().anyMatch(k->k.endsWith("/HEIGHT"))&&previous.groupAverageHeight()!=null)
            averageHeight=previous.groupAverageHeight();
        Map<String, TelemetrySample.RopeSample> previousRopes = new HashMap<>();
        if (forcePrior!=null) forcePrior.ropes().forEach(rope -> previousRopes.put(ropeKey(rope), rope));
        List<TelemetrySample.RopeSample> ropes = new ArrayList<>();
        for (var rope : current.ropes()) {
            String key = ropeKey(rope);
            var oldRope = previousRopes.remove(key);
            if (rope.confirmedInvalid() || rope.valid() && rope.displayTensionKg()!=null || oldRope==null || oldRope.displayTensionKg()==null
                    || !canKeepDisplay(current, forcePrior, key)) {
                ropes.add(rope);
                continue;
            }
            retained.add(key);
            ropes.add(new TelemetrySample.RopeSample(rope.ropeId(), rope.sensorId(), rope.winchId(),
                    oldRope.tension(), false, rope.signedTensionKg(), oldRope.displayTensionKg(),oldRope.observedAt()));
        }
        previousRopes.forEach((key, oldRope) -> {
            if (oldRope.displayTensionKg()!=null && canKeepDisplay(current, forcePrior, key)) {
                retained.add(key);
                ropes.add(new TelemetrySample.RopeSample(oldRope.ropeId(), oldRope.sensorId(), oldRope.winchId(),
                        oldRope.tension(), false, null, oldRope.displayTensionKg(),oldRope.observedAt()));
            }
        });
        // 用保留标记帮助页面识别旧值，有效读数计数仍来自本批。
        if(retained.isEmpty())return current;
        return new TelemetrySample(current.deviceId(),current.sequence(),current.sampledAt(),ropes,winches,
                current.groupAverageTension(),averageSpeed,averageHeight,current.heightSpread(),
                current.status(),ring,current.heightValid(),current.validTensionCount(),current.validSpeedCount(),
                current.groupSpeedMetersPerMinute(),current.captureId(),retained,current.actualForceDisplay(),
                current.operationMode(),current.lastObservedOperationMode(),current.operationModeSampledAt(),current.forceRuleVersion(),null,current.acquisitionSessionId());
    }
}
