package com.company.project.service.cleaning;

import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.ForceDisplaySettings.MarkerRange;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** 同一采集批的两条消费路径共享规则快照和已经生成的标识值。 */
final class ForceDisplayResolver {
    // 有序缓冲上限4096，加上已完成批次和每台设备可合并的实时最新批次。
    private static final int MAX_CACHED_BATCHES = 8192;
    private static final BigInteger DIGEST_BOUND = BigInteger.ONE.shiftLeft(256);
    private static final BigDecimal STORAGE_BOUND = new BigDecimal("100000000000000");
    private final Map<Batch, Resolution> resolutions = new LinkedHashMap<>();

    private record Batch(String deviceId, String session, long sequence, Instant observedAt) { }
    private record Channel(String winchId, String componentId, boolean motor) { }
    private record Reading(BigDecimal actual, BigDecimal signed, BigDecimal display, boolean valid) { }

    private synchronized Resolution resolution(Batch batch, Object settings) {
        var existing = resolutions.get(batch);
        if (existing != null) return existing;
        ForceDisplaySettings configured;
        try {
            configured = ForceDisplaySettings.fromConfiguration(settings);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            configured = null;
        }
        if (resolutions.size() >= MAX_CACHED_BATCHES) {
            var oldest = resolutions.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        var created = new Resolution(batch, configured);
        resolutions.put(batch, created);
        return created;
    }

    TelemetrySample apply(PlcDeviceSnapshotBo raw, TelemetrySample sample, TelemetrySample previous, Object configured) {
        OperationMode observed = raw.online() ? raw.points().stream()
                .filter(point -> point.valid() && point.value() != null && point.index() == 1 && "operationMode".equals(point.field()))
                .findFirst().map(point -> OperationMode.fromFeedback(point.value())).orElse(null) : null;
        OperationMode lastMode = observed == null && previous != null
                ? previous.lastObservedOperationMode() == null ? previous.operationMode() : previous.lastObservedOperationMode()
                : observed;
        Instant lastAt = observed == null ? previous == null ? null : previous.operationModeSampledAt()
                : raw.operationModeObservedAt() == null ? raw.sampledAt() : raw.operationModeObservedAt();
        // 非同组且尚未确认同步的有效反馈可改变模式标签；这批的力值归属仍留空。
        OperationMode sampleMode = raw.operationModeAligned() ? observed : null;
        String session = raw.acquisition().sessionId() == null ? sample.captureId() : raw.acquisition().sessionId();
        var batch = new Batch(raw.deviceId(), session, raw.sequence(), raw.sampledAt());
        var resolution = resolution(batch, configured);
        boolean grouped=raw.acquisition().mappingVersion()!=null && !raw.acquisition().readGroups().isEmpty();
        var observedPoints = new HashMap<Channel,PlcDeviceSnapshotBo.Point>();
        var duplicates = new java.util.HashSet<Channel>();
        for (var point:raw.points()) {
            boolean motor="winchTorque".equals(point.field());
            if (!motor && !"ropeTension".equals(point.field())) continue;
            var channel=new Channel(point.winchId(),motor?point.winchId():point.sensorId(),motor);
            if (observedPoints.putIfAbsent(channel,point)!=null) duplicates.add(channel);
        }
        duplicates.forEach(observedPoints::remove);
        var ropes = sample.ropes().stream().map(rope -> {
            if (rope.sensorId()==null || rope.sensorId().isBlank()) return rope.withDisplayTension(null);
            var channel = new Channel(rope.winchId(),rope.sensorId(),false);
            var point=observedPoints.get(channel);
            boolean fresh=SamplingEvidence.fresh(point,raw.sampledAt());
            boolean valid=rope.valid() && (!grouped || fresh && raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE));
            boolean recent=point!=null && point.observedAt()!=null && !point.observedAt().isAfter(raw.sampledAt())
                    && !point.observedAt().isBefore(raw.sampledAt().minusSeconds(5));
            String reason=raw.online() && recent && (!grouped || raw.acquisition().readGroups().contains(PlcReadGroup.SENSOR_FORCE))
                    ? rope.invalidReason() : null;
            if (reason!=null)
                return new TelemetrySample.RopeSample(rope.ropeId(),rope.sensorId(),rope.winchId(),null,false,rope.signedTensionKg(),null,point.observedAt(),reason);
            var value = resolution.reading(sampleMode,channel,valid?rope.tension():null,valid?rope.signedTensionKg():null,valid);
            return new TelemetrySample.RopeSample(rope.ropeId(),rope.sensorId(),rope.winchId(),
                    value.actual(),value.valid(),value.signed(),value.display(),fresh ? point.observedAt() : null,null);
        }).toList();
        var winches = sample.winches().stream().map(winch -> {
            if (winch.winchId()==null || winch.winchId().isBlank()) return winch.withDisplayTorque(null);
            var channel=new Channel(winch.winchId(),winch.winchId(),true);
            boolean valid=winch.torqueValid() && (!grouped || raw.acquisition().readGroups().contains(PlcReadGroup.MOTOR_FORCE)
                    && SamplingEvidence.fresh(observedPoints.get(channel),raw.sampledAt()));
            var value = resolution.reading(sampleMode,channel,valid?winch.torqueKg():null,valid?winch.signedTorqueKg():null,valid);
            return new TelemetrySample.WinchSample(winch.winchId(),winch.heightMeters(),winch.speed(),winch.tensionAverage(),
                    winch.online(),winch.running(),winch.faultCode(),value.actual(),value.valid(),winch.heightValid(),
                    winch.speedValid(),winch.status(),winch.direction(),winch.validTensionCount(),value.display(),value.signed());
        }).toList();
        return sample.withForceReadings(ropes, winches)
                .withForcePolicy(sampleMode, lastMode, lastAt, resolution.settings == null ? null : resolution.settings.version());
    }

    private static final class Resolution {
        private final Batch batch;
        private final ForceDisplaySettings settings;
        private final Map<Channel, Reading> readings = new HashMap<>();

        private Resolution(Batch batch, ForceDisplaySettings settings) {
            this.batch = batch;
            this.settings = settings;
        }

        private synchronized Reading reading(OperationMode mode,Channel channel,BigDecimal actual,
                                             BigDecimal signed,boolean valid) {
            return readings.computeIfAbsent(channel,identity -> new Reading(actual,signed,
                    valid?display(mode,identity,actual):null,valid));
        }

        private BigDecimal display(OperationMode mode, Channel channel, BigDecimal actual) {
            if (mode == null || actual == null) return null;
            BigDecimal stored = actual.setScale(6, RoundingMode.HALF_UP);
            if (stored.compareTo(STORAGE_BOUND) >= 0) return null;
            if (mode == OperationMode.MANUAL) return actual;
            if (settings == null) return null;
            BigDecimal lower = channel.motor() ? settings.motorLowerKg() : settings.sensorLowerKg();
            MarkerRange range = channel.motor() ? settings.motorMarkerRange() : settings.sensorMarkerRange();
            BigDecimal trigger = range != null && range.triggerKg() != null ? range.triggerKg()
                    : channel.motor() ? settings.motorUpperKg() : settings.sensorUpperKg();
            var upperTrigger = range != null && range.upperTrigger() != null ? range.upperTrigger() : settings.upperTrigger();
            if (actual.compareTo(lower) < 0) {
                if (settings.lowerPolicy() == null) return null;
                return settings.lowerPolicy() == ForceDisplaySettings.LowerPolicy.FLOOR ? lower : actual;
            }
            int relation = actual.compareTo(trigger);
            if (relation < 0 || relation == 0 && upperTrigger == ForceDisplaySettings.UpperTrigger.ABOVE)
                return actual;
            if (upperTrigger == null) return null;
            if (range == null || batch.session() == null || channel.componentId() == null || channel.componentId().isBlank())
                return null;
            return marker(channel, range);
        }

        private BigDecimal marker(Channel channel, MarkerRange range) {
            return range.minimumKg().add(range.stepKg().multiply(new BigDecimal(index(channel, range.candidateCount()))));
        }

        /** 稳定身份选中离散候选项。拒绝余数区，避免取模偏差，重试使用同一标识。 */
        private BigInteger index(Channel channel, BigInteger count) {
            MessageDigest digest = sha256();
            byte[] seed = digest.digest(frame("SMARTWASH_FORCE_V1", batch.deviceId(), batch.session(),
                    Long.toString(batch.sequence()), channel.winchId(), channel.componentId(),
                    Boolean.toString(channel.motor()), Long.toString(settings.version())));
            BigInteger ceiling = DIGEST_BOUND.subtract(DIGEST_BOUND.mod(count));
            for (int counter = 0; ; counter++) {
                digest.update(seed);
                BigInteger candidate = new BigInteger(1, digest.digest(ByteBuffer.allocate(Integer.BYTES).putInt(counter).array()));
                if (candidate.compareTo(ceiling) < 0) return candidate.mod(count);
            }
        }
    }

    private static byte[] frame(String... parts) {
        var value = new StringBuilder();
        for (String part : parts) {
            String normalized = part == null ? "" : part;
            value.append(normalized.length()).append(':').append(normalized);
        }
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("无法初始化采样标识生成", unavailable);
        }
    }
}
