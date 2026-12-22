package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/** 每来源持久化开放窗口和最新选中批次，收件箱确认后才接收下一批。 */
final class IndependentForceDetail {
    record State(String source,String session,long sequence,Instant observedAt,Instant lastOnlineAt,Instant gapAt,
                 boolean finished,Map<Integer,ForceDetailRetention.AxisState> axes,List<SavedFrame> selected,Write conclusion,
                 List<ForceDetailRetention.WindowDecision> windows,RoundStops.State stops) {}

    private final String source;
    private final ForceDetailSpool spool;
    private final ForceDetailRetention retention;
    private State state;
    private boolean lateEvidence;
    boolean settledForArchive(){return !lateEvidence && (state==null || (state.finished() || state.axes().values().stream()
            .noneMatch(axis->axis.meter()!=null || axis.moved() && !axis.stopWritten()))
            && (state.selected().isEmpty() || enqueued) && (state.conclusion()==null || conclusionEnqueued)
            && (state.windows()==null || state.windows().isEmpty() || windowsArchived));}
    private boolean enqueued;
    private boolean conclusionEnqueued;
    private boolean windowsArchived;

    IndependentForceDetail(String source,ForceDetailSpool spool) {
        this.source=source;this.spool=spool;
        retention=new ForceDetailRetention(spool,true);
        state=spool.loadState(source);
        if (state!=null) {
            if (!source.equals(state.source())) throw new IllegalStateException("自动拉力窗口来源不符");
            retention.restore(state.axes());
        }
    }

    List<SavedFrame> observe(PlcDeviceSnapshotBo raw,TelemetrySample sample,Device config,String run,
                             AppliedForceSpeed applied,Consumer<Write> sink) {
        return observe(raw,sample,config,run,applied,sink,null);
    }

    List<SavedFrame> observe(PlcDeviceSnapshotBo raw,TelemetrySample sample,Device config,String run,
                             AppliedForceSpeed applied,Consumer<Write> sink,RoundStops.Input input) {
        enqueue(sink);
        String session=raw.acquisition().sessionId();
        if (state!=null) {
            if (Objects.equals(state.session(),session) && state.sequence()==raw.sequence()
                    && state.observedAt().equals(raw.sampledAt())) return state.finished()?List.of():state.selected();
            if (raw.sampledAt().isBefore(state.observedAt())
                    || Objects.equals(state.session(),session) && raw.sequence()<=state.sequence()) {
                retainLate(raw,sample);
                return List.of();
            }
        }
        var previous=state;
        try {
            var frames=retention.observeAutomatic(raw,sample,config,run,applied);
            var stops=RoundStops.select(previous==null?null:previous.stops(),input,raw,sample,run,frames);
            var selected=stops.frames();
            var axes=retention.checkpoint();
            Instant lastOnline=axes.values().stream().map(ForceDetailRetention.AxisState::previous).filter(Objects::nonNull)
                    .map(ForceDetailRetention.Position::at).max(Instant::compareTo).orElse(previous==null?null:previous.lastOnlineAt());
            var gap=previous==null?null:previous.gapAt();
            boolean missing=previous!=null && (!Objects.equals(previous.session(),session)
                    || java.time.Duration.between(previous.observedAt(),raw.sampledAt()).compareTo(java.time.Duration.ofSeconds(5))>0);
            if (missing || !raw.online() && (gap==null || previous.lastOnlineAt()!=null && previous.lastOnlineAt().isAfter(gap)))
                gap=raw.sampledAt();
            save(new State(source,session,raw.sequence(),raw.sampledAt(),lastOnline,gap,false,axes,selected,null,retention.windowDecisions(),stops.state()));
        } catch (RuntimeException failure) {
            retention.restore(previous==null?Map.of():previous.axes());
            throw failure;
        }
        enqueue(sink);
        return state.selected();
    }

    Write finish(Function<List<SavedFrame>,Write> close,Consumer<Write> sink) {
        enqueue(sink);
        if (state==null) throw new IllegalStateException("缺少待结算的自动观测");
        if (state.finished()) return state.conclusion();
        var previous=state;
        try {
            var pending=retention.finishAll();
            var selected=previous.stops()==null ? pending : RoundStops.ascent(previous.stops(),pending);
            save(new State(source,previous.session(),previous.sequence(),previous.observedAt(),previous.lastOnlineAt(),
                    previous.gapAt(),true,Map.of(),selected,close.apply(selected),retention.windowDecisions(),null));
        } catch (RuntimeException failure) {
            retention.restore(previous.axes());
            throw failure;
        }
        enqueue(sink);
        return state.conclusion();
    }

    boolean hasConclusion(String run) {
        return state!=null && state.conclusion()!=null && run.equals(state.conclusion().run().recordCode());
    }

    void retainLate(PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        if (raw.online() && sample.operationMode()==com.company.project.domain.bo.OperationMode.AUTO && raw.acquisition().sessionId()!=null) {
            var frame=new SavedFrame(raw.acquisition().sessionId()+":"+raw.sequence(),null,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample);
            lateEvidence=true;
            spool.saveLate(frame);
        }
    }

    private void save(State next) {
        spool.saveState(source,next);
        state=next;
        enqueued=false;
        conclusionEnqueued=false;
        windowsArchived=false;
    }

    void enqueue(Consumer<Write> sink) {
        if (state==null) return;
        if (!windowsArchived && state.windows()!=null && !state.windows().isEmpty()) {
            spool.saveWindowDecisions(source,taskId(),state.observedAt(),state.windows());
            windowsArchived=true;
        }
        if (!enqueued && !state.selected().isEmpty()) {
            var frames=state.selected().stream().map(frame->frame.withRun(null)).toList();
            sink.accept(new Write(taskId(),source,1,state.observedAt(),null,null,null,List.of(),null,null,false,frames));
            enqueued=true;
        }
        if (!conclusionEnqueued && state.conclusion()!=null) {
            sink.accept(state.conclusion());
            conclusionEnqueued=true;
        }
    }

    private String taskId() {
        return UUID.nameUUIDFromBytes((source+"/"+state.session()+"/"+state.sequence()+"/"
                +state.observedAt()+"/"+state.finished()).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
