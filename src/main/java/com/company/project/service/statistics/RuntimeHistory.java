package com.company.project.service.statistics;
import com.company.project.infrastructure.logging.MaintenanceLog;
import com.company.project.infrastructure.logging.RepeatedFailureLog;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.SystemWorkObservation;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.info.buffer.cleaning.OrdinaryWriteBuffer;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.repository.cleaning.ForceDataQueries;
import java.time.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 统计模块私有的历史保存/查询协作对象，保留DAO事务代理边界。 */
final class RuntimeHistory {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(RuntimeHistory.class);
    private final RepeatedFailureLog auditFailures = new RepeatedFailureLog(log,"历史审计");
    private final RepeatedFailureLog writeFailures = new RepeatedFailureLog(log,"历史写入");
    private final RuntimeHistoryDao dao;
    private final DurableHistoryInbox inbox;
    private final java.util.concurrent.ArrayBlockingQueue<Write> criticalWrites =
            new java.util.concurrent.ArrayBlockingQueue<>(512);
    private final java.util.concurrent.ArrayBlockingQueue<Write> alarmWrites =
            new java.util.concurrent.ArrayBlockingQueue<>(256);
    private final java.util.concurrent.ArrayBlockingQueue<LegacyWork> workObservations =
            new java.util.concurrent.ArrayBlockingQueue<>(4096);
    private final Map<String,SystemWorkObservation> lastWorkQueued = new HashMap<>();
    private final Map<String,Long> workCutovers = new ConcurrentHashMap<>();
    private record LegacyWork(SystemWorkObservation observation, boolean latched) { }
    private final OrdinaryWriteBuffer ordinary;
    private final PeriodStatistics periods;
    private final HistoryMaintenance maintenance;
    private Instant criticalRetryAt=Instant.MIN;
    private int lockRetrySeconds=2;
    private final ExportJobs exports;
    private final com.company.project.info.buffer.plc.PlcMessageBuffer messages;
    private final com.company.project.repository.device.PageSystemRegistry systems;
    private final Map<String,TelemetrySample> restored=new ConcurrentHashMap<>();
    private final Map<String,Map<String,LastMeasuredHeight>> historicalHeights=new ConcurrentHashMap<>();
    private final Map<String,Instant> heightRetryAt=new ConcurrentHashMap<>();
    private final Map<String,RuntimeConfiguration> configurations=new ConcurrentHashMap<>();
    private record RuntimeConfiguration(Map<String,Object> values, RuntimeProcessingConfiguration.Applied processing,
                                        Instant retryAt) { }
    private final Map<String,List<Event>> activeEvents=new ConcurrentHashMap<>();
    private volatile boolean ready;
    private final Object auditLock = new Object();
    private Path auditCursor;
    private final Map<Path,AuditRetry> retryAuditAt = new HashMap<>();
    private final NavigableSet<AuditRetry> auditRetries = new TreeSet<>(Comparator
            .comparing(AuditRetry::dueAt).thenComparing(AuditRetry::path));
    private record AuditRetry(Path path,Instant dueAt) {}
    private boolean preferAuditRetry = true;
    private Instant nextAuditReport = Instant.EPOCH;
    private final Map<String,NavigableSet<Path>> blockedAuditRequests = new HashMap<>();
    private final Set<Path> loggedEncoderAudits = new HashSet<>();
    private final Set<BatchKey> ordinaryHandled = new HashSet<>();
    private record BatchKey(String session,String source,long sequence) {}
    private long lastDropLogTotal;
    private Instant nextDropLog = Instant.EPOCH;
    RuntimeHistory(RuntimeHistoryDao dao,DurableHistoryInbox inbox,com.company.project.info.buffer.plc.PlcMessageBuffer messages,
                   com.company.project.repository.device.PageSystemRegistry systems,String exportDirectory) {
        this(dao, inbox, messages, systems, exportDirectory, null, new OrdinaryWriteBuffer());
    }
    RuntimeHistory(RuntimeHistoryDao dao, DurableHistoryInbox inbox, com.company.project.info.buffer.plc.PlcMessageBuffer messages,
                   com.company.project.repository.device.PageSystemRegistry systems, String exportDirectory, ForceDataQueries forceData, OrdinaryWriteBuffer ordinary) {
        this.dao=dao;this.inbox=inbox;this.ordinary=ordinary;this.messages=messages;this.systems=systems;periods=new PeriodStatistics(dao);
        maintenance=new HistoryMaintenance(dao,periods,Clock.systemUTC());
        exports=new ExportJobs(dao,systems,exportDirectory,forceData,()->pressure.writesHealthy() && maintenanceAvailable());
    }
    /** 加载现场和历史读取所需视图，审计文件由独立任务处理。 */
    void initialize() {
        dao.prepare();
        systems.refresh(dao.readConfiguredTopology());
        for(String device:dao.deviceIds()) {
            dao.lastState(device).filter(s -> device.equals(s.deviceId())).ifPresent(s->{
                restored.put(device,s);
                historicalHeights.put(device,LastMeasuredHeight.fromStoredSnapshot(s));
            });
            heightRetryAt.put(device,Instant.EPOCH);
            try { refreshConfiguration(device); }
            catch (RuntimeException unavailable) { /* 运行配置在后台重新加载。 */ }
            activeEvents.put(device,dao.activeEvents(device));
        }
        exports.initialize();
        ready=true;
        long pending=inbox.pendingCount();
        if (pending>0) log.info("运行配置已就绪，后台将补写 {} 份操作审计",pending);
    }
    boolean recovering() { return !ready; }
    private final java.util.concurrent.atomic.AtomicLong submitted=new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong committed=new java.util.concurrent.atomic.AtomicLong();
    String archiveEvidence(){return inbox.archiveCounts()+"，内存任务提交 "+committed.get()+"/"+submitted.get();}
    boolean settledForArchive() {
        // Consumers remove tasks only after the DAO returns successfully. Dropped work cannot be certified.
        if(!ready || !criticalWrites.isEmpty() || !alarmWrites.isEmpty() || !workObservations.isEmpty()
                || !inbox.settledForArchive() || committed.get()!=submitted.get())return false;
        synchronized(ordinaryHandled){if(!ordinaryHandled.isEmpty())return false;}
        var status=ordinary.status();
        return status.first()==0 && status.second()==0 && status.third()==0 && status.bySource().isEmpty();
    }
    boolean hasPendingAlarmWrites(String source) {
        return alarmWrites.stream().anyMatch(write -> source.equals(write.deviceId()))
                || criticalWrites.stream().anyMatch(write -> source.equals(write.deviceId())&&!write.events().isEmpty());
    }

    // 编码器变化和显示检查点从历史线程进入已有磁盘队列。提交成功后才确认文件。
    private static boolean encoderWrite(Write write) {
        return write.command()==null && write.run()==null && write.frame()==null && write.additionalFrames().isEmpty()
                && (write.latest()!=null && write.captureId()!=null && write.captureId().endsWith("-display")
                    || !write.events().isEmpty() && write.events().stream().allMatch(e->"ENCODER".equals(e.sourceKind())));
    }

    void accept(Write write) {
        if (encoderWrite(write)) {
            inbox.appendBounded(write,4096);
            return;
        }
        if (write.additionalFrames().stream().flatMap(frame->frame.detailPoints().values().stream()).anyMatch(point ->
                com.company.project.domain.bo.telemetry.RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(point.ruleVersion()))) {
            inbox.appendBounded(write,4096);
            return;
        }
        if (write.command() != null || write.detailWork() || write.roundEvidence() != null) {
            inbox.append(write);
            return;
        }
        if (write.frame() == null || write.frame().recordCode() != null) {
            offerCritical(write);
            return;
        }
        var identity = new BatchKey(write.captureId(),write.deviceId(),write.sequence());
        synchronized (ordinaryHandled) {
            if (!ordinaryHandled.contains(identity)) {
                ordinary.offerMeasurement(new Write(write.captureId(),write.deviceId(),write.sequence(),
                        write.observedAt(),null,null,write.frame(),List.of()));
                submitted.incrementAndGet();
                ordinaryHandled.add(identity);
            }
            if (write.run() != null || write.latest() != null || !write.events().isEmpty()
                    || !write.additionalFrames().isEmpty())
                offerCritical(new Write(write.captureId(),write.deviceId(),write.sequence(),write.observedAt(),
                        write.latest(),write.run(),null,write.events(),null,null,false,write.additionalFrames())
                        .withMeasuredHeights(write.measuredHeights()));
            ordinaryHandled.remove(identity);
        }
    }

    private void offerCritical(Write write) {
        var queue = write.latest() == null && write.run() == null && write.frame() == null && !write.events().isEmpty()
                ? alarmWrites : criticalWrites;
        if (!queue.offer(write)) throw new IllegalStateException("关键历史待写队列已满，生产侧保留原任务");
        submitted.incrementAndGet();
    }

    void acceptWork(SystemWorkObservation observation, boolean latchedLegacy) {
        synchronized (lastWorkQueued) {
            var previous = lastWorkQueued.get(observation.source());
            if (previous != null && !observation.follows(previous)) return;
            if (!workObservations.offer(new LegacyWork(observation,latchedLegacy)))
                throw new IllegalStateException("整机计时队列已满，保留采集批次重试");
            submitted.incrementAndGet();
            lastWorkQueued.put(observation.source(),observation);
        }
    }

    private void persistWork() {
        for (int index = 0; index < 128; index++) {
            var legacy = workObservations.peek();
            if (legacy == null) return;
            if (legacy.latched()) dao.saveSystemWork(legacy.observation(),true);
            else dao.saveSystemWork(legacy.observation());
            committed.incrementAndGet();
            workObservations.remove();
        }
    }

    long workTimingCutoverMs(String source) {
        return workCutovers.computeIfAbsent(source,dao::workTimingCutoverMs);
    }

    /** 手动段结束先刷盘，待正式累计事务完成后才确认消费。 */
    void enqueueManualWork(WorkTiming.Manual work) {
        if (work.intervals().isEmpty()) return;
        long end = work.intervals().get(work.intervals().size()-1).endMs();
        inbox.append(new Write(work.segmentKey(),work.source(),1,Instant.ofEpochMilli(end),null,null,null,
                List.of(),null,null,false,List.of(),work));
    }

    /** 各写入通道独立推进，失败时保留原队首。 */
    void persistenceCycle() { persistenceCycle(false); }
    synchronized void persistenceCycle(boolean closing) {
        if (closing) {
            drainBeforeShutdown();
            return;
        }
        pressure.startWrite();
        try { persistBatch(false); }
        finally { pressure.finishWrite(); }
        reportDroppedWrites();
    }

    private void persistBatch(boolean closing) {
        attempt("整机工作时长", this::persistWork);
        attempt("告警", () -> persistMemory(alarmWrites,40));
        persistCritical(closing);
        attempt("独立拉力", () -> ordinary.writeMeasurements(40,write->{dao.saveIndependentMeasurement(write);committed.incrementAndGet();}));
        if (writeFailures.active() && pendingWrites()==0) writeFailures.drained();
    }

    // 在批次之间检查时间。单个 JDBC 调用仍受数据库的事务及锁超时约束。
    private void drainBeforeShutdown() {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
            if (pendingWrites() == 0) return;
            long before = committed.get();
            persistBatch(true);
            if (committed.get() == before) break;
        }
        if (pendingWrites() > 0)
            log.error("停机仍有历史未提交，关键历史 {}，告警 {}，工时 {}，独立拉力 {}，请核对源记录后再切换",
                    criticalWrites.size(), alarmWrites.size(), workObservations.size(), ordinary.pendingMeasurements());
    }

    private int pendingWrites() {
        return criticalWrites.size() + alarmWrites.size() + workObservations.size() + ordinary.pendingMeasurements();
    }

    private void reportDroppedWrites() {
        if (!Instant.now().isBefore(nextDropLog)) {
            var status=ordinary.status();
            long changes=status.bySource().values().stream().mapToLong(drop->drop.measurementBatches()+drop.pointLogs()).sum();
            if (changes!=lastDropLogTotal) {
                log.warn("本次启动普通写库丢弃统计，起点 {}，共 {} 条，各来源 {}",
                        status.startedAt(),status.totalRows(),status.bySource());
                lastDropLogTotal=changes;
                nextDropLog=Instant.now().plusSeconds(30);
            }
        }
    }

    private void persistCritical(boolean closing) {
        if (!closing && Instant.now().isBefore(criticalRetryAt) && criticalWrites.remainingCapacity()>128) return;
        try {
            persistMemory(criticalWrites,40);
            criticalRetryAt=Instant.MIN;
            lockRetrySeconds=2;
        } catch (RuntimeException failure) {
            maintenance.requestCleanup();
            // 只延迟发生锁冲突的历史队列。临近满队列或退出时优先尝试写入。
            if (failure instanceof org.springframework.dao.PessimisticLockingFailureException) {
                criticalRetryAt=Instant.now().plusSeconds(lockRetrySeconds);
                lockRetrySeconds=Math.min(15,lockRetrySeconds*2);
                if (writeFailures.first(Instant.now(),"运行和现场证据等待锁",failure)) {
                    MaintenanceLog.PIPE.warn("等待数据库锁，保留队首，待处理 {} 项",criticalWrites.size());
                    log.warn("历史运行和现场证据等待数据库锁，保留队首 pending={} retryAt={}",
                            criticalWrites.size(),criticalRetryAt,failure);
                }
            } else if (writeFailures.first(Instant.now(),"运行和现场证据",failure)) log.warn("历史运行和现场证据暂未提交，将保留未完成任务重试",failure);
        }
    }

    private void attempt(String lane,Runnable work) {
        try { work.run(); }
        catch (RuntimeException failure) { if (writeFailures.first(Instant.now(),lane,failure)) log.warn("历史{}暂未提交，将保留未完成任务重试", lane, failure); }
    }

    /** 每轮扫描有限数量。源于同一请求的多份文件等待最早失败项，其他请求继续入库。 */
    void auditCycle() { auditCycle(Instant.now()); }

    void auditCycle(Instant now) {
        synchronized (auditLock) {
            replayAudits(now);
        }
    }

    private void replayAudits(Instant now) {
        long pendingCount = inbox.pendingCount();
        int retries = 0;
        int fresh = 0;
        boolean reachedTail = false;
        for (int i=0;i<Math.min(128,pendingCount);i++) {
            var retry = auditRetries.isEmpty() ? null : auditRetries.first();
            boolean due = retry != null && !now.isBefore(retry.dueAt());
            Path path;
            if (due && (preferAuditRetry || reachedTail)) {
                path = auditRetries.pollFirst().path();
                retryAuditAt.remove(path);
                retries++;
                preferAuditRetry = false;
            } else {
                if (reachedTail) break;
                var next = inbox.nextAfter(auditCursor);
                if (next.isEmpty()) {
                    auditCursor = null;
                    reachedTail = true;
                    if (due) i--;
                    continue;
                }
                path = next.get();
                auditCursor = path;
                preferAuditRetry = true;
                if (retryAuditAt.containsKey(path)) continue;
                fresh++;
            }
            String request=null;
            String source="待写文件";
            try {
                var pending=inbox.read(path);
                var write=pending.value();
                source=write.deviceId();
                if (write.roundEvidence() != null || encoderWrite(write)) {
                    // 此处是待写文件的后台消费线程。直接使用已有滚动日志，避免关闭服务时丢失第二条内存队列的尾项。
                    // 数据库失败保留文件，本进程重试不重复刷日志。跨进程可按事件编号核对。
                    if (!write.events().isEmpty() && loggedEncoderAudits.add(path)) for (var event:write.events()) {
                        if ("ENCODER".equals(event.sourceKind()) && !MaintenanceLog.encoderObservation(event))
                            log.warn("编码器状态 来源={} 轮次={} 序号={} {}",write.deviceId(),event.recordCode(),write.sequence(),event.content());
                    }
                    dao.save(write);
                    inbox.acknowledge(pending);
                    loggedEncoderAudits.remove(path);
                    continue;
                }
                if (write.detailWork()) {
                    dao.commitDetailWrite(write);
                    if (write.run()!=null) log.info("运行阶段写入已返回，来源 {}，轮次 {}，阶段 {}，结果 {}",
                            write.deviceId(),write.run().recordCode(),write.run().endReason(),write.run().result());
                    inbox.acknowledge(pending);
                    continue;
                }
                if (write.manualWork() != null) {
                    dao.settleManualWork(write.manualWork());
                    inbox.acknowledge(pending);
                    continue;
                }
                if (write.command()==null || write.command().requestId()==null || write.command().requestId().isBlank())
                    throw new IllegalArgumentException("待写文件缺少操作请求身份");
                request=write.command().requestId();
                var blocked=blockedAuditRequests.get(request);
                if (blocked!=null && blocked.first().compareTo(path)<0) {
                    blocked.add(path);
                    deferAudit(path,now.plusSeconds(5));
                    continue;
                }
                dao.save(write);
                inbox.acknowledge(pending);
                if (write.transportAcknowledgement()) messages.auditCommitted(request);
                if (blocked!=null) {
                    blocked.remove(path);
                    if (blocked.isEmpty()) blockedAuditRequests.remove(request);
                }
            } catch (RuntimeException failure) {
                if (request!=null) blockedAuditRequests.computeIfAbsent(request,key->new TreeSet<>()).add(path);
                deferAudit(path,now.plusSeconds(5));
                if (auditFailures.first(now,source,failure))
                    log.warn("Audit retry scheduled file={} request={} source={}",path.getFileName(),request,source,failure);
            }
        }
        long remaining=inbox.pendingCount();
        if (remaining==0 && retryAuditAt.isEmpty()) {
            auditFailures.drained();
        } else if (!now.isBefore(nextAuditReport)) {
            nextAuditReport=now.plusSeconds(30);
            long oldestSeconds=inbox.nextAfter(null).map(path->{
                try {
                    return Math.max(0,Duration.between(java.nio.file.Files.getLastModifiedTime(path).toInstant(),now).toSeconds());
                } catch (java.io.IOException unavailable) {
                    return -1L;
                }
            }).orElse(0L);
            // 新到的小批量任务属正常流转。保留重试、延迟、积压、队首超时及时间无法核实的提示。
            if (remaining>=32 || retries>0 || !retryAuditAt.isEmpty() || oldestSeconds>=5 || oldestSeconds<0)
                log.info("Audit pending={}, retried={}, fresh={}, delayed={}, oldestSeconds={}",
                        remaining,retries,fresh,retryAuditAt.size(),oldestSeconds);
        }
    }

    private void deferAudit(Path path,Instant dueAt) {
        var retry = new AuditRetry(path,dueAt);
        var previous = retryAuditAt.put(path,retry);
        if (previous != null) auditRetries.remove(previous);
        auditRetries.add(retry);
    }

    private void persistMemory(java.util.concurrent.ArrayBlockingQueue<Write> queue,int maximum) {
        for (int i=0;i<maximum;i++) {
            var write=queue.peek();
            if (write==null) return;
            if (write.run() == null) dao.save(write);
            else {
                dao.stageFinishedRun(write);
                dao.confirmFinishedRun(write);
            }
            committed.incrementAndGet();
            queue.remove();
            if (write.run()!=null) log.info("运行阶段写入已返回，来源 {}，轮次 {}，阶段 {}，结果 {}",
                    write.deviceId(),write.run().recordCode(),write.run().endReason(),write.run().result());
        }
    }

    // 不让统计、旧记录维护和大导出同时占用磁盘。采集与提交线程从不等待这个标记。
    private final ExportPressure pressure = new ExportPressure();
    private final java.util.concurrent.atomic.AtomicBoolean maintenanceBusy = new java.util.concurrent.atomic.AtomicBoolean();

    private boolean maintenanceAvailable() {
        return ready && pendingWrites()==0 && !inbox.hasPendingReportWrites();
    }

    private void runMaintenance(Runnable job) {
        if (!maintenanceBusy.compareAndSet(false,true)) return;
        try {
            if (maintenanceAvailable()) job.run();
        } finally {
            maintenanceBusy.set(false);
        }
    }

    void periodCycle(com.company.project.service.CleaningStatisticsService.ReportWindow window) {
        runMaintenance(()->{
            maintenance.cleanup();
            if (maintenanceAvailable())
                maintenance.statistics((now,dailyOnly)->maintenanceAvailable() && window.allows(now,dailyOnly));
        });
    }
    void exportCycle() {
        if (pressure.canClaim()) runMaintenance(()->maintenance.exports(exports::cycle));
    }
    ExportAccess exports(com.company.project.domain.param.cleaning.CleaningOperationContext context) { return exports.access(context); }
    void close() {try{exports.close();}catch(java.io.IOException failure){throw new IllegalStateException(failure);} }
    Optional<TelemetrySample> restored(String device) { return Optional.ofNullable(restored.get(device)); }
    Map<String,LastMeasuredHeight> restoredHeights(String device) { return historicalHeights.getOrDefault(device,Map.of()); }

    /** 独立后台任务每次处理一个已登记来源。首页和 PLC 线程仅读内存。 */
    void recoverHeightCycle() { recoverHeightCycle(Instant.now()); }
    void recoverHeightCycle(Instant now) {
        if (!ready) return;
        heightRetryAt.entrySet().stream().filter(e -> !now.isBefore(e.getValue()))
                .min(Map.Entry.comparingByValue()).ifPresent(e -> loadHistoricalHeights(e.getKey(),now));
    }

    private void loadHistoricalHeights(String source,Instant now) {
        try {
            // DAO 已核对新逐轴时间及旧归档。启动快照的近似整帧时间只在恢复完成前使用。
            historicalHeights.put(source,Map.copyOf(dao.lastMeasuredHeights(source)));
            heightRetryAt.remove(source);
        } catch (RuntimeException failure) {
            if (Instant.EPOCH.equals(heightRetryAt.put(source,now.plusSeconds(30))))
                log.warn("来源 {} 的历史高度暂时无法恢复，将在后台重试",source,failure);
        }
    }
    List<Event> activeEvents(String device) { return activeEvents.getOrDefault(device,List.of()); }
    Map<String,Object> configuration(String device) {
        var current = configurations.get(device);
        return current == null ? Map.of() : current.values();
    }

    RuntimeProcessingConfiguration.Status processingSettingsApplication(String device) {
        var current = configurations.get(device);
        return current == null ? new RuntimeProcessingConfiguration.Status(null, false)
                : new RuntimeProcessingConfiguration.Status(current.processing(), current.retryAt() != null);
    }

    void retryConfigurations() {
        var now = Instant.now();
        configurations.forEach((device, previous) -> {
            if (previous.retryAt() != null && !previous.retryAt().isAfter(now)) {
                try { refreshConfiguration(device); }
                catch (RuntimeException unavailable) { /* 保留上一份已应用设置及下一次重试时间。 */ }
            }
        });
    }

    /** 将标定配置、平台保存版本和现场生效版本合并为只读快照。 */
    void refreshConfiguration(String device) {
        synchronized (configurations) {
            var previous = configurations.get(device);
            var applied = previous == null ? null : previous.processing();
            try {
                workTimingCutoverMs(device);
                Map<String,Object> snapshot=new LinkedHashMap<>(dao.configuration(device));
                var processing=RuntimeProcessingConfiguration.fromRuntime(snapshot);
                long revision=snapshot.get("processingSettingsRevision") instanceof Number value ? value.longValue() : 0;
                if (applied != null && revision < applied.version()) return;
                var saved=dao.settings(device);
                snapshot.put("settingsSavedVersion",saved.savedVersion());
                if(saved.saved()!=null)snapshot.put("settingsSaved",saved.saved());
                if(saved.appliedVersion()!=null)snapshot.put("settingsAppliedVersion",saved.appliedVersion());
                if(saved.applied()!=null && saved.applied().hasCoreValues()) snapshot.put("settingsApplied",saved.applied());
                var effective=Map.copyOf(snapshot);
                if (applied == null || applied.version() != revision || !applied.values().equals(processing))
                    applied=new RuntimeProcessingConfiguration.Applied(revision,Instant.now(),processing);
                configurations.put(device,new RuntimeConfiguration(effective,applied,null));
            } catch (RuntimeException failure) {
                configurations.put(device,new RuntimeConfiguration(previous == null ? Map.of() : previous.values(), applied,
                        Instant.now().plusSeconds(5)));
                if (previous == null || previous.retryAt() == null)
                    log.warn("设备 {} 的运行设置暂未加载，将保留已应用设置并重试",device,failure);
                throw failure;
            }
        }
    }
    StoredSettingsBo settings(String device) { return dao.settings(device); }
    StoredThresholdsBo thresholds(String device,String winch){return dao.thresholds(device,winch);}
    StoredThresholdsBo saveThresholds(CleaningCommand command,String winch,long version,List<StoredThresholdsBo.Value> values) {
        return dao.saveThresholds(command,winch,version,values);
    }
    StoredSettingsBo saveSettings(CleaningCommand command,long version,CleaningSettingsBo value) {
        var saved=dao.saveSettings(command,version,value);refreshConfiguration(command.deviceId());return saved;
    }
    /** 将所有查询绑定到已经鉴权的 PLC 设备，向页面提供只读访问。 */
    HistoryReader reader(String device) {
        return new HistoryReader() {
            public Optional<Instant> lastMaintenanceAt(String winchId) { return dao.lastMaintenanceAt(device,winchId); }
            public DeviceRuntimeSummaryBo runtimeSummary(String winchId,Instant from,Instant to) { return dao.runtimeSummary(device,winchId,from,to); }
            public Page<Run> runs(Instant f,Instant t,String r,int o,int l) { return dao.endedRuns(device,f,t,r,o,l); }
            public Page<Run> historyRuns(Instant f,Instant t,String r,String stateRange,boolean observed,int o,int l) {
                return dao.historyRuns(device,f,t,r,stateRange,observed,o,l);
            }
            public List<LocalDate> historyDates(String stateRange,String result,boolean observed,int o,int l) {
                return dao.historyDates(device,stateRange,result,observed,o,l);
            }
            public Page<Run> runHeaders(Instant f,Instant t,String code,int o,int l) { return dao.runHeaders(device,f,t,code,o,l); }
            public Optional<Run> run(String code) { return dao.run(device,code); }
            public Optional<Run> comparisonRun(String code) { return dao.comparisonRun(device,code); }
            public List<ComparisonPoint> comparisonPoints(String code,int mask) { return dao.comparisonPoints(device,code,mask); }
            public List<ComparisonPoint> comparisonPoints(String code,int winchMask,int sourceMask) {
                return dao.comparisonPoints(device,code,winchMask,sourceMask);
            }
            public List<SavedFrame> frames(String code,int o,int l) { return dao.chartFrames(device,code,o,l); }
            public List<SavedFrame> upwardFrames(String code,int o,int l,int mask) { return dao.upwardChartFrames(device,code,o,l,mask); }
            public List<SavedFrame> selectedFrames(String code,int o,int l) { return dao.selectedFrames(device,code,o,l); }
            public List<SavedFrame> selectedFrames(String code,int o,int l,int mask) { return dao.selectedFrames(device,code,o,l,mask); }
            public Map<String,List<SavedFrame>> overviewFrames(List<String> keys,int mask,boolean displayOnly) {
                return dao.overviewFrames(device,keys,mask,displayOnly);
            }
            public List<SavedFrame> storedForceFrames(String code,int o,int l,int mask,boolean upward) {
                return dao.storedForceFrames(device,code,o,l,mask,upward);
            }
            public Optional<SavedFrame> frame(String code,String key) { return dao.frame(device,code,key); }
            public Optional<SavedFrame> upwardFrame(String code,String key) { return dao.upwardFrame(device,code,key); }
            public List<LocalDate> dates(int o,int l) { return dao.dates(device,o,l); }
            public Page<Event> events(Instant f,Instant t,Boolean a,Integer w,String r,int o,int l) { return dao.events(device,f,t,a,w,r,o,l); }
            public Page<Event> events(Instant f,Instant t,Boolean a,Integer w,String r,String direction,int o,int l) { return dao.events(device,f,t,a,w,r,direction,o,l); }
            public Page<Event> events(Instant f,Instant t,Boolean a,Integer w,String r,String direction,Set<String> levels,int o,int l) { return dao.events(device,f,t,a,w,r,direction,levels,o,l); }
            public Optional<Event> event(String code) { return dao.event(device,code); }
            public List<Period> periods(String type,Instant f,Instant t,String scope) { return dao.periods(device,type,f,t,scope); }
            public List<Height> heights(String type,Instant start,String scope) { return dao.heights(device,type,start,scope); }
            public PeriodTrend periodTrend(String type,Instant start,String winch) { return dao.periodTrend(device,type,start,winch); }
            public Map<AverageWindow,SavedAverage> displayAverages(String winch, List<AverageWindow> windows,
                                                                  Set<String> sources) {
                return dao.displayAverages(device,winch,windows,sources);
            }
            public List<Event> activeEvents() { return dao.visibleActiveEvents(device); }
            public AlarmSnapshot alarmSnapshot() { return dao.alarmSnapshot(device); }
            public AlarmChanges alarmChanges(long after,Long upperBound,int limit) {
                return dao.alarmChanges(device,after,upperBound,limit);
            }
            public Page<Event> recentEndedAlarms(Instant f,Instant t,Integer slot,int limit) { return dao.recentEndedAlarms(device,f,t,slot,limit); }
            public Page<Event> alarmHistory(Instant f,Instant t,Integer slot,Set<String> levels,int offset,int limit) {
                return dao.alarmHistory(device,f,t,slot,levels,offset,limit);
            }
            public Page<Event> alarmHistoryBefore(Instant f,Instant t,Integer slot,Set<String> levels,String before,int limit) {
                return dao.alarmHistoryBefore(device,f,t,slot,levels,before,limit);
            }
            public com.company.project.domain.bo.telemetry.ArchiveMetricBo archive(String scope,String source,Instant from,Instant to,String grouping) {
                // 归档按北京时间归并已有日报，同时返回查询范围的汇总和统计就绪状态。
                var days=dao.periods(device,"DAY",from,to,scope);
                Map<String,Measure> groups=new TreeMap<>();Measure full=null;
                for(Period day:days) {
                    Measure value=day.measures().get(source);if(value==null)continue;
                    String key=day.start().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString();
                    if("MONTH".equals(grouping))key=key.substring(0,7);
                    groups.merge(key,value,PeriodStatistics::merge);
                    full=full==null?value:PeriodStatistics.merge(full,value);
                }
                var points=groups.entrySet().stream().map(e->new com.company.project.domain.bo.telemetry.ArchiveMetricBo.Point(e.getKey(),
                        java.time.LocalDate.parse(e.getKey().length()==7?e.getKey()+"-01":e.getKey()).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant(),e.getValue())).toList();
                return new com.company.project.domain.bo.telemetry.ArchiveMetricBo(points,full,dao.statisticsReady(device,"DAY",from,to));
            }
            public List<Height> runHeights(String code,String scope) {
                return runHeights(code,scope,null,null);
            }
            public List<Height> runHeights(String code,String scope,Instant from,Instant to) {
                Run run=dao.run(device,code).orElseThrow(()->new IllegalArgumentException("运行记录不存在"));
                return profile(run,scope,from,to);
            }
            public List<Height> systemRunHeights(Run run,Instant from,Instant to) {
                return profile(run,null,from,to);
            }
            /** 仅完整且已结束的轮次可写高度摘要缓存，按时间筛选时从留点实时重算。 */
            private List<Height> profile(Run run,String scope,Instant from,Instant to) {
                String code=run.recordCode();
                boolean hasArchivedTotals=run.configuration().containsKey("operationMode");
                // 归档表查询已限定 SYSTEM；默认系统曲线无需再查设备所属系统。
                String system=hasArchivedTotals && scope==null ? null : dao.systemId(device);
                if (hasArchivedTotals && (scope == null || scope.equals(system))) {
                    return dao.savedRepresentativeTotals(device, code).stream()
                            .filter(point -> from == null || !point.value().firstAt().isBefore(from))
                            .filter(point -> to == null || point.value().firstAt().isBefore(to))
                            .toList();
                }
                var cached=from==null&&to==null?dao.runHeightCache(device,code):Optional.<List<Height>>empty();
                if(cached.isPresent())return cached.get().stream().filter(h->h.scopeId().equals(scope==null?system:scope)).toList();
                Iterable<SavedFrame> frames=()->new Iterator<>() {
                    List<SavedFrame> batch=List.of();int index,offset;boolean end;
                    public boolean hasNext() {
                        if(index<batch.size())return true;if(end)return false;
                        // 每次取 500 条已选帧，避免整轮样本一次性载入内存。
                        batch=dao.selectedFrames(device,code,offset,500);offset+=batch.size();index=0;end=batch.size()<500;
                        return !batch.isEmpty();
                    }
                    public SavedFrame next(){if(!hasNext())throw new NoSuchElementException();return batch.get(index++);}
                };
                var work=new RuntimeHistoryDao.PeriodWork(system,"DAY",run.startedAt(),run.observedThrough(),run.lastSequence());
                Iterable<SavedFrame> selected=()->java.util.stream.StreamSupport.stream(frames.spliterator(),false)
                        .filter(f->from==null||!f.sampledAt().isBefore(from)).filter(f->to==null||f.sampledAt().isBefore(to)).iterator();
                var profile=periods.dayHeights(work,selected);
                if(run.endedAt()!=null&&from==null&&to==null)dao.cacheRunHeights(device,code,run.lastSequence(),profile);
                return profile.stream().filter(h->h.scopeId().equals(scope==null?system:scope)).toList();
            }
        };
    }
}
