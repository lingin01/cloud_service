package com.company.project.service.cleaning;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.param.cleaning.*;
import com.company.project.repository.cleaning.AlarmRuleStore;
import com.company.project.repository.device.DeviceManager;
import com.company.project.service.*;
import org.springframework.stereotype.Service;
import java.util.Optional;
/**
 * 串联清洗业务的采集、查询和操作入口。
 * PLC 快照先用于命令反馈和参数同步，再换算实时数据、跟踪运行与告警，最后发布最新状态。
 */
@Service
public class CleaningServiceImpl implements CleaningService, com.company.project.domain.bo.plc.ArchiveSettlement {
    @Override public Stage archiveStage(){return Stage.RUNS;}
    @Override public synchronized boolean settledForArchive(){
        return statistics.runtimeEnabled() && !statistics.runtimeRecovering()
                && (!independentAutoDetail || independentDetailsRecovered)
                && feedbackFailures.isEmpty() && configurationRefreshNeeded.isEmpty()
                && runs.settledForArchive() && manualWork.settledForArchive();
    }

    private final DeviceManager devices;
    private final CleaningCommandService commands;
    private final CleaningStatisticsService statistics;
    private final com.company.project.repository.device.PageSystemRegistry pageSystems;
    private final SamplingEvidence evidence = new SamplingEvidence();
    private final CleaningSystemState state = new CleaningSystemState(evidence);
    private final CleaningOperationPlanner operations = new CleaningOperationPlanner();
    private final CleaningDeviceConverter converter = new CleaningDeviceConverter();
    private final CleaningDeviceConverter realtimeConverter = new CleaningDeviceConverter();
    private final ForceDisplayResolver displayForces = new ForceDisplayResolver();
    private final CleaningSystemState liveState=new CleaningSystemState(evidence);
    private final java.util.Map<String, PlcDeviceSnapshotBo> alarms = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, PlcDeviceSnapshotBo> runStates = new java.util.concurrent.ConcurrentHashMap<>();
    private NextStartReadings nextStarts = new NextStartReadings(null);
    private final RunHistoryTracker runs=new RunHistoryTracker();
    @org.springframework.beans.factory.annotation.Autowired
    void setRoundDiagnosticCsv(com.company.project.service.diagnostics.RoundCsvRecorder recorder) {
        runs.setDiagnosticCsv(recorder);
    }
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.reference-rounds-enabled:false}")
    void setReferenceRounds(boolean enabled) { runs.setReferenceRounds(enabled); }
    private boolean independentAutoDetail;
    private boolean independentDetailsRecovered;
    private final java.util.Map<String,String> orderedSessions=new java.util.HashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    void setForceDetailSpool(ForceDetailSpool spool,
            @org.springframework.beans.factory.annotation.Value("${cleaning.history.independent-auto-detail-enabled:true}") boolean independent) {
        runs.setDetailSpool(spool);
        nextStarts = new NextStartReadings(spool);
        independentAutoDetail=independent;
        if (independent) runs.enableIndependentAutoDetail();
    }
    private final ManualWorkTracker manualWork = new ManualWorkTracker();
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AlarmRuleStore alarmRules;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.infrastructure.plc.PlcDeviceService plcCommunication;
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.plc-behavior-enabled:false}")
    private boolean recordPlcBehavior;
    private final ParameterWriteWindow parameterWindow = new ParameterWriteWindow();
    // 每台设备在历史恢复完成后加载一次已有快照和活动告警。
    private final java.util.Set<String> restoredDevices=new java.util.HashSet<>();
    // 反馈已变化或缓存刷新失败时，后续快照继续尝试刷新本设备的配置。
    private final java.util.Set<String> configurationRefreshNeeded=new java.util.HashSet<>();
    // 一段连续失败只记录首次告警，处理恢复后允许再次记录。
    private final java.util.Set<String> feedbackFailures=new java.util.HashSet<>();
    /** 供无需页面系统映射的调用方构造清洗服务。 */
    public CleaningServiceImpl(DeviceManager devices,CleaningCommandService commands,CleaningStatisticsService statistics) {
        this(devices, commands, statistics, new com.company.project.repository.device.PageSystemRegistry(
                new com.company.project.config.PageAccessProperties()));
    }
    @org.springframework.beans.factory.annotation.Autowired
    public CleaningServiceImpl(DeviceManager devices, CleaningCommandService commands, CleaningStatisticsService statistics,
            com.company.project.repository.device.PageSystemRegistry pageSystems) {
        this.devices=devices;this.commands=commands;this.statistics=statistics;this.pageSystems=pageSystems;
    }
    /** 启动时为已登记的系统恢复业务视图。 */
    @jakarta.annotation.PostConstruct public void restore() {
        for(var system:pageSystems.all()) {
            restoreDevice(system.deviceId());
        }
    }
    /** 加载上次保存的设备状态和活动告警。 */
    private void restoreDevice(String device) {
        if (statistics.runtimeRecovering()||restoredDevices.contains(device)) return;
        statistics.restoredState(device).ifPresent(state::restore);
        runs.restoreEvents(device,statistics.activeEvents(device));
        restoredDevices.add(device);
    }

    @Override public synchronized boolean prepareAlarmState(String source) {
        restoreDevice(source);
        return restoredDevices.contains(source);
    }

    @Override public boolean hasPendingAlarmWrites(String source) {
        return statistics.hasPendingAlarmWrites(source);
    }

    private record AlarmPolicy(AlarmRules.Effective rules, boolean legacy) {}

    private AlarmPolicy alarmPolicy(String device) {
        if (alarmRules == null) return new AlarmPolicy(null, true);
        if (!alarmRules.loaded()) return new AlarmPolicy(null, false);
        var rules = alarmRules.runtime(device).orElse(null);
        return new AlarmPolicy(rules, rules == null || !rules.switched());
    }
    /** 实时采集先发布读数，使用自己的换算基准。 */
    @Override public void acceptRealtimeSnapshot(PlcDeviceSnapshotBo snapshot) {
        String device = snapshot.deviceId();
        var livePolicy = alarmPolicy(device);
        boolean configuredAlarmRules = !livePolicy.legacy();
        var configured = devices.captureMapping(snapshot).orElse(null);
        var settings = statistics.runtimeConfiguration(device);
        var calibration = snapshot.acquisition().mappingVersion()==null?calibration(configured,settings):configured;
        synchronized (liveState) {
            var lastLive = liveState.latest(device);
            if (!liveState.canUpdate(snapshot)) return;
            var previous = lastLive.or(() -> state.latest(device)).orElse(null);
            var applied = settings.get("settingsApplied");
            var alarm = alarms.get(device);
            var previousWithAlarm = previous != null && alarm != null && !alarm.sampledAt().isAfter(snapshot.sampledAt())
                    ? withLatestAlarm(previous, alarm, configuredAlarmRules) : previous;
            var retained = previousWithAlarm == null || previousWithAlarm.status() == null
                    ? java.util.Set.<Integer>of() : previousWithAlarm.status().activePlcFaultCodes();
            var sample = realtimeConverter.toRealtime(snapshot, previous, calibration, java.util.Map.of(),
                    applied instanceof CleaningSettingsBo value ? value.groupSpeedMetersPerMinute() : null,
                    retained, configuredAlarmRules)
                    .withCaptureId(runs.captureId());
            sample = evidence.resolve(snapshot, sample, calibration, devices.forceSpeed(snapshot, calibration));
            sample = markSensorFaults(snapshot,sample,livePolicy);
            liveState.update(displayForces.apply(snapshot, sample, previous, settings.get("forceDisplaySettings")), snapshot,calibration,
                    state.realtime(device).orElse(null));
            devices.recordSnapshot(snapshot);
        }
    }
    @Override public boolean hasActiveAutomaticRun(String source) { return runs.hasActiveRun(source); }
    @Override public synchronized <T> T withAutomaticRunState(java.util.function.Supplier<T> action) {
        return action.get();
    }
    @Override public synchronized void finishInterruptedManualWork(String source) {
        manualWork.interrupt(source,statistics::settleManualWork);
        if (statistics.runtimeEnabled()) runs.finishManualDetails(source,statistics::acceptRuntimeWrite);
    }
    @Override public void expireRuntimeRuns(java.time.Instant now) {
        expireRuntimeRuns(now,java.util.Set.of());
    }
    @Override public synchronized void expireRuntimeRuns(java.time.Instant now, java.util.Set<String> sourcesWithPendingHistory) {
        if (statistics.runtimeEnabled() && !statistics.runtimeRecovering()) {
            recoverIndependentDetails();
            runs.expire(now,sourcesWithPendingHistory,statistics::acceptRuntimeWrite);
        }
    }
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    synchronized void recoverIndependentDetails() {
        if (!independentAutoDetail || independentDetailsRecovered || !statistics.runtimeEnabled()) return;
        try {
            runs.recoverIndependentDetails(statistics::acceptRuntimeWrite);
            runs.restoreEncoderViews(liveState,state);
            independentDetailsRecovered=true;
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("自动拉力待写恢复未完成，保留原窗口并重试",unavailable);
        }
    }
    /** 顺序处理采集批次，保证同一批的参数、运行记录和实时视图按依赖关系更新。 */
    @Override public synchronized void acceptDeviceSnapshot(PlcDeviceSnapshotBo snapshot) {
        if (independentAutoDetail && statistics.runtimeEnabled() && !independentDetailsRecovered) {
            recoverIndependentDetails();
            if (!independentDetailsRecovered) throw new IllegalStateException("待处理历史尚未恢复，本批采样保留重试");
        }
        var group = snapshot.acquisition().group();
        long workCutoverMs = Long.MAX_VALUE;
        if (statistics.runtimeEnabled() && (group == PlcAcquisition.Group.RUNTIME || group == PlcAcquisition.Group.LEGACY)) {
            workCutoverMs = statistics.workTimingCutoverMs(snapshot.deviceId());
            manualWork.observe(snapshot,runs.captureId(),workCutoverMs,runs.usesLegacyWorkTiming(snapshot.deviceId()),
                    statistics::settleManualWork).ifPresent(legacy -> {
                        if (legacy.latched()) statistics.acceptSystemWork(legacy.frame(),true);
                        else statistics.acceptSystemWork(legacy.frame());
                    });
        }
        if (snapshot.acquisition().stateOnly()) {
            var latest = runStates.compute(snapshot.deviceId(), (key, old) -> SamplingEvidence.Batch.from(snapshot)
                    .newerThan(old == null ? null : SamplingEvidence.Batch.from(old))
                    ? snapshot : old);
            if (latest == snapshot) {
                var now = java.time.Instant.now();
                currentNextStart(snapshot.deviceId(), snapshot, now).filter(NextStartReading::dateConfirmed).ifPresent(reading ->
                        scheduleScope(snapshot.deviceId()).ifPresent(scope -> nextStarts.remember(scope, reading.scheduledFor(), now)));
            }
            runs.acceptRunState(snapshot);
            return;
        }
        if (group == PlcAcquisition.Group.CONTROL) {
            if (snapshot.acquisition().readGroups().contains(PlcReadGroup.RUN_PARAMETERS))
                devices.recordParameterSnapshot(snapshot);
            observeCommandFeedback(snapshot);
            return;
        }
        restoreDevice(snapshot.deviceId());
        if (group == PlcAcquisition.Group.ALARM) {
            var firstPoint = snapshot.points().stream().map(PlcDeviceSnapshotBo.Point::observedAt)
                    .filter(java.util.Objects::nonNull).min(java.util.Comparator.naturalOrder()).orElse(snapshot.sampledAt());
            var prior = state.latest(snapshot.deviceId()).filter(sample -> !sample.sampledAt().isAfter(firstPoint));
            var live = liveState.latest(snapshot.deviceId()).filter(sample -> !sample.sampledAt().isAfter(firstPoint));
            var context = live.filter(sample -> prior.isEmpty() || sample.sampledAt().isAfter(prior.get().sampledAt())).orElse(prior.orElse(null));
            alarms.compute(snapshot.deviceId(), (key, old) -> old == null || snapshot.sequence() > old.sequence() ? snapshot : old);
            if (statistics.runtimeEnabled() && !statistics.runtimeRecovering()) {
                var policy = alarmPolicy(snapshot.deviceId());
                runs.acceptAlarm(snapshot, context, devices.activeDevice(snapshot.deviceId()).orElse(null),
                        policy.rules(), policy.legacy(), statistics::acceptRuntimeWrite);
            }
            return;
        }
        var previous = state.latest(snapshot.deviceId()).orElse(null);

        // 恢复快照来自上次采集会话，新会话的第一批可从较小的序号开始。
        String session=snapshot.acquisition().sessionId();
        boolean sameSession=!independentAutoDetail || java.util.Objects.equals(orderedSessions.get(snapshot.deviceId()),session);
        boolean late=previous != null && !state.isRestored(snapshot.deviceId())
                && (sameSession && snapshot.sequence() <= previous.sequence() || snapshot.sampledAt().isBefore(previous.sampledAt()));
        if (late && (!independentAutoDetail || sameSession && snapshot.sequence()==previous.sequence())) return;
        if (!late) devices.recordSnapshot(snapshot);
        // 先核对现场反馈，使本批开始的轮次能够使用刚同步的参数。
        if (!late && group == PlcAcquisition.Group.LEGACY) observeCommandFeedback(snapshot);

        // 合并现场配置和历史模块提供的配置快照，作为本批工程量的换算依据。
        var configured=devices.captureMapping(snapshot).orElse(null);
        var configuration=statistics.runtimeConfiguration(snapshot.deviceId());
        var calibration=snapshot.acquisition().mappingVersion()==null?calibration(configured,configuration):configured;
        var policy = alarmPolicy(snapshot.deviceId());

        // 历史暂存重试复用同一批换算结果，避免再次推进速度计算基准。
        var sample=late?null:runs.pending(snapshot.deviceId(),snapshot.sequence());
        if(sample==null) {
            var applied=configuration.get("settingsApplied");
            sample=converter.toRealtime(snapshot,late || !sameSession?null:previous,calibration,
                    policy.legacy() && group == PlcAcquisition.Group.LEGACY
                            ? runs.activeFaultCodes(snapshot.deviceId()) : java.util.Map.of(),
                    applied instanceof CleaningSettingsBo settings ? settings.groupSpeedMetersPerMinute() : null,
                    group == PlcAcquisition.Group.LEGACY ? runs.activePlcFaultCodes(snapshot.deviceId())
                            : previous == null || previous.status() == null ? java.util.Set.of() : previous.status().activePlcFaultCodes(),
                    !policy.legacy())
                    .withCaptureId(runs.captureId());
            sample=evidence.resolve(snapshot,sample,calibration,devices.forceSpeed(snapshot,calibration));
            if (!late) sample=markSensorFaults(snapshot,sample,policy);
            sample=displayForces.apply(snapshot,sample,previous,late?null:configuration.get("forceDisplaySettings"));
        }

        if (late) {
            if (statistics.runtimeEnabled()) runs.retainLate(snapshot,sample);
            return;
        }

        // 开启运行历史时识别轮次、告警与留点，并把写入任务交给统计服务暂存。
        if (statistics.runtimeEnabled()) {
            boolean ordinaryLog = RuntimeProcessingConfiguration.fieldLogEnabled(configuration, recordPlcBehavior);
            runs.accept(snapshot,sample,calibration,configuration,ordinaryLog,policy.rules(),policy.legacy(),workCutoverMs,
                    devices.forceSpeed(snapshot,calibration),
                    statistics::acceptRuntimeWrite);
        } else runs.recordDiagnostics(snapshot,sample,calibration);
        // 发布实时视图并累计进程统计。
        if (independentAutoDetail) orderedSessions.put(snapshot.deviceId(),session);
        if (state.update(sample,snapshot,calibration,null)) {
            statistics.acceptSample(sample);
        }
    }
    /**
     * 把本批快照交给命令服务核对参数读回。
     * 确认结果或现场参数变化后，刷新本轮换算所用的配置缓存。
     */
    private void observeCommandFeedback(PlcDeviceSnapshotBo snapshot) {
        String device=snapshot.deviceId();
        try {
            if(commands.observe(snapshot))configurationRefreshNeeded.add(device);
            if(configurationRefreshNeeded.contains(device)) {
                statistics.refreshRuntimeConfiguration(device);
                configurationRefreshNeeded.remove(device);
            }
            feedbackFailures.remove(device);
        } catch(RuntimeException failure) {
            // 反馈核对或缓存刷新失败时，后续批次继续尝试，当前采集流程可以继续处理。
            configurationRefreshNeeded.add(device);
            if(feedbackFailures.add(device))org.slf4j.LoggerFactory.getLogger(getClass())
                    .warn("设备操作反馈暂未完成持久核对，保留待确认；实时采集与历史暂存继续：{}",device,failure);
        }
    }
    /** 优先采用现场标定，按字段补齐已保存的值，并为本批构造独立的换算配置。 */
    private com.company.project.config.PlcAccessProperties.Device calibration(
            com.company.project.config.PlcAccessProperties.Device configured,java.util.Map<String,Object> saved) {
        if(saved.isEmpty())return configured;
        var view=new com.company.project.config.PlcAccessProperties.Device();
        if(configured!=null) {
            view.setConfigurationVersion(configured.getConfigurationVersion());
            view.setPoints(configured.getPoints());
            view.setEncoderBottomCounts(new java.util.HashMap<>(configured.getEncoderBottomCounts()));
            view.setVerifiedLowestEncoderCounts(new java.util.HashMap<>(configured.getVerifiedLowestEncoderCounts()));
            view.setVerifiedLowestHeight(configured.getVerifiedLowestHeight());
            view.setEncoderTopCounts(new java.util.HashMap<>(configured.getEncoderTopCounts()));
            view.setHeightMin(configured.getHeightMin());view.setHeightMax(configured.getHeightMax());
            view.setEncoderReferenceHeight(configured.getEncoderReferenceHeight());
            view.setMotorForceDivisor(configured.getMotorForceDivisor());
              view.setHistoryJumpAbsoluteKg(configured.getHistoryJumpAbsoluteKg());
              view.setHistoryJumpRelative(configured.getHistoryJumpRelative());
        }
        // 编码器上下标定按设备槽位补齐，现场已配置的槽位优先。
        if(saved.get("encoderBottomCounts") instanceof java.util.Map<?,?> counts)
            counts.forEach((k,v)->view.getEncoderBottomCounts().putIfAbsent(Integer.parseInt(k.toString()),new java.math.BigDecimal(v.toString())));
        if(saved.get("verifiedLowestEncoderCounts") instanceof java.util.Map<?,?> counts)
            counts.forEach((k,v)->view.getVerifiedLowestEncoderCounts().putIfAbsent(Integer.parseInt(k.toString()),new java.math.BigDecimal(v.toString())));
        if(saved.get("encoderTopCounts") instanceof java.util.Map<?,?> counts)
            counts.forEach((k,v)->view.getEncoderTopCounts().putIfAbsent(Integer.parseInt(k.toString()),new java.math.BigDecimal(v.toString())));
        if(view.getHeightMin()==null&&saved.get("heightMin")!=null)view.setHeightMin(new java.math.BigDecimal(saved.get("heightMin").toString()));
        if(view.getHeightMax()==null&&saved.get("heightMax")!=null)view.setHeightMax(new java.math.BigDecimal(saved.get("heightMax").toString()));
        // 参考高度只在没有整份现场配置时从保存值恢复。
        if(configured==null&&saved.get("encoderReferenceHeight")!=null)view.setEncoderReferenceHeight(new java.math.BigDecimal(saved.get("encoderReferenceHeight").toString()));
        if(configured==null&&saved.get("verifiedLowestHeight")!=null)view.setVerifiedLowestHeight(new java.math.BigDecimal(saved.get("verifiedLowestHeight").toString()));
        return view;
    }
    /**
     * 处理 PLC 协议写应答。参数写应答成功时，保存兼容查询所用的待确认副本。
     * 急停回执记录下发结果，参数生效由后续现场快照中的反馈确认。
     */
    @Override public synchronized void acceptDeviceWriteResult(PlcOperationResultBo result) {
        var status=commands.acceptDeviceResult(result);
        if ("PLC_SETTINGS_READBACK_CONFIRMED".equals(status.code())) {
            String device = result.operation().deviceId();
            configurationRefreshNeeded.add(device);
            statistics.refreshRuntimeConfiguration(device);
            configurationRefreshNeeded.remove(device);
        }
        if (result.success() && result.operation().settings()!=null
                && "PLC_SETTINGS_WRITTEN_STORAGE_PENDING".equals(status.code())) state.recordWrittenSettings(result);
    }
    /** 命令服务校验现场条件并负责下发及后续确认。 */
    @Override public CleaningCommandStatusBo emergencyStop(EmergencyStopParam request) {
        var command=operations.emergencyStop(request);
        if (request.clientBlocksSend()) return commands.reject(command,"PLC_EMERGENCY_CLIENT_REALTIME_UNAVAILABLE",
                "实时通信状态未确认，本次急停未下发至现场。");
        return commands.submit(command);
    }
    /** 兼容参数入口与快照更新共用锁，依据最新待机条件提交命令。 */
    @Override public synchronized CleaningCommandStatusBo updateSettings(SettingsUpdateParam request) {
        return submitStoredSettings(request);
    }
    @Override public java.util.Map<String,LastMeasuredHeight> lastMeasuredHeights(String deviceId) {
        return liveState.heights(deviceId,state.heights(deviceId,statistics.restoredHeights(deviceId)));
    }

    /** 页面读取经过保留值处理的实时视图，首次查询可加载恢复快照。 */
    @Override public Optional<TelemetrySample> displaySample(String deviceId) {
        return latest(deviceId,true);
    }

    @Override public Optional<TelemetrySample> latest(String deviceId) {
        return latest(deviceId,false);
    }

    private Optional<TelemetrySample> latest(String deviceId,boolean display) {
        var live = display?liveState.display(deviceId):liveState.realtime(deviceId);
        var ordered = display?state.display(deviceId):state.realtime(deviceId);
        if (live.isEmpty() && ordered.isEmpty() && !statistics.runtimeRecovering()) {
            statistics.restoredState(deviceId).ifPresent(state::restore);
            ordered = state.realtime(deviceId);
        }
        if (live.isPresent() && (ordered.isEmpty() || state.isRestored(deviceId)
                || live.get().sampledAt().isAfter(ordered.get().sampledAt())
                || live.get().sampledAt().equals(ordered.get().sampledAt()) && live.get().sequence() > ordered.get().sequence()))
            return live.map(value -> currentView(value, deviceId, liveState));
        if (ordered.isPresent()) return ordered.map(value -> currentView(value, deviceId, state));
        var recent = runStates.get(deviceId);
        if (recent == null || !recent.online()) return Optional.empty();
        var statusOnly = new CleaningDeviceConverter().toRealtime(recent, null);
        return Optional.of(currentView(statusOnly, deviceId, state));
    }
    private TelemetrySample currentView(TelemetrySample original, String deviceId, CleaningSystemState source) {
        var sample = original;
        var alarm = alarms.get(deviceId);
        var latest = runStates.get(deviceId);
        boolean configuredAlarmRules = !alarmPolicy(deviceId).legacy();
        if (latest == null || !latest.online() || sample.status()==null || !sample.status().online())
            return withAlarmObjects(withLatestAlarm(sample, alarm, configuredAlarmRules), configuredAlarmRules);
        if (sample.status().online() && latest.sampledAt().isAfter(sample.sampledAt())) {
            var values = new java.util.LinkedHashMap<>(sample.status().plcValues());
            var stage = RunHistoryTracker.number(latest, "automaticRunState", 1);
            if (stage == null) values.remove("automaticRunState");
            else values.put("automaticRunState", stage);
            var stateValue = RunHistoryTracker.number(latest, "systemState", 1);
            var previous = sample.status();
            var state = stateValue == null ? null : SystemRealtimeStatusBo.Status.fromD201(stateValue.intValue());
            if (state != null) {
                // 新到的顶部等待反馈不得覆盖仍有效的故障。独立告警组随后按原规则解除。
                if (state == SystemRealtimeStatusBo.Status.TOP_WAIT
                        && previous.systemStatus() == SystemRealtimeStatusBo.Status.FAULT
                        && (previous.plcValues().getOrDefault("fault", java.math.BigDecimal.ZERO).signum() != 0
                            || !previous.activePlcFaultCodes().isEmpty()))
                    state = SystemRealtimeStatusBo.Status.FAULT;
                values.put("systemState", stateValue);
                sample = sample.withStatus(new SystemRealtimeStatusBo(state, true, true, previous.emergencyActive(),
                        previous.faultCode(), previous.direction(), "D201", values, previous.activePlcFaultCodes()));
            } else sample = sample.withStatus(previous.withPlcValues(values));
        }
        sample = withAlarmObjects(withLatestAlarm(sample, alarm, configuredAlarmRules), configuredAlarmRules);
        if (latest.operationModeObservedAt() == null
                || sample.operationModeSampledAt() != null && !latest.operationModeObservedAt().isAfter(sample.operationModeSampledAt()))
            return sample;
        var value = RunHistoryTracker.number(latest, "operationMode", 1);
        var mode = value == null ? null : OperationMode.fromFeedback(value);
        return mode == null ? sample : source.withObservedMode(sample, mode, latest.operationModeObservedAt());
    }

    private TelemetrySample markSensorFaults(PlcDeviceSnapshotBo raw, TelemetrySample sample, AlarmPolicy policy) {
        if (!raw.online() || policy.legacy() || policy.rules()==null || pageSystems==null) return sample;
        var faults=runs.activeConfiguredAlarms(raw.deviceId()).stream()
                .filter(e->!e.firstObservedAt().isAfter(raw.sampledAt()) && "SERIOUS".equals(e.severity()))
                .map(e->e.ruleSnapshot())
                .filter(s->s!=null && "TENSION_SENSOR".equals(s.objectType()) && s.rule().measurementPointId()==null
                        && s.sensorCode()!=null && java.util.Objects.equals(raw.acquisition().mappingVersion(),s.mappingVersion()))
                .map(s->s.sensorCode()).collect(java.util.stream.Collectors.toSet());
        if (faults.isEmpty()) return sample;
        var system=pageSystems.find(policy.rules().systemCode()).orElse(null);
        if (system==null) return sample;
        var channels=new java.util.HashSet<String>();
        for (var w:system.winches()) for (var s:w.sensors())
            if (faults.contains(s.sensorCode())) channels.add(s.sensorId());
        var ropes=sample.ropes().stream().map(r->channels.contains(r.sensorId())
                ? new TelemetrySample.RopeSample(r.ropeId(),r.sensorId(),r.winchId(),null,false,r.signedTensionKg(),null,r.observedAt(),"SENSOR_FAULT")
                : r).toList();
        return sample.withForceReadings(ropes,sample.winches());
    }

    private TelemetrySample withAlarmObjects(TelemetrySample sample, boolean configuredAlarmRules) {
        if (sample.status() == null || !sample.status().online()) return sample;
        var active = runs.activeConfiguredAlarms(sample.deviceId()).stream().map(event -> {
            var snapshot = event.ruleSnapshot();
            return new SystemRealtimeStatusBo.AlarmObject(event.faultCode(),event.winchSlot(),snapshot.objectType(),
                    snapshot.objectCode(),snapshot.objectName(),snapshot.deviceCode(),snapshot.deviceName(),
                    event.content(),event.severity(),snapshot.sensorCode(),snapshot.rule().measurementPointId()!=null);
        }).toList();
        return configuredAlarmRules || !active.isEmpty()
                ? sample.withStatus(sample.status().withConfiguredAlarmObjects(active)) : sample;
    }

    /** 部分故障组更新页面故障状态，保留运行采样时间、质量和测量数据。 */
    private static TelemetrySample withLatestAlarm(TelemetrySample sample, PlcDeviceSnapshotBo alarm,
            boolean configuredAlarmRules) {
        if (alarm == null || !alarm.online() || sample.status() == null || !sample.status().online()) return sample;
        var previous = sample.status();
        var total = RunHistoryTracker.number(alarm, "fault", 1);
        var emergency = alarm.points().stream().filter(p -> "emergency".equals(p.field()) && p.valid()
                && p.value() != null && p.activeValue() != null).findFirst();
        if (total == null && emergency.isEmpty()) return sample;
        var status = previous.systemStatus();
        var codes = new java.util.HashSet<>(previous.activePlcFaultCodes());
        var values = new java.util.LinkedHashMap<>(previous.plcValues());
        String code = previous.faultCode();
        var reported = RunHistoryTracker.number(alarm, "faultCode", 1);
        if (configuredAlarmRules && reported != null) values.put("faultCode", reported);
        if (total != null) {
            values.put("fault", total);
            if (total.signum() == 0) {
                codes.clear();
                if (!configuredAlarmRules) values.remove("faultCode");
                code = "";
                var rawState = values.get("systemState");
                if (status == SystemRealtimeStatusBo.Status.FAULT && rawState != null) {
                    var reportedStatus = SystemRealtimeStatusBo.Status.fromD201(rawState.intValue());
                    if (reportedStatus != null) status = reportedStatus;
                }
            } else if (total.compareTo(java.math.BigDecimal.ONE) == 0) {
                if (status != SystemRealtimeStatusBo.Status.MAINTENANCE) status = SystemRealtimeStatusBo.Status.FAULT;
                if (reported != null && (configuredAlarmRules || PlcFaultDefinition.of(reported.intValue()).mapped())) {
                    code = reported.toPlainString();
                    values.put("faultCode", reported);
                    if (!configuredAlarmRules) codes.add(reported.intValue());
                }
            }
        }
        var merged = new SystemRealtimeStatusBo(status, previous.online(), previous.statusValid()
                || total != null && total.compareTo(java.math.BigDecimal.ONE) == 0,
                emergency.map(p -> p.value().compareTo(p.activeValue()) == 0).orElse(previous.emergencyActive()),
                code, previous.direction(), previous.source(), values, codes);
        return sample.withStatus(merged);
    }

    /** 兼容查询读取本进程中记录的参数写应答状态。 */
    @Override public CleaningSettingsViewBo settings(String deviceId) { return state.settings(deviceId); }
    /** 按原请求编号查找该设备的命令，供兼容接口和同请求重试核对。 */
    @Override public Optional<CleaningCommandStatusBo> operation(String deviceId,String requestId) { return commands.findVisible(deviceId,requestId); }
    /** 按平台生成的命令编号查询，供页面轮询状态。 */
    @Override public Optional<CleaningCommandStatusBo> operationByCommandCode(String deviceId, String commandCode) {
        return commands.findByCommandCode(deviceId, commandCode);
    }
    /** 解析页面公开编号，区分映射未配置和指定系统不存在。 */
    @Override public com.company.project.domain.bo.page.PageSystemBo pageSystem(String systemCode) {
        if (pageSystems.all().isEmpty())
            throw new com.company.project.domain.exception.PageApiException(503, "SYSTEM_MAPPING_NOT_READY", "页面系统公开编号尚未配置");
        return pageSystems.find(systemCode).orElseThrow(() -> new com.company.project.domain.exception.PageApiException(
                404, "SYSTEM_NOT_FOUND", "系统不存在"));
    }
    /** 返回页面系统映射，供上层按访问权限筛选。 */
    @Override public java.util.List<com.company.project.domain.bo.page.PageSystemBo> pageSystems() { return pageSystems.all(); }
    /** 平台配置只在同一请求取得匹配的现场读回后提交新版本。 */
    @Override public synchronized StoredSettingsBo saveStoredSettings(CleaningOperationContext context,long version,CleaningSettingsBo value) {
        return saveStoredSettings(new SettingsUpdateParam(context,version,value));
    }
    @Override public synchronized StoredSettingsBo saveStoredSettings(SettingsUpdateParam request) {
        var receipt = submitStoredSettings(request);
        return statistics.storedSettings(request.context().deviceId()).withReceipt(receipt);
    }
    private CleaningCommandStatusBo submitStoredSettings(SettingsUpdateParam request) {
        if (!statistics.runtimeEnabled()) throw new com.company.project.domain.exception.PageApiException(503,
                "PARAMETER_BASELINE_UNCONFIRMED","运行参数保存服务不可用，请稍后核对");
        var command = operations.updateSettings(request);
        var previous = commands.find(command.deviceId(), command.requestId());
        if (previous.isPresent() && !"SETTINGS_REQUEST_REGISTERED".equals(previous.get().code())) return commands.submit(command);
        String reason=parameterEditBlockedReason(command.deviceId());
        if (reason!=null) return commands.reject(command,"PARAMETER_WINDOW_CLOSED",reason);
        if (previous.isEmpty()) {
            commands.validateSettings(command,request.expectedVersion());
            statistics.saveSettings(command,request.expectedVersion(),request.settings());
        }
        return commands.submit(command);
    }
    @Override public boolean allowsReports(java.time.Instant now,boolean dailyOnly) {
        synchronized (this) {
            if (independentAutoDetail && !independentDetailsRecovered || !feedbackFailures.isEmpty()
                    || !configurationRefreshNeeded.isEmpty()) return false;
        }
        // 统计待办按全站分页。任一设备仍在运行时，暂缓共享数据库上的汇总。
        var systems=pageSystems.all();
        if (systems.isEmpty()) return false;
        for (var system:systems) {
            String id=system.deviceId();
            var definition=devices.activeDevice(id).orElse(null);
            if (definition==null || plcCommunication!=null && (plcCommunication.communicationBlocked(id)
                    || plcCommunication.connection(id).filter(c->!c.online()).isPresent())) return false;
            var round=runs.reportRound(id,now);
            if (round==null) return false;
            var live=devices.snapshot(id).orElse(null);
            if (live==null || !live.online() || !java.util.Objects.equals(live.acquisition().sessionId(),round.session()))
                return false;
            var status=currentRunState(id,live);
            var applied=plcCommunication==null?null:plcCommunication.appliedPolicy(id).orElse(null);
            if (status==null || applied!=null && !java.util.Objects.equals(applied.version(),status.acquisition().policyVersion()))
                return false;
            var policy=applied==null?definition.collectionPolicy():applied.policy();
            if (!ReportIdleWindow.allows(definition,policy,status,round,
                    statistics.runtimeConfiguration(id).get("settingsApplied"),now,dailyOnly)) return false;
        }
        return true;
    }

    private PlcDeviceSnapshotBo currentRunState(String deviceId,PlcDeviceSnapshotBo live) {
        var view=devices.displayGroup(deviceId,PlcReadGroup.RUN_STATE);
        if (view.isPresent()) return view.get().online()?view.get().batch():null;
        var status=runStates.get(deviceId);
        if (live!=null && (live.acquisition().readGroups().contains(PlcReadGroup.RUN_STATE)
                || live.acquisition().group()==PlcAcquisition.Group.LEGACY)
                && (status==null || live.sampledAt().isAfter(status.sampledAt()))) return live;
        return status;
    }

    @Override public Optional<NextStartReading> nextStartTime(String deviceId) {
        var status=currentRunState(deviceId,devices.snapshot(deviceId).orElse(null));
        var current = currentNextStart(deviceId, status, java.time.Instant.now());
        return current.or(() -> scheduleScope(deviceId).flatMap(nextStarts::retained));
    }

    private Optional<String> scheduleScope(String source) {
        return pageSystems.all().stream().filter(system -> source.equals(system.deviceId())).findFirst()
                .map(system -> system.systemCode() + "/" + source);
    }

    private Optional<NextStartReading> currentNextStart(String deviceId, PlcDeviceSnapshotBo status, java.time.Instant now) {
        if (status == null || !status.online()) return Optional.empty();
        var definition = devices.activeDevice(deviceId).orElse(null);
        if (definition == null) return Optional.empty();
        var live = devices.snapshot(deviceId).orElse(null);
        if (live != null && !live.sampledAt().isBefore(status.sampledAt())
                && (!live.online() || !java.util.Objects.equals(live.acquisition().sessionId(), status.acquisition().sessionId())))
            return Optional.empty();
        if (plcCommunication != null && plcCommunication.connection(deviceId).filter(connection -> !connection.online()).isPresent())
            return Optional.empty();
        var applied = plcCommunication == null ? null : plcCommunication.appliedPolicy(deviceId).orElse(null);
        if (applied != null && !java.util.Objects.equals(applied.version(), status.acquisition().policyVersion()))
            return Optional.empty();
        var policy = applied == null ? definition.collectionPolicy() : applied.policy();
        return Optional.ofNullable(ParameterWriteWindow.nextStartTime(definition, policy, status, now));
    }

    /** 保存窗口仅描述现场当前写入条件，设置页可以独立编辑。 */
    @Override public synchronized String parameterEditBlockedReason(String deviceId) {
        if (statistics.runtimeRecovering()) return "现场运行状态正在恢复，请稍后提交";
        var definition=devices.activeDevice(deviceId).orElse(null);
        if (definition==null) return "现场参数写入通道未启用";
        if (plcCommunication!=null && plcCommunication.communicationBlocked(deviceId)) return "正在维护现场通信";
        if (com.company.project.domain.bo.plc.PlcParameterMapping.requiresIntegerLayout(definition)
                && (!com.company.project.domain.bo.plc.PlcParameterMapping.isInteger(definition)
                || !com.company.project.domain.bo.plc.PlcParameterMapping.writable(definition)
                || definition.getConfigurationVersion()==null))
            return "现场新版运行参数点表尚未就绪，请核对发布版本";
        var live=devices.snapshot(deviceId).orElse(null);
        if ((live!=null && !live.online()) || (plcCommunication!=null
                && plcCommunication.connection(deviceId).filter(connection->!connection.online()).isPresent()))
            return "现场控制系统当前离线";
        var legacy=live!=null && live.acquisition().group()==PlcAcquisition.Group.LEGACY?live:null;
        var applied=plcCommunication==null?null:plcCommunication.appliedPolicy(deviceId).orElse(null);
        var policy=applied==null?definition.collectionPolicy():applied.policy();
        var status=runStates.getOrDefault(deviceId,legacy);
        var fault=alarms.getOrDefault(deviceId,legacy);
        if (applied!=null && ((status!=null && !java.util.Objects.equals(status.acquisition().policyVersion(),applied.version()))
                || (fault!=null && !java.util.Objects.equals(fault.acquisition().policyVersion(),applied.version()))))
            return "请等待当前采集版本的现场状态反馈";
        return parameterWindow.blockedReason(definition,policy,status,fault,java.time.Instant.now(),runs.hasActiveRun(deviceId));
    }
    /** 生成本次阈值操作编号，由统计服务校验版本并保存平台阈值和审计。 */
    @Override public StoredThresholdsBo saveStoredThresholds(CleaningOperationContext context,String winchId,long version,
            java.util.List<StoredThresholdsBo.Value> values) {
        var now=java.time.Instant.now();
        var command=new CleaningCommand(java.util.UUID.randomUUID().toString(),context.deviceId(),"save_tension_thresholds",
                java.util.Map.of("winchId",winchId,"expectedVersion",version,"thresholds",values),now,context.requestId(),context.operatorId(),now.plusSeconds(30));
        return statistics.saveThresholds(command,winchId,version,values);
    }
}
