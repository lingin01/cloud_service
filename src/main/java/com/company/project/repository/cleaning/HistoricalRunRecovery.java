package com.company.project.repository.cleaning;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcEngineering;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import com.company.project.repository.cleaning.HistoricalHeightBackfill.Scope;
import com.company.project.repository.cleaning.HistoricalHeightStore.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 先回放原轨迹并固化已核准明细，再交正常结轮事务精确认领。 */
final class HistoricalRunRecovery {
    private static final String AUDIT = "HISTORICAL_RUN_RECOVERY";
    private static final String RULE = "CONFIRMED_V3_ROUND_V1";
    private static final Set<String> SAMPLE_LINK_FIELDS = Set.of("run_id","selected_height_m","selection_reason","force_no",
            "batch_anchor","batch_snapshot","selection_mask");
    private static final Set<String> TOTAL_LINK_FIELDS = Set.of("run_id","segment_id","height_m","speed_mpm","display_kg",
            "quality","direction","total_source","read_group_key","config_version_id","mapping_version");
    private final SchemaJdbc db;
    private final HistoricalHeightStore heights;
    private final TransactionTemplate transactions;

    record Request(Scope scope,List<List<PlcDeviceSnapshotBo>> observations) {}
    record Batch(Key key,State before,SavedFrame frame) {}
    record Unit(Run run,String session,List<Batch> batches,String reason,Instant firstObservedAt,
                List<PlcDeviceSnapshotBo> observations) {}
    record Report(String format,Database database,Scope scope,String calibrationDigest,Instant generatedAt,List<Unit> units) {}
    record WorkTotal(long milliseconds,Long first,Long last) {}
    record WorkDay(LocalDate day,long milliseconds) {}
    record WorkInterval(LocalDate day,long from,long to) {}
    record WorkImage(WorkTotal total,List<WorkDay> days,List<WorkInterval> intervals) {}
    record Receipt(long runId,String beforeHash,String afterHash,WorkImage beforeWork,boolean rollback) {}

    HistoricalRunRecovery(SchemaJdbc db,HistoricalHeightStore heights,TransactionTemplate transactions) {
        this.db=db;
        this.heights=heights;
        this.transactions=transactions;
    }

    Report plan(Request request) {
        var scope=request.scope();
        var target=heights.target(scope,true);
        if (scope.rule()!=HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100 || request.observations()==null)
            throw new IllegalArgumentException("补轮需要四台最低位规则及同源完整观测");
        var units=new ArrayList<Unit>();
        var ready=new HashSet<String>();
        for (var raw:request.observations()) {
            var first=raw.isEmpty()?null:raw.get(0).sampledAt();
            var session=raw.isEmpty()?null:raw.get(0).acquisition().sessionId();
            Run run=null;
            try {
                if (raw.stream().anyMatch(sample->sample.sampledAt()==null || sample.sampledAt().isBefore(scope.from())
                        || !sample.sampledAt().isBefore(scope.to())))
                    throw new IllegalArgumentException("OBSERVATION_OUTSIDE_SCOPE");
                run=heights.rules.confirmation().confirm(scope.systemId(),scope.sourceId(),target.sourceCode(),
                        scope.oldMappingVersion(),target.corrected().device(),raw);
                if (!scope.includeProtectedDates() && days(run).stream().anyMatch(HistoricalHeightStore::protectedDate))
                    throw new IllegalArgumentException("PROTECTED_DATE_REVIEW_REQUIRED");
                checkOverlap(scope,run);
                var batches=planBatches(scope,target,session,run,raw);
                if (!ready.add(run.recordCode())) throw new IllegalArgumentException("REPEATED_RUN_IN_PLAN");
                units.add(new Unit(run,session,batches,"READY",first,List.copyOf(raw)));
            } catch (IllegalArgumentException rejected) {
                units.add(new Unit(run,session,List.of(),rejected.getMessage(),first,List.of()));
            }
        }
        var included=units.stream().filter(u->"READY".equals(u.reason())).sorted(Comparator.comparing(u->u.run().startedAt())).toList();
        for (int i=1;i<included.size();i++) if (!included.get(i).run().startedAt().isAfter(included.get(i-1).run().endedAt()))
            throw new IllegalArgumentException("试算结果存在重叠轮次，须重新划定逐轮观测区间");
        return new Report(RULE,target.database(),scope,heights.digest(target),Instant.now(),List.copyOf(units));
    }

    private List<Batch> planBatches(Scope scope,Target target,String session,Run run,List<PlcDeviceSnapshotBo> raw) {
        var verified=new HashMap<Long,PlcDeviceSnapshotBo>();
        raw.forEach(sample->verified.put(sample.sequence(),sample));
        var originals=new ArrayList<Batch>();
        for (Key key : keys(scope,session,run)) {
            var before=heights.read(scope,key,false);
            var anchor=before.samples().stream().filter(row->row.is("batch_anchor","1")).toList();
            if (anchor.size()!=1 || anchor.get(0).get("batch_snapshot")==null
                    || before.samples().stream().anyMatch(row->!row.is("detail_rule_version",RunHistoryBo.INDEPENDENT_DETAIL_RULE)
                    || !row.is("operation_mode","1") || !row.is("sample_origin","MEASURED")))
                throw new IllegalArgumentException("SAMPLE_IDENTITY_OR_OWNERSHIP_CONFLICT");
            var frame=db.read(anchor.get(0).get("batch_snapshot"),SavedFrame.class);
            var captured=verified.get(frame.sequence());
            if (frame.recordCode()!=null || frame.raw()==null || captured==null || !captured.equals(frame.raw())
                    || !RunDataStore.isIndependentDetail(frame))
                throw new IllegalArgumentException("SAVED_SAMPLE_NOT_IN_CONFIRMED_TRAJECTORY");
            for (var entry:frame.detailPoints().entrySet()) {
                int slot=entry.getKey();
                var reading=frame.sample().winches().get(slot-1);
                var encoder=captured.points().stream().filter(p->p.index()==slot && "encoderCount".equals(p.field())
                        && reading.winchId().equals(p.winchId())).findFirst().orElseThrow();
                var corrected=PlcEngineering.height(target.corrected().device(),slot,encoder.rawValue());
                if (corrected==null || !reading.heightValid() || !sameHeight(reading.heightMeters(),corrected)
                        || !sameHeight(entry.getValue().height(),corrected))
                    throw new IllegalArgumentException("INDEPENDENT_DETAILS_REQUIRE_REVIEWED_HEIGHT_CORRECTION");
            }
            originals.add(new Batch(key,before,frame));
        }
        if (originals.isEmpty()) throw new IllegalArgumentException("NO_VERIFIED_INDEPENDENT_FORCE_DETAILS");
        var rebuilt=HistoricalHeightFrames.selectRecovered(heights.rules.compression(),run,originals.stream().map(Batch::frame).toList());
        var selected=new ArrayList<Batch>();
        for (int i=0;i<originals.size();i++)
            selected.add(new Batch(originals.get(i).key(),originals.get(i).before(),rebuilt.get(i)));
        return List.copyOf(selected);
    }

    private static boolean sameHeight(BigDecimal actual,BigDecimal expected) {
        return actual!=null && actual.setScale(6,RoundingMode.HALF_UP).compareTo(expected.setScale(6,RoundingMode.HALF_UP))==0;
    }

    private List<Key> keys(Scope scope,String session,Run run) {
        return db.jdbc.query("""
                SELECT DISTINCT sample_seq FROM component_sample
                WHERE system_id=:site AND source_id=:source AND source_session=:session AND run_id IS NULL
                  AND detail_rule_version='METER_FORCE_V3' AND sampled_at>=:from AND sampled_at<=:to ORDER BY sample_seq
                """,args("site",scope.systemId(),"source",scope.sourceId(),"session",session,
                "from",time(run.startedAt()),"to",time(run.endedAt())),(r,n)->new Key(null,session,r.getLong(1)));
    }

    private void checkOverlap(Scope scope,Run run) {
        if (db.id("""
                SELECT COUNT(*) FROM run_record
                WHERE system_id=:site AND source_id=:source AND voided_at IS NULL
                  AND (record_key=:record OR started_at<=:end AND COALESCE(ended_at,observed_through)>=:start)
                """,args("site",scope.systemId(),"source",scope.sourceId(),"record",run.recordCode(),
                "end",time(run.endedAt()),"start",time(run.startedAt())))>0)
            throw new IllegalArgumentException("RUN_ALREADY_EXISTS_OR_OVERLAPS");
    }

    void execute(Report report,String sha,boolean rollback,Path identityDirectory) {
        if (!RULE.equals(report.format()) || !report.database().equals(heights.database()))
            throw new IllegalArgumentException("补轮清单或数据库实例不匹配");
        var ordered=report.units().stream().filter(u->"READY".equals(u.reason()))
                .sorted(Comparator.comparing(u->u.run().startedAt())).toList();
        var units=rollback?new ArrayList<>(ordered):ordered;
        if (rollback) Collections.reverse(units);
        for (var unit:units) {
            String result=transactions.execute(status->{
                var scope=report.scope();
                db.lockSite(scope.systemId());
                var target=heights.target(scope,true);
                if (!report.calibrationDigest().equals(heights.digest(target)))
                    throw new IllegalStateException("标定或设备绑定已变化");
                String applyCode=operation(sha,unit,false);
                String rollbackCode=operation(sha,unit,true);
                var prior=receipt(applyCode);
                var rolledBack=receipt(rollbackCode);
                if (rolledBack!=null) {
                    if (rollback) return "已回退";
                    throw new IllegalStateException("该轮已经回退，请重做试算");
                }
                if (prior!=null) {
                    if (!rollback) return "已补轮";
                    rollback(scope,unit,prior,sha,rollbackCode);
                    return "已回退";
                }
                if (rollback) return "未应用";
                var verified=heights.rules.confirmation().confirm(scope.systemId(),scope.sourceId(),target.sourceCode(),
                        scope.oldMappingVersion(),target.corrected().device(),unit.observations());
                if (!digest(verified).equals(digest(unit.run())))
                    throw new IllegalStateException("审核清单的补轮结论与原轨迹不一致");
                checkOverlap(scope,unit.run());
                if (!keys(scope,unit.session(),unit.run()).equals(unit.batches().stream().map(Batch::key).toList())
                        || unit.batches().stream().anyMatch(batch->!batch.before().equals(heights.read(scope,batch.key(),true))))
                    throw new IllegalStateException("独立明细前像已变化");
                var beforeWork=work(scope,unit.run());
                var store=new RunCommitStore(db,new SummaryDataStore(db,heights.runs()),new EventDataStore(db),
                        new SystemWorkStore(db),identityDirectory);
                long runId=store.recoverConfirmedRun(scope.systemId(),heights.runs(),unit.run(),unit.batches().stream().map(Batch::frame).toList());
                var value=new Receipt(runId,digest(unit.batches()),afterHash(scope,unit,runId),beforeWork,false);
                HistoricalHeightStore.insertRepairAudit(db,scope,applyCode,AUDIT,sha,false,runId,value);
                return "已补轮";
            });
            System.out.println(result+" "+unit.run().recordCode());
        }
    }

    private void rollback(Scope scope,Unit unit,Receipt receipt,String sha,String code) {
        long id=receipt.runId();
        if (!receipt.beforeHash().equals(digest(unit.batches())) || !receipt.afterHash().equals(afterHash(scope,unit,id)))
            throw new IllegalStateException("补轮后像已变化，须重新对账");
        var p=args("id",id,"site",scope.systemId(),"source",scope.sourceId(),"record",unit.run().recordCode());
        if (db.id("""
                SELECT (SELECT COUNT(*) FROM alarm_event WHERE system_id=:site
                    AND (run_id_at_trigger=:id OR JSON_CONTAINS(linked_run_keys,JSON_QUOTE(:record))))
                """,p)>0) throw new IllegalStateException("其他业务记录已引用该轮");
        var beforeSamples=unit.batches().stream().flatMap(b->b.before().samples().stream()).toList();
        var beforeTotals=unit.batches().stream().flatMap(b->b.before().totals().stream()).toList();
        var current=heights.read(scope,new Key(id,null,null),true);
        heights.restoreRows("component_sample",beforeSamples,current.samples(),SAMPLE_LINK_FIELDS);
        var originalTotals=beforeTotals.stream().map(Row::id).collect(java.util.stream.Collectors.toSet());
        for (var total:current.totals()) if (!originalTotals.contains(total.id()))
            db.jdbc.update("DELETE FROM device_force_total WHERE id=:total AND run_id=:id",p.addValue("total",total.id()));
        heights.restoreRows("device_force_total",beforeTotals,current.totals().stream()
                .filter(t->originalTotals.contains(t.id())).toList(),TOTAL_LINK_FIELDS);
        db.jdbc.update("DELETE FROM system_work_settlement WHERE system_id=:site AND source_id=:source AND run_id=:id AND segment_key=:record",p);
        restoreWork(scope,unit.run(),receipt.beforeWork());
        db.jdbc.update("DELETE FROM run_height_summary WHERE run_id=:id AND system_id=:site",p);
        db.jdbc.update("DELETE FROM run_metric_summary WHERE run_id=:id",p);
        if (db.jdbc.update("DELETE FROM run_record WHERE id=:id AND system_id=:site AND source_id=:source AND record_key=:record",p)!=1)
            throw new IllegalStateException("补轮记录已变化");
        new SummaryDataStore(db,heights.runs()).markHistoricalHeightDays(scope.systemId(),days(unit.run()));
        new SummaryDataStore(db,heights.runs()).markWorkDays(scope.systemId(),days(unit.run()));
        new ForceCollectionDayStore(db).changed(scope.systemId(),days(unit.run()));
        HistoricalHeightStore.insertRepairAudit(db,scope,code,AUDIT,sha,true,id,
                new Receipt(id,receipt.beforeHash(),null,receipt.beforeWork(),true));
    }

    private WorkImage work(Scope scope,Run run) {
        var p=args("site",scope.systemId(),"days",days(run));
        var total=db.jdbc.query("SELECT work_ms,first_evidence_ms,last_evidence_ms FROM system_work_total WHERE system_id=:site",
                p,(r,n)->new WorkTotal(r.getLong(1),r.getObject(2,Long.class),r.getObject(3,Long.class))).stream().findFirst().orElse(null);
        var days=db.jdbc.query("SELECT business_date,work_ms FROM system_work_day WHERE system_id=:site AND business_date IN (:days) ORDER BY business_date",
                p,(r,n)->new WorkDay(r.getObject(1,LocalDate.class),r.getLong(2)));
        var intervals=db.jdbc.query("""
                SELECT business_date,start_ms,end_ms FROM system_work_interval
                WHERE system_id=:site AND business_date IN (:days) ORDER BY business_date,start_ms
                """,p,(r,n)->new WorkInterval(r.getObject(1,LocalDate.class),r.getLong(2),r.getLong(3)));
        return new WorkImage(total,days,intervals);
    }

    private void restoreWork(Scope scope,Run run,WorkImage before) {
        var p=args("site",scope.systemId(),"days",days(run));
        db.jdbc.update("DELETE FROM system_work_interval WHERE system_id=:site AND business_date IN (:days)",p);
        db.jdbc.update("DELETE FROM system_work_day WHERE system_id=:site AND business_date IN (:days)",p);
        for (var day:before.days()) db.jdbc.update("INSERT INTO system_work_day(system_id,business_date,work_ms) VALUES(:site,:day,:value)",
                p.addValue("day",day.day()).addValue("value",day.milliseconds()));
        for (var interval:before.intervals()) db.jdbc.update("""
                INSERT INTO system_work_interval(system_id,business_date,start_ms,end_ms) VALUES(:site,:day,:from,:to)
                """,p.addValue("day",interval.day()).addValue("from",interval.from()).addValue("to",interval.to()));
        if (before.total()==null) db.jdbc.update("DELETE FROM system_work_total WHERE system_id=:site",p);
        else db.jdbc.update("""
                UPDATE system_work_total SET work_ms=:value,first_evidence_ms=:first,last_evidence_ms=:last WHERE system_id=:site
                """,p.addValue("value",before.total().milliseconds()).addValue("first",before.total().first()).addValue("last",before.total().last()));
    }

    private String afterHash(Scope scope,Unit unit,long id) {
        var remaining=unit.batches().stream().map(b->heights.read(scope,b.key(),true)).toList();
        var settled=db.jdbc.queryForList("SELECT interval_snapshot FROM system_work_settlement WHERE system_id=:site AND run_id=:id",
                args("site",scope.systemId(),"id",id),String.class);
        return digest(List.of(heights.read(scope,new Key(id,null,null),true),remaining,work(scope,unit.run()),settled));
    }

    private Receipt receipt(String code) {
        return db.one("SELECT after_value FROM operation_record WHERE operation_code=:code AND operation_type=:type",
                args("code",code,"type",AUDIT),Receipt.class).orElse(null);
    }

    private String digest(Object value) { return HistoricalHeightFiles.digest(db.mapper,value); }
    private static String operation(String sha,Unit unit,boolean rollback) {
        return "HHR-"+UUID.nameUUIDFromBytes((sha+"/"+unit.run().recordCode()+"/"+rollback).getBytes(StandardCharsets.UTF_8));
    }
    private static Set<LocalDate> days(Run run) {
        var first=run.startedAt().atZone(BUSINESS_ZONE).toLocalDate();
        var last=run.endedAt().atZone(BUSINESS_ZONE).toLocalDate();
        return new LinkedHashSet<>(first.datesUntil(last.plusDays(1)).toList());
    }
}
