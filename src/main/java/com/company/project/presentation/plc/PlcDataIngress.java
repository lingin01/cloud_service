package com.company.project.presentation.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.AlarmRuleStore;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.SourceStatus;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import com.company.project.service.CleaningStatisticsService;
import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 上层接入任务主动取缓冲并调用表示层；底层驱动/线程中心不依赖业务服务。 */
@Component
public class PlcDataIngress {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(PlcDataIngress.class);
    private final java.util.Map<String,Long> firstValidatedMapping=new java.util.HashMap<>();
    private final PlcAccessProperties properties;
    private final BackgroundWorkerRegistrar workers;
    private final PlcDeviceService devices;
    private final PlcMessageBuffer messages;
    private final PlcDevicePresentation presentation;
    private final java.util.Map<String,Long> dispatchWarning = new java.util.HashMap<>();
    private final Object dispatchLock = new Object();
    private volatile boolean active;
    private volatile boolean policiesLoaded;
    // 仅由专用 I/O 线程读写。未就绪或本轮异常时退回原工作间隔。
    private long ioDelayMs;
    private boolean maintenanceLoaded;
    private final List<SourceStatus> startupStops = new ArrayList<>();
    private long nextMaintenancePoll;
    private long nextReadinessCheck;
    private Map<String, Definition> definitions = Map.of();
    private long nextPolicyLoad;
    private long nextCaptureMappingLookup;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.repository.cleaning.PlcCollectionPolicyStore policies;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.repository.cleaning.PlcPublishedConfigurationStore published;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private CommunicationMaintenanceStore maintenance;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AlarmRuleStore alarmRules;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.repository.device.PageSystemRegistry systems;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private PlcSnapshotJournal journal;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.service.cleaning.FieldPointLogService pointLogs;
    @org.springframework.beans.factory.annotation.Autowired
    private CleaningStatisticsService statistics;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.company.project.service.CleaningService cleaning;
    public PlcDataIngress(PlcAccessProperties properties, BackgroundWorkerRegistrar workers,
            PlcDeviceService devices, PlcMessageBuffer messages, PlcDevicePresentation presentation) {
        this.properties = properties; this.workers = workers; this.devices = devices;
        this.messages = messages; this.presentation = presentation;
    }
    /** 分开调度网络收发和业务接入，任一登记失败时撤销已登记任务。 */
    @PostConstruct public void start() {
        if (!properties.isEnabled()) return;
        if (cleaning != null) devices.setAutomaticRunGuard(cleaning::hasActiveAutomaticRun);
        if (!workers.registerDedicatedPeriodic("plc-device-dispatch", this::dispatchCycle, Duration.ofMillis(50)))
            throw new IllegalStateException("PLC 结果任务重复登记");
        try {
            if (!workers.registerDedicatedAdaptive("plc-device-io", this::readAndPublish, () -> ioDelayMs))
                throw new IllegalStateException("PLC I/O 任务重复登记");
        } catch (RuntimeException failure) {
            workers.unregister("plc-device-dispatch");
            throw failure;
        }
        active = true;
    }
    /** 使用已发布配置分发本批现场数据。 */
    public void dispatchCycle() {
        if (!active) return;
        synchronized (dispatchLock) {
            if (!active) return;
            if (properties.isDatabaseConfiguration()) {
                dispatch("通信维护恢复", this::restoreMaintenance);
                if (maintenanceLoaded) loadDefinitions();
            }
            else loadPolicies();
            dispatchResults();
            dispatch("控制回读", () -> dispatchCritical(Group.CONTROL, 128));
            dispatch("告警", () -> dispatchCritical(Group.ALARM, 128));
            if (cleaning != null) dispatch("运行期限", () -> {
                var now = java.time.Instant.now();
                cleaning.expireRuntimeRuns(now, messages.pendingHistorySources());
            });
            dispatch("有序采集", () -> dispatchSnapshots(128));
            if (properties.isDatabaseConfiguration() && maintenanceLoaded) {
                dispatch("采集就绪", this::refreshReadiness);
                dispatch("通信维护", this::advanceMaintenance);
            }
        }
    }

    private void restoreMaintenance() {
        if (maintenanceLoaded) return;
        if (maintenance != null) startupStops.addAll(devices.restoreMaintenance(maintenance::trackedSources));
        maintenanceLoaded = true;
    }

    private void resumeStartupStops() {
        var pending = startupStops.iterator();
        while (pending.hasNext()) {
            var previous = pending.next();
            String code = previous.sourceCode();
            if (!definitions.containsKey(code)) continue;
            dispatch("启动恢复通信 " + code, () -> {
                var current = devices.finishMaintenance(code, () -> maintenance.resumeAfterRestart(previous));
                // 旧停发可能仍在等待在途命令完成。新请求号表示已开始恢复，或操作员已有更新的决定。
                if (!previous.status().requestId().equals(current.requestId())
                        || current.state() == CommunicationMaintenanceStore.State.RUNNING) pending.remove();
            });
        }
    }

    private void refreshReadiness() {
        long now = System.nanoTime();
        if (nextReadinessCheck != 0 && now - nextReadinessCheck < 0) return;
        nextReadinessCheck = now + Duration.ofMillis(250).toNanos();
        Map<String, Long> ready = new LinkedHashMap<>();
        definitions.forEach((source, definition) -> {
            Long version = definition.device().getConfigurationVersion();
            if (version != null && (alarmRules == null || alarmRules.communicationReady(source, version))
                    && (cleaning == null || cleaning.prepareAlarmState(source))) ready.put(source, version);
        });
        devices.publishReadyMappings(ready);
    }

    private void advanceMaintenance() {
        if (maintenance == null || !devices.maintenanceInProgress()) return;
        long now = System.nanoTime();
        if (nextMaintenancePoll != 0 && now - nextMaintenancePoll < 0) return;
        nextMaintenancePoll = now + Duration.ofMillis(250).toNanos();
        for (var source : maintenance.trackedSources()) {
            String code = source.sourceCode();
            switch (source.status().state()) {
                case STOPPING -> {
                    boolean activeRun = cleaning != null && cleaning.hasActiveAutomaticRun(code);
                    if (!activeRun && (!devices.maintenanceDrained(code)
                            || cleaning != null && cleaning.hasPendingAlarmWrites(code))) continue;
                    if (!activeRun && cleaning != null) cleaning.finishInterruptedManualWork(code);
                    devices.finishMaintenance(code, () -> maintenance.complete(source, activeRun, null));
                }
                case RESUMING -> {
                    Long adopted = devices.appliedMappingVersion(code).orElse(null);
                    if (!devices.mappingReady(code, adopted)) continue;
                    devices.finishMaintenance(code, () -> maintenance.complete(source, false, adopted));
                }
                default -> { }
            }
        }
    }
    private void dispatch(String lane,Runnable work) {
        try {
            work.run();
        } catch (RuntimeException failure) {
            long now=System.nanoTime();
            Long last=dispatchWarning.get(lane);
            if (last==null || now-last>=Duration.ofSeconds(10).toNanos()) {
                dispatchWarning.put(lane,now);
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("PLC {}分发暂未完成，将保留原批次重试",lane,failure);
            }
        }
    }

    private void loadDefinitions() {
        if (published == null || nextPolicyLoad != 0 && System.nanoTime() - nextPolicyLoad < 0) return;
        nextPolicyLoad = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        try {
            var publishedSources = published.active();
            if (systems != null) systems.refresh(published.topology());
            var loaded = new LinkedHashMap<String, Definition>();
            for (var entry : publishedSources.entrySet()) {
                String source = entry.getKey();
                var next = entry.getValue();
                var previous = definitions.get(source);
                if (previous==null || !java.util.Objects.equals(previous.device().getConfigurationVersion(),next.device().getConfigurationVersion()))
                    log.info("来源已读取正式点表，来源 {}，映射版本 {}",source,next.device().getConfigurationVersion());
                if (statistics.runtimeEnabled() && (previous == null || !java.util.Objects.equals(
                        previous.device().getConfigurationVersion(), next.device().getConfigurationVersion()))) {
                    try {
                        // 网络线程可在发布后立即取得首批原码；先装载该来源的运行参数和拉力展示规则。
                        statistics.refreshRuntimeConfiguration(source);
                    } catch (RuntimeException unavailable) {
                        // 配置服务记录失败。下次扫描重试该版本，其他来源仍正常发布。
                        if (previous != null) loaded.put(source, previous);
                        continue;
                    }
                }
                loaded.put(source, next);
            }
            devices.publishDefinitions(loaded);
            definitions = loaded;
            policiesLoaded = true;
            resumeStartupStops();
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("读取数据库 PLC 发布配置失败，保留上次已应用的配置", unavailable);
        }
    }

    private void loadPolicies() {
        if (policiesLoaded || policies == null || statistics == null || !statistics.runtimeEnabled()
                || System.nanoTime() - nextPolicyLoad < 0 && nextPolicyLoad != 0) return;
        nextPolicyLoad = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        try {
            for (var source : properties.getDevices()) {
                if (source.isEnabled()) policies.current(source.getId()).ifPresent(policy ->
                        devices.publishPolicy(source.getId(), policy.policy(), policy.version()));
            }
            policiesLoaded = true;
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("已发布的 PLC 采集策略暂未读取，将重试", unavailable);
        }
    }
    /** 实时发布只做内存换算，历史写入和命令回读由分发任务处理。 */
    private volatile long dispatchProgress=System.nanoTime();
    private volatile String historyStage="等待历史分发";
    private long nextStallReport;
    private void checkDispatchProgress() {
        long now=System.nanoTime();
        if (now-dispatchProgress<Duration.ofSeconds(30).toNanos() || now-nextStallReport<0
                || !messages.hasOrderedSnapshots()) return;
        nextStallReport=now+Duration.ofSeconds(30).toNanos();
        log.error("PLC历史超过30秒没有确认进展，当前阶段={} 待处理来源={}，请检查分发线程及磁盘，实时轮询继续",
                historyStage,messages.pendingHistorySources());
    }

    private void readAndPublish() {
        ioDelayMs = properties.getWorkerIntervalMs();
        if (!active) return;
        if (!policiesLoaded && (properties.isDatabaseConfiguration()
                || policies != null && statistics != null && statistics.runtimeEnabled())) return;
        devices.runCycle(true);
        checkDispatchProgress();
        messages.takeSnapshots().forEach(snapshot -> {
            if (currentMapping(snapshot.payload())) presentation.onRealtimeSnapshot(snapshot.payload());
        });
        ioDelayMs = devices.nextIoDelayMs();
    }
    private boolean currentMapping(com.company.project.dto.plc.PlcReadSnapshotDto snapshot) {
        Long captured=snapshot.acquisition().mappingVersion();
        // 已到达的离线边沿及目标命令回读仍有各自的业务身份。
        if (captured==null || !snapshot.online() || snapshot.acquisition().requestId()!=null) return true;
        var current=properties.activeDevice(snapshot.deviceId()).map(PlcAccessProperties.Device::getConfigurationVersion);
        return current.isEmpty() || current.get().equals(captured);
    }

    private void dispatchResults() {
        for (var next : messages.pendingResults()) dispatch("操作结果", () -> {
            presentation.onWriteResult(next.payload());
            messages.completeResult(next.messageId());
        });
    }
    private void dispatchCritical(Group group, int maximum) {
        for (int i = 0; i < maximum; i++) {
            var next = messages.peekCritical(group);
            if (next == null) return;
            if (!next.payload().eventOnly() && currentMapping(next.payload())) presentation.onSnapshot(next.payload());
            if (pointLogs != null) pointLogs.offerCritical(next.payload());
            if (journal != null) journal.record(next.payload());
            messages.completeCritical(group, next.messageId());
        }
    }
    private boolean ensureCaptureMapping(com.company.project.dto.plc.PlcReadSnapshotDto batch) {
        String source = batch.deviceId();
        Long version = batch.acquisition().mappingVersion();
        if (version == null || properties.captureMapping(source, version).isPresent()) {
            nextCaptureMappingLookup = 0;
            return true;
        }
        long now = System.nanoTime();
        if (published == null || !properties.isDatabaseConfiguration()
                || nextCaptureMappingLookup != 0 && now - nextCaptureMappingLookup < 0) return false;
        nextCaptureMappingLookup = now + Duration.ofSeconds(5).toNanos();
        var recovered = published.capturedMapping(source, version);
        recovered.ifPresent(mapping -> properties.retainCaptureMapping(source, mapping));
        if (recovered.isEmpty()) return false;
        nextCaptureMappingLookup = 0;
        return true;
    }
    /** 上层处理完成后再确认采集批次，保留运行边沿和采样先后。 */
    private void dispatchSnapshots(int maximum) {
        for (int index = 0; index < maximum; index++) {
            historyStage="读取历史队首";
            var snapshot = messages.peekOrderedSnapshot();
            if (snapshot == null) {
                if (!messages.hasOrderedSnapshots()) dispatchProgress=System.nanoTime();
                historyStage="等待读取已落盘队首";
                break;
            }
            var batch=snapshot.payload();
            String identity=batch.deviceId()+"/"+batch.acquisition().sessionId()+"/"+batch.sequence();
            historyStage="匹配采集点表 "+identity;
            boolean persistent = messages.hasPersistentHistory();
            if (persistent && !ensureCaptureMapping(batch))
                throw new IllegalStateException("缺少采集时点表，保留历史队首 " + batch.deviceId() + "/"
                        + batch.acquisition().sessionId() + "/" + batch.sequence());
            String stage=historyStage="登记分发位置 "+identity;
            try {
                boolean track=persistent && pointLogs!=null && historyReadyForReceipt();
                messages.beginSnapshot(snapshot.messageId());
                stage=historyStage="点位日志 "+identity;
                if (pointLogs != null) pointLogs.observe(batch);
                stage=historyStage="运行识别和明细暂存 "+identity;
                if (persistent || currentMapping(batch) || !batch.acquisition().stateOnly()
                        && properties.captureMapping(batch.deviceId(),batch.acquisition().mappingVersion()).isPresent())
                    presentation.onSnapshot(batch);
                stage=historyStage="首批测量核验 "+identity;
                recordFirstValidatedMeasurement(batch);
                stage=historyStage="采集日志 "+identity;
                if(journal!=null)journal.record(snapshot.payload());
                stage=historyStage="确认出队 "+identity;
                if(track && historyReadyForReceipt())messages.completeProcessedSnapshot(snapshot.messageId());
                else messages.completeSnapshot(snapshot.messageId());
                dispatchProgress=System.nanoTime();
                historyStage="等待下一次分发调度";
            } catch(RuntimeException failure) {
                throw new IllegalStateException("PLC历史分发失败，阶段="+stage+" 来源="+batch.deviceId()
                        +" 会话="+batch.acquisition().sessionId()+" 序号="+batch.sequence()+" 时间="+batch.sampledAt(),failure);
            }
        }
    }

    private boolean historyReadyForReceipt(){
        try { return statistics!=null && statistics.runtimeEnabled() && !statistics.runtimeRecovering(); }
        catch(RuntimeException unavailable){return false;} // optional evidence must never block dispatch
    }

    private void recordFirstValidatedMeasurement(com.company.project.dto.plc.PlcReadSnapshotDto batch) {
        var version=batch.acquisition().mappingVersion();
        if (version==null || !batch.online() || batch.acquisition().sessionId()==null || !currentMapping(batch)
                || !batch.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED)
                || java.util.Objects.equals(firstValidatedMapping.get(batch.deviceId()),version)) return;
        var definition=properties.captureMapping(batch.deviceId(),version).orElse(null);
        if (definition==null) return;
        var encoders=definition.getPoints().stream().filter(p->p.isEnabled() && "encoderCount".equals(p.getField())).toList();
        if (encoders.isEmpty() || !encoders.stream().allMatch(point->batch.points().stream().anyMatch(value->
                point.getId().equals(value.pointId()) && value.valid() && value.rawValue()!=null && value.rawValue().signum()!=0
                        && value.observedAt()!=null && !value.observedAt().isAfter(batch.sampledAt())
                        && Duration.between(value.observedAt(),batch.sampledAt()).compareTo(Duration.ofSeconds(5))<=0))) return;
        firstValidatedMapping.put(batch.deviceId(),version);
        log.info("来源已采用点表并取得首批有效编码器，来源 {}，映射版本 {}，策略版本 {}，会话 {}，序号 {}，采集时间 {}",
                batch.deviceId(),version,batch.acquisition().policyVersion(),batch.acquisition().sessionId(),batch.sequence(),batch.sampledAt());
    }
    @PreDestroy public void stop() {
        active = false;
        messages.stopAccepting();
        devices.shutdown();
        workers.unregister("plc-device-io");
        workers.unregister("plc-device-dispatch");
        synchronized (dispatchLock) {
            devices.cancelQueuedOperations();
            // 工作者停止后处理已收到的写结果与全部有序采集，不能漏掉最后的M106边沿。
            dispatchResults();
            dispatch("控制回读", () -> dispatchCritical(Group.CONTROL,512));
            dispatch("告警", () -> dispatchCritical(Group.ALARM,512));
            // 持久化队列由落盘任务收尾，重启时仍由唯一的分发任务接续。
            if (!messages.hasPersistentHistory()) dispatch("有序采集", () -> dispatchSnapshots(4096));
        }
    }
}
