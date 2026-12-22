package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.dto.plc.PlcReadSnapshotDto.PointValue;
import java.time.*;
import java.util.*;

import static com.company.project.domain.bo.plc.PlcReadGroup.*;
import static com.company.project.infrastructure.plc.ModbusTcpDevice.buildReadBlocks;

/** 每来源共用一个读写会话和一个重试时钟。 */
final class PlcReadScheduler {
    private static final long FAST_INPUT_INTERVAL_MS = 50;
    // 连续繁忙时也要推进普通组和补充日志。额度以单个 Modbus 请求为单位，跨 I/O 轮次保留。
    private static final int MAX_INPUT_BURST = 3;
    private static final int MAX_REGULAR_BEFORE_EVENT = 4;
    private static final Set<String> INTERLOCK = Set.of("fault", "automaticCycleActive", "automaticRunState",
            "systemState", "winchUp", "winchDown", "operationMode", "nextStartHour", "nextStartMinute");
    final ModbusTcpDevice device;
    private final Device definition;
    private final List<ModbusTcpDevice.Block> interlock, emergency;
    private final boolean modeMapped;
    private final List<Job> periodic = new ArrayList<>();
    private Job diagnostics;
    private Job events;
    private final Map<Integer,PointValue> recentCsvBits=new HashMap<>();
    private Job fastInputs;
    private Job inputs;
    private int inputBurst, regularSinceEvent;
    Job diagnosticDue(long now, Job normal, boolean enabled) {
        if (!enabled || !diagnosticMotion || !fresh(recentStateAt, RUN_STATE)) {
            diagnostics=null;
            return normal;
        }
        if (!available(now)) return normal;
        if (diagnostics==null) {
            var points=RoundDiagnosticPoints.readPoints();
            diagnostics=new Job(Group.RUNTIME,Set.of(),buildReadBlocks(points,definition.getMaxReadRegisters()),1000,null);
            diagnostics.due=now;
        }
        if (normal != null && (inputJob(normal) || normal == events && regularSinceEvent >= MAX_REGULAR_BEFORE_EVENT))
            return normal;
        return diagnostics.due<=now && (normal==null || diagnostics.due<normal.due) ? diagnostics : normal;
    }
    boolean diagnosticJob(Job job) { return diagnostics==job; }
    private final Map<String, Job> verification = new LinkedHashMap<>();
    private List<PointValue> recentState = List.of(), recentAlarm = List.of();
    private boolean diagnosticMotion;
    private Instant recentStateAt, recentAlarmAt, lastSuccessAt, nextRetryAt;
    private volatile Instant validRunStateAt;
    private long retryNanos;
    private int failures;
    long connectionEpoch;
    private String failureReason;
    PlcCollectionPolicy policy;
    Long version;

    PlcReadScheduler(Device definition) {
        this.definition = definition;
        device = new ModbusTcpDevice(definition);
        interlock = named(INTERLOCK);
        modeMapped = definition.getPoints().stream().anyMatch(point -> point.isEnabled() && point.getIndex() == 1
                && "operationMode".equals(point.getField()));
        emergency = PlcEmergencyControl.readbackPoint(definition)
                .map(point -> buildReadBlocks(List.of(point), definition.getMaxReadRegisters())).orElseGet(List::of);
        apply(definition.collectionPolicy(), null);
    }

    PlcCollectionPolicy bind(PlcCollectionPolicy policy) {
        return policy.bind(definition);
    }

    void apply(PlcCollectionPolicy next, Long nextVersion) {
        recentCsvBits.clear();
        diagnostics=null;
        diagnosticMotion=false;
        policy = bind(next);
        version = nextVersion;
        validRunStateAt = null;
        periodic.clear();
        events=null;
        fastInputs=null;
        inputs=null;
        inputBurst=regularSinceEvent=0;
        for (var group : policy.groups()) {
            if (!group.enabled() || group.groupKey().measurement() || group.groupKey() == EMERGENCY_FEEDBACK) continue;
            var points=mapped(group);
            if (group.groupKey()==FAULT_STATUS) {
                var fast = new ArrayList<Point>();
                var buttons = new ArrayList<Point>();
                var extra = new ArrayList<Point>();
                var main = new ArrayList<Point>();
                for (var point : points) {
                    if (!PlcReadSnapshotDto.eventField(point.getField())) main.add(point);
                    else if (point.getFunctionCode() == 2 && PlcReadSnapshotDto.fastInput(point.getSymbol())) fast.add(point);
                    else if (point.getFunctionCode() == 2) buttons.add(point);
                    else extra.add(point);
                }
                fastInputs = eventJob(fast, FAST_INPUT_INTERVAL_MS);
                // 连续的 X4～X17（含 X7）仍只占一帧，读完即可交付，不等 M、D 日志点。
                inputs = eventJob(buttons, group.intervalMs());
                events = eventJob(extra, group.intervalMs());
                points = main;
            }
            var blocks = buildReadBlocks(points, definition.getMaxReadRegisters());
            if (!blocks.isEmpty()) periodic.add(new Job(group.category(), Set.of(group.groupKey()), blocks, group.intervalMs(), null));
        }
        var groups = EnumSet.noneOf(PlcReadGroup.class);
        var measurement = new ArrayList<ModbusTcpDevice.Block>();
        long interval = 0;
        for (var group : policy.groups()) {
            if (!group.enabled() || !group.groupKey().measurement() || group.pointIds().isEmpty()) continue;
            groups.add(group.groupKey());
            measurement.addAll(buildReadBlocks(mapped(group), definition.getMaxReadRegisters()));
            interval = group.intervalMs();
        }
        if (!measurement.isEmpty()) {
            if (definition.isOperationModeCoversForceBatch()) {
                var mode = named(Set.of("operationMode"));
                measurement.addAll(0, mode);
                measurement.addAll(mode);
            }
            periodic.add(new Job(Group.RUNTIME, Set.copyOf(groups), List.copyOf(measurement), interval, null));
        }
    }

    private Job eventJob(List<Point> points, long interval) {
        if (points.isEmpty()) return null;
        return new Job(Group.ALARM, Set.of(FAULT_STATUS),
                buildReadBlocks(points, definition.getMaxReadRegisters()), interval, null);
    }

    int fastInputBlocks() { return fastInputs == null ? 0 : fastInputs.blocks.size(); }

    private boolean inputJob(Job job) { return job == fastInputs || job == inputs; }

    private List<Point> mapped(PlcCollectionPolicy.GroupConfig group) {
        return definition.getPoints().stream().filter(p -> p.isEnabled() && group.pointIds().contains(p.getId())).toList();
    }

    private List<ModbusTcpDevice.Block> named(Set<String> fields) {
        return buildReadBlocks(definition.getPoints().stream()
                .filter(p -> p.getField() != null && fields.contains(p.getField())).toList(), definition.getMaxReadRegisters());
    }

    boolean canVerifySettings(com.company.project.domain.bo.CleaningSettingsBo request) {
        var group = policy.group(RUN_PARAMETERS);
        if (!group.enabled()) return false;
        var fields = new HashSet<String>();
        mapped(group).forEach(point -> fields.add(point.getField()));
        if (device.integerSettings()) return PlcParameterMapping.hasFullReadGroup(fields);
        if (PlcParameterMapping.requiresIntegerLayout(definition)) return false;
        return fields.containsAll(Set.of("settingsStartTimeRaw", "settingsIntervalRaw", "settingsSpeed"))
                && (request.topDwellSeconds() == null || fields.contains("settingsTopDwellRaw"));
    }

    Sweep interlock() { return new Sweep(interlock, policy, version, List.of()); }

    String settingsBlockedReason(Sweep sweep, boolean activeRun) {
        if (!sweep.online || sweep.aborted || sweep.transportFailed
                || !Objects.equals(sweep.version, version) || !Objects.equals(sweep.policy, policy)
                || !sweep.policy.group(RUN_STATE).enabled() || !sweep.fresh(RUN_STATE)
                || device.integerSettings() && (!sweep.policy.group(FAULT_STATUS).enabled() || !sweep.fresh(FAULT_STATUS))
                || modeMapped && OperationMode.fromFeedback(sweep.value("operationMode", 1)) == null)
            return "现场状态反馈尚未就绪或已过期。";
        if (!device.integerSettings()) {
            return !activeRun && ParameterWriteInterlock.standby(sweep::value) ? null : "设备尚未全部待机。";
        }
        var hour = sweep.point("nextStartHour", 1).orElse(null);
        var minute = sweep.point("nextStartMinute", 1).orElse(null);
        Instant scheduleObservedAt = hour != null && minute != null && hour.observedAt() != null
                && hour.observedAt().equals(minute.observedAt()) ? hour.observedAt() : null;
        return ParameterWriteInterlock.blockedReason(sweep::value, activeRun, scheduleObservedAt, Instant.now());
    }

    boolean hasFreshRunState(PlcCollectionPolicy appliedPolicy, Instant now) {
        var state = validRunStateAt;
        var group = appliedPolicy.group(RUN_STATE);
        return group.enabled() && state != null && !now.isBefore(state)
                && !now.isAfter(state.plusMillis(group.intervalMs() + appliedPolicy.requestTimeoutMs()));
    }

    boolean verify(PlcOperationBo operation, int capacity, Sweep pinned) {
        PlcCollectionPolicy submitted = pinned == null ? policy : pinned.policy;
        Long submittedVersion = pinned == null ? version : pinned.version;
        var key = operation.emergency() ? EMERGENCY_FEEDBACK : RUN_PARAMETERS;
        if (!submitted.group(key).enabled()) return false;
        var points = emergency;
        if (!operation.emergency()) {
            if (!canVerifySettings(operation.settings())) return false;
            var parameters = mapped(submitted.group(RUN_PARAMETERS));
            if (device.integerSettings()) parameters = parameters.stream()
                    .filter(point -> PlcParameterMapping.isReadField(point.getField())).toList();
            points = buildReadBlocks(parameters, definition.getMaxReadRegisters());
        }
        if (points.isEmpty() || verification.size() >= capacity || !Instant.now().isBefore(operation.expiresAt())) return false;
        var job = new Job(Group.CONTROL, Set.of(key), points, operation.emergency()
                ? submitted.group(EMERGENCY_FEEDBACK).intervalMs() : submitted.controlVerifyIntervalMs(), operation);
        job.pinned = submitted;
        job.pinnedVersion = submittedVersion;
        verification.putIfAbsent(operation.requestId(), job);
        return true;
    }

    void complete(String request) { verification.remove(request); }
    void expireVerifications(Instant now) {
        verification.values().removeIf(job -> !now.isBefore(job.operation.expiresAt()));
    }
    boolean hasVerifications() { return !verification.isEmpty(); }

    void stopPeriodicCommunication() {
        recentCsvBits.clear();
        diagnostics=null;
        diagnosticMotion=false;
        if (fastInputs!=null) { fastInputs.sweep=null; fastInputs.due=Long.MIN_VALUE; }
        if (inputs!=null) { inputs.sweep=null; inputs.due=Long.MIN_VALUE; }
        inputBurst=regularSinceEvent=0;
        if (events!=null) { events.sweep=null; events.due=Long.MIN_VALUE; }
        periodic.forEach(job -> {
            job.sweep = null;
            job.due = Long.MIN_VALUE;
        });
        recentState = recentAlarm = List.of();
        recentStateAt = recentAlarmAt = validRunStateAt = null;
    }

    PlcDeviceService.ConnectionStatus disconnectForMaintenance() {
        device.disconnect();
        connectionEpoch++;
        failures = 0;
        nextRetryAt = null;
        failureReason = null;
        return new PlcDeviceService.ConnectionStatus(false, 0, null, lastSuccessAt, "PLC_COMMUNICATION_MAINTENANCE");
    }
    boolean available(long now) { return failures == 0 || now >= retryNanos; }
    PlcDeviceService.ConnectionStatus connection() {
        return new PlcDeviceService.ConnectionStatus(lastSuccessAt != null && failures == 0, failures,
                nextRetryAt, lastSuccessAt, failureReason);
    }

    void responded() {
        failures = 0;
        nextRetryAt = null;
        failureReason = null;
        lastSuccessAt = Instant.now();
    }

    void failed(String reason) {
        recentCsvBits.clear();
        connectionEpoch++;
        failures = Math.min(4, failures + 1);
        var delay = Duration.ofSeconds(1L << (failures - 1));
        retryNanos = System.nanoTime() + delay.toNanos();
        nextRetryAt = Instant.now().plus(delay);
        failureReason = reason;
        recentState = recentAlarm = List.of();
        recentStateAt = recentAlarmAt = validRunStateAt = null;
        // 其他组的半批观测不能跨断线继续拼接。
        periodic.forEach(job -> job.sweep = null);
        if (diagnostics!=null) diagnostics.sweep=null;
        if (fastInputs!=null) fastInputs.sweep=null;
        if (inputs!=null) inputs.sweep=null;
        inputBurst=regularSinceEvent=0;
        if (events!=null) events.sweep=null;
        verification.values().forEach(job -> job.sweep = null);
    }

    /** 配置切换只在报文边界进行；有现场反馈时等设备停稳。 */
    boolean readyForDefinitionChange() {
        if (!verification.isEmpty()) return false;
        if (lastSuccessAt == null || failures != 0) return true;
        if (!fresh(recentStateAt, RUN_STATE)) return false;
        var state = recentState.stream().filter(point -> point.valid() && "systemState".equals(point.field()))
                .map(PointValue::value).findFirst().orElse(null);
        if (!ParameterWriteInterlock.is(state, 2)) return false;
        return recentState.stream().filter(point -> point.valid() && Set.of("automaticCycleActive",
                "winchUp", "winchDown", "systemUp", "systemDown").contains(point.field()))
                .noneMatch(point -> ParameterWriteInterlock.is(point.value(), 1));
    }

    Job verificationDue(long now) {
        expireVerifications(Instant.now());
        if (!available(now)) return null;
        return verification.values().stream().filter(job -> job.due <= now)
                .min(Comparator.comparingLong(job -> job.due)).orElse(null);
    }

    Job periodicDue(long now, boolean runtime, boolean alarm, boolean control) {
        if (!available(now)) return null;
        Job regular=periodic.stream().filter(job -> job.due <= now && switch (job.category) {
            case ALARM -> alarm;
            case CONTROL -> control;
            default -> runtime;
        }).min(Comparator.comparingLong(job -> job.due)).orElse(null);
        if (!alarm) return regular;
        if (events!=null && events.due<=now && (regular==null || regularSinceEvent>=MAX_REGULAR_BEFORE_EVENT))
            regular=events;
        // 两档 X 输入按到期时间竞争。慢链路上即使两档都一直到期，也给其他组留出报文。
        Job input = fastInputs!=null && fastInputs.due<=now ? fastInputs : null;
        if (inputs!=null && inputs.due<=now && (input==null || inputs.due<input.due)) input=inputs;
        if (input!=null && (regular==null || inputBurst<MAX_INPUT_BURST)) return input;
        return regular;
    }

    /** 只查看下一次可执行的时间，不启动批次，也不消耗轮转额度。 */
    long nextReadNanos(long now, boolean alarm, boolean control) {
        if (!available(now)) return retryNanos;
        long next = Long.MAX_VALUE;
        for (Job job : periodic) {
            if (job.category == Group.ALARM && !alarm || job.category == Group.CONTROL && !control) continue;
            next = Math.min(next, job.due);
        }
        if (alarm) {
            if (fastInputs != null) next = Math.min(next, fastInputs.due);
            if (inputs != null) next = Math.min(next, inputs.due);
            if (events != null) next = Math.min(next, events.due);
        }
        if (control) for (Job job : verification.values()) next = Math.min(next, job.due);
        if (diagnostics != null) next = Math.min(next, diagnostics.due);
        return next;
    }

    PlcReadSnapshotDto step(Job job) {
        if (job.operation == null) {
            if (inputJob(job)) inputBurst = Math.min(MAX_INPUT_BURST, inputBurst + 1);
            else {
                inputBurst = 0;
                regularSinceEvent = job == events ? 0 : Math.min(MAX_REGULAR_BEFORE_EVENT, regularSinceEvent + 1);
            }
        }
        boolean mainAlarm = job.category == Group.ALARM && job != events && !inputJob(job);
        boolean targeted = job.operation != null;
        boolean measuring = job.groups.stream().anyMatch(PlcReadGroup::measurement);
        if (job.sweep == null) {
            var inherited = new ArrayList<PointValue>();
            if (measuring || mainAlarm) {
                if (fresh(recentStateAt, RUN_STATE)) {
                    recentState.stream().filter(p -> !"operationMode".equals(p.field())).forEach(inherited::add);
                }
                if (measuring && fresh(recentAlarmAt, FAULT_STATUS)) inherited.addAll(recentAlarm);
            }
            var blocks=job==diagnostics ? diagnosticBlocks(job.blocks,inherited) : job.blocks;
            job.sweep = new Sweep(blocks, targeted ? job.pinned : policy, targeted ? job.pinnedVersion : version, inherited);
        }
        var sweep = job.sweep;
        if (!sweep.step(this, targeted ? job.operation.expiresAt() : null)) return null;
        job.sweep = null;
        long now = System.nanoTime();
        job.due = Math.max(now, (targeted ? now : sweep.started) + Duration.ofMillis(job.interval).toNanos());
        if (sweep.aborted || targeted && !Instant.now().isBefore(job.operation.expiresAt())) return null;

        if (sweep.transportFailed) {
            // 通信故障立即发布来源离线事实，不把前半批当作完整测量。
            boolean parameterReadback=targeted && job.groups.contains(RUN_PARAMETERS);
            return device.snapshot(false, parameterReadback ? sweep.values : List.of(),
                    parameterReadback ? Group.CONTROL : Group.RUNTIME, sweep.version,
                    parameterReadback ? job.operation.requestId() : null, false,
                    parameterReadback ? job.groups : Set.of(), "TRANSPORT_FAILURE");
        }
        var values = new ArrayList<>(sweep.values);
        boolean aligned = false;
        String reason = null;
        if (measuring && definition.isOperationModeCoversForceBatch()) {
            reason = modeAlignmentIssue(values, now - sweep.started <= Duration.ofMillis(job.interval).toNanos());
            aligned = reason == null;
        }
        if (reason == null && values.subList(sweep.inheritedCount, values.size()).stream().anyMatch(p -> !p.valid()))
            reason = "PARTIAL_READ";
        var snapshot = device.snapshot(sweep.online, values, job.category, sweep.version,
                targeted ? job.operation.requestId() : null, aligned, job.groups, reason);
        if (job.groups.equals(Set.of(RUN_STATE))) {
            recentState = snapshot.points();
            recentStateAt = snapshot.sampledAt();
            diagnosticMotion = sweep.online && sweep.fresh(RUN_STATE) && movingAxis(sweep);
            // 急停需要新鲜的整机状态反馈，运行、故障等状态同样可以申请急停。
            validRunStateAt = sweep.online && sweep.fresh(RUN_STATE)
                    ? sweep.point("systemState", 1).filter(point -> validSystemState(point.value()))
                            .map(PointValue::observedAt).orElse(null) : null;
        }
        if (job==events || mainAlarm) {
            for (var value:values.subList(sweep.inheritedCount,values.size())) {
                var evidence=value.evidence();
                if (evidence==null || evidence.functionCode()!=1 || evidence.address()==null) continue;
                int address=evidence.address();
                if (RoundDiagnosticPoints.SIGNALS.stream().noneMatch(s->s.address()==address)) continue;
                if (value.valid() && value.rawValue()!=null && value.observedAt()!=null) recentCsvBits.put(address,value);
                else recentCsvBits.remove(address);
            }
        }
        if (mainAlarm) {
            recentAlarm = List.copyOf(values.subList(sweep.inheritedCount, values.size()));
            recentAlarmAt = snapshot.sampledAt();
        }
        return snapshot;
    }

    // 同一连续线圈块已有一秒内的日志读数时直接复用，缺位时整块补读。诊断值不反向写入运行状态。
    private List<ModbusTcpDevice.Block> diagnosticBlocks(List<ModbusTcpDevice.Block> blocks,List<PointValue> inherited) {
        if (recentCsvBits.isEmpty()) return blocks;
        var cutoff=Instant.now().minusSeconds(1);
        var needed=new ArrayList<ModbusTcpDevice.Block>();
        for (var block:blocks) {
            if (block.function()!=1 || block.points().stream().anyMatch(p->{
                var latest=recentCsvBits.get(p.getAddress());
                return latest==null || latest.observedAt().isBefore(cutoff);
            })) {
                needed.add(block);
                continue;
            }
            for (var p:block.points()) {
                var value=recentCsvBits.get(p.getAddress());
                inherited.add(new PointValue(p.getId(),p.getField(),1,null,null,null,"",p.getActiveValue(),
                        value.rawValue(),true,value.rawValue(),value.observedAt()));
            }
        }
        return needed;
    }

    private static boolean movingAxis(Sweep state) {
        for (int slot = 1; slot <= 4; slot++) {
            var up = state.value("winchUp", slot);
            var down = state.value("winchDown", slot);
            if (ParameterWriteInterlock.is(up, 1) && ParameterWriteInterlock.is(down, 0)
                    || ParameterWriteInterlock.is(up, 0) && ParameterWriteInterlock.is(down, 1)) return true;
        }
        return false;
    }

    private static String modeAlignmentIssue(List<PointValue> points, boolean timely) {
        var bracket = points.stream().filter(p -> "operationMode".equals(p.field())).toList();
        points.removeIf(p -> "operationMode".equals(p.field()));
        if (bracket.isEmpty()) return "MODE_NOT_OBSERVED";
        var last = bracket.get(bracket.size() - 1);
        if (last.valid()) points.add(last);
        else if (bracket.get(0).valid()) points.add(bracket.get(0));
        if (bracket.size() != 2 || !bracket.get(0).valid() || !last.valid()
                || OperationMode.fromFeedback(last.value()) == null) return "MODE_NOT_OBSERVED";
        if (last.value().compareTo(bracket.get(0).value()) != 0) return "MODE_CHANGED_IN_WINDOW";
        return timely ? null : "MEASUREMENT_WINDOW_EXCEEDED";
    }

    private boolean fresh(Instant at, PlcReadGroup group) {
        if (at == null) return false;
        long age = Duration.between(at, Instant.now()).toMillis();
        return age >= 0 && age <= policy.group(group).intervalMs() + policy.requestTimeoutMs();
    }

    private static boolean validSystemState(java.math.BigDecimal value) {
        try {
            return com.company.project.domain.bo.SystemRealtimeStatusBo.Status.fromD201(value.intValueExact()) != null;
        } catch (ArithmeticException invalid) {
            return false;
        }
    }

    void pauseRuntime() {
        periodic.stream().filter(job -> job.category == Group.RUNTIME).forEach(job -> {
            job.sweep = null;
            job.due = Long.MIN_VALUE;
        });
    }

    static final class Job {
        final Group category;
        final Set<PlcReadGroup> groups;
        final List<ModbusTcpDevice.Block> blocks;
        final long interval;
        final PlcOperationBo operation;
        long due = Long.MIN_VALUE;
        PlcCollectionPolicy pinned;
        Long pinnedVersion;
        Sweep sweep;
        Job(Group category, Set<PlcReadGroup> groups, List<ModbusTcpDevice.Block> blocks,
                long interval, PlcOperationBo operation) {
            this.category = category;
            this.groups = groups;
            this.blocks = blocks;
            this.interval = interval;
            this.operation = operation;
        }
    }

    static final class Sweep {
        final List<PointValue> values;
        final int inheritedCount;
        final PlcCollectionPolicy policy;
        final Long version;
        final long started = System.nanoTime();
        private final List<ModbusTcpDevice.Block> blocks;
        private int index;
        boolean online, aborted, transportFailed;

        Sweep(List<ModbusTcpDevice.Block> blocks, PlcCollectionPolicy policy, Long version, List<PointValue> inherited) {
            this.blocks = blocks;
            this.policy = policy;
            this.version = version;
            this.values = new ArrayList<>(inherited);
            inheritedCount = values.size();
        }

        boolean fresh(PlcReadGroup group) {
            return System.nanoTime() - started <= Duration.ofMillis(policy.group(group).intervalMs()
                    + policy.requestTimeoutMs()).toNanos();
        }

        java.math.BigDecimal value(String field, int slot) {
            return point(field, slot).map(PointValue::value).orElse(null);
        }

        Optional<PointValue> point(String field, int slot) {
            return values.stream().filter(point -> point.valid() && point.value() != null
                    && point.index() == slot && field.equals(point.field())).findFirst();
        }

        boolean step(PlcReadScheduler source, Instant deadline) {
            if (index == blocks.size()) return true;
            long remaining = deadline == null ? policy.requestTimeoutMs()
                    : Duration.between(Instant.now(), deadline).toMillis();
            if (remaining <= 0) {
                aborted = true;
                return true;
            }
            int result = source.device.readBlock(blocks.get(index++),
                    (int)Math.min(policy.requestTimeoutMs(), remaining), values);
            if (result == 0) {
                transportFailed = true;
                source.failed(source.device.transportFailure());
                while (index < blocks.size()) source.device.appendNotRead(values, blocks.get(index++).points());
            } else if (result == 1) {
                online = true;
                source.responded();
            } else {
                aborted = true;
            }
            return transportFailed || aborted || index == blocks.size();
        }
    }
}
