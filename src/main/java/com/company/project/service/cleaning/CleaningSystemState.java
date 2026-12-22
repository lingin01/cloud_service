package com.company.project.service.cleaning;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.plc.PlcOperationResultBo;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcEngineering;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
/** 按 PLC 设备维护最新业务快照、页面实时视图和兼容参数视图。 */
final class CleaningSystemState {
    // 从首次离线采样起计算，仅延迟页面的离线确认，不改变原始采集状态。
    private static final Duration DISCONNECT_DEBOUNCE = Duration.ofSeconds(3);
    private final SamplingEvidence evidence;
    private final Map<String,EncoderHealth> encoders=new HashMap<>();
    private final HomeMeasuredHeights heights=new HomeMeasuredHeights();

    synchronized void restoreEncoders(String source,EncoderHealth.State saved) {
        if(encoders.containsKey(source)) return;
        var health=new EncoderHealth();
        health.restore(saved);
        encoders.put(source,health);
    }

    synchronized Optional<TelemetrySample> display(String source) {
        var view=realtime(source);
        var health=encoders.get(source);
        return health==null?view:view.map(health::forDisplayOrDetail);
    }

    Map<String,LastMeasuredHeight> heights(String source,Map<String,LastMeasuredHeight> previous) {
        return heights.latest(source,previous);
    }

    CleaningSystemState() { this(new SamplingEvidence()); }
    CleaningSystemState(SamplingEvidence evidence) { this.evidence = evidence; }
    // 本批换算后的业务快照，供下一批速度、状态和断连处理使用。
    private final Map<String, TelemetrySample> latest = new HashMap<>();
    // 页面可以显示保留的高度和速度，同时保留本批数据的有效性标志。
    private final Map<String, TelemetrySample> realtime = new HashMap<>();
    private final Map<String, EnumMap<OperationMode, TelemetrySample>> displayedForces = new HashMap<>();
    // 区分上次会话恢复的占位快照与当前会话已经接收的采样。
    private final Set<String> restored=new HashSet<>();
    private final Map<String,String> sessions=new HashMap<>();
    private final Map<String,java.time.Instant> disconnectedSince=new HashMap<>();
    private final Map<String, CleaningSettingsViewBo> settings = new HashMap<>();
    synchronized boolean canUpdate(PlcDeviceSnapshotBo raw) {
        var old = latest.get(raw.deviceId());
        return old == null || restored.contains(raw.deviceId()) || SamplingEvidence.Batch.from(raw).newerThan(
                new SamplingEvidence.Batch(sessions.get(raw.deviceId()), old.sequence(), old.sampledAt()));
    }
    /** 仅有业务快照时更新状态，实时视图直接使用该快照。 */
    synchronized boolean update(TelemetrySample sample) {
        return update(sample,null);
    }
    /** 在同一临界区内更新业务快照和页面视图，返回本批是否被接纳。 */
    synchronized boolean update(TelemetrySample sample,com.company.project.domain.bo.plc.PlcDeviceSnapshotBo raw) {
        return update(sample,raw,null,null);
    }

    synchronized boolean update(TelemetrySample sample,PlcDeviceSnapshotBo raw,PlcAccessProperties.Device calibration,
                                TelemetrySample fallback) {
        var old=latest.get(sample.deviceId());
        // 当前会话按序号去重，第一批新采样可覆盖上次会话的占位快照。
        String session=raw==null?null:raw.acquisition().sessionId();
        String before=sessions.get(sample.deviceId());
        boolean sameSession=session==null || before==null || session.equals(before);
        if (old != null && !restored.contains(sample.deviceId()) && (sample.sampledAt().isBefore(old.sampledAt())
                || sameSession && sample.sequence() <= old.sequence())) return false;
        if (session!=null) sessions.put(sample.deviceId(),session);
        restored.remove(sample.deviceId());
        var prior=realtime.getOrDefault(sample.deviceId(), fallback);
        if (raw!=null) {
            if (raw.online()) disconnectedSince.remove(sample.deviceId());
            else {
                var previous = old == null ? prior : old;
                if (previous != null && previous.status() != null && previous.status().online()) {
                    disconnectedSince.putIfAbsent(sample.deviceId(), raw.sampledAt());
                }
            }
        }
        latest.put(sample.deviceId(), sample);
        var speed=displaySpeed(sample,raw,calibration,prior==null?null:prior.speedDisplay(),false);
        boolean mapped = raw != null && sample.speedDisplay() != null;
        var forcePrior = mapped ? evidence.trustedForces(raw, sample)
                : lastForces(sample.deviceId(), sample.effectiveOperationMode(), prior);
        if (raw != null && !raw.online() && forcePrior == null && prior != null) forcePrior = prior;
        var reading = mapped && evidence.replaceForces(raw) ? SamplingEvidence.withoutForces(sample) : sample;
        var view = (raw==null ? reading : RealtimeEncoderFilter.project(reading,prior==null?reading:prior,forcePrior)).withSpeedDisplay(speed);
        if(raw!=null) {
            // 只在展示通道应用异常标记，控制、原码和其他实时字段沿用本批数据。
            var health=encoders.computeIfAbsent(sample.deviceId(),k->new EncoderHealth());
            health.observe(raw,sample);
            var checked=health.forHistory(sample);
            view=view.withSpeedDisplay(SameFrameSpeed.forPage(raw,checked,speed));
            var own=LastMeasuredHeight.fromRaw(raw,checked,calibration);
            heights.observe(sample.deviceId(),LastMeasuredHeight.forDisplay(checked,own));
        }
        realtime.put(sample.deviceId(),view);
        if (!mapped && (sample.operationMode()!=null || sample.lastObservedOperationMode()!=null))
            displayedForces.computeIfAbsent(sample.deviceId(),device -> new EnumMap<>(OperationMode.class))
                    .put(sample.effectiveOperationMode(),view);
        return true;
    }
    /** 提供最新业务快照作为下一批换算输入。 */
    synchronized Optional<TelemetrySample> latest(String deviceId) { return Optional.ofNullable(latest.get(deviceId)); }
    /** 优先提供页面实时视图，尚未投影时使用已有业务快照。 */
    synchronized Optional<TelemetrySample> realtime(String deviceId) {
        return realtime(deviceId,java.time.Instant.now());
    }

    synchronized Optional<TelemetrySample> realtime(String deviceId,java.time.Instant now) {
        var sample=realtime.getOrDefault(deviceId,latest.get(deviceId));
        var since=disconnectedSince.get(deviceId);
        if (sample!=null && sample.status()!=null && !sample.status().online()
                && since!=null && now.isBefore(since.plus(DISCONNECT_DEBOUNCE))) {
            var old=sample.status();
            sample=sample.withStatus(new SystemRealtimeStatusBo(old.systemStatus(),false,false,false,
                    old.faultCode(),"STOP",SystemRealtimeStatusBo.DISCONNECT_DEBOUNCE_SOURCE,
                    old.plcValues(),old.activePlcFaultCodes()));
        }
        return Optional.ofNullable(sample);
    }
    /** 标识是否还在使用重启前的恢复快照。 */
    synchronized boolean isRestored(String device){return restored.contains(device);}
    /** 首帧到达前保留上次留存的值，当前连接尚未确认。 */
    synchronized void restore(TelemetrySample sample) {
        if(latest.containsKey(sample.deviceId()))return;
        var prior = sample.status();
        boolean maintenance=prior!=null&&prior.systemStatus()==SystemRealtimeStatusBo.Status.MAINTENANCE;
        var status=new SystemRealtimeStatusBo(maintenance?SystemRealtimeStatusBo.Status.MAINTENANCE:SystemRealtimeStatusBo.Status.OFFLINE,
                false,false,false,prior==null?null:prior.faultCode(),"STOP",prior==null?"UNKNOWN":prior.source(),
                prior==null?Map.of():prior.plcValues(),prior==null?Set.of():prior.activePlcFaultCodes());
        Set<String> retained = new HashSet<>(sample.retainedRealtimeValues());
        if (sample.heightValid() && sample.ringHeightMeters() != null) retained.add("SYSTEM/HEIGHT");
        sample.winches().stream().filter(winch -> winch.heightValid() && winch.heightMeters() != null)
                .forEach(winch -> retained.add(winch.winchId() + "/HEIGHT"));
        if (sample.operationMode() != null && sample.operationMode() == sample.effectiveOperationMode()) {
            sample.winches().stream().filter(w -> w.displayTorqueKg() != null)
                    .forEach(w -> retained.add(w.winchId() + "/MOTOR_FORCE"));
            sample.ropes().stream().filter(r -> r.displayTensionKg() != null)
                    .forEach(r -> retained.add("FORCE/" + r.winchId() + "/" + r.sensorId() + "/" + r.ropeId()));
        }
        var winches=sample.winches().stream().map(w->new TelemetrySample.WinchSample(w.winchId(),w.heightMeters(),w.speed(),w.tensionAverage(),
                false,false,w.faultCode(),w.torqueKg(),false,false,false,maintenance?"MAINTENANCE":"OFFLINE","STOP",0,
                w.displayTorqueKg(),null)).toList();
        var ropes=sample.ropes().stream().map(r->new TelemetrySample.RopeSample(r.ropeId(),r.sensorId(),r.winchId(),r.tension(),
                false,null,r.displayTensionKg(),r.observedAt())).toList();
        latest.put(sample.deviceId(),new TelemetrySample(sample.deviceId(),sample.sequence(),sample.sampledAt(),ropes,winches,sample.groupAverageTension(),
                sample.groupAverageSpeed(),sample.groupAverageHeight(),sample.heightSpread(),status,sample.ringHeightMeters(),false,0,0,
                sample.groupSpeedMetersPerMinute(),sample.captureId(),retained,false,null,
                sample.lastObservedOperationMode()==null?sample.operationMode():sample.lastObservedOperationMode(),
                sample.operationModeSampledAt(),sample.forceRuleVersion()));
        restored.add(sample.deviceId());
        var speed=displaySpeed(sample,null,null,null,true);
        realtime.put(sample.deviceId(),latest.get(sample.deviceId()).withSpeedDisplay(speed));
    }
    private TelemetrySample lastForces(String device, OperationMode mode, TelemetrySample fallback) {
        var byMode=displayedForces.get(device);
        var stored=byMode==null?null:byMode.get(mode);
        return stored!=null?stored:fallback!=null&&fallback.effectiveOperationMode()==mode?fallback:null;
    }

    /** 单独的 M10 采集先于力值帧更新时，按新模式重新选择保留展示力。 */
    synchronized TelemetrySample withObservedMode(TelemetrySample sample, OperationMode mode, Instant observedAt) {
        if (mode==sample.effectiveOperationMode())
            return sample.withForcePolicy(sample.operationMode(),mode,observedAt,sample.forceRuleVersion());
        var newMode = sample.withForceReadings(
                sample.ropes().stream().map(rope -> rope.withDisplayTension(null)).toList(),
                sample.winches().stream().map(winch -> winch.withDisplayTorque(null)).toList())
                .withForcePolicy(null,mode,observedAt,sample.forceRuleVersion());
        return RealtimeEncoderFilter.project(newMode,newMode,lastForces(sample.deviceId(),mode,null))
                .withSpeedDisplay(sample.speedDisplay());
    }

    private static TelemetrySample.SpeedDisplay displaySpeed(TelemetrySample sample,PlcDeviceSnapshotBo raw,
            PlcAccessProperties.Device calibration,TelemetrySample.SpeedDisplay prior,boolean restoring) {
        if (sample.speedDisplay() != null) {
            var current = sample.speedDisplay();
            var devices = new LinkedHashMap<String,TelemetrySample.DisplaySpeed>();
            if (prior != null) prior.devices().forEach((axis,speed) -> {
                if (speed.referenceSlot()==null) devices.put(axis,speed.retained());
            });
            current.devices().forEach((axis,speed) -> devices.put(axis,restoring ? speed.retained() : speed));
            var system = current.system();
            if (system != null && restoring) system = system.retained();
            if (system == null && raw != null && !raw.online() && prior != null && prior.system()!=null)
                system = prior.system().retained();
            return new TelemetrySample.SpeedDisplay(system,devices,current.missingReasons());
        }
        var values=new LinkedHashMap<String,TelemetrySample.DisplaySpeed>();
        var current=new ArrayList<TelemetrySample.DisplaySpeed>();
        boolean online=restoring || sample.status()!=null && sample.status().online();
        for (var winch:sample.winches()) {
            var previous=prior==null?null:prior.devices().get(winch.winchId());
            if (online && winch.speedValid() && winch.speed()!=null && winch.speed().signum()>=0) {
                BigDecimal speed=winch.speed();
                if (calibration!=null && winch.running() && winch.heightValid())
                    speed=PlcEngineering.steadyDisplaySpeed(speed,winch.heightMeters(),calibration.getHeightMin(),
                            calibration.getHeightMax(),sample.groupSpeedMetersPerMinute());
                Instant at=raw==null ? sample.sampledAt() : speedReadAt(raw,winch.winchId());
                var value=new TelemetrySample.DisplaySpeed(speed,at,!restoring);
                values.put(winch.winchId(),value);
                current.add(value);
            } else if (previous!=null) values.put(winch.winchId(),previous.retained());
        }
        if (!online && prior!=null)
            prior.devices().forEach((key,value)->values.putIfAbsent(key,value.retained()));
        TelemetrySample.DisplaySpeed system=null;
        if (!current.isEmpty()) {
            var sum=current.stream().map(TelemetrySample.DisplaySpeed::value).reduce(BigDecimal.ZERO,BigDecimal::add);
            Instant at=current.stream().map(TelemetrySample.DisplaySpeed::observedAt).filter(Objects::nonNull)
                    .max(Instant::compareTo).orElse(sample.sampledAt());
            system=new TelemetrySample.DisplaySpeed(sum.divide(BigDecimal.valueOf(current.size()),MathContext.DECIMAL128),at,!restoring);
        } else if (prior!=null && prior.system()!=null) system=prior.system().retained();
        return system==null && values.isEmpty() ? null : new TelemetrySample.SpeedDisplay(system,values);
    }

    private static Instant speedReadAt(PlcDeviceSnapshotBo raw,String axis) {
        var evidence=raw.points().stream().filter(p->axis.equals(p.winchId()) && p.valid() && p.observedAt()!=null).toList();
        for (String field:List.of("axisRunSeconds","winchSpeed","encoderCount")) {
            var at=evidence.stream().filter(point->field.equals(point.field()))
                    .map(PlcDeviceSnapshotBo.Point::observedAt).findFirst();
            if (at.isPresent()) return at.get();
        }
        return raw.sampledAt();
    }

    /** 没有参数写应答记录时，兼容接口返回尚未同步。 */
    synchronized CleaningSettingsViewBo settings(String deviceId) {
        return settings.getOrDefault(deviceId,new CleaningSettingsViewBo(deviceId,"NOT_SYNCHRONIZED",null,null));
    }
    /** 保存收到写应答的参数副本，字段仍标为待持久确认。 */
    synchronized void recordWrittenSettings(PlcOperationResultBo result) {
        settings.put(result.operation().deviceId(),new CleaningSettingsViewBo(result.operation().deviceId(),
                "WRITTEN_NOT_PERSISTED",null,result.operation().settings()));
    }
}
