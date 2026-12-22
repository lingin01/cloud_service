package com.company.project.repository.cleaning;
import com.company.project.infrastructure.logging.DetailProgress;

import com.company.project.config.PageAccessProperties;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.SystemWorkObservation;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Period;
import com.company.project.domain.exception.StartupCheckException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 唯一正式持久化实现：只读写新版表，不双写、不回退查询旧表。 */
@Repository
@Transactional
@ConditionalOnProperty(prefix="cleaning.history",name="runtime-enabled",havingValue="true")
public class JdbcRuntimeHistoryDao implements RuntimeHistoryDao, com.company.project.domain.bo.plc.ArchiveSettlement {
    // One observed write per source. Validate against committed rows outside the writer transaction,
    // both when certifying a pack and just before expiry (including after a database restore).
    private final java.util.Map<String,Commit> archiveWrites=new java.util.concurrent.ConcurrentHashMap<>();
    @Override public java.util.List<Commit> checkpoints(){return java.util.List.copyOf(archiveWrites.values());}
    @Override @Transactional(readOnly=true)
    public boolean stillCommitted(Commit c){
        if(c.sequence()<=0 || c.source()==null || c.processor()==null || c.session()==null)return false;
        return db.id("""
                SELECT COUNT(*) FROM ingestion_checkpoint
                WHERE processor_key=:processor AND source_id=:source AND source_session=:session
                  AND last_committed_sequence>=:sequence
                """,args("processor",c.processor(),"source",db.source(c.source()),
                         "session",c.session(),"sequence",c.sequence()))==1;
    }
    @Override public Stage archiveStage(){return Stage.DATABASE;}
    @Override @Transactional(readOnly=true)
    public boolean settledForArchive(){
        return Boolean.TRUE.equals(db.jdbc.getJdbcTemplate().queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ingestion_checkpoint WHERE last_committed_sequence>0)
                  AND
                """ + EvidenceCommitCheck.IDLE_CONDITION, Boolean.class));
    }

    private final SchemaJdbc db;
    private final RunDataStore runs;
    private final EventDataStore events;
    private final SummaryDataStore summaries;
    private final CommandDataStore commands;
    private final ExportDataStore exports;
    private final RunCommitStore commits;
    private final SystemWorkStore systemWork;
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.independent-auto-detail-enabled:true}")
    private boolean independentAutoDetail;
    public JdbcRuntimeHistoryDao(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper,PageAccessProperties mappings){this(jdbc,mapper,mappings,"UTC");}
    public JdbcRuntimeHistoryDao(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper,PageAccessProperties mappings,String zone) {
        this(jdbc,mapper,mappings,zone,"var/runtime-instance");
    }
    @org.springframework.beans.factory.annotation.Autowired
    public JdbcRuntimeHistoryDao(NamedParameterJdbcTemplate jdbc,ObjectMapper mapper,PageAccessProperties mappings,
            @org.springframework.beans.factory.annotation.Value("${cleaning.history.database-time-zone:UTC}") String ignoredLegacyZone,
            @org.springframework.beans.factory.annotation.Value("${cleaning.history.runtime-identity-directory:var/runtime-instance}") String identityDirectory){
        db=new SchemaJdbc(jdbc,mapper);runs=new RunDataStore(db);events=new EventDataStore(db);
        summaries=new SummaryDataStore(db,runs);commands=new CommandDataStore(db);exports=new ExportDataStore(db,commands);
        systemWork=new SystemWorkStore(db,summaries);
        commits=new RunCommitStore(db,summaries,events,systemWork,java.nio.file.Path.of(identityDirectory));
    }
    @Override @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public HistoryChanges historyChanges() { return db.changes; }

    @org.springframework.beans.factory.annotation.Value("${cleaning.history.statistics-system:}")
    private String statisticsSystem="";
    @org.springframework.beans.factory.annotation.Value("${cleaning.history.statistics-from:}")
    private String statisticsFrom="";

    /** Same entry point for startup and an explicit, transactional rebuild. No acquisition settings change. */
    public void configureStatistics(String system,Instant from,boolean rebuild){
        bindStatistics(system,from);
        if(db.statistics!=null)summaries.scheduleBoundary(db.statistics.site(),from,rebuild);
    }
    public void bindStatistics(String system,Instant from){
        var sites=db.jdbc.queryForList("SELECT id FROM site_system WHERE runtime_key=:key AND deleted=0",
                args("key",system),Long.class);
        if(sites.isEmpty()){db.statistics=null;return;}
        long site=sites.get(0);
        db.statistics=new StatisticsStart(site,from);
    }
    @Override public void prepare(){
        if (db.id("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='device_force_total' AND column_name='actual_kg'",args())!=1)
            throw new StartupCheckException("缺少同批实测总力字段，请应用 V20261129__device_force_total_actual_kg.sql。");
        if (db.id("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='force_collection_day'",args())!=1)
            throw new StartupCheckException("历史库缺少采集日期登记表，请应用 V20261125__force_collection_days.sql 并完成日期回填核对。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND table_name='component_sample' AND column_name IN ('detail_rule_version','detail_height_m','motion_event','speed_basis')
                """,args())!=4)
            throw new StartupCheckException("逐米留样缺少表结构，请先应用 V20261123_02__meter_force_detail.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND table_name='run_force_representative' AND column_name IN (
                    'run_id','device_id','component_id','representative_height_m','source_sample_id',
                    'actual_height_m','display_kg','speed_mpm','sampled_at')
                """,args())!=9 || db.id("""
                SELECT COUNT(*) FROM information_schema.table_constraints tc
                JOIN information_schema.check_constraints cc ON cc.constraint_schema=tc.constraint_schema
                  AND cc.constraint_name=tc.constraint_name
                WHERE tc.table_schema=DATABASE() AND tc.table_name='component_sample'
                  AND tc.constraint_name='ck_meter_force_detail' AND tc.enforced='YES'
                  AND cc.check_clause LIKE '%METER_FORCE_V2%' AND cc.check_clause LIKE '%APPLIED_SETTING%'
                """,args())!=1 || db.id("""
                SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE()
                  AND table_name='run_force_representative' AND non_unique=0
                  AND index_name IN ('PRIMARY','uk_force_representative_sample')
                """,args())!=5)
            throw new StartupCheckException("逐米留样缺少 V2 速度约束、半米代表子表或唯一索引，请应用 V20261124__force_detail_v2_and_representatives.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.check_constraints
                WHERE constraint_schema=DATABASE() AND constraint_name='ck_meter_force_detail'
                  AND check_clause LIKE '%MOTION_STOP%'
                """,args())!=1)
            throw new StartupCheckException("拉力明细缺少确认停稳约束，请应用 V20261128__confirmed_motion_stop.sql。");
        if (independentAutoDetail && db.id("""
                SELECT COUNT(*) FROM information_schema.table_constraints tc JOIN information_schema.check_constraints cc
                  ON cc.constraint_schema=tc.constraint_schema AND cc.constraint_name=tc.constraint_name
                WHERE tc.table_schema=DATABASE() AND tc.table_name='component_sample'
                  AND tc.constraint_name='ck_meter_force_detail' AND tc.enforced='YES'
                  AND cc.check_clause LIKE '%METER_FORCE_V3%' AND cc.check_clause LIKE '%UNAVAILABLE%'
                """,args())!=1)
            throw new StartupCheckException("自动上行独立留样缺少 V3 速度约束，请应用 V20261127_02__independent_force_detail.sql。");
        if (db.id("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='run_record' AND column_name='deleted'",args()) != 1)
            throw new StartupCheckException("历史库缺少运行记录隐藏字段，请先执行 V20261214__run_visibility.sql。");
        long ready=db.id("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='run_record' AND column_name='record_key'",args());
        if (ready != 1) throw new StartupCheckException("历史库缺少新版 run_record.record_key，请先核对并完成 11 月 16 日新版库迁移。");
        long forceModeColumns = db.id("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND (
                    (table_name='component_sample' AND column_name IN ('operation_mode','force_rule_version'))
                    OR (table_name='run_record' AND column_name='operation_mode')
                )
                """, args());
        long forceMetricIndex = db.id("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='run_metric_summary' AND index_name='uk_run_metric'
                    AND non_unique=0 AND seq_in_index=6 AND column_name='aggregation_key'
                """, args());
        if (forceModeColumns != 3 || forceMetricIndex != 1) {
            throw new StartupCheckException("历史库的 11 月 17 日拉力迁移未完成。请核对并补齐 V20261117__force_modes_and_saved_points.sql 中缺失的变更。");
        }
        if (db.id("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='run_record' AND column_name='runtime_pending_owner'",args()) != 1
                || db.id("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='run_number_reservation'",args()) != 1)
            throw new StartupCheckException("历史库缺少运行确认标记或编号上界，请应用 V20261118_02__run_commit_recovery.sql。");
        if (db.id("SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='component_sample' AND index_name='ix_component_period_range' AND seq_in_index=1",args())!=1)
            throw new StartupCheckException("历史库尚未登记已有自动轮的统计日期，请应用 V20261118_03__daily_trend_rollup.sql。");
        long trendColumns=db.id("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='site_system'
                  AND column_name IN ('trend_backfill_verified_at','trend_history_revision','trend_history_importing')
                """,args());
        if (trendColumns!=3)
            throw new StartupCheckException("历史库缺少周期回补核对结构，请应用 V20261118_04__trend_backfill_and_basis.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='device_force_total'
                """,args()) != 1)
            throw new StartupCheckException("历史库缺少设备批次总力表，请应用 V20261120__device_force_totals.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_name IN ('system_work_total','system_work_cursor','system_work_day','system_work_interval')
                """,args()) != 4)
            throw new StartupCheckException("历史库缺少整机工作时长表，请应用 V20261120_02__system_work_time.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND (
                  (table_name='site_system' AND column_name='alarm_change_sequence') OR
                  (table_name='alarm_event' AND column_name IN ('run_code','opened_change_sequence','ended_change_sequence'))
                )
                """,args())!=4)
            throw new StartupCheckException("历史库缺少告警增量和运行关联字段，请应用 V20261122__alarm_event_feed_and_run_code.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND (
                  (table_name='site_system' AND column_name IN ('work_timing_cutover_ms','legacy_work_baseline_ms')) OR
                  (table_name='run_record' AND column_name='motion_timing_basis')
                )
                """,args())!=3
                || db.id("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='system_work_settlement'",args())!=1)
            throw new StartupCheckException("历史库缺少运行计时结算结构，请应用 V20261122_03__work_timing_settlement.sql。");
        if (db.id("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='system_work_period'",args())!=1)
            throw new StartupCheckException("历史库缺少整机工作周期结构，请应用 V20261122_04__system_work_periods.sql。");
        if (db.id("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND table_name='period_run_summary' AND column_name='actual_height_rebuild_pending'
                """,args())!=1)
            throw new StartupCheckException("历史库缺少历史高度周期回算标记，请应用 V20261123__historical_height_period_work.sql。");
        if (deviceIds().isEmpty()) throw new StartupCheckException("历史库缺少启用的数据来源档案，请完成数据迁移或发布档案。");
        if(!statisticsSystem.isBlank() && !statisticsFrom.isBlank())
            configureStatistics(statisticsSystem,OffsetDateTime.parse(statisticsFrom).toInstant(),false);
    }
    public void registerConfiguredTopology(){prepare();}
    @Override public List<PageSystemBo> readConfiguredTopology(){return db.topology();}
    @Override public String systemId(String source){return db.systemKey(source);}
    @Override public List<String> deviceIds(){return db.jdbc.queryForList("SELECT source_code FROM data_source WHERE deleted=0 AND enabled=1 ORDER BY id",Map.of(),String.class);}
    @Override public Map<String,Integer> winches(String system){return db.winches(system);}
    @Override public Map<String,Object> configuration(String source){return db.configuration(source);}
    @Override public void saveConfiguration(String source,Map<String,Object> value){db.configuration(source,value);}
    @Override public void save(Write write){ save(write,"RUNTIME",false); }
    @Override public void saveIndependentMeasurement(Write write){ save(write,"INDEPENDENT_FORCE",false); }
    @Override public void stageFinishedRun(Write write){ save(write,"RUNTIME",true); }
    @Override public void commitDetailWrite(Write write) {
        boolean legacy=write.run()!=null && !independentConclusion(write);
        save(write,"FORCE_DETAIL_V1",legacy);
        if (legacy) commits.confirm(write.run());
    }

    private static boolean independentConclusion(Write write) {
        return write.run()!=null && com.company.project.domain.bo.telemetry.RunHistoryBo.INDEPENDENT_DETAIL_RULE
                .equals(write.run().configuration().get("detailRuleVersion"));
    }
    @Override public void confirmFinishedRun(Write write){ commits.confirm(write.run()); }
    @Override public void cleanupUnconfirmedRuns(){ commits.cleanupNext(); }

    private void save(Write write,String processor,boolean pendingConfirmation){
        if(write.command()!=null){commands.saveOperation(write.command(),write.commandStatus());return;}
        if (write.roundEvidence() != null) {
            db.lockSite(db.site(write.deviceId()));
            runs.saveRoundEvidence(write.deviceId(),write.roundEvidence());
            return;
        }
        long source=db.source(write.deviceId()),site=db.site(write.deviceId());
        boolean detail=write.detailWork();
        String task=detail?java.util.UUID.nameUUIDFromBytes((write.captureId()+":"+write.sequence())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString():write.captureId();
        var p=args("processor",detail?"FORCE_DETAIL_V1":processor,"s",source,"session",task,
                "seq",detail?1:write.sequence(),"at",time(write.observedAt()));
        if (detail || write.latest()!=null || write.run()!=null || write.frame()!=null || !write.additionalFrames().isEmpty()
                || write.events().stream().anyMatch(Event::alarm)) db.lockSite(site);
        db.jdbc.update("INSERT INTO ingestion_checkpoint(processor_key,source_id,source_session,last_committed_sequence,updated_at) VALUES(:processor,:s,:session,0,:at) ON DUPLICATE KEY UPDATE processor_key=processor_key",p);
        long last=db.id("SELECT last_committed_sequence FROM ingestion_checkpoint WHERE processor_key=:processor AND source_id=:s AND source_session=:session FOR UPDATE",p);
        boolean replay=last>=(detail?1:write.sequence());
        var points=detail?DetailProgress.observe(write.deviceId(),task,write.sequence(),
                write.additionalFrames().size()+(write.frame()==null?0:1),replay):null;
        if(replay)return;
        if (write.run()!=null && !("ENDED".equals(write.run().state()) && write.run().endedAt()!=null
                && write.run().result()!=null || "INTERRUPTED".equals(write.run().state()) && independentConclusion(write)
                && write.run().startedAt()!=null && write.run().endedAt()==null && write.run().result()==null))
            throw new IllegalArgumentException("自动历史需要已结束或具有明确起点的中断记录");
        boolean closingIndependent=independentConclusion(write);
        boolean saveRun=write.run()!=null && (!pendingConfirmation && !closingIndependent || commits.shouldStage(site,write.run()));
        Long runId=null;
        if (saveRun) {
            runId=runs.save(write.run());
            if (pendingConfirmation) commits.stage(runId,site);
        }
        RunDataStore.FrameLinker linker=null;
        for (var frame:write.additionalFrames()) {
            if (closingIndependent && RunDataStore.isIndependentDetail(frame)) {
                if (!write.run().recordCode().equals(frame.recordCode())) throw new IllegalArgumentException("明细与结轮身份不符");
                if (runId!=null) {
                    if (linker==null) linker=runs.linker(write.deviceId(),runId);
                    linker.link(frame);
                }
            } else runs.frame(write.deviceId(),write.captureId(),frame,points);
        }
        if(write.frame()!=null)runs.frame(write.deviceId(),write.captureId(),write.frame(),points);
        // 非告警的技术明细和阅读副本只在事务成功后生成，同批次先记异常再记小结。
        var readingEvents=write.events().stream().filter(e->!e.alarm()).toList();
        if(!readingEvents.isEmpty())afterSuccessfulCommit(()->
                com.company.project.infrastructure.logging.MaintenanceLog.fieldEvents(readingEvents));
        if (saveRun) {
            if ("ENDED".equals(write.run().state()) && write.run().endedAt()!=null
                    && !com.company.project.domain.bo.telemetry.RunHistoryBo.ASCENT_ARCHIVED.equals(write.run().endReason()))
                RunForceGaps.fill(db,runId,write.run().recordCode());
            runs.saveRepresentatives(write.run());
            runs.finishRepresentativeTotals(write.run());
            if (!pendingConfirmation) commits.settleSavedRun(site,runId,write.run());
            new ForceCollectionDayStore(db).runChanged(site,runId);
        }
        for(var e:write.events())if(e.alarm())events.save(e);
        if (write.run()!=null && !pendingConfirmation) events.linkConfirmedRun(site,write.run().recordCode());
        if (write.latest()!=null) saveLastState(site,source,write);
        db.jdbc.update("UPDATE ingestion_checkpoint SET last_committed_sequence=:seq,updated_at=:at WHERE processor_key=:processor AND source_id=:s AND source_session=:session",p);
        if(write.deviceId()!=null)archiveWrites.put(write.deviceId(),
                new Commit(write.deviceId(),detail?"FORCE_DETAIL_V1":processor,task,detail?1:write.sequence()));
    }
    private void saveLastState(long site,long source,Write write) {
        var sample=write.latest();
        if (!write.deviceId().equals(sample.deviceId())) throw new IllegalArgumentException("实时快照与来源不一致");
        var at=time(write.observedAt());
        var keys=args("site",site,"at",at,"device",write.deviceId(),
                "bucket","$.lastMeasuredHeights.\""+source+"\"");
        // save() 已锁定 site_system，本次读取及后续合并在同一事务中。
        var prior=db.jdbc.query("""
                SELECT last_received_at,config_version_id,last_valid_at,
                       JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.deviceId')), JSON_EXTRACT(state_json,:bucket),
                       IF(JSON_CONTAINS_PATH(state_json,'one','$.lastMeasuredHeights'),NULL,state_json)
                FROM system_last_state WHERE system_id=:site FOR UPDATE
                """,keys,(r,n)->new HeightCheckpoint.Previous(instant(r.getObject(1)),r.getLong(2),instant(r.getObject(3)),
                        r.getString(4),r.getString(5),r.getString(6))).stream().findFirst().orElse(null);
        var measured=HeightCheckpoint.measurements(sample,write.measuredHeights());
        var patch=HeightCheckpoint.changes(db,site,source,write.deviceId(),prior,measured);
        HeightCheckpoint.addDisplay(patch,source,prior,LastMeasuredHeight.forDisplay(sample,measured),db);
        keys.addValue("heights",db.json(patch));
        if (prior!=null && prior.receivedAt().isAfter(write.observedAt())) {
            // 迟到的 B 可能有 B 自己的新高度，A 更新的整机状态与收件时刻必须保持原值。
            if (!patch.isEmpty()) db.jdbc.update("""
                    UPDATE system_last_state SET state_json=JSON_SET(state_json,'$.lastMeasuredHeights',
                      JSON_MERGE_PATCH(COALESCE(JSON_EXTRACT(state_json,'$.lastMeasuredHeights'),JSON_OBJECT()),CAST(:heights AS JSON)))
                    WHERE system_id=:site
                    """,keys);
            return;
        }
        var version=db.version(site);
        keys.addValue("version",version);
        if (prior!=null && prior.configVersion()==version && prior.validAt()!=null && write.deviceId().equals(prior.source())
                && !sample.hasCompleteDisplayReadings() && sample.status()!=null) {
            // 最新通信状态与最后有效读数分别保留。采样时间继续指向真实读数。
            keys.addValue("status",db.json(sample.status()));
            db.jdbc.update("""
                    UPDATE system_last_state SET state_json=JSON_SET(state_json,'$.status',CAST(:status AS JSON),
                        '$.lastMeasuredHeights', JSON_MERGE_PATCH(COALESCE(JSON_EXTRACT(state_json,'$.lastMeasuredHeights'),JSON_OBJECT()), CAST(:heights AS JSON))),
                        last_received_at=:at,updated_at=:at
                    WHERE system_id=:site AND config_version_id=:version AND last_valid_at IS NOT NULL
                      AND JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.deviceId'))=:device
                    """,keys);
            return;
        }
        keys.addValue("sample",db.json(sample)).addValue("good",sample.hasCompleteDisplayReadings()?time(sample.sampledAt()):null);
        db.jdbc.update("""
                INSERT INTO system_last_state(system_id,config_version_id,state_json,last_received_at,last_valid_at,updated_at)
                VALUES (:site,:version,JSON_SET(CAST(:sample AS JSON),'$.lastMeasuredHeights',CAST(:heights AS JSON)),:at,:good,:at)
                ON DUPLICATE KEY UPDATE config_version_id=:version,
                  state_json=JSON_SET(CAST(:sample AS JSON),'$.lastMeasuredHeights',
                    JSON_MERGE_PATCH(COALESCE(JSON_EXTRACT(state_json,'$.lastMeasuredHeights'),JSON_OBJECT()),CAST(:heights AS JSON))),
                  last_received_at=:at,last_valid_at=:good,updated_at=:at
                """,keys);
    }

    @Override public Optional<TelemetrySample> lastState(String source){return db.one("""
            SELECT JSON_REMOVE(state_json,'$.lastMeasuredHeights') FROM system_last_state WHERE system_id=:s
              AND JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.deviceId'))=:source
            """,args("s",db.site(source),"source",source),TelemetrySample.class);}
    // 归档可能跨许多页。逐次只读查询，不在全年扫描期间持有一个长事务。
    @Override @Transactional(readOnly=true,propagation=Propagation.NOT_SUPPORTED)
    public Map<String,LastMeasuredHeight> lastMeasuredHeights(String source) {
        return new LastMeasuredHeightStore(db).read(source);
    }
    @Override public void recoverInterruptedRuns(Instant at){
        for(String source:deviceIds())for(Run r:runs.query("AND d.source_code=:d AND r.state IN ('RUNNING','PAUSED')",args("d",source),"")){
            var interrupted=new Run(r.recordCode(),r.deviceId(),r.startedAt(),null,r.observedThrough(),"INTERRUPTED",null,"BACKEND_RESTART",r.hadAbnormal(),false,r.lastSequence(),r.measures(),r.motionMillis(),r.eventCodes(),r.configuration(),r.extrema(),r.pendingHeightFrames(),r.runNo(),r.startPoints());runs.save(interrupted);summaries.markDays(db.site(source),r.startedAt(),r.observedThrough());
        }
    }
    @Override public Page<Run> runs(String d,Instant f,Instant t,String result,int o,int l){return runs.runs(d,f,t,result,o,l,false,null);}
    @Override public Page<Run> endedRuns(String d,Instant f,Instant t,String result,int o,int l){return runs.runs(d,f,t,result,o,l,true,null);}
    @Override public Page<Run> historyRuns(String d,Instant f,Instant t,String result,String stateRange,boolean observed,int o,int l) {
        return runs.historyRuns(d,f,t,result,stateRange,observed,o,l);
    }
    @Override public List<LocalDate> historyDates(String d,String stateRange,String result,boolean observed,int o,int l) {
        return runs.historyDates(d,stateRange,result,observed,o,l);
    }
    @Override public Page<Run> runHeaders(String d,Instant f,Instant t,String code,int o,int l){return runs.runs(d,f,t,null,o,l,false,code);}
    @Override public Optional<Run> run(String d,String code){return runs.run(d,code);}
    @Override public Optional<Run> comparisonRun(String d,String code){return runs.comparisonRun(d,code);}
    @Override public List<ComparisonPoint> comparisonPoints(String d,String code,int mask){return runs.comparisonPoints(d,code,mask);}
    @Override public List<ComparisonPoint> comparisonPoints(String d,String code,int winchMask,int sourceMask){
        return runs.comparisonPoints(d,code,winchMask,sourceMask);
    }
    @Override public List<SavedFrame> frames(String d,String code,int o,int l){return runs.frames(d,code,o,l,0,false,true);}
    @Override public List<SavedFrame> chartFrames(String d,String code,int o,int l){return runs.frames(d,code,o,l,0,false,false);}
    @Override public List<SavedFrame> selectedFrames(String d,String code,int o,int l){return selectedFrames(d,code,o,l,Integer.MAX_VALUE);}
    @Override public List<SavedFrame> selectedFrames(String d,String code,int o,int l,int mask){return runs.representativeFrames(d,code,o,l,mask,false);}
    @Override public Map<String,List<SavedFrame>> overviewFrames(String d,List<String> keys,int mask,boolean displayOnly) {
        return runs.overviewFrames(d,keys,mask,displayOnly);
    }
    @Override public List<SavedFrame> storedForceFrames(String d,String code,int o,int l,int mask,boolean upward){
        return runs.storedForceFrames(d,code,o,l,mask,upward);
    }
    @Override public List<SavedFrame> upwardChartFrames(String d,String code,int o,int l,int mask){return runs.frames(d,code,o,l,mask,true,false);}
    @Override public Optional<SavedFrame> frame(String d,String code,String key){return runs.frame(d,code,key,false);}
    @Override public Optional<SavedFrame> upwardFrame(String d,String code,String key){return runs.frame(d,code,key,true);}
    @Override public List<SavedFrame> framesByTime(String d,Instant f,Instant t,String r,int o,int l){return runs.framesByTime(d,f,t,r,o,l);}
    @Override public List<LocalDate> dates(String d,int o,int l){return runs.dates(d,o,l);}
    @Override public List<Event> activeEvents(String d){return events.active(d).stream().map(Event::forLifecycle).toList();}
    @Override public List<Event> visibleActiveEvents(String d){return events.systemActiveAlarms(d);}
    @Override
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public AlarmSnapshot alarmSnapshot(String d){return events.snapshot(d);}
    @Override
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public AlarmChanges alarmChanges(String d,long after,Long upperBound,int limit){return events.changes(d,after,upperBound,limit);}
    @Override public Optional<Event> event(String d,String code){return events.event(d,code);}
    @Override public Page<Event> events(String d,Instant f,Instant t,Boolean a,Integer w,String r,int o,int l){return events(d,f,t,a,w,r,null,null,o,l);}
    @Override public Page<Event> events(String d,Instant f,Instant t,Boolean a,Integer w,String r,String direction,int o,int l){return events(d,f,t,a,w,r,direction,null,o,l);}
    @Override public Page<Event> events(String d,Instant f,Instant t,Boolean a,Integer w,String r,String direction,Set<String> levels,int o,int l){return events.page(d,f,t,a,w,r,direction,levels,o,l,false);}
    @Override public Page<Event> alarmHistory(String d,Instant f,Instant t,Integer w,Set<String> levels,int o,int l){return events.page(d,f,t,true,w,null,null,levels,o,l,false);}
    @Override public Page<Event> alarmHistoryBefore(String d,Instant f,Instant t,Integer w,Set<String> levels,String before,int limit) {
        return events.page(d,f,t,true,w,null,null,levels,0,limit,false,before);
    }
    @Override public Page<Event> recentEndedAlarms(String d,Instant f,Instant t,Integer w,int limit){return events.page(d,f,t,true,w,null,null,null,0,limit,true);}
    @Override public void repairDisplayPeriods(){summaries.repairDisplayPeriods();}
    @Override public List<PeriodWork> pendingPeriods(int l){return summaries.pending(l,null,false);}
    @Override public List<PeriodWork> pendingPeriods(int l,Instant cutoff){return summaries.pending(l,cutoff,false);}
    @Override public List<PeriodWork> pendingDays(int l,Instant cutoff){return summaries.pending(l,cutoff,true);}
    @Override public void reopenClosedDays(Instant cutoff){summaries.reopenClosedDays(cutoff);}
    @Override
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public PeriodTrend periodTrend(String source,String type,Instant start,String winch) {
        return summaries.trend(db.site(source),db.systemKey(source),type,start,winch);
    }
    @Override
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Map<AverageWindow,SavedAverage> displayAverages(String source, String winch, List<AverageWindow> windows,
                                                         Set<String> sources) {
        return summaries.displayAverages(source,winch,windows,sources);
    }
    @Override public List<Run> periodRuns(String s,Instant f,Instant t){return runs.periodRuns(s,f,t,false);}
    @Override public List<Run> measuredRuns(String s,Instant f,Instant t){return runs.periodRuns(s,f,t,true);}
    @Override public java.util.stream.Stream<SavedFrame> periodFrames(String s,Instant f,Instant t){return runs.periodFrames(s,f,t);}
    @Override
    @org.springframework.transaction.annotation.Transactional(readOnly=true)
    public <T> T readPeriodFrames(String system,Instant from,Instant to,
                                  java.util.function.Function<java.util.stream.Stream<SavedFrame>,T> consumer) {
        try (var frames=runs.periodFrames(system,from,to)) {
            return consumer.apply(frames);
        }
    }
    @Override public boolean completeDailyBasis(String system){return db.statistics!=null && db.statistics.site()==db.siteByKey(system);}
    @Override public List<Period> dailyPeriods(String s,Instant f,Instant t){return summaries.periods(db.siteByKey(s),"DAY",f,t,null,true);}
    @Override public List<Period> monthlyPeriods(String s,Instant f,Instant t){return summaries.periods(db.siteByKey(s),"MONTH",f,t,null,true);}
    @Override public List<Height> monthlyHeights(String s,Instant f,Instant t,boolean actual){
        return summaries.heights(db.siteByKey(s),"MONTH",f,t,null,true,actual?SummaryDataStore.ACTUAL:SummaryDataStore.DISPLAY,SummaryDataStore.RUN_PARTICIPANTS);
    }
    @Override public List<Height> dailyHeights(String s,Instant f,Instant t){return summaries.heights(db.siteByKey(s),"DAY",f,t,null,true,SummaryDataStore.DISPLAY,SummaryDataStore.RUN_PARTICIPANTS);}
    @Override public List<Height> dailyActualHeights(String s,Instant f,Instant t){
        return summaries.heights(db.siteByKey(s),"DAY",f,t,null,true,SummaryDataStore.ACTUAL,SummaryDataStore.RUN_PARTICIPANTS);
    }
    @Override public void storePeriod(PeriodWork w,List<Period> p,List<Height> h){summaries.save(w,p,h);}
    @Override public void storePeriod(PeriodWork w,List<Period> p,List<Height> h,List<Height> a){summaries.save(w,p,h,a);}
    @Override public void storeMonth(PeriodWork w,List<Period> p,List<Height> display,List<Height> actual,List<Height> dayMeans){
        summaries.save(w,p,display,actual,dayMeans);
    }
    @Override public List<Period> periods(String d,String type,Instant f,Instant t,String scope){return summaries.periods(db.site(d),type,f,t,scope==null?systemId(d):scope,false);}
    @Override public List<Height> heights(String d,String type,Instant start,String scope){return summaries.heights(db.site(d),type,start,start.plus(Duration.ofDays(1)),scope==null?systemId(d):scope,false,SummaryDataStore.DISPLAY,SummaryDataStore.RUN_PARTICIPANTS);}
    @Override public Optional<List<Height>> runHeightCache(String d,String code){return runs.heights(d,code);}
    @Override public List<Height> savedRepresentativeTotals(String d, String code) {
        return db.list("""
                SELECT h.height_snapshot FROM run_height_summary h JOIN run_record r ON r.id=h.run_id
                JOIN data_source d ON d.id=r.source_id
                WHERE d.source_code=:source AND (r.record_key=:code OR r.run_code=:code) AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND h.scope='SYSTEM' AND h.metric_code='ROPE_TOTAL' AND h.value_basis='DISPLAY'
                  AND h.aggregation_key=IF(JSON_UNQUOTE(JSON_EXTRACT(r.participant_snapshot,'$.sharedHeightRule'))='COMMON_UP_V1','COMMON_UP_V1',:basis) AND h.height_snapshot IS NOT NULL ORDER BY h.height_m,h.id
                """, args("source",d,"code",code,"basis",RunDataStore.SAVED_05M), Height.class);
    }
    @Override public void cacheRunHeights(String d,String code,long version,List<Height> values){summaries.runHeights(d,code,version,values);}
    @Override public boolean statisticsReady(String d,String type,Instant f,Instant t){return summaries.ready(d,type,f,t);}
    @Override public Optional<Instant> lastMaintenanceAt(String d,String winch){return db.jdbc.query("SELECT last_maintenance_at FROM power_device WHERE system_id=:s AND runtime_key=:w AND last_maintenance_at IS NOT NULL",args("s",db.site(d),"w",winch),(r,n)->r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC)).stream().findFirst();}
    @Override public void saveSystemWork(SystemWorkObservation observation) { systemWork.observe(observation,false); }
    @Override public void saveSystemWork(SystemWorkObservation observation,boolean latchedLegacy) { systemWork.observe(observation,latchedLegacy); }
    @Override public long workTimingCutoverMs(String source) { return systemWork.cutover(db.site(source)); }
    @Override public void settleManualWork(WorkTiming.Manual segment) { systemWork.settleManual(segment); }
    @Override
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public void refreshSystemWorkPeriods() { summaries.refreshSystemWorkPeriods(); }
    @Override public boolean systemWorkPeriodsReady(String source,String type,Instant from,Instant to) {
        return summaries.systemWorkReady(db.site(source),type,from,to);
    }
    @Override @Transactional(readOnly=true)
    public DeviceRuntimeSummaryBo runtimeSummary(String source,String winch,Instant from,Instant to) {
        return systemWork.summary(source,from,to);
    }
    @Override public StoredSettingsBo settings(String d){return commands.settings(d);}
    @Override public boolean observeSettings(String d,CleaningSettingsBo v,Instant at){return commands.observe(d,v,at);}
    @Override public boolean observeSettings(String d,CleaningSettingsBo v,Instant at,
            com.company.project.domain.bo.plc.PlcParameterMapping.Feedback feedback){return commands.observe(d,v,at,feedback);}
    @Override public StoredSettingsBo saveSettings(CleaningCommand c,long v,CleaningSettingsBo s){return commands.saveSettings(c,v,s);}
    @Override public void confirmSettings(CleaningCommand c,CleaningCommandStatusBo s,CleaningSettingsBo v){commands.confirm(c,s,v);}
    @Override public StoredThresholdsBo thresholds(String d,String w){return commands.thresholds(d,w);}
    @Override public StoredThresholdsBo saveThresholds(CleaningCommand c,String w,long version,List<StoredThresholdsBo.Value> values){return commands.thresholds(c,w,version,values);}
    @Override public void saveOperation(CleaningCommand c,CleaningCommandStatusBo s){commands.saveOperation(c,s);}
    @Override public boolean reserveOperation(CleaningCommand c,CleaningCommandStatusBo s){return commands.reserveOperation(c,s);}
    @Override public boolean claimParameterSubmission(CleaningCommand c,CleaningCommandStatusBo s){return commands.claimParameterSubmission(c,s);}
    @Override public Optional<CleaningCommandStatusBo> rejectUnsubmittedParameter(CleaningCommand c,CleaningCommandStatusBo s){return commands.rejectUnsubmittedParameter(c,s);}
    @Override public Optional<CleaningCommandStatusBo> operation(String d,String request,String code){return commands.operation(d,request,code);}
    @Override public List<CleaningCommand> unconfirmedCommands(){return commands.pending();}
    @Override @Transactional(isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED) public ExportTaskBo createExport(ExportTaskBo t){
        var created=exports.create(t);
        db.changes.afterCommit(HistoryChanges.Task.EXPORT);
        return created;
    }
    @Override public Page<ExportTaskBo> exports(String d,String user,String type,String state,int offset,int limit){return exports.list(d,user,type,state,offset,limit);}
    @Override public Page<ExportTaskBo> exportsForTypes(String d,String user,List<String> types,String state,int offset,int limit){
        return exports.listForTypes(d,user,types,state,offset,limit);
    }
    @Override public Optional<ExportTaskBo> export(String d,String user,String code){return exports.get(d,user,code);}
    @Override public Optional<ExportTaskBo> claimExport(String store){
        var task=exports.claim(store);
        if (task.isPresent()) db.changes.afterCommit(HistoryChanges.Task.EXPORT);
        return task;
    }
    @Override @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW) public void updateExport(ExportTaskBo t){
        exports.update(t);
        if ("QUEUED".equals(t.state())) db.changes.afterCommit(HistoryChanges.Task.EXPORT);
    }
    @Override @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void retryExportResult(ExportTaskBo task) {
        exports.retryResult(task);
        if ("QUEUED".equals(task.state())) db.changes.afterCommit(HistoryChanges.Task.EXPORT);
    }
    @Override public void recoverExports(String store,Instant now){exports.recover(store,now);}
    @Override @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ) public void exportSnapshot(Runnable action){db.jdbc.queryForList("SELECT id FROM run_record ORDER BY id LIMIT 1",Map.of());action.run();}
    public static LocalDate periodStart(LocalDate d,String type){return SummaryDataStore.start(d,type);}
    public static LocalDate periodEnd(LocalDate d,String type){return SummaryDataStore.end(d,type);}
}
