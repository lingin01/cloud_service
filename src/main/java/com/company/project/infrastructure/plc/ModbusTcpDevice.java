package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties.*;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.domain.bo.plc.*;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 单 PLC 网络对象：读写共用一条会话，全部由专用 I/O 工作者调用。 */
public final class ModbusTcpDevice implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ModbusTcpDevice.class);
    record Block(int function, int address, int count, List<Point> points) { }
    private final Device definition;
    private final boolean integerSettings;
    private final ModbusTcpClient client;
    private final List<Block> blocks;
    private final Map<String, Set<String>> expectedRopeSensors;
    @FunctionalInterface public interface ReadObserver {
        void observed(Instant at,byte[] request,byte[] response,String error) throws IOException;
    }
    private final ReadObserver readObserver;
    private final String sessionId = UUID.randomUUID().toString();
    private int transaction;
    // 用时钟生成序号起点，之后按批递增。实际采样时间另行记录。
    private long sequence = System.currentTimeMillis() * 1000L;

    void continueSequenceFrom(ModbusTcpDevice previous) {
        sequence = Math.max(sequence, previous.sequence);
    }
    private int failures;
    private long nextPollAt;
    private volatile boolean closed;

    public ModbusTcpDevice(Device definition) {
        this(definition,null);
    }
    public ModbusTcpDevice(Device definition,ReadObserver readObserver) {
        this.definition = definition;
        integerSettings=PlcParameterMapping.isInteger(definition);
        var sensors = new HashMap<String, Set<String>>();
        for (Point point : definition.getPoints()) {
            if (point.isEnabled() && "ropeTension".equals(point.getField())
                    && point.getWinchId() != null && !point.getWinchId().isBlank()
                    && point.getSensorId() != null && !point.getSensorId().isBlank()) {
                sensors.computeIfAbsent(point.getWinchId(), unused -> new HashSet<>()).add(point.getSensorId());
            }
        }
        this.expectedRopeSensors = sensors;
        this.readObserver=readObserver;
        client = new ModbusTcpClient(definition.getHost(), definition.getPort());
        blocks = buildReadBlocks(definition.getPoints(), definition.getMaxReadRegisters());
    }
    public String id() { return definition.getId(); }
    String sessionId() { return sessionId; }
    Long mappingVersion() { return definition.getConfigurationVersion(); }
    boolean integerSettings() { return integerSettings; }
    public boolean due(long now) { return now >= nextPollAt; }

    private String transportFailure;
    String transportFailure() { return transportFailure; }
    boolean connected() { return client.connected(); }
    void disconnect() { client.close(); }

    // 每步只读一帧。协议异常表示 PLC 已应答，该组的点仍然无效。
    int readBlock(Block block, int timeoutMs, List<PlcReadSnapshotDto.PointValue> results) {
        if (closed || Thread.currentThread().isInterrupted()) return -1;
        var values = new ArrayList<PlcReadSnapshotDto.PointValue>();
        try {
            byte[] request = ModbusTcpCodec.read(nextTransaction(), definition.getUnitId(),
                    block.function(), block.address(), block.count());
            byte[] data = exchangeRead(request, Duration.ofMillis(timeoutMs));
            Instant at = Instant.now();
            for (Point p : block.points()) {
                int offset = p.getAddress() - block.address();
                boolean bits = block.function() <= 2;
                var number = ModbusTcpCodec.decode(p, data, offset, bits);
                if (integerSettings) number=PlcParameterMapping.validReadValue(p.getField(),number);
                values.add(new PlcReadSnapshotDto.PointValue(p.getId(), p.getField(), p.getIndex(), p.getRopeId(),
                        p.getSensorId(), p.getWinchId(), p.getUnit(), p.getActiveValue(), number, number != null,
                        ModbusTcpCodec.decodeRaw(p, data, offset, bits), at,evidence(p,number)));
            }
            results.addAll(values);
            if (failures > 0) log.info("设备 {} 已恢复 PLC 通信", id());
            failures = 0;
            transportFailure = null;
            return 1;
        } catch (ModbusTcpCodec.DeviceException rejected) {
            transportFailure = null;
            appendInvalid(results, block.points());
            return 1;
        } catch (IOException | RuntimeException failure) {
            client.close();
            if (failures == 0) log.warn("设备 {} PLC 请求失败：{}", id(), failure.getClass().getSimpleName());
            failures = 1;
            transportFailure = failure.getClass().getSimpleName();
            appendInvalid(results, block.points());
            return 0;
        }
    }

    PlcReadSnapshotDto snapshot(boolean online, List<PlcReadSnapshotDto.PointValue> values,
            PlcAcquisition.Group group, Long policyVersion, String requestId, boolean aligned, Set<PlcReadGroup> readGroups, String qualityReason) {
        Instant modeAt = values.stream().filter(p -> "operationMode".equals(p.field()) && p.valid())
                .map(PlcReadSnapshotDto.PointValue::observedAt).filter(Objects::nonNull).findFirst().orElse(null);
        return new PlcReadSnapshotDto(id(), online, ++sequence, Instant.now(), values,
                aligned, modeAt, new PlcAcquisition(group, sessionId, policyVersion, requestId, readGroups,
                        qualityReason, definition.getConfigurationVersion(), expectedRopeSensors));
    }

    /** 在一次轮询预算内顺序读取各点位组，允许在线快照带有部分无效点。 */
    public PlcReadSnapshotDto poll(BooleanSupplier emergencyWaiting) {
        if (closed) return null;
        long deadline = System.nanoTime() + Duration.ofMillis(definition.getTimeoutMs()).toNanos();
        List<PlcReadSnapshotDto.PointValue> values = new ArrayList<>();
        boolean online = false;
        Instant operationModeObservedAt = null;
        Exception transportError = null;
        for (Block block : blocks) {
            if (closed || Thread.currentThread().isInterrupted()) return null;
            if (emergencyWaiting.getAsBoolean()) {
                // 给急停让路不等于通信失败，不发布一帧伪离线数据。
                nextPollAt = System.nanoTime() + Duration.ofMillis(50).toNanos();
                return null;
            }
            // 总预算已用完，后续分组保留点位身份并标记读数无效。
            if (System.nanoTime() >= deadline) {
                client.close();
                appendInvalid(values, block.points());
                continue;
            }
            try {
                byte[] request = ModbusTcpCodec.read(nextTransaction(), definition.getUnitId(),
                        block.function(), block.address(), block.count());
                byte[] data = exchangeRead(request,Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
                online = true;
                Instant readAt = Instant.now();
                for (Point point : block.points()) {
                    java.math.BigDecimal number = ModbusTcpCodec.decode(point, data,
                            point.getAddress() - block.address(), block.function() <= 2);
                    if (integerSettings) number=PlcParameterMapping.validReadValue(point.getField(),number);
                    values.add(new PlcReadSnapshotDto.PointValue(point.getId(), point.getField(), point.getIndex(),
                            point.getRopeId(), point.getSensorId(), point.getWinchId(), point.getUnit(),
                            point.getActiveValue(), number, number != null,
                            ModbusTcpCodec.decodeRaw(point, data, point.getAddress() - block.address(), block.function() <= 2),
                            readAt,evidence(point,number)));
                    if ("operationMode".equals(point.getField()) && number != null)
                        operationModeObservedAt = readAt;
                }
            } catch (ModbusTcpCodec.DeviceException rejected) {
                // 设备有效返回异常，当前测点无效；不伪造数值，也不把点位错误当作硬件故障码。
                online = true;
                appendInvalid(values, block.points());
            } catch (IOException | RuntimeException unavailable) {
                transportError = unavailable;
                client.close();
                appendInvalid(values, block.points());
            }
        }
        // 本轮收到过PLC响应即在线；失败分组只通过各点的valid标记反映。
        if (!online && failures == 0) {
            String reason = blocks.isEmpty() ? "没有启用的读取点位"
                    : transportError instanceof java.net.ConnectException ? "无法建立 TCP 连接"
                    : transportError instanceof java.net.SocketTimeoutException ? "等待 PLC 响应超时"
                    : transportError instanceof java.io.EOFException ? "对端在返回完整 Modbus 响应前关闭连接"
                    : "本轮未收到有效 Modbus 响应";
            log.warn("设备 {} 未取得 PLC 响应，地址 {}:{}，原因 {}", id(), definition.getHost(), definition.getPort(), reason);
        } else if (online && failures > 0) {
            log.info("设备 {} 已恢复 PLC 通信", id());
        }
        failures = online ? 0 : Math.min(failures + 1, 4);
        nextPollAt = System.nanoTime() + Duration.ofMillis(online ? definition.getPollIntervalMs()
                : 1000L << Math.max(0, failures - 1)).toNanos();
        return new PlcReadSnapshotDto(id(), online, ++sequence, Instant.now(), values,
                definition.isOperationModeCoversForceBatch(), operationModeObservedAt,
                new PlcAcquisition(PlcAcquisition.Group.LEGACY,sessionId,null,null,Set.of(PlcReadGroup.values()),null,
                        definition.getConfigurationVersion(), expectedRopeSensors));
    }
    /** 现场诊断观察器复用这次请求与响应，同时可记录读取异常。 */
    private byte[] exchangeRead(byte[] request,Duration timeout) throws IOException {
        byte[] response=null;String error=null;
        try {
            response=client.exchange(request,timeout);
            return ModbusTcpCodec.readData(request,response);
        }catch(IOException|RuntimeException failure){error=failure.getClass().getSimpleName()+": "+failure.getMessage();throw failure;}
        finally{if(readObserver!=null)readObserver.observed(Instant.now(),request,response,error);}
    }

    /** 逐子写校验回显并记录已确认数量，供上层判断部分写入。 */
    public PlcOperationResultBo write(PlcOperationBo operation, BooleanSupplier emergencyWaiting) {
        return write(operation, emergencyWaiting, definition.getTimeoutMs(), false);
    }

    PlcOperationResultBo write(PlcOperationBo operation, BooleanSupplier emergencyWaiting, int timeoutMs,
                               boolean requireExistingConnection) {
        transportFailure = null;
        if (!Instant.now().isBefore(operation.expiresAt())) return result(operation, false, false, 0, "COMMAND_EXPIRED");
        if ("update_cleaning_parameters".equals(operation.type())) {
            if (!integerSettings && PlcParameterMapping.requiresIntegerLayout(definition)
                    || integerSettings && !matchesParameterWrite(operation))
                return result(operation,false,false,0,"PLC_CONFIGURATION_CHANGED");
        }
        // 整次操作在发包前核对设备上限，避免前几个子写已发送后才发现后续批次过大。
        if (operation.writes().stream().anyMatch(write -> write.functionCode() == 16
                && write.registers().size() > definition.getMaxWriteRegisters()))
            return result(operation, false, false, 0, "PLC_WRITE_REGISTER_LIMIT_EXCEEDED");
        return writeRequests(operation, operation.writes(), emergencyWaiting, timeoutMs, requireExistingConnection, null);
    }

    /** 只提交刚才已全数获得 D 寄存器应答的请求。结果计数始终是已确认的参数寄存器数。 */
    PlcOperationResultBo commitParameters(PlcOperationResultBo staged, BooleanSupplier emergencyWaiting, int timeoutMs,
                                          Supplier<String> blockedReason) {
        transportFailure = null;
        var op = staged.operation();
        var evidence = staged.parameterWrites();
        if (!staged.success() || staged.confirmedWrites() != 8 || !matchesParameterWrite(op) || evidence == null
                || !sessionId.equals(evidence.session()) || !Objects.equals(op.mappingVersion(), evidence.mappingVersion())
                || !op.writes().equals(evidence.writes()))
            return new PlcOperationResultBo(op, false, false, staged.confirmedWrites(), PlcOperationResultBo.NOT_SUBMITTED,
                    staged.requestSent(), Instant.now(), false, evidence, "八项参数的同次写入应答尚未核实，本次未触发 PLC 采用。");
        var trigger = PlcParameterMapping.commitWrite(definition);
        var response = writeRequests(op, List.of(trigger), emergencyWaiting, timeoutMs, true, blockedReason);
        boolean unknown = response.uncertain() || response.code().startsWith("PLC_WRITE_REJECTED_")
                && !Set.of("PLC_WRITE_REJECTED_1", "PLC_WRITE_REJECTED_2", "PLC_WRITE_REJECTED_3",
                "PLC_WRITE_REJECTED_6").contains(response.code());
        String code = response.success() ? PlcOperationResultBo.COMMIT_CONFIRMED
                : unknown ? PlcOperationResultBo.COMMIT_UNKNOWN : PlcOperationResultBo.NOT_SUBMITTED;
        String detail = response.success() ? "参数已下发。"
                : unknown ? "M20 已发送，执行结果待确认，请核对原请求。"
                : response.detail() != null ? response.detail() + "，本次未触发 PLC 采用。"
                : "参数寄存器已写入，PLC 提交未完成（" + response.code() + "）。";
        return new PlcOperationResultBo(op, response.success(), unknown, staged.confirmedWrites(),
                code, true, response.completedAt(), false, staged.parameterWrites(), detail);
    }

    private PlcOperationResultBo writeRequests(PlcOperationBo operation, List<PlcOperationBo.Write> writes,
            BooleanSupplier emergencyWaiting, int timeoutMs, boolean requireExistingConnection, Supplier<String> blockedReason) {
        int confirmed = 0;
        for (PlcOperationBo.Write write : writes) {
            if (closed || Thread.currentThread().isInterrupted())
                return result(operation, false, confirmed > 0, confirmed, "SERVICE_STOPPED");
            if (!Instant.now().isBefore(operation.expiresAt()))
                return result(operation, false, confirmed > 0, confirmed, "COMMAND_EXPIRED");
            // 普通操作在两次子写之间给同设备的急停让路。
            if (!operation.emergency() && emergencyWaiting.getAsBoolean())
                return result(operation, false, confirmed > 0, confirmed, "INTERRUPTED_BY_EMERGENCY");
            var sent = new java.util.concurrent.atomic.AtomicBoolean();
            try {
                byte[] request = ModbusTcpCodec.write(nextTransaction(), definition.getUnitId(), write);
                if (blockedReason != null) {
                    String reason = blockedReason.get();
                    if (reason != null) return new PlcOperationResultBo(operation, false, false, 0,
                            PlcOperationResultBo.NOT_SUBMITTED, false, Instant.now(), false, null, reason);
                }
                long remaining = Math.max(1, Duration.between(Instant.now(), operation.expiresAt()).toMillis());
                byte[] response = client.exchange(request, Duration.ofMillis(Math.min(timeoutMs, remaining)),
                        requireExistingConnection, () -> sent.set(true));
                ModbusTcpCodec.checkWrite(request, response);
                confirmed++;
            } catch (ModbusTcpCodec.DeviceException rejected) {
                return new PlcOperationResultBo(operation, false, confirmed > 0, confirmed,
                        "PLC_WRITE_REJECTED_" + rejected.code(), true);
            } catch (IOException | RuntimeException unknown) {
                transportFailure = unknown.getClass().getSimpleName();
                client.close();
                // 超时／断线可能发生在 PLC 收到请求之后，不擅自重发或声称未执行。
                boolean sentAny = sent.get() || confirmed > 0;
                return new PlcOperationResultBo(operation, false, sentAny, confirmed,
                        sentAny ? "PLC_WRITE_UNCONFIRMED" : "PLC_WRITE_NOT_SENT", sentAny);
            }
        }
        return result(operation, true, false, confirmed, "PLC_WRITE_CONFIRMED");
    }

    private boolean matchesParameterWrite(PlcOperationBo operation) {
        if (!id().equals(operation.deviceId()) || !PlcParameterMapping.writable(definition)
                || operation.settings()==null || operation.writes().size()!=8
                || operation.mappingVersion()==null || !operation.mappingVersion().equals(definition.getConfigurationVersion())) return false;
        try { return PlcParameterMapping.writes(operation.settings()).equals(operation.writes()); }
        catch (IllegalArgumentException | ArithmeticException invalid) { return false; }
    }

    private static PlcOperationResultBo result(PlcOperationBo op, boolean success, boolean uncertain, int count, String code) {
        return new PlcOperationResultBo(op, success, uncertain, count, code);
    }
    private int nextTransaction() { transaction = (transaction + 1) & 65535; return transaction; }
    private PlcPointEvidence evidence(Point point, java.math.BigDecimal value) {
        var category=point.getReadGroup()==null?PlcAcquisition.Group.LEGACY:point.getReadGroup();
        var group=point.getReadGroupKey()==null?PlcReadGroup.legacy(point.getField(),category):point.getReadGroupKey();
        if ("emergencyWriteValue".equals(point.getField())) group=PlcReadGroup.EMERGENCY_FEEDBACK;
        var height="encoderCount".equals(point.getField()) && value!=null
                && PlcEngineering.hasHeightCalibration(definition,point.getIndex())
                ? PlcEngineering.height(definition,point.getIndex(),value) : null;
        return new PlcPointEvidence(group,point.getSymbol(),point.getAddress(),point.getFunctionCode(),
                point.getDataType()==null?null:point.getDataType().name(),point.getRawUnit(),point.getEncoding(),
                point.getLogMode(),height,point.getByteOrder()==null?null:point.getByteOrder().name(),
                point.getScale(),point.getOffset());
    }

    void appendInvalid(List<PlcReadSnapshotDto.PointValue> values, List<Point> points) {
        var observedAt=Instant.now();
        points.forEach(p -> values.add(missing(p,observedAt)));
    }

    void appendNotRead(List<PlcReadSnapshotDto.PointValue> values, List<Point> points) {
        points.forEach(p -> values.add(missing(p,null)));
    }

    private PlcReadSnapshotDto.PointValue missing(Point p,Instant observedAt) {
        return new PlcReadSnapshotDto.PointValue(p.getId(),p.getField(),p.getIndex(),p.getRopeId(),
                p.getSensorId(),p.getWinchId(),p.getUnit(),p.getActiveValue(),null,false,null,observedAt,evidence(p,null));
    }
    /** 仅合并同功能码的相邻或重叠点位，且每组满足读取宽度限制。 */
    static List<Block> buildReadBlocks(List<Point> points, int maxReadRegisters) {
        List<Point> sorted = points.stream().filter(Point::isEnabled)
                .sorted(Comparator.comparingInt(Point::getFunctionCode).thenComparingInt(Point::getAddress)).toList();
        List<Block> result = new ArrayList<>();
        for (Point p : sorted) {
            int width = p.getFunctionCode() <= 2 ? 1 : p.getDataType().words();
            int limit = p.getFunctionCode() <= 2 ? 2000 : maxReadRegisters;
            if (width > limit) throw new IllegalArgumentException("PLC 单个测点超过设备读取寄存器上限");
            if (!result.isEmpty()) {
                Block last = result.get(result.size() - 1);
                int end = Math.max(last.address() + last.count(), p.getAddress() + width);
                if (last.function() == p.getFunctionCode() && p.getAddress() <= last.address() + last.count()
                        && end - last.address() <= limit) {
                    List<Point> merged = new ArrayList<>(last.points()); merged.add(p);
                    result.set(result.size() - 1, new Block(last.function(), last.address(), end - last.address(), List.copyOf(merged)));
                    continue;
                }
            }
            result.add(new Block(p.getFunctionCode(), p.getAddress(), width, List.of(p)));
        }
        return List.copyOf(result);
    }
    @Override public void close() { closed = true; client.close(); }
}
