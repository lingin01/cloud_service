package com.company.project.repository.cleaning;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.SavedFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

final class RunCommitStore {
    private static final Logger log = LoggerFactory.getLogger(RunCommitStore.class);
    private final SchemaJdbc db;
    private final SummaryDataStore summaries;
    private final EventDataStore events;
    private final SystemWorkStore systemWork;
    private final Path directory;
    private final HashSet<String> reportedOwners = new HashSet<>();
    private String host;
    private String owner;
    private long scanAfter;

    RunCommitStore(SchemaJdbc db,SummaryDataStore summaries,EventDataStore events,SystemWorkStore systemWork,Path directory) {
        this.db=db; this.summaries=summaries; this.events=events; this.systemWork=systemWork; this.directory=directory;
    }

    boolean shouldStage(long site,Run incoming) {
        var rows=db.jdbc.query("""
                SELECT state,runtime_pending_owner,end_reason FROM run_record
                WHERE system_id=:site AND record_key=:key FOR UPDATE
                """,args("site",site,"key",incoming.recordCode()),(r,n)->new RunStage(r.getString(1),r.getString(2),r.getString(3)));
        if (rows.isEmpty()) return true;
        var existing=rows.get(0);
        if (existing.owner()==null) return !"ENDED".equals(existing.state()) && !RunHistoryBo.ASCENT_ARCHIVED.equals(existing.reason())
                || RunHistoryBo.ASCENT_ARCHIVED.equals(existing.reason())
                && "ENDED".equals(incoming.state())
                && !RunHistoryBo.ASCENT_ARCHIVED.equals(incoming.endReason());
        if (!owner().equals(existing.owner())) throw new IllegalStateException("自动轮仍由其他运行实例待确认 "+incoming.recordCode());
        return true;
    }

    void stage(long id,long site) {
        db.jdbc.update("""
                UPDATE run_record SET runtime_pending_owner=:owner,
                  run_evidence=JSON_SET(COALESCE(run_evidence,JSON_OBJECT()),'$.pendingRuntimeOwner',:owner)
                WHERE id=:id AND (runtime_pending_owner IS NULL OR runtime_pending_owner=:owner)
                """,args("owner",owner(),"id",id));
        db.changes.afterCommit(HistoryChanges.Task.CLEANUP);
        new ForceCollectionDayStore(db).runChanged(site,id);
    }

    void confirm(Run run) {
        String instance=owner();
        long site=db.site(run.deviceId());
        db.lockSite(site);
        var key=args("owner",instance,"site",site,"key",run.recordCode());
        var pending=db.jdbc.query("""
                SELECT id,runtime_pending_owner,runtime_snapshot FROM run_record
                WHERE system_id=:site AND record_key=:key AND (state='ENDED' OR end_reason='ASCENT_ARCHIVED') FOR UPDATE
                """,key,(r,n)->new Confirmation(r.getLong(1),r.getString(2),r.getString(3))).stream().findFirst()
                .orElseThrow(()->new IllegalStateException("无法确认当前实例的自动轮 "+run.recordCode()));
        if (pending.owner()!=null) {
            if (!instance.equals(pending.owner())) throw new IllegalStateException("自动轮仍由其他运行实例待确认 "+run.recordCode());
            db.jdbc.update("""
                    UPDATE run_record SET runtime_pending_owner=NULL,
                      run_evidence=JSON_REMOVE(run_evidence,'$.pendingRuntimeOwner')
                    WHERE id=:id AND runtime_pending_owner=:owner
                    """,key.addValue("id",pending.id()));
            var saved=db.read(pending.snapshot(),Run.class);
            settleSavedRun(site,pending.id(),saved);
        }
        events.linkConfirmedRun(site,run.recordCode());
        new ForceCollectionDayStore(db).runChanged(site,pending.id());
    }

    void settleSavedRun(long site,long runId,Run run) {
        if (!RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())) systemWork.settleAutomatic(site,runId,run);
        summaries.markDays(site,run.startedAt(),run.observedThrough());
        // 独立明细直接提交和旧队列二次确认都经过这里。仅在事务成功后写一次。
        String number=run.runNo()!=null ? run.runNo() : db.jdbc.queryForObject(
                "SELECT run_code FROM run_record WHERE id=:id",args("id",runId),String.class);
        String state=RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())?"RUNNING":run.state();
        SchemaJdbc.afterSuccessfulCommit(()->{
            MaintenanceLog.completed(run);
            String stage=RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())?"上行已归档，本轮仍在运行":
                    "ENDED".equals(state)?"整轮已归档，结果 "+run.result():"运行记录已更新";
            String message=run.deviceId()+" 第"+java.util.Objects.toString(number,"未编号")+"轮 "+stage+
                    "，观测至 "+MaintenanceLog.time(run.observedThrough())+
                    (run.configuration().get("sharedHeightPoints") instanceof List<?> points?"，同批高度 "+points.size()+" 档":"")+MaintenanceLog.reference(run.recordCode());
            var committed=java.time.Instant.now();
            var evidence=run.roundEvidence();
            if (evidence==null && run.configuration().get(RunHistoryBo.ROUND_EVIDENCE_KEY) instanceof java.util.Map<?,?> saved) {
                try { evidence=db.mapper.convertValue(saved,com.company.project.domain.bo.telemetry.RoundEvidence.class); }
                catch (IllegalArgumentException ex) { log.warn("无法读取已归档轮次的完成反馈，轮次键={}",run.recordCode(),ex); }
            }
            var completion=evidence==null?null:evidence.completion();
            MaintenanceLog.BUSINESS.info("{}，完成反馈 {}，事务确认 {}，末帧至确认 {}，{}",
                    message,MaintenanceLog.time(completion==null?null:completion.observedAt()),MaintenanceLog.time(committed),
                    run.observedThrough()==null || committed.isBefore(run.observedThrough())?"待核":
                            MaintenanceLog.seconds(java.time.Duration.between(run.observedThrough(),committed).toMillis()),
                    run.configuration().getOrDefault("endpointSummary","沿用原定点规则"));
            log.info("运行记录已提交 来源={} 轮号={} 轮次键={} 阶段={} 状态={} 最近序号={} 观测至={} 同批高度档数={}",
                run.deviceId(),number,run.recordCode(),run.endReason(),state,run.lastSequence(),run.observedThrough(),
                run.configuration().get("sharedHeightPoints") instanceof List<?> points?points.size():0);
        });
    }

    /** 仅由已审核离线计划在持有系统锁的短事务中调用。 */
    long recoverConfirmedRun(long site,RunDataStore runs,Run run,List<SavedFrame> frames) {
        if (!"ENDED".equals(run.state()) || !"NORMAL_COMPLETED".equals(run.result()) || run.timing()==null
                || run.endedAt()==null || frames.isEmpty() || frames.stream().anyMatch(frame ->
                !run.recordCode().equals(frame.recordCode()) || !RunDataStore.isIndependentDetail(frame)))
            throw new IllegalArgumentException("补轮缺少完整结轮或已入库的独立明细证据");
        long id=runs.save(run);
        var linker=runs.linker(run.deviceId(),id);
        for (var frame:frames) linker.link(frame);
        runs.saveRepresentatives(run);
        runs.finishRepresentativeTotals(run);
        if (run.startedAt().toEpochMilli()<systemWork.cutover(site))
            systemWork.settleHistoricalRun(site,db.source(run.deviceId()),id,run.recordCode(),0,run.timing());
        settleSavedRun(site,id,run);
        events.linkConfirmedRun(site,run.recordCode());
        new ForceCollectionDayStore(db).runChanged(site,id);
        return id;
    }

    private record RunStage(String state,String owner,String reason) {}
    private record Confirmation(long id,String owner,String snapshot) {}

    private synchronized Candidate nextCandidate() {
        var candidates=db.jdbc.query("""
                SELECT id,system_id,runtime_pending_owner FROM run_record
                WHERE runtime_pending_owner IS NOT NULL AND id>:after ORDER BY id LIMIT 1
                """,args("after",scanAfter),(r,i)->new Candidate(r.getLong(1),r.getLong(2),r.getString(3)));
        if (candidates.isEmpty()) {
            scanAfter=0;
            return null;
        }
        var candidate=candidates.get(0);
        // 每次只处理一个候选。直到查完才进入低频巡检，避免重启后每条都等待数分钟。
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { advanceCleanup(candidate.id()); }
                    });
        } else advanceCleanup(candidate.id());
        return candidate;
    }

    private synchronized void advanceCleanup(long id) {
        scanAfter=id;
        db.changes.request(HistoryChanges.Task.CLEANUP);
    }

    void cleanupNext() {
        var candidate=nextCandidate();
        if (candidate==null || candidate.owner().equals(owner()) || !previousProcessExited(candidate.owner())) return;
        db.lockSite(candidate.site());
        var match=args("id",candidate.id(),"site",candidate.site(),"owner",candidate.owner());
        var rows=db.jdbc.query("""
                SELECT record_key,started_at,observed_through FROM run_record
                WHERE id=:id AND system_id=:site AND runtime_pending_owner=:owner FOR UPDATE
                """,match,(r,i)->new Pending(r.getString(1),utc(r.getObject(2,LocalDateTime.class)),
                utc(r.getObject(3,LocalDateTime.class))));
        if (rows.isEmpty()) return;
        var run=rows.get(0);
        var collectionDays=new ForceCollectionDayStore(db).runDays(candidate.site(),candidate.id());
        match.addValue("key",run.key());
        db.jdbc.update("""
                UPDATE alarm_event e JOIN run_record r ON r.id=:id AND r.system_id=:site
                  SET e.run_id_at_trigger=CASE WHEN e.run_id_at_trigger=r.id THEN NULL ELSE e.run_id_at_trigger END,
                      e.run_code=CASE WHEN e.run_code=r.run_code THEN NULL ELSE e.run_code END
                WHERE e.system_id=:site AND (e.run_id_at_trigger=r.id OR e.run_code=r.run_code)
                """,match);
        db.jdbc.update("""
                UPDATE alarm_event
                SET linked_run_keys=CASE WHEN JSON_SEARCH(linked_run_keys,'one',:key) IS NULL THEN linked_run_keys
                  ELSE JSON_REMOVE(linked_run_keys,JSON_UNQUOTE(JSON_SEARCH(linked_run_keys,'one',:key))) END,
                  event_snapshot=CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(event_snapshot,'$.recordCode'))=:key
                  THEN JSON_REMOVE(event_snapshot,'$.recordCode') ELSE event_snapshot END
                WHERE system_id=:site AND (JSON_CONTAINS(linked_run_keys,JSON_QUOTE(:key))
                  OR JSON_UNQUOTE(JSON_EXTRACT(event_snapshot,'$.recordCode'))=:key)
                """,match);
        db.jdbc.update("DELETE FROM device_force_total WHERE run_id=:id AND system_id=:site",match);
        db.jdbc.update("DELETE FROM component_sample WHERE run_id=:id AND system_id=:site",match);
        db.jdbc.update("DELETE FROM run_metric_summary WHERE run_id=:id",match);
        db.jdbc.update("DELETE FROM run_height_summary WHERE run_id=:id AND system_id=:site",match);
        db.jdbc.update("DELETE FROM run_record WHERE id=:id AND runtime_pending_owner=:owner",match);
        new ForceCollectionDayStore(db).changed(candidate.site(),collectionDays);
        summaries.markDays(candidate.site(),run.start(),run.through());
    }

    private record Candidate(long id,long site,String owner) {}
    private record Pending(String key,Instant start,Instant through) {}
    private static Instant utc(LocalDateTime value) { return value.toInstant(ZoneOffset.UTC); }

    private synchronized String owner() {
        if (owner!=null) return owner;
        try {
            Files.createDirectories(directory);
            Path identity=directory.resolve("host-id");
            try (var channel=FileChannel.open(directory.resolve("host-id.lock"),CREATE,WRITE);
                 var lock=channel.lock()) {
                if (Files.notExists(identity)) Files.writeString(identity,UUID.randomUUID().toString());
                host=UUID.fromString(Files.readString(identity).trim())+"@"+InetAddress.getLocalHost().getHostName();
            }
            var process=ProcessHandle.current();
            owner=host+"/"+process.pid()+"/"+process.info().startInstant().orElseThrow().toEpochMilli()+"/"+UUID.randomUUID();
            return owner;
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取自动轮恢复身份目录",failure);
        }
    }

    private synchronized boolean previousProcessExited(String tag) {
        String[] parts=tag.split("/",-1);
        if (parts.length==4 && host.equals(parts[0])) {
            try {
                var process=ProcessHandle.of(Long.parseLong(parts[1]));
                long start=Long.parseLong(parts[2]);
                if (process.isEmpty() || !process.get().isAlive()) return true;
                var sameStart=process.get().info().startInstant();
                if (sameStart.isPresent()) return sameStart.get().toEpochMilli()!=start;
            } catch (IllegalArgumentException | SecurityException uncertain) {
                // 保留无法核实的轮次。
            }
        }
        if (reportedOwners.size()<100 && reportedOwners.add(tag))
            log.warn("无法核实旧进程已退出，保留待确认轮次，实例 {}",tag);
        return false;
    }
}
