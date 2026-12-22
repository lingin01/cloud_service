package com.company.project.service.cleaning;
import com.company.project.infrastructure.logging.DetailProgress;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** 单轮或单次手动观测的逐米留样，按动力隔离行程、速度基准及端点事件。 */
final class ForceDetailRetention {
    private static final BigDecimal STILL = new BigDecimal("0.001");
    private static final BigDecimal EDGE = new BigDecimal("0.02");
    private static final BigDecimal MAX_SPEED = new BigDecimal("15");
    private static final Duration MAX_GAP = Duration.ofSeconds(5);
    private static final List<Integer> AUTOMATIC_GRID_CM = List.of(10, 20, 30, 40);
    private final Map<Integer, Axis> axes = new TreeMap<>();
    private final ForceDetailSpool spool;
    private final boolean independent;
    private final List<SavedFrame> closed = new ArrayList<>();
    private final List<WindowDecision> decisions=new ArrayList<>();

    ForceDetailRetention(ForceDetailSpool spool) { this(spool,false); }
    ForceDetailRetention(ForceDetailSpool spool,boolean independent) { this.spool=spool;this.independent=independent; }

    record Candidate(String key,long sequence,DetailPoint detail,java.util.function.Supplier<SavedFrame> payload,
                     ForceDetailSpool.Pointer pointer,BigDecimal measuredRopeTotal) {
        Candidate(SavedFrame frame,DetailPoint detail) { this(frame.sampleKey(),frame.sequence(),detail,()->frame,null,null); }
        SavedFrame frame() { return payload.get(); }
        BigDecimal gridDistance() { return detail.height().subtract(detail.gridHeight()).abs(); }
    }
    record Position(BigDecimal height, Instant at, String session, Long version, long sequence, String direction,
                    BigDecimal ownHeight,Instant ownHeightAt) {}
    private static final class Meter {
        final int number;
        final BigDecimal lower;
        final List<Candidate> points = new ArrayList<>();
        BigDecimal minimum, maximum;
        int maximumGridCm = 40;
        boolean interrupted;
        Meter(int number, BigDecimal base) { this.number=number; lower=base.add(BigDecimal.valueOf(number)); }
        void cover(BigDecimal height) {
            minimum=minimum==null?height:minimum.min(height);
            maximum=maximum==null?height:maximum.max(height);
        }
    }
    private static final class Axis {
        Position previous;
        long sequence=Long.MIN_VALUE;
        String winch, segment, direction, session;
        Long mapping;
        Long forceRule;
        Integer heightReferenceSlot;
        BigDecimal base, lastStopHeight;
        Integer lastClosed;
        boolean moved, stopWritten;
        Candidate departure;
        SavedFrame first;
        AppliedForceSpeed firstSpeed;
        Meter meter;
    }

    record CandidateState(String key,long sequence,DetailPoint detail,ForceDetailSpool.Pointer pointer,SavedFrame frame,
                          BigDecimal measuredRopeTotal) {}
    record MeterState(int number,BigDecimal minimum,BigDecimal maximum,boolean interrupted,List<CandidateState> points,
                      Integer maximumGridCm) {}
    record WindowDecision(int slot,String segment,int meter,Long mappingVersion,Long forceRule,String reason,
                          List<String> selected,List<String> declined,BigDecimal gridStepM) {}
    record AxisState(Position previous,long sequence,String winch,String segment,String direction,String session,Long mapping,
                     Long forceRule,BigDecimal base,BigDecimal lastStopHeight,Integer lastClosed,boolean moved,
                     boolean stopWritten,CandidateState departure,SavedFrame first,AppliedForceSpeed firstSpeed,MeterState meter,
                     Integer heightReferenceSlot) {}

    Map<Integer,AxisState> checkpoint() {
        var state=new TreeMap<Integer,AxisState>();
        axes.forEach((slot,axis) -> {
            var meter=axis.meter;
            state.put(slot,new AxisState(axis.previous,axis.sequence,axis.winch,axis.segment,axis.direction,axis.session,
                    axis.mapping,axis.forceRule,axis.base,axis.lastStopHeight,axis.lastClosed,axis.moved,axis.stopWritten,
                    saved(axis.departure),axis.first,axis.firstSpeed,meter==null?null:new MeterState(meter.number,meter.minimum,
                    meter.maximum,meter.interrupted,meter.points.stream().map(ForceDetailRetention::saved).toList(),meter.maximumGridCm),axis.heightReferenceSlot));
        });
        return state;
    }

    void restore(Map<Integer,AxisState> state) {
        axes.clear();
        closed.clear();
        decisions.clear();
        state.forEach((slot,saved) -> {
            var axis=new Axis();
            axis.previous=saved.previous();axis.sequence=saved.sequence();axis.winch=saved.winch();axis.segment=saved.segment();
            axis.direction=saved.direction();axis.session=saved.session();axis.mapping=saved.mapping();axis.forceRule=saved.forceRule();
            axis.heightReferenceSlot=saved.heightReferenceSlot();
            axis.base=saved.base();axis.lastStopHeight=saved.lastStopHeight();axis.lastClosed=saved.lastClosed();axis.moved=saved.moved();
            axis.stopWritten=saved.stopWritten();axis.departure=restored(saved.departure());axis.first=saved.first();axis.firstSpeed=saved.firstSpeed();
            if (saved.meter()!=null) {
                var meter=saved.meter();
                axis.meter=new Meter(meter.number(),axis.base);
                // 升级前的开放窗口可能已把正好二十厘米的点写入库，只完成该窗口原有的两档选择。
                axis.meter.maximumGridCm=meter.maximumGridCm()==null?20:meter.maximumGridCm();
                axis.meter.minimum=meter.minimum();axis.meter.maximum=meter.maximum();axis.meter.interrupted=meter.interrupted();
                meter.points().forEach(candidate->axis.meter.points.add(restored(candidate)));
            }
            axes.put(slot,axis);
        });
    }

    List<WindowDecision> windowDecisions() {
        var result=List.copyOf(decisions);
        decisions.clear();
        return result;
    }

    private static CandidateState saved(Candidate candidate) {
        if (candidate==null) return null;
        return new CandidateState(candidate.key(),candidate.sequence(),candidate.detail(),candidate.pointer(),
                candidate.pointer()==null?candidate.frame():null,candidate.measuredRopeTotal());
    }

    private Candidate restored(CandidateState state) {
        if (state==null) return null;
        return new Candidate(state.key(),state.sequence(),state.detail(),
                () -> state.pointer()==null?state.frame():spool.read(state.pointer()),state.pointer(),state.measuredRopeTotal());
    }

    /** 各档都在本米段内归格，最后不足一个步长的格以米段上界收口。 */
    private static BigDecimal gridEnd(BigDecimal fineGrid, BigDecimal lower, BigDecimal step) {
        var offset = fineGrid.subtract(lower).divide(step, 0, RoundingMode.CEILING).multiply(step);
        return lower.add(offset.min(BigDecimal.ONE));
    }

    private static BigDecimal automaticGridStep(Meter meter, boolean full) {
        var fineStep = BigDecimal.valueOf(10, 2);
        if (!full || meter.maximumGridCm == 10) return fineStep;
        var fineGrids = new TreeSet<BigDecimal>();
        for (var point : meter.points) fineGrids.add(point.detail().gridHeight());
        if (fineGrids.size() == 10) return fineStep;
        for (int cm : AUTOMATIC_GRID_CM) {
            if (cm == 10) continue;
            var step = BigDecimal.valueOf(cm, 2);
            if (cm == meter.maximumGridCm) return step;
            var covered = new TreeSet<BigDecimal>();
            for (var fineGrid : fineGrids) covered.add(gridEnd(fineGrid, meter.lower, step));
            if (covered.size() == (100 + cm - 1) / cm) return step;
        }
        throw new IllegalStateException("无法识别已保存的明细网格步长 " + meter.maximumGridCm);
    }

    private static List<Candidate> select(List<Candidate> candidates, boolean full,BigDecimal lower, BigDecimal step) {
        var seen = new LinkedHashMap<String, Candidate>();
        candidates.forEach(candidate -> seen.putIfAbsent(candidate.key(), candidate));
        Comparator<Candidate> rank = Comparator.<Candidate>comparingInt(c -> -(c.detail().sensors().size() + (c.detail().servo()?1:0)))
                .thenComparing(c -> c.detail().height().subtract(c.detail().gridHeight()).abs())
                .thenComparing(Comparator.comparingLong(Candidate::sequence).reversed())
                .thenComparing(Candidate::key);
        boolean commonHeight = step != null;
        var groups=new TreeMap<BigDecimal,List<Candidate>>();
        for (var c : seen.values()) {
            var grid = commonHeight ? gridEnd(c.detail().gridHeight(), lower, step) : c.detail().gridHeight();
            var candidate = grid.compareTo(c.detail().gridHeight()) == 0 ? c :
                    new Candidate(c.key(),c.sequence(),c.detail().withGridHeight(grid),c.payload(),c.pointer(),c.measuredRopeTotal());
            groups.computeIfAbsent(grid,k->new ArrayList<>()).add(candidate);
        }
        var selected=new ArrayList<Candidate>();
        for (var group:groups.values()) selected.add(group.stream().min(commonHeight?forceGridRank(group):rank).orElseThrow());
        int goal = Math.min(10, seen.size());
        while (full && !commonHeight && selected.size()<goal) {
            Candidate best=null;
            BigDecimal distance=null;
            for (var c:seen.values()) {
                if (selected.contains(c)) continue;
                var nearest=selected.stream().map(s->s.detail().height().subtract(c.detail().height()).abs())
                        .min(BigDecimal::compareTo).orElseThrow();
                if (best==null || nearest.compareTo(distance)>0 || nearest.compareTo(distance)==0 && rank.compare(c,best)<0) {
                    best=c;distance=nearest;
                }
            }
            selected.add(best);
        }
        return selected.stream().sorted(Comparator.comparingLong(Candidate::sequence)).toList();
    }

    /** 通道完整度及厘米级距离相同时优先留下相对格内首笔实测双绳合力变化较大的样本。 */
    private static Comparator<Candidate> forceGridRank(List<Candidate> group) {
        var baseline=group.stream().map(Candidate::measuredRopeTotal).filter(Objects::nonNull).findFirst().orElse(null);
        return Comparator.<Candidate>comparingInt(c->-(c.detail().sensors().size()+(c.detail().servo()?1:0)))
                .thenComparing(c->c.gridDistance().setScale(2,RoundingMode.CEILING))
                .thenComparing(c->c.gridDistance().signum()==0 || baseline==null || c.measuredRopeTotal()==null?
                        BigDecimal.ZERO:baseline.subtract(c.measuredRopeTotal()).abs().negate())
                .thenComparing(Candidate::gridDistance).thenComparingLong(Candidate::sequence).thenComparing(Candidate::key);
    }

    List<SavedFrame> observeManual(PlcDeviceSnapshotBo raw,TelemetrySample sample,Device config,AppliedForceSpeed applied) {
        return collect(raw,sample,config,OperationMode.MANUAL,null,applied);
    }

    List<SavedFrame> observeAutomatic(PlcDeviceSnapshotBo raw,TelemetrySample sample,Device config,String runCode,AppliedForceSpeed applied) {
        return collect(raw,sample,config,OperationMode.AUTO,independent?runCode:Objects.requireNonNull(runCode),applied);
    }

    private List<SavedFrame> collect(PlcDeviceSnapshotBo raw, TelemetrySample sample, Device config,
                                     OperationMode mode,String runCode, AppliedForceSpeed applied) {
        if (!raw.online() || sample.operationMode()!=mode || raw.acquisition().sessionId()==null || config==null
                || config.getHeightMin()==null
                || raw.acquisition().mappingVersion()==null || !Objects.equals(raw.acquisition().mappingVersion(),config.getConfigurationVersion())) {
            if (independent) {
                axes.values().forEach(axis->{if (axis.meter!=null) axis.meter.interrupted=true;});
                return finishAll();
            }
            breakContinuity();
            if (raw.online() && spool!=null) {
                var evidence=new SavedFrame(raw.deviceId()+":"+raw.sequence(),runCode,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample);
                spool.append(evidence,0,sample.operationMode()!=mode?"MODE_UNCONFIRMED":"MAPPING_UNCONFIRMED");
            }
            return drain();
        }
        var frame = new SavedFrame(raw.acquisition().sessionId()+":"+raw.sequence(),runCode,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample);
        // 本机优先。异常轴才借用同批第一台有效轴，切换来源时封口，避免跨来源推算行程。
        Integer donor=referenceSlot(raw,sample);
        var donorAxis=donor==null?null:axes.get(donor);
        // 切换时只比较同一参考轴的两次位置。不能用异常轴上一高度计算速度。
        Position priorDonor=donorAxis!=null && donor.equals(donorAxis.heightReferenceSlot)?donorAxis.previous:null;
        for (int index=0; index<sample.winches().size(); index++) {
            var winch=sample.winches().get(index);
            if (winch.winchId()==null || winch.winchId().isBlank()) continue;
            int slot=index+1;
            Integer referenceSlot=heightPoint(raw,sample,winch)!=null
                    ? (independent && mode==OperationMode.AUTO?Integer.valueOf(slot):null) : donor;
            var axis=axes.computeIfAbsent(slot, ignored->new Axis());
            if (axis.winch!=null && (!axis.winch.equals(winch.winchId()) || !Objects.equals(axis.session,raw.acquisition().sessionId())
                    || !Objects.equals(axis.mapping,raw.acquisition().mappingVersion())
                    || !Objects.equals(axis.heightReferenceSlot,referenceSlot)
                    || independent && !Objects.equals(axis.forceRule,sample.forceRuleVersion()))) {
                if (independent && axis.meter!=null) axis.meter.interrupted=true;
                finish(axis,slot,closed);
                boolean borrowing=priorDonor!=null && donor.equals(referenceSlot) && donor!=slot
                        && !Objects.equals(axis.heightReferenceSlot,referenceSlot)
                        && Objects.equals(axis.session,raw.acquisition().sessionId())
                        && Objects.equals(axis.mapping,raw.acquisition().mappingVersion())
                        && Objects.equals(axis.forceRule,sample.forceRuleVersion());
                axis=new Axis();axes.put(slot,axis);
                if (borrowing) axis.previous=new Position(priorDonor.height(),priorDonor.at(),priorDonor.session(),
                        priorDonor.version(),priorDonor.sequence(),"UNKNOWN",null,null);
            }
            axis.winch=winch.winchId();
            axis.session=raw.acquisition().sessionId();axis.mapping=raw.acquisition().mappingVersion();
            axis.forceRule=sample.forceRuleVersion();
            axis.heightReferenceSlot=referenceSlot;
            if (raw.sequence()<=axis.sequence) continue;
            var previous=axis.previous;
            try { observe(axis,slot,frame,winch,config,mode==OperationMode.MANUAL,applied,closed,false);axis.sequence=raw.sequence(); }
            catch(java.io.UncheckedIOException unavailable) { axis.previous=previous;throw unavailable; }
        }
        return drain();
    }

    private void observe(Axis axis,int slot,SavedFrame frame,TelemetrySample.WinchSample winch,Device config,
                         boolean includeDescent,AppliedForceSpeed applied,List<SavedFrame> result,boolean firstConfirmedUp) {
        var raw=frame.raw();
        var acquisition=raw.acquisition();
        var heightAxis=axis.heightReferenceSlot==null?winch:frame.sample().winches().get(axis.heightReferenceSlot-1);
        var heightPoint=heightPoint(frame,heightAxis);
        if (heightPoint==null) {
            axis.previous=null;
            axis.first=null;
            if (axis.meter!=null) {
                axis.meter.interrupted=true;
                if (independent) finish(axis,slot,result);
            }
            evidence(frame,slot,"HEIGHT_UNCONFIRMED");return;
        }
        var height=heightAxis.heightMeters();
        var prior=axis.previous;
        String direction=winch.direction()==null?"UNKNOWN":winch.direction();
        var at=heightPoint.observedAt();
        var ownPoint=heightAxis==winch?heightPoint:heightPoint(frame,winch);
        if (ownPoint==null && acquisition.readGroups().contains(PlcReadGroup.HEIGHT_SPEED))
            evidence(frame,slot,"OWN_HEIGHT_UNCONFIRMED");
        var ownHeight=ownPoint==null?null:winch.heightMeters();
        var ownAt=ownPoint==null?null:ownPoint.observedAt();
        // Another polling group may carry the same encoder observation. Wait for a
        // new position without closing this meter or assigning a new force to the old height.
        if (axis.heightReferenceSlot!=null && prior!=null && at.equals(prior.at())
                && acquisition.sessionId().equals(prior.session()) && Objects.equals(acquisition.mappingVersion(),prior.version())
                && height.compareTo(prior.height())==0) return;
        var decisions=frame.sample().speedDisplay();
        var frozen=decisions==null?null:decisions.devices().get(winch.winchId());
        var speedPoint=point(raw,winch.winchId(),"winchSpeed",null);
        boolean directStop = "STOP".equals(direction) && frozen != null && frozen.current()
                && DetailSpeedBasis.CONFIRMED_STOP.name().equals(frozen.source())
                && frozen.value() != null && frozen.value().signum() == 0
                && fresh(speedPoint,raw.sampledAt()) && "m/min".equals(speedPoint.unit())
                && speedPoint.rawValue() != null && speedPoint.rawValue().signum() == 0 && speedPoint.value().signum() == 0;
        if (prior!=null && (!acquisition.sessionId().equals(prior.session()) || !Objects.equals(acquisition.mappingVersion(),prior.version())
                || !at.isAfter(prior.at()) || Duration.between(prior.at(),at).compareTo(MAX_GAP)>0)) {
            if (axis.meter!=null) axis.meter.interrupted=true;
            prior=null;
        }
        if (independent && !firstConfirmedUp) {
            if (prior==null || !plausible(prior,height,at)) {
                if (axis.meter!=null) { axis.meter.interrupted=true;finish(axis,slot,result); }
                axis.direction=null;axis.base=null;axis.lastClosed=null;axis.departure=null;axis.moved=false;axis.stopWritten=false;
                axis.previous=new Position(height,at,acquisition.sessionId(),acquisition.mappingVersion(),raw.sequence(),direction,ownHeight,ownAt);
                axis.first=frame;axis.firstSpeed=applied;
                return;
            }
            var delta=height.subtract(prior.height());
            boolean ownRising=ownHeight!=null && prior.ownHeight()!=null && ownAt!=null && prior.ownHeightAt()!=null
                    && ownAt.isAfter(prior.ownHeightAt()) && ownHeight.subtract(prior.ownHeight()).compareTo(STILL)>0;
            // 编码器异常时按同批正常轴高度筛选本机拉力。仍尊重明确停机和反向反馈。
            boolean byReference=ownPoint==null && heightAxis!=winch
                    && heightAxis.running() && winch.running() && !"DOWN".equals(direction);
            if (byReference && delta.compareTo(STILL)>0 && !directStop) direction="UP";
            if (heightAxis!=winch && delta.compareTo(STILL)>0
                    && (directStop || "DOWN".equals(direction) || !"UP".equals(direction) && !ownRising)) {
                axis.first=null;
                axis.previous=new Position(height,at,acquisition.sessionId(),acquisition.mappingVersion(),raw.sequence(),direction,ownHeight,ownAt);
                if (axis.meter!=null) { axis.meter.interrupted=true;finish(axis,slot,result); }
                evidence(frame,slot,"AXIS_NOT_ASCENDING");
                return;
            }
            if (directStop) {
                // 本机同批已确认零速。留样窗口内的上一高度可能早于实时判速使用的高度。
                axis.first=null;
            } else if (delta.compareTo(STILL)>0) {
                direction="UP";
                if (axis.first!=null && axis.departure==null) {
                    var initial=axis.first;
                    axis.previous=null;
                    observe(axis,slot,initial,initial.sample().winches().get(slot-1),config,false,axis.firstSpeed,result,true);
                    prior=axis.previous;
                }
                axis.first=null;
            } else if (delta.compareTo(STILL.negate())<0) {
                direction="DOWN";
                axis.first=null;
            } else if (!"STOP".equals(direction)) {
                axis.previous=new Position(height,at,acquisition.sessionId(),acquisition.mappingVersion(),raw.sequence(),prior.direction(),ownHeight,ownAt);
                if (axis.first!=null) { axis.first=frame;axis.firstSpeed=applied; }
                return;
            } else {
                axis.first=null;
            }
        }
        if (firstConfirmedUp && !directStop) direction="UP";
        if (prior!=null && !Set.of("UP","DOWN","STOP").contains(direction)) {
            int sign=height.subtract(prior.height()).compareTo(STILL);
            if (sign>0) direction="UP";
            else if (height.subtract(prior.height()).compareTo(STILL.negate())<0) direction="DOWN";
        }
        axis.previous=new Position(height,at,acquisition.sessionId(),acquisition.mappingVersion(),raw.sequence(),direction,ownHeight,ownAt);
        var sensors=new TreeSet<String>();
        for (var rope:frame.sample().ropes())
            if (winch.winchId().equals(rope.winchId()) && rope.sensorId()!=null && rope.valid() && rope.tension()!=null
                    && rope.displayTensionKg()!=null && fresh(point(raw,winch.winchId(),"ropeTension",rope.sensorId()),raw.sampledAt())) sensors.add(rope.sensorId());
        boolean servo=winch.torqueValid() && winch.torqueKg()!=null && winch.displayTorqueKg()!=null
                && fresh(point(raw,winch.winchId(),"winchTorque",null),raw.sampledAt());
        boolean force=!sensors.isEmpty()||servo;
        if ("STOP".equals(direction) && (directStop && (heightAxis==winch || "STOP".equals(heightAxis.direction()))
                || prior!=null && height.subtract(prior.height()).abs().compareTo(STILL)<=0)) {
            if (axis.meter!=null) axis.meter.cover(height);
            var bottom=config.getHeightMin();var top=config.getHeightMax();
            DetailMotion end=bottom!=null&&height.subtract(bottom).abs().compareTo(EDGE)<=0?DetailMotion.BOTTOM_STOP
                    :top!=null&&height.subtract(top).abs().compareTo(EDGE)<=0?DetailMotion.TOP_STOP:null;
            if (end==null && frame.sample().operationMode()==OperationMode.AUTO) {
                var zone=AutomaticTravelTiming.candidate(height,bottom,top);
                if (zone==AutomaticTravelTiming.End.TOP && (!axis.moved || "UP".equals(axis.direction))) end=DetailMotion.TOP_STOP;
                if (zone==AutomaticTravelTiming.End.BOTTOM && (!axis.moved || "DOWN".equals(axis.direction))) end=DetailMotion.BOTTOM_STOP;
            }
            if (end==null && directStop && axis.moved) end=DetailMotion.MOTION_STOP;
            if (end==null) {
                if (independent && axis.meter!=null) {
                    finish(axis,slot,result);
                    axis.base=null;
                }
                return;
            }
            if (!force) return;
            if (decisions!=null && (frozen==null || !DetailSpeedBasis.CONFIRMED_STOP.name().equals(frozen.source()))) return;
            if (axis.segment==null) axis.segment=UUID.randomUUID().toString();
            var stop=new Candidate(frame,new DetailPoint(axis.segment,null,end,height,BigDecimal.ZERO,
                    DetailSpeedBasis.CONFIRMED_STOP,sensors,servo,at,
                    directStop ? frozen.priorSequence() : Long.valueOf(prior.sequence()),
                    directStop ? frozen.priorObservedAt() : prior.at(),acquisition.mappingVersion(),
                    ruleVersion(),null,axis.heightReferenceSlot));
            if (axis.moved && !axis.stopWritten) {
                finish(axis,slot,result);result.add(selected(slot,stop));axis.stopWritten=true;axis.lastStopHeight=height;
                if (end==DetailMotion.MOTION_STOP) axis.base=null;
            } else if (!axis.moved) axis.departure=stop;
            return;
        }
        if (!"UP".equals(direction) && !"DOWN".equals(direction)) {
            if (!"STOP".equals(direction)) evidence(frame,slot,"DIRECTION_UNCONFIRMED");
            return;
        }
        boolean up="UP".equals(direction);
        var base=config.getHeightMin();
        if (axis.base==null || !axis.direction.equals(direction) || axis.base.compareTo(base)!=0) {
            finish(axis,slot,result);
            axis.direction=direction;axis.segment=UUID.randomUUID().toString();
            axis.base=base;
            axis.lastClosed=null;
        }
        if (axis.departure!=null) {
            if (prior!=null && raw.acquisition().mappingVersion().equals(axis.departure.detail().mappingVersion())
                    && raw.acquisition().sessionId().equals(axis.departure.frame().raw().acquisition().sessionId()))
                result.add(selected(slot,axis.departure));
            axis.departure=null;
        }
        axis.moved=true;
        if (prior!=null && "STOP".equals(prior.direction()) || axis.lastStopHeight==null
                || height.subtract(axis.lastStopHeight).abs().compareTo(EDGE)>0) axis.stopWritten=false;
        int centimeters=height.subtract(axis.base).movePointRight(2).setScale(0,RoundingMode.HALF_UP).intValueExact();
        int number=Math.floorDiv(centimeters-(up?1:0),100);
        if (axis.lastClosed!=null && (up?number<=axis.lastClosed:number>=axis.lastClosed)) return;
        boolean continuous=prior!=null && (direction.equals(prior.direction()) || "STOP".equals(prior.direction()))
                && plausible(prior,height,at);
        if (axis.meter!=null && number!=axis.meter.number) {
            if (up?number<axis.meter.number:number>axis.meter.number) return;
            if (continuous) axis.meter.cover(height);
            else axis.meter.interrupted=true;
            finish(axis,slot,result);
        }
        if (axis.meter==null) {
            axis.meter=new Meter(number,axis.base);
            if (continuous) axis.meter.cover(prior.height());
            if (axis.heightReferenceSlot!=null && up && height.compareTo(axis.meter.lower)>0
                    && (!continuous || prior.height().compareTo(axis.meter.lower)>0)) axis.meter.maximumGridCm=10;
        } else if (!continuous) axis.meter.interrupted=true;
        axis.meter.cover(height);
        if (!includeDescent && !up) return;
        if (!force) {evidence(frame,slot,"NO_VALID_FORCE");return;}
        BigDecimal measured=fresh(speedPoint,raw.sampledAt())?speedPoint.value():null;
        BigDecimal estimated=null;
        if (prior!=null && direction.equals(prior.direction()) && ownHeight!=null && prior.ownHeight()!=null
                && prior.ownHeightAt()!=null && ownAt.isAfter(prior.ownHeightAt())
                && Duration.between(prior.ownHeightAt(),ownAt).compareTo(MAX_GAP)<=0) {
            var delta=ownHeight.subtract(prior.ownHeight());
            if (up?delta.compareTo(STILL)>0:delta.compareTo(STILL.negate())<0) estimated=delta.abs().multiply(BigDecimal.valueOf(60))
                    .divide(BigDecimal.valueOf(Duration.between(prior.ownHeightAt(),ownAt).toNanos(),9),MathContext.DECIMAL128);
        }
        var setting=applied!=null && Objects.equals(acquisition.mappingVersion(),applied.mappingVersion())
                && Objects.equals(acquisition.policyVersion(),applied.policyVersion())
                && applied.observedAt()!=null && !applied.observedAt().isAfter(at)?applied.value():null;
        var limit=MAX_SPEED;
        if (!validSpeed(estimated,limit)) estimated=null;
        if (measured!=null && (!validSpeed(measured,limit) || estimated!=null
                && measured.subtract(estimated).abs().compareTo(new BigDecimal("0.5").max(estimated.multiply(new BigDecimal("0.25"))))>0)) measured=null;
        var speed=measured!=null?measured:estimated!=null?estimated:setting;
        var basis=measured!=null?DetailSpeedBasis.MEASURED:estimated!=null?DetailSpeedBasis.HEIGHT_DELTA:DetailSpeedBasis.APPLIED_SETTING;
        Long priorSequence=estimated!=null&&measured==null?prior.sequence():null;
        Instant priorAt=estimated!=null&&measured==null?prior.ownHeightAt():null;
        if (decisions!=null) {
            speed=frozen==null?null:frozen.value();
            basis=frozen==null?DetailSpeedBasis.UNAVAILABLE:DetailSpeedBasis.valueOf(frozen.source());
            if (basis==DetailSpeedBasis.CONFIRMED_STOP || !validSpeed(speed,limit)) {
                speed=null; basis=DetailSpeedBasis.UNAVAILABLE;
            }
            priorSequence=frozen==null?null:frozen.priorSequence();
            priorAt=frozen==null?null:frozen.priorObservedAt();
            applied=frozen==null?null:frozen.applied();
        } else if (!validSpeed(speed,limit)) {
            if (!independent) { evidence(frame,slot,"SPEED_UNCONFIRMED");return; }
            speed=null;basis=DetailSpeedBasis.UNAVAILABLE;
        }
        var directionEvent=up?DetailMotion.UP:DetailMotion.DOWN;
        var reference=independent && (speed==null || basis==DetailSpeedBasis.APPLIED_SETTING)
                && ownPoint==null && decisions!=null
                ? SameFrameSpeed.reference(raw,frame.sample(),slot-1,decisions.devices()) : null;
        Integer speedSlot=null;
        if (reference!=null && validSpeed(reference.value(),limit)) {
            speedSlot=reference.referenceSlot();
            var donor=decisions.devices().get(frame.sample().winches().get(speedSlot-1).winchId());
            // 速度列写采用值，计算方式和差分前点属于来源轴。原始采集帧始终保留本机读数。
            speed=donor.value();
            basis=DetailSpeedBasis.valueOf(donor.source());
            priorSequence=donor.priorSequence();
            priorAt=donor.priorObservedAt();
        }
        var detail=new DetailPoint(axis.segment,RunHistoryBo.detailGridHeight(axis.base,height,directionEvent),directionEvent,height,speed,
                basis,sensors,servo,at,priorSequence,priorAt,acquisition.mappingVersion(),
                ruleVersion(),basis==DetailSpeedBasis.APPLIED_SETTING?applied:null,axis.heightReferenceSlot,speedSlot);
        var total=sensors.size()==2?frame.sample().winchRopeForce(winch.winchId(),false):null;
        // 正在跟踪完整米段时，只有米段末端同时是四档的边界，其他候选等封口再发布。
        boolean stableBoundary=axis.meter.maximumGridCm==40 && !axis.meter.interrupted
                ?height.compareTo(axis.meter.lower.add(BigDecimal.ONE))==0
                :height.subtract(axis.base).remainder(BigDecimal.valueOf(20,2)).signum()==0;
        boolean early=independent && up && servo && sensors.size()==2 && height.compareTo(detail.gridHeight())==0
                && stableBoundary
                && axis.meter.points.stream().noneMatch(c->c.detail().sensors().size()==2 && c.detail().servo()
                    && c.detail().height().compareTo(height)==0);
        if (spool==null) axis.meter.points.add(new Candidate(frame.sampleKey(),frame.sequence(),detail,()->frame,null,total));
        else {
            var stored=spool.append(selected(slot,new Candidate(frame,detail)),slot,"CANDIDATE");
            DetailProgress.selection(frame.sample().deviceId(),slot,
                    sensors.size()==2 && servo?"候选齐全":"部分通道候选");
            axis.meter.points.add(new Candidate(frame.sampleKey(),frame.sequence(),detail,()->spool.read(stored),stored,total));
        }
        // 全通道、正好格高的上行点已经达到该格的最高排序。
        if (early)
            result.add(selected(slot,new Candidate(frame,detail)));
    }

    private String ruleVersion() { return independent?RunHistoryBo.INDEPENDENT_DETAIL_RULE:RunHistoryBo.DETAIL_RULE; }

    private static boolean plausible(Position prior,BigDecimal height,Instant at) {
        return plausible(prior.height(),prior.at(),height,at);
    }

    static boolean plausible(BigDecimal previousHeight,Instant previousAt,BigDecimal height,Instant at) {
        return height.subtract(previousHeight).abs().multiply(BigDecimal.valueOf(60))
                .compareTo(MAX_SPEED.multiply(BigDecimal.valueOf(Duration.between(previousAt,at).toNanos(),9)))<=0;
    }

    private void evidence(SavedFrame frame,int slot,String decision) {
        if(spool==null)return;
        spool.append(frame,slot,decision);
        DetailProgress.selection(frame.sample().deviceId(),slot,switch(decision){
            case "HEIGHT_UNCONFIRMED" -> "高度未确认";
            case "OWN_HEIGHT_UNCONFIRMED" -> "本机高度未确认";
            case "AXIS_NOT_ASCENDING" -> "未上行";
            case "DIRECTION_UNCONFIRMED" -> "方向未确认";
            case "NO_VALID_FORCE" -> "无有效拉力";
            case "SPEED_UNCONFIRMED" -> "速度未确认";
            default -> decision;
        });
    }

    private static boolean validSpeed(BigDecimal speed,BigDecimal limit) {
        return speed!=null && speed.compareTo(new BigDecimal("0.0000005"))>=0 && speed.compareTo(limit)<=0;
    }

    List<SavedFrame> finishAll() {
        axes.forEach((slot,axis)->finish(axis,slot,closed));
        axes.clear();return drain();
    }

    private List<SavedFrame> drain() {
        if (independent && closed.size()>1) {
            // A single PLC sample can finish several winch windows in this observation.
            // Keep every slot decision, but persist its common raw and converted snapshot once.
            record OwnedSample(String recordCode, String sampleKey) {}
            var batches = new LinkedHashMap<OwnedSample, SavedFrame>();
            for (var frame : closed) {
                var key = new OwnedSample(frame.recordCode(), frame.sampleKey());
                batches.merge(key, frame, RunHistoryBo::mergeFrames);
            }
            closed.clear();
            return List.copyOf(batches.values());
        }
        var frames=List.copyOf(closed);closed.clear();return frames;
    }

    void breakContinuity() { axes.values().forEach(axis->{
        axis.previous=null;
        if (axis.meter!=null) axis.meter.interrupted=true;
    }); }

    private void finish(Axis axis,int slot,List<SavedFrame> result) {
        var meter=axis.meter;
        if (meter==null) return;
        boolean full=!meter.interrupted && meter.minimum!=null && meter.minimum.compareTo(meter.lower)<=0
                && meter.maximum.compareTo(meter.lower.add(BigDecimal.ONE))>=0;
        var step=axis.heightReferenceSlot!=null && !meter.points.isEmpty()?automaticGridStep(meter,full):null;
        var selected=select(meter.points,full,meter.lower,step);
        result.addAll(selected.stream().map(candidate->selected(slot,candidate)).toList());
        if (independent) {
            var keys=selected.stream().map(Candidate::key).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            decisions.add(new WindowDecision(slot,axis.segment,meter.number,axis.mapping,axis.forceRule,
                    full?"COMPLETE":meter.interrupted?"INTERRUPTED":"PARTIAL",List.copyOf(keys),
                    meter.points.stream().map(Candidate::key).filter(key->!keys.contains(key)).distinct().toList(),step));
        }
        axis.lastClosed=meter.number;axis.meter=null;
    }

    private static SavedFrame selected(int slot,Candidate candidate) {
        var f=candidate.frame();
        return new SavedFrame(f.sampleKey(),f.recordCode(),f.sequence(),f.sampledAt(),Map.of(),f.raw(),f.sample(),Map.of(slot,candidate.detail()));
    }

    private static PlcDeviceSnapshotBo.Point point(PlcDeviceSnapshotBo raw,String winch,String field,String sensor) {
        return raw.points().stream().filter(p->field.equals(p.field()) && winch.equals(p.winchId())
                && (sensor==null || sensor.equals(p.sensorId()))).findFirst().orElse(null);
    }

    private static boolean fresh(PlcDeviceSnapshotBo.Point point,Instant at) {
        return point!=null && point.valid() && point.value()!=null && point.observedAt()!=null && !point.observedAt().isAfter(at)
                && Duration.between(point.observedAt(),at).compareTo(MAX_GAP)<=0;
    }

    private static PlcDeviceSnapshotBo.Point heightPoint(SavedFrame frame, TelemetrySample.WinchSample axis) {
        return heightPoint(frame.raw(),frame.sample(),axis);
    }

    static PlcDeviceSnapshotBo.Point heightPoint(PlcDeviceSnapshotBo raw,TelemetrySample sample,TelemetrySample.WinchSample axis) {
        if (raw==null || axis.winchId()==null || axis.winchId().isBlank()) return null;
        var height=point(raw,axis.winchId(),"encoderCount",null);
        if (height==null) height=point(raw,axis.winchId(),"winchHeight",null);
        return height!=null && height.observedAt()!=null && EncoderHealth.usable(raw,sample,axis,height)?height:null;
    }

    static Integer referenceSlot(PlcDeviceSnapshotBo raw,TelemetrySample sample) {
        for (int i=0;i<sample.winches().size();i++)
            if (heightPoint(raw,sample,sample.winches().get(i))!=null) return i+1;
        return null;
    }

    static boolean observedReferenceAscent(PlcDeviceSnapshotBo oldRaw,TelemetrySample before,
                                          PlcDeviceSnapshotBo raw,TelemetrySample current) {
        if (oldRaw==null || before==null || before.winches().isEmpty() || current.winches().isEmpty()
                || !oldRaw.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED)
                || !raw.acquisition().readGroups().contains(com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED)) return false;
        if (!Objects.equals(oldRaw.deviceId(),raw.deviceId())
                || !Objects.equals(oldRaw.acquisition().sessionId(),raw.acquisition().sessionId())
                || !Objects.equals(oldRaw.acquisition().mappingVersion(),raw.acquisition().mappingVersion())) return false;
        var slot=referenceSlot(raw,current);
        if (slot==null || !slot.equals(referenceSlot(oldRaw,before))) return false;
        var previous=before.winches().get(slot-1);
        var axis=current.winches().get(slot-1);
        if (!Objects.equals(previous.winchId(),axis.winchId())) return false;
        var first=heightPoint(oldRaw,before,previous);
        var last=heightPoint(raw,current,axis);
        return first!=null && last!=null && last.observedAt().isAfter(first.observedAt())
                && Duration.between(first.observedAt(),last.observedAt()).compareTo(MAX_GAP)<=0
                && axis.heightMeters().subtract(previous.heightMeters()).compareTo(STILL)>0
                && plausible(previous.heightMeters(),first.observedAt(),axis.heightMeters(),last.observedAt());
    }

    static BigDecimal ownOrReference(SavedFrame frame,TelemetrySample.WinchSample own,BigDecimal reference) {
        return heightPoint(frame,own)!=null?own.heightMeters():reference;
    }

    static BigDecimal effectiveHeight(SavedFrame frame,int slot) {
        return ownOrReference(frame,frame.sample().winches().get(slot-1),referenceHeight(frame));
    }

    static BigDecimal referenceHeight(SavedFrame frame) {
        var slot=referenceSlot(frame.raw(),frame.sample());
        return slot==null?null:frame.sample().winches().get(slot-1).heightMeters();
    }
}
