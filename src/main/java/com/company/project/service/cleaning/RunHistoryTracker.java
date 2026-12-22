package com.company.project.service.cleaning;

import com.company.project.domain.bo.telemetry.SharedHeightSelection;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.LastMeasuredHeight;
import com.company.project.domain.bo.SystemRealtimeStatusBo.Status;
import com.company.project.domain.bo.plc.AlarmRules;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcFaultDefinition;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.service.diagnostics.RoundCsvRecorder.Parked;
import com.company.project.domain.bo.telemetry.RoundEvidence;
import java.math.*;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

/**
 * 按设备跟踪实际运动、连续告警及上行统计，并将本批历史变化交给暂存入口。
 * 暂存失败时复用同一写入任务，避免重试重复开轮、计数或生成告警编号。
 */
final class RunHistoryTracker {
    private com.company.project.service.diagnostics.RoundCsvRecorder diagnosticCsv;
    void setDiagnosticCsv(com.company.project.service.diagnostics.RoundCsvRecorder recorder) { diagnosticCsv=recorder; }
    void recordDiagnostics(PlcDeviceSnapshotBo raw,TelemetrySample sample,PlcAccessProperties.Device config) {
        if (sample!=null) logRopeReadings(devices.computeIfAbsent(raw.deviceId(),id->new Device()),raw,sample,config);
        if (diagnosticCsv!=null) diagnosticCsv.recordFrame(null,null,raw,sample,false);
    }

    private void logRopeReadings(Device device,PlcDeviceSnapshotBo raw,TelemetrySample sample,
                                 PlcAccessProperties.Device config) {
        for (var line:device.ropeLog.observe(raw,sample,config)){
            MaintenanceLog.FIELD_DETAIL.info("{} 设备={} 轮次键={} {}",MaintenanceLog.time(raw.sampledAt()),raw.deviceId(),
                    device.run==null?null:device.run.code,MaintenanceLog.clean(line));
            MaintenanceLog.rope(raw.deviceId(),device.run==null?null:device.run.code,raw.sampledAt(),line);
        }
    }
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RunHistoryTracker.class);
    private static final Duration RECONNECT_WINDOW = Duration.ofSeconds(5);
    private static final BigDecimal MOTION_TOLERANCE = new BigDecimal("0.001");
    private static final BigDecimal LOW_WINDOW = new BigDecimal("0.2");
    private static final BigDecimal TOP_WINDOW = new BigDecimal("1.5");
    // 采集会话编号与设备编号、采集序号共同标识历史批次。
    private final String captureId = UUID.randomUUID().toString();
    String captureId(){return captureId;}
    private final Map<String, Device> devices = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, List<Event>> publishedAlarmObjects = new java.util.concurrent.ConcurrentHashMap<>();
    private ForceDetailSpool detailSpool;
    void setDetailSpool(ForceDetailSpool spool) { detailSpool=spool; }
    private boolean referenceRounds;
    void setReferenceRounds(boolean enabled) { referenceRounds=enabled; }
    private boolean independentAutoDetail;
    void enableIndependentAutoDetail() { independentAutoDetail=true; }
    /** 跨批次保留实际高度、当前轮次、活动告警和待暂存任务。 */
    private boolean needsReview;
    synchronized boolean settledForArchive(){
        return !needsReview && devices.values().stream().noneMatch(d->d.run!=null || d.unresolvedUntil!=null || d.pending!=null
                || d.automaticDetails!=null && !d.automaticDetails.settledForArchive() || d.pendingTracking!=null
                || d.pendingEncoderEvents!=null || d.detailConclusion!=null || d.alarmPending!=null
                || d.timedWrite!=null || d.detailStopWrite!=null || d.candidate!=null
                || d.manualDetailBatch!=null && !d.manualDetailBatch.isEmpty());
    }

    private static final class Device {
        final EncoderHealth encoders=new EncoderHealth();
        final EncoderHealth shadowEncoders=new EncoderHealth();
        TelemetrySample previousShadow;
        final RopeLimitLog ropeLog=new RopeLimitLog();
        final RunSignals signals=new RunSignals();
        long sequence = Long.MIN_VALUE;
        String detailSession;
        IndependentForceDetail automaticDetails;
        TelemetrySample previousPosition;
        Write pendingEncoderEvents;
        Instant displaySavedAt;
        Map<String,LastMeasuredHeight> savedDisplayHeights=Map.of();
        TelemetrySample lastDisplay;
        Map<String,LastMeasuredHeight> lastDisplayHeights=Map.of();
        PlcDeviceSnapshotBo previousTimingRaw;
        TelemetrySample previousTiming;
        TelemetrySample previousForceSample;
        boolean previouslyLevel;
        Instant workBoundaryAt;
        Instant runEndObservedAt;
        Instant alarmModeAt;
        OperationMode alarmMode;
        Boolean lastStateActivity;
        boolean faultPeriod;
        boolean maintenance;
        OperationMode lastMode;
        OperationMode lastObservedMode;
        ForceDetailRetention manualDetails;
        List<SavedFrame> manualDetailBatch;
        final Deque<StationaryObservation> recentPosition = new ArrayDeque<>();
        volatile Active run;
        volatile Instant unresolvedUntil;
        StationaryObservation lastStandby;
        final Map<String, Event> events = new LinkedHashMap<>();
        Write pending;
        boolean pendingInInbox;
        DetailConclusion detailConclusion;
        Write alarmPending;
        Write timedWrite;
        Write detailStopWrite;
        long statusSequence = Long.MIN_VALUE;
        Instant statusAt;
        boolean roundLoaded;
        boolean trackingLoaded;
        Candidate candidate;
        TrackingState pendingTracking;
        TrackingInput trackingInput;
        Instant trackedAt;
        RoundObservations endedRound;
        RoundObservations.Checkpoint savedRound;
        RoundWaitOpening.Standby intervalStandby;
        Boolean cycleCompleted, cycleAbnormalEnd;
        String statusSession;
        Instant cycleCompletedAt;
        Instant cycleEndObservedAt;
        long alarmSequence = Long.MIN_VALUE;
    }
    private record DetailConclusion(Active run,Write write) {}
    record Candidate(String id,String source,String session,Long mappingVersion,long firstSequence,Instant firstObservedAt,
                     long lastSequence,Instant lastObservedAt,String direction,boolean hasGap,String confirmedRun) {}
    record TrackingState(String session,long sequence,PlcDeviceSnapshotBo previousRaw,TelemetrySample previous,
                         boolean previouslyLevel,Instant workBoundaryAt,OperationMode lastMode,
                         Candidate candidate,ActiveState active,Instant trackedAt,EncoderHealth.State encoders,
                         TelemetrySample previousForceSample,StationaryObservation lastStandby,EncoderHealth.State shadow) {}
    record ActiveState(Run snapshot,Set<String> participants,TelemetrySample lastOnline,StationaryObservation standby,
                       AutomaticTravelTiming.State travel,AutomaticRunLifecycle.State lifecycle,boolean hasAscent,
                       boolean reachedTop,RoundEvidence observations,List<SharedHeightSelection.Point> sharedBounds) {}
    record TrackingInput(PlcDeviceSnapshotBo raw,TelemetrySample sample,PlcAccessProperties.Device config,
                         Map<String,Object> parameters,long cutoverMs,AppliedForceSpeed applied) {}
    /** 从开轮到结束累积的数据，使用开轮时固化的参数、标定和统计规则。 */
    private static final class Active {
        final SharedHeightCurve sharedCurve=new SharedHeightCurve();
        Map<String,Object> archiveConfiguration() {
            var archived=new LinkedHashMap<>(configuration);
            if (SharedHeightSelection.RULE.equals(configuration.get("sharedHeightRule")))
                archived.put("sharedHeightPoints",sharedCurve.selected());
            if (ascentEndpoints()) {
                var bottom=new TreeSet<Integer>();
                var top=new TreeSet<Integer>();
                for (var frame:details) frame.detailPoints().forEach((slot,point)->{
                    if (point.motion()==DetailMotion.BOTTOM_STOP && frame.sampledAt().isBefore(started)) bottom.add(slot);
                    if (point.motion()==DetailMotion.TOP_STOP && frame.sampledAt().isAfter(started)) top.add(slot);
                });
                archived.put("endpointSummary","出发前底部 "+bottom+"，折返顶部 "+top
                        +(bottom.size()<participants.size()?"，部分轴缺少连续底部稳态或有效拉力":"")
                        +(top.size()<participants.size()?"，部分轴未取得有效顶部稳态":""));
            }
            return archived;
        }
        final AutomaticRunLifecycle lifecycle = new AutomaticRunLifecycle();
        Set<String> participants = Set.of();
        final Map<String, SavedFrame> selectedFrames = new LinkedHashMap<>();
        Instant lowSince;
        boolean hasAscent;
        final String code;
        final Instant started;
        TelemetrySample lastOnline;
        final Map<String,AxisPosition> lastPositions = new LinkedHashMap<>();
        final Map<String,AxisRecovery> recoveringAxes = new LinkedHashMap<>();
        final List<RecoveredAscentGap> pendingGaps = new ArrayList<>();
        boolean disconnected;
        final List<RecoveredAscentGap> recoveredGaps = new ArrayList<>();
        boolean reachedTop, abnormal;
        final BigDecimal lowerLimit, upperLimit;
        StationaryObservation standby;
        final AutomaticTravelTiming travel;
        RoundObservations observations;
        final Set<Integer> reachedUpperLimit=new HashSet<>();
        final Set<Integer> descending=new HashSet<>();
        final Set<Integer> descendedAfterTop=new HashSet<>();
        Map<String,StartPoint> startPoints=Map.of();
        final Map<String, Measure> measures = new TreeMap<>();
        final Map<String, Extremum> extrema = new TreeMap<>();
        final Map<String, Long> motion = new TreeMap<>();
        final HeightWindowCompression compression;
        final ForceDetailRetention detail;
        final List<SavedFrame> details = new ArrayList<>();
        boolean detailSeeded;
        // 每台绞机的连续上行段单独编号，用于曲线分段。
        final Map<Integer, String> segments = new HashMap<>();
        final Set<String> eventCodes = new HashSet<>();
        final Map<String, Object> configuration;
        // 上一批参与上行统计的样本，供累计连续上行的观测时长。
        TelemetrySample previous;
        Active(Instant started, Map<String,Object> configuration, StationaryObservation standby,
               AutomaticTravelTiming.End startEnd,ForceDetailSpool spool,String stableCode) {
            this.started=started;this.configuration=configuration;
            this.code=stableCode==null?"RUN-"+UUID.randomUUID():stableCode;
            this.detail=independent()?null:configuration.containsKey("detailRuleVersion")?new ForceDetailRetention(spool):null;
            this.standby=standby;
            this.travel=startEnd == null ? null : new AutomaticTravelTiming(startEnd,started);
            lowerLimit=heightLimit(configuration.get("heightMin"));
            upperLimit=heightLimit(configuration.get("heightMax"));
            compression=new HeightWindowCompression(new BigDecimal(configuration.get("historyJumpAbsoluteKg").toString()),
                    new BigDecimal(configuration.get("historyJumpRelative").toString()),
                    lowerLimit,upperLimit,usesHeightReference(configuration));
        }
        boolean ascentEndpoints() { return RunHistoryBo.ascentEndpoints(configuration); }
        boolean peerHeights() { return referenceTiming() || Boolean.TRUE.equals(configuration.get("peerHeightTravel")); }
        boolean referenceTiming() { return RoundFrameAnalysis.RULE.equals(configuration.get("cycleRuleVersion")); }
        boolean independent() {
            return com.company.project.domain.bo.telemetry.RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(configuration.get("detailRuleVersion"));
        }
    }
    private record AxisPosition(BigDecimal height,Instant at,Long mapping) {}
    private record AxisRecovery(AxisPosition before,AxisPosition previous) {}
    private record StationaryObservation(String sampleKey,TelemetrySample sample,PlcDeviceSnapshotBo raw) {}
    /** 由相邻有效高度的变化得到各台设备的运动方向。 */
    record Motion(List<String> directions) {
        boolean up(){return directions.contains("UP");}
        boolean down(){return directions.contains("DOWN");}
        boolean complete(){return !directions.contains("UNKNOWN");}
        boolean stopped(){return directions.stream().allMatch(d->"STOP".equals(d) || RoundFrameAnalysis.MISSING.equals(d));}
        boolean stoppedAt(TelemetrySample sample) {
            return stopped() && sample.winches().stream().filter(RunHistoryTracker::participant)
                    .allMatch(w -> (w.heightValid() || directions.contains(RoundFrameAnalysis.MISSING)) && "STOP".equals(w.direction()));
        }
        boolean agreesWith(TelemetrySample before, TelemetrySample after) {
            if (!complete() || up() && down() || directions.isEmpty()
                    || before.winches().size() != directions.size() || after.winches().size() != directions.size()) return false;
            String travel = up() ? "UP" : down() ? "DOWN" : null;
            for (int i = 0; i < directions.size(); i++) {
                var winch = after.winches().get(i);
                if (!participant(winch)) continue;
                String feedback = winch.direction();
                if (!"STOP".equals(feedback) && !"UP".equals(feedback) && !"DOWN".equals(feedback)) return false;
                if (travel != null && !"STOP".equals(feedback) && !travel.equals(feedback)) return false;
                String measured = directions.get(i);
                if (RoundFrameAnalysis.MISSING.equals(measured)) continue;
                if (!"STOP".equals(measured) && !measured.equals(feedback)
                        && !("STOP".equals(feedback) && measured.equals(before.winches().get(i).direction()))) return false;
            }
            return true;
        }
    }
    /** 恢复仍开放且允许展示的告警，沿用原编号及严重故障的恢复判定状态。 */
    synchronized void restoreEvents(String deviceId,List<Event> events) {
        Device device=devices.computeIfAbsent(deviceId,k->new Device());
        for(Event event:events)if(event.endedAt()==null&&(event.ruleSnapshot()!=null
                || !("PLC".equals(event.sourceKind())&&event.faultCode()!=null&&!PlcFaultDefinition.of(event.faultCode()).alarmEnabled()))) {
            device.events.put(event.sourceKey(),event);
            if("PLC".equals(event.sourceKind())&&"SERIOUS".equals(event.severity()))device.faultPeriod=true;
        }
        publishAlarmObjects(deviceId, device);
    }
    /** 仅在重试同一序号时返回已换算的快照，供上层复用。 */
    synchronized TelemetrySample pending(String deviceId,long sequence) {
        Device device=devices.get(deviceId);
        return device!=null&&device.pending!=null&&device.pending.sequence()==sequence?device.pending.latest():null;
    }
    /** 为各故障归属槽位提供最近更新的活动严重故障码，供实时状态展示。 */
    synchronized Map<Integer, String> activeFaultCodes(String deviceId) {
        Device device = devices.get(deviceId);
        if (device == null) return Map.of();
        Map<Integer, String> codes = new HashMap<>();
        device.events.values().stream()
                .filter(e -> e.endedAt() == null && "PLC".equals(e.sourceKind())
                        && "SERIOUS".equals(e.severity()) && e.faultCode() != null)
                .sorted(Comparator.comparing(Event::updatedAt))
                .forEach(e -> codes.put(e.winchSlot(), e.faultCode().toString()));
        return codes;
    }
    /** 返回仍活动的全部严重报码，覆盖 D3 只能保留最新报码的情况。 */
    synchronized Set<Integer> activePlcFaultCodes(String deviceId) {
        Device device=devices.get(deviceId);
        if(device==null)return Set.of();
        Set<Integer> codes=new HashSet<>();
        for(Event event:device.events.values())
            if(event.endedAt()==null&&"PLC".equals(event.sourceKind())&&"SERIOUS".equals(event.severity())&&event.faultCode()!=null)
                codes.add(event.faultCode());
        return codes;
    }
    List<Event> activeConfiguredAlarms(String deviceId) {
        return publishedAlarmObjects.getOrDefault(deviceId, List.of());
    }

    private void publishAlarmObjects(String deviceId, Device device) {
        var active = device.events.values().stream()
                .filter(event -> event.ruleSnapshot() != null && event.endedAt() == null).toList();
        if (active.isEmpty()) publishedAlarmObjects.remove(deviceId);
        else publishedAlarmObjects.put(deviceId, active);
    }
    /** 有序处理状态组的边沿，保存到下一次发生时间相符的告警采集。 */
    synchronized void acceptRunState(PlcDeviceSnapshotBo raw) {
        var source = devices.computeIfAbsent(raw.deviceId(), key -> new Device());
        loadTracking(raw.deviceId(),source);
        if (independentAutoDetail && (source.run!=null || source.candidate!=null
                || OperationMode.AUTO==OperationMode.fromFeedback(number(raw,"operationMode",1))))
            detailSpool.saveTravelEvidence(raw,source.run==null?null:source.run.code);
        if (source.statusAt != null && (raw.sampledAt().isBefore(source.statusAt)
                || Objects.equals(source.statusSession,raw.acquisition().sessionId()) && source.statusSequence >= raw.sequence())) {
            persistRound(raw.deviceId(),source);
            return;
        }
        if (!Objects.equals(source.statusSession, raw.acquisition().sessionId())) {
            source.statusSession = raw.acquisition().sessionId();
            source.cycleCompleted = null;
            source.cycleCompletedAt = null;
            source.cycleAbnormalEnd = null;
            source.runEndObservedAt = null;
            source.lastStateActivity = null;
        }
        recordDiagnostics(raw,null,null);
        loadRound(raw.deviceId(),source);
        if(source.run!=null)source.signals.link(raw,source.run.code);
        if (source.run != null && source.run.observations != null) {
            source.run.observations.status(raw);
            if (!raw.online()) {
                source.run.observations.gap();
                source.run.configuration.put("waitUnobservedTravel",true);
            }
        }
        Boolean completed = flag(raw,"cycleCompleted","m204");
        Boolean abnormal = flag(raw,"cycleAbnormalEnd","m61");
        boolean newCompletion = Boolean.TRUE.equals(completed) && Boolean.FALSE.equals(source.cycleCompleted);
        if (newCompletion) source.cycleCompletedAt = raw.sampledAt();
        if (newCompletion || Boolean.TRUE.equals(abnormal) && !Boolean.TRUE.equals(source.cycleAbnormalEnd)
                     && Boolean.FALSE.equals(flag(raw,"automaticCycleActive","m106"))) {
            source.cycleEndObservedAt = raw.sampledAt();
            source.runEndObservedAt = raw.sampledAt();
        }
        var state = number(raw,"systemState",1);
        var mode = OperationMode.fromFeedback(number(raw,"operationMode",1));
        var systemStatus = state == null ? null : Status.fromD201(state.intValue());
        if (!raw.online() || mode == OperationMode.MANUAL || systemStatus == Status.MAINTENANCE
                || systemStatus == Status.FAULT || systemStatus == Status.RESETTING || Boolean.TRUE.equals(abnormal)
                || Boolean.TRUE.equals(flag(raw,"emergency")) || Boolean.TRUE.equals(flag(raw,"fault")))
            source.intervalStandby=null;
        persistRound(raw.deviceId(),source);
        observeAlarmMode(source, mode, raw.operationModeObservedAt()==null?raw.sampledAt():raw.operationModeObservedAt());
        var active=flag(raw,"automaticCycleActive","m106");
        if (!raw.online() || mode == OperationMode.MANUAL || Boolean.TRUE.equals(flag(raw,"emergency"))
                || Boolean.TRUE.equals(flag(raw,"fault"))
                || Boolean.FALSE.equals(active) && Boolean.TRUE.equals(source.lastStateActivity)
                || systemStatus==Status.MAINTENANCE || systemStatus==Status.FAULT || systemStatus==Status.RESETTING)
            markWorkBoundary(source,raw.sampledAt());
        if (active!=null) source.lastStateActivity=active;
        if (completed != null) source.cycleCompleted = completed;
        if (abnormal != null) source.cycleAbnormalEnd = abnormal;
        source.statusSequence = raw.sequence();
        source.statusAt = raw.sampledAt();
    }

    private void loadRound(String source, Device device) {
        if (device.roundLoaded || detailSpool == null) return;
        var stored = detailSpool.loadRoundEvidence(source);
        if (stored != null && stored.ended() != null) {
            device.endedRound = new RoundObservations(stored.ended());
            device.intervalStandby = stored.standby();
        }
        device.savedRound = stored;
        device.roundLoaded = true;
    }

    private void loadTracking(String source,Device device) {
        if (!independentAutoDetail || device.trackingLoaded) return;
        var checkpoint=detailSpool.loadTracking(source);
        if (checkpoint!=null) {
            device.detailSession=checkpoint.session();
            device.sequence=checkpoint.sequence();
            device.trackedAt=checkpoint.trackedAt();
            device.encoders.restore(checkpoint.encoders());
            device.shadowEncoders.restore(checkpoint.shadow());
            if (checkpoint.shadow()!=null && checkpoint.previous()!=null)
                device.previousShadow=device.shadowEncoders.forHistory(checkpoint.previous());
            device.previousForceSample=checkpoint.previousForceSample();
            device.lastStandby=checkpoint.lastStandby();
            device.previousTimingRaw=checkpoint.previousRaw();
            device.previousPosition=device.previousTiming=checkpoint.previous();
            device.previouslyLevel=checkpoint.previouslyLevel();
            device.workBoundaryAt=checkpoint.workBoundaryAt();
            device.lastMode=checkpoint.lastMode();
            device.candidate=checkpoint.candidate();
            var state=checkpoint.active();
            if (state!=null && !automaticDetails(source,device).hasConclusion(state.snapshot().recordCode())) {
                var stored=state.snapshot();
                var active=new Active(stored.startedAt(),new LinkedHashMap<>(stored.configuration()),state.standby(),
                        state.travel()==null?null:state.travel().start(),detailSpool,stored.recordCode());
                if (active.travel!=null) active.travel.restore(state.travel());
                active.lifecycle.restore(state.lifecycle());
                if (state.sharedBounds()!=null) state.sharedBounds().forEach(active.sharedCurve::add);
                active.participants=state.participants();active.lastOnline=state.lastOnline();
                active.hasAscent=state.hasAscent();active.reachedTop=state.reachedTop();
                var observations=state.observations();
                var round=detailSpool.loadRoundEvidence(source);
                if (round!=null && round.active()!=null && active.code.equals(round.active().runCode())
                        && (observations==null || round.active().revision()>observations.revision())) observations=round.active();
                active.observations=observations==null?null:new RoundObservations(observations);
                active.startPoints=stored.startPoints();active.measures.putAll(stored.measures());active.motion.putAll(stored.motionMillis());
                active.extrema.putAll(stored.extrema());active.eventCodes.addAll(stored.eventCodes());
                active.details.addAll(detailSpool.loadOwnedFrames(active.code));
                device.run=active;
                MaintenanceLog.started(source,active.code,active.started,true);
                log.info("恢复自动运行跟踪，来源 {}，轮次 {}，已持久采集序号 {}",source,active.code,checkpoint.sequence());
            }
        }
        device.trackingLoaded=true;
    }

    private void checkpointTracking(String source,Device device,long sequence) {
        if (!independentAutoDetail) return;
        var run=device.run;
        ActiveState active=null;
        if (run!=null) {
            var asOf=run.lastOnline==null?run.started:run.lastOnline.sampledAt();
            var snapshot=new Run(run.code,source,run.started,null,asOf,"RUNNING",null,null,run.abnormal,false,sequence,
                    run.measures,run.motion,run.eventCodes,run.configuration,run.extrema,List.of(),null,run.startPoints);
            active=new ActiveState(snapshot,run.participants,run.lastOnline,run.standby,
                    run.travel==null?null:run.travel.checkpoint(),run.lifecycle.checkpoint(),run.hasAscent,run.reachedTop,
                    run.observations==null?null:run.observations.snapshot(),run.sharedCurve.checkpoint());
        }
        device.pendingTracking=new TrackingState(device.detailSession,sequence,device.previousTimingRaw,device.previousTiming,
                device.previouslyLevel,device.workBoundaryAt,device.lastMode,device.candidate,active,device.trackedAt,device.encoders.checkpoint(),device.previousForceSample,device.lastStandby,
                device.previousShadow==null?null:device.shadowEncoders.checkpoint());
        flushTracking(source,device);
    }

    private void flushTracking(String source,Device device) {
        if (device.pendingTracking==null) return;
        detailSpool.saveTracking(source,device.pendingTracking);
        device.sequence=device.pendingTracking.sequence();
        device.pendingTracking=null;
    }

    private void rememberCandidate(Device device,PlcDeviceSnapshotBo raw,TelemetrySample sample,boolean continuous) {
        if (!independentAutoDetail || sample.operationMode()!=OperationMode.AUTO || !raw.online()
                || raw.acquisition().sessionId()==null || !validPosition(sample)) return;
        var directions=sample.winches().stream().filter(RunHistoryTracker::participant).map(TelemetrySample.WinchSample::direction)
                .filter(d->"UP".equals(d)||"DOWN".equals(d)).distinct().toList();
        if (directions.isEmpty()) return;
        var old=device.candidate;
        var acquisition=raw.acquisition();
        String direction=directions.size()==1?directions.get(0):"MIXED";
        boolean continuation=old!=null && continuous && direction.equals(old.direction())
                && Objects.equals(old.session(),acquisition.sessionId())
                && Objects.equals(old.mappingVersion(),acquisition.mappingVersion());
        String id=continuation?old.id():UUID.nameUUIDFromBytes((raw.deviceId()+"/"+acquisition.sessionId()+"/"+raw.sequence()+"/"+raw.sampledAt())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        var candidate=new Candidate(id,raw.deviceId(),acquisition.sessionId(),acquisition.mappingVersion(),
                continuation?old.firstSequence():raw.sequence(),continuation?old.firstObservedAt():raw.sampledAt(),
                raw.sequence(),raw.sampledAt(),direction,!continuous || old!=null && continuation && old.hasGap(),null);
        detailSpool.saveCandidate(candidate);
        device.candidate=candidate;
    }

    private void persistRound(String source, Device device) {
        if (detailSpool == null || device.run == null && device.endedRound == null && device.savedRound == null) return;
        var active = device.run == null || device.run.observations == null ? null : device.run.observations.snapshot();
        var ended = device.endedRound == null ? null : device.endedRound.snapshot();
        var checkpoint = new RoundObservations.Checkpoint(source,active,ended,device.intervalStandby);
        if (!checkpoint.equals(device.savedRound)) {
            detailSpool.saveRoundEvidence(checkpoint);
            device.savedRound = checkpoint;
        }
    }

    /** 告警消费独立编号，不生成力值，也不推进轮次和速度换算。 */
    synchronized void acceptAlarm(PlcDeviceSnapshotBo raw, TelemetrySample context, Consumer<Write> sink) {
        acceptAlarm(raw, context, null, null, true, sink);
    }

    synchronized void acceptAlarm(PlcDeviceSnapshotBo raw, TelemetrySample context,
            PlcAccessProperties.Device mapping, AlarmRules.Effective rules, boolean allowLegacy, Consumer<Write> sink) {
        Device device = devices.computeIfAbsent(raw.deviceId(), id -> new Device());
        if (raw.sequence() <= device.alarmSequence) return;
        if (!raw.online() || Boolean.TRUE.equals(flag(raw,"fault")) || Boolean.TRUE.equals(flag(raw,"emergency")))
            markWorkBoundary(device,raw.sampledAt());
        if (device.alarmPending == null) {
            if (!updateEvents(device, raw, context, mapping, rules, allowLegacy)) {
                device.alarmSequence = raw.sequence();
                return;
            }
            device.alarmPending = new Write(raw.acquisition().sessionId() + "-alarm", raw.deviceId(),
                    raw.sequence(), raw.sampledAt(), null, null, null, List.copyOf(device.events.values()));
        }
        sink.accept(device.alarmPending);
        device.alarmSequence = device.alarmPending.sequence();
        device.alarmPending = null;
        device.events.values().removeIf(e -> e.endedAt() != null);
        publishAlarmObjects(raw.deviceId(), device);
    }

    /** 处理一批现场事实，按需要更新轮次和告警，并交付包含本批变化的历史任务。 */
    synchronized Run accept(PlcDeviceSnapshotBo raw, TelemetrySample sample, PlcAccessProperties.Device config,
                             Map<String,Object> parameters, Consumer<Write> sink) {
        return accept(raw, sample, config, parameters, false, sink);
    }

    synchronized Run accept(PlcDeviceSnapshotBo raw, TelemetrySample sample, PlcAccessProperties.Device config,
                             Map<String,Object> parameters, boolean recordBehavior, Consumer<Write> sink) {
        return accept(raw, sample, config, parameters, recordBehavior, null, true, sink);
    }

    synchronized Run accept(PlcDeviceSnapshotBo raw, TelemetrySample sample, PlcAccessProperties.Device config,
                             Map<String,Object> parameters, boolean recordBehavior, AlarmRules.Effective rules,
                             boolean allowLegacy, Consumer<Write> sink) {
        return accept(raw,sample,config,parameters,recordBehavior,rules,allowLegacy,Long.MAX_VALUE,sink);
    }

    synchronized Run accept(PlcDeviceSnapshotBo raw, TelemetrySample sample, PlcAccessProperties.Device config,
                             Map<String,Object> parameters, boolean recordBehavior, AlarmRules.Effective rules,
                             boolean allowLegacy, long cutoverMs, Consumer<Write> sink) {
        return accept(raw,sample,config,parameters,recordBehavior,rules,allowLegacy,cutoverMs,null,sink);
    }

    synchronized Run accept(PlcDeviceSnapshotBo raw, TelemetrySample sample, PlcAccessProperties.Device config,
                             Map<String,Object> parameters, boolean recordBehavior, AlarmRules.Effective rules,
                             boolean allowLegacy, long cutoverMs, AppliedForceSpeed appliedSpeed, Consumer<Write> sink) {
        try {
            return consume(raw,sample,config,parameters,recordBehavior,rules,allowLegacy,cutoverMs,appliedSpeed,sink);
        } catch(RuntimeException failure) {
            var device=devices.get(raw.deviceId());
            if (independentAutoDetail && device!=null && device.pendingTracking==null && device.pending==null
                    && device.detailConclusion==null && device.trackingInput!=null) {
                // The durable input is still pending. Retry using the last committed tracking state.
                device.trackingLoaded=false;
                device.run=null;
                device.sequence=Long.MIN_VALUE;
                device.detailSession=null;
                device.previousTimingRaw=null;
                device.previousTiming=device.previousPosition=null;
                device.lastMode=null;
                device.candidate=null;
                device.trackedAt=null;
            }
            throw failure;
        }
    }

    private Run consume(PlcDeviceSnapshotBo raw,TelemetrySample sample,PlcAccessProperties.Device config,
                        Map<String,Object> parameters,boolean recordBehavior,AlarmRules.Effective rules,
                        boolean allowLegacy,long cutoverMs,AppliedForceSpeed appliedSpeed,Consumer<Write> sink) {
        Device device = devices.computeIfAbsent(raw.deviceId(), id -> new Device());
        loadTracking(raw.deviceId(),device);
        if (device.detailConclusion!=null) finishIndependentConclusion(device,sink);
        flushTracking(raw.deviceId(),device);
        // 有待暂存任务时必须先重试该批。成功后才提交序号并清理已结束的活动告警。
        if (device.pending != null) {
            if (device.pending.sequence() != raw.sequence()) throw new IllegalStateException("必须先确认前一采集批次");
            var pending = device.pending;
            if (independentAutoDetail && pending.run()!=null) checkpointTracking(raw.deviceId(),device,raw.sequence());
            if (!device.pendingInInbox) sink.accept(pending);
            device.sequence=raw.sequence(); device.pending=null;device.pendingInInbox=false;
            device.events.values().removeIf(e->e.endedAt()!=null);
            if (!pending.events().isEmpty()) publishAlarmObjects(raw.deviceId(), device);
            return pending.run();
        }
        loadRound(raw.deviceId(),device);
        String session=raw.acquisition().sessionId();
        if (independentAutoDetail && (device.run!=null || sample.operationMode()==OperationMode.AUTO || device.candidate!=null)
                && (device.trackingInput==null || !device.trackingInput.raw().equals(raw))) {
            var input=new TrackingInput(raw,sample,config,parameters,cutoverMs,appliedSpeed);
            detailSpool.saveTrackingInput(input);
            device.trackingInput=input;
        }
        if (independentAutoDetail && (sample.operationMode()==OperationMode.AUTO || device.run!=null || device.candidate!=null))
            detailSpool.saveTravelEvidence(raw,device.run==null?null:device.run.code);
        boolean sessionChanged=independentAutoDetail && !Objects.equals(device.detailSession,session);
        if (sessionChanged) {
            if (device.trackedAt!=null && !raw.sampledAt().isAfter(device.trackedAt)) {
                retainLate(raw,sample);
                return null;
            }
            device.detailSession=session;
            device.sequence=Long.MIN_VALUE;
        }
        if (raw.sequence() <= device.sequence) {
            if (independentAutoDetail && raw.sequence()!=device.sequence) retainLate(raw,sample);
            return null;
        }
        device.trackedAt=raw.sampledAt();
        if(device.run!=null)device.signals.link(raw,device.run.code);
        if (independentAutoDetail && device.run!=null && raw.online() && raw.acquisition().mappingVersion()!=null
                && !agreesWithMapping(device.run,raw.acquisition().mappingVersion()))
            suspendUnconfirmedRun(raw.deviceId(),device,raw.sampledAt(),"MOTION_DATA_GAP",parameters,sink);
        if (independentAutoDetail && device.run!=null && observationExpired(device.run,raw.sampledAt()))
            suspendUnconfirmedRun(raw.deviceId(),device,raw.sampledAt(),
                    raw.online()?pendingGapReason(device.run):"PLC_DISCONNECTED",parameters,sink);
        boolean samplingGap=independentAutoDetail && device.previousTimingRaw!=null
                && Duration.between(device.previousTimingRaw.sampledAt(),raw.sampledAt()).compareTo(RECONNECT_WINDOW)>0;
        if(samplingGap&&device.run!=null&&raw.online()&&!"PLC_DISCONNECTED".equals(device.run.configuration.get("pendingObservationGapReason"))){
            MaintenanceLog.issue(raw.deviceId(),device.run.code,device.previousTimingRaw.sampledAt(),"sample","采集间隔过长",true,null);
            MaintenanceLog.issue(raw.deviceId(),device.run.code,raw.sampledAt(),"sample","采集间隔过长",false,null);
        }
        if (sessionChanged || samplingGap || independentAutoDetail && !raw.online()) {
            if (!raw.online() && device.run!=null) device.run.configuration.put("pendingObservationGapReason","PLC_DISCONNECTED");
            if (device.run!=null && !device.run.lifecycle.awaitingObservation()) {
                breakTravel(device.run);
                device.run.lifecycle.awaitObservation(device.run.lastOnline==null?device.run.started:device.run.lastOnline.sampledAt(),
                        waitDuration(device.run.configuration,"offlineRunRetentionMinutes"));
            }
            device.previousPosition=null;
            device.previousTimingRaw=null;
            device.previousTiming=null;
            device.lastStandby=null;
        }
        if (!raw.online()) {
            if (device.run != null && device.run.observations != null) {
                device.run.configuration.put("waitUnobservedTravel",true);
                device.run.observations.status(raw);
                device.run.observations.gap();
                persistRound(raw.deviceId(),device);
            }
            device.cycleCompleted = null;
            device.cycleCompletedAt = null;
        }
        logRopeReadings(device,raw,sample,config);
        boolean useReference=independentAutoDetail && (device.run==null
                ? referenceRounds && raw.sampledAt().toEpochMilli()>=cutoverMs : device.run.referenceTiming());
        device.encoders.observe(raw,sample,useReference);
        var historySample=device.encoders.forHistory(sample);
        var heights=LastMeasuredHeight.fromRaw(raw,historySample,config);
        if(raw.acquisition().mappingVersion()!=null && (!raw.online() || raw.acquisition().readGroups().contains(
                com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED)))
            rememberDisplay(device,historySample,heights,sink);
        boolean maintenance = sample.status()!=null && sample.status().systemStatus()==Status.MAINTENANCE;
        boolean maintenanceChanged = maintenance != device.maintenance;
        device.maintenance=maintenance;
        var mode = sample.operationMode();
        if (raw.online()) observeAlarmMode(device, sample.lastObservedOperationMode(), sample.operationModeSampledAt());
        boolean automatic = mode == OperationMode.AUTO;
        boolean previouslyAutomatic = device.lastMode == OperationMode.AUTO;
        boolean modeChanged = mode != null && mode != device.lastMode;
        device.lastMode = mode;
        boolean observedModeChanged = sample.lastObservedOperationMode() != null
                && sample.lastObservedOperationMode() != device.lastObservedMode;
        if (observedModeChanged) device.lastObservedMode = sample.lastObservedOperationMode();
        if (device.manualDetailBatch==null)
            device.manualDetailBatch=collectManualDetails(device,raw,historySample,config,appliedSpeed);
        var manualFrames=device.manualDetailBatch;
        var observedParticipants = participants(sample);
        var mappedParticipants = config == null ? Set.<String>of() : config.getPoints().stream().filter(p -> p.isEnabled()
                && "encoderCount".equals(p.getField()) && p.getWinchId()!=null && !p.getWinchId().isBlank())
                .map(PlcAccessProperties.Point::getWinchId).collect(java.util.stream.Collectors.toSet());
        boolean sameParticipants = device.run!=null ? device.run.participants.equals(observedParticipants)
                : mappedParticipants.isEmpty() || mappedParticipants.equals(observedParticipants);
        boolean usablePosition = raw.online() && automatic && !maintenance && sameParticipants && validPosition(sample);
        var before=device.previousPosition;
        Motion motion=raw.online()&&sameParticipants&&validPosition(sample)&&before!=null&&validPosition(before)
                ?motionBetween(before,sample):null;
        boolean settledAtStart=raw.sampledAt().toEpochMilli()>=cutoverMs;
        boolean continuous=motion!=null&&motion.complete()&&withinWindow(before,sample)
                && (!settledAtStart || motion.agreesWith(before,sample));
        BigDecimal bottom=lowerLimit(config);
        BigDecimal top=config==null?null:config.getHeightMax();
        var priorTiming=device.previousTiming;
        boolean timingContinuous=AutomaticTravelTiming.sameAcquisition(device.previousTimingRaw,raw,RECONNECT_WINDOW)
                && priorTiming!=null && participants(priorTiming).equals(participants(sample))
                && (device.workBoundaryAt==null || !device.workBoundaryAt.isAfter(priorTiming.sampledAt())
                        || device.workBoundaryAt.isAfter(sample.sampledAt()));
        boolean legacyMoving=continuous && timingContinuous && (motion.up() ^ motion.down());
        // 对照判定使用独立的恢复状态，不能提前改变旧轮的计时或显示。
        var referenceSample=historySample;
        var priorReference=device.previousForceSample;
        if (!useReference && diagnosticCsv!=null) {
            device.shadowEncoders.observe(raw,sample,true);
            referenceSample=device.shadowEncoders.forHistory(sample);
            priorReference=device.previousShadow;
        }
        var comparison=timingContinuous && priorReference!=null
                ? RoundFrameAnalysis.compare(device.previousTimingRaw,priorReference,raw,referenceSample)
                : RoundFrameAnalysis.Interval.gap("通信、采集版本或工作状态切段");
        if (raw.acquisition().policyVersion()==null)
            comparison=RoundFrameAnalysis.Interval.gap("缺少采集策略版本");
        var speeds=RoundFrameAnalysis.speeds(device.previousTimingRaw,raw,referenceSample,comparison);
        // 只在缺轴时切到共同实测轴。不能把页面保留值或跨轴高度差作为行程证据。
        boolean peerHeights=independentAutoDetail && (device.run==null ? settledAtStart : device.run.peerHeights());
        boolean partial=peerHeights && automatic && (!validPosition(historySample)
                || device.previousForceSample!=null && !validPosition(device.previousForceSample));
        if (automatic && (useReference || partial)) {
            var interval=comparison;
            if (!useReference && diagnosticCsv!=null && timingContinuous && device.previousForceSample!=null
                    && raw.acquisition().policyVersion()!=null)
                interval=RoundFrameAnalysis.compare(device.previousTimingRaw,device.previousForceSample,raw,historySample);
            if (useReference) historySample=SamplingEvidence.currentRoundForces(raw,speeds.local());
            if (partial || device.run!=null) {
                before=priorTiming=device.previousForceSample;
                motion=interval.motion();
                continuous=motion!=null && sameParticipants;
                usablePosition=continuous && !maintenance;
            }
        }
        var timingSample=partial || useReference && device.run!=null ? historySample : sample;
        var startEnd=settledAtStart && timingContinuous && priorTiming!=null
                ? endpoint(priorTiming,bottom,top,peerHeights) : null;
        boolean opensNew=settledAtStart&&bottom!=null&&continuous
                && AutomaticTravelTiming.departs(startEnd,motion,priorTiming,timingSample,device.previouslyLevel);
        if (opensNew && independentAutoDetail)
            opensNew=sample.winches().stream().filter(RunHistoryTracker::participant)
                    .allMatch(w->startEnd.leavingDirection().equals(w.direction()));
        if (useReference && opensNew)
            opensNew=raw.acquisition().policyVersion()!=null && comparison.motion()!=null && comparison.motion().up();
        boolean opensLegacy=!settledAtStart&&continuous&&motion.up()&&!motion.down()&&atOrBelow(before,bottom);
        boolean startRound = device.run==null&&automatic&&previouslyAutomatic&&top!=null&&config!=null&&(opensLegacy||opensNew);
        if (device.run==null && !startRound) rememberCandidate(device,raw,sample,continuous && timingContinuous);
        boolean stopped = timingContinuous && continuous && motion.stoppedAt(timingSample);
        boolean moving = timingContinuous && continuous && (motion.up() ^ motion.down());
        if (device.intervalStandby != null) {
            if (!raw.online() || mode == OperationMode.MANUAL || maintenance
                    || sample.status()!=null && (sample.status().emergencyActive() || sample.status().systemStatus()==Status.FAULT
                    || sample.status().systemStatus()==Status.RESETTING) || moving && !startRound)
                device.intervalStandby=null;
            else if (!timingContinuous || !automatic || !stopped && !startRound)
                device.intervalStandby=device.intervalStandby.withGap();
            persistRound(raw.deviceId(),device);
        }
        // 端点采样独立于新旧计时算法。开轮前仅缓存连续、同版本的底部稳态。
        boolean collectEndpoints=independentAutoDetail && settledAtStart && device.run==null;
        var stopMotion=useReference ? comparison.motion() : motion;
        boolean bottomSteady=collectEndpoints && !startRound && stopped && usablePosition && previouslyAutomatic
                && config!=null && session!=null && raw.acquisition().mappingVersion()!=null
                && Objects.equals(config.getConfigurationVersion(),raw.acquisition().mappingVersion())
                && stopMotion!=null && device.previousForceSample!=null && stopMotion.stoppedAt(device.previousForceSample)
                && endpoint(historySample,bottom,top,peerHeights)==AutomaticTravelTiming.End.BOTTOM
                && endpoint(device.previousForceSample,bottom,top,peerHeights)==AutomaticTravelTiming.End.BOTTOM;
        if(!usablePosition||!continuous||!timingContinuous)device.lastStandby=null;
        if (collectEndpoints || device.run!=null && device.run.ascentEndpoints()) {
            if (bottomSteady) device.lastStandby=new StationaryObservation(session+":"+raw.sequence(),
                    SamplingEvidence.currentRoundForces(raw,historySample),raw);
            else if (!startRound) device.lastStandby=null;
        } else if(continuous&&motion.stopped()&&atOrBelow(before,bottom)&&atOrBelow(sample,bottom)) {
            device.lastStandby=new StationaryObservation(captureId+":"+raw.sequence(),sample,raw);
        }
        // 从实际出发端确认运动后开轮，锁定该轮的计时口径。
        if (startRound) {
            var facts = new LinkedHashMap<>(parameters);
            // 优先使用开轮同批的 PLC 参数。读回值与缓存值不同则移除原版本关联。
            com.company.project.domain.bo.plc.PlcSettingsCodec.decode(config,raw).ifPresent(observed->{
                Object applied=facts.put("settingsApplied",observed);
                if(!observed.equals(applied))facts.remove("settingsAppliedVersion");
                facts.put("settingsSource","PLC_READBACK_AT_START");
            });
            // 固化会话、算法版本和换算依据，使历史结果能追溯到当时的参数。
            facts.put("captureId",captureId);
            if (config.getConfigurationVersion()!=null)
                facts.put("plcMappingVersion",config.getConfigurationVersion());
            if (raw.acquisition().policyVersion() != null)
                facts.put("plcPolicyVersion", raw.acquisition().policyVersion());
            facts.put("operationMode", OperationMode.AUTO.code());
            if (independentAutoDetail) facts.put("completeForceEvidence",true);
            facts.put("representativeRopeKeys", config.getPoints().stream().filter(p->p.isEnabled()
                            && "ropeTension".equals(p.getField()) && p.getSensorId()!=null && !p.getSensorId().isBlank())
                    .map(PlcAccessProperties.Point::getSensorId).distinct().sorted().toList());
            if (sample.forceRuleVersion() != null) facts.put("forceRuleVersion", sample.forceRuleVersion());
            facts.put("cycleRuleVersion",opensNew?(useReference?RoundFrameAnalysis.RULE:AutomaticTravelTiming.RULE_VERSION):"MEASURED_TRAVEL_V3");
            if (opensNew) {
                if (peerHeights) facts.put("peerHeightTravel",true);
                if (independentAutoDetail && startEnd==AutomaticTravelTiming.End.BOTTOM)
                    facts.put("endpointRuleVersion",RunHistoryBo.ASCENT_ENDPOINTS);
                facts.put("startingEnd", startEnd.name());
                facts.put("firstDirection", startEnd.leavingDirection());
            }
            facts.put("selectionRuleVersion",com.company.project.domain.bo.telemetry.RunHistoryBo.SELECTION_RULE);
            if (independentAutoDetail) facts.put("forceHeightPolicy","OWN_OR_FIRST_VALID");
            facts.put("historySamplePolicy",com.company.project.domain.bo.telemetry.RunHistoryBo.REPRESENTATIVE_STORAGE);
            facts.put("detailRuleVersion",independentAutoDetail?com.company.project.domain.bo.telemetry.RunHistoryBo.INDEPENDENT_DETAIL_RULE
                    :com.company.project.domain.bo.telemetry.RunHistoryBo.DETAIL_RULE);
            // 已开轮继续使用冻结参数。新自动轮按相邻代表点的最大变化选点。
            boolean shared=independentAutoDetail && ((List<?>)facts.get("representativeRopeKeys")).size()==8;
            if (shared) facts.put("sharedHeightRule",SharedHeightSelection.RULE);
            facts.put("historyJumpAbsoluteKg",shared?BigDecimal.ZERO:config.getHistoryJumpAbsoluteKg());
            facts.put("historyJumpRelative",shared?BigDecimal.ZERO:config.getHistoryJumpRelative());
            facts.put("encoderBottomCounts", new TreeMap<>(config.getEncoderBottomCounts()));
            facts.put("verifiedLowestEncoderCounts", new TreeMap<>(config.getVerifiedLowestEncoderCounts()));
            facts.put("verifiedLowestHeight", config.getVerifiedLowestHeight());
            facts.put("encoderReferenceHeight",config.getEncoderReferenceHeight());
            facts.put("motorForceDivisor",config.getMotorForceDivisor());
            facts.put("encoderTopCounts", new TreeMap<>(config.getEncoderTopCounts()));
            facts.put("heightMin",config.getHeightMin());
            facts.put("heightMax",config.getHeightMax());
            String code=independentAutoDetail?"RUN-"+UUID.nameUUIDFromBytes((raw.deviceId()+"/"+session+"/"+raw.sequence()
                    +"/"+raw.sampledAt()).getBytes(java.nio.charset.StandardCharsets.UTF_8)):null;
            device.run=new Active(raw.sampledAt(),facts,device.lastStandby,opensNew?startEnd:null,detailSpool,code);
            MaintenanceLog.started(raw.deviceId(),device.run.code,device.run.started,false);
            MaintenanceLog.BUSINESS.info("{} 识别到运行开始，观测于 {}{}，等待归档",
                    raw.deviceId(),MaintenanceLog.time(raw.sampledAt()),MaintenanceLog.reference(device.run.code));
            device.run.lastOnline=sample;
            var candidate=device.candidate;
            if (candidate!=null && "UP".equals(candidate.direction()) && timingContinuous && !candidate.hasGap() && device.previousTimingRaw!=null
                    && Objects.equals(candidate.session(),session) && candidate.lastSequence()==device.previousTimingRaw.sequence()) {
                detailSpool.saveCandidate(new Candidate(candidate.id(),candidate.source(),candidate.session(),candidate.mappingVersion(),
                        candidate.firstSequence(),candidate.firstObservedAt(),raw.sequence(),raw.sampledAt(),candidate.direction(),false,device.run.code));
                facts.put("candidateId",candidate.id());
            }
            device.candidate=null;
            if (opensNew) device.run.travel.anchor(priorTiming,bottom,top);
            if (raw.acquisition().mappingVersion()!=null && raw.acquisition().sessionId()!=null) {
                var saved = device.savedRound==null ? null : device.savedRound.active();
                var opening = saved!=null && device.run.code.equals(saved.runCode()) ? saved.waitEvidence().opening()
                        : RoundWaitOpening.resolve(device.run.started,facts.get("settingsApplied"),device.intervalStandby);
                device.run.observations = new RoundObservations(device.run.code,device.run.started,opening);
            }
            device.intervalStandby=null;
            device.unresolvedUntil=null;
            device.run.participants=participants(sample);
            log.info("自动运行已开轮，来源 {}，轮次 {}，采集时间 {}，出发端 {}，点表版本 {}，采集序号 {}",
                    raw.deviceId(),device.run.code,raw.sampledAt(),opensNew ? startEnd : AutomaticTravelTiming.End.BOTTOM,
                    raw.acquisition().mappingVersion(),raw.sequence());
            var observedStart = fixedBottomFrame(device.run, config);
            if (observedStart!=null) remember(device.run,List.of(observedStart));
        }
        if(motion!=null&&!motion.stopped())device.lastStandby=null;
        // 告警跟踪独立于轮次，待机和断连批次也会检查事件的发生或解除。
        // 现场信号仍用于告警和诊断关联，轮次结果由实际行程给出。
        boolean eventsChanged = raw.acquisition().group() == com.company.project.domain.bo.plc.PlcAcquisition.Group.LEGACY
                && updateEvents(device, raw, sample, config, rules, allowLegacy);
        Active run=device.run;
        if(run!=null)MaintenanceLog.reading(()->device.signals.force(raw,run.code,sample,device.ropeLog,config));
        if (run!=null && run.independent() && run.lifecycle.awaitingObservation()
                && usablePosition && continuous && timingContinuous
                && canResumeObservation(run,priorTiming,timingSample,motion)) {
            run.lifecycle.resumeObservation();
            run.configuration.remove("pendingObservationGapReason");
        }
        // 在推进跟踪检查点前交给现有持久队列。重试仍用同一个事件键。
        if (device.pendingEncoderEvents==null) {
            var transitions=device.encoders.transitions(run==null?null:run.code,sample);
            if(!transitions.isEmpty()) device.pendingEncoderEvents=new Write(UUID.nameUUIDFromBytes(transitions.get(0).eventCode().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(),raw.deviceId(),
                    raw.sequence(),raw.sampledAt(),null,null,null,transitions);
        }
        if(device.pendingEncoderEvents!=null) {
            sink.accept(device.pendingEncoderEvents);
            device.pendingEncoderEvents=null;
        }
        boolean waitingForObservation=run!=null && run.independent() && run.lifecycle.awaitingObservation();
        var observedEnd=run==null || run.travel==null || !continuous ? null
                : run.travel.observedEnd(timingSample,travelEndpoint(run,timingSample));
        boolean atTop=observedEnd==AutomaticTravelTiming.End.TOP && stopped && run.hasAscent;
        if (independentAutoDetail) {
            var details=automaticDetails(raw.deviceId(),device);
            String owner=run!=null && !waitingForObservation && agreesWithMapping(run,raw.acquisition().mappingVersion())
                    ?run.code:null;
            var selection=(run==null ? collectEndpoints : run.ascentEndpoints())
                    ? new RoundStops.Input(startRound,bottomSteady,atTop && automatic && !maintenance,
                    run!=null && (moving && motion.down() || run.travel!=null && run.travel.returning()),
                    run==null?null:run.code) : null;
            var selected=details.observe(raw,historySample,maintenance?null:config,owner,appliedSpeed,sink,selection);
            if (run!=null) {
                var owned=selected.stream().filter(frame->run.code.equals(frame.recordCode())).toList();
                detailSpool.saveOwnedFrames(run.code,owned);
                addOwnedDetails(run,owned);
            }
        }
        List<SavedFrame> frames=List.of();
        Run result=null;
        boolean runChanged=false;
        if (diagnosticCsv!=null) {
            var slot=ForceDetailRetention.referenceSlot(raw,historySample);
            var evidence=new com.company.project.domain.bo.telemetry.RoundFrameEvidence(
                    useReference?RoundFrameAnalysis.RULE:"SHADOW",comparison.kind(),comparison.slot(),
                    priorTiming==null || startRound?0:Math.max(0,raw.sampledAt().toEpochMilli()-priorTiming.sampledAt().toEpochMilli()),
                    legacyMoving && !startRound,appliedSpeed==null?sample.groupSpeedMetersPerMinute():appliedSpeed.value(),speeds.axes());
            Parked parked=bottomSteady ? Parked.PREPARING : null;
            if (run!=null && automatic && !maintenance && stopped && slot!=null && !waitingForObservation) {
                if (atTop && !run.travel.returning()) parked=Parked.TOP;
                if (observedEnd==AutomaticTravelTiming.End.BOTTOM && run.travel.returning()) parked=Parked.RETURNED;
            }
            diagnosticCsv.recordFrame(run==null?null:run.code,run==null?null:run.started,raw,sample,true,
                    slot,slot==null?null:historySample.winches().get(slot-1).heightMeters(),evidence,parked);
        }
        if (run != null) {
            if (run.referenceTiming() && !startRound) {
                String reason=waitingForObservation?"等待重新确认":comparison.reason();
                var priorReason=run.configuration.remove("lastTimingGap");
                if (reason!=null) run.configuration.put("lastTimingGap",reason);
                if (!Objects.equals(reason,priorReason)) MaintenanceLog.BUSINESS.info("{} {}，观测于 {}{}",
                        raw.deviceId(),reason==null?"恢复连续计时":"计时缺口，"+reason,
                        MaintenanceLog.time(raw.sampledAt()),MaintenanceLog.reference(run.code));
            }
            if (run.observations != null && !waitingForObservation) {
                if (raw.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.RUN_STATE))
                    run.observations.status(raw);
                run.observations.measurement(raw,timingSample,stopped,moving,run.travel!=null
                        && run.travel.atTurnaround(observedEnd));
                persistRound(raw.deviceId(),device);
            }
            collectAutomaticDetails(device,run,raw,historySample,config,appliedSpeed,maintenance);
            boolean travelContinuous=continuous&&(run.travel==null||timingContinuous);
            var direction = !travelContinuous ? AutomaticRunLifecycle.Direction.UNKNOWN : motion.up() && !motion.down()
                    ? AutomaticRunLifecycle.Direction.UP : motion.down() && !motion.up()
                    ? AutomaticRunLifecycle.Direction.DOWN : motion.stopped()
                    ? AutomaticRunLifecycle.Direction.STOP : AutomaticRunLifecycle.Direction.UNKNOWN;
            var expected=run.travel==null?AutomaticRunLifecycle.Direction.UP:run.travel.expectedDirection();
            var decision = waitingForObservation ? AutomaticRunLifecycle.Decision.WAIT
                    : run.lifecycle.observe(raw.sampledAt(), raw.online(), mode, direction, hasTravel(run),
                    run.travel==null?run.reachedTop:run.travel.pivotReached(),expected,waitDuration(parameters,"offlineRunRetentionMinutes"),
                    waitDuration(parameters,"recoveredDirectionWaitMinutes"));
            observeAxisRecovery(run,raw,sample,config,automatic && !maintenance && sameParticipants,decision);
            String reason = null;
            String outcome = null;
            if (!run.independent() && decision == AutomaticRunLifecycle.Decision.FINISH_ABNORMAL) {
                reason = "MANUAL_SWITCH_OR_RESET";
                outcome = "ABNORMAL_COMPLETED";
            } else if (!run.independent() && decision == AutomaticRunLifecycle.Decision.END_DIRECTION_TIMEOUT && hasTravel(run)) {
                reason = "RECOVERED_DIRECTION_TIMEOUT";
                outcome = "ABNORMAL_ENDED";
            } else if (decision == AutomaticRunLifecycle.Decision.KEEP && usablePosition && travelContinuous) {
                run.lastOnline = timingSample;
                run.hasAscent |= motion.up();
                if (run.travel==null) reason = travelResult(run,sample,motion);
                else {
                    recordMotion(run,priorTiming,timingSample,motion);
                    reason = observeTravel(device,run,raw,timingSample,priorTiming,motion,config);
                    run.abnormal |= run.travel.abnormal();
                }
                if (reason != null)
                    outcome = "EARLY_RETURN".equals(reason) ? "ABNORMAL_ENDED"
                            : run.abnormal ? "ABNORMAL_COMPLETED" : "NORMAL_COMPLETED";
                var observed=partial && !useReference ? SamplingEvidence.currentRoundForces(raw,historySample) : historySample;
                if (motion.up() && !motion.down() && !run.configuration.containsKey("ascentArchivedAt"))
                    run.sharedCurve.accept(run.configuration,raw,observed);
                if (usesHeightReference(run.configuration)) measure(run,raw,withMotion(observed,motion),false);
                else measure(run,withoutInvalidEncoders(raw,sample,config),withMotion(sample,motion),false);
                if (outcome == null && run.independent() && run.reachedTop && run.hasAscent
                        && !run.configuration.containsKey("ascentArchivedAt")
                        && (run.travel == null || !run.travel.startsAtTop() || run.travel.pivotReached())) {
                    var topSample = motion.stoppedAt(timingSample) ? timingSample : motion.down() ? before : null;
                    if (topSample != null && travelEndpoint(run,topSample)==AutomaticTravelTiming.End.TOP) {
                        var at = topSample.sampledAt();
                        run.configuration.put("ascentArchivedAt",at.toString());
                        var ascent = ascentRecord(run,raw.deviceId(),at,at,raw.sequence(),RunHistoryBo.ASCENT_ARCHIVED);
                        // 暂存成功后才推进跟踪检查点。下行仍沿用当前轮号和留样缓冲。
                        try {
                            sink.accept(new Write(run.code+"-ascent",raw.deviceId(),raw.sequence(),at,null,ascent,null,
                                    List.of(),null,null,false,finalizedFrames(run)));
                        } catch (RuntimeException failure) {
                            run.configuration.remove("ascentArchivedAt");
                            throw failure;
                        }
                    }
                }
            } else {
                run.lowSince = null;
                if (run.travel!=null) run.travel.lostContinuity();
                closeObservedSegments(run);
                // 缺少连续位移证据时只保留有效拉力，不计时或新建运动段。
                if (!run.referenceTiming() && run.independent() && usesHeightReference(run.configuration)
                        && decision==AutomaticRunLifecycle.Decision.KEEP && sameParticipants && timingContinuous
                        && (!validPosition(priorTiming) || !validPosition(sample))
                        && AutomaticTravelTiming.motionEligible(priorTiming) && AutomaticTravelTiming.motionEligible(sample)
                        && ForceDetailRetention.observedReferenceAscent(device.previousTimingRaw,device.previousForceSample,raw,historySample))
                    measure(run,raw,SamplingEvidence.currentRoundForces(raw,historySample),true);
                if (!raw.online() || !travelContinuous) run.configuration.put("hasDataGap",true);
            }
            remember(run, run.compression.drain());
            if (outcome != null) {
                if (diagnosticCsv!=null) diagnosticCsv.finishStop(raw.deviceId());
                closeObservedSegments(run);
                remember(run, run.compression.drain());
                if (run.observations != null) {
                    boolean normalTravel = "NORMAL_COMPLETED".equals(outcome) && run.travel!=null;
                    run.observations.end(raw.sampledAt(),RoundWaitOpening.intervalSeconds(run.configuration.get("settingsApplied")));
                    var evidence = run.observations.snapshot();
                    run.configuration.put(RunHistoryBo.ROUND_EVIDENCE_KEY,evidence);
                    device.endedRound = run.observations;
                    device.intervalStandby = normalTravel
                            ? new RoundWaitOpening.Standby(run.code,raw.sampledAt(),false) : null;
                }
                result = completed(run, raw.deviceId(), raw.sampledAt(), raw.sequence(), outcome, reason);
                log.info("自动运行已结轮待写库，来源 {}，轮次 {}，结果 {}，原因 {}，采集时间 {}",
                        raw.deviceId(),run.code,outcome,reason,raw.sampledAt());
                if (!run.independent()) {
                    frames = finalizedFrames(run);
                    device.run = null;
                    persistRound(raw.deviceId(),device);
                }
                runChanged = true;
            } else if (decision == AutomaticRunLifecycle.Decision.DISCARD
                    || decision == AutomaticRunLifecycle.Decision.END_DIRECTION_TIMEOUT || maintenance
                    || run.independent() && decision == AutomaticRunLifecycle.Decision.FINISH_ABNORMAL) {
                log.info("自动运行跟踪结束，来源 {}，轮次 {}，采集时间 {}，判定 {}，检修 {}",
                        raw.deviceId(),run.code,raw.sampledAt(),decision,maintenance);
                if (run.independent()) suspendUnconfirmedRun(raw.deviceId(),device,raw.sampledAt(),
                        maintenance?"MAINTENANCE_SWITCH":raw.online()?"MOTION_DATA_GAP":"PLC_DISCONNECTED",parameters,sink);
                else device.run = null;
            }
        }
        if (raw.online() && sample.operationMode()!=null) {
            if (device.recentPosition.size()==2) device.recentPosition.removeFirst();
            device.recentPosition.addLast(new StationaryObservation(captureId+":"+raw.sequence(),sample,raw));
        } else device.recentPosition.clear();
        device.previousPosition=raw.online()&&validPosition(sample)?sample:null;
        device.previouslyLevel=timingContinuous && continuous && motion.stopped();
        device.previousTimingRaw=raw.online()?raw:null;
        device.previousTiming=raw.online()?sample:null;
        device.previousForceSample=raw.online()?historySample:null;
        device.previousShadow=raw.online() && !useReference && diagnosticCsv!=null ? referenceSample : null;
        // 活动轮只更新内存。告警、连接证据、手动力值继续各自入队。
        if(!runChanged&&!eventsChanged&&!maintenanceChanged&&!modeChanged&&!observedModeChanged&&manualFrames.isEmpty()) {
            device.manualDetailBatch=null;
            checkpointTracking(raw.deviceId(),device,raw.sequence());
            device.sequence=raw.sequence();
            return result;
        }
        var events = new ArrayList<Event>();
        if (eventsChanged || maintenanceChanged) events.addAll(device.events.values());
        if (!manualFrames.isEmpty()) {
            var combined=new ArrayList<>(frames);combined.addAll(manualFrames);frames=combined;
        }
        var write=new Write(captureId,raw.deviceId(),raw.sequence(),raw.sampledAt(),
                runChanged||eventsChanged||maintenanceChanged||modeChanged||observedModeChanged ? historySample : null,result,null,
                events,null,null,false,frames);
        if (write.latest()!=null) write=write.withMeasuredHeights(heights);
        device.manualDetailBatch=null;
        if (runChanged && run!=null && run.independent()) {
            device.detailConclusion=new DetailConclusion(run,write);
            finishIndependentConclusion(device,sink);
        } else device.pending=write;
        checkpointTracking(raw.deviceId(),device,raw.sequence());
        if (!device.pendingInInbox) sink.accept(device.pending);
        device.sequence=raw.sequence();device.pending=null;device.pendingInInbox=false;
        device.events.values().removeIf(e->e.endedAt()!=null);
        if (eventsChanged) publishAlarmObjects(raw.deviceId(), device);
        return result;
    }

    private void finishIndependentConclusion(Device device,Consumer<Write> sink) {
        var conclusion=device.detailConclusion;
        device.pending=device.automaticDetails.finish(selected -> {
            addOwnedDetails(conclusion.run(),selected);
            var frames=new ArrayList<>(finalizedFrames(conclusion.run()));
            var original=conclusion.write();
            frames.addAll(original.additionalFrames());
            return new Write(original.run().recordCode(),original.deviceId(),original.sequence(),original.observedAt(),
                    original.latest(),original.run(),null,original.events(),null,null,false,frames)
                    .withMeasuredHeights(original.measuredHeights());
        },sink);
        device.pendingInInbox=true;
        if (device.run==conclusion.run()) device.run=null;
        device.detailConclusion=null;
        persistRound(conclusion.write().deviceId(),device);
    }

    private IndependentForceDetail automaticDetails(String source,Device device) {
        if (device.automaticDetails==null) device.automaticDetails=new IndependentForceDetail(source,detailSpool);
        return device.automaticDetails;
    }

    synchronized void restoreEncoderViews(CleaningSystemState live,CleaningSystemState ordered) {
        devices.forEach((source,device)->{
            var saved=device.encoders.checkpoint();
            live.restoreEncoders(source,saved);
            ordered.restoreEncoders(source,saved);
        });
    }

    synchronized void recoverIndependentDetails(Consumer<Write> sink) {
        if (!independentAutoDetail) return;
        for (String source:detailSpool.checkpointSources()) {
            var device=devices.computeIfAbsent(source,ignored->new Device());
            automaticDetails(source,device).enqueue(sink);
            loadTracking(source,device);
        }
        for (var input:detailSpool.trackingInputs()) {
            var raw=input.raw();
            var device=devices.computeIfAbsent(raw.deviceId(),ignored->new Device());
            loadTracking(raw.deviceId(),device);
            if (alreadyTracked(device.detailSession,device.sequence,device.trackedAt,raw)) continue;
            device.trackingInput=input;
            accept(raw,input.sample(),input.config(),input.parameters(),false,null,false,input.cutoverMs(),input.applied(),sink);
        }
    }

    static boolean alreadyTracked(String session,long sequence,Instant trackedAt,PlcDeviceSnapshotBo raw) {
        return Objects.equals(session,raw.acquisition().sessionId()) && sequence>=raw.sequence()
                || trackedAt!=null && !raw.sampledAt().isAfter(trackedAt);
    }

    private static boolean canResumeObservation(Active run,TelemetrySample previous,TelemetrySample current,Motion motion) {
        if (!AutomaticTravelTiming.motionEligible(previous) || !AutomaticTravelTiming.motionEligible(current)
                || !motion.agreesWith(previous,current)) return false;
        var last=run.lastOnline;
        if (last==null) return false;
        var displacement=motionBetween(last,current);
        if (run.peerHeights() && !displacement.complete()) {
            var common=displacement.directions().stream().map(d->"UNKNOWN".equals(d)?RoundFrameAnalysis.MISSING:d).toList();
            if (common.stream().allMatch(RoundFrameAnalysis.MISSING::equals)) return false;
            displacement=new Motion(common);
        }
        if (!displacement.complete()) return false;
        var lastEnd=travelEndpoint(run,last);
        if (motion.stoppedAt(current) && lastEnd!=null && lastEnd==travelEndpoint(run,current))
            return true;
        boolean expectsUp=run.travel==null || run.travel.expectedDirection()==AutomaticRunLifecycle.Direction.UP;
        // At a previously observed turnaround the return may already have started during the gap.
        if (run.travel!=null && run.travel.pivotReached()
                && run.travel.atTurnaround(lastEnd))
            expectsUp=run.travel.startsAtTop();
        boolean compatible=expectsUp?!displacement.down():!displacement.up();
        return compatible && (motion.stoppedAt(current)
                || (expectsUp ? motion.up() && !motion.down() : motion.down() && !motion.up()));
    }

    private static boolean observationExpired(Active run,Instant now) {
        var last=run.lastOnline==null?run.started:run.lastOnline.sampledAt();
        return !now.isBefore(last.plus(waitDuration(run.configuration,"offlineRunRetentionMinutes")));
    }

    private static String pendingGapReason(Active run) {
        return "PLC_DISCONNECTED".equals(run.configuration.get("pendingObservationGapReason"))
                ? "PLC_DISCONNECTED" : "MOTION_DATA_GAP";
    }

    private static void breakTravel(Active run) {
        run.configuration.put("hasDataGap",true);
        run.configuration.put("waitUnobservedTravel",true);
        run.lowSince=null;
        if (run.travel!=null) run.travel.lostContinuity();
        if (run.observations!=null) run.observations.gap();
        closeObservedSegments(run);
    }

    private static boolean agreesWithMapping(Active run,Long mapping) {
        Object recorded=run.configuration.get("plcMappingVersion");
        return mapping==null?recorded==null:recorded instanceof Number version && version.longValue()==mapping;
    }

    private void suspendUnconfirmedRun(String source,Device device,Instant at,String reason,Map<String,Object> parameters,Consumer<Write> sink) {
        var run=device.run;
        if (run==null) return;
        if (diagnosticCsv!=null) diagnosticCsv.finishStop(source);
        breakTravel(run);
        if (run.observations!=null) {
            run.observations.interrupt();
            run.configuration.put(RunHistoryBo.ROUND_EVIDENCE_KEY,run.observations.snapshot());
        }
        var last=run.lastOnline==null?run.started:run.lastOnline.sampledAt();
        long sequence=run.lastOnline==null?device.sequence:run.lastOnline.sequence();
        Run record;
        if (run.configuration.get("ascentArchivedAt") instanceof String archived) {
            run.configuration.put("observationEndReason",reason);
            record=ascentRecord(run,source,Instant.parse(archived),last,sequence,RunHistoryBo.ASCENT_BEFORE_GAP);
        } else {
            record=new Run(run.code,source,run.started,null,last,"INTERRUPTED",null,reason,run.abnormal,false,sequence,
                    run.measures,run.motion,run.eventCodes,run.archiveConfiguration(),run.extrema,List.of(),null,run.startPoints);
        }
        var details=automaticDetails(source,device);
        details.finish(selected->{
            addOwnedDetails(run,selected);
            return new Write(run.code+"-interrupted",source,sequence,at,null,record,null,List.of(),null,null,false,finalizedFrames(run));
        },sink);
        log.info("自动运行观测结束，来源 {}，轮次 {}，归档状态 {}，最后有效采集 {}，原因 {}",source,run.code,record.state(),last,reason);
        device.run=null;
        needsReview=true;
        device.unresolvedUntil=at.plus(waitDuration(parameters,"offlineRunRetentionMinutes"));
        persistRound(source,device);
    }

    synchronized void retainLate(PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        if (!independentAutoDetail) return;
        var device=devices.computeIfAbsent(raw.deviceId(),ignored->new Device());
        needsReview=true;
        automaticDetails(raw.deviceId(),device).retainLate(raw,sample);
    }

    private static void addOwnedDetails(Active run,List<SavedFrame> selected) {
        selected.stream().filter(frame->run.code.equals(frame.recordCode())).forEach(run.details::add);
    }

    /** 仅读取内存中的有序跟踪状态，不在持锁期间执行统计。 */
    synchronized ReportIdleWindow.Round reportRound(String source,Instant now) {
        var d=devices.get(source);
        if (d==null || d.previousTimingRaw==null || !d.previousTimingRaw.online()
                || d.previousTimingRaw.sampledAt().isBefore(now.minusSeconds(3))
                || d.pending!=null || d.pendingTracking!=null || d.detailConclusion!=null || d.timedWrite!=null
                || d.detailStopWrite!=null || d.unresolvedUntil!=null && now.isBefore(d.unresolvedUntil)) return null;
        var run=d.run;
        var session=d.previousTimingRaw.acquisition().sessionId();
        if (run==null) {
            if (d.candidate!=null) return null;
            var previous=d.intervalStandby;
            return new ReportIdleWindow.Round(session,false,null,null,
                    previous==null || previous.hasGap()?null:previous.endedAt());
        }
        if (run.lifecycle.awaitingObservation() || run.disconnected || !run.hasAscent || !run.reachedTop
                || run.travel!=null && run.travel.returning()) return null;
        Instant arrived=run.observations==null?null:run.observations.currentTransferStart();
        if (run.configuration.get("ascentArchivedAt") instanceof String time) {
            var archive=Instant.parse(time);
            if (arrived==null || archive.isBefore(arrived)) arrived=archive;
        }
        return new ReportIdleWindow.Round(session,true,arrived,run.configuration.get("settingsApplied"),null);
    }

    // 通信线程只读取轮次是否存在，避免等待跟踪器内部的持久化操作。
    boolean hasActiveRun(String source) {
        var device=devices.get(source);
        if (device==null) return false;
        var unresolved=device.unresolvedUntil;
        return device.run!=null || unresolved!=null && Instant.now().isBefore(unresolved);
    }

    synchronized void finishManualDetails(String source,Consumer<Write> sink) {
        var device=devices.get(source);
        if (device==null) return;
        flushDisplay(device,sink);
        if (device.detailStopWrite==null && device.manualDetails!=null) {
            var frames=device.manualDetails.finishAll();device.manualDetails=null;
            if (!frames.isEmpty()) device.detailStopWrite=new Write(captureId+"-manual-end",source,device.sequence,
                    Instant.now(),null,null,null,List.of(),null,null,false,frames);
        }
        if (device.detailStopWrite!=null) { sink.accept(device.detailStopWrite);device.detailStopWrite=null; }
    }

    synchronized boolean usesLegacyWorkTiming(String source) {
        var device=devices.get(source);
        return device!=null && device.run!=null && device.run.travel==null;
    }

    private static boolean hasTravel(Active run) {
        return run.travel==null?run.hasAscent:run.travel.hasMotion();
    }

    synchronized void expire(Instant now, Consumer<Write> sink) {
        expire(now,Set.of(),sink);
    }

    synchronized void expire(Instant now, Set<String> sourcesWithPendingHistory, Consumer<Write> sink) {
        devices.forEach((id, device) -> {
            flushTracking(id,device);
            if (device.timedWrite != null) {
                sink.accept(device.timedWrite);
                device.timedWrite = null;
            }
            var run = device.run;
            if (run == null || device.pending != null) return;
            // A queued observation may resolve a gap before the wall-clock deadline.
            var deadlineAt=sourcesWithPendingHistory.contains(id)?device.trackedAt:now;
            if (deadlineAt==null) return;
            var decision = run.lifecycle.expire(deadlineAt);
            boolean stale=run.independent() && observationExpired(run,deadlineAt);
            if (decision == AutomaticRunLifecycle.Decision.KEEP && !stale) return;
            if (run.independent()) {
                suspendUnconfirmedRun(id,device,deadlineAt,pendingGapReason(run),run.configuration,sink);
                checkpointTracking(id,device,device.sequence);
                return;
            }
            device.run = null;
            if (decision == AutomaticRunLifecycle.Decision.DISCARD || !hasTravel(run)) return;
            closeObservedSegments(run);
            remember(run,run.compression.drain());
            var result = completed(run,id,deadlineAt,device.sequence,"ABNORMAL_ENDED","RECOVERED_DIRECTION_TIMEOUT");
            device.timedWrite = new Write(captureId + "-timeout-" + run.code,id,1,deadlineAt,null,result,null,
                    List.of(),null,null,false,finalizedFrames(run));
            sink.accept(device.timedWrite);
            device.timedWrite = null;
        });
    }

    private static Duration waitDuration(Map<String,Object> parameters,String key) {
        Object group = parameters.get("runRetention");
        Object value = group instanceof Map<?,?> settings ? settings.get(key) : null;
        return Duration.ofMinutes(value instanceof Number number ? Math.max(1,number.longValue()) : 30);
    }

    private static void remember(Active run,List<SavedFrame> frames) {
        for (var frame : frames) {
            run.selectedFrames.merge(frame.sampleKey(),frame,com.company.project.domain.bo.telemetry.RunHistoryBo::mergeFrames);
        }
    }

    private static LinkedHashMap<String,SavedFrame> ownedFrames(Active run) {
        var detail=new LinkedHashMap<String,SavedFrame>();
        run.details.stream().sorted(Comparator.comparing(SavedFrame::sampledAt).thenComparing(SavedFrame::sampleKey)).forEach(frame->
                detail.merge(frame.sampleKey(),frame,com.company.project.domain.bo.telemetry.RunHistoryBo::mergeFrames));
        return detail;
    }

    private static List<SavedFrame> finalizedFrames(Active run) {
        if (run.detail==null && !run.independent()) return List.copyOf(run.selectedFrames.values());
        if (run.detail!=null) run.details.addAll(run.detail.finishAll());
        var detail=ownedFrames(run);
        var segmentByFrame=new HashMap<String,Map<Integer,String>>();
        for (var frame:detail.values()) {
            var segments=new TreeMap<Integer,String>();
            frame.detailPoints().forEach((slot,point)->{if(point.motion()==DetailMotion.UP) segments.put(slot,point.segment());});
            segmentByFrame.put(frame.sampleKey(),segments);
        }
        var representatives=HeightWindowCompression.replayBySample(detail.values().stream().toList(),segmentByFrame,
                new BigDecimal(run.configuration.get("historyJumpAbsoluteKg").toString()),
                new BigDecimal(run.configuration.get("historyJumpRelative").toString()),run.lowerLimit,run.upperLimit);
        var measures=new HashMap<Integer,Map<BigDecimal,Selection>>();
        run.selectedFrames.values().forEach(frame->frame.selections().forEach((slot,point)->{
            if (point.plotHeight()!=null && !point.carriedStart())
                measures.computeIfAbsent(slot,ignored->new TreeMap<>()).put(point.plotHeight(),point);
        }));
        for (var representative:representatives) {
            var selected=new TreeMap<Integer,Selection>();
            representative.selections().forEach((slot,point)->{
                var stats=measures.getOrDefault(slot,Map.of()).get(point.plotHeight());
                selected.put(slot,stats==null?point:new Selection(point.targetHeight(),point.heightNode(),point.segmentCode(),
                        point.reasonMask(),point.sources(),stats.intervalMeasures(),stats.intervalSpeeds()));
            });
            var frame=detail.get(representative.sampleKey());
            detail.put(frame.sampleKey(),new SavedFrame(frame.sampleKey(),frame.recordCode(),frame.sequence(),frame.sampledAt(),
                    selected,frame.raw(),frame.sample(),frame.detailPoints()));
        }
        return List.copyOf(detail.values());
    }

    private static void observeAxisRecovery(Active run,PlcDeviceSnapshotBo raw,TelemetrySample sample,
                                            PlcAccessProperties.Device config,boolean usableMode,
                                            AutomaticRunLifecycle.Decision decision) {
        if (!raw.online()) {
            if (!run.disconnected) {
                run.recoveringAxes.clear();
                run.pendingGaps.clear();
                run.lastPositions.forEach((key,value)->run.recoveringAxes.put(key,new AxisRecovery(value,null)));
                run.lastPositions.clear();
            }
            run.disconnected = true;
            return;
        }
        run.disconnected = false;
        if (!usableMode) {
            run.recoveringAxes.replaceAll((key,value)->new AxisRecovery(value.before(),null));
            return;
        }
        Long version = raw.acquisition().mappingVersion();
        if (version == null && config != null) version = config.getConfigurationVersion();
        for (var winch : sample.winches()) {
            String key = winch.winchId();
            if (!run.participants.contains(key)) continue;
            var gap = run.recoveringAxes.get(key);
            if (!winch.heightValid() || winch.heightMeters() == null) {
                if (gap != null) run.recoveringAxes.put(key,new AxisRecovery(gap.before(),null));
                continue;
            }
            Instant observedAt=raw.points().stream().filter(point->key.equals(point.winchId()) && point.valid()
                            && ("encoderCount".equals(point.field()) || "winchHeight".equals(point.field())))
                    .map(PlcDeviceSnapshotBo.Point::observedAt).filter(Objects::nonNull).findFirst().orElse(sample.sampledAt());
            var current = new AxisPosition(winch.heightMeters(),observedAt,version);
            run.lastPositions.put(key,current);
            if (gap == null) continue;
            if (!Objects.equals(gap.before().mapping(),current.mapping())) {
                run.recoveringAxes.remove(key);
                continue;
            }
            var previous = gap.previous();
            if (previous == null || !current.at().isAfter(previous.at())
                    || Duration.between(previous.at(),current.at()).compareTo(RECONNECT_WINDOW)>0) {
                run.recoveringAxes.put(key,new AxisRecovery(gap.before(),current));
                continue;
            }
            BigDecimal delta = current.height().subtract(previous.height());
            if (delta.abs().compareTo(MOTION_TOLERANCE)<=0) {
                run.recoveringAxes.put(key,new AxisRecovery(gap.before(),current));
                continue;
            }
            run.recoveringAxes.remove(key);
            if (delta.signum()>0 && previous.at().isAfter(gap.before().at())
                    && previous.height().compareTo(gap.before().height())>0) {
                run.pendingGaps.add(new RecoveredAscentGap(key,gap.before().height(),previous.height(),
                        gap.before().at(),previous.at()));
            }
        }
        if (decision==AutomaticRunLifecycle.Decision.KEEP && !run.pendingGaps.isEmpty()) {
            run.recoveredGaps.addAll(run.pendingGaps);
            run.pendingGaps.clear();
        }
    }

    // 只在历史线程写检查点。参考轴变化、失去高度和正常停止时保存最后一帧。
    private void rememberDisplay(Device device,TelemetrySample sample,Map<String,LastMeasuredHeight> heights,Consumer<Write> sink) {
        if (!device.lastDisplayHeights.keySet().equals(heights.keySet())) {
            flushDisplay(device,sink);
            device.lastDisplay=null;
            device.lastDisplayHeights=Map.of();
            device.savedDisplayHeights=Map.of();
            device.displaySavedAt=null;
        }
        if (heights.isEmpty() && !sample.hasCompleteDisplayReadings()) return;
        boolean stopped=device.lastDisplay!=null && device.lastDisplay.winches().stream().anyMatch(TelemetrySample.WinchSample::running)
                && sample.winches().stream().noneMatch(TelemetrySample.WinchSample::running);
        device.lastDisplay=sample;
        device.lastDisplayHeights=heights;
        if (device.displaySavedAt==null || stopped || !sample.sampledAt().isBefore(device.displaySavedAt.plusSeconds(10))
                && heights.entrySet().stream().anyMatch(e->{
                    var old=device.savedDisplayHeights.get(e.getKey());
                    return old==null || old.meters().compareTo(e.getValue().meters())!=0;
                })) flushDisplay(device,sink);
    }

    private void flushDisplay(Device device,Consumer<Write> sink) {
        var last=device.lastDisplay;
        if(last!=null && !last.sampledAt().equals(device.displaySavedAt)) {
            checkpointDisplay(last,device.lastDisplayHeights,sink);
            device.displaySavedAt=last.sampledAt();
            device.savedDisplayHeights=device.lastDisplayHeights;
        }
    }

    private void checkpointDisplay(TelemetrySample good, Map<String,LastMeasuredHeight> heights, Consumer<Write> sink) {
        sink.accept(new Write(captureId+"-display",good.deviceId(),good.sequence(),good.sampledAt(),good,null,null,List.of())
                .withMeasuredHeights(heights));
    }

    private static Run completed(Active run,String device,Instant ended,long sequence,String outcome,String reason) {
        if (run.travel != null) run.travel.recordEndpoints(run.configuration);
        if (!run.recoveredGaps.isEmpty()) run.configuration.put("recoveredAscentGaps",List.copyOf(run.recoveredGaps));
        var result = new Run(run.code,device,run.started,ended,run.lastOnline == null ? ended : run.lastOnline.sampledAt(),
                "ENDED",outcome,reason,run.abnormal || !"NORMAL_COMPLETED".equals(outcome),
                "ABNORMAL_ENDED".equals(outcome),sequence,run.measures,run.motion,run.eventCodes,
                run.archiveConfiguration(),run.extrema,List.of(),null,run.startPoints);
        return run.travel==null?result:result.withTiming(run.travel.result());
    }

    private static Run ascentRecord(Active run,String source,Instant at,Instant observed,long sequence,String reason) {
        var result=new Run(run.code,source,run.started,at,observed,"ENDED",
                run.abnormal?"ABNORMAL_COMPLETED":"NORMAL_COMPLETED",reason,run.abnormal,false,sequence,
                run.measures,run.motion,run.eventCodes,run.archiveConfiguration(),run.extrema,List.of(),null,run.startPoints);
        if (run.travel==null || RunHistoryBo.ASCENT_ARCHIVED.equals(reason)) return result;
        long end=at.toEpochMilli();
        var timing=run.travel.result();
        return result.withTiming(new WorkTiming.Automatic(through(timing.motionIntervals(),end),through(timing.workIntervals(),end)));
    }

    private static List<Interval> through(List<Interval> intervals,long end) {
        return intervals.stream().filter(i->i.startMs()<end)
                .map(i->new Interval(i.startMs(),Math.min(i.endMs(),end))).toList();
    }

    private static boolean hasValidForce(TelemetrySample sample) {
        return sample.ropes().stream().anyMatch(r -> r.valid() && r.tension() != null)
                || sample.winches().stream().anyMatch(w -> w.torqueValid() && w.torqueKg() != null);
    }

    private List<SavedFrame> collectManualDetails(Device device,PlcDeviceSnapshotBo raw,TelemetrySample sample,
            PlcAccessProperties.Device config,AppliedForceSpeed appliedSpeed) {
        var mode=sample.operationMode();
        if (mode==OperationMode.MANUAL && device.manualDetails==null) device.manualDetails=new ForceDetailRetention(detailSpool);
        if (device.manualDetails!=null) {
            if (mode==OperationMode.AUTO) {
                var frames=device.manualDetails.finishAll();
                device.manualDetails=null;
                return frames;
            }
            return device.manualDetails.observeManual(raw,sample,config,appliedSpeed);
        }
        if (mode==null && raw.online() && device.run==null && detailSpool!=null && hasValidForce(sample))
            detailSpool.append(new SavedFrame(captureId+":"+raw.sequence(),null,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample),
                    0,"MODE_UNCONFIRMED");
        return List.of();
    }

    private static void collectAutomaticDetails(Device device,Active run,PlcDeviceSnapshotBo raw,TelemetrySample sample,
            PlcAccessProperties.Device config,AppliedForceSpeed appliedSpeed,boolean maintenance) {
        if (run.detail==null) return;
        if (maintenance) {run.detail.breakContinuity();return;}
        var pinned=agreesWithMapping(run,raw.acquisition().mappingVersion())?config:null;
        if (!run.detailSeeded) {
            for (var earlier:device.recentPosition) if (earlier.sample().operationMode()==OperationMode.AUTO
                    && earlier.sample().winches().stream().filter(RunHistoryTracker::participant).allMatch(w->"STOP".equals(w.direction())))
                run.details.addAll(run.detail.observeAutomatic(earlier.raw(),earlier.sample(),pinned,run.code,null));
            run.detailSeeded=true;
        }
        run.details.addAll(run.detail.observeAutomatic(raw,sample,pinned,run.code,appliedSpeed));
    }

    private static void closeObservedSegments(Active run) {
        run.compression.finishAll();
        run.segments.clear();
        run.previous=null;
    }

    private static void recordMotion(Active run, TelemetrySample previous, TelemetrySample sample, Motion motion) {
        Interval interval = run.travel.movement(previous.sampledAt(),sample.sampledAt(),previous,sample,motion);
        if (interval==null) return;
        Instant start=Instant.ofEpochMilli(interval.startMs()),end=Instant.ofEpochMilli(interval.endMs());
        long elapsed=interval.endMs()-interval.startMs();
        accumulateMotion(run.motion,"SYSTEM",start,end,elapsed);
        for(int index=0;index<motion.directions().size();index++) {
            String direction=motion.directions().get(index);
            if ("UP".equals(direction)||"DOWN".equals(direction))
                accumulateMotion(run.motion,"W"+(index+1),start,end,elapsed);
        }
    }

    private static void accumulateMotion(Map<String,Long> motion,String key,Instant start,Instant end,long elapsed) {
        motion.merge(key,elapsed,Long::sum);
        splitMotion(motion,key,start,end,elapsed);
    }

    private String observeTravel(Device device,Active run,PlcDeviceSnapshotBo raw,TelemetrySample sample,
                                 TelemetrySample previous,Motion motion,PlcAccessProperties.Device config) {
        if (!AutomaticTravelTiming.motionEligible(previous)||!AutomaticTravelTiming.motionEligible(sample)) {
            run.travel.lostContinuity();
            return null;
        }
        var beforeEnd=run.travel.observedEnd(previous,travelEndpoint(run,previous));
        var currentEnd=run.travel.observedEnd(sample,travelEndpoint(run,sample));
        var completion = run.observations == null ? null : run.observations.continuousCompletion();
        boolean fieldEnded=run.observations != null ? completion != null
                && Objects.equals(completion.session(),raw.acquisition().sessionId())
                && !completion.observedAt().isAfter(sample.sampledAt())
                : device.runEndObservedAt!=null && !device.runEndObservedAt.isBefore(run.started)
                && !device.runEndObservedAt.isAfter(sample.sampledAt());
        String result=run.travel.observe(beforeEnd,currentEnd,motion,previous,sample,fieldEnded);
        if (run.travel.startsAtTop() && beforeEnd==AutomaticTravelTiming.End.BOTTOM
                && currentEnd==AutomaticTravelTiming.End.BOTTOM && motion.stopped()&&run.standby==null) {
            run.standby=new StationaryObservation(captureId+":"+raw.sequence(),sample,raw);
            if (config!=null) {
                var fixed=fixedBottomFrame(run,config);
                if (fixed!=null) remember(run,List.of(fixed));
            }
        }
        if (!run.reachedTop && currentEnd==AutomaticTravelTiming.End.TOP
                && (motion.up()||run.travel.pivotReached()&&!run.travel.startsAtTop())) {
            run.reachedTop=true;
            run.configuration.put("completeAscent",true);
            run.startPoints=stationaryStart(run,sample);
        }
        return result;
    }

    private static AutomaticTravelTiming.End travelEndpoint(Active run,TelemetrySample sample) {
        return endpoint(sample,run.lowerLimit,run.upperLimit,run.peerHeights());
    }

    private static AutomaticTravelTiming.End endpoint(TelemetrySample sample,BigDecimal bottom,BigDecimal top,boolean peers) {
        if (!peers || validPosition(sample)) return endpoint(sample,bottom,top);
        // 缺测轴跟随首台正常轴。所有实测轴仍须在同一端点，全部缺测则没有端点。
        var observed=sample.winches().stream().filter(w->w.online() && w.heightValid() && w.heightMeters()!=null
                && !sample.retainedRealtimeValues().contains(w.winchId()+"/HEIGHT")).toList();
        return endpoint(sample.withWinches(observed),bottom,top);
    }

    static AutomaticTravelTiming.End endpoint(TelemetrySample sample,BigDecimal bottom,BigDecimal top) {
        if (!validPosition(sample)) return null;
        var axes = sample.winches().stream().filter(RunHistoryTracker::participant).toList();
        if (axes.isEmpty()) return null;
        var candidate = AutomaticTravelTiming.candidate(axes.get(0).heightMeters(),bottom,top);
        return candidate != null && axes.stream().allMatch(w -> AutomaticTravelTiming.candidate(w.heightMeters(),bottom,top)==candidate)
                ? candidate : null;
    }

    /** 暂停保留阶段。设备均从低位到高位后，确认完整上行并固化起点候选。 */
    private static String travelResult(Active run,TelemetrySample sample,Motion motion) {
        boolean atBottom=atOrBelow(sample,run.lowerLimit);
        int participants = 0;
        for(int i=0;i<sample.winches().size();i++) {
            var winch = sample.winches().get(i);
            if (!participant(winch)) continue;
            participants++;
            var height=winch.heightMeters();
            if (run.upperLimit!=null && height.compareTo(run.upperLimit.subtract(TOP_WINDOW))>=0
                    && height.compareTo(run.upperLimit)<=0) run.reachedUpperLimit.add(i);
            String direction=motion.directions().get(i);
            if("DOWN".equals(direction)) {
                run.descending.add(i);
                if(run.reachedUpperLimit.contains(i))run.descendedAfterTop.add(i);
                else run.abnormal=true;
            } else if("UP".equals(direction)&&run.descending.contains(i)&&!atBottom) {
                run.abnormal=true;
            }
        }
        if(!run.reachedTop && participants>0 && run.reachedUpperLimit.size()==participants) {
            run.reachedTop=true;
            run.configuration.put("completeAscent",true);
            run.startPoints=stationaryStart(run,sample);
        }
        if(!run.descending.isEmpty() && atBottom) {
            if (run.lowSince == null) run.lowSince = sample.sampledAt();
            if (Duration.between(run.lowSince,sample.sampledAt()).compareTo(Duration.ofMinutes(2)) > 0)
                return run.descendedAfterTop.size() == participants ? "TRAVEL_COMPLETED" : "EARLY_RETURN";
        } else run.lowSince = null;
        return null;
    }
    private static BigDecimal lowerLimit(PlcAccessProperties.Device config) {
        return config==null?null:config.getHeightMin();
    }
    private static BigDecimal heightLimit(Object value) {
        // A JSON checkpoint can store whole metres as an integer even when the original value was BigDecimal.
        return value instanceof Number number ? new BigDecimal(number.toString()) : null;
    }
    private static boolean withinWindow(TelemetrySample before,TelemetrySample after) {
        Duration elapsed=Duration.between(before.sampledAt(),after.sampledAt());
        return !elapsed.isNegative()&&elapsed.compareTo(RECONNECT_WINDOW)<=0;
    }
    static boolean validPosition(TelemetrySample sample) {
        return sample.winches().stream().anyMatch(RunHistoryTracker::participant)
                && sample.winches().stream().filter(RunHistoryTracker::participant).allMatch(w->w.heightValid()&&w.heightMeters()!=null);
    }
    static Motion motionBetween(TelemetrySample before,TelemetrySample after) {
        List<String> directions=new ArrayList<>(after.winches().size());
        if (before.winches().size() != after.winches().size())
            return new Motion(Collections.nCopies(after.winches().size(), "UNKNOWN"));
        for(int i=0;i<after.winches().size();i++) {
            var old=before.winches().get(i);
            var current=after.winches().get(i);
            if (!participant(old) && !participant(current)) {
                directions.add("STOP");
                continue;
            }
            if(!old.heightValid()||old.heightMeters()==null||!current.heightValid()||current.heightMeters()==null
                    ||!old.winchId().equals(current.winchId())) {
                directions.add("UNKNOWN");
                continue;
            }
            BigDecimal delta=current.heightMeters().subtract(old.heightMeters());
            directions.add(delta.abs().compareTo(MOTION_TOLERANCE)<=0?"STOP":delta.signum()>0?"UP":"DOWN");
        }
        return new Motion(directions);
    }
    /** 曲线选点使用实测方向，诊断仍保留未经修改的 PLC 原值。 */
    private static TelemetrySample withMotion(TelemetrySample sample,Motion motion) {
        List<TelemetrySample.WinchSample> winches = new ArrayList<>(sample.winches().size());
        for (int i = 0; i < sample.winches().size(); i++) {
            String direction = motion.directions().get(i);
            winches.add(RoundFrameAnalysis.MISSING.equals(direction) ? sample.winches().get(i) : sample.winches().get(i).withMotion("UP".equals(direction) || "DOWN".equals(direction), direction));
        }
        return sample.withWinches(winches);
    }
    /** 实际编码器恰好通报标定原码时，按该版本的标定高度留点。 */
    private static SavedFrame fixedBottomFrame(Active run, PlcAccessProperties.Device config) {
        if (run.standby == null || config.getVerifiedLowestEncoderCounts().isEmpty()) return null;
        var parked = run.standby;
        var selections = new TreeMap<Integer, Selection>();
        for (var entry : config.getVerifiedLowestEncoderCounts().entrySet()) {
            int slot = entry.getKey();
            if (slot < 1 || slot > parked.sample().winches().size()) continue;
            var winch = parked.sample().winches().get(slot - 1);
            if (!winch.heightValid() || winch.heightMeters() == null || winch.heightMeters().compareTo(config.getVerifiedLowestHeight()) != 0) continue;
            if (parked.raw().points().stream().noneMatch(point -> point.valid() && "encoderCount".equals(point.field())
                    && slot == point.index() && point.value() != null && point.value().compareTo(entry.getValue()) == 0)) continue;
            selections.put(slot, new Selection(config.getVerifiedLowestHeight(), true, run.code + ":BOTTOM", 2 | 32 | 128,
                    Set.of("ROPE1", "ROPE2", "SERVO", "ROPE_TOTAL"), Map.of(), Map.of()));
        }
        return selections.isEmpty() ? null : new SavedFrame(parked.sampleKey(), run.code, parked.sample().sequence(),
                parked.sample().sampledAt(), selections, parked.raw(), parked.sample());
    }

    /** 按轴使用本轮选中的底部实测批次，缺失通道留空。 */
    private static Map<String,StartPoint> stationaryStart(Active run,TelemetrySample sample) {
        Map<String,StartPoint> points=new LinkedHashMap<>();
        var minimum=run.lowerLimit;
        if (minimum==null) return points;
        var standby=run.standby;
        var starts=new HashMap<Integer,SavedFrame>();
        if (run.ascentEndpoints()) {
            for (var frame:run.details) if (frame.sampledAt().isBefore(run.started))
                frame.detailPoints().forEach((slot,point)->{
                    if (point.motion()==DetailMotion.BOTTOM_STOP) starts.put(slot,frame);
                });
        }
        for(int i=0;i<sample.winches().size();i++) {
            String winch=sample.winches().get(i).winchId();
            var start=starts.get(i+1);
            if (run.ascentEndpoints() && start==null) continue;
            Map<String,StartReading> readings=new LinkedHashMap<>();
            Map<String,String> sourceIds=new LinkedHashMap<>();
            sourceIds.put("SERVO",winch);
            var parked=start!=null ? start.sample() : standby==null ? null : standby.sample();
            if (parked!=null && (i>=parked.winches().size() || !Objects.equals(parked.winches().get(i).winchId(),winch)))
                parked=null;
            for(int ropeNo=1;ropeNo<=2;ropeNo++) {
                int index=i*2+ropeNo-1;
                if(index>=sample.ropes().size())continue;
                var rope=sample.ropes().get(index);
                if(!winch.equals(rope.winchId())||rope.sensorId()==null)continue;
                String source="ROPE"+ropeNo;
                sourceIds.put(source,rope.sensorId());
                if(parked!=null&&index<parked.ropes().size()) {
                    var prior=parked.ropes().get(index);
                    if(prior.valid()&&winch.equals(prior.winchId())&&rope.sensorId().equals(prior.sensorId())&&prior.displayTensionKg()!=null)
                        readings.put(source,startReading(run,rope.sensorId(),prior.displayTensionKg()));
                }
            }
            if(sourceIds.containsKey("ROPE1")&&sourceIds.containsKey("ROPE2")) {
                String pair=sourceIds.get("ROPE1")+"/"+sourceIds.get("ROPE2");
                sourceIds.put("ROPE_TOTAL",pair);
                var first=readings.get("ROPE1");
                var second=readings.get("ROPE2");
                if(first!=null&&second!=null)
                    readings.put("ROPE_TOTAL",startReading(run,pair,first.value().add(second.value())));
            }
            if(parked!=null) {
                var w=parked.winches().get(i);
                if(w.torqueValid()&&w.displayTorqueKg()!=null)readings.put("SERVO",startReading(run,winch,w.displayTorqueKg()));
            }
            var parkedWinch = parked == null ? null : parked.winches().get(i);
            var height = start!=null ? start.detailPoints().get(i+1).height()
                    : parkedWinch != null && parkedWinch.heightValid() && parkedWinch.heightMeters()!=null
                    ? parkedWinch.heightMeters() : minimum;
            points.put(winch,new StartPoint(height,BigDecimal.ZERO,sourceIds,readings));
        }
        return points;
    }
    private static StartReading startReading(Active run,String sourceId,BigDecimal value) {
        return new StartReading(value,sourceId,run.code,run.standby.sampleKey(),run.standby.sample().sampledAt());
    }
    private static boolean atOrBelow(TelemetrySample sample,BigDecimal limit) {
        return limit!=null && validPosition(sample) && sample.winches().stream().filter(RunHistoryTracker::participant)
                .allMatch(w->w.heightMeters().subtract(limit).abs().compareTo(LOW_WINDOW)<=0);
    }
    static Set<String> participants(TelemetrySample sample) {
        return sample.winches().stream().filter(RunHistoryTracker::participant).map(TelemetrySample.WinchSample::winchId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static boolean participant(TelemetrySample.WinchSample winch) {
        return winch.winchId() != null && !winch.winchId().isBlank();
    }

    /** 为上行历史过滤无效、为零或经标定后被判无效的编码器读数，其他点位原样保留。 */
    private static PlcDeviceSnapshotBo withoutInvalidEncoders(PlcDeviceSnapshotBo raw, TelemetrySample sample,
            PlcAccessProperties.Device config) {
        var points=raw.points().stream().filter(p->{
            if(!"encoderCount".equals(p.field()))return true;
            var count=p.rawValue()==null?p.value():p.rawValue();
            if(!p.valid()||count==null||count.signum()==0)return false;
            int slot=p.index();
            return config==null||!com.company.project.domain.bo.plc.PlcEngineering.hasHeightCalibration(config, slot)||slot<1||slot>sample.winches().size()
                    ||sample.winches().get(slot-1).heightValid();
        }).toList();
        return points.size()==raw.points().size()?raw:
                new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points,
                        raw.operationModeAligned(),raw.operationModeObservedAt(),raw.acquisition());
    }
    /** 汇总上行观测，更新运动时长，并把可用于曲线的采样交给高度区间选点。 */
    private static boolean usesHeightReference(Map<String,?> facts) {
        return "OWN_OR_FIRST_VALID".equals(facts.get("forceHeightPolicy")) || facts.containsKey("forceHeightReferenceSlot") || "FIRST_VALID_IN_FRAME".equals(facts.get("forceHeightPolicy"));
    }

    private void measure(Active run,PlcDeviceSnapshotBo raw,TelemetrySample sample,boolean forcesDuringPositionGap) {
        var frame=new SavedFrame(captureId+":"+raw.sequence(),run.code,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample);
        boolean anyUp=false;
        boolean useReference=usesHeightReference(run.configuration);
        var fallback=useReference?ForceDetailRetention.referenceHeight(frame):null;
        var effectiveHeights=sample.winches().stream().map(w->useReference
                ? ForceDetailRetention.ownOrReference(frame,w,fallback) : w.heightMeters()).toList();
        for(int i=0;i<sample.winches().size();i++) {
            var w=sample.winches().get(i); int slot=i+1;
            // 单机离开上行状态即封口，后续再次上行分配新的段编号。
            if (forcesDuringPositionGap) {
                if (!participant(w) || !"UP".equals(w.direction()) || !"UP".equals(SamplingEvidence.direction(raw,slot,w.winchId()))
                        || !w.torqueValid() && sample.ropes().stream().noneMatch(r->w.winchId().equals(r.winchId()) && r.valid()))
                    continue;
            } else if(!"UP".equals(w.direction())) {
                run.compression.finish(slot);run.segments.remove(slot);continue;
            }
            anyUp=true;
            // 上行时分别累计各项有效测量。高度缺测仍可累计拉力、速度等其他有效值。
            BigDecimal h=effectiveHeights.get(i);
            add(run.measures,"W"+slot+"/BATCH",BigDecimal.ONE,raw.sampledAt(),h);
            if (!forcesDuringPositionGap && h!=null && (useReference && !run.peerHeights() || w.heightValid()))
                add(run.measures,"W"+slot+"/HEIGHT",h,raw.sampledAt(),h);
            BigDecimal a=validRope(sample,i*2,false);
            BigDecimal b=validRope(sample,i*2+1,false);
            add(run.measures,"W"+slot+"/ROPE1",a,raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/ROPE2",b,raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/ROPE_TOTAL",sample.winchRopeForce(w.winchId(),false),raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/SERVO",w.torqueKg(),raw.sampledAt(),h);
            var displayA = validRope(sample, i * 2, true);
            var displayB = validRope(sample, i * 2 + 1, true);
            add(run.measures,"W"+slot+"/DISPLAY_ROPE1",displayA,raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/DISPLAY_ROPE2",displayB,raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/DISPLAY_SERVO",w.torqueValid() ? w.displayTorqueKg() : null,raw.sampledAt(),h);
            add(run.measures,"W"+slot+"/DISPLAY_ROPE_TOTAL",sample.winchRopeForce(w.winchId(),true),raw.sampledAt(),h);
            if (forcesDuringPositionGap) continue;
            var speed = sample.speedDisplay()==null?null:sample.speedDisplay().devices().get(w.winchId());
            if (speed==null || !"APPLIED_SETTING".equals(speed.source()))
                add(run.measures,"W"+slot+"/SPEED",com.company.project.domain.bo.ForceReadingPrecision.nonnegativeSpeed(w.speed()),raw.sampledAt(),h);
            String segment=run.segments.computeIfAbsent(slot,k->UUID.randomUUID().toString());
            // 运动区间由连续UP事实确定；高度缺测只影响高度测量，不删除已观测时长。
                if(run.travel==null && run.previous!=null && i<run.previous.winches().size()) {
                var old=run.previous.winches().get(i);
                if("UP".equals(old.direction())) {
                    long elapsed=Math.max(0,Duration.between(run.previous.sampledAt(),sample.sampledAt()).toMillis());
                    splitMotion(run.motion,"W"+slot,run.previous.sampledAt(),sample.sampledAt(),elapsed);
                }
            }
            // 缺少高度时结束曲线段，避免用无高度的测量填充高度区间。
            if(h==null){run.compression.finish(slot);run.segments.remove(slot);continue;}
            run.compression.observe(slot,segment,frame,h);
        }
        // 系统上行按批计数，当前参与的拉力全部有效时累计同批总力。
        if(anyUp) {
            add(run.measures,"SYSTEM/BATCH",BigDecimal.ONE,raw.sampledAt(),null);
            // 单绳独立累计。四机整轮合力必须使用同批八路，防止故障期间的部分合力拉低最小值。
            BigDecimal total=completeRunForce(sample) ? sample.systemTotalTension() : null;
            if(total!=null) {
                // 总力极值保留发生时间、当时各机高度及采集批次，便于回看原始观测。
                var provenance=new Extremum(raw.sampledAt(),effectiveHeights,captureId,raw.sequence());
                for(String scope:List.of("",raw.sampledAt().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()+"/")) {
                    Measure old=run.measures.get(scope+"SYSTEM/ROPE_TOTAL");
                    if(old==null||total.compareTo(old.minimum())<0)run.extrema.put(scope+"SYSTEM_MIN",provenance);
                    if(old==null||total.compareTo(old.maximum())>0)run.extrema.put(scope+"SYSTEM_MAX",provenance);
                }
                add(run.measures,"SYSTEM/ROPE_TOTAL",total,raw.sampledAt(),null);
                add(run.measures,"SYSTEM/DISPLAY_ROPE_TOTAL",sample.systemDisplayTension(),raw.sampledAt(),null);
            }
            if(!forcesDuringPositionGap&&run.travel==null&&run.previous!=null&&run.previous.winches().stream().anyMatch(w->"UP".equals(w.direction())))
                splitMotion(run.motion,"SYSTEM",run.previous.sampledAt(),sample.sampledAt(),
                        Math.max(0,Duration.between(run.previous.sampledAt(),sample.sampledAt()).toMillis()));
        }
        if (!forcesDuringPositionGap) run.previous=sample;
    }
    static boolean completeRunForce(TelemetrySample sample) {
        return (sample.winches().size()!=4 || sample.ropes().size()==8)
                && sample.ropes().stream().allMatch(TelemetrySample.RopeSample::valid);
    }

    private static BigDecimal validRope(TelemetrySample sample, int index, boolean display) {
        if (index >= sample.ropes().size()) return null;
        var rope = sample.ropes().get(index);
        return !rope.valid() ? null : display ? rope.displayTensionKg() : rope.tension();
    }

    /** 将一次连续上行观测的时长按北京时间午夜拆到各业务日。 */
    private static void splitMotion(Map<String,Long> values,String key,Instant start,Instant end,long millis) {
        ZoneId zone=ZoneId.of("Asia/Shanghai");
        Instant cursor=start;
        while(cursor.isBefore(end)) {
            var date=cursor.atZone(zone).toLocalDate();
            Instant until=date.plusDays(1).atStartOfDay(zone).toInstant();
            if(until.isAfter(end))until=end;
            long part=Duration.between(cursor,until).toMillis();
            values.merge(date+"/"+key,part,Long::sum);cursor=until;
        }
    }
    /** 累计一个有效读数，轮次级指标同时写入业务日摘要。 */
    static boolean add(Map<String,Measure> values,String key,BigDecimal value,Instant at,BigDecimal height) {
        if(value==null)return false;
        if(at!=null&&(key.startsWith("W")||key.startsWith("SYSTEM/")))
            accumulate(values,at.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()+"/"+key,value,at,height);
        return accumulate(values,key,value,at,height);
    }
    /** 累计总量、次数和时间范围，极值发生变化时一并保存对应时间和高度。 */
    private static boolean accumulate(Map<String,Measure> values,String key,BigDecimal value,Instant at,BigDecimal height) {
        if(value==null)return false;
        Measure old=values.get(key);
        boolean min=old==null||value.compareTo(old.minimum())<0,max=old==null||value.compareTo(old.maximum())>0;
        values.put(key,new Measure((old==null?BigDecimal.ZERO:old.sum()).add(value),old==null?1:old.count()+1,
                min?value:old.minimum(),max?value:old.maximum(),min?at:old.minimumAt(),max?at:old.maximumAt(),
                min?height:old.minimumHeight(),max?height:old.maximumHeight(),
                old==null||old.firstAt()==null||at.isBefore(old.firstAt())?at:old.firstAt(),
                old==null||old.lastAt()==null||at.isAfter(old.lastAt())?at:old.lastAt()));
        return min||max;
    }
    /** 根据本批现场事实更新应继续开放的告警集合，其余活动告警记录解除时间。 */
    private boolean updateEvents(Device device,PlcDeviceSnapshotBo raw,TelemetrySample sample,
            PlcAccessProperties.Device mapping, AlarmRules.Effective rules, boolean allowLegacy) {
        Set<String> wanted=new HashSet<>();
        Boolean totalFault=flag(raw,"fault");
        boolean changed=false;
        // D3 是覆盖式报码。在看到对应解除条件之前，已观测的 PLC 告警保持开放。
        device.events.values().stream().filter(e->"PLC".equals(e.sourceKind())&&e.endedAt()==null)
                .forEach(e->wanted.add(e.sourceKey()));
        // 断连期间保留现场告警，非检修状态下建立或延续通信记录。
        if(!raw.online()) {
            if(sample==null||sample.status()==null||sample.status().systemStatus()!=Status.MAINTENANCE)
                changed=event(device,wanted,raw,sample,"TCP","CONNECTION",null,0,"通信","与现场控制系统连接断开",null);
        } else {
            BigDecimal code=number(raw,"faultCode",1);
            Boolean completed=alarmFlag(raw,sample,"cycleCompleted","m204");
            boolean observedEnd = device.cycleEndObservedAt != null && !device.cycleEndObservedAt.isAfter(raw.sampledAt());
            boolean roundEnded=observedEnd || Boolean.TRUE.equals(completed)
                    ||Boolean.TRUE.equals(alarmFlag(raw,sample,"cycleAbnormalEnd","runAbnormalEnd","m61"))
                    &&Boolean.FALSE.equals(alarmFlag(raw,sample,"automaticCycleActive","cycleActive","runActive","m106"));
            Instant observedEndAt = observedEnd ? device.cycleEndObservedAt : null;
            // 旧告警依旧按原规则接收解除事实。
            if (roundEnded && totalFault != null) {
                device.events.values().stream().filter(e -> e.ruleSnapshot()==null
                                && "PLC".equals(e.sourceKind()) && "NORMAL".equals(e.severity()))
                        .filter(e -> !observedEnd || !e.firstObservedAt().isAfter(device.cycleEndObservedAt))
                        .forEach(e -> wanted.remove(e.sourceKey()));
            }
            // 严重故障从 M3 激活进入故障期，明确读到 M3 为 0 时解除。
            boolean recovered=Boolean.FALSE.equals(totalFault)&&device.faultPeriod;
            if(recovered) {
                device.events.values().stream().filter(e->e.ruleSnapshot()==null
                                &&"PLC".equals(e.sourceKind())&&"SERIOUS".equals(e.severity()))
                        .forEach(e->wanted.remove(e.sourceKey()));
                device.faultPeriod=false;
            }
            if(Boolean.TRUE.equals(totalFault))device.faultPeriod=true;
            // 恢复当批跳过 D3 残留报码。M3 为 0 时，仅运行中的拉力异常可产生普通告警。
            if(allowLegacy&&!recovered&&code!=null&&code.signum()!=0) {
                int value=code.intValue();var definition=PlcFaultDefinition.of(value);
                String severity=Boolean.TRUE.equals(totalFault)?"SERIOUS"
                        :!roundEnded&&Boolean.FALSE.equals(totalFault)&&sample!=null&&sample.status()!=null&&sample.status().systemStatus()==Status.RUNNING
                        &&definition.tensionAnomaly()?"NORMAL":null;
                if(severity!=null&&definition.alarmEnabled())
                    changed=event(device,wanted,raw,sample,"FAULT/"+value,"PLC",value,definition.winchSlot(),definition.part(),definition.title(),severity);
            }
            var observation = new ConfiguredAlarmEvaluator.Observation(raw, sample, mapping, observedEndAt, roundEnded, recovered);
            if (ConfiguredAlarmEvaluator.advance(device.events, rules, observation, associatedRun(device, raw, sample))) {
                changed = true;
                device.events.values().stream().filter(event -> event.ruleSnapshot()!=null).map(Event::sourceKey).forEach(wanted::add);
            }
            if (observedEnd && totalFault != null && (rules==null || !rules.switched()
                    || Objects.equals(rules.mappingVersion(), raw.acquisition().mappingVersion())))
                device.cycleEndObservedAt = null;
        }
        // 保留触发快照，再附上解除时的采样。连接恢复后在此结束通信记录。
        for(var entry:new ArrayList<>(device.events.entrySet())) {
            Event old=entry.getValue();
            if(old.endedAt()==null&&!wanted.contains(entry.getKey())) {
                device.events.put(entry.getKey(),old.endAt(raw.sampledAt(), sample));
                changed=true;
            }
        }
        if (changed && device.run!=null) device.events.values().stream()
                .filter(event->event.alarm() && device.run.code.equals(event.recordCode()))
                .map(Event::eventCode).forEach(device.run.eventCodes::add);
        return changed;
    }

    private static void observeAlarmMode(Device device,OperationMode mode,Instant at) {
        if (mode!=null && at!=null && (device.alarmModeAt==null || !at.isBefore(device.alarmModeAt))) {
            device.alarmMode=mode;
            device.alarmModeAt=at;
        }
    }

    private static void markWorkBoundary(Device device,Instant at) {
        if (device.workBoundaryAt==null || at.isAfter(device.workBoundaryAt)) device.workBoundaryAt=at;
    }

    private static String associatedRun(Device device, PlcDeviceSnapshotBo raw, TelemetrySample sample) {
        if (device.run==null||device.pending!=null||raw.sampledAt().isBefore(device.run.started)) return null;
        OperationMode mode=OperationMode.fromFeedback(number(raw,"operationMode",1));
        if (mode==null && device.alarmModeAt!=null && !device.alarmModeAt.isAfter(raw.sampledAt())
                && Duration.between(device.alarmModeAt,raw.sampledAt()).compareTo(Duration.ofSeconds(5))<=0)
            mode=device.alarmMode;
        if (mode==null && sample!=null && !sample.sampledAt().isAfter(raw.sampledAt())
                && Duration.between(sample.sampledAt(),raw.sampledAt()).compareTo(Duration.ofSeconds(2))<=0)
            mode=sample.operationMode();
        return mode==OperationMode.AUTO?device.run.code:null;
    }
    /** 按事件来源和报码创建或更新告警，持续期间沿用同一业务编号。 */
    private boolean event(Device device,Set<String>wanted,PlcDeviceSnapshotBo raw,TelemetrySample sample,String key,
                          String kind,Integer fault,int slot,String part,String message,String severity) {
        wanted.add(key); Event old=device.events.get(key);
        String prefix=slot==0?"系统":"动力设备"+slot;
        String content="CONNECTION".equals(kind)?message:prefix+"："+message;
        Map<String,BigDecimal> details=Map.of();
        if(fault!=null) {
            var definition=PlcFaultDefinition.of(fault);
            // 拉力文案保留首次触发时的读数，驱动器错误明细则随有效观测更新。
            if(definition.tensionAnomaly()) {
                var trigger=old!=null&&old.endedAt()==null?old.trigger():sample;
                content=definition.tensionAlarmText(trigger == null ? null : definition.triggerTension(trigger));
            }
            BigDecimal driver=raw.points().stream().filter(p->p.valid()&&p.value()!=null
                            &&Objects.equals(definition.driverField(),p.field())&&p.index()==definition.winchSlot())
                    .map(p->p.rawValue()==null?p.value():p.rawValue()).findFirst().orElse(null);
            details=definition.observeDriverError(old!=null&&old.endedAt()==null?old.faultDetails():Map.of(),driver);
        }
        if(old!=null&&old.endedAt()==null) {
            // 首次触发确定级别。持续期间只更新有变化的明细。
            if(content.equals(old.content())&&details.equals(old.faultDetails()))
                return false;
            device.events.put(key,new Event(old.eventCode(),old.deviceId(),old.recordCode(),old.sourceKey(),old.sourceKind(),old.faultCode(),
                    old.winchSlot(),old.part(),content,old.alarm(),old.severity(),old.firstObservedAt(),null,
                    old.revision()+1,old.trigger(),null,details,raw.sampledAt()).withOpeningFaultDetails(old.openingFaultDetails()));
            return true;
        }
        device.events.put(key,new Event("EVT-"+UUID.randomUUID(),raw.deviceId(),associatedRun(device,raw,sample),key,
                kind,fault,slot,part,content,severity!=null,severity,raw.sampledAt(),null,1,sample,null,details));
        return true;
    }
    private static Boolean alarmFlag(PlcDeviceSnapshotBo raw, TelemetrySample context, String... names) {
        Boolean value = flag(raw, names);
        if (value != null || raw.acquisition().group() != com.company.project.domain.bo.plc.PlcAcquisition.Group.ALARM
                || context == null || context.status() == null || !context.status().online()
                || Duration.between(context.sampledAt(), raw.sampledAt()).toMillis() > 2000) return value;
        BigDecimal prior = context.status().plcValues().get(names[0]);
        if (prior == null) return null;
        return prior.signum() == 0 ? Boolean.FALSE : prior.compareTo(BigDecimal.ONE) == 0 ? Boolean.TRUE : null;
    }
    /** 读取指定槽位的有效数值，缺测保留为 null。 */
    static BigDecimal number(PlcDeviceSnapshotBo raw,String field,int index) {
        return raw.points().stream().filter(p->field.equals(p.field())&&p.index()==index&&p.valid())
                .map(PlcDeviceSnapshotBo.Point::value).filter(Objects::nonNull).findFirst().orElse(null);
    }
    /** 按正式字段到兼容别名的顺序读取系统位，首个有效值为 0 或 1 时才给出判断。 */
    private static Boolean flag(PlcDeviceSnapshotBo raw,String...fields) {
        for(String field:fields) {
            var value=number(raw,field,1);
            if(value==null)continue;
            if(value.signum()==0)return false;
            return value.compareTo(BigDecimal.ONE)==0?Boolean.TRUE:null;
        }
        return null;
    }
}
