package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.RequestResult;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.SourceStatus;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.State;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.Status;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 同设备读写共用一条会话，调度器在报文边界轮转设备及任务。 */
@Component
public class PlcDeviceService {
    public record AppliedPolicy(PlcCollectionPolicy policy, Long version, Instant appliedAt) {}
    public record FirstSample(Long policyVersion, PlcReadGroup readGroup, Instant observedAt) {}
    public record FirstRead(long mappingVersion, Instant observedAt) {}
    public record ConnectionStatus(boolean online, int consecutiveFailures, Instant nextRetryAt,
                                   Instant lastSuccessAt, String failureReason) {}
    private record PendingWrite(PlcReadScheduler source, PlcOperationBo operation, PlcReadScheduler.Sweep sweep,
                                long connectionEpoch, PlcOperationResultBo staged) {}
    private final PlcAccessProperties properties;
    private final PlcMessageBuffer messages;
    private final Map<String, PlcReadScheduler> devices = new ConcurrentHashMap<>();
    private final Map<String, AppliedPolicy> applied = new ConcurrentHashMap<>();
    private final PlcFirstSamples firstSamples = new PlcFirstSamples();
    @org.springframework.beans.factory.annotation.Autowired
    private com.company.project.domain.bo.plc.DiagnosticCapture diagnosticCsv;
    private final Map<String, ConnectionStatus> connections = new ConcurrentHashMap<>();
    private final Map<String, AppliedPolicy> updates = new ConcurrentHashMap<>();
    private final Map<String, Definition> activeDefinitions = new LinkedHashMap<>();
    private volatile Map<String, Definition> publishedDefinitions = Map.of();
    private volatile Map<String, Long> readyMappings = Map.of();
    private final Map<String, State> maintenance = new ConcurrentHashMap<>();
    private PendingWrite preparing;
    private volatile java.util.function.Predicate<String> hasActiveAutomaticRun = source -> false;

    public void setAutomaticRunGuard(java.util.function.Predicate<String> guard) {
        hasActiveAutomaticRun = Objects.requireNonNull(guard);
    }
    private int cursor, turn;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PlcDeviceService.class);
    private volatile boolean stopping;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.core.env.Environment environment;

    public PlcDeviceService(PlcAccessProperties properties, PlcMessageBuffer messages) {
        this.properties = properties;
        this.messages = messages;
    }

    @PostConstruct public void initialize() {
        if (environment != null && Arrays.asList(environment.getActiveProfiles()).contains("field-lab"))
            com.company.project.config.RuntimeEnvironmentGuard.validateLabPlc(environment, properties);
        if (!properties.isEnabled()) return;
        if (properties.isDatabaseConfiguration()) return;
        properties.validate();
        for (var definition : properties.getDevices()) {
            if (!definition.isEnabled()) continue;
            var source = new PlcReadScheduler(definition);
            devices.put(definition.getId(), source);
            connections.put(definition.getId(), source.connection());
            applied.put(definition.getId(), new AppliedPolicy(source.policy, source.version, Instant.now()));
        }
    }

    public void publishDefinitions(Map<String, Definition> definitions) {
        publishedDefinitions = Map.copyOf(definitions);
    }

    public void publishReadyMappings(Map<String, Long> versions) {
        readyMappings = Map.copyOf(versions);
    }

    public boolean mappingReady(String source, Long version) {
        return version != null && version.equals(readyMappings.get(source));
    }

    /** 请求登记和应用门控共用报文边界，防止确认停发时新任务仍进入发送。 */
    public synchronized Status requestMaintenance(String source, Supplier<RequestResult> request) {
        RequestResult result = request.get();
        applyMaintenance(source, result.current().state());
        return result.receipt();
    }

    /** 首次装载时，只把上次进程留下的停发交给启动恢复。当前进程先收到的停发继续有效。 */
    public synchronized List<SourceStatus> restoreMaintenance(Supplier<List<SourceStatus>> states) {
        var previousStops = new ArrayList<SourceStatus>();
        for (var source : states.get()) {
            State state = source.status().state();
            if (!maintenance.containsKey(source.sourceCode()) && (state == State.STOPPED || state == State.STOPPING))
                previousStops.add(source);
            applyMaintenance(source.sourceCode(), state);
        }
        return previousStops;
    }

    public boolean maintenanceInProgress() {
        return maintenance.containsValue(State.STOPPING) || maintenance.containsValue(State.RESUMING);
    }

    public synchronized Status finishMaintenance(String source, Supplier<Status> transition) {
        Status current = transition.get();
        applyMaintenance(source, current.state());
        return current;
    }

    private void applyMaintenance(String source, State state) {
        var previous = maintenance.getOrDefault(source, State.RUNNING);
        if (previous == state) return;
        if (state == State.RUNNING) maintenance.remove(source);
        else maintenance.put(source, state);
        messages.setCommunicationBlocked(source, state != State.RUNNING);
        if (state == State.RUNNING) return;
        var scheduler = devices.get(source);
        if (scheduler == null) return;
        scheduler.stopPeriodicCommunication();
        if (preparing != null && preparing.source() == scheduler) {
            stopPreparing("PLC_COMMUNICATION_MAINTENANCE", "现场通信维护中。");
        }
    }

    public synchronized boolean maintenanceDrained(String source) {
        if (maintenance.get(source) != State.STOPPING || messages.hasPendingCommunication(source)) return false;
        var scheduler = devices.get(source);
        if (scheduler != null) {
            if (scheduler.hasVerifications()) return false;
            connections.put(source, scheduler.disconnectForMaintenance());
        }
        return true;
    }

    private boolean runtimeReady(PlcReadScheduler source) {
        if (!properties.isDatabaseConfiguration()) return true;
        var version = appliedMappingVersion(source.device.id()).orElse(null);
        return mappingReady(source.device.id(), version);
    }

    private void applyDefinitions() {
        if (!properties.isDatabaseConfiguration()) return;
        var desired = publishedDefinitions;
        var keys = new LinkedHashSet<>(activeDefinitions.keySet());
        keys.addAll(desired.keySet());
        boolean changed = false;
        for (String key : keys) {
            var prior = activeDefinitions.get(key);
            var next = desired.get(key);
            if (Objects.equals(prior, next)) continue;
            var running = devices.get(key);
            var state = maintenance.getOrDefault(key, State.RUNNING);
            if (running != null && next != null && prior.device().equals(next.device())) {
                running.apply(next.policy(), next.policyVersion());
                applied.put(key, new AppliedPolicy(running.policy, running.version, Instant.now()));
                activeDefinitions.put(key, next);
                continue;
            }
            if (running != null && (state == State.STOPPING || state == State.RUNNING
                    && (hasActiveAutomaticRun.test(key) || preparing != null && preparing.source() == running
                    || !running.readyForDefinitionChange()
                    || messages.hasOrderedSnapshots() || messages.peekResult() != null
                    || messages.peekCritical(Group.CONTROL) != null || messages.peekCritical(Group.ALARM) != null))) continue;
            if (next == null) {
                publishRead(running.device.snapshot(false, List.of(), Group.RUNTIME,
                        running.version, null, false, Set.of(), "CONFIGURATION_DISABLED"));
                running.device.close();
                devices.remove(key);
                activeDefinitions.remove(key);
                applied.remove(key);
                connections.remove(key);
            } else {
                var candidate = new PlcReadScheduler(next.device());
                candidate.apply(next.policy(), next.policyVersion());
                if (running != null) {
                    candidate.device.continueSequenceFrom(running.device);
                    running.device.close();
                }
                devices.put(key, candidate);
                activeDefinitions.put(key, next);
                connections.put(key, state == State.RUNNING ? candidate.connection() : candidate.disconnectForMaintenance());
                applied.put(key, new AppliedPolicy(candidate.policy, candidate.version, Instant.now()));
            }
            changed = true;
        }
        if (changed) {
            var definitions = new LinkedHashMap<String, PlcAccessProperties.Device>();
            activeDefinitions.forEach((key,value) -> definitions.put(key,value.device()));
            properties.setAppliedDatabaseDevices(Map.copyOf(definitions));
        }
    }

    public Optional<AppliedPolicy> appliedPolicy(String source) { return Optional.ofNullable(applied.get(source)); }

    public List<FirstSample> firstSamples(String source, Long policyVersion) {
        return firstSamples.forVersion(source, policyVersion);
    }

    public Optional<FirstRead> firstMappingRead(String source, long mappingVersion) {
        return firstSamples.forMapping(source, mappingVersion);
    }

    public Optional<Long> appliedMappingVersion(String source) {
        return properties.activeDevice(source).map(PlcAccessProperties.Device::getConfigurationVersion);
    }

    public Optional<ConnectionStatus> connection(String source) { return Optional.ofNullable(connections.get(source)); }

    public boolean communicationBlocked(String source) { return maintenance.containsKey(source); }

    /** 仅检查当前会话证据，接收请求时不会建立连接、读写 PLC 或等待通信线程。 */
    public Optional<String> emergencyStopBlockReason(String sourceCode) {
        if (communicationBlocked(sourceCode)) return Optional.of("PLC_COMMUNICATION_MAINTENANCE");
        var source = devices.get(sourceCode);
        if (stopping || source == null) return Optional.of("PLC_DEVICE_UNAVAILABLE");
        if (!runtimeReady(source)) return Optional.of("PLC_CONFIGURATION_NOT_READY");
        var connection = connections.get(sourceCode);
        var policy = applied.get(sourceCode);
        if (connection == null || !connection.online() || !source.device.connected() || policy == null
                || !source.hasFreshRunState(policy.policy(), Instant.now()))
            return Optional.of("PLC_EMERGENCY_CONNECTION_UNCONFIRMED");
        return Optional.empty();
    }

    public PlcCollectionPolicy validatePolicy(String source, PlcCollectionPolicy policy) {
        var device = devices.get(source);
        if (device == null) throw new IllegalArgumentException("PLC 来源尚未启用");
        var bound = device.bind(policy);
        if (properties.isDatabaseConfiguration())
            properties.activeDevice(source).ifPresent(definition ->
                    com.company.project.repository.cleaning.PlcPublishedConfigurationStore.validatePolicy(definition,bound));
        return bound;
    }

    public void publishPolicy(String source, PlcCollectionPolicy policy, long version) {
        if (properties.isDatabaseConfiguration()) return;
        var current = applied.get(source);
        if (current != null) policy = validatePolicy(source, policy);
        if (current == null || current.version() != null && current.version() > version
                || Objects.equals(current.version(), version) && current.policy().equals(policy)) return;
        updates.merge(source, new AppliedPolicy(policy, version, null),
                (old, next) -> old.version() > next.version() ? old : next);
    }

    private void applyPolicies() {
        updates.forEach((id, value) -> {
            if (!updates.remove(id, value)) return;
            var current = applied.get(id);
            if (current.version() != null && current.version() > value.version()) return;
            devices.get(id).apply(value.policy(), value.version());
            applied.put(id, new AppliedPolicy(value.policy(), value.version(), Instant.now()));
        });
    }

    public void runCycle() { runCycle(true); }

    /** 最多等原工作间隔。报文额度用完但仍有到期任务时，短暂让出线程后继续。 */
    public synchronized long nextIoDelayMs() {
        long idle = properties.getWorkerIntervalMs();
        if (stopping || !properties.isEnabled()) return idle;
        if (preparing != null || messages.emergencyWaiting()) return 1;
        boolean alarm = messages.hasCriticalCapacity(Group.ALARM);
        boolean control = messages.hasCriticalCapacity(Group.CONTROL);
        long now = System.nanoTime();
        long delay = idle;
        for (var source : devices.values()) {
            if (maintenance.containsKey(source.device.id()) || !runtimeReady(source)) continue;
            long due = source.nextReadNanos(now, alarm, control);
            if (due <= now) return 1;
            if (due != Long.MAX_VALUE) delay = Math.min(delay, 1 + (due - now - 1) / 1_000_000L);
        }
        return delay;
    }

    public synchronized void runCycle(boolean allowWrites) {
        if (stopping || !properties.isEnabled()) return;
        applyDefinitions();
        var sources = devices.values().stream().sorted(Comparator.comparing(source -> source.device.id())).toList();
        for (String key : messages.takeFinishedVerifications()) sources.forEach(source -> source.complete(key));
        Instant now = Instant.now();
        sources.forEach(source -> source.expireVerifications(now));
        long budget = System.nanoTime() + Duration.ofMillis(properties.getWorkerIntervalMs()).toNanos();
        // 保留原有报文额度，另留一批快速输入的位置。仍共用原时间预算和设备轮转。
        int maxSteps = 8 + sources.stream().mapToInt(PlcReadScheduler::fastInputBlocks).max().orElse(0);
        for (int step = 0; step < maxSteps && !stopping
                && !Thread.currentThread().isInterrupted() && (step == 0 || System.nanoTime() < budget); step++) {
            applyPolicies();
            var emergency = allowWrites ? messages.pollEmergency() : null;
            if (emergency != null) {
                if (preparing != null) {
                    stopPreparing("INTERRUPTED_BY_EMERGENCY", "急停优先，本次参数提交已中止。");
                }
                write(devices.get(emergency.deviceId()), emergency.payload());
                continue;
            }
            // 给普通到期组留位置，验证和联锁持续期间依旧可以轮询告警。
            if (turn++ % 4 != 3 && (stepRead(sources, true) || allowWrites && stepOperation())) continue;
            if (stepRead(sources, false) || stepRead(sources, true)) continue;
            if (!allowWrites || !stepOperation()) return;
        }
    }

    private boolean stepRead(List<PlcReadScheduler> sources, boolean verification) {
        long now = System.nanoTime();
        boolean control = messages.hasCriticalCapacity(Group.CONTROL);
        if (verification && !control) return false;
        // 实时轮询只受设备和通信状态约束。历史积压由独立通道处理。
        boolean runtime = true, alarm = messages.hasCriticalCapacity(Group.ALARM);
        for (int offset = 0; offset < sources.size(); offset++) {
            int index = (cursor + offset) % sources.size();
            var source = sources.get(index);
            var state = maintenance.getOrDefault(source.device.id(), State.RUNNING);
            if (state == State.STOPPING) {
                // 停发只允许在现有连接上核实停发前已发送的命令。
                if (!verification || !source.device.connected()) continue;
            } else if (state != State.RUNNING || !runtimeReady(source)) continue;
            var job = verification ? source.verificationDue(now) : source.periodicDue(now, runtime, alarm, control);
            if (!verification && diagnosticCsv!=null && runtime) {
                job=source.diagnosticDue(now,job,diagnosticCsv.enabled(source.device.id()));
            }
            if (job == null) continue;
            cursor = (index + 1) % sources.size();
            var snapshot = source.step(job);
            connections.put(source.device.id(), source.connection());
            if (source.diagnosticJob(job)) {
                if (snapshot!=null) diagnosticCsv.observe(snapshot);
                return true;
            }
            publishRead(snapshot);
            if (snapshot!=null && !snapshot.online() && snapshot.acquisition().group()==Group.CONTROL
                    && "TRANSPORT_FAILURE".equals(snapshot.acquisition().qualityReason()))
                publishRead(source.device.snapshot(false,List.of(),Group.RUNTIME,snapshot.acquisition().policyVersion(),
                        null,false,Set.of(),"TRANSPORT_FAILURE"));
            return true;
        }
        return false;
    }

    private void publishRead(PlcReadSnapshotDto snapshot) {
        if (snapshot == null) return;
        if (snapshot.eventOnly()) {
            messages.recordDiagnostic(snapshot);
            messages.offerSnapshot(snapshot);
            return;
        }
        firstSamples.observe(snapshot, applied.get(snapshot.deviceId()),
                appliedMappingVersion(snapshot.deviceId()).orElse(null));
        messages.recordDiagnostic(snapshot);
        messages.offerSnapshot(snapshot);
    }

    private boolean stepOperation() {
        if (preparing == null) {
            var next = messages.pollOperation();
            if (next == null) return false;
            var operation = next.payload();
            var source = devices.get(operation.deviceId());
            if (source != null && !runtimeReady(source)) {
                reject(operation, "PLC_CONFIGURATION_NOT_READY");
                return true;
            }
            if (source == null || operation.settings() == null) {
                write(source, operation);
                return true;
            }
            if (!currentDefinition(source, operation)) {
                reject(operation, "PLC_CONFIGURATION_CHANGED");
                return true;
            }
            if (!source.device.connected()) {
                reject(operation, "PLC_DEVICE_UNAVAILABLE");
                return true;
            }
            if (!source.canVerifySettings(operation.settings())) {
                reject(operation, "PLC_SETTINGS_READBACK_NOT_ENABLED");
                return true;
            }
            preparing = new PendingWrite(source, operation, source.interlock(), source.connectionEpoch, null);
        }
        var current = preparing;
        var source = current.source();
        if (!source.device.connected() || current.connectionEpoch() != source.connectionEpoch) {
            stopPreparing("PLC_DEVICE_UNAVAILABLE", "现场连接已中断，请恢复连接后提交。");
            return true;
        }
        if (!runtimeReady(source) || !currentDefinition(source, current.operation())
                || !Objects.equals(source.version, current.sweep().version) || !source.policy.equals(current.sweep().policy)) {
            stopPreparing("PLC_CONFIGURATION_CHANGED", "现场点表或采集版本已变更。");
            return true;
        }
        boolean finished = current.sweep().step(current.source(), current.operation().expiresAt());
        connections.put(current.source().device.id(), current.source().connection());
        if (!finished) return true;
        if (current.sweep().transportFailed) {
            publishRead(source.device.snapshot(false, List.of(), Group.RUNTIME, current.sweep().version, null,
                    false, Set.of(), "TRANSPORT_FAILURE"));
            stopPreparing("PLC_DEVICE_UNAVAILABLE", "现场连接已中断，请恢复连接后提交。");
            return true;
        }
        if (messages.emergencyWaiting()) return true;
        if (!Instant.now().isBefore(current.operation().expiresAt())) {
            stopPreparing("COMMAND_EXPIRED", "已超过本次操作时限。");
            return true;
        }
        if (!runtimeReady(source) || !currentDefinition(source, current.operation())) {
            stopPreparing("PLC_CONFIGURATION_CHANGED", "现场点表或采集版本已变更。");
            return true;
        }
        if (current.staged() == null) {
            String blocked = source.settingsBlockedReason(current.sweep(), hasActiveAutomaticRun.test(current.operation().deviceId()));
            if (blocked != null) {
                stopPreparing("PLC_SETTINGS_STANDBY_REQUIRED", blocked);
                return true;
            }
            preparing = null;
            write(source, current.operation(), current.sweep());
        } else {
            preparing = null;
            var result = source.device.commitParameters(current.staged(), messages::emergencyWaiting, source.policy.requestTimeoutMs(),
                    () -> source.settingsBlockedReason(current.sweep(), hasActiveAutomaticRun.test(current.operation().deviceId())));
            recordTransport(source, result, current.sweep().version);
            finishWrite(source, result, current.sweep());
        }
        return true;
    }

    private void stopPreparing(String code, String reason) {
        var current = preparing;
        preparing = null;
        if (current.staged() != null || current.source().device.integerSettings()) {
            var staged = current.staged();
            var count = staged == null ? 0 : staged.confirmedWrites();
            messages.offerResult(new PlcOperationResultBo(current.operation(), false, false, count,
                    PlcOperationResultBo.NOT_SUBMITTED, count > 0, Instant.now(), false,
                    staged == null ? null : staged.parameterWrites(), reason + " 本次未触发 PLC 采用。"));
        } else reject(current.operation(), code);
    }

    private void write(PlcReadScheduler source, PlcOperationBo operation) {
        if (source == null) {
            reject(operation, "PLC_DEVICE_UNAVAILABLE");
            return;
        }
        write(source, operation, null);
    }

    private void write(PlcReadScheduler source, PlcOperationBo operation, PlcReadScheduler.Sweep pinned) {
        if (maintenance.containsKey(operation.deviceId())) {
            reject(operation, "PLC_COMMUNICATION_MAINTENANCE");
            return;
        }
        if (!runtimeReady(source)) {
            reject(operation, "PLC_CONFIGURATION_NOT_READY");
            return;
        }
        if (!currentDefinition(source, operation)) {
            reject(operation, "PLC_CONFIGURATION_CHANGED");
            return;
        }
        if (operation.emergency()) {
            var blocked = emergencyStopBlockReason(operation.deviceId());
            if (blocked.isPresent()) {
                reject(operation, blocked.get());
                return;
            }
        } else if (operation.settings() != null && pinned == null) {
            reject(operation, "PLC_SETTINGS_STANDBY_REQUIRED");
            return;
        }
        var submitted = pinned == null ? source.policy : pinned.policy;
        var result = source.device.write(operation, messages::emergencyWaiting, submitted.requestTimeoutMs(), true);
        recordTransport(source, result, pinned == null ? source.version : pinned.version);
        if (operation.settings() != null && source.device.integerSettings()) {
            var plan = new PlcParameterMapping.WriteEvidence(source.device.mappingVersion(),
                    pinned.version, source.device.sessionId(), operation.writes());
            if (result.success() && result.confirmedWrites() == 8) {
                preparing = new PendingWrite(source, operation, source.interlock(), source.connectionEpoch,
                        result.withReadback(false, plan));
            } else {
                int count = result.confirmedWrites();
                String failedAt = count < operation.writes().size() ? "，中止于 D" + operation.writes().get(count).address() : "";
                messages.offerResult(new PlcOperationResultBo(operation, false, result.uncertain(), count,
                        PlcOperationResultBo.NOT_SUBMITTED, result.requestSent(), result.completedAt(), false, plan,
                        "参数写入获得 " + count + "/8 个应答" + failedAt + "（" + result.code() + "），未触发 PLC 采用。"));
            }
            return;
        }
        finishWrite(source, result, pinned);
    }

    private void recordTransport(PlcReadScheduler source, PlcOperationResultBo result, Long policyVersion) {
        if (source.device.transportFailure() != null) {
            source.failed(source.device.transportFailure());
            publishRead(source.device.snapshot(false, List.of(), Group.RUNTIME,
                    policyVersion, null, false, Set.of(), "TRANSPORT_FAILURE"));
        } else if (result.success() || result.confirmedWrites() > 0 || result.code().startsWith("PLC_WRITE_REJECTED_")) {
            source.responded();
        }
        connections.put(source.device.id(), source.connection());
    }

    private void finishWrite(PlcReadScheduler source, PlcOperationResultBo result, PlcReadScheduler.Sweep pinned) {
        boolean verify = (result.success() || result.uncertain()) && result.requestSent()
                && !PlcOperationResultBo.COMMIT_UNKNOWN.equals(result.code())
                && source.verify(result.operation(), properties.getQueueCapacity(), pinned);
        messages.offerResult(result.withReadback(verify));
    }

    private boolean currentDefinition(PlcReadScheduler source, PlcOperationBo operation) {
        if (operation.settings() != null && source.device.integerSettings()) {
            if (properties.isDatabaseConfiguration()) {
                var published = publishedDefinitions.get(operation.deviceId());
                if (published == null || !Objects.equals(published.policyVersion(), source.version)
                        || !Objects.equals(published.device().getConfigurationVersion(), operation.mappingVersion())) return false;
            } else if (updates.containsKey(operation.deviceId())) return false;
        }
        return Objects.equals(operation.mappingVersion(),source.device.mappingVersion())
                && (!properties.isDatabaseConfiguration() || Objects.equals(operation.mappingVersion(),
                properties.activeDevice(source.device.id()).map(PlcAccessProperties.Device::getConfigurationVersion).orElse(null)));
    }

    private void reject(PlcOperationBo op, String code) {
        messages.offerResult(new PlcOperationResultBo(op, false, false, 0, code));
    }

    @PreDestroy public void shutdown() { stopping = true; devices.values().forEach(source -> source.device.close()); }

    public synchronized void cancelQueuedOperations() {
        if (preparing != null) {
            stopPreparing("SERVICE_STOPPED", "服务已停止。");
        }
        for (var next = messages.pollOperation(); next != null; next = messages.pollOperation())
            reject(next.payload(), "SERVICE_STOPPED");
    }
}
