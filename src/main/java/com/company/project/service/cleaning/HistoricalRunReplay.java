package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcSettingsCodec;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** 离线重放已核准的完整 PLC 观测，沿用实时往返、停稳和工时口径。 */
public final class HistoricalRunReplay {
    private static final Duration MAX_GAP = Duration.ofSeconds(5);
    private HistoricalRunReplay() {}

    public static Run confirm(long system, long sourceId, String source, long mapping, Device target,
                              List<PlcDeviceSnapshotBo> measurements) {
        if (measurements.size()<4) throw invalid("INSUFFICIENT_TRAVEL_OBSERVATIONS");
        var expected = target.getPoints().stream().filter(p->p.isEnabled() && "encoderCount".equals(p.getField())).toList();
        if (expected.size()!=4) throw invalid("ENCODER_PARTICIPANTS_UNVERIFIED");
        var winches=new TreeSet<String>();
        expected.forEach(p->winches.add(p.getWinchId()));
        String session=measurements.get(0).acquisition().sessionId();
        if (session==null || session.isBlank()) throw invalid("SESSION_UNVERIFIED");
        var converter=new CleaningDeviceConverter();
        PlcDeviceSnapshotBo previous=null;
        TelemetrySample before=null;
        boolean previouslyLevel=false;
        AutomaticTravelTiming travel=null;
        RoundObservations round=null;
        PlcDeviceSnapshotBo first=null;
        Map<String,Object> configuration=null;
        for (var raw : measurements) {
            if (!raw.online() || !source.equals(raw.deviceId()) || !session.equals(raw.acquisition().sessionId())
                    || !Objects.equals(mapping,raw.acquisition().mappingVersion()) || !raw.operationModeAligned()
                    || previous!=null && (raw.sequence()<=previous.sequence() || !AutomaticTravelTiming.sameAcquisition(previous,raw,MAX_GAP)))
                throw invalid("TRAVEL_SESSION_OR_CONTINUITY_CONFLICT");
            if (!expected.stream().allMatch(p->raw.points().stream().filter(v->p.getId().equals(v.pointId())
                    && "encoderCount".equals(v.field()) && p.getIndex()==v.index() && p.getWinchId().equals(v.winchId())
                    && SamplingEvidence.fresh(v,raw.sampledAt()) && v.rawValue()!=null && v.rawValue().signum()!=0
                    && v.rawValue().stripTrailingZeros().scale()<=0 && v.rawValue().compareTo(BigDecimal.valueOf(Integer.MIN_VALUE))>=0
                    && v.rawValue().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))<=0
                    && v.rawValue().compareTo(v.value())==0).count()==1))
                throw invalid("TRAVEL_ENCODER_UNVERIFIED");
            var verifiedMode=raw.points().stream().filter(p->"operationMode".equals(p.field()) && p.index()==1
                    && SamplingEvidence.fresh(p,raw.sampledAt())).map(PlcDeviceSnapshotBo.Point::value).findFirst().orElse(null);
            var mode=OperationMode.fromFeedback(verifiedMode);
            var sample=converter.toRealtime(raw,before,target).withForcePolicy(mode,mode,raw.operationModeObservedAt(),null);
            if (!AutomaticTravelTiming.motionEligible(sample) || !RunHistoryTracker.validPosition(sample)
                    || !winches.equals(RunHistoryTracker.participants(sample)))
                throw invalid("TRAVEL_MODE_OR_POSITION_UNVERIFIED");
            if (before!=null) {
                var motion=RunHistoryTracker.motionBetween(before,sample);
                var lastEnd=RunHistoryTracker.endpoint(before,target.getHeightMin(),target.getHeightMax());
                var end=RunHistoryTracker.endpoint(sample,target.getHeightMin(),target.getHeightMax());
                if (!motion.agreesWith(before,sample)) throw invalid("TRAVEL_DIRECTIONS_CONFLICT");
                if (travel==null && AutomaticTravelTiming.departs(lastEnd,motion,before,sample,previouslyLevel)) {
                    first=raw;
                    var identity=system+"/"+sourceId+"/"+session+"/"+raw.sequence()+"/"+raw.sampledAt();
                    String key="REC-"+UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
                    travel=new AutomaticTravelTiming(lastEnd,raw.sampledAt());
                    travel.anchor(before,target.getHeightMin(),target.getHeightMax());
                    configuration = configuration(target,mapping,raw,lastEnd);
                    round=new RoundObservations(key,raw.sampledAt(),
                            RoundWaitOpening.resolve(raw.sampledAt(),configuration.get("settingsApplied"),null));
                }
                previouslyLevel=motion.stopped();
                if (travel!=null) {
                    round.status(raw);
                    boolean stopped=motion.stoppedAt(sample);
                    round.measurement(raw,sample,stopped,motion.up()||motion.down(),travel.atTurnaround(travel.observedEnd(sample,end)));
                    travel.movement(before.sampledAt(),sample.sampledAt(),before,sample,motion);
                    String result=travel.observe(lastEnd,end,motion,before,sample,
                            round.continuousCompletion()!=null);
                    if (result!=null) {
                        if (!"TRAVEL_COMPLETED".equals(result) || travel.abnormal() || !travel.hasMotion()
                                || raw!=measurements.get(measurements.size()-1))
                            throw invalid("WINDOW_IS_NOT_ONE_CONFIRMED_ROUND");
                        round.end(raw.sampledAt(),RoundWaitOpening.intervalSeconds(configuration.get("settingsApplied")));
                        var evidence=round.snapshot();
                        configuration.put(RunHistoryBo.ROUND_EVIDENCE_KEY,evidence);
                        travel.recordEndpoints(configuration);
                        configuration.put("completeAscent",true);
                        return new Run(evidence.runCode(),source,first.sampledAt(),raw.sampledAt(),raw.sampledAt(),
                                "ENDED","NORMAL_COMPLETED",result,false,false,raw.sequence(),Map.of(),Map.of(),Set.of(),
                                configuration).withTiming(travel.result());
                    }
                }
            }
            previous=raw;
            before=sample;
        }
        throw invalid("COMPLETE_RETURN_UNPROVEN");
    }

    private static Map<String,Object> configuration(Device target,long originalMapping,PlcDeviceSnapshotBo raw,
                                                      AutomaticTravelTiming.End start) {
        var facts=new LinkedHashMap<String,Object>();
        facts.put("operationMode",OperationMode.AUTO.code());
        facts.put("operationModeSource","HISTORICAL_TRAVEL_REPLAY");
        facts.put("cycleRuleVersion",AutomaticTravelTiming.RULE_VERSION);
        facts.put("selectionRuleVersion",RunHistoryBo.SELECTION_RULE);
        facts.put("historySamplePolicy",RunHistoryBo.REPRESENTATIVE_STORAGE);
        facts.put("detailRuleVersion",RunHistoryBo.INDEPENDENT_DETAIL_RULE);
        facts.put("startingEnd",start.name());
        facts.put("firstDirection",start.leavingDirection());
        facts.put("heightMin",target.getHeightMin());
        facts.put("heightMax",target.getHeightMax());
        facts.put("historyJumpAbsoluteKg",target.getHistoryJumpAbsoluteKg());
        facts.put("historyJumpRelative",target.getHistoryJumpRelative());
        facts.put("encoderBottomCounts",new TreeMap<>(target.getEncoderBottomCounts()));
        facts.put("verifiedLowestEncoderCounts",new TreeMap<>(target.getVerifiedLowestEncoderCounts()));
        facts.put("verifiedLowestHeight",target.getVerifiedLowestHeight());
        facts.put("encoderReferenceHeight",target.getEncoderReferenceHeight());
        facts.put("plcMappingVersion",originalMapping);
        facts.put("historicalHeightTargetMappingVersion",target.getConfigurationVersion());
        if (raw.acquisition().policyVersion()!=null) facts.put("plcPolicyVersion",raw.acquisition().policyVersion());
        PlcSettingsCodec.decode(target,raw).ifPresent(snapshot->facts.put("settingsApplied",snapshot));
        return facts;
    }

    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
