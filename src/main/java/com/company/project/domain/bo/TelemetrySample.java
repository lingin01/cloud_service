package com.company.project.domain.bo;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
/** 已解码的实时快照，只输出当前采集链路能够提供的数据。 */
public record TelemetrySample(String deviceId, long sequence, Instant sampledAt,
        List<RopeSample> ropes, List<WinchSample> winches,
        BigDecimal groupAverageTension, BigDecimal groupAverageSpeed, BigDecimal groupAverageHeight,
        BigDecimal heightSpread, SystemRealtimeStatusBo status, BigDecimal ringHeightMeters,
        boolean heightValid, int validTensionCount, int validSpeedCount,
        BigDecimal groupSpeedMetersPerMinute,String captureId,
        @com.fasterxml.jackson.annotation.JsonIgnore Set<String> retainedRealtimeValues,
        @com.fasterxml.jackson.annotation.JsonIgnore boolean actualForceDisplay,
        OperationMode operationMode, OperationMode lastObservedOperationMode, Instant operationModeSampledAt,
        Long forceRuleVersion,
        SpeedDisplay speedDisplay,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String acquisitionSessionId) {
    // 保留原有构造签名。旧 JSON 缺少最后一项时，其来源会话保持未知。
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed,String captureId,
                           Set<String> retained,boolean actualDisplay,OperationMode mode,OperationMode lastMode,
                           Instant modeAt,Long ruleVersion,SpeedDisplay speedDisplay) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,
                captureId,retained,actualDisplay,mode,lastMode,modeAt,ruleVersion,speedDisplay,null);
    }
    public TelemetrySample withAcquisitionSessionId(String session) {
        if (java.util.Objects.equals(acquisitionSessionId, session)) return this;
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,session);
    }
    public record DisplaySpeed(BigDecimal value,Instant observedAt,boolean current,String source,
            Long priorSequence,Instant priorObservedAt,com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed applied,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Integer referenceSlot) {
        public DisplaySpeed(BigDecimal value,Instant observedAt,boolean current,String source,Long priorSequence,
                            Instant priorObservedAt,com.company.project.domain.bo.telemetry.RunHistoryBo.AppliedForceSpeed applied) {
            this(value,observedAt,current,source,priorSequence,priorObservedAt,applied,null);
        }
        public DisplaySpeed(BigDecimal value,Instant observedAt,boolean current,String source) {
            this(value,observedAt,current,source,null,null,null);
        }
        public DisplaySpeed(BigDecimal value,Instant observedAt,boolean current) { this(value,observedAt,current,"AXIS"); }
        public DisplaySpeed retained() { return new DisplaySpeed(value,observedAt,false,source,null,null,null,referenceSlot); }
        public String quality() { return !current ? "LAST_KNOWN" : referenceSlot!=null ? "REFERENCE" : "GOOD"; }
    }
    public record SpeedDisplay(DisplaySpeed system,java.util.Map<String,DisplaySpeed> devices,
                               java.util.Map<String,String> missingReasons) {
        public SpeedDisplay(DisplaySpeed system,java.util.Map<String,DisplaySpeed> devices) { this(system,devices,java.util.Map.of()); }
        public SpeedDisplay {
            devices=java.util.Map.copyOf(devices);
            missingReasons=missingReasons==null?java.util.Map.of():java.util.Map.copyOf(missingReasons);
        }
    }
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed,String captureId,
                           Set<String> retained,boolean actualDisplay,OperationMode mode,OperationMode lastMode,Instant modeAt,Long ruleVersion) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,
                captureId,retained,actualDisplay,mode,lastMode,modeAt,ruleVersion,null);
    }
    public TelemetrySample withSpeedDisplay(SpeedDisplay value) {
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,value,acquisitionSessionId);
    }
    public TelemetrySample {
        ropes = List.copyOf(ropes);
        winches = List.copyOf(winches);
        retainedRealtimeValues=retainedRealtimeValues==null?Set.of():Set.copyOf(retainedRealtimeValues);
    }
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed,String captureId,Set<String> retained) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,captureId,retained,false);
    }
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed,String captureId,
                           Set<String> retained,boolean actualDisplay) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,
                captureId,retained,actualDisplay,null,null,null,null);
    }
    public TelemetrySample withActualForceDisplay(boolean actual) {
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,
                captureId,retainedRealtimeValues,actual,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed,String captureId) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,captureId,Set.of());
    }
    public TelemetrySample(String device,long sequence,Instant at,List<RopeSample> ropes,List<WinchSample> winches,
                           BigDecimal tension,BigDecimal speed,BigDecimal height,BigDecimal spread,SystemRealtimeStatusBo status,
                           BigDecimal ring,boolean valid,int tensionCount,int speedCount,BigDecimal setSpeed) {
        this(device,sequence,at,ropes,winches,tension,speed,height,spread,status,ring,valid,tensionCount,speedCount,setSpeed,null);
    }
    public TelemetrySample withStatus(SystemRealtimeStatusBo value) {
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,value,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }
    public TelemetrySample withCaptureId(String id) {
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,id,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }
    /** 首页缺少有效反馈时展示初始默认，采样仍只有本批有效对齐证据才带真实模式。 */
    public OperationMode effectiveOperationMode() {
        if (lastObservedOperationMode != null) return lastObservedOperationMode;
        return operationMode == null ? OperationMode.MANUAL : operationMode;
    }

    public TelemetrySample withForcePolicy(OperationMode mode, OperationMode lastMode, Instant modeAt, Long ruleVersion) {
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,mode,lastMode,modeAt,ruleVersion,speedDisplay,acquisitionSessionId);
    }

    public TelemetrySample withForceReadings(List<RopeSample> newRopes, List<WinchSample> newWinches) {
        return new TelemetrySample(deviceId,sequence,sampledAt,newRopes,newWinches,groupAverageTension,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }

    public TelemetrySample withWinches(List<WinchSample> newWinches) {
        return withForceReadings(ropes, newWinches);
    }

    public TelemetrySample withStatisticsSpeeds(List<BigDecimal> values) {
        var mean = values.isEmpty() ? null : values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()), java.math.MathContext.DECIMAL128);
        return new TelemetrySample(deviceId,sequence,sampledAt,ropes,winches,groupAverageTension,mean,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,validTensionCount,values.size(),groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }

    public TelemetrySample withRopeValidity(List<RopeSample> values) {
        return new TelemetrySample(deviceId,sequence,sampledAt,values,winches,null,groupAverageSpeed,groupAverageHeight,
                heightSpread,status,ringHeightMeters,heightValid,0,validSpeedCount,groupSpeedMetersPerMinute,captureId,
                retainedRealtimeValues,actualForceDisplay,operationMode,lastObservedOperationMode,operationModeSampledAt,forceRuleVersion,speedDisplay,acquisitionSessionId);
    }

    /** 仅按同批有效传感器的固定展示结果形成总力，不计入电机或保留值。 */
    public boolean hasCompleteDisplayReadings() {
        return status != null && status.online() && operationMode != null && heightValid && ringHeightMeters != null
                && !winches.isEmpty() && winches.stream().allMatch(w -> w.winchId()!=null && !w.winchId().isBlank()
                        && w.heightValid() && w.heightMeters()!=null
                        && ropes.stream().filter(r -> w.winchId().equals(r.winchId()) && r.valid()
                                && r.displayTensionKg()!=null && r.sensorId()!=null && !r.sensorId().isBlank())
                                .map(RopeSample::sensorId).distinct().count()==2);
    }

    public BigDecimal systemDisplayTension() {
        return sumCompleteRopeForce(RopeSample::displayTensionKg);
    }
    /** 当前参与传感器全部有效时计算同批系统总力。 */
    public BigDecimal systemTotalTension() {
        return sumCompleteRopeForce(RopeSample::tension);
    }

    /** 同机两路都要有当批身份。明确故障可以排除，缺采不能形成合计。 */
    public BigDecimal winchRopeForce(String winchId, boolean display) {
        var pair=ropes.stream().filter(r->java.util.Objects.equals(winchId,r.winchId())).toList();
        if (pair.size()!=2 || pair.get(0).sensorId()==null || pair.get(1).sensorId()==null
                || pair.get(0).sensorId().equals(pair.get(1).sensorId())) return null;
        BigDecimal sum=null;
        for (var rope:pair) {
            if (rope.confirmedInvalid()) continue;
            var value=display?rope.displayTensionKg():rope.tension();
            if (!rope.valid() || value==null) return null;
            sum=sum==null?value:sum.add(value);
        }
        return sum;
    }
    private BigDecimal sumCompleteRopeForce(Function<RopeSample, BigDecimal> reading) {
        var participants=winches.stream().map(WinchSample::winchId).filter(id->id!=null && !id.isBlank()).distinct().toList();
        if (participants.isEmpty()) return null;
        var counts=new java.util.HashMap<String,Integer>();
        var sensors=new java.util.HashSet<String>();
        int good = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (var rope : ropes) {
            if (rope.sensorId() == null || rope.sensorId().isBlank()) continue;
            BigDecimal value = reading.apply(rope);
            if (!participants.contains(rope.winchId()) || !sensors.add(rope.sensorId())) return null;
            counts.merge(rope.winchId(),1,Integer::sum);
            if (rope.confirmedInvalid()) continue;
            if (!rope.valid() || value == null) return null;
            total = total.add(value);
            good++;
        }
        return good > 0 && participants.stream().allMatch(id->counts.getOrDefault(id,0)==2)?total:null;
    }
    public record WinchSample(String winchId, BigDecimal heightMeters, BigDecimal speed,
            BigDecimal tensionAverage, boolean online, boolean running, String faultCode,
            BigDecimal torqueKg, boolean torqueValid, boolean heightValid, boolean speedValid,
            String status, String direction, int validTensionCount, BigDecimal displayTorqueKg, BigDecimal signedTorqueKg) {
        public WinchSample {
            // 电机等效拉力表示大小，PLC 的带符号寄存器原值独立保留。
            if (torqueKg != null) torqueKg = torqueKg.abs();
        }
        public WinchSample(String winchId, BigDecimal heightMeters, BigDecimal speed, BigDecimal tensionAverage,
                           boolean online, boolean running, String faultCode, BigDecimal torqueKg, boolean torqueValid,
                           boolean heightValid, boolean speedValid, String status, String direction, int validTensionCount) {
            this(winchId,heightMeters,speed,tensionAverage,online,running,faultCode,torqueKg,torqueValid,heightValid,
                    speedValid,status,direction,validTensionCount,null,null);
        }

        public WinchSample withDisplayTorque(BigDecimal display) {
            return new WinchSample(winchId,heightMeters,speed,tensionAverage,online,running,faultCode,torqueKg,torqueValid,
                    heightValid,speedValid,status,direction,validTensionCount,display,signedTorqueKg);
        }

        public WinchSample withMotion(boolean moving, String travelDirection) {
            return new WinchSample(winchId,heightMeters,speed,tensionAverage,online,moving,faultCode,torqueKg,torqueValid,
                    heightValid,speedValid,status,travelDirection,validTensionCount,displayTorqueKg,signedTorqueKg);
        }
        public WinchSample withSpeed(BigDecimal value) {
            return new WinchSample(winchId,heightMeters,value,tensionAverage,online,running,faultCode,torqueKg,torqueValid,
                    heightValid,value!=null,status,direction,validTensionCount,displayTorqueKg,signedTorqueKg);
        }
        public WinchSample withoutRopeForce() {
            return new WinchSample(winchId,heightMeters,speed,null,online,running,faultCode,torqueKg,torqueValid,
                    heightValid,speedValid,status,direction,0,displayTorqueKg,signedTorqueKg);
        }
        /** 双绳都有效时用平均值还原这台绞机的双绳合力。 */
        public BigDecimal totalTension() {
            return validTensionCount == 2 && tensionAverage != null
                    ? tensionAverage.multiply(BigDecimal.valueOf(2)) : null;
        }
    }
    public record RopeSample(String ropeId, String sensorId, String winchId,
            BigDecimal tension, boolean valid, BigDecimal signedTensionKg, BigDecimal displayTensionKg, Instant observedAt,
            String invalidReason) {
        public RopeSample(String ropeId,String sensorId,String winchId,BigDecimal tension,boolean valid,
                          BigDecimal signed,BigDecimal display,Instant at) {
            this(ropeId,sensorId,winchId,tension,valid,signed,display,at,null);
        }
        public boolean confirmedInvalid() { return !valid && invalidReason != null; }
        public RopeSample(String ropeId, String sensorId, String winchId, BigDecimal tension, boolean valid,
                          BigDecimal signedTensionKg, BigDecimal displayTensionKg) {
            this(ropeId,sensorId,winchId,tension,valid,signedTensionKg,displayTensionKg,null);
        }
        public RopeSample(String ropeId, String sensorId, String winchId, BigDecimal tension, boolean valid, BigDecimal signedTensionKg) {
            this(ropeId, sensorId, winchId, tension, valid, signedTensionKg, null);
        }
        public RopeSample(String ropeId, String sensorId, String winchId, BigDecimal tension, boolean valid) {
            this(ropeId, sensorId, winchId, tension, valid, null);
        }
        public RopeSample withDisplayTension(BigDecimal display) {
            return new RopeSample(ropeId, sensorId, winchId, tension, valid, signedTensionKg, display,observedAt,invalidReason);
        }
    }
}
