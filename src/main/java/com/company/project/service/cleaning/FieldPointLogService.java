package com.company.project.service.cleaning;

import com.company.project.domain.bo.RuntimeProcessingConfiguration;
import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.FieldFaultSignals;
import com.company.project.domain.bo.plc.FieldPointLog.*;
import com.company.project.domain.bo.plc.PlcPointEvidence.LogMode;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.dto.plc.PlcReadSnapshotDto.PointValue;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.service.CleaningStatisticsService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
public class FieldPointLogService implements com.company.project.domain.bo.plc.ArchiveSettlement {
    private volatile boolean lostArchiveEvidence;
    @Override public Stage archiveStage(){return Stage.FIELD_EVENTS;}
    @Override public boolean settledForArchive(){
        synchronized(this){
            synchronized(criticalReads){
                if(lostArchiveEvidence || !awaitingDisk.isEmpty() || !criticalReads.isEmpty()
                        || sources.values().stream().anyMatch(s->s.schedule.pending()))return false;
            }
        }
        return journal.settledForArchive();
    }
    private static final String WORKER = "field-point-log-writer";
    private static final Set<String> DISCRETE = Set.of("operationMode","systemState","automaticRunState","automaticCycleActive",
            "nextStartHour","nextStartMinute",
            "cycleCompleted","fault","faultCode","motorEnableFaultCode","motorRunningFaultCode","winchUp","winchDown",
            "settingsStartTimeRaw","settingsIntervalRaw","settingsSpeed","settingsTopDwellRaw",
            "emergencyWriteValue","emergency","systemUp","systemDown","cycleAbnormal","cycleAbnormalEnd",
            "winchFault","encoderFault","settingsUpperPositionRaw","settingsLowerPositionRaw");
    private final CleaningStatisticsService statistics;
    private final BackgroundWorkerRegistrar workers;
    private final FieldEventJournal journal;
    // 仅影响现场日志的普通测量快照和排程波动。参数回读、告警、实时发布和逐轮记录各走原通道。
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.plc-change-only:true}")
    boolean changeOnly = true;
    private static final String INPUT_WORKER = "field-point-critical-staging";
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(FieldPointLogService.class);
    private record PendingRead(PlcReadSnapshotDto batch, long missed) {}
    private final ArrayDeque<PendingRead> criticalReads=new ArrayDeque<>();
    private final Map<String,Long> missedReads=new HashMap<>();
    private final Deque<FieldPointLog> awaitingDisk=new ArrayDeque<>();
    private final Map<String,Source> sources = new LinkedHashMap<>();

    private record Epoch(String session,Long mappingVersion,Long policyVersion,boolean beforeDisconnect) {}
    private record Reading(PointObservation value,boolean valid) {}
    private static final class Source {
        final ScheduleLog schedule=new ScheduleLog();
        final Map<Epoch,Observation> epochs = new LinkedHashMap<>();
        long lastOffline = Long.MIN_VALUE;
        Instant lastOnline, disconnected;
        Instant lastScheduleBatch;
    }
    private static final class Observation {
        final Map<PlcReadGroup,GroupSnapshot> groups = new EnumMap<>(PlcReadGroup.class);
        final Map<String,PointObservation> changes = new HashMap<>();
        final Map<String,PointObservation> retained = new HashMap<>();
        final Map<PlcReadGroup,Instant> lastPeriodic = new EnumMap<>(PlcReadGroup.class);
        final Set<String> gaps = new HashSet<>();
        final Set<Long> seen = new LinkedHashSet<>();
    }

    FieldPointLogService(CleaningStatisticsService statistics,FieldEventJournal journal,
                         BackgroundWorkerRegistrar workers) {
        this.statistics=statistics; this.journal=journal; this.workers=workers;
    }

    @PostConstruct public void start() {
        if (!workers.registerDedicatedPeriodic(WORKER,this::writeCycle,Duration.ofSeconds(1)))
            throw new IllegalStateException("点位日志任务重复");
        if (!workers.registerDedicatedPeriodic(INPUT_WORKER,this::stageReads,Duration.ofMillis(100))) {
            workers.unregister(WORKER);
            throw new IllegalStateException("点位变化暂存任务重复");
        }
    }

    @PreDestroy public void stop() {
        workers.unregister(INPUT_WORKER);
        workers.unregister(WORKER);
        stageReads(512);
        synchronized (this) {
            sources.forEach((id,s)->s.schedule.reset(id,"正常停服",this::submit));
            flushPending();
        }
    }

    // 与控制回读和告警分发隔离。磁盘不可写时保留队首，达到上限后明确标记缺口。
    public void offerCritical(PlcReadSnapshotDto batch) {
        synchronized (criticalReads) {
            String source=batch.deviceId();
            if (criticalReads.size()>=512) {
                lostArchiveEvidence=true;
                long missed=missedReads.merge(source,1L,Long::sum);
                if (missed==1 || missed%1000==0)
                    log.error("PLC 行为日志暂存已满，来源 {}，序号 {}，连续缺口 {} 批",source,batch.sequence(),missed);
                return;
            }
            criticalReads.addLast(new PendingRead(batch,missedReads.getOrDefault(source,0L)));
            missedReads.remove(source);
        }
    }

    private void stageReads() { stageReads(128); }

    private synchronized void stageReads(int limit) {
        while (limit-->0) {
            PendingRead next;
            synchronized (criticalReads) { next=criticalReads.peekFirst(); }
            if (next==null) return;
            if (next.missed()>0) {
                var source=sources.get(next.batch().deviceId());
                if (source!=null) {
                    source.schedule.reset(next.batch().deviceId(),"日志缺批",this::submit);
                    source.epochs.values().forEach(e->e.gaps.addAll(e.changes.keySet()));
                }
                log.warn("PLC 行为日志恢复接收，来源 {}，缺口 {} 批",next.batch().deviceId(),next.missed());
            }
            observe(next.batch());
            synchronized (criticalReads) { criticalReads.removeFirst(); }
        }
    }

    private void flushPending() {
        while (!awaitingDisk.isEmpty()) {
            journal.enqueue(awaitingDisk.getFirst());
            awaitingDisk.removeFirst();
        }
    }

    private boolean submit(FieldPointLog entry) {
        awaitingDisk.addLast(entry);
        return true;
    }

    // 断开和恢复与点位变化共用持久文件队列。
    private void connection(PlcReadSnapshotDto batch,Instant previous,String state) {
        var a=batch.acquisition();
        var prior=previous==null ? Map.<String,PointObservation>of()
                : Map.of("通信",new PointObservation("上次观测",previous));
        submit(new FieldPointLog(batch.deviceId(),a.sessionId(),batch.sequence(),a.policyVersion(),
                batch.sampledAt(),"LINK",prior,Map.of("通信",new PointObservation(state,batch.sampledAt())),
                Map.of(),a.mappingVersion(),Set.of()));
    }

    public synchronized void observe(PlcReadSnapshotDto snapshot) {
        flushPending();
        // Stage all events for the batch before I/O. A retry must not lose a sibling event.
        collect(snapshot);
        flushPending();
    }

    private void collect(PlcReadSnapshotDto snapshot) {
        var acq=snapshot.acquisition();
        var config=statistics.runtimeConfiguration(snapshot.deviceId());
        var settings=config.get("fieldLog") instanceof Map<?,?> group ? group : Map.of();
        boolean enabled=RuntimeProcessingConfiguration.fieldLogEnabled(config,false);
        if (acq.sessionId()==null) {
            var removed=sources.remove(snapshot.deviceId());
            if (removed!=null) removed.schedule.reset(snapshot.deviceId(),"会话结束",this::submit);
            return;
        }
        if (!sources.containsKey(snapshot.deviceId()) && sources.size()>=64) {
            String id=sources.keySet().iterator().next();
            sources.remove(id).schedule.reset(id,"切换来源",this::submit);
        }
        var source=sources.computeIfAbsent(snapshot.deviceId(),key->new Source());
        boolean requestReadback=enabled && acq.requestId()!=null && acq.readGroups().contains(PlcReadGroup.RUN_PARAMETERS)
                && snapshot.points().stream().anyMatch(point->point.readGroup(acq.group())==PlcReadGroup.RUN_PARAMETERS
                        && logMode(point,PlcReadGroup.RUN_PARAMETERS)!=LogMode.NONE);
        if (!snapshot.online() && !requestReadback) {
            if (snapshot.sequence()>source.lastOffline) {
                if (source.disconnected==null && (source.lastOnline==null || !snapshot.sampledAt().isBefore(source.lastOnline))) {
                    source.schedule.reset(snapshot.deviceId(),"通信断开",this::submit);
                    if(enabled)connection(snapshot,source.lastOnline,"断开");
                    source.disconnected=snapshot.sampledAt();
                }
                source.lastOffline=snapshot.sequence();
                var previous=new LinkedHashMap<>(source.epochs);
                source.epochs.clear();
                previous.forEach((key,value)->{
                    if (!key.beforeDisconnect()) source.epochs.put(new Epoch(key.session(),key.mappingVersion(),key.policyVersion(),true),value);
                });
            }
            return;
        }
        if (snapshot.online() && (source.lastOnline==null || snapshot.sampledAt().isAfter(source.lastOnline))) {
            if (source.disconnected!=null && snapshot.sampledAt().isAfter(source.disconnected)) {
                if(enabled)connection(snapshot,source.lastOnline,"恢复");
                source.disconnected=null;
            }
            source.lastOnline=snapshot.sampledAt();
        }
        // 旧会话的证据可留存，之前已经确认断连的批次不能改变后续基准。
        var key=new Epoch(acq.sessionId(),acq.mappingVersion(),acq.policyVersion(),snapshot.sequence()<=source.lastOffline);
        if (!source.epochs.containsKey(key) && source.epochs.size()>=4)
            source.epochs.remove(source.epochs.keySet().iterator().next());
        var epoch=source.epochs.computeIfAbsent(key,ignored->new Observation());
        if (!epoch.seen.add(snapshot.sequence())) return;
        if (epoch.seen.size()>1024) epoch.seen.remove(epoch.seen.iterator().next());
        // The diagnostic query still builds a full snapshot. Change-only logging never needs cached measurement groups.
        var groups=changeOnly ? groupSnapshots(snapshot,(point,group)->
                alwaysLogChange(point)
                || enabled && (requestReadback && group==PlcReadGroup.RUN_PARAMETERS || logMode(point,group)==LogMode.CHANGE))
                : groupSnapshots(snapshot);
        if (!changeOnly) groups.forEach((group,value)->epoch.groups.merge(group,value,
                (previous,current)->current.sequence()>previous.sequence()?current:previous));
        long interval=settings.get("snapshotIntervalSeconds") instanceof Number value ? Math.max(1,value.longValue()) : 5;
        var priorState=epoch.groups.get(PlcReadGroup.RUN_STATE);
        boolean running=!changeOnly && ("1".equals(state(priorState,"systemState",snapshot.sampledAt()))
                || "1".equals(state(priorState,"automaticCycleActive",snapshot.sampledAt())));
        if (!running) {
            epoch.retained.clear();
            epoch.lastPeriodic.clear();
        }

        var before=new LinkedHashMap<String,PointObservation>();
        var after=new LinkedHashMap<String,PointObservation>();
        var kept=new HashMap<String,PointObservation>();
        var sampled=EnumSet.noneOf(PlcReadGroup.class);
        boolean changed=false;
        PointValue hour=null,minute=null;
        for (var point:snapshot.points()) {
            var group=point.readGroup(acq.group());
            if (!groups.containsKey(group)) continue;
            boolean required=alwaysLogChange(point);
            if(!enabled && !required)continue;
            var mode=required?LogMode.CHANGE:logMode(point,group);
            if (requestReadback && group==PlcReadGroup.RUN_PARAMETERS) {
                after.put(point.pointId(),reading(point,snapshot.sampledAt(),mode).value());
                if (mode==LogMode.CHANGE && point.valid() && point.rawValue()!=null) {
                    var current=after.get(point.pointId());
                    var previous=epoch.changes.get(point.pointId());
                    if (previous==null || current.observedAt().isAfter(previous.observedAt()))
                        epoch.changes.put(point.pointId(),current);
                }
                continue;
            }
            if (mode==LogMode.NONE || changeOnly && mode==LogMode.PERIODIC) continue;
            if (changeOnly && group==PlcReadGroup.RUN_STATE && mode==LogMode.CHANGE) {
                if ("nextStartHour".equals(point.field())) { hour=point; continue; }
                if ("nextStartMinute".equals(point.field())) { minute=point; continue; }
            }
            var reading=reading(point,snapshot.sampledAt(),mode);
            if (mode==LogMode.CHANGE) {
                if (!reading.valid()) {
                    epoch.gaps.add(point.pointId());
                    continue;
                }
                var previous=epoch.changes.get(point.pointId());
                if (previous!=null && !reading.value().observedAt().isAfter(previous.observedAt())) continue;
                boolean gap=epoch.gaps.remove(point.pointId()) || previous!=null
                        && Duration.between(previous.observedAt(),reading.value().observedAt()).compareTo(Duration.ofSeconds(10))>0;
                boolean same=previous!=null && previous.rawValue().equals(reading.value().rawValue());
                epoch.changes.put(point.pointId(),same ? reading.value().continuedFrom(previous,gap) : reading.value());
                if (!same) {
                    if (previous!=null && gap) previous=previous.continuedFrom(previous,true);
                    append(point.pointId(),previous,reading.value(),before,after);
                    changed=true;
                }
                continue;
            }
            var prior=epoch.retained.get(point.pointId());
            if (!reading.valid() || reading.value().value()==null) {
                if (prior==null || !reading.value().observedAt().isBefore(prior.observedAt()))
                    epoch.retained.remove(point.pointId());
                continue;
            }
            Instant last=epoch.lastPeriodic.get(group);
            if (!running || last!=null && snapshot.sampledAt().isBefore(last.plusSeconds(interval))
                    || prior!=null && !reading.value().observedAt().isAfter(prior.observedAt())) continue;
            boolean comparable=prior!=null && prior.value()!=null && Objects.equals(prior.unit(),reading.value().unit())
                    && "POINT_READ".equals(prior.timeBasis()) && "POINT_READ".equals(reading.value().timeBasis())
                    && !reading.value().observedAt().isAfter(prior.observedAt().plusSeconds(2*interval));
            append(point.pointId(),comparable?prior:null,reading.value(),before,after);
            kept.put(point.pointId(),reading.value());
            sampled.add(group);
        }
        var stateGroup=groups.get(PlcReadGroup.RUN_STATE);
        if (changeOnly && snapshot.online() && !key.beforeDisconnect() && source.disconnected==null
                && (source.lastScheduleBatch==null || !snapshot.sampledAt().isBefore(source.lastScheduleBatch))
                && acq.readGroups().contains(PlcReadGroup.RUN_STATE)) {
            source.lastScheduleBatch=snapshot.sampledAt();
            if (!enabled || stateGroup==null) source.schedule.reset(snapshot.deviceId(),"排程观测中断",this::submit);
            else {
                int size=after.size();
                source.schedule.observe(snapshot.deviceId(),stateGroup,pair(hour,minute,snapshot.sampledAt()),
                        state(stateGroup,"systemState",snapshot.sampledAt()),before,after,this::submit);
                changed |= after.size()>size;
            }
        }
        if (after.isEmpty()) return;
        var context=new EnumMap<PlcReadGroup,GroupSnapshot>(PlcReadGroup.class);
        if (changeOnly || !enabled) {
            groups.forEach((group,g)->{
                // Only keep same-batch driver context when one of the motor signals changes.
                boolean motor=g.points().stream().anyMatch(p->after.containsKey(p.pointId()) && FieldFaultSignals.motor(p.symbol()));
                boolean schedule=g.points().stream().anyMatch(p->after.containsKey(p.pointId()) && scheduleField(p));
                var points=g.points().stream().filter(p->after.containsKey(p.pointId())
                        || schedule && scheduleField(p)
                        || motor && FieldFaultSignals.motor(p.symbol())).toList();
                if (!points.isEmpty()) context.put(group,new GroupSnapshot(g.session(),g.sequence(),g.version(),g.observedAt(),
                        points,g.interpreted().stream().filter(p->after.containsKey(p.pointId())
                                || schedule && points.stream().anyMatch(raw->scheduleField(raw) && raw.pointId().equals(p.pointId()))).toList(),
                        g.mappingVersion(),g.batchObservedAt()));
            });
        } else {
            epoch.groups.forEach((group,value)->{
                if (!value.batchObservedAt().isAfter(snapshot.sampledAt())) context.put(group,value);
            });
            context.putAll(groups);
        }
        String kind=changed?"POINT_CHANGE":"POINT_SNAPSHOT";
        if (changeOnly && before.isEmpty()) kind=requestReadback?"PARAMETER_READBACK":"POINT_BASELINE";
        var entry=new FieldPointLog(snapshot.deviceId(),acq.sessionId(),snapshot.sequence(),acq.policyVersion(),
                snapshot.sampledAt(),kind,Map.copyOf(before),Map.copyOf(after),
                Map.copyOf(context),acq.mappingVersion(),acq.readGroups(),acq.requestId());
        if (submit(entry)) epoch.retained.putAll(kept);
        else kept.keySet().forEach(epoch.retained::remove);
        sampled.forEach(group->epoch.lastPeriodic.put(group,snapshot.sampledAt()));
    }

    private static boolean scheduleField(RawPoint p) {
        return "nextStartHour".equals(p.field()) || "nextStartMinute".equals(p.field());
    }

    private static ScheduleLog.Pair pair(PointValue h,PointValue m,Instant at) {
        if (h==null || m==null || Objects.equals(h.pointId(),m.pointId())) return null;
        var hour=reading(h,at,LogMode.CHANGE);
        var minute=reading(m,at,LogMode.CHANGE);
        return hour.valid() && minute.valid()?new ScheduleLog.Pair(h.pointId(),hour.value(),m.pointId(),minute.value()):null;
    }

    private static final java.util.regex.Pattern SITE_CHANGES=java.util.regex.Pattern.compile(
            "X(?:[0-7]|1[0-7])|D20[01]|D2[01]|M(?:2|10|20[1-4]|40[1-9]|412)");

    private static final Set<String> OUTPUT_CHANGES=Set.of("Y0","Y1","Y2","Y3","Y4");

    private static boolean alwaysLogChange(PointValue point) {
        var evidence=point.evidence();
        return evidence!=null && (FieldFaultSignals.monitored(evidence.symbol())
                || PlcReadSnapshotDto.fastInput(evidence.symbol())
                || evidence.symbol()!=null && OUTPUT_CHANGES.contains(evidence.symbol().strip().toUpperCase(Locale.ROOT)));
    }

    private static LogMode logMode(PointValue point,PlcReadGroup group) {
        if (point.evidence()!=null && point.evidence().symbol()!=null
                && SITE_CHANGES.matcher(point.evidence().symbol()).matches()) return LogMode.CHANGE;
        if (point.evidence()!=null && point.evidence().logMode()!=null) return point.evidence().logMode();
        if (group.category()!=com.company.project.domain.bo.plc.PlcAcquisition.Group.RUNTIME
                || point.field()!=null && DISCRETE.contains(point.field())) return LogMode.CHANGE;
        return group.measurement()?LogMode.PERIODIC:LogMode.NONE;
    }

    private static Reading reading(PointValue point,Instant batchAt,LogMode mode) {
        String raw=point.rawValue()==null?null:point.rawValue().stripTrailingZeros().toPlainString();
        boolean pointTime=point.observedAt()!=null;
        var height=point.evidence()==null?null:point.evidence().encoderHeightM();
        return new Reading(new PointObservation(raw,pointTime?point.observedAt():batchAt,
                height==null?point.value():height,height==null?point.unit():"m",pointTime?"POINT_READ":"BATCH_OBSERVED",mode),
                point.valid() && raw!=null);
    }

    private static void append(String key,PointObservation old,PointObservation next,Map<String,PointObservation> before,
                               Map<String,PointObservation> after) {
        if (old!=null) before.put(key,old);
        after.put(key,next);
    }

    public static Map<PlcReadGroup,GroupSnapshot> groupSnapshots(PlcReadSnapshotDto snapshot) {
        return groupSnapshots(snapshot,(point,group)->true);
    }

    private static Map<PlcReadGroup,GroupSnapshot> groupSnapshots(PlcReadSnapshotDto snapshot,
            java.util.function.BiPredicate<PointValue,PlcReadGroup> keep) {
        var acq=snapshot.acquisition();
        var points=new EnumMap<PlcReadGroup,List<PointValue>>(PlcReadGroup.class);
        for (var point:snapshot.points()) {
            var group=point.readGroup(acq.group());
            if (acq.readGroups().contains(group) && keep.test(point,group))
                points.computeIfAbsent(group,key->new ArrayList<>()).add(point);
        }
        var groups=new EnumMap<PlcReadGroup,GroupSnapshot>(PlcReadGroup.class);
        points.forEach((group,members)->groups.put(group,new GroupSnapshot(acq.sessionId(),snapshot.sequence(),
                acq.policyVersion(),members.stream().map(PointValue::observedAt).filter(Objects::nonNull)
                        .max(Comparator.naturalOrder()).orElse(null),
                members.stream().map(p->rawPoint(p,snapshot.sampledAt())).toList(),
                members.stream().map(p->new ConvertedPoint(p.pointId(),p.value(),p.unit(),
                        p.evidence()==null?null:p.evidence().encoderHeightM())).toList(),acq.mappingVersion(),snapshot.sampledAt())));
        return groups;
    }

    private static RawPoint rawPoint(PointValue point,Instant batchAt) {
        var proof=point.evidence();
        return new RawPoint(point.pointId(),point.field(),point.index(),point.winchId(),point.sensorId(),
                proof==null?null:proof.symbol(),proof==null?null:proof.address(),proof==null?null:proof.functionCode(),
                proof==null?null:proof.dataType(),point.rawValue(),proof==null && point.observedAt()==null?batchAt:point.observedAt(),
                point.valid()?"GOOD":point.rawValue()==null?"MISSING":"INVALID",proof==null?"UNKNOWN_MAPPING":"CAPTURED",
                point.observedAt()!=null?(point.rawValue()==null?"READ_ATTEMPT":"POINT_READ"):proof==null?"BATCH_OBSERVED":"NOT_READ",
                proof==null?null:proof.rawUnit(),proof==null?null:proof.encoding(),proof==null?null:proof.byteOrder(),
                proof==null?null:proof.scale(),proof==null?null:proof.offset());
    }

    private static String state(GroupSnapshot runState,String field,Instant at) {
        if (runState==null || runState.batchObservedAt().isAfter(at)) return null;
        return runState.points().stream().filter(point->field.equals(point.field()) && "GOOD".equals(point.quality())
                && point.rawValue()!=null).map(point->point.rawValue().stripTrailingZeros().toPlainString()).findFirst().orElse(null);
    }

    private void writeCycle() {
        // Continue draining already durable files even if the next file cannot be created.
        journal.drain();
        synchronized (this) {
            sources.forEach((id,s)->{ if (s.schedule.idle()) s.schedule.reset(id,"观测超时",this::submit); });
            flushPending();
        }
    }
}
