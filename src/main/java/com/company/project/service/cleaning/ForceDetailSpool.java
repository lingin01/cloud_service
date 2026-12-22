package com.company.project.service.cleaning;

import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailPoint;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.nio.charset.StandardCharsets;

/** 开放米段只保留候选描述。原始采样和拒收原因独立刷盘，供故障追溯。 */
@org.springframework.stereotype.Component
final class ForceDetailSpool {
    private final Path directory;
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.organize-evidence:true}")
    boolean organizeEvidence;

    private Path target(String group,LocalDate day,String name){
        Path legacy=directory.resolve(name);
        if(!organizeEvidence)return legacy;
        if(Files.exists(legacy,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(legacy,LinkOption.NOFOLLOW_LINKS))throw new IllegalStateException("旧采样路径类型异常");
            return legacy;
        }
        return EvidenceLayout.destination(directory,group,day,name);
    }
    private final ObjectMapper mapper;
    private String process=UUID.randomUUID().toString();
    private boolean hasRun;
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.evidence-retention.cleanup-after-settlement:false}")
    boolean separateCompletedBatches;

    synchronized boolean stillSealed(String activeBatch) {
        return !hasRun && process.equals(activeBatch);
    }

    // 只在已确认空闲时换批。继续采集使用新文件名，旧指针仍可按原路径读取。
    synchronized String sealCompletedBatch() throws IOException {
        if(hasRun) {
            travelJournal.close();
            previousKey=null;
            previousPayload=null;
            process=UUID.randomUUID().toString();
            hasRun=false;
            checkpointRevision++;
        }
        return process;
    }

    private void writingRun() {
        hasRun=true;
        checkpointRevision++;
    }
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final int[] REPLACE_RETRY_DELAYS_MS = {5, 10, 20};
    private record Evidence(String key, SavedFrame frame, int slot, String decision, DetailPoint detail) {}
    private String previousKey;
    private Pointer previousPayload;
    private final LinkedHashMap<String,Boolean> travelKeys = new LinkedHashMap<>();
    private static final Set<String> TRAVEL_FIELDS=Set.of("operationMode","encoderCount","winchHeight","winchUp","winchDown",
            "winchRunning","winchState","systemState","automaticRunState","automaticCycleActive","cycleCompleted",
            "cycleAbnormalEnd","emergency","fault");

    private final TravelJournal travelJournal = new TravelJournal();
    // 本机配置按需开启。未配置的环境沿用 JSONL，明细指针与归轮文件始终不变。
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.travel-gzip:false}")
    boolean travelGzip;

    @jakarta.annotation.PreDestroy
    synchronized void closeTravel() throws IOException { travelJournal.close(); }

    private record TravelEvidence(String key,String run,PlcDeviceSnapshotBo sample) {}

    synchronized void saveTravelEvidence(PlcDeviceSnapshotBo raw,String run) {
        var acq=raw.acquisition();
        String batch=raw.deviceId()+"/"+acq.sessionId()+"/"+raw.sequence()+"/"+raw.sampledAt()+"/"+acq.group();
        if (travelKeys.containsKey(batch)) return;
        if(run!=null)writingRun();
        var points=raw.points().stream().filter(p->TRAVEL_FIELDS.contains(p.field())).toList();
        var sample=new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points,
                raw.operationModeAligned(),raw.operationModeObservedAt(),acq);
        var day=LocalDate.ofInstant(raw.sampledAt(),ZONE);
        var file=target("travel",day,"travel-"+day+"-"+process
                +(travelGzip?".jsonl.gz":".jsonl"));
        try {
            travelJournal.append(file,mapper.writeValueAsBytes(new TravelEvidence(batch,run,sample)),travelGzip);
        } catch (IOException failure) {
            throw new UncheckedIOException("行程采样未确认，保留待写批次",failure);
        }
        if (travelKeys.size()>=256) travelKeys.remove(travelKeys.keySet().iterator().next());
        travelKeys.put(batch,Boolean.TRUE);
    }

    synchronized void saveOwnedFrames(String run,List<SavedFrame> frames) {
        if (!frames.isEmpty()) {
            writingRun();
            appendJournal(target("owned",null,"owned-"+key(run)+"-"+process+".jsonl"),frames);
        }
    }

    List<SavedFrame> loadOwnedFrames(String run) {
        if (!Files.isDirectory(directory)) return List.of();
        var result=new LinkedHashMap<String,SavedFrame>();
        try {
            String prefix="owned-"+key(run)+"-";
            for (Path path:EvidenceLayout.files(directory,"owned")) {
                String name=path.getFileName().toString();
                if(!name.startsWith(prefix)||!name.endsWith(".jsonl"))continue;
                // A terminated line was fully written. Ignore a partial tail after process termination.
                try (var channel=FileChannel.open(path,StandardOpenOption.READ);
                     var reader=Files.newBufferedReader(path)) {
                    long bytes=channel.size();
                    if (bytes==0) continue;
                    var last=ByteBuffer.allocate(1);
                    boolean complete=channel.read(last,bytes-1)==1 && last.get(0)=='\n';
                    String next=reader.readLine();
                    while (next!=null) {
                        String line=next;
                        next=reader.readLine();
                        if (next==null && !complete) break;
                        var frame=mapper.readValue(line,SavedFrame.class);
                        if (!run.equals(frame.recordCode())) throw new IOException("历史选点归属不符");
                        result.merge(frame.sampleKey(),frame,RunHistoryBo::mergeFrames);
                    }
                }
            }
        } catch(IOException failure) { throw new UncheckedIOException("无法恢复本轮已选采样",failure); }
        return List.copyOf(result.values());
    }

    private void appendJournal(Path path,List<?> records) {
        try {
            Files.createDirectories(directory);
            try (var file=FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.WRITE)) {
                long start=file.size();
                file.position(start);
                try {
                    for (var record:records) {
                        byte[] bytes=mapper.writeValueAsBytes(record);
                        var line=ByteBuffer.allocate(bytes.length+1).put(bytes).put((byte)'\n').flip();
                        while (line.hasRemaining()) file.write(line);
                    }
                    file.force(true);
                } catch(IOException failure) {
                    try { file.truncate(start); file.force(true); }
                    catch(IOException cleanup) { failure.addSuppressed(cleanup); }
                    throw failure;
                }
            }
        } catch(IOException failure) { throw new UncheckedIOException("运行原始证据未刷盘，采样未确认",failure); }
    }

    RunHistoryTracker.TrackingState loadTracking(String source) {
        Path path=directory.resolve("tracking-"+key(source)+".json");
        if (!Files.exists(path)) return null;
        try {
            return mapper.readerFor(RunHistoryTracker.TrackingState.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(Files.readAllBytes(path));
        } catch(IOException failure) { throw new UncheckedIOException("无法恢复自动运行跟踪",failure); }
    }

    void saveTracking(String source,RunHistoryTracker.TrackingState checkpoint) {
        writeAtomic(directory.resolve("tracking-"+key(source)+".json"),checkpoint);
    }

    void saveTrackingInput(RunHistoryTracker.TrackingInput input) {
        writeAtomic(directory.resolve("tracking-input-"+key(input.raw().deviceId())+".json"),input);
    }

    List<RunHistoryTracker.TrackingInput> trackingInputs() {
        if (!Files.isDirectory(directory)) return List.of();
        var inputs=new java.util.ArrayList<RunHistoryTracker.TrackingInput>();
        try (var files=Files.newDirectoryStream(directory,"tracking-input-*.json")) {
            for (var path:files) inputs.add(mapper.readerFor(RunHistoryTracker.TrackingInput.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(Files.readAllBytes(path)));
        } catch(IOException failure) { throw new UncheckedIOException("无法恢复尚未处理的自动记录采样",failure); }
        return List.copyOf(inputs);
    }

    void saveCandidate(RunHistoryTracker.Candidate candidate) {
        writeAtomic(target("candidate",LocalDate.ofInstant(candidate.firstObservedAt(),ZONE),"candidate-"+key(candidate.id())+".json"),candidate);
    }

    static UUID key(String value) { return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)); }

    java.time.LocalDateTime loadNextStart(String scope) {
        var path = directory.resolve("next-start-" + key(scope) + ".json");
        if (Files.notExists(path)) return null;
        try {
            return mapper.readValue(Files.readAllBytes(path), java.time.LocalDateTime.class);
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取上次启动排程", failure);
        }
    }

    void saveNextStart(String scope, java.time.LocalDateTime scheduledFor) {
        writeAtomic(directory.resolve("next-start-" + key(scope) + ".json"), scheduledFor);
    }

    ForceDetailSpool(ObjectMapper mapper,
            @org.springframework.beans.factory.annotation.Value("${cleaning.history.detail-evidence-directory:var/history-inbox/force-detail-evidence}") String directory) {
        this.mapper=mapper;this.directory=Path.of(directory).toAbsolutePath().normalize();
    }

    record Pointer(Path path,long offset,int bytes) {}

    synchronized boolean writingTravel(Path file) { return travelJournal.writing(file); }

    private long checkpointRevision;
    synchronized long checkpointRevision() { return checkpointRevision; }
    synchronized boolean referenced(Path file) {
        return writingTravel(file) || previousPayload!=null && previousPayload.path().equals(file);
    }

    /** 无法读取任一恢复检查点时由上层统一标为未核验。 */
    LocalDate recoveryFrom() {return recoveryFrom(false);}

    LocalDate recoveryFrom(boolean afterSettlement) {
        // 三种检查点写入时机不同，不能只从自动明细的来源列表反查在途轮。
        var dates=new java.util.ArrayList<java.time.Instant>();
        try (var files=Files.newDirectoryStream(directory,"{tracking-*,round-*,auto-*}.json")) {
            for (var path:files) {
                var name=path.getFileName().toString();
                if (name.startsWith("round-segment-")) continue;
                if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("恢复文件类型异常 "+name);
                if (name.startsWith("auto-")) {
                    var detail=loadState(path);
                    if (!detail.finished() && (!afterSettlement || !idleObservation(detail)))dates.add(detail.observedAt());
                } else if (name.startsWith("tracking-input-")) {
                    var input=reviewCheckpoint(path,RunHistoryTracker.TrackingInput.class);
                    var raw=input.raw();
                    var tracked=afterSettlement?loadTracking(raw.deviceId()):null;
                    // 与重启回放共用判定。跟踪输入保留最后一帧，只有未消费的帧需要恢复。
                    if(tracked==null || !name.equals("tracking-input-"+key(raw.deviceId())+".json")
                            || !RunHistoryTracker.alreadyTracked(tracked.session(),tracked.sequence(),tracked.trackedAt(),raw))
                        dates.add(raw.sampledAt());
                } else if (name.startsWith("tracking-")) {
                    var state=reviewCheckpoint(path,RunHistoryTracker.TrackingState.class);
                    if (state.active()!=null) dates.add(state.active().snapshot().startedAt());
                    if (state.candidate()!=null) dates.add(state.candidate().firstObservedAt());
                } else {
                    var round=reviewCheckpoint(path,RoundObservations.Checkpoint.class);
                    if (round.active()!=null) dates.add(round.active().startedAt());
                }
            }
        } catch (IOException failure) { throw new UncheckedIOException("行程恢复依赖未核实",failure); }
        return dates.stream().min(java.time.Instant::compareTo).map(at->LocalDate.ofInstant(at,ZONE)).orElse(null);
    }

    private boolean idleObservation(IndependentForceDetail.State state) {
        if(state.source()==null || state.session()==null || state.observedAt()==null || state.axes()==null
                || state.selected()==null || !state.selected().isEmpty() || state.conclusion()!=null
                || state.stops()!=null && state.stops().run()!=null
                || state.axes().values().stream().anyMatch(axis->axis.meter()!=null || axis.moved() && !axis.stopWritten()))
            return false;
        var tracked=loadTracking(state.source());
        return tracked!=null && tracked.active()==null && tracked.candidate()==null
                && state.session().equals(tracked.session()) && tracked.sequence()>=state.sequence()
                && tracked.trackedAt()!=null && !tracked.trackedAt().isBefore(state.observedAt());
    }

    private <T> T reviewCheckpoint(Path path,Class<T> type) throws IOException {
        return mapper.readerFor(type)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .readValue(Files.readAllBytes(path));
    }

    Path evidenceDirectory() {
        return directory;
    }

    synchronized Pointer append(SavedFrame frame,int slot,String decision) {
        if(frame.recordCode()!=null)writingRun();
        var day=LocalDate.ofInstant(frame.sampledAt(),ZONE);
        Path target=target("detail",day,"detail-"+day+"-"+process+".jsonl");
        try {
            Files.createDirectories(directory);
            String key=frame.raw().deviceId()+"/"+frame.sampleKey()+"/"+frame.recordCode();
            boolean newPayload=!key.equals(previousKey);
            byte[] payload=mapper.writeValueAsBytes(new Evidence(key,newPayload?frame:null,slot,decision,frame.detailPoints().get(slot)));
            try(var channel=FileChannel.open(target,StandardOpenOption.CREATE,StandardOpenOption.WRITE)) {
                long offset=channel.size();channel.position(offset);
                var data=ByteBuffer.wrap(payload);
                while (data.hasRemaining()) channel.write(data);
                channel.write(ByteBuffer.wrap(new byte[]{'\n'}));
                channel.force(false);
                if (newPayload) {previousKey=key;previousPayload=new Pointer(target,offset,payload.length);}
                return previousPayload;
            }
        } catch(IOException failure) {
            throw new UncheckedIOException("拉力采样证据暂存失败",failure);
        }
    }

    SavedFrame read(Pointer pointer) {
        try(var channel=FileChannel.open(pointer.path(),StandardOpenOption.READ)) {
            channel.position(pointer.offset());
            var data=ByteBuffer.allocate(pointer.bytes());
            while (data.hasRemaining()) if (channel.read(data)<0) throw new IOException("留样文件缺少完整批次");
            return mapper.readValue(data.array(),Evidence.class).frame();
        } catch(IOException failure) {
            throw new UncheckedIOException("无法读取已留存的拉力采样证据",failure);
        }
    }

    IndependentForceDetail.State loadState(String source) {
        Path path=statePath(source);
        if (Files.notExists(path)) return null;
        return loadState(path);
    }

    private IndependentForceDetail.State loadState(Path path) {
        try {
            return mapper.readerFor(IndependentForceDetail.State.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readValue(Files.readAllBytes(path));
        } catch (IOException failure) {
            throw new UncheckedIOException("无法恢复自动拉力留样窗口",failure);
        }
    }

    java.util.List<String> checkpointSources() {
        if (Files.notExists(directory)) return java.util.List.of();
        try (var files=Files.newDirectoryStream(directory,"auto-*.json")) {
            var result=new java.util.ArrayList<String>();
            for (var file:files) result.add(loadState(file).source());
            return result;
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取自动拉力恢复索引",failure);
        }
    }

    void saveState(String source,IndependentForceDetail.State state) {
        writeAtomic(statePath(source),state);
        // 回底后的下一批待机采样可能成为下一轮底部首点，避免它继续写入上一轮原件。
        if(separateCompletedBatches && state.finished()) {
            try {sealCompletedBatch();}
            catch(IOException failure){throw new UncheckedIOException("已结束轮次的行程文件关闭失败",failure);}
        }
    }

    RoundObservations.Checkpoint loadRoundEvidence(String source) {
        var path = roundPath(source);
        if (Files.notExists(path)) return null;
        try {
            return mapper.readValue(Files.readAllBytes(path), RoundObservations.Checkpoint.class);
        } catch (IOException failure) {
            throw new UncheckedIOException("无法恢复原轮阶段和等待证据", failure);
        }
    }

    void saveRoundEvidence(RoundObservations.Checkpoint checkpoint) {
        writeAtomic(roundPath(checkpoint.source()), checkpoint);
        if (checkpoint.active() != null) {
            var active = checkpoint.active();
            var id = UUID.nameUUIDFromBytes((checkpoint.source() + "/" + active.runCode()).getBytes(StandardCharsets.UTF_8));
            writeAtomic(target("round-segment",null,"round-segment-" + id + ".json"), active);
        }
    }

    private Path roundPath(String source) {
        return directory.resolve("round-" + UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)) + ".json");
    }

    void saveLate(SavedFrame frame) {
        var id=UUID.nameUUIDFromBytes((frame.raw().deviceId()+"/"+frame.sampleKey()).getBytes(StandardCharsets.UTF_8));
        Path path=target("late",LocalDate.ofInstant(frame.sampledAt(),ZONE),"late-"+id+".json");
        if (Files.notExists(path)) writeAtomic(path,new Evidence(frame.sampleKey(),frame,0,"LATE_UNASSIGNED",null));
    }

    private record WindowArchive(String source,String task,java.time.Instant observedAt,java.util.List<ForceDetailRetention.WindowDecision> windows) {}

    void saveWindowDecisions(String source,String task,java.time.Instant at,java.util.List<ForceDetailRetention.WindowDecision> decisions) {
        Path path=target("window",LocalDate.ofInstant(at,ZONE),"window-"+task+".json");
        if (Files.notExists(path)) writeAtomic(path,new WindowArchive(source,task,at,decisions));
    }

    private void writeAtomic(Path path,Object state) {
        Path temporary=path.resolveSibling(path.getFileName()+".tmp");
        try {
            Files.createDirectories(directory);
            var data=ByteBuffer.wrap(mapper.writeValueAsBytes(state));
            try (var channel=FileChannel.open(temporary,StandardOpenOption.CREATE,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)) {
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            }
            synchronized(this) {
                replaceCheckpoint(temporary, path);
                checkpointRevision++;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("自动拉力窗口暂存失败，采集批次未确认",failure);
        }
    }

    private static void replaceCheckpoint(Path temporary, Path target) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException denied) {
                // Windows 读取方短时占用目标时，复用已刷盘的临时文件重试。
                if (attempt == REPLACE_RETRY_DELAYS_MS.length) throw denied;
                try {
                    Thread.sleep(REPLACE_RETRY_DELAYS_MS[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    denied.addSuppressed(interrupted);
                    throw denied;
                }
            }
        }
    }

    private Path statePath(String source) {
        return directory.resolve("auto-"+UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8))+".json");
    }
}
