package com.company.project.repository.cleaning;

import com.company.project.domain.bo.DeviceRuntimeSummaryBo;
import com.company.project.domain.bo.plc.SystemWorkObservation;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.SystemWorkObservation.State;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 调用方在一个事务内持有系统累计行锁，序列化实时与历史的区间并集。 */
final class SystemWorkStore {
    private final SchemaJdbc db;
    private final SummaryDataStore summaries;

    SystemWorkStore(SchemaJdbc db) { this(db,new SummaryDataStore(db,new RunDataStore(db))); }
    SystemWorkStore(SchemaJdbc db,SummaryDataStore summaries) { this.db=db; this.summaries=summaries; }

    long cutover(long site) {
        return db.id("SELECT work_timing_cutover_ms FROM site_system WHERE id=:site",args("site",site));
    }

    void observe(SystemWorkObservation observation,boolean latchedLegacy) {
        long source = db.source(observation.source());
        long site = db.site(observation.source());
        if (!latchedLegacy && observation.timeMs()>=cutover(site)) return;
        db.lockSite(site);
        lock(site);
        var previous = db.jdbc.query("""
                SELECT session_key,last_sequence,observed_ms,work_state
                FROM system_work_cursor WHERE system_id=:site AND source_id=:source FOR UPDATE
                """,args("site",site,"source",source),(r,n) -> new SystemWorkObservation(observation.source(),r.getString(1),
                r.getLong(2),r.getLong(3),State.valueOf(r.getString(4)))).stream().findFirst().orElse(null);
        if (previous != null && !observation.follows(previous)) return;
        var changedDays=new LinkedHashSet<LocalDate>();
        long added = observation.workSince(previous).map(interval -> merge(site,interval,changedDays)).orElse(0L);
        if (observation.state() != State.UNKNOWN) {
            updateTotal(site,added,observation.timeMs(),observation.timeMs());
        }
        db.put("system_work_cursor",row("system_id",site,"source_id",source,"session_key",observation.session(),
                "last_sequence",observation.sequence(),"observed_ms",observation.timeMs(),"work_state",observation.state().name()),
                "system_id","source_id");
        if (!changedDays.isEmpty()) summaries.markWorkDays(site,changedDays);
    }

    void settleManual(WorkTiming.Manual segment) {
        if (segment.intervals().isEmpty()) return;
        long site=db.site(segment.source()),source=db.source(segment.source());
        db.lockSite(site);
        long start=segment.intervals().stream().mapToLong(Interval::startMs).min().orElseThrow();
        if (start<cutover(site)) return;
        recordSettlement(site,source,"MANUAL",segment.segmentKey(),null,null,segment.intervals());
    }

    void settleAutomatic(long site,long runId,Run run) {
        var timing=run.timing();
        if (timing==null || run.startedAt().toEpochMilli()<cutover(site)) return;
        long from=run.startedAt().toEpochMilli(),through=run.endedAt().toEpochMilli();
        if (timing.workIntervals().stream().anyMatch(interval->interval.startMs()<from || interval.endMs()>through))
            throw new IllegalStateException("自动轮工作证据超出本轮起止范围 "+run.recordCode());
        long motionMs=timing.motionMs();
        var p=args("site",site,"run",runId,"basis",WorkTiming.BASIS,"motion",motionMs);
        int stored=db.jdbc.update("""
                UPDATE run_record SET motion_ms=:motion,motion_timing_basis=:basis
                WHERE id=:run AND system_id=:site AND state='ENDED' AND deleted=0 AND voided_at IS NULL
                  AND runtime_pending_owner IS NULL AND COALESCE(operation_mode,1)=1 AND motion_timing_basis IS NULL
                """,p);
        if (stored>0) recordSettlement(site,db.source(run.deviceId()),"AUTOMATIC",run.recordCode(),runId,motionMs,timing.workIntervals());
    }

    private long recordSettlement(long site,long source,String type,String key,Long runId,Long motionMs,List<Interval> intervals) {
        var p=args("site",site,"source",source,"kind",type,"key",key);
        var previous=db.jdbc.queryForList("""
                SELECT interval_snapshot FROM system_work_settlement
                WHERE system_id=:site AND source_id=:source AND settlement_type=:kind AND segment_key=:key FOR UPDATE
                """,p,String.class);
        String snapshot=db.json(intervals);
        if (!previous.isEmpty()) {
            if (!db.read(previous.get(0),JsonNode.class).equals(db.read(snapshot,JsonNode.class)))
                throw new IllegalStateException("已有工作结算标识对应不同的证据区间");
            return 0;
        }
        db.jdbc.update("""
                INSERT INTO system_work_settlement(system_id,source_id,settlement_type,segment_key,run_id,motion_ms,interval_snapshot,settled_at)
                VALUES(:site,:source,:kind,:key,:run,:motion,:snapshot,UTC_TIMESTAMP(3))
                """,p.addValue("run",runId).addValue("motion",motionMs).addValue("snapshot",snapshot));
        return mergeConfirmed(site,intervals);
    }

    /** 历史命令已持有系统和该运行行锁，其提交同时核实单轮时长与整机区间。 */
    long settleHistoricalRun(long site, long source, long runId, String recordKey, long beforeMotion, WorkTiming.Automatic timing) {
        long motion = timing.motionMs();
        int stored = db.jdbc.update("""
                UPDATE run_record SET motion_ms=:motion,motion_timing_basis=:basis
                WHERE id=:run AND system_id=:site AND source_id=:source AND state='ENDED' AND deleted=0 AND voided_at IS NULL
                  AND runtime_pending_owner IS NULL AND COALESCE(operation_mode,1)=1 AND motion_timing_basis IS NULL
                  AND motion_ms=:before AND duration_ms>=:motion
                """,args("site",site,"source",source,"run",runId,"basis",WorkTiming.BASIS,"motion",motion,"before",beforeMotion));
        if (stored!=1) throw new IllegalStateException("历史运行计时前像已变化 " + runId);
        return recordSettlement(site,source,"AUTOMATIC",recordKey,runId,motion,timing.workIntervals());
    }

    boolean matchesHistoricalSettlement(long site, long source, long runId, long motion, WorkTiming.Automatic timing) {
        var previous=db.jdbc.queryForList("""
                SELECT interval_snapshot FROM system_work_settlement
                WHERE system_id=:site AND source_id=:source AND run_id=:run AND settlement_type='AUTOMATIC' AND motion_ms=:motion
                """,args("site",site,"source",source,"run",runId,"motion",motion),String.class);
        var expected=db.mapper.valueToTree(timing.workIntervals());
        return previous.size()==1 && db.read(previous.get(0),JsonNode.class).equals(expected);
    }

    long backfill(long site, List<Interval> intervals) {
        if (intervals.isEmpty()) return 0;
        db.lockSite(site);
        return mergeConfirmed(site,intervals);
    }

    private long mergeConfirmed(long site,List<Interval> intervals) {
        if (intervals.isEmpty()) return 0;
        lock(site);
        long added = 0, first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        var changedDays=new LinkedHashSet<LocalDate>();
        for (Interval interval : intervals) {
            added += merge(site,interval,changedDays);
            first = Math.min(first,interval.startMs());
            last = Math.max(last,interval.endMs());
        }
        updateTotal(site,added,first,last);
        if (!changedDays.isEmpty()) summaries.markWorkDays(site,changedDays);
        return added;
    }

    void recordEvidence(long site, long first, long last) {
        lock(site);
        updateTotal(site,0,first,last);
    }

    private void lock(long site) {
        var params = args("site",site);
        db.jdbc.update("INSERT INTO system_work_total(system_id) VALUES(:site) ON DUPLICATE KEY UPDATE system_id=system_id",params);
        db.id("SELECT system_id FROM system_work_total WHERE system_id=:site FOR UPDATE", params);
    }

    private void updateTotal(long site, long added, long first, long last) {
        db.jdbc.update("""
                UPDATE system_work_total SET work_ms=work_ms+:added,
                  first_evidence_ms=LEAST(COALESCE(first_evidence_ms,:first),:first),
                  last_evidence_ms=GREATEST(COALESCE(last_evidence_ms,:last),:last)
                WHERE system_id=:site
                """,args("site",site,"added",added,"first",first,"last",last));
    }

    private long merge(long site,Interval interval,Set<LocalDate> changedDays) {
        long from = interval.startMs(), added = 0;
        while (from < interval.endMs()) {
            LocalDate date = Instant.ofEpochMilli(from).atZone(BUSINESS_ZONE).toLocalDate();
            long midnight = date.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant().toEpochMilli();
            long end = Math.min(interval.endMs(),midnight);
            long addedToday=mergeDay(site,date,from,end);
            if (addedToday>0) changedDays.add(date);
            added+=addedToday;
            from = end;
        }
        return added;
    }

    private long mergeDay(long site, LocalDate day, long start, long end) {
        var params = args("site",site,"day",day,"start",start,"end",end);
        String overlapping = " WHERE system_id=:site AND business_date=:day AND start_ms<=:end AND end_ms>=:start";
        var neighbors = db.jdbc.query("SELECT start_ms,end_ms FROM system_work_interval" + overlapping + " FOR UPDATE",params,
                (r,n) -> new Interval(r.getLong(1),r.getLong(2)));
        long first = start, last = end, covered = 0;
        for (Interval interval : neighbors) {
            if (interval.startMs() <= start && interval.endMs() >= end) return 0;
            first = Math.min(first,interval.startMs());
            last = Math.max(last,interval.endMs());
            covered += interval.endMs() - interval.startMs();
        }
        params.addValue("first",first).addValue("last",last);
        if (neighbors.size() == 1 && neighbors.get(0).startMs() == first) {
            db.jdbc.update("""
                    UPDATE system_work_interval SET end_ms=:last
                    WHERE system_id=:site AND business_date=:day AND start_ms=:first
                    """,params);
        } else {
            if (!neighbors.isEmpty()) db.jdbc.update("DELETE FROM system_work_interval" + overlapping,params);
            db.jdbc.update("""
                    INSERT INTO system_work_interval(system_id,business_date,start_ms,end_ms) VALUES(:site,:day,:first,:last)
                    """,params);
        }
        long added = last - first - covered;
        db.jdbc.update("""
                INSERT INTO system_work_day(system_id,business_date,work_ms) VALUES(:site,:day,:added)
                ON DUPLICATE KEY UPDATE work_ms=work_ms+:added
                """,params.addValue("added",added));
        return added;
    }

    DeviceRuntimeSummaryBo summary(String source, Instant from, Instant to) {
        var boundary=db.statistics;
        // Lifetime hours use the union of measured intervals. The reporting boundary applies to run counts only.
        return db.jdbc.queryForObject("""
                SELECT COALESCE(w.work_ms,0),w.last_evidence_ms IS NOT NULL,
                  (SELECT COUNT(*) FROM run_record r WHERE r.system_id=d.system_id
                    AND r.started_at>=:from AND r.started_at<:to
                    AND (:site IS NULL OR d.system_id<>:site OR
                         (r.started_at>=:at AND (r.end_reason IS NULL OR r.end_reason<>'ASCENT_ARCHIVED')))
                    AND r.state='ENDED' AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED')
                    AND (r.operation_mode=1 OR r.operation_mode IS NULL)
                    AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL) completed
                FROM data_source d LEFT JOIN system_work_total w ON w.system_id=d.system_id
                WHERE d.source_code=:source AND d.deleted=0
                """,args("source",source,"from",time(from),"to",time(to),
                        "site",boundary==null?null:boundary.site(),"at",boundary==null?null:time(boundary.instant())),
                (r,n) -> new DeviceRuntimeSummaryBo(r.getLong(3),r.getLong(1),r.getBoolean(2)));
    }
}
