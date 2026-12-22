package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.TelemetrySample.DisplaySpeed;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/** 自动运行时只从本批的本机读数挑选参考。参考值不回写实测、运动判定和统计输入。 */
final class SameFrameSpeed {
    private SameFrameSpeed() {}

    static DisplaySpeed reference(PlcDeviceSnapshotBo raw, TelemetrySample sample, int index,
                                  Map<String,DisplaySpeed> measured) {
        if (!RoundFrameAnalysis.sameBatch(raw,sample) || !AutomaticTravelTiming.motionEligible(sample)
                || sample.speedDisplay()==null) return null;
        var target=sample.winches().get(index);
        String id=target.winchId(), direction=target.direction();
        if (id==null || id.isBlank() || !target.online() || !moving(direction)
                || ForceDetailRetention.heightPoint(raw,sample,target)!=null
                || !direction.equals(SamplingEvidence.direction(raw,index+1,id))) return null;
        var own=measured.get(id);
        if (own!=null && own.current() && !"APPLIED_SETTING".equals(own.source())) return null;
        String reason=sample.speedDisplay().missingReasons().get(id);
        if (reason!=null && !"NO_SPEED_EVIDENCE".equals(reason)) return null;
        for (int j=0;j<sample.winches().size();j++) {
            var peer=sample.winches().get(j);
            String key=peer.winchId();
            if (j==index || key==null || key.isBlank() || key.equals(id) || !direction.equals(peer.direction())
                    || ForceDetailRetention.heightPoint(raw,sample,peer)==null
                    || !direction.equals(SamplingEvidence.direction(raw,j+1,key))
                    || sample.retainedRealtimeValues().contains(key+"/SPEED")) continue;
            var value=measured.get(key);
            if (value==null || !value.current() || value.value()==null || value.value().signum()<=0
                    || value.value().compareTo(BigDecimal.valueOf(15))>0 || value.observedAt()==null
                    || value.observedAt().isAfter(raw.sampledAt()) || value.observedAt().isBefore(raw.sampledAt().minusSeconds(5))
                    || !("MEASURED".equals(value.source()) || "HEIGHT_DELTA".equals(value.source()))) continue;
            return new DisplaySpeed(value.value(),value.observedAt(),true,"SAME_FRAME_REFERENCE",null,null,null,j+1);
        }
        return null;
    }

    static TelemetrySample.SpeedDisplay forPage(PlcDeviceSnapshotBo raw,TelemetrySample checked,TelemetrySample.SpeedDisplay view) {
        if (view==null || checked.speedDisplay()==null || !RoundFrameAnalysis.sameBatch(raw,checked)) return view;
        var measured=checked.speedDisplay().devices();
        Map<String,DisplaySpeed> devices=null;
        Map<String,String> missing=null;
        for (int i=0;i<checked.winches().size();i++) {
            var w=checked.winches().get(i);
            String id=w.winchId();
            if (id==null || id.isBlank() || w.heightValid()) continue;
            var ref=reference(raw,checked,i,measured);
            if (ref!=null) {
                if (devices==null) {
                    devices=new LinkedHashMap<>(view.devices());
                    missing=new LinkedHashMap<>(view.missingReasons());
                }
                devices.put(id,ref);
                missing.remove(id);
            }
        }
        return devices==null ? view : new TelemetrySample.SpeedDisplay(view.system(),devices,missing);
    }

    private static boolean moving(String direction) {
        return "UP".equals(direction) || "DOWN".equals(direction);
    }
}
