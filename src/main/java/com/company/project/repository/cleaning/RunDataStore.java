package com.company.project.repository.cleaning;
import com.company.project.infrastructure.logging.DetailProgress;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.telemetry.SharedHeightSelection;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RoundEvidence;
import static com.company.project.domain.bo.telemetry.RunHistoryBo.ROUND_EVIDENCE_KEY;
import java.math.*;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 一套新表的运行与部件采样存取。批次快照只保存一次，用于同批选点和原码诊断。 */
final class RunDataStore {
    static final String SAVED_05M = "SAVED_05M_SYNCHRONOUS";
    private static final String VISIBLE_RUN_DATES = """
            FROM run_record r JOIN data_source d ON d.id=r.source_id
            WHERE d.source_code=:d AND r.system_id=d.system_id AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL AND (r.state='ENDED' OR r.end_reason='ASCENT_ARCHIVED')
            """;
    final SchemaJdbc db;
    private final DeviceForceTotalStore forceTotals;
    RunDataStore(SchemaJdbc db){this.db=db;this.forceTotals=new DeviceForceTotalStore(db);}

    void saveRepresentatives(Run run) {
        if (run.configuration().containsKey("ascentArchivedAt") && !RunHistoryBo.ASCENT_ARCHIVED.equals(run.endReason())) {
            // 整轮结算时末段可能补到更合适的点。先释放已被重新选点替换的上行代表点。
            db.jdbc.update("""
                    DELETE rep FROM run_force_representative rep
                    JOIN run_record r ON r.id=rep.run_id
                    JOIN component_sample p ON p.id=rep.source_sample_id
                    WHERE r.record_key=:run AND r.deleted=0 AND NOT (rep.representative_height_m <=> p.selected_height_m)
                    """, args("run",run.recordCode()));
        }
        db.jdbc.update("""
                INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,source_sample_id,
                                                     actual_height_m,display_kg,speed_mpm,sampled_at)
                SELECT p.run_id,p.device_id,p.component_id,p.selected_height_m,p.id,
                       IF(p.sample_origin='REFERENCE' OR JSON_EXTRACT(p.origin_snapshot,'$.heightReferenceSlot')>0,
                          NULL,COALESCE(JSON_VALUE(p.origin_snapshot,'$.originalHeight' RETURNING DECIMAL(18,6)),p.context_height_m)),p.display_value,p.speed_mpm,p.sampled_at
                FROM component_sample p JOIN run_record r ON r.id=p.run_id
                WHERE r.record_key=:run AND r.deleted=0 AND COALESCE(r.operation_mode,1)=1
                  AND p.selection_reason='HEIGHT_REPRESENTATIVE' AND p.selected_height_m IS NOT NULL
                  AND p.direction='UP' AND p.quality='GOOD' AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
                  AND p.unit='kg' AND p.display_value IS NOT NULL AND p.sample_origin IN ('MEASURED','REFERENCE')
                ORDER BY (p.sample_origin='MEASURED') DESC,p.id
                ON DUPLICATE KEY UPDATE source_sample_id=run_force_representative.source_sample_id
                """, args("run",run.recordCode()));
    }
    private Run decode(java.sql.ResultSet row) throws java.sql.SQLException {
        Run run = db.read(row.getString("runtime_snapshot"), Run.class);
        var config = new LinkedHashMap<>(run.configuration());
        config.put("forceDisplayPolicy", row.getString("force_display_policy"));
        var archived = db.map(row.getString("run_evidence"));
        config.remove(RunHistoryBo.CONFIRMED_FORCES);
        if (archived.get(RunHistoryBo.CONFIRMED_FORCES) instanceof Map<?,?> forces)
            config.put(RunHistoryBo.CONFIRMED_FORCES, db.mapper.convertValue(forces, ConfirmedForces.class));
        if (archived.getOrDefault(ROUND_EVIDENCE_KEY, config.get(ROUND_EVIDENCE_KEY)) instanceof Map<?,?> evidence)
            config.put(ROUND_EVIDENCE_KEY, db.mapper.convertValue(evidence, RoundEvidence.class));
        config.remove(RunHistoryBo.HISTORICAL_TIMING_KEY);
        if (archived.get(RunHistoryBo.HISTORICAL_TIMING_KEY) instanceof Map<?,?> timing)
            config.put(RunHistoryBo.HISTORICAL_TIMING_KEY, db.mapper.convertValue(timing, HistoricalTiming.class));
        return new Run(run.recordCode(), run.deviceId(), instant(row.getObject("started_at")), instant(row.getObject("ended_at")),
                run.observedThrough(), run.state(), run.result(), run.endReason(), run.hadAbnormal(), run.hadAbnormalEnd(),
                row.getLong("summary_version"), run.measures(), run.motionMillis(), run.eventCodes(), config, run.extrema(),
                run.pendingHeightFrames(), row.getString("run_code"), run.startPoints(), run.timing(),
                row.getObject("motion_ms", Long.class), row.getString("motion_timing_basis"), row.getObject("duration_ms", Long.class));
    }
    private static final String RUN_SELECT = """
            SELECT r.runtime_snapshot,r.force_display_policy,r.run_code,r.started_at,r.ended_at,
                   r.motion_ms,r.motion_timing_basis,r.duration_ms,r.summary_version,r.run_evidence
            """;
    private static final String VISIBLE_RUN = """
            FROM run_record r JOIN data_source d ON d.id=r.source_id
            WHERE r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL
            """;
    List<Run> query(String where,org.springframework.jdbc.core.namedparam.MapSqlParameterSource p,String tail){
        return db.jdbc.query(RUN_SELECT + VISIBLE_RUN + where + " " + tail, p, (row, index) -> decode(row));
    }

    /** 先在来源和时间范围内选本页主键。跨日排序及深分页不携带大快照，仍使用同一条语句的读视图。 */
    private List<Run> pageRuns(String where,org.springframework.jdbc.core.namedparam.MapSqlParameterSource params,String sort) {
        String page = "SELECT r.id," + sort + " AS ordered_at " + VISIBLE_RUN + where
                + " ORDER BY ordered_at DESC,r.id DESC LIMIT :limit OFFSET :offset";
        return db.jdbc.query(RUN_SELECT + " FROM (" + page + ") picked JOIN run_record r ON r.id=picked.id"
                + " ORDER BY picked.ordered_at DESC,picked.id DESC", params, (row,index) -> decode(row));
    }

    /** 先走稳定记录键的唯一索引。旧链接也可能只带展示轮号，未命中时再按同一可见范围查找。 */
    private Optional<Run> lookupRun(String select, String device, String code) {
        var params = args("d",device,"code",RunHistoryBo.storedRunKey(code));
        String sql = select + VISIBLE_RUN + "AND d.source_code=:d AND ";
        return db.jdbc.query(sql + "r.record_key=:code LIMIT 1",params,(row,i)->decode(row)).stream().findFirst()
                .or(() -> db.jdbc.query(sql + "r.system_id=d.system_id AND r.run_code=:code LIMIT 1",params,(row,i)->decode(row)).stream().findFirst());
    }

    Optional<Run> run(String device,String code){return lookupRun(RUN_SELECT,device,code);}

    /** 只保留首行用时所需的结算值。旧档可能把等待信息放在运行快照中。 */
    Optional<Run> comparisonRun(String device,String code) {
        return lookupRun("""
                SELECT JSON_REMOVE(r.runtime_snapshot,'$.archivedElapsedMs','$.timing','$.extrema','$.pendingHeightFrames',
                           '$.startPoints','$.configuration.roundEvidence','$.configuration.historicalDisplayTiming') runtime_snapshot,
                       r.force_display_policy,r.run_code,r.started_at,r.ended_at,r.motion_ms,r.motion_timing_basis,
                       NULL AS duration_ms,r.summary_version,
                       JSON_OBJECT('confirmedRunForces',r.run_evidence->'$.confirmedRunForces',
                           'historicalDisplayTiming',r.run_evidence->'$.historicalDisplayTiming',
                           'roundEvidence',JSON_OBJECT('phases',JSON_ARRAY(),'waitEvidence',
                             JSON_SET(JSON_REMOVE(COALESCE(r.run_evidence->'$.roundEvidence.waitEvidence',
                                       r.runtime_snapshot->'$.configuration.roundEvidence.waitEvidence'),
                                       '$.opening','$.observedSample'),'$.intervals',JSON_ARRAY()))) run_evidence
                """,device,code);
    }

    /** V3 正式实测点无需反查整批 JSON。旧规则、参考补录或异常通道仍走原来的质量判定。 */
    List<ComparisonPoint> comparisonPoints(String device,String code,int mask) {
        return comparisonPoints(device,code,mask,7);
    }

    /** sourceMask 的 1、2、4 分别代表钢绳 1、钢绳 2 和电机。先选部件，再按代表表主键的前三列读取。 */
    List<ComparisonPoint> comparisonPoints(String device,String code,int mask,int sourceMask) {
        if (mask==0 || sourceMask<1 || sourceMask>7) return List.of();
        // 异常代表点可能没进 rep，且可能在未选中的设备上。全轮反查与代表点读取必须共用一个快照。
        // 补点已由代表表选定，来源仍为 REFERENCE。其明细可没有实测专用的 V3 标记和采样键。
        var points=db.jdbc.query("""
                SELECT w.runtime_key winch,c.runtime_key sensor,
                       IF(p.metric_code='MOTOR_FORCE','SERVO',CONCAT('ROPE',c.slot_no)) channel,
                       p.sample_key,p.sample_seq,rep.sampled_at,rep.representative_height_m,
                       rep.display_kg,COALESCE(rep.speed_mpm,p.speed_mpm) AS speed_mpm,p.segment_id,
                       (((p.sample_origin='MEASURED' AND p.detail_rule_version='METER_FORCE_V3')
                         OR p.sample_origin='REFERENCE')
                        AND p.direction='UP' AND p.quality='GOOD' AND p.unit='kg'
                        AND p.actual_value IS NOT NULL AND p.display_value IS NOT NULL
                        AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
                        AND (:sourceMask=7 OR (p.metric_code='MOTOR_FORCE')=(c.component_type='DRIVE_MOTOR'))) eligible
                FROM run_record r JOIN data_source d ON d.id=r.source_id
                JOIN power_device w ON w.system_id=r.system_id AND ((1 << (w.slot_no-1)) & :mask)<>0
                JOIN device_component c ON c.device_id=w.id AND (
                    :sourceMask=7 OR (c.component_type='DRIVE_MOTOR' AND (:sourceMask & 4)<>0)
                    OR (c.component_type='TENSION_SENSOR' AND (
                        (c.slot_no=1 AND (:sourceMask & 1)<>0) OR (c.slot_no=2 AND (:sourceMask & 2)<>0))))
                STRAIGHT_JOIN run_force_representative rep ON rep.run_id=r.id AND rep.device_id=w.id AND rep.component_id=c.id
                JOIN component_sample p ON p.id=rep.source_sample_id AND p.run_id=r.id AND p.source_id=d.id
                WHERE r.record_key=:code AND d.source_code=:d AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                  AND NOT EXISTS (SELECT 1 FROM component_sample bad
                       WHERE bad.run_id=r.id AND bad.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
                         AND bad.direction='UP' AND bad.selection_reason='HEIGHT_REPRESENTATIVE'
                         AND bad.quality<>'GOOD')
                ORDER BY p.sample_seq,p.id
                """,args("d",device,"code",code,"mask",mask,"sourceMask",sourceMask),(row,i)->row.getBoolean("eligible")
                ?new ComparisonPoint(row.getString("winch"),row.getString("sensor"),row.getString("channel"),
                    row.getString("sample_key"),row.getLong("sample_seq"),instant(row.getObject("sampled_at")),
                    row.getBigDecimal("representative_height_m"),row.getBigDecimal("display_kg"),
                    row.getBigDecimal("speed_mpm"),row.getString("segment_id")):null);
        return points.contains(null)?List.of():points;
    }
    Page<Run> runs(String device,Instant from,Instant to,String result,int offset,int limit,boolean ended,String code){
        String where="AND d.source_code=:d AND r.started_at>=:from AND r.started_at<:to";
        if(ended)where+=" AND ((r.state='ENDED' AND r.result IS NOT NULL) OR r.end_reason='ASCENT_ARCHIVED')";
        if("COMPLETED".equals(result))where+=" AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED')";
        else if(result!=null)where+=" AND r.result=:result";
        if(code!=null)where+=" AND (r.record_key=:code OR r.run_code=:code)";
        var p=args("d",device,"from",time(from),"to",time(to),"result",Set.of("INCOMPLETE","FAULT_TERMINATED").contains(result==null?"":result)?"ABNORMAL_ENDED":result,"code",code,"offset",offset,"limit",limit);
        var values=pageRuns(where,p,"r.started_at");
        long count=db.id("SELECT COUNT(*) FROM run_record r JOIN data_source d ON d.id=r.source_id WHERE r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL "+where,p);
        return new Page<>(values,count);
    }

    Page<Run> historyRuns(String device,Instant from,Instant to,String result,String stateRange,boolean observed,int offset,int limit) {
        String where=historyFilter(stateRange,result);
        if (from!=null && to!=null) where+=" AND r.started_at<:to AND "+(observed
                ?"((r.state='INTERRUPTED' AND r.observed_through>=:from) OR ((r.state='ENDED' OR r.end_reason='ASCENT_ARCHIVED') AND r.started_at>=:from))"
                :"r.started_at>=:from");
        var params=args("d",device,"from",from==null?null:time(from),"to",to==null?null:time(to),
                "result",historyResult(result),"offset",offset,"limit",limit);
        String sort=observed?"CASE WHEN r.state='INTERRUPTED' THEN r.observed_through ELSE r.started_at END":"r.started_at";
        var entries=pageRuns("AND "+where,params,sort);
        long count=db.id("SELECT COUNT(*) FROM run_record r JOIN data_source d ON d.id=r.source_id WHERE r.deleted=0 AND r.voided_at IS NULL"
                +" AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL AND "+where,params);
        return new Page<>(entries,count);
    }

    List<LocalDate> historyDates(String device,String stateRange,String result,boolean observed,int offset,int limit) {
        String where=historyFilter(stateRange,result);
        String from=" FROM run_record r JOIN data_source d ON d.id=r.source_id AND d.system_id=r.system_id WHERE r.deleted=0 AND r.voided_at IS NULL"
                +" AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL AND "+where;
        String dates=!observed?"SELECT DISTINCT r.run_date AS business_date"+from
                :"""
                WITH RECURSIVE visible_days AS (
                    SELECT r.run_date AS business_date,CASE WHEN r.state='INTERRUPTED'
                      THEN GREATEST(r.run_date,DATE(DATE_ADD(r.observed_through,INTERVAL 8 HOUR))) ELSE r.run_date END AS last_day
                """+from+"""
                    UNION ALL SELECT DATE_ADD(business_date,INTERVAL 1 DAY),last_day FROM visible_days WHERE business_date<last_day
                ) SELECT /*+ SET_VAR(cte_max_recursion_depth=4000) */ DISTINCT business_date FROM visible_days
                """;
        return db.jdbc.query(dates+" ORDER BY business_date DESC LIMIT :limit OFFSET :offset",
                args("d",device,"result",historyResult(result),"limit",limit,"offset",offset),(row,n)->row.getObject(1,LocalDate.class));
    }

    // 与合并工作簿取数保持同一可见性、时间范围和顺序。正式选点修订会递增 summary_version。
    // 只读轮次版本，不扫描部件明细。超出缓存预算仍正常导出。
    static String mergedExportVersion(SchemaJdbc db, String source, Instant from, Instant to) {
        String sql = """
                SELECT SHA2(JSON_ARRAY(r.id,r.source_id,r.record_key,r.run_code,r.started_at,r.ended_at,
                  r.observed_through,r.summary_version,r.updated_at,r.state,r.result,r.end_reason,
                  r.duration_ms,r.motion_ms,r.motion_timing_basis,r.set_speed_mpm,r.config_version_id,
                  r.force_display_policy,JSON_EXTRACT(r.run_evidence,'$.historicalDisplayTiming')),256)
                """ + VISIBLE_RUN + " AND " + historyFilter("ALL",null)
                + " AND r.started_at>=:from AND r.started_at<:to ORDER BY r.started_at,r.id LIMIT 1025";
        var versions = db.jdbc.query(sql,args("d",source,"from",time(from),"to",time(to)),
                (rs, i) -> rs.getString(1));
        if (versions.isEmpty() || versions.size()>1024 || versions.stream().anyMatch(java.util.Objects::isNull)) return null;
        return String.join("",versions);
    }

    private static String historyFilter(String stateRange,String result) {
        String state=switch (stateRange) {
            case "ENDED" -> "((r.state='ENDED' AND r.result IS NOT NULL) OR r.end_reason='ASCENT_ARCHIVED')";
            case "INTERRUPTED" -> "r.state='INTERRUPTED'";
            case "ALL" -> "(r.state='INTERRUPTED' OR (((r.state='ENDED' AND r.result IS NOT NULL) OR r.end_reason='ASCENT_ARCHIVED')))";
            default -> throw new IllegalArgumentException("未知历史状态范围");
        };
        String outcome=result==null?"":"COMPLETED".equals(result)?" AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED')":" AND r.result=:result";
        return "d.source_code=:d AND "+state+outcome;
    }

    private static String historyResult(String result) {
        return "INCOMPLETE".equals(result)||"FAULT_TERMINATED".equals(result)?"ABNORMAL_ENDED":result;
    }
    long save(Run submitted){
        // 旧队列仍使用结束帧提交上行快照。持久化时单独表示仍在进行的轮次。
        Run r=RunHistoryBo.ASCENT_ARCHIVED.equals(submitted.endReason())
                ? new Run(submitted.recordCode(),submitted.deviceId(),submitted.startedAt(),null,submitted.observedThrough(),
                    "RUNNING",null,submitted.endReason(),submitted.hadAbnormal(),false,submitted.lastSequence(),
                    submitted.measures(),submitted.motionMillis(),submitted.eventCodes(),submitted.configuration(),
                    submitted.extrema(),submitted.pendingHeightFrames(),submitted.runNo(),submitted.startPoints())
                : submitted;
        long site=db.site(r.deviceId());db.lockSite(site);
        var known=db.jdbc.queryForList("SELECT id,run_code,force_display_policy,curve_reference,summary_version,run_evidence,end_reason,motion_timing_basis FROM run_record WHERE record_key=:k FOR UPDATE",args("k",r.recordCode()));
        if (!known.isEmpty() && (known.get(0).get("motion_timing_basis")!=null
                || ((Number)known.get(0).get("summary_version")).longValue()>r.lastSequence()))
            return ((Number)known.get(0).get("id")).longValue();
        LocalDate day=r.startedAt().atZone(BUSINESS_ZONE).toLocalDate();
        int seq=known.isEmpty()?reserveRunSequence(site,day):0;
        String runNo=known.isEmpty()?day.toString().replace("-","")+String.format(Locale.ROOT,"%03d",seq):(String)known.get(0).get("run_code");
        String policy=known.isEmpty()?"STANDARD":(String)known.get(0).get("force_display_policy");
        var starts=r.startPoints();
        if(!known.isEmpty()&&known.get(0).get("curve_reference")!=null){
            try{starts=db.mapper.readValue((String)known.get(0).get("curve_reference"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,StartPoint>>(){});}catch(Exception e){throw new IllegalStateException(e);}
        } else if (!RunHistoryBo.ascentEndpoints(r.configuration())) starts=resolveStarts(r,starts,site);
        var cfg=new LinkedHashMap<>(r.configuration());cfg.put("forceDisplayPolicy",policy);
        Run saved=new Run(r.recordCode(),r.deviceId(),r.startedAt(),r.endedAt(),r.observedThrough(),r.state(),r.result(),r.endReason(),r.hadAbnormal(),r.hadAbnormalEnd(),r.lastSequence(),r.measures(),r.motionMillis(),r.eventCodes(),cfg,r.extrema(),r.pendingHeightFrames(),runNo,starts).withTiming(r.timing());
        var params=r.configuration().get("settingsApplied");var applied=params==null?null:db.mapper.convertValue(params,CleaningSettingsBo.class);
        Long duration=null;
        if (r.endedAt()!=null) {
            long elapsed=r.timing()==null?Duration.between(r.startedAt(),r.endedAt()).toMillis()
                    :r.endedAt().toEpochMilli()-r.startedAt().toEpochMilli();
            duration=Math.max(0,elapsed);
        }
        long motion=r.timing()==null?r.motionMillis().getOrDefault("SYSTEM",0L):0L;
        if (duration!=null) motion=Math.min(motion,duration);
        var evidence=known.isEmpty()?new LinkedHashMap<String,Object>():db.map((String)known.get(0).get("run_evidence"));
        if (!known.isEmpty() && RunHistoryBo.ASCENT_ARCHIVED.equals(known.get(0).get("end_reason"))
                && evidence.get(RunHistoryBo.HISTORICAL_TIMING_KEY) instanceof Map<?,?> prior
                && "ESTIMATED".equals(prior.get("motionBasis")))
            evidence.remove(RunHistoryBo.HISTORICAL_TIMING_KEY);
        evidence.putAll(row("completeAscent",Boolean.TRUE.equals(r.configuration().get("completeAscent")),"hasDataGap",Boolean.TRUE.equals(r.configuration().get("hasDataGap")),"events",r.eventCodes(),"extrema",r.extrema()));
        if (r.configuration().containsKey("recoveredAscentGaps"))
            evidence.put("recoveredAscentGaps",r.configuration().get("recoveredAscentGaps"));
        if (r.configuration().get(ROUND_EVIDENCE_KEY) != null) {
            var incoming=db.mapper.convertValue(r.configuration().get(ROUND_EVIDENCE_KEY),RoundEvidence.class);
            if (!(evidence.get(ROUND_EVIDENCE_KEY) instanceof Map<?,?> existing)
                    || !(existing.get("revision") instanceof Number version) || incoming.revision() > version.longValue())
                evidence.put(ROUND_EVIDENCE_KEY,incoming);
        }
        var values=row("record_key",r.recordCode(),"run_code",runNo,"run_date",day,"daily_run_seq",seq,"system_id",site,"source_id",db.source(r.deviceId()),
                "operation_mode",r.configuration().get("operationMode"),
                "started_at",time(r.startedAt()),"ended_at",time(r.endedAt()),"time_basis","ADAPTER_OBSERVED","observed_through",time(r.observedThrough()),"state",r.state(),"result",r.result(),"duration_ms",duration,"motion_ms",motion,"end_reason",r.endReason(),
                "top_dwell_seconds",r.topDwellSeconds(),"set_speed_mpm",applied==null?null:applied.groupSpeedMetersPerMinute(),"interval_minutes",applied==null||applied.intervalSeconds()==null?null:applied.intervalSeconds()/60,"parameter_source",applied==null?"UNKNOWN":"FIELD_READBACK","parameter_version",r.configuration().get("settingsAppliedVersion"),
                "config_version_id",db.version(site,policyVersion(r)),"participant_snapshot",db.json(r.configuration()),"run_evidence",db.json(evidence),
                "motion_by_day",db.json(r.motionMillis()),"curve_reference",starts.isEmpty()?null:db.json(starts),"rule_version",RunHistoryBo.RULE,"created_at",time(r.startedAt()),"updated_at",time(r.observedThrough()),"runtime_snapshot",db.json(saved),"summary_version",r.lastSequence(),"force_display_policy",policy);
        if(!known.isEmpty())values.put("daily_run_seq",db.jdbc.queryForObject("SELECT daily_run_seq FROM run_record WHERE record_key=:k",args("k",r.recordCode()),Integer.class));
        db.put("run_record",values,"record_key","run_code","run_date","daily_run_seq","created_at","config_version_id","force_display_policy","operation_mode","top_dwell_seconds");
        long id=db.runId(r.recordCode());
        metrics(id,site,saved);return id;
    }

    void saveRoundEvidence(String source, RoundEvidence incoming) {
        // DATETIME(3) stores either the truncated or the rounded millisecond, depending on the SQL mode.
        var started = incoming.startedAt();
        var floor = started.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var ceiling = started.equals(floor) ? floor : floor.plusMillis(1);
        var params = args("source", db.source(source), "code", incoming.runCode(),
                "startFloor", time(floor), "startCeiling", time(ceiling));
        var rows = db.jdbc.queryForList("""
                SELECT id, run_evidence FROM run_record
                WHERE source_id=:source AND record_key=:code AND started_at BETWEEN :startFloor AND :startCeiling
                  AND deleted=0 AND voided_at IS NULL AND runtime_snapshot IS NOT NULL AND state='ENDED'
                FOR UPDATE
                """, params);
        if (rows.isEmpty()) throw new IllegalStateException("未匹配到可补写等待证据的已结束轮次，来源 "
                + source + "，轮次 " + incoming.runCode() + "，开始时间 " + started);
        var row = rows.get(0);
        var evidence = db.map((String)row.get("run_evidence"));
        if (evidence.get(ROUND_EVIDENCE_KEY) instanceof Map<?,?> existing
                && existing.get("revision") instanceof Number revision && revision.longValue() >= incoming.revision()) return;
        evidence.put(ROUND_EVIDENCE_KEY,incoming);
        db.jdbc.update("UPDATE run_record SET run_evidence=:evidence WHERE id=:id",
                args("evidence",db.json(evidence),"id",row.get("id")));
    }
    private int reserveRunSequence(long system,LocalDate day) {
        var scope=args("s",system,"day",day);
        long latest=db.id("SELECT COALESCE(MAX(daily_run_seq),0) FROM run_record WHERE system_id=:s AND run_date=:day",scope);
        scope.addValue("next",latest+1);
        db.jdbc.update("""
                INSERT INTO run_number_reservation(system_id,run_date,last_sequence) VALUES(:s,:day,:next)
                ON DUPLICATE KEY UPDATE last_sequence=GREATEST(last_sequence+1,:next)
                """,scope);
        return Math.toIntExact(db.id("SELECT last_sequence FROM run_number_reservation WHERE system_id=:s AND run_date=:day",scope));
    }

    private static Long policyVersion(Run run) {
        return run.configuration().get("plcPolicyVersion") instanceof Number value ? value.longValue() : null;
    }
    private Map<String,StartPoint> resolveStarts(Run run,Map<String,StartPoint> starts,long site){
        if(starts.isEmpty()||starts.values().stream().allMatch(p->p.readings().keySet().containsAll(p.sourceIds().keySet())))return starts;
        if (run.configuration().containsKey("operationMode") && !run.configuration().containsKey("forceRuleVersion")) return starts;
        var eligible=query("AND r.system_id=:s AND r.started_at<:at AND r.ended_at<=:at AND r.state='ENDED' AND JSON_EXTRACT(r.run_evidence,'$.completeAscent')=TRUE AND r.config_version_id=:v",
                args("s",site,"day",run.startedAt().atZone(BUSINESS_ZONE).toLocalDate(),"at",time(run.startedAt()),"v",db.version(site,policyVersion(run))),"ORDER BY r.started_at DESC,r.id DESC");
        var result=new LinkedHashMap<>(starts);
        for(var entry:starts.entrySet()){
            var p=entry.getValue();var values=new LinkedHashMap<>(p.readings());
            for(var candidate:eligible){
                if (run.configuration().containsKey("operationMode")
                        && (!Objects.equals(run.configuration().get("operationMode"), candidate.configuration().get("operationMode"))
                            || !Objects.equals(run.configuration().get("forceRuleVersion"), candidate.configuration().get("forceRuleVersion"))))
                    continue;
                var old=candidate.startPoints().get(entry.getKey());if(old==null||old.height().compareTo(p.height())!=0||old.speed().signum()!=0)continue;
                p.sourceIds().forEach((source,id)->{var reading=old.readings().get(source);if(reading!=null&&id.equals(reading.sourceId())&&candidate.recordCode().equals(reading.recordCode()))values.putIfAbsent(source,reading);});
                if(values.keySet().containsAll(p.sourceIds().keySet()))break;
            }
            result.put(entry.getKey(),new StartPoint(p.height(),p.speed(),p.sourceIds(),values));
        }
        return result;
    }
    void metrics(long runId,long site,Run run){
        for(var e:run.measures().entrySet()){
            var parts=e.getKey().split("/");if(parts.length!=2||parts[1].equals("BATCH")||parts[1].equals("SAVED_05M_ROPE_TOTAL"))continue;
            Measure m=e.getValue();if(m.count()==0||m.minimumAt()==null||m.maximumAt()==null)continue;
            String basis=parts[1].startsWith("DISPLAY_")?"DISPLAY":"ACTUAL",metric=parts[1].replace("DISPLAY_","");
            var scope=scope(site,parts[0],metric);if(scope==null)continue;
            db.put("run_metric_summary",row("run_id",runId,"scope",scope.kind,"scope_id",scope.id,"metric_code",scope.metric,"value_basis",basis,"aggregation_key","RUN_PARTICIPANTS",
                    "sum_value",m.sum(),"expected_count",m.count(),"valid_count",m.count(),"min_value",m.minimum(),"max_value",m.maximum(),"min_at",time(m.minimumAt()),"max_at",time(m.maximumAt()),
                    "min_evidence",db.json(row("height",m.minimumHeight())),"max_evidence",db.json(row("height",m.maximumHeight())),"rule_version",RunHistoryBo.RULE,"updated_at",time(run.observedThrough())));
        }
    }


    /** 在最后一批代表点已落库后整理同采样、同高度且测点齐全的系统总力。 */
    void finishRepresentativeTotals(Run run) {
        if (!(run.configuration().get("operationMode") instanceof Number mode) || mode.intValue() != OperationMode.AUTO.code()
                || !(run.configuration().get("representativeRopeKeys") instanceof List<?> required) || required.isEmpty())
            return;
        long site = db.site(run.deviceId());
        long runId = db.runId(run.recordCode());
        var groups = db.jdbc.query("""
                SELECT MIN(p.selected_height_m), SUM(p.display_value), MIN(p.sampled_at)
                FROM component_sample p JOIN device_component c ON c.id=p.component_id
                WHERE p.run_id=:run AND p.operation_mode=1 AND p.metric_code='ROPE_FORCE'
                  AND p.selection_reason='HEIGHT_REPRESENTATIVE' AND p.selected_height_m IS NOT NULL
                  AND p.quality='GOOD' AND p.sample_origin='MEASURED' AND p.display_value IS NOT NULL AND c.runtime_key IN (:keys)
                GROUP BY p.source_id,p.source_session,p.sample_seq
                HAVING COUNT(DISTINCT c.runtime_key)=:count AND MIN(p.selected_height_m)=MAX(p.selected_height_m)
                ORDER BY MIN(p.sampled_at),p.source_id,p.source_session,p.sample_seq
                """, args("run", runId, "keys", required, "count", required.size()),
                (row, index) -> new TotalPoint(row.getBigDecimal(1), row.getBigDecimal(2),
                        row.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC)));
        saveTotals(run,site,runId,SAVED_05M,groups,!SharedHeightSelection.RULE.equals(run.configuration().get("sharedHeightRule")));
        var shared=run.configuration().get("sharedHeightPoints") instanceof List<?> points
                ? db.mapper.convertValue(points,new com.fasterxml.jackson.core.type.TypeReference<List<SharedHeightSelection.Point>>() {})
                : List.<SharedHeightSelection.Point>of();
        if (SharedHeightSelection.RULE.equals(run.configuration().get("sharedHeightRule")) && !shared.isEmpty())
            saveTotals(run,site,runId,SharedHeightSelection.RULE,shared.stream()
                    .map(p->new TotalPoint(p.height(),p.total(),p.at())).toList(),true);
    }

    private void saveTotals(Run run,long site,long runId,String basis,List<TotalPoint> groups,boolean displayed) {
        if (groups.isEmpty()) return;
        Map<BigDecimal, Measure> heights = new TreeMap<>();
        Measure overall = null;
        for (var point : groups) {
            heights.compute(point.height(), (height, previous) -> addPoint(previous, point));
            overall = addPoint(overall, point);
        }
        var systemKey = db.systemKey(run.deviceId());
        for (var height : heights.entrySet()) {
            var measure = height.getValue();
            var view = new Height(systemKey, systemKey, "ROPE_TOTAL", "DAY", run.startedAt(), height.getKey(), measure, null, 1);
            db.put("run_height_summary", row("system_id",site,"run_id",runId,"scope","SYSTEM","scope_id",site,
                    "metric_code","ROPE_TOTAL","height_m",height.getKey(),"value_basis","DISPLAY","aggregation_key",basis,
                    "sum_value",measure.sum(),"expected_count",measure.count(),"valid_count",measure.count(),
                    "min_value",measure.minimum(),"max_value",measure.maximum(),"rule_version",RunHistoryBo.RULE,
                    "data_through",time(run.observedThrough()),"computed_at",time(run.observedThrough()),"height_snapshot",db.json(view)));
        }
        db.put("run_metric_summary", row("run_id",runId,"scope","SYSTEM","scope_id",site,"metric_code","ROPE_TOTAL",
                "value_basis","DISPLAY","aggregation_key",basis,"sum_value",overall.sum(),
                "expected_count",overall.count(),"valid_count",overall.count(),"min_value",overall.minimum(),"max_value",overall.maximum(),
                "min_at",time(overall.minimumAt()),"max_at",time(overall.maximumAt()),
                "min_evidence",db.json(row("height",overall.minimumHeight())),"max_evidence",db.json(row("height",overall.maximumHeight())),
                "rule_version",RunHistoryBo.RULE,"updated_at",time(run.observedThrough())));
        if (displayed) db.jdbc.update("""
                UPDATE run_record SET runtime_snapshot=JSON_SET(runtime_snapshot,'$.measures."SYSTEM/SAVED_05M_ROPE_TOTAL"',
                    CAST(:measure AS JSON)) WHERE id=:run
                """,args("measure",db.json(overall),"run",runId));
    }

    private record TotalPoint(BigDecimal height, BigDecimal value, Instant at) { }

    private static Measure addPoint(Measure previous, TotalPoint point) {
        boolean minimum = previous == null || point.value().compareTo(previous.minimum()) < 0;
        boolean maximum = previous == null || point.value().compareTo(previous.maximum()) > 0;
        return new Measure(previous == null ? point.value() : previous.sum().add(point.value()),
                previous == null ? 1 : previous.count() + 1,
                minimum ? point.value() : previous.minimum(), maximum ? point.value() : previous.maximum(),
                minimum ? point.at() : previous.minimumAt(), maximum ? point.at() : previous.maximumAt(),
                minimum ? point.height() : previous.minimumHeight(), maximum ? point.height() : previous.maximumHeight(),
                previous == null ? point.at() : previous.firstAt(), point.at());
    }

    record Scope(String kind,long id,String metric){}
    Scope scope(long site,String key,String metric){
        if(key.equals("SYSTEM")||key.equals(db.jdbc.queryForObject("SELECT runtime_key FROM site_system WHERE id=:s",args("s",site),String.class)))return new Scope("SYSTEM",site,metric);
        var devices=db.jdbc.queryForList("SELECT id,runtime_key FROM power_device WHERE system_id=:s AND runtime_key=:k",args("s",site,"k",key));if(devices.isEmpty())return null;
        long device=((Number)devices.get(0).get("id")).longValue();
        if(metric.startsWith("ROPE")&&!metric.equals("ROPE_TOTAL")){
            int slot;try{slot=Integer.parseInt(metric.substring(4));}catch(Exception e){return null;}
            var components=db.jdbc.queryForList("SELECT id FROM device_component WHERE device_id=:d AND component_type='TENSION_SENSOR' AND slot_no=:n ORDER BY enabled DESC,id DESC LIMIT 1",args("d",device,"n",slot),Long.class);
            return components.isEmpty()?null:new Scope("COMPONENT",components.get(0),"ROPE_FORCE");
        }
        return new Scope("DEVICE",device,"SERVO".equals(metric)?"MOTOR_FORCE":metric);
    }
    void frame(String source, String session, SavedFrame incoming) {
        frame(source,session,incoming,null);
    }
    void frame(String source, String session, SavedFrame incoming,DetailProgress.Points points) {
        boolean detailed=!incoming.detailPoints().isEmpty();
        boolean independent=isIndependentDetail(incoming);
        if (detailed) {
            var raw=incoming.raw();
            if (raw==null || raw.acquisition().sessionId()==null || raw.acquisition().mappingVersion()==null
                    || !source.equals(raw.deviceId()) || raw.sequence()!=incoming.sequence()
                    || !raw.sampledAt().equals(incoming.sampledAt())) throw new IllegalArgumentException("明细批次缺少有效采集身份");
            session=raw.acquisition().sessionId();
        }
        Long run = incoming.recordCode() == null ? null : db.runId(incoming.recordCode());
        if (incoming.sample().operationMode() == OperationMode.MANUAL && run != null)
            throw new IllegalArgumentException("手动拉力不能关联自动运行");
        long site = db.site(source);
        db.lockSite(site);
        Long anchorId=detailed?db.jdbc.query("""
                SELECT id FROM component_sample WHERE source_id=:source AND source_session=:session AND sample_seq=:seq
                   AND batch_anchor=1 FOR UPDATE
                """,args("source",db.source(source),"session",session,"seq",incoming.sequence()),(row,n)->row.getLong(1))
                .stream().findFirst().orElse(null):null;
        var old = db.one("""
                SELECT batch_snapshot FROM component_sample
                WHERE source_id=:source AND source_session=:session AND sample_seq=:seq AND batch_anchor=1
                FOR UPDATE
                """, args("source", db.source(source), "session", session, "seq", incoming.sequence()), SavedFrame.class);
        if (independent && old.isPresent() && old.get().detailPoints().keySet().containsAll(incoming.detailPoints().keySet())) return;
        SavedFrame frame = old.map(previous -> RunHistoryBo.mergeFrames(previous, incoming)).orElse(incoming);
        boolean legacyActual = run != null && "ACTUAL".equals(db.jdbc.queryForObject(
                "SELECT IF(operation_mode IS NULL,force_display_policy,NULL) FROM run_record WHERE id=:run", args("run", run), String.class));
        var sample = frame.sample();
        long mask = 0;
        for (int slot : frame.selections().keySet()) if (slot > 0 && slot <= 63) mask |= 1L << (slot - 1);
        boolean anchor = true;
        for (int i = 0; i < sample.winches().size(); i++) {
            var winch = sample.winches().get(i);
            if (winch.winchId() == null || winch.winchId().isBlank()) continue;
            var detail=frame.detailPoints().get(i+1);
            if (detailed && detail==null) continue;
            if (independent && (!incoming.detailPoints().containsKey(i+1)
                    || old.isPresent() && old.get().detailPoints().containsKey(i+1))) continue;
            long device = db.device(site, winch.winchId());
            var selection = frame.selections().get(i + 1);
            for (var rope : sample.ropes()) {
                if (!winch.winchId().equals(rope.winchId()) || rope.sensorId() == null || rope.sensorId().isBlank()) continue;
                BigDecimal actual = rope.valid() ? ForceValues.actualKg(rope.tension()) : null;
                BigDecimal display = actual == null ? null : legacyActual ? actual : rope.displayTensionKg();
                boolean invalid = rope.confirmedInvalid();
                if (detailed && !detail.sensors().contains(rope.sensorId()) && !invalid) continue;
                savePoint(frame, site, device, db.component(site, winch.winchId(), rope.sensorId()), source, session,
                        "ROPE_FORCE", rope.sensorId(), actual, invalid ? BigDecimal.ZERO : display, rope.signedTensionKg(),
                        raw(frame, "ropeTension", rope.sensorId(), winch.winchId()), winch, invalid ? null : selection, !detailed&&anchor, mask, run,detail,rope.invalidReason());
                if(points!=null)points.add(i+1,rope.sensorId(),!invalid && actual!=null && display!=null);
                anchor = false;
            }
            // 手动拉力留样可保存采样高度作为上下文，不增加独立编码器历史记录。
            var kinds = detailed ? detail.servo()?List.of("DRIVE_MOTOR"):List.<String>of()
                    : run == null ? List.of("DRIVE_MOTOR") : List.of("DRIVE_MOTOR", "HEIGHT_ENCODER");
            for (String kind : kinds) {
                var components = db.jdbc.queryForList(
                        "SELECT id,runtime_key FROM device_component WHERE device_id=:d AND component_type=:k AND enabled=1 AND deleted=0 ORDER BY slot_no LIMIT 1",
                        args("d", device, "k", kind));
                if (components.isEmpty()) {
                    if (detailed) throw new IllegalArgumentException("正式电机明细缺少设备部件绑定");
                    continue;
                }
                boolean height = "HEIGHT_ENCODER".equals(kind);
                var component = components.get(0);
                BigDecimal actual = height ? (winch.heightValid() ? winch.heightMeters() : null)
                        : (winch.torqueValid() ? ForceValues.actualKg(winch.torqueKg()) : null);
                BigDecimal display = actual == null ? null : height || legacyActual ? actual : winch.displayTorqueKg();
                BigDecimal signed = height ? null : winch.signedTorqueKg();
                if (signed == null && !height && frame.raw() != null) signed = frame.raw().points().stream()
                        .filter(point -> "winchTorque".equals(point.field()) && winch.winchId().equals(point.winchId()) && "kg".equals(point.unit()))
                        .map(point -> point.value()).filter(Objects::nonNull).findFirst().orElse(null);
                savePoint(frame, site, device, ((Number) component.get("id")).longValue(), source, session,
                        height ? "HEIGHT" : "MOTOR_FORCE", (String) component.get("runtime_key"), actual, display, signed,
                        raw(frame, height ? "encoderCount" : "winchTorque", null, winch.winchId()),
                        winch, selection, !detailed&&anchor, mask, run,detail,null);
                if(points!=null)points.add(i+1,height?"高度":"电机拉力",actual!=null && display!=null);
                anchor = false;
            }
        }
        if (detailed) {
            if (anchor) throw new IllegalArgumentException("正式拉力批次没有可落库通道");
            var key=args("source",db.source(source),"session",session,"seq",frame.sequence());
            if(anchorId==null) anchorId=db.id("SELECT MIN(id) FROM component_sample WHERE source_id=:source AND source_session=:session AND sample_seq=:seq",key);
            db.jdbc.update("UPDATE component_sample SET batch_anchor=1,batch_snapshot=:snapshot,selection_mask=:mask WHERE id=:id",
                    key.addValue("snapshot",db.json(frame)).addValue("mask",mask).addValue("id",anchorId));
        }
        if (!anchor) forceTotals.project(new DeviceForceTotalStore.Frame(site, db.source(source), source, session, frame.sequence()), frame.raw(), true);
        new ForceCollectionDayStore(db).frameChanged(site,incoming.sampledAt(),old.map(SavedFrame::sampledAt).orElse(null));
    }

    static boolean isIndependentDetail(SavedFrame frame) {
        return frame.detailPoints().values().stream().anyMatch(point->RunHistoryBo.INDEPENDENT_DETAIL_RULE.equals(point.ruleVersion()));
    }

    /** 结轮只认领指定明细，保留原行及采集时确定的数值。 */
    void linkIndependentFrame(String source,long run,SavedFrame incoming) {
        linker(source,run).link(incoming);
    }

    // 绑定范围仅限一次结轮事务。来源、公开编号和设备主键在同一系统锁内不会变化。
    FrameLinker linker(String source,long run) { return new FrameLinker(source,run); }

    final class FrameLinker {
        private final String source,publicRun;
        private final long run,site,sourceId;
        private final Map<String,Long> devices=new HashMap<>();
        FrameLinker(String source,long run) {
            this.source=source;
            this.run=run;
            site=db.site(source);
            sourceId=db.source(source);
            publicRun=db.jdbc.queryForObject("SELECT run_code FROM run_record WHERE id=:run",args("run",run),String.class);
        }
        void link(SavedFrame incoming) {
            linkFrame(this,incoming);
        }
    }

    private void linkFrame(FrameLinker owner,SavedFrame incoming) {
        String source=owner.source,publicRun=owner.publicRun;
        long run=owner.run,site=owner.site,sourceId=owner.sourceId;
        var raw=incoming.raw();
        if (raw==null || !source.equals(raw.deviceId()) || raw.acquisition().sessionId()==null
                || raw.sequence()!=incoming.sequence() || !raw.sampledAt().equals(incoming.sampledAt()))
            throw new IllegalArgumentException("结轮明细缺少原采样身份");
        String session=raw.acquisition().sessionId();
        var key=args("source",sourceId,"session",session,"seq",raw.sequence(),"run",run,"rule",RunHistoryBo.INDEPENDENT_DETAIL_RULE);
        var anchors=db.jdbc.query("""
                SELECT id,run_id,batch_snapshot FROM component_sample WHERE source_id=:source AND source_session=:session
                  AND sample_seq=:seq AND batch_anchor=1 FOR UPDATE
                """,key,(row,n)->{
                    var json=row.getString(3);
                    return new DetailAnchor(row.getLong(1),row.getObject(2,Long.class),db.read(json,SavedFrame.class),
                            db.read(json,com.fasterxml.jackson.databind.JsonNode.class).get("historicalHeightCorrection"));
                });
        if (anchors.isEmpty()) throw new IllegalStateException("结轮所需明细尚未独立提交 "+incoming.sampleKey());
        var anchor=anchors.get(0);
        if (anchor.run()!=null && anchor.run()!=run) throw new IllegalStateException("采样批次已关联其他运行 "+incoming.sampleKey());

        Long firstLinked=null;
        for (var entry:new TreeMap<>(incoming.detailPoints()).entrySet()) {
            var detail=entry.getValue();
            var selection=incoming.selections().get(entry.getKey());
            var winch=incoming.sample().winches().get(entry.getKey()-1);
            key.addValue("device",owner.devices.computeIfAbsent(winch.winchId(),id->db.device(site,id))).addValue("segment",detail.segment());
            var rows=db.jdbc.query("""
                    SELECT id,run_id,metric_code,point_key,quality FROM component_sample
                    WHERE source_id=:source AND source_session=:session AND sample_seq=:seq AND device_id=:device
                      AND detail_rule_version=:rule AND segment_id=:segment
                    ORDER BY id FOR UPDATE
                    """,key,(row,n)->new DetailRow(row.getLong(1),row.getObject(2,Long.class),row.getString(3),row.getString(4),"INVALID".equals(row.getString(5))));
            var ropes=new HashSet<>(detail.sensors());
            boolean servo=detail.servo();
            for (var row:rows) {
                if ("ROPE_FORCE".equals(row.metric())) {
                    if (!row.invalid() && !ropes.remove(row.point())) continue;
                } else if ("MOTOR_FORCE".equals(row.metric()) && servo) servo=false;
                else continue;
                if (row.run()!=null && row.run()!=run) throw new IllegalStateException("明细已关联其他运行 "+row.id());
                BigDecimal height=selection==null || row.invalid()?null:ForceReadingPrecision.height(selection.plotHeight());
                String forceNo=height==null?null:publicRun+String.format(Locale.ROOT,"%03d",height.multiply(BigDecimal.TEN).intValue());
                db.jdbc.update("""
                        UPDATE component_sample SET run_id=:run,selected_height_m=:height,selection_reason=:reason,force_no=:number
                        WHERE id=:id AND (run_id IS NULL OR run_id=:run)
                        """,key.addValue("id",row.id()).addValue("height",height).addValue("number",forceNo)
                        .addValue("reason",height==null?"FORCE_DETAIL":"HEIGHT_REPRESENTATIVE"));
                if (firstLinked==null) firstLinked=row.id();
            }
            if (servo || !ropes.isEmpty()) throw new IllegalStateException("结轮所需通道尚未独立提交 "+incoming.sampleKey());
        }
        if (firstLinked==null) throw new IllegalArgumentException("结轮缺少有效明细身份");
        var merged=RunHistoryBo.mergeFrames(anchor.frame().withRun(null),incoming.withRun(null));
        long mask=0;
        for (int slot:merged.selections().keySet()) if (slot>0 && slot<=63) mask|=1L<<(slot-1);
        long target=anchor.run()!=null?anchor.id():firstLinked;
        if (target!=anchor.id()) db.jdbc.update("UPDATE component_sample SET batch_anchor=0,batch_snapshot=NULL,selection_mask=0 WHERE id=:id",
                key.addValue("id",anchor.id()));
        var snapshot=(com.fasterxml.jackson.databind.node.ObjectNode)db.mapper.valueToTree(merged);
        if (anchor.heightCorrection()!=null) snapshot.set("historicalHeightCorrection",anchor.heightCorrection());
        db.jdbc.update("UPDATE component_sample SET batch_anchor=1,batch_snapshot=:snapshot,selection_mask=:mask WHERE id=:id",
                key.addValue("id",target).addValue("snapshot",db.json(snapshot)).addValue("mask",mask));
        forceTotals.project(new DeviceForceTotalStore.Frame(site,sourceId,source,session,raw.sequence()),raw,true);
        new ForceCollectionDayStore(db).frameChanged(site,incoming.sampledAt(),null);
    }

    private record DetailAnchor(long id,Long run,SavedFrame frame,com.fasterxml.jackson.databind.JsonNode heightCorrection) {}
    private record DetailRow(long id,Long run,String metric,String point,boolean invalid) {}
    private BigDecimal raw(SavedFrame f,String field,String sensor,String winch){if(f.raw()==null)return null;return f.raw().points().stream().filter(p->field.equals(p.field())&&(sensor!=null?sensor.equals(p.sensorId()):winch.equals(p.winchId()))).map(p->p.rawValue()).filter(Objects::nonNull).findFirst().orElse(null);}
    private void savePoint(SavedFrame frame, long site, long device, long component, String source, String session,
                           String metric, String point, BigDecimal actual, BigDecimal display, BigDecimal signed,
                           BigDecimal raw, TelemetrySample.WinchSample winch, Selection selected, boolean anchor, long mask, Long run,
                           DetailPoint detail, String invalidReason) {
        BigDecimal height = selected == null ? null : ForceReadingPrecision.height(selected.plotHeight());
        String number = null;
        if (run != null && height != null && !"HEIGHT".equals(metric)) {
            String runNo = db.jdbc.queryForObject("SELECT run_code FROM run_record WHERE id=:r", args("r", run), String.class);
            number = runNo + String.format(Locale.ROOT, "%03d", height.multiply(BigDecimal.TEN).intValue());
        }
        OperationMode mode = frame.sample().operationMode();
        var identity = db.jdbc.queryForMap("""
                SELECT w.device_name,c.component_name FROM power_device w JOIN device_component c ON c.device_id=w.id
                WHERE w.id=:device AND c.id=:component
                """,args("device",device,"component",component));
        if (detail!=null && (actual==null && invalidReason==null || display==null || !java.util.Objects.equals(detail.mappingVersion(),frame.raw().acquisition().mappingVersion())))
            throw new IllegalArgumentException("正式拉力点缺少同批有效力值或映射证据");
        var values=row("system_id",site,"device_id",device,"component_id",component,"source_id",db.source(source),
                "source_session",session,"sample_seq",frame.sequence(),"point_key",point==null?metric:point,
                "object_name_snapshot",db.json(row("deviceName",identity.get("device_name"),"componentName",identity.get("component_name"))),
                "sample_origin","MEASURED",
                "config_version_id",db.version(site, frame.raw() == null ? null : detail==null?frame.raw().acquisition().policyVersion():detail.mappingVersion()),"run_id",run,"metric_code",metric,
                "sampled_at",time(frame.sampledAt()),"received_at",time(frame.sampledAt()),"time_basis","ADAPTER_OBSERVED",
                "read_group_key",switch (metric) {
                    case "HEIGHT" -> "HEIGHT_SPEED";
                    case "MOTOR_FORCE" -> "MOTOR_FORCE";
                    default -> "SENSOR_FORCE";
                },"raw_value",raw,"signed_value",signed,"force_no",number,
                "actual_value","HEIGHT".equals(metric)?ForceReadingPrecision.height(actual):ForceReadingPrecision.kilograms(actual),
                "display_value","HEIGHT".equals(metric)?ForceReadingPrecision.height(display):ForceReadingPrecision.kilograms(display),
                "unit","HEIGHT".equals(metric)?"m":"kg","operation_mode",mode==null?null:mode.code(),
                "force_rule_version",frame.sample().forceRuleVersion(),
                "context_height_m",winch.heightValid()?ForceReadingPrecision.height(winch.heightMeters()):null,
                "speed_mpm",winch.speedValid()?ForceReadingPrecision.speed(winch.speed()):null,
                "quality",invalidReason!=null?"INVALID":actual==null?"MISSING":"GOOD","quality_reason",invalidReason,"direction",Set.of("UP","DOWN","STOP").contains(winch.direction()==null?"":winch.direction())?winch.direction():"UNKNOWN",
                "segment_id",selected==null?null:selected.segmentCode(),"selected_height_m",height,
                "selection_reason",selected!=null?"HEIGHT_REPRESENTATIVE":run==null?"MANUAL_OBSERVATION":null,
                "sample_key",frame.sampleKey(),"batch_anchor",anchor?1:0,"batch_snapshot",anchor?db.json(frame):null,"selection_mask",mask);
        if (detail!=null) {
            values.put("detail_rule_version",detail.ruleVersion());
            values.put("detail_height_m",detail.gridHeight());
            values.put("motion_event",detail.motion().name());
            values.put("speed_basis",detail.speedBasis().name());
            values.put("context_height_m",detail.height());
            if (detail.heightReferenceSlot()!=null)
                values.put("origin_snapshot",db.json(heightEvidence(frame,winch,detail)));
            values.put("speed_mpm",detail.speed()==null?null:detail.speed().setScale(6,RoundingMode.HALF_UP));
            values.put("segment_id",detail.segment());
            values.put("direction",detail.motion()==DetailMotion.UP||detail.motion()==DetailMotion.DOWN?detail.motion().name():"STOP");
            if (selected==null) values.put("selection_reason","FORCE_DETAIL");
        }
        db.put("component_sample",values,
                "system_id","device_id","component_id","source_id","source_session","sample_seq","metric_code","run_id",
                "quality","quality_reason","actual_value","display_value","signed_value","raw_value","operation_mode","force_rule_version","config_version_id",
                "object_name_snapshot","sample_origin");
    }

    // 筛选坐标、该机采用的高度和该机原始换算结果是三个不同的量。
    static Map<String,Object> heightEvidence(SavedFrame frame,TelemetrySample.WinchSample w,DetailPoint detail) {
        var encoder=frame.raw().points().stream().filter(p -> "encoderCount".equals(p.field())
                && w.winchId().equals(p.winchId())).findFirst().orElse(null);
        var count=encoder==null?null:encoder.rawValue()!=null?encoder.rawValue():encoder.value();
        boolean retained=frame.sample().retainedRealtimeValues().contains(w.winchId()+"/HEIGHT");
        boolean own=w.online() && w.heightValid() && w.heightMeters()!=null && !retained;
        var evidence=row("encoderCount",count,"originalHeight",retained?null:w.heightMeters(),
                "originalHeightValid",own,"gridHeightSlot",detail.heightReferenceSlot(),
                "effectiveHeight",own?w.heightMeters():detail.height());
        if (encoder!=null && encoder.observedAt()!=null) evidence.put("encoderObservedAt",encoder.observedAt().toString());
        if (!own) evidence.put("heightReferenceSlot",detail.heightReferenceSlot());
        if (detail.speedReferenceSlot()!=null) {
            var donor=frame.sample().winches().get(detail.speedReferenceSlot()-1);
            var source=frame.sample().speedDisplay().devices().get(donor.winchId());
            if (donor.winchId().equals(w.winchId()) || source==null || !source.current()
                    || !detail.speedBasis().name().equals(source.source()) || source.observedAt()==null
                    || source.value().setScale(8,RoundingMode.HALF_UP).compareTo(detail.speed())!=0)
                throw new IllegalStateException("归档速度与同批来源不符");
            evidence.put("speedReferenceSlot",detail.speedReferenceSlot());
            evidence.put("speedSource","SAME_FRAME_REFERENCE");
            evidence.put("speedObservedAt",source.observedAt().toString());
            evidence.put("originalSpeed",w.speed());
            evidence.put("originalSpeedValid",false);
            evidence.put("effectiveSpeed",detail.speed());
        }
        return evidence;
    }

    private record StoredForce(BigDecimal value, BigDecimal speed) { }
    private record Representative(BigDecimal target,BigDecimal actual,BigDecimal speed) { }

    private SavedFrame frame(java.sql.ResultSet rs, boolean raw) throws java.sql.SQLException {
        return frame(rs,raw,false);
    }

    private SavedFrame frame(java.sql.ResultSet rs,boolean raw,boolean displayOnly) throws java.sql.SQLException {
        return frame(rs,raw,displayOnly,true);
    }

    private SavedFrame frame(java.sql.ResultSet rs,boolean raw,boolean displayOnly,boolean honorLegacyPolicy) throws java.sql.SQLException {
        var frame = db.read(rs.getString(1), SavedFrame.class);
        var reps=new TreeMap<Integer,Representative>();
        db.map(rs.getString(4)).forEach((slot,value)->reps.put(Integer.valueOf(slot),db.mapper.convertValue(value,Representative.class)));
        Map<String, StoredForce> display = new HashMap<>();
        db.map(rs.getString(3)).forEach((key, value) -> display.put(key, value instanceof Map<?,?>
                ? db.mapper.convertValue(value, StoredForce.class)
                : new StoredForce(value == null ? null : new BigDecimal(value.toString()), null)));
        return applyStoredForce(frame,rs.getString(5),honorLegacyPolicy && "ACTUAL".equals(rs.getString(2)),raw,displayOnly,reps,display);
    }

    private SavedFrame applyStoredForce(SavedFrame frame,String runKey,boolean actualPolicy,boolean raw,boolean displayOnly,
                                        Map<Integer,Representative> reps,Map<String,StoredForce> display) {
        var sample=frame.sample().withActualForceDisplay(actualPolicy);
        Map<Integer,Selection> selections=frame.selections();
        if (!reps.isEmpty()) {
            selections=new TreeMap<>();
            for (var entry:reps.entrySet()) {
                var old=frame.selections().get(entry.getKey());
                if (old!=null) selections.put(entry.getKey(),new Selection(entry.getValue().target(),old.heightNode(),
                        old.segmentCode(),old.reasonMask()|128,old.sources(),old.intervalMeasures(),old.intervalSpeeds()));
            }
        }
        var ropes = sample.ropes().stream().map(rope -> {
            var value = display.get("ROPE_FORCE/" + rope.winchId() + "/" + rope.sensorId());
            if (rope.confirmedInvalid()) return rope;
            if (!raw && !frame.detailPoints().isEmpty() && value==null)
                return new TelemetrySample.RopeSample(rope.ropeId(),rope.sensorId(),rope.winchId(),null,false);
            return value==null && !displayOnly ? rope : rope.withDisplayTension(value==null?null:value.value());
        }).toList();
        var winches = new ArrayList<TelemetrySample.WinchSample>();
        for (int index=0;index<sample.winches().size();index++) {
            var winch=sample.winches().get(index);
            var value = display.get("MOTOR_FORCE/" + winch.winchId() + "/");
            var detail=frame.detailPoints().get(index+1);
            var representative=reps.get(index+1);
            if (!raw && !frame.detailPoints().isEmpty()) {
                boolean motion=detail!=null && (detail.motion()==DetailMotion.UP||detail.motion()==DetailMotion.DOWN);
                var direction=detail==null?"UNKNOWN":motion?detail.motion().name():"STOP";
                var torque=value==null?null:winch.torqueKg();
                var ownRopes=ropes.stream().filter(rope->rope.valid()&&java.util.Objects.equals(rope.winchId(),winch.winchId())).toList();
                var average=ownRopes.size()==2?ownRopes.get(0).tension().add(ownRopes.get(1).tension()).divide(BigDecimal.valueOf(2)):null;
                var height=representative!=null?representative.actual():detail==null?null:detail.height();
                var speed=ForceReadingPrecision.nonnegativeSpeed(representative!=null?representative.speed():detail==null?null:detail.speed());
                winches.add(new TelemetrySample.WinchSample(winch.winchId(),height,speed,
                        average,winch.online(),motion,winch.faultCode(),torque,torque!=null,height!=null,speed!=null,
                        winch.status(),direction,ownRopes.size(),value==null?null:value.value(),torque==null?null:winch.signedTorqueKg()));
            } else {
                var restored=value==null && !displayOnly ? winch : winch.withDisplayTorque(value==null?null:value.value());
                // 早期快照没有 detailPoints。只取本批本机已核定的速度，保留停稳零速和原始回放。
                var storedSpeed=representative!=null && representative.speed()!=null
                        ? representative.speed() : value==null ? null : value.speed();
                if (!raw && storedSpeed!=null)
                    restored=restored.withSpeed(ForceReadingPrecision.nonnegativeSpeed(storedSpeed));
                winches.add(restored);
            }
        }
        var recordCode=frame.recordCode()==null?runKey:frame.recordCode();
        return new SavedFrame(frame.sampleKey(), recordCode, frame.sequence(), frame.sampledAt(),
                selections, raw ? frame.raw() : null, sample.withForceReadings(ropes, winches),frame.detailPoints());
    }

    private String frameSelect(boolean raw) { return frameSelect(raw,false); }

    private String frameSelect(boolean raw,boolean displayOnly) {
        return frameSelect(raw,displayOnly,displayOnly);
    }

    private String frameSelect(boolean raw,boolean displayOnly,boolean representativesOnly) {
        String displayFilter=" AND (COALESCE(f.detail_rule_version,'')<>'METER_FORCE_V3' OR p.run_id=f.run_id) ";
        displayFilter+=displayOnly ? """
                AND p.system_id=f.system_id AND p.run_id=f.run_id AND p.sample_origin='MEASURED'
                AND p.quality='GOOD' AND p.unit='kg' AND p.actual_value IS NOT NULL AND p.display_value IS NOT NULL
                """ : "";
        if (representativesOnly) displayFilter += " AND p.run_id=f.run_id AND "+representativeSource();
        // 没有独立代表表的旧轮次，速度仍保存在同机、同采样的正式明细中。
        String displayValue=representativesOnly
                ? "JSON_OBJECT('value',COALESCE(rep.display_kg,p.display_value),'speed',COALESCE(rep.speed_mpm,p.speed_mpm))"
                : "p.display_value";
        String representativeJoin=representativesOnly?" LEFT JOIN run_force_representative rep ON rep.source_sample_id=p.id AND rep.run_id=p.run_id ":"";
        String representativeProjection=representativesOnly?"""
                (SELECT JSON_OBJECTAGG(CAST(w.slot_no AS CHAR),JSON_OBJECT('target',rep.representative_height_m,
                       'actual',rep.actual_height_m,'speed',COALESCE(rep.speed_mpm,p.speed_mpm)))
                   FROM component_sample p
                   STRAIGHT_JOIN run_force_representative rep ON rep.source_sample_id=p.id AND rep.run_id=p.run_id
                   STRAIGHT_JOIN power_device w ON w.id=rep.device_id
                  WHERE rep.run_id=f.run_id AND p.source_id=f.source_id AND p.source_session=f.source_session
                    AND p.sample_seq=f.sample_seq)
                """:"NULL";
        return "SELECT " + (raw ? "f.batch_snapshot" : "JSON_REMOVE(f.batch_snapshot,'$.raw')") + """
                , r.force_display_policy,
                (SELECT JSON_OBJECTAGG(CONCAT(p.metric_code,'/',w.runtime_key,'/',IF(p.metric_code='MOTOR_FORCE','',c.runtime_key)),%s)
                   FROM component_sample p STRAIGHT_JOIN device_component c ON c.id=p.component_id STRAIGHT_JOIN power_device w ON w.id=p.device_id %s
                   WHERE p.source_id=f.source_id AND p.source_session=f.source_session AND p.sample_seq=f.sample_seq
                     AND w.runtime_key IS NOT NULL AND (p.metric_code='MOTOR_FORCE' OR c.runtime_key IS NOT NULL)
                     AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') %s), %s, r.record_key
                FROM component_sample f JOIN run_record r ON r.id=f.run_id JOIN data_source d ON d.id=f.source_id
                WHERE f.batch_anchor=1 AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL
                """.formatted(displayValue,representativeJoin,displayFilter,representativeProjection);
    }

    static String representativeSource() {
        return """
                (rep.source_sample_id IS NOT NULL OR (
                    COALESCE(p.detail_rule_version,'') NOT IN ('METER_FORCE_V2','METER_FORCE_V3')
                    AND p.selection_reason='HEIGHT_REPRESENTATIVE' AND p.selected_height_m IS NOT NULL
                    AND NOT EXISTS (SELECT 1 FROM run_force_representative saved WHERE saved.run_id=p.run_id)))
                """;
    }

    private record OverviewChannel(int slot,Representative height,String readingKey,BigDecimal kg,boolean measured) {}

    // Start at the saved children for the requested runs. Each anchor is fetched once per batch.
    private static final String OVERVIEW_FRAMES = """
            SELECT r.record_key,r.force_display_policy,b.channels,
                   JSON_OBJECT('sampleKey',f.batch_snapshot->'$.sampleKey','sequence',f.batch_snapshot->'$.sequence',
                       'sampledAt',f.batch_snapshot->'$.sampledAt','detailPoints',f.batch_snapshot->'$.detailPoints',
                       'sample',JSON_OBJECT('ropes',f.batch_snapshot->'$.sample.ropes','winches',f.batch_snapshot->'$.sample.winches'),
                       'selections',JSON_REMOVE(f.batch_snapshot->'$.selections',
                           '$."1".intervalMeasures','$."1".intervalSpeeds','$."2".intervalMeasures','$."2".intervalSpeeds',
                           '$."3".intervalMeasures','$."3".intervalSpeeds','$."4".intervalMeasures','$."4".intervalSpeeds')) AS chart_frame
            FROM (
                SELECT rep.run_id,p.source_id,p.source_session,p.sample_seq,
                       JSON_ARRAYAGG(JSON_OBJECT('slot',w.slot_no,
                           'height',JSON_OBJECT('target',rep.representative_height_m,'actual',rep.actual_height_m,'speed',COALESCE(rep.speed_mpm,p.speed_mpm)),
                           'readingKey',CONCAT(p.metric_code,'/',w.runtime_key,'/',IF(p.metric_code='MOTOR_FORCE','',c.runtime_key)),
                           'kg',rep.display_kg,'measured',p.sample_origin='MEASURED' AND p.quality='GOOD' AND p.unit='kg'
                                   AND p.actual_value IS NOT NULL AND p.display_value IS NOT NULL)) AS channels
                FROM run_record rr
                JOIN data_source d ON d.id=rr.source_id
                JOIN run_force_representative rep ON rep.run_id=rr.id
                JOIN component_sample p ON p.id=rep.source_sample_id AND p.run_id=rr.id AND p.source_id=d.id
                JOIN power_device w ON w.id=rep.device_id AND ((1 << (w.slot_no-1)) & :mask)<>0
                JOIN device_component c ON c.id=p.component_id
                WHERE rr.record_key IN (:keys) AND d.source_code=:source AND rr.deleted=0 AND rr.voided_at IS NULL AND rr.runtime_pending_owner IS NULL
                GROUP BY rep.run_id,p.source_id,p.source_session,p.sample_seq
            ) b
            JOIN run_record r ON r.id=b.run_id
            JOIN component_sample f ON f.run_id=b.run_id AND f.batch_anchor=1 AND f.sample_seq=b.sample_seq
                  AND f.source_id=b.source_id AND f.source_session=b.source_session
            ORDER BY b.run_id,f.sample_seq,f.id
            """;

    Map<String,List<SavedFrame>> overviewFrames(String source,List<String> keys,int mask,boolean displayOnly) {
        if (keys.isEmpty() || mask==0) return Map.of();
        Map<String,List<SavedFrame>> result=new LinkedHashMap<>();
        db.jdbc.query(OVERVIEW_FRAMES,args("source",source,"keys",keys,"mask",mask),
                (org.springframework.jdbc.core.RowCallbackHandler) row -> {
                    String key=row.getString("record_key");
                    var channels=db.read(row.getString("channels"),OverviewChannel[].class);
                    Map<Integer,Representative> reps=new TreeMap<>();
                    Map<String,StoredForce> display=new HashMap<>();
                    for (var channel:channels) {
                        reps.put(channel.slot(),channel.height());
                        if (channel.readingKey()!=null && (!displayOnly || channel.measured()))
                            display.put(channel.readingKey(),new StoredForce(channel.kg(),channel.height().speed()));
                    }
                    var frame=db.read(row.getString("chart_frame"),SavedFrame.class);
                    boolean actualPolicy=!displayOnly && "ACTUAL".equals(row.getString("force_display_policy"));
                    result.computeIfAbsent(key,k->new ArrayList<>()).add(
                            applyStoredForce(frame,key,actualPolicy,false,displayOnly,reps,display));
                });
        return result;
    }

    List<SavedFrame> representativeFrames(String source,String code,int offset,int limit,int mask,boolean displayOnly) {
        if (mask==0) return List.of();
        return db.jdbc.query(frameSelect(false,displayOnly,true)+"""
                AND d.source_code=:d AND (r.record_key=:k OR r.run_code=:k)
                AND (EXISTS (
                    SELECT 1 FROM run_force_representative rep
                    JOIN component_sample p ON p.id=rep.source_sample_id
                    JOIN power_device w ON w.id=rep.device_id
                    WHERE rep.run_id=f.run_id AND p.source_id=f.source_id
                      AND p.source_session=f.source_session AND p.sample_seq=f.sample_seq
                      AND ((1 << (w.slot_no-1)) & :mask)<>0)
                  OR (COALESCE(f.detail_rule_version,'') NOT IN ('METER_FORCE_V2','METER_FORCE_V3') AND (f.selection_mask & :mask)<>0
                      AND NOT EXISTS (SELECT 1 FROM run_force_representative rep WHERE rep.run_id=f.run_id)))
                ORDER BY f.sample_seq,f.id LIMIT :limit OFFSET :offset
                """,args("d",source,"k",code,"mask",mask,"limit",limit,"offset",offset),(r,n)->frame(r,false,displayOnly,!displayOnly));
    }
    private String upFilter(int mask){
        List<String> parts=new ArrayList<>();for(int i=0;i<31;i++)if((mask&(1<<i))!=0)parts.add("CASE WHEN f.detail_rule_version='METER_FORCE_V3' THEN "
                +"EXISTS (SELECT 1 FROM component_sample part JOIN power_device axis ON axis.id=part.device_id "
                +"WHERE part.source_id=f.source_id AND part.source_session=f.source_session AND part.sample_seq=f.sample_seq "
                +"AND part.run_id=f.run_id AND part.direction='UP' AND axis.slot_no="+(i+1)+") ELSE IF("
                +"COALESCE(JSON_LENGTH(JSON_EXTRACT(f.batch_snapshot,'$.detailPoints')),0)>0,"
                +"JSON_UNQUOTE(JSON_EXTRACT(f.batch_snapshot,'$.detailPoints.\""+(i+1)+"\".motion'))='UP',"
                +"JSON_UNQUOTE(JSON_EXTRACT(f.batch_snapshot,'$.sample.winches["+i+"].direction'))='UP') END");
        return parts.isEmpty()?" AND FALSE":" AND ("+String.join(" OR ",parts)+")";
    }
    List<SavedFrame> frames(String source,String code,int offset,int limit,int mask,boolean up,boolean raw){
        String filter=up?upFilter(mask):mask==0?"":" AND (f.selection_mask & :mask)<>0";
        return db.jdbc.query(frameSelect(raw)+"AND d.source_code=:d AND (r.record_key=:k OR r.run_code=:k)"+filter+" ORDER BY f.sample_seq,f.id LIMIT :limit OFFSET :offset",args("d",source,"k",code,"mask",mask,"limit",limit,"offset",offset),(r,n)->frame(r,raw));
    }
    List<SavedFrame> storedForceFrames(String source,String code,int offset,int limit,int mask,boolean upward) {
        if (mask == 0) return List.of();
        if (!upward) return representativeFrames(source,code,offset,limit,mask,true);
        String selected = upFilter(mask);
        return db.jdbc.query(frameSelect(false,true,false)
                        + "AND d.source_code=:d AND (r.record_key=:k OR r.run_code=:k)" + selected
                        + " ORDER BY f.sample_seq,f.id LIMIT :limit OFFSET :offset",
                args("d",source,"k",code,"mask",mask,"limit",limit,"offset",offset),(r,n)->frame(r,false,true,false));
    }
    Optional<SavedFrame> frame(String source,String code,String key,boolean up){return db.jdbc.query(frameSelect(true)+"AND d.source_code=:d AND (r.record_key=:k OR r.run_code=:k) AND f.sample_key=:key"+(up?upFilter(Integer.MAX_VALUE):""),args("d",source,"k",code,"key",key),(r,n)->frame(r,true)).stream().findFirst();}
    List<SavedFrame> framesByTime(String source,Instant from,Instant to,String result,int offset,int limit){String filter=result==null?"":"COMPLETED".equals(result)?" AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED')":" AND r.result=:result";return db.jdbc.query(frameSelect(true)+"AND d.source_code=:d AND f.sampled_at>=:from AND f.sampled_at<:to"+filter+" ORDER BY f.sampled_at,f.id LIMIT :limit OFFSET :offset",args("d",source,"from",time(from),"to",time(to),"result",result,"offset",offset,"limit",limit),(r,n)->frame(r,true));}
    // 未设置统计起点的旧站点保留中断轮次。顶部归档仍待下行结算，不能提前进入日报。
    private static final String SETTLED=" AND NOT(r.end_reason <=> 'ASCENT_ARCHIVED')"
            +" AND (r.state='INTERRUPTED' OR (r.state='ENDED' AND r.result IS NOT NULL))";
    private static final String FINISHED=" AND r.state='ENDED' AND r.result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED') AND NOT(r.end_reason <=> 'ASCENT_ARCHIVED') AND COALESCE(r.operation_mode,1)=1";
    Stream<SavedFrame> periodFrames(String system,Instant from,Instant to){
        long site=db.siteByKey(system);
        Instant floor=db.statisticsStart(site);
        String condition=floor==null?SETTLED+" AND r.state='ENDED' AND COALESCE(r.operation_mode,1)=1":FINISHED+" AND r.started_at>=:floor";
        var params=args("s",site,"from",time(from),"to",time(to));
        if(floor!=null)params.addValue("floor",time(floor));
        // Keep a single day's rebuild on the date index, even when most archived runs are eligible.
        String dayFrames=frameSelect(false,true).replace("FROM component_sample f JOIN run_record",
                "FROM component_sample f FORCE INDEX (ix_component_period_range) STRAIGHT_JOIN run_record");
        return db.jdbc.queryForStream(dayFrames+"AND f.system_id=:s AND f.sampled_at>=:from AND f.sampled_at<:to "
                +condition+" AND f.sample_origin='MEASURED' AND f.selection_mask<>0 ORDER BY r.id,f.sample_seq",
                params,(r,n)->frame(r,false,true));
    }
    List<Run> periodRuns(String system,Instant from,Instant to,boolean observed){
        long site=db.siteByKey(system);
        Instant floor=db.statisticsStart(site);
        var params=args("s",site,"from",time(from),"to",time(to));
        if(floor!=null)params.addValue("floor",time(floor));
        return query("AND r.system_id=:s AND r.started_at<:to AND "+(observed?"r.observed_through>=:from":"r.started_at>=:from")
                +(floor==null?SETTLED:FINISHED+" AND r.started_at>=:floor"),params,"ORDER BY r.started_at,r.id");
    }
    List<LocalDate> dates(String source,int offset,int limit) {
        return db.jdbc.query("SELECT DISTINCT r.run_date " + VISIBLE_RUN_DATES + " ORDER BY r.run_date DESC LIMIT :limit OFFSET :offset",
                args("d",source,"limit",limit,"offset",offset),(r,n)->r.getObject(1,LocalDate.class));
    }

    boolean hasRunDates(String source, LocalDate first, LocalDate last) {
        return db.id("SELECT COUNT(DISTINCT r.run_date) " + VISIBLE_RUN_DATES + " AND r.run_date IN (:first,:last)",
                args("d",source,"first",first,"last",last)) == (first.equals(last) ? 1 : 2);
    }
    Optional<List<Height>> heights(String source, String code) {
        var snapshots = db.jdbc.queryForList("""
                SELECT r.height_snapshot FROM run_record r JOIN data_source d ON d.id=r.source_id
                WHERE d.source_code=:source AND (r.record_key=:code OR r.run_code=:code)
                  AND r.deleted=0 AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL AND r.runtime_snapshot IS NOT NULL
                  AND r.state='ENDED' AND r.height_snapshot IS NOT NULL
                """, args("source",source,"code",RunHistoryBo.storedRunKey(code)), String.class);
        if (snapshots.isEmpty()) return Optional.empty();
        try {
            return Optional.of(db.mapper.readValue(snapshots.get(0),
                    db.mapper.getTypeFactory().constructCollectionType(List.class,Height.class)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("无法读取本轮高度汇总", invalid);
        }
    }
    void cache(String source,String code,long version,List<Height> values){Run r=run(source,code).orElseThrow();db.jdbc.update("UPDATE run_record SET height_snapshot=:v WHERE record_key=:k AND deleted=0 AND state='ENDED' AND summary_version=:version",args("v",db.json(values),"k",r.recordCode(),"version",version));}
}
