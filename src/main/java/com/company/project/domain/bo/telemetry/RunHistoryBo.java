package com.company.project.domain.bo.telemetry;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.LastMeasuredHeight;
import com.company.project.domain.bo.plc.AlarmRules;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.WorkTiming;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 正式历史的不可变写入和查询模型；不依赖HTTP类型。 */
public final class RunHistoryBo {
    private RunHistoryBo() { }
    private static final String ARCHIVE_KEY_PREFIX = "RUN-ARCHIVE-";
    public static String publicRunKey(String stored) {
        return stored == null || stored.startsWith("RUN-") ? stored : ARCHIVE_KEY_PREFIX + stored;
    }

    /** 单轮对比直接使用正式代表点的展示值和同点速度。 */
    public record ComparisonPoint(String winchId,String sensorId,String source,String sampleKey,long sequence,
                                  Instant time,BigDecimal height,BigDecimal kilograms,BigDecimal speed,String segment) {}
    public static String storedRunKey(String key) {
        return key != null && key.startsWith(ARCHIVE_KEY_PREFIX) ? key.substring(ARCHIVE_KEY_PREFIX.length()) : key;
    }
    public static final String ASCENT_ENDPOINTS = "ASCENT_ENDPOINTS_V1";

    /** 按开轮时的规则恢复，兼容已使用单次首尾采样的 V5 轮次。 */
    public static boolean ascentEndpoints(Map<String,Object> configuration) {
        return ASCENT_ENDPOINTS.equals(configuration.get("endpointRuleVersion"))
                || "COMMON_AXIS_TRAVEL_V5".equals(configuration.get("cycleRuleVersion"));
    }

    public static final String ROUND_EVIDENCE_KEY = "roundEvidence";
    public static final String HISTORICAL_TIMING_KEY = "historicalDisplayTiming";
    public static final String ASCENT_ARCHIVED = "ASCENT_ARCHIVED";
    public static final String ASCENT_BEFORE_GAP = "ASCENT_COMPLETED_BEFORE_GAP";

    public record HistoricalTiming(Long motionSeconds, String motionBasis, Long waitSeconds, String waitBasis) {
        public static HistoricalTiming ascentPlan(com.company.project.domain.bo.CleaningSettingsBo settings, Object low, Object high) {
            if (settings == null) return null;
            Long motion = null;
            var up = settings.groupSpeedMetersPerMinute();
            var down = settings.downSpeedMetersPerMinute() == null ? up : settings.downSpeedMetersPerMinute();
            if (low instanceof Number lower && high instanceof Number upper && up != null && up.signum() > 0
                    && down != null && down.signum() > 0) {
                var distance = new BigDecimal(upper.toString()).subtract(new BigDecimal(lower.toString()));
                if (distance.signum() > 0)
                    motion = distance.multiply(BigDecimal.valueOf(60)).multiply(up.add(down))
                            .divide(up.multiply(down), 0, java.math.RoundingMode.HALF_UP).longValueExact();
            }
            Long wait = settings.intervalSeconds() != null && settings.intervalSeconds() >= 0
                    && settings.topDwellSeconds() != null && settings.topDwellSeconds() >= 0
                    ? settings.intervalSeconds() + settings.topDwellSeconds() : null;
            return motion == null && wait == null ? null : new HistoricalTiming(motion, motion == null ? null : "ESTIMATED",
                    wait, wait == null ? null : "ESTIMATED");
        }
    }
    public static final String RULE = "M106_HEIGHT_WINDOW_05_V3";
    public static final String DISPLAY_HEIGHT_RULE = "DISPLAY_HEIGHT_WINDOW_05_V1";
    public static final String SELECTION_RULE = "M106_SHARED_UP_POINT_V9";
    public static final String REPRESENTATIVE_STORAGE = "UPWARD_HEIGHT_REPRESENTATIVES";
    /** 以总和、计数和极值保存统计，允许按原样本权重汇总。 */
    public record Measure(BigDecimal sum, long count, BigDecimal minimum, BigDecimal maximum,
                          Instant minimumAt, Instant maximumAt, BigDecimal minimumHeight, BigDecimal maximumHeight,
                          Instant firstAt,Instant lastAt) {
        public Measure(BigDecimal sum,long count,BigDecimal minimum,BigDecimal maximum,Instant minimumAt,
                       Instant maximumAt,BigDecimal minimumHeight,BigDecimal maximumHeight) {
            this(sum,count,minimum,maximum,minimumAt,maximumAt,minimumHeight,maximumHeight,minimumAt,maximumAt);
        }
        public BigDecimal average() {
            return count == 0 ? null : sum.divide(BigDecimal.valueOf(count), 6, java.math.RoundingMode.HALF_UP);
        }
        private Measure magnitudeOfNonPositiveSamples() {
            if (maximum == null || maximum.signum() > 0 || minimum == null || minimum.signum() >= 0) return this;
            return new Measure(sum.negate(), count, maximum.negate(), minimum.negate(), maximumAt, minimumAt,
                    maximumHeight, minimumHeight, firstAt, lastAt);
        }
    }
    /** 单轮概况只展示数值（kg）。旧档核定值不参与按样本数加权的周期统计。 */
    public record ForceSummary(BigDecimal minimum, BigDecimal maximum, BigDecimal average) {
        static ForceSummary resolve(Measure source, ForceSummary confirmed) {
            var measured = source != null && source.count() > 0 ? source : null;
            if (measured == null) return confirmed;
            return new ForceSummary(
                    confirmed != null && confirmed.minimum != null ? confirmed.minimum : measured.minimum(),
                    confirmed != null && confirmed.maximum != null ? confirmed.maximum : measured.maximum(),
                    confirmed != null && confirmed.average != null ? confirmed.average :
                            measured.sum() == null ? null : measured.average());
        }
    }
    public static final String CONFIRMED_FORCES = "confirmedRunForces";
    public record ConfirmedForces(String policy, Map<String,ForceSummary> fields) {
        public ConfirmedForces { fields = Map.copyOf(fields); }
    }
    /** 保存极值的采样身份、时刻和同批各绞机高度。 */
    public record Extremum(Instant at,List<BigDecimal> heights,String captureId,long sequence) {
        public Extremum { heights=Collections.unmodifiableList(new ArrayList<>(heights)); }
    }
    /** 完整上行的静止起点。每路读数保留原始采样身份，沿用时也能追溯。 */
    public record StartReading(BigDecimal value,String sourceId,String recordCode,String sampleKey,Instant sampledAt) {}
    public record StartPoint(BigDecimal height,BigDecimal speed,Map<String,String> sourceIds,Map<String,StartReading> readings) {
        public StartPoint {
            sourceIds=Map.copyOf(sourceIds);
            readings=Map.copyOf(readings);
        }
    }
    /** 单轮运行的结果、观测范围、统计和开轮时的配置快照。 */
    public record Run(String recordCode, String deviceId, Instant startedAt, Instant endedAt,
                      Instant observedThrough, String state, String result, String endReason,
                      boolean hadAbnormal, boolean hadAbnormalEnd, long lastSequence,
                      Map<String, Measure> measures, Map<String, Long> motionMillis,
                      Set<String> eventCodes, Map<String, Object> configuration,Map<String,Extremum> extrema,
                      List<SavedFrame> pendingHeightFrames, String runNo,Map<String,StartPoint> startPoints,
                      WorkTiming.Automatic timing, Long settledMotionMs, String timingBasis, Long archivedElapsedMs) {
        public Run {
            // 历史快照已保存终止标记和结束时间时，保留其运行结果；结束原因独立显示。
            boolean recordedAbnormalEnd="ENDED".equals(state)&&hadAbnormalEnd&&endedAt!=null;
            if ("ABNORMAL_ENDED".equals(result)&&("BACKEND_RESTART".equals(endReason)
                    ||"PLC_DISCONNECTED".equals(endReason)&&!recordedAbnormalEnd)) {
                state="INTERRUPTED";
                result=null;
                endedAt=null;
                hadAbnormalEnd=false;
            }
            measures = Map.copyOf(measures); motionMillis = Map.copyOf(motionMillis);
            eventCodes = Set.copyOf(eventCodes); configuration = Map.copyOf(configuration);
            extrema=extrema==null?Map.of():Map.copyOf(extrema);
            pendingHeightFrames=pendingHeightFrames==null?List.of():List.copyOf(pendingHeightFrames);
            startPoints=startPoints==null?Map.of():Map.copyOf(startPoints);
        }
        public boolean actualForceDisplay() {
            return "ACTUAL".equals(configuration.get("forceDisplayPolicy"));
        }
        /** 概况使用整轮同期统计，半米代表点只用于高度曲线。 */
        public ForceSummary displayedTotal() {
            return displayedForce("SYSTEM", "ROPE_TOTAL");
        }
        public ForceSummary displayedForce(String scope, String metric) {
            var source = measures.get(scope + "/" + (actualForceDisplay() ? "" : "DISPLAY_") + metric);
            var confirmed = configuration.get(CONFIRMED_FORCES) instanceof ConfirmedForces values
                    && values.policy().equals(configuration.get("forceDisplayPolicy"))
                    ? values.fields().get(scope + "/" + metric) : null;
            return ForceSummary.resolve(source, confirmed);
        }
        public RoundEvidence roundEvidence() {
            return configuration.get(ROUND_EVIDENCE_KEY) instanceof RoundEvidence evidence ? evidence : null;
        }
        public Integer topDwellSeconds() {
            var applied = configuration.get("settingsApplied");
            if (applied instanceof com.company.project.domain.bo.CleaningSettingsBo settings) return settings.topDwellSeconds();
            if (applied instanceof Map<?,?> settings && settings.get("topDwellSeconds") instanceof Number seconds)
                return seconds.intValue();
            return null;
        }
        public Run withTiming(WorkTiming.Automatic observation) {
            return new Run(recordCode, deviceId, startedAt, endedAt, observedThrough, state, result, endReason,
                    hadAbnormal, hadAbnormalEnd, lastSequence, measures, motionMillis, eventCodes, configuration,
                    extrema, pendingHeightFrames, runNo, startPoints, observation, settledMotionMs, timingBasis, archivedElapsedMs);
        }
        /** 页面和导出统一取已确认或明确标注为参数估算的运动毫秒。 */
        public Long motionDurationSeconds() {
            return (WorkTiming.BASIS.equals(timingBasis) || WorkTiming.PLAN_ESTIMATE.equals(timingBasis))
                    && settledMotionMs != null && settledMotionMs >= 0
                    ? settledMotionMs / 1_000 + (settledMotionMs % 1_000 >= 500 ? 1 : 0) : null;
        }
        public String reportedTimingBasis() {
            return motionDurationSeconds() == null ? "UNVERIFIED_MOTION" : timingBasis;
        }
        public Long elapsedDurationSeconds() {
            return archivedElapsedMs == null ? null : archivedElapsedMs / 1_000;
        }
        public Run(String code,String device,Instant start,Instant end,Instant through,String state,String result,String reason,
                   boolean abnormal,boolean abnormalEnd,long sequence,Map<String,Measure> measures,Map<String,Long> motion,
                   Set<String> events,Map<String,Object> configuration,Map<String,Extremum> extrema,List<SavedFrame> pendingHeightFrames,
                   String runNo,Map<String,StartPoint> startPoints) {
            this(code,device,start,end,through,state,result,reason,abnormal,abnormalEnd,sequence,measures,motion,events,
                    configuration,extrema,pendingHeightFrames,runNo,startPoints,null,null,null,null);
        }
        public Run(String code,String device,Instant start,Instant end,Instant through,String state,String result,String reason,
                   boolean abnormal,boolean abnormalEnd,long sequence,Map<String,Measure> measures,Map<String,Long> motion,
                   Set<String> events,Map<String,Object> configuration,Map<String,Extremum> extrema,List<SavedFrame> pendingHeightFrames,String runNo) {
            this(code,device,start,end,through,state,result,reason,abnormal,abnormalEnd,sequence,measures,motion,events,configuration,extrema,pendingHeightFrames,runNo,Map.of());
        }
        public Run(String code,String device,Instant start,Instant end,Instant through,String state,String result,String reason,
                   boolean abnormal,boolean abnormalEnd,long sequence,Map<String,Measure> measures,Map<String,Long> motion,
                   Set<String> events,Map<String,Object> configuration,Map<String,Extremum> extrema,List<SavedFrame> pendingHeightFrames) {
            this(code,device,start,end,through,state,result,reason,abnormal,abnormalEnd,sequence,measures,motion,events,configuration,extrema,pendingHeightFrames,null);
        }
        public Run(String code,String device,Instant start,Instant end,Instant through,String state,String result,String reason,
                   boolean abnormal,boolean abnormalEnd,long sequence,Map<String,Measure> measures,Map<String,Long> motion,
                   Set<String> events,Map<String,Object> configuration,Map<String,Extremum> extrema) {
            this(code,device,start,end,through,state,result,reason,abnormal,abnormalEnd,sequence,measures,motion,events,configuration,extrema,List.of(),null);
        }
        public Run(String code,String device,Instant start,Instant end,Instant through,String state,String result,String reason,
                   boolean abnormal,boolean abnormalEnd,long sequence,Map<String,Measure> measures,Map<String,Long> motion,
                   Set<String> events,Map<String,Object> configuration) {
            this(code,device,start,end,through,state,result,reason,abnormal,abnormalEnd,sequence,measures,motion,events,configuration,Map.of());
        }
    }
    /** 一笔采样被指定绞机选为高度代表点时附带的区间统计。 */
    public record Selection(BigDecimal targetHeight, boolean heightNode, String segmentCode, int reasonMask,
                            Set<String> sources,Map<String,Measure> intervalMeasures,Map<String,Measure> intervalSpeeds) {
        public Selection {
            sources=sources==null?Set.of():Set.copyOf(sources);
            // 电机力区间的全负向数据按幅值参与历史拉力统计。全负向的数据怎么能是这样的呢
            if (intervalMeasures != null && intervalMeasures.containsKey("SERVO")) {
                var signedServo = intervalMeasures.get("SERVO");
                var magnitude = signedServo.magnitudeOfNonPositiveSamples();
                if (magnitude != signedServo) {
                    intervalMeasures = new HashMap<>(intervalMeasures);
                    intervalMeasures.put("SERVO", magnitude);
                }
            }
            intervalMeasures=intervalMeasures==null?Map.of():Map.copyOf(intervalMeasures);
            intervalSpeeds=intervalSpeeds==null?Map.of():Map.copyOf(intervalSpeeds);
        }
        public Selection(BigDecimal height,boolean node,String segment,int reason) {this(height,node,segment,reason,Set.of(),Map.of(),Map.of());}
        public boolean compressed(){return !sources.isEmpty();}
        /** 低位节点沿用开轮前最后有效的近底观测。 */
        public boolean carriedStart(){return compressed()&&(reasonMask&2)!=0;}
        /** V7起速度也有明确的单笔来源标记；更早记录沿用既有读取方式。 */
        public boolean includes(String source){return !compressed()||("SPEED".equals(source)&&(reasonMask&(32|256))==0)||sources.contains(source);}
        /** V4压缩记录存区间下界；V5起标记128并直接存终点。旧节点记录保留自身坐标。 */
        public BigDecimal plotHeight(){return compressed()&&(reasonMask&128)==0&&targetHeight!=null?targetHeight.add(new BigDecimal("0.5")):targetHeight;}
    }
    public static final String LEGACY_DETAIL_RULE = "METER_FORCE_V1";
    public static final String DETAIL_RULE = "METER_FORCE_V2";
    public static final String INDEPENDENT_DETAIL_RULE = "METER_FORCE_V3";
    public static boolean isDetailRule(Object value) {
        return DETAIL_RULE.equals(value) || LEGACY_DETAIL_RULE.equals(value) || INDEPENDENT_DETAIL_RULE.equals(value);
    }
    public enum DetailMotion { UP, DOWN, BOTTOM_STOP, TOP_STOP, MOTION_STOP }
    public enum DetailSpeedBasis { MEASURED, HEIGHT_DELTA, CONFIRMED_STOP, APPLIED_SETTING, UNAVAILABLE }
    public static BigDecimal detailGridHeight(BigDecimal base,BigDecimal height,DetailMotion motion) {
        if (motion!=DetailMotion.UP && motion!=DetailMotion.DOWN) return null;
        boolean up=motion==DetailMotion.UP;
        int centimeters=height.subtract(base).movePointRight(2).setScale(0,java.math.RoundingMode.HALF_UP).intValueExact();
        int grid=Math.floorDiv(centimeters-(up?1:0),10)*10+(up?10:0);
        return base.add(BigDecimal.valueOf(grid,2));
    }
    public record AppliedForceSpeed(BigDecimal value, Instant observedAt, Long mappingVersion, Long policyVersion) {}
    public record DetailPoint(String segment, BigDecimal gridHeight, DetailMotion motion,
                              BigDecimal height, BigDecimal speed, DetailSpeedBasis speedBasis,
                              Set<String> sensors, boolean servo, Instant heightAt, Long priorSequence,
                              Instant priorHeightAt, Long mappingVersion, String ruleVersion, AppliedForceSpeed appliedSpeed,
                              Integer heightReferenceSlot,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                              Integer speedReferenceSlot) {
        public DetailPoint(String segment,BigDecimal gridHeight,DetailMotion motion,BigDecimal height,BigDecimal speed,
                           DetailSpeedBasis basis,Set<String> sensors,boolean servo,Instant heightAt,Long priorSequence,
                           Instant priorHeightAt,Long mappingVersion,String ruleVersion,AppliedForceSpeed appliedSpeed,
                           Integer heightReferenceSlot) {
            this(segment,gridHeight,motion,height,speed,basis,sensors,servo,heightAt,priorSequence,priorHeightAt,
                    mappingVersion,ruleVersion,appliedSpeed,heightReferenceSlot,null);
        }
        public DetailPoint(String segment,BigDecimal gridHeight,DetailMotion motion,BigDecimal height,BigDecimal speed,
                           DetailSpeedBasis basis,Set<String> sensors,boolean servo,Instant heightAt,Long priorSequence,
                           Instant priorHeightAt,Long mappingVersion,String ruleVersion,AppliedForceSpeed appliedSpeed) {
            this(segment,gridHeight,motion,height,speed,basis,sensors,servo,heightAt,priorSequence,priorHeightAt,
                    mappingVersion,ruleVersion,appliedSpeed,null);
        }
        public DetailPoint(String segment,BigDecimal gridHeight,DetailMotion motion,BigDecimal height,BigDecimal speed,
                           DetailSpeedBasis basis,Set<String> sensors,boolean servo,Instant heightAt,Long priorSequence,
                           Instant priorHeightAt,Long mappingVersion) {
            this(segment,gridHeight,motion,height,speed,basis,sensors,servo,heightAt,priorSequence,priorHeightAt,mappingVersion,
                    LEGACY_DETAIL_RULE,null);
        }
        public DetailPoint withGridHeight(BigDecimal value) {
            return new DetailPoint(segment,value,motion,height,speed,speedBasis,sensors,servo,heightAt,priorSequence,
                    priorHeightAt,mappingVersion,ruleVersion,appliedSpeed,heightReferenceSlot,speedReferenceSlot);
        }
        public DetailPoint {
            ruleVersion=ruleVersion==null?LEGACY_DETAIL_RULE:ruleVersion;
            sensors = Set.copyOf(sensors);
            boolean independent=INDEPENDENT_DETAIL_RULE.equals(ruleVersion);
            boolean missing=(independent || DETAIL_RULE.equals(ruleVersion)) && speed==null && speedBasis==DetailSpeedBasis.UNAVAILABLE;
            if (speedReferenceSlot!=null && (!independent || heightReferenceSlot==null
                    || speedReferenceSlot<1 || speedReferenceSlot>4
                    || speedBasis!=DetailSpeedBasis.MEASURED && speedBasis!=DetailSpeedBasis.HEIGHT_DELTA
                    || speed==null || speed.signum()<=0 || speed.compareTo(BigDecimal.valueOf(15))>0))
                throw new IllegalArgumentException("同期参考速度缺少有效依据");
            if (segment == null || motion == null || height == null || !missing && (speed==null || speed.signum()<0)
                    || !missing && speedBasis==DetailSpeedBasis.UNAVAILABLE
                    || speedBasis == null || heightAt == null || sensors.isEmpty() && !servo)
                throw new IllegalArgumentException("正式拉力点缺少采样或行程证据");
            height=height.setScale(6,java.math.RoundingMode.HALF_UP);
            if (speed!=null) speed=speed.setScale(8,java.math.RoundingMode.HALF_UP);
            if (DETAIL_RULE.equals(ruleVersion) || independent) {
                boolean stop=motion==DetailMotion.BOTTOM_STOP || motion==DetailMotion.TOP_STOP || motion==DetailMotion.MOTION_STOP;
                if (stop ? missing || speed.signum()!=0 || speedBasis!=DetailSpeedBasis.CONFIRMED_STOP || gridHeight!=null
                        : !missing && speed.setScale(6,java.math.RoundingMode.HALF_UP).signum()<=0 || gridHeight==null
                                || speedBasis==DetailSpeedBasis.CONFIRMED_STOP
                                || speedBasis==DetailSpeedBasis.APPLIED_SETTING && (appliedSpeed==null
                                || appliedSpeed.value()==null || !Objects.equals(mappingVersion,appliedSpeed.mappingVersion())
                                || appliedSpeed.observedAt()==null || appliedSpeed.observedAt().isAfter(heightAt)
                                || appliedSpeed.value().compareTo(speed)!=0))
                    throw new IllegalArgumentException("逐米明细速度与采集证据不匹配");
            }
            if (gridHeight!=null) gridHeight=gridHeight.setScale(6,java.math.RoundingMode.HALF_UP);
        }
    }

    /** 按采集批次保存原始和换算值，一批可被多个绞机选为代表点。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("historicalHeightCorrection")
    public record SavedFrame(String sampleKey, String recordCode, long sequence, Instant sampledAt,
                             Map<Integer, Selection> selections, PlcDeviceSnapshotBo raw, TelemetrySample sample,
                             Map<Integer, DetailPoint> detailPoints) {
        public SavedFrame { selections = Map.copyOf(selections); detailPoints = detailPoints==null?Map.of():Map.copyOf(detailPoints); }
        public SavedFrame(String sampleKey,String recordCode,long sequence,Instant sampledAt,
                          Map<Integer,Selection> selections,PlcDeviceSnapshotBo raw,TelemetrySample sample) {
            this(sampleKey,recordCode,sequence,sampledAt,selections,raw,sample,Map.of());
        }
        public SavedFrame withRun(String code) {
            return new SavedFrame(sampleKey,code,sequence,sampledAt,selections,raw,sample,detailPoints);
        }
    }
    /** 同批采样可在各设备区间关闭时分别落库，合并选择信息而不覆盖先保存的设备。 */
    public static SavedFrame mergeFrames(SavedFrame a,SavedFrame b) {
        if(!a.sampleKey().equals(b.sampleKey())||!Objects.equals(a.recordCode(),b.recordCode())||a.sequence()!=b.sequence())
            throw new IllegalArgumentException("不同采样不能合并");
        var selections=new TreeMap<>(a.selections());
        b.selections().forEach((slot,next)->selections.merge(slot,next,(old,value)->{
            if(old.segmentCode()!=null&&value.segmentCode()!=null&&!old.segmentCode().equals(value.segmentCode())
                    ||old.targetHeight()!=null&&value.targetHeight()!=null&&old.targetHeight().compareTo(value.targetHeight())!=0)
                throw new IllegalArgumentException("同一采样的区间身份不一致");
            Set<String> sources=new TreeSet<>(old.sources());sources.addAll(value.sources());
            return new Selection(value.targetHeight()==null?old.targetHeight():value.targetHeight(),old.heightNode()||value.heightNode(),
                    value.segmentCode()==null?old.segmentCode():value.segmentCode(),old.reasonMask()|value.reasonMask(),sources,
                    value.intervalMeasures().isEmpty()?old.intervalMeasures():value.intervalMeasures(),
                    value.intervalSpeeds().isEmpty()?old.intervalSpeeds():value.intervalSpeeds());
        }));
        var details = new TreeMap<>(a.detailPoints());
        b.detailPoints().forEach((slot, value)->details.merge(slot,value,(first, next)->{
            if (!first.equals(next)) throw new IllegalArgumentException("同一采样的明细证据不一致");
            return first;
        }));
        return new SavedFrame(a.sampleKey(),a.recordCode(),a.sequence(),a.sampledAt(),selections,a.raw(),a.sample(),details);
    }
    /** 按触发时采用的规则保存解除条件、设备归属和提醒方式。 */
    public record AlarmPointBinding(int functionCode, Integer address, String dataType, String byteOrder, String readGroup,
                                    BigDecimal scale, BigDecimal offset, BigDecimal activeValue, String field,
                                    int index, String winchId, String sensorId, String ropeId, BigDecimal invalidValue) {
        public AlarmPointBinding {
            scale = normalized(scale);
            offset = normalized(offset);
            activeValue = normalized(activeValue);
            invalidValue = normalized(invalidValue);
        }

        private static BigDecimal normalized(BigDecimal value) {
            return value == null ? null : value.stripTrailingZeros();
        }
    }

    public record AlarmRuleSnapshot(String sourceId, String codePointId, long ruleVersion, Long mappingVersion,
            String scenarioId, String reminderPhase, String objectType, String targetId,
            String objectCode, String objectName, String deviceCode, String deviceName,
            String detailPointId, String detailLabel, String displayMode, Integer dismissAfterMs,
            List<String> steps, String contactName, String contactPhone,
            AlarmRules.Rule rule, String triggerPointId, Integer triggerValue,
            String sensorCode, String initialScenarioId, Map<String,AlarmPointBinding> bindings) {
        public AlarmRuleSnapshot {
            steps = steps == null ? List.of() : List.copyOf(steps);
            bindings = bindings == null ? Map.of() : Map.copyOf(bindings);
        }
    }

    /** 已观察的告警或事件，包含触发及解除快照。 */
    public record Event(String eventCode, String deviceId, String recordCode, String sourceKey,
                        String sourceKind, Integer faultCode, int winchSlot, String part, String content,
                        boolean alarm, String severity, Instant firstObservedAt, Instant endedAt,
                        long revision, TelemetrySample trigger, TelemetrySample end,Map<String,BigDecimal> faultDetails,Instant updatedAt,
                        String configuredTitle,String observedSeverity,AlarmRuleSnapshot ruleSnapshot,String runCode,
                        Map<String,BigDecimal> openingFaultDetails) {
        public static final String PLC_BEHAVIOR_TYPE = "现场行为";
        public Event {
            // 兼容历史快照中的连接事件，按当前规则作为通信记录读取。
            if("CONNECTION".equals(sourceKind)) {
                alarm=false;severity=null;
            } else if(ruleSnapshot==null&&"PLC".equals(sourceKind)&&faultCode!=null&&!com.company.project.domain.bo.plc.PlcFaultDefinition.of(faultCode).mapped()) {
                alarm=false;severity=null;part="状态信息";content="现场状态码"+faultCode;
            } else if(ruleSnapshot==null&&"PLC".equals(sourceKind)&&Integer.valueOf(50).equals(faultCode)) {
                alarm=false;severity=null;
            } else if(ruleSnapshot==null&&"PLC".equals(sourceKind)&&faultCode!=null) {
                var definition=com.company.project.domain.bo.plc.PlcFaultDefinition.of(faultCode);
                if(definition.tensionAnomaly()) content=definition.tensionAlarmText(definition.triggerTension(trigger));
            }
            if (configuredTitle != null) content=configuredTitle;
            faultDetails=faultDetails==null?Map.of():Map.copyOf(faultDetails);
            openingFaultDetails=openingFaultDetails==null?faultDetails:Map.copyOf(openingFaultDetails);
            updatedAt=updatedAt==null?(endedAt==null?firstObservedAt:endedAt):updatedAt;
        }
        public Event(String code,String device,String record,String key,String kind,Integer fault,int slot,String part,String content,
                     boolean alarm,String severity,Instant start,Instant ended,long revision,TelemetrySample trigger,
                     TelemetrySample end,Map<String,BigDecimal> details,Instant updatedAt,String configuredTitle,
                     String observedSeverity,AlarmRuleSnapshot ruleSnapshot) {
            this(code,device,record,key,kind,fault,slot,part,content,alarm,severity,start,ended,revision,trigger,end,
                    details,updatedAt,configuredTitle,observedSeverity,ruleSnapshot,null,null);
        }
        public Event(String code,String device,String record,String key,String kind,Integer fault,int slot,String part,String content,
                     boolean alarm,String severity,Instant start,Instant ended,long revision,TelemetrySample trigger,
                     TelemetrySample end,Map<String,BigDecimal> details,Instant updatedAt,String configuredTitle,String observedSeverity) {
            this(code,device,record,key,kind,fault,slot,part,content,alarm,severity,start,ended,revision,trigger,end,
                    details,updatedAt,configuredTitle,observedSeverity,null);
        }
        public Event(String code,String device,String record,String key,String kind,Integer fault,int slot,String part,String content,
                     boolean alarm,String severity,Instant start,Instant ended,long revision,TelemetrySample trigger,
                     TelemetrySample end,Map<String,BigDecimal> details,Instant updatedAt) {
            this(code,device,record,key,kind,fault,slot,part,content,alarm,severity,start,ended,revision,trigger,end,
                    details,updatedAt,null,null);
        }
        public Event withAlarmPresentation(String title,String level,String associatedRun) {
            return new Event(eventCode,deviceId,associatedRun,sourceKey,sourceKind,faultCode,winchSlot,part,
                    title,alarm,level,firstObservedAt,endedAt,revision,trigger,end,faultDetails,updatedAt,title,severity,
                    ruleSnapshot,runCode,openingFaultDetails);
        }
        public Event withRunCode(String confirmedRunCode) {
            return new Event(eventCode,deviceId,recordCode,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,severity,firstObservedAt,endedAt,revision,trigger,end,faultDetails,updatedAt,
                    configuredTitle,observedSeverity,ruleSnapshot,confirmedRunCode,openingFaultDetails);
        }
        public Event withTriggerRecord(String triggerRecord) {
            return new Event(eventCode,deviceId,triggerRecord,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,severity,firstObservedAt,endedAt,revision,trigger,end,faultDetails,updatedAt,
                    configuredTitle,observedSeverity,ruleSnapshot,runCode,openingFaultDetails);
        }
        public Event withOpeningFaultDetails(Map<String,BigDecimal> openingDetails) {
            return new Event(eventCode,deviceId,recordCode,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,severity,firstObservedAt,endedAt,revision,trigger,end,faultDetails,updatedAt,
                    configuredTitle,observedSeverity,ruleSnapshot,runCode,openingDetails);
        }
        public Event openedForFeed() {
            return new Event(eventCode,deviceId,recordCode,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,severity,firstObservedAt,null,1,trigger,null,openingFaultDetails,firstObservedAt,
                    configuredTitle,observedSeverity,ruleSnapshot,runCode,openingFaultDetails);
        }
        public Event forLifecycle() {
            if (observedSeverity==null) return this;
            return new Event(eventCode,deviceId,recordCode,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,observedSeverity,firstObservedAt,endedAt,revision,trigger,end,faultDetails,updatedAt,
                    ruleSnapshot==null?null:configuredTitle,null,ruleSnapshot,runCode,openingFaultDetails);
        }
        public Event endAt(Instant at, TelemetrySample endSample) {
            return new Event(eventCode,deviceId,recordCode,sourceKey,sourceKind,faultCode,winchSlot,part,content,
                    alarm,severity,firstObservedAt,at,revision+1,trigger,endSample,faultDetails,at,
                    configuredTitle,observedSeverity,ruleSnapshot,runCode,openingFaultDetails);
        }
        public Event(String code,String device,String record,String key,String kind,Integer fault,int slot,String part,String content,
                     boolean alarm,String severity,Instant start,Instant ended,long revision,TelemetrySample trigger,TelemetrySample end,Map<String,BigDecimal> details) {
            this(code,device,record,key,kind,fault,slot,part,content,alarm,severity,start,ended,revision,trigger,end,details,null);
        }
        public Event(String code,String device,String record,String key,String kind,Integer fault,int slot,String part,String content,
                     boolean alarm,String severity,Instant start,Instant ended,long revision,TelemetrySample trigger,TelemetrySample end) {
            this(code,device,record,key,kind,fault,slot,part,content,alarm,severity,start,ended,revision,trigger,end,Map.of(),null);
        }
        public boolean plcBehavior() { return "PLC".equals(sourceKind) && PLC_BEHAVIOR_TYPE.equals(part) && !alarm; }
        /** 事件方向来自触发快照，设备级事件优先使用对应绞机方向。 */
        public String direction() {
            if(trigger==null)return null;
            if (winchSlot>0&&trigger.winches().size()>=winchSlot) return trigger.winches().get(winchSlot-1).direction();
            return trigger.status()==null?null:trigger.status().direction();
        }
    }
    /** 同一轮断连前后由编码器确认的上行缺测范围。 */
    public record RecoveredAscentGap(String deviceKey,BigDecimal fromHeight,BigDecimal toHeight,
                                     Instant beforeAt,Instant resumedAt) {}

    /** 单个持久化任务，可携带采集历史变化或一项命令审计。 */
    public record Write(String captureId, String deviceId, long sequence, Instant observedAt,
                        TelemetrySample latest, Run run, SavedFrame frame, List<Event> events,
                        com.company.project.domain.bo.CleaningCommand command,
                        com.company.project.domain.bo.CleaningCommandStatusBo commandStatus,boolean transportAcknowledgement,
                        List<SavedFrame> additionalFrames, com.company.project.domain.bo.plc.WorkTiming.Manual manualWork,
                        RoundEvidence roundEvidence,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        Map<String,LastMeasuredHeight> measuredHeights) {
        public Write {
            events = List.copyOf(events);additionalFrames=additionalFrames==null?List.of():List.copyOf(additionalFrames);
            measuredHeights=measuredHeights==null?null:Map.copyOf(measuredHeights);
        }
        /** 旧队列无此字段。新检查点中的空字典表示本批没有采到本机高度。 */
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events,com.company.project.domain.bo.CleaningCommand command,
                     com.company.project.domain.bo.CleaningCommandStatusBo commandStatus,boolean transportAcknowledgement,
                     List<SavedFrame> additionalFrames,com.company.project.domain.bo.plc.WorkTiming.Manual manualWork,
                     RoundEvidence roundEvidence) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,
                    transportAcknowledgement,additionalFrames,manualWork,roundEvidence,null);
        }
        public Write withMeasuredHeights(Map<String,LastMeasuredHeight> heights) {
            return new Write(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,
                    transportAcknowledgement,additionalFrames,manualWork,roundEvidence,heights);
        }
        public boolean detailWork() {
            return run!=null && isDetailRule(run.configuration().get("detailRuleVersion"))
                    || additionalFrames.stream().anyMatch(frame->!frame.detailPoints().isEmpty());
        }
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events,com.company.project.domain.bo.CleaningCommand command,
                     com.company.project.domain.bo.CleaningCommandStatusBo commandStatus,boolean transportAcknowledgement,
                     List<SavedFrame> additionalFrames,com.company.project.domain.bo.plc.WorkTiming.Manual manualWork) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,
                    transportAcknowledgement,additionalFrames,manualWork,null);
        }
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events,com.company.project.domain.bo.CleaningCommand command,
                     com.company.project.domain.bo.CleaningCommandStatusBo commandStatus,boolean transportAcknowledgement,
                     List<SavedFrame> additionalFrames) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,
                    transportAcknowledgement,additionalFrames,null);
        }
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events,com.company.project.domain.bo.CleaningCommand command,
                     com.company.project.domain.bo.CleaningCommandStatusBo commandStatus,boolean transportAcknowledgement) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,transportAcknowledgement,List.of());
        }
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events,com.company.project.domain.bo.CleaningCommand command,
                     com.company.project.domain.bo.CleaningCommandStatusBo commandStatus) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,command,commandStatus,true);
        }
        public Write(String captureId,String deviceId,long sequence,Instant observedAt,TelemetrySample latest,
                     Run run,SavedFrame frame,List<Event> events) {
            this(captureId,deviceId,sequence,observedAt,latest,run,frame,events,null,null,false);
        }
    }
    public record AlarmSnapshot(List<Event> active,long highWater) {
        public AlarmSnapshot { active=List.copyOf(active); }
    }
    public record AlarmChange(long sequence,String kind,Event event) {}
    public record AlarmChanges(List<AlarmChange> changes,long highWater) {
        public AlarmChanges { changes=List.copyOf(changes); }
    }
    public record Page<T>(List<T> entries, long total) {
        public Page { entries = List.copyOf(entries); }
    }
    /** 按系统或绞机保存周期运行次数、时长和测量摘要。 */
    public record Period(String systemId, String scopeId, String periodType, Instant start, Instant end,
                         long started, long normalCompleted, long abnormalCompleted, long abnormalEnded,
                         long running, Map<String, Measure> measures, long version, Instant computedAt, long motionMillis,
                         Long systemWorkMillis) {
        public Period(String systemId,String scopeId,String periodType,Instant start,Instant end,long started,
                      long normalCompleted,long abnormalCompleted,long abnormalEnded,long running,
                      Map<String,Measure> measures,long version,Instant computedAt,long motionMillis) {
            this(systemId,scopeId,periodType,start,end,started,normalCompleted,abnormalCompleted,abnormalEnded,running,
                    measures,version,computedAt,motionMillis,null);
        }
        public Period(String systemId,String scopeId,String periodType,Instant start,Instant end,long started,
                      long normalCompleted,long abnormalCompleted,long abnormalEnded,long running,
                      Map<String,Measure> measures,long version,Instant computedAt) {
            this(systemId,scopeId,periodType,start,end,started,normalCompleted,abnormalCompleted,abnormalEnded,running,measures,version,computedAt,0);
        }
        public Period withSystemWorkMillis(Long millis) {
            return new Period(systemId,scopeId,periodType,start,end,started,normalCompleted,abnormalCompleted,abnormalEnded,running,
                    measures,version,computedAt,motionMillis,millis);
        }
    }
    /** 同一统计范围和高度下的测量摘要，参与轮次数单独保存。 */
    public record Height(String systemId, String scopeId, String source, String periodType, Instant periodStart,
                         BigDecimal targetHeight, Measure value, Measure speed, long contributingRuns) {
        public Height {
            if ("SERVO".equals(source)) value = value.magnitudeOfNonPositiveSamples();
        }
    }
    public record PeriodTrend(Period period,List<Height> winchHeights,List<Height> systemHeights,
                              Instant dataThrough,boolean pending,Long systemWorkMillis) {
        public PeriodTrend(Period period,List<Height> winchHeights,List<Height> systemHeights,Instant dataThrough,boolean pending) {
            this(period,winchHeights,systemHeights,dataThrough,pending,null);
        }
    }

    public record AverageWindow(String periodType, java.time.LocalDate startDate, boolean byDay) {
        public AverageWindow(String periodType, java.time.LocalDate startDate) {
            this(periodType,startDate,false);
        }
        public AverageWindow {
            if (byDay && !"MONTH".equals(periodType)) throw new IllegalArgumentException("按日等权仅适用于月报");
        }
    }

    /** 最近已提交的展示点及周期核对状态，后台仍可能有更新版本待算。 */
    public record SavedAverage(List<Height> heights, Instant dataThrough, long computedVersion,
                               long requestedVersion, String unresolvedReason) {}
}
