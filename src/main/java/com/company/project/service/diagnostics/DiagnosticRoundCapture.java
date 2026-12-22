package com.company.project.service.diagnostics;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.AutomaticRunStage;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 编码器缺测时用现场运行反馈维持诊断文件的归属。此状态不参与业务开轮、时长和统计。 */
final class DiagnosticRoundCapture {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    record Target(String fileKey, Instant started, String rowRun) {}
    record Capture(String key, Instant started, Long mapping, String business, boolean descending, boolean completionLow) {
        Target target() { return new Target(key,started,business == null ? key : business); }
    }
    private final Path file;
    private boolean loaded;
    private Capture active;
    private Boolean previousComplete,previousActivity;
    private Instant completedAt, activityAt;
    private boolean awaitingStart;

    DiagnosticRoundCapture(Path directory) { file=directory.resolve("diagnostic-round.json"); }

    Target observe(PlcDeviceSnapshotBo raw, TelemetrySample sample, String business, Instant businessStart,
                   boolean enabled, boolean historyEnabled) throws IOException {
        if (!raw.online()) return null;
        if (!loaded) {
            if (Files.exists(file)) active=JSON.readValue(file.toFile(),Capture.class);
            loaded=true;
        }
        var mode=OperationMode.fromFeedback(value(raw,"operationMode"));
        if (mode == null && sample != null) mode=sample.operationMode();
        var stage=AutomaticRunStage.decode(value(raw,"automaticRunState"));
        var completionReading=reading(raw,"cycleCompleted");
        var activityReading=reading(raw,"automaticCycleActive");
        // 测量组可能携带上一次状态组的值。旧的低电平不能撤销刚由状态组看到的完成沿。
        Boolean completed=null, activity=null;
        if (completionReading!=null && (completedAt==null || !completionReading.at().isBefore(completedAt))) {
            completed=completionReading.bit(); completedAt=completionReading.at();
        }
        if (activityReading!=null && (activityAt==null || !activityReading.at().isBefore(activityAt))) {
            activity=activityReading.bit(); activityAt=activityReading.at();
        }
        boolean completionEdge=Boolean.TRUE.equals(completed) && Boolean.FALSE.equals(previousComplete);
        boolean activityEdge=Boolean.TRUE.equals(activity) && Boolean.FALSE.equals(previousActivity);
        if (completed!=null) previousComplete=completed;
        if (activity!=null) previousActivity=activity;
        if (Boolean.FALSE.equals(completed) || activityEdge) awaitingStart=false;
        boolean up=direction(raw,"winchUp"), down=direction(raw,"winchDown");
        boolean ascending=stage==AutomaticRunStage.ASCENDING || stage==null && up && !down;
        boolean descending=stage==AutomaticRunStage.DESCENDING || stage==null && down && !up;
        boolean terminal=mode==OperationMode.MANUAL || completionEdge
                || active!=null && active.completionLow() && Boolean.TRUE.equals(completed)
                || on(raw,"cycleAbnormalEnd") && off(raw,"automaticCycleActive");
        var mapping=raw.acquisition().mappingVersion();
        var next=active;
        // 同一业务轮恢复正常高度后继续写原诊断文件。新业务轮、点表变化或新行程不可继承旧轮。
        if (next!=null && (!Objects.equals(mapping,next.mapping())
                || business!=null && next.business()!=null && !business.equals(next.business())
                || next.business()==null && next.descending() && ascending
                || sample!=null && next.business()!=null && business==null))
            next=null;
        if (next!=null && next.descending() && stage==AutomaticRunStage.WAITING) terminal=true;
        var target=business==null ? null : new Target(business,businessStart,business);
        if (next!=null && sample!=null && business!=null && next.business()==null)
            next=new Capture(next.key(),next.started(),mapping,business,next.descending(),next.completionLow());
        boolean autoActivity=Boolean.TRUE.equals(activity) || stage!=null && stage!=AutomaticRunStage.WAITING;
        boolean automatic=mode==OperationMode.AUTO || mode==null && autoActivity;
        if (next==null && business==null && !terminal && !awaitingStart && sample!=null && automatic
                && (!historyEnabled || sample.winches().isEmpty() || sample.winches().stream().anyMatch(w->!w.heightValid()))
                && (autoActivity || on(raw,"systemState")
                || sample.winches().stream().anyMatch(w->"UP".equals(w.direction()) || "DOWN".equals(w.direction())))) {
            String seed=raw.deviceId()+"/"+raw.acquisition().sessionId()+"/"+raw.sequence()+"/"+raw.sampledAt();
            next=new Capture("DIAG-"+UUID.nameUUIDFromBytes(seed.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    raw.sampledAt(),mapping,null,false,false);
        }
        if (next!=null) {
            if (!next.descending() && descending || !next.completionLow() && Boolean.FALSE.equals(completed))
                next=new Capture(next.key(),next.started(),mapping,next.business(),next.descending() || descending,
                        next.completionLow() || Boolean.FALSE.equals(completed));
            target=next.target();
            // 已关联的业务轮仍可收到最后的停稳批次，由业务轮切换释放关联。
            if (terminal && next.business()==null) next=null;
        }
        if (completionEdge || terminal && Boolean.TRUE.equals(completed)) awaitingStart=true;
        if (!Objects.equals(active,next)) {
            if (enabled) save(next);
            active=next;
        }
        return sample==null ? null : target;
    }

    private void save(Capture next) throws IOException {
        if (next==null) { Files.deleteIfExists(file); return; }
        Files.createDirectories(file.getParent());
        Path tmp=Files.createTempFile(file.getParent(),"capture-",".tmp");
        try {
            JSON.writeValue(tmp.toFile(),next);
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(tmp); }
    }

    // 关闭期间仍可在内存观察到轮界。再次开启时只记住当前归属，开关时间会排除此轮。
    void checkpointOnEnable() throws IOException { if (loaded) save(active); }

    private static BigDecimal value(PlcDeviceSnapshotBo raw,String field) {
        return raw.points().stream().filter(p->field.equals(p.field()) && p.valid() && p.index()==1)
                .map(PlcDeviceSnapshotBo.Point::value).filter(Objects::nonNull).findFirst().orElse(null);
    }
    private static boolean on(PlcDeviceSnapshotBo raw,String field) {
        var v=value(raw,field); return v!=null && v.compareTo(BigDecimal.ONE)==0;
    }
    private static boolean off(PlcDeviceSnapshotBo raw,String field) {
        var v=value(raw,field); return v!=null && v.signum()==0;
    }
    private record Reading(boolean bit,Instant at) {}
    private static Reading reading(PlcDeviceSnapshotBo raw,String field) {
        return raw.points().stream().filter(p->field.equals(p.field()) && p.index()==1 && p.valid() && p.value()!=null
                && (p.value().signum()==0 || p.value().compareTo(BigDecimal.ONE)==0))
                .map(p->new Reading(p.value().signum()!=0,p.observedAt()==null?raw.sampledAt():p.observedAt()))
                .findFirst().orElse(null);
    }
    private static boolean direction(PlcDeviceSnapshotBo raw,String field) {
        return raw.points().stream().anyMatch(p->field.equals(p.field()) && p.valid() && p.value()!=null
                && p.value().compareTo(BigDecimal.ONE)==0);
    }
}
