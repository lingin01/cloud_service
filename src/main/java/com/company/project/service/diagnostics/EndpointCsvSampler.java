package com.company.project.service.diagnostics;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RoundFrameEvidence;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** 整机停稳只保留首尾和状态变化。运动、方向不明、观测缺口均不跨段合并。 */
final class EndpointCsvSampler {
    // 对相邻实际观测检查断档，不作为停车期间的写盘周期。
    private static final Duration WINDOW=Duration.ofSeconds(5);
    private static final Set<String> SIGNALS=Set.of("automaticRunState","systemState","operationMode",
            "cycleCompleted","automaticCycleActive","cycleAbnormalEnd","emergencyStop","fault","faultCode");

    @FunctionalInterface interface Append { void write() throws IOException; }

    record State(String phase,String session,Long mapping,Long policy,List<Object> signals) {}
    private State previous;
    private Instant seenAt;
    private long sequence;
    private Append pending;
    boolean hasPending() {return pending!=null;}

    static State state(String phase,PlcDeviceSnapshotBo raw,TelemetrySample sample,RoundFrameEvidence evidence) {
        if (phase==null || sample==null || !raw.online()) return null;
        // 拉力、转矩等模拟量不参与停稳去重。故障、信号、通道有效性和高度来源变化立即保留。
        var signals=new ArrayList<Object>();
        var status=sample.status();
        if (status!=null) {
            Collections.addAll(signals,status.systemStatus(),status.statusValid(),status.faultCode(),
                    status.emergencyActive(),status.activePlcFaultCodes(),status.activeAlarmObjects());
        }
        boolean observed=false;
        for (var w:sample.winches()) {
            if (w.winchId()==null || w.winchId().isBlank()) continue;
            if (!"STOP".equals(w.direction()) || w.running()) return null;
            observed=true;
            Collections.addAll(signals,w.winchId(),w.online(),w.heightValid(),w.speedValid(),
                    w.speedValid() && w.speed()!=null && w.speed().signum()!=0,w.torqueValid(),w.faultCode());
        }
        if (!observed) return null;
        for (var rope:sample.ropes()) Collections.addAll(signals,rope.sensorId(),rope.valid(),rope.confirmedInvalid());
        for (var p:raw.points()) {
            if (p.field()!=null && SIGNALS.contains(p.field())) Collections.addAll(signals,p.field(),p.index(),p.valid(),p.value());
            if ("encoderCount".equals(p.field()))
                Collections.addAll(signals,p.index(),p.valid(),p.value()!=null && p.value().signum()==0);
        }
        if (evidence!=null) {
            if ("UP".equals(evidence.interval()) || "DOWN".equals(evidence.interval())) return null;
            Collections.addAll(signals,evidence.rule(),evidence.commonAxis(),evidence.interval(),evidence.setting());
            for (var axis:evidence.axes())
                Collections.addAll(signals,axis.heightSource(),axis.speedSource(),axis.missingReason());
        }
        var acq=raw.acquisition();
        return new State(phase,acq.sessionId(),acq.mappingVersion(),acq.policyVersion(),signals);
    }

    void accept(State state,PlcDeviceSnapshotBo raw,Append row) throws IOException {
        var at=raw.sampledAt();
        if (state==null) {
            finish();
            row.write();
            return;
        }
        if (previous!=null && Objects.equals(previous.session(),state.session())
                && Objects.equals(previous.mapping(),state.mapping()) && Objects.equals(previous.policy(),state.policy())
                && raw.sequence()<=sequence) return;
        if (!state.equals(previous) || !at.isAfter(seenAt) || Duration.between(seenAt,at).compareTo(WINDOW)>0) {
            finish();
            row.write();
        } else pending=row;
        previous=state;
        sequence=raw.sequence();
        seenAt=at;
    }

    private void flush() throws IOException {
        if (pending==null) return;
        pending.write();
        pending=null;
    }

    void finish() throws IOException {
        flush();
        previous=null;
    }
}
