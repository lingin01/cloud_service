package com.company.project.repository.cleaning;
import com.company.project.infrastructure.logging.MaintenanceLog;

import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.exception.PageApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import static com.company.project.repository.cleaning.SchemaJdbc.*;

/** 只持久化正式告警。非告警事件随原采集检查点提交后输出到现场日志。 */
final class EventDataStore {
    private final SchemaJdbc db;
    EventDataStore(SchemaJdbc db){this.db=db;}
    void save(Event e){
        if (!e.alarm()) {
            SchemaJdbc.afterSuccessfulCommit(() -> MaintenanceLog.fieldEvent(e));
            return;
        }
        long site=db.site(e.deviceId()),source=db.source(e.deviceId());
        db.lockSite(site);
        long object=site;String type="SYSTEM",name="现场控制系统";
        if(e.winchSlot()>0){var rows=db.jdbc.queryForList("SELECT id,device_name FROM power_device WHERE system_id=:s AND slot_no=:slot",args("s",site,"slot",e.winchSlot()));if(!rows.isEmpty()){object=((Number)rows.get(0).get("id")).longValue();type="POWER_DEVICE";name=(String)rows.get(0).get("device_name");}}
        var old=db.jdbc.queryForList("""
                SELECT revision,event_state,event_snapshot FROM alarm_event WHERE system_id=:s AND event_code=:e FOR UPDATE
                """,args("s",site,"e",e.eventCode()));
        if (!old.isEmpty()) {
            var existing=old.get(0);
            if (((Number)existing.get("revision")).longValue()>=e.revision()
                    || "ENDED".equals(existing.get("event_state"))) return;
            Long endedSequence=e.endedAt()==null?null:nextChangeSequence(site);
            String payload=(String)existing.get("event_snapshot");
            var first=payload==null?null:db.read(payload,Event.class);
            var event=first==null?e:e.withTriggerRecord(first.recordCode()).withOpeningFaultDetails(first.openingFaultDetails());
            if (e.ruleSnapshot() != null) {
                db.jdbc.update("""
                        UPDATE alarm_event SET ended_at=:ended,end_snapshot=:end,event_state=:state,
                            severity=:severity,guidance_snapshot=:guidance,revision=:revision,
                            updated_at=:updated,event_snapshot=:snapshot,
                            ended_change_sequence=COALESCE(ended_change_sequence,:endedSequence)
                        WHERE system_id=:site AND event_code=:code
                        """, args("ended",time(e.endedAt()),"end",db.json(e.end()),
                        "state",e.endedAt()==null?"ACTIVE":"ENDED","severity",storedSeverity(e),
                        "guidance",db.json(ruleGuidance(e)),"revision",e.revision(),"updated",time(e.updatedAt()),
                        "snapshot",db.json(event),"endedSequence",endedSequence,"site",site,"code",e.eventCode()));
                return;
            }
            if (first!=null) event=event.withAlarmPresentation(first.content(),first.severity(),first.recordCode());
            db.jdbc.update("""
                    UPDATE alarm_event SET ended_at=:ended,end_snapshot=:end,event_state=:state,
                        revision=:revision,updated_at=:updated,event_snapshot=:snapshot,
                        ended_change_sequence=COALESCE(ended_change_sequence,:endedSequence)
                    WHERE system_id=:site AND event_code=:code
                    """,args("ended",time(e.endedAt()),"end",db.json(e.end()),"state",e.endedAt()==null?"ACTIVE":"ENDED",
                    "revision",e.revision(),"updated",time(e.updatedAt()),"snapshot",db.json(event),
                    "endedSequence",endedSequence,"site",site,"code",e.eventCode()));
            return;
        }
        long openedSequence=nextChangeSequence(site);
        Long endedSequence=e.endedAt()==null?null:nextChangeSequence(site);
        var triggerRun=triggerRun(site,e.recordCode());
        Long run=triggerRun.map(TriggerRun::id).orElse(null);
        String runCode=triggerRun.map(TriggerRun::runCode).orElse(null);
        String rawCode=e.faultCode()==null?e.sourceKey():e.faultCode().toString();
        var rule = e.ruleSnapshot();
        if (rule != null) {
            String objectType = "ROPE".equals(rule.objectType()) ? "TENSION_SENSOR" : rule.objectType();
            db.jdbc.update("""
                    INSERT INTO alarm_event(event_code,system_id,source_id,object_type,object_id,object_name_snapshot,
                        rule_id,rule_version,fault_code,severity,title,occurred_at,ended_at,time_basis,event_state,
                        run_id_at_trigger,trigger_snapshot,end_snapshot,guidance_snapshot,revision,updated_at,event_snapshot,
                        linked_run_keys,run_code,opened_change_sequence,ended_change_sequence)
                    VALUES(:code,:site,:source,:type,:object,:name,NULL,:version,:fault,:severity,:title,:occurred,
                        :ended,'ADAPTER_OBSERVED',:state,:run,:trigger,:end,:guidance,:revision,:updated,:snapshot,
                        :links,:runCode,:openedSequence,:endedSequence)
                    """, args("code",e.eventCode(),"site",site,"source",source,"type",objectType,
                    "object",Long.valueOf(rule.targetId()),"name",rule.objectName(),"version",rule.ruleVersion(),
                    "fault",rawCode,"severity",storedSeverity(e),"title",e.content(),"occurred",time(e.firstObservedAt()),
                    "ended",time(e.endedAt()),"state",e.endedAt()==null?"ACTIVE":"ENDED","run",run,
                    "trigger",db.json(row("telemetry",e.trigger(),"codePointId",rule.codePointId(),
                            "triggerPointId",rule.triggerPointId(),"triggerValue",rule.triggerValue())),
                    "end",db.json(e.end()),"guidance",db.json(ruleGuidance(e)),"revision",e.revision(),
                    "updated",time(e.updatedAt()),"snapshot",db.json(e),
                    "links",db.json(e.recordCode()==null?List.of():List.of(e.recordCode())),
                    "runCode",runCode,"openedSequence",openedSequence,"endedSequence",endedSequence));
            return;
        }
        var triggerConfig=db.jdbc.query("""
                SELECT id,version_no,config_json FROM system_config_version
                WHERE system_id=:s AND status='PUBLISHED' AND published_at<=:at
                ORDER BY published_at DESC,version_no DESC LIMIT 1
                """,args("s",site,"at",time(e.firstObservedAt())),
                (r,i)->new Version(r.getLong(1),r.getLong(2),db.map(r.getString(3)))).stream().findFirst();
        var entry=triggerConfig.map(v->AlarmRuleStore.definitions(v.config()).get(AlarmRuleStore.ruleKey(rawCode))).orElse(null);
        var guidance=new LinkedHashMap<String,Object>();
        String title=e.content(),level=e.severity();
        long version=triggerConfig.map(Version::number).orElse(1L);
        Long ruleId=null;
        if (entry instanceof Map<?,?> configured) {
            if (!Boolean.FALSE.equals(configured.get("enabled"))) {
                configured.forEach((key,value)->guidance.put(key.toString(),value));
                if (configured.get("title") instanceof String value && !value.isBlank()) title=value;
                if ("SERIOUS".equals(configured.get("severity"))) level="SERIOUS";
                else if (Set.of("NOTICE","NORMAL").contains(Objects.toString(configured.get("severity"),""))) level="NORMAL";
            }
        } else {
            var legacy=db.jdbc.queryForList("""
                    SELECT id,version,guidance_steps,contact_name,contact_phone,JSON_EXTRACT(trigger_condition,'$.popup') popup
                    FROM alarm_definition WHERE system_id=:s AND rule_code=:r AND enabled=1 AND updated_at<=:at
                    ORDER BY version DESC,id DESC LIMIT 1
                    """,args("s",site,"r",AlarmRuleStore.ruleKey(rawCode),"at",time(e.firstObservedAt())));
            if (!legacy.isEmpty()) {
                var snapshot=legacy.get(0);
                ruleId=((Number)snapshot.get("id")).longValue();
                version=((Number)snapshot.get("version")).longValue();
                guidance.putAll(snapshot);
                if (snapshot.get("popup") instanceof String json) guidance.put("popup",db.map(json));
                if (snapshot.get("guidance_steps") instanceof String json)
                    guidance.put("guidance_steps",db.read(json,com.fasterxml.jackson.databind.JsonNode.class));
            }
        }
        triggerConfig.ifPresent(v->guidance.put("configurationVersionId",v.id()));
        Event event=e.withAlarmPresentation(title,level,e.recordCode());
        db.put("alarm_event",row("event_code",e.eventCode(),"system_id",site,"source_id",source,"object_type",type,
                "object_id",object,"object_name_snapshot",name,"rule_id",ruleId,"rule_version",version,"fault_code",rawCode,
                "severity","SERIOUS".equals(level)?"SERIOUS":"NOTICE","title",title,"occurred_at",time(e.firstObservedAt()),
                "ended_at",time(e.endedAt()),"time_basis","ADAPTER_OBSERVED","event_state",e.endedAt()==null?"ACTIVE":"ENDED",
                "run_id_at_trigger",run,"trigger_snapshot",db.json(e.trigger()==null?Map.of():e.trigger()),
                "end_snapshot",db.json(e.end()),"guidance_snapshot",db.json(guidance),"revision",e.revision(),
                "updated_at",time(e.updatedAt()),"event_snapshot",db.json(event),"run_code",runCode,
                "opened_change_sequence",openedSequence,"ended_change_sequence",endedSequence,
                "linked_run_keys",db.json(e.recordCode()==null?List.of():List.of(e.recordCode()))),"event_code");
    }
    private static String storedSeverity(Event event) {
        return "SERIOUS".equals(event.severity()) ? "SERIOUS" : "NOTICE";
    }

    private static Map<String,Object> ruleGuidance(Event event) {
        var rule = event.ruleSnapshot();
        return row("sourceId",rule.sourceId(),"codePointId",rule.codePointId(),"ruleVersion",rule.ruleVersion(),
                "mappingVersion",rule.mappingVersion(),
                "scenarioId",rule.scenarioId(),"reminderPhase",rule.reminderPhase(),
                "objectType",rule.objectType(),"objectCode",rule.objectCode(),"objectName",rule.objectName(),
                "detailPointId",rule.detailPointId(),"detailLabel",rule.detailLabel(),"faultDetails",event.faultDetails(),
                "displayMode",rule.displayMode(),"dismissAfterMs",rule.dismissAfterMs(),"guidance_steps",rule.steps(),
                "contact_name",rule.contactName(),"contact_phone",rule.contactPhone());
    }
    private record Version(long id,long number,Map<String,Object> config) {}
    private record TriggerRun(long id,String runCode) {}
    // 隐藏轮次时保留告警事实与原关联，只在读出时屏蔽跳转编号。
    private static final String VISIBLE_ALARM_CODE = """
            CASE WHEN e.run_code IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM run_record hidden WHERE hidden.system_id=e.system_id
                  AND hidden.run_code=e.run_code AND hidden.deleted=1
            ) THEN e.run_code END
            """;
    private static final String CONFIRMED_RUN =
            "runtime_pending_owner IS NULL AND deleted=0 AND voided_at IS NULL AND state='ENDED' AND COALESCE(operation_mode,1)=1";
    private Optional<TriggerRun> triggerRun(long site,String recordKey) {
        if (recordKey==null) return Optional.empty();
        return db.jdbc.query("""
                SELECT id,CASE WHEN %s THEN run_code END FROM run_record
                WHERE system_id=:site AND record_key=:key FOR UPDATE
                """.formatted(CONFIRMED_RUN),
                args("site",site,"key",recordKey),(r,i)->new TriggerRun(r.getLong(1),r.getString(2)))
                .stream().findFirst();
    }
    /** Callers hold the system lock while confirming the run and assigning its public code. */
    void linkConfirmedRun(long site,String recordKey) {
        var run=triggerRun(site,recordKey).filter(r->r.runCode()!=null);
        if (run.isEmpty()) return;
        db.jdbc.update("""
                UPDATE alarm_event SET run_code=:code,run_id_at_trigger=COALESCE(run_id_at_trigger,:run)
                WHERE system_id=:site AND run_code IS NULL
                  AND JSON_UNQUOTE(JSON_EXTRACT(event_snapshot,'$.recordCode'))=:key
                """,args("site",site,"key",recordKey,"code",run.get().runCode(),"run",run.get().id()));
    }
    private long nextChangeSequence(long site) {
        var p=args("site",site);
        db.jdbc.update("UPDATE site_system SET alarm_change_sequence=alarm_change_sequence+1 WHERE id=:site",p);
        return db.id("SELECT alarm_change_sequence FROM site_system WHERE id=:site FOR UPDATE",p);
    }
    private long highWater(long site) {
        return db.id("SELECT alarm_change_sequence FROM site_system WHERE id=:site",args("site",site));
    }
    AlarmSnapshot snapshot(String source) {
        long site=db.site(source);
        return new AlarmSnapshot(systemActiveAlarms(site),highWater(site));
    }
    AlarmChanges changes(String source,long after,Long upperBound,int limit) {
        long site=db.site(source), latest=highWater(site);
        long highWater=upperBound==null?latest:upperBound;
        if (after<0 || highWater<after || highWater>latest)
            throw new PageApiException(409,"ALARM_CURSOR_INVALID","告警增量游标已失效，请重新加载活动告警。");
        var changes=db.jdbc.query("""
                SELECT event_snapshot,%s AS run_code,change_id,kind FROM (
                    (SELECT id,opened_change_sequence change_id,'OPENED' kind FROM alarm_event
                      WHERE system_id=:site AND opened_change_sequence>:after AND opened_change_sequence<=:highWater
                      ORDER BY opened_change_sequence LIMIT :limit)
                    UNION ALL
                    (SELECT id,ended_change_sequence change_id,'ENDED' kind FROM alarm_event
                      WHERE system_id=:site AND ended_change_sequence>:after AND ended_change_sequence<=:highWater
                      ORDER BY ended_change_sequence LIMIT :limit)
                ) changes JOIN alarm_event e ON e.id=changes.id
                ORDER BY change_id LIMIT :limit
                """.formatted(VISIBLE_ALARM_CODE),args("site",site,"after",after,"highWater",highWater,"limit",limit),(r,i)->{
                    var event=readEvent(r,i);
                    String kind=r.getString("kind");
                    return new AlarmChange(r.getLong("change_id"),kind,"OPENED".equals(kind)?event.openedForFeed():event);
                });
        return new AlarmChanges(changes,highWater);
    }
    private Event readEvent(ResultSet row,int ignored) throws SQLException {
        return db.read(row.getString(1),Event.class).withRunCode(row.getString(2));
    }
    private static final String HISTORY_COLUMNS = "SELECT e.event_snapshot,e.run_code";
    private static final String ALARM_ROWS = """
            (SELECT system_id,source_id,event_code code,occurred_at at_time,ended_at,event_snapshot,
                    %s AS run_code FROM alarm_event e) e
            """.formatted(VISIBLE_ALARM_CODE);
    Page<Event> page(String source,Instant from,Instant to,Boolean alarm,Integer slot,String run,String direction,Set<String> levels,int offset,int limit,boolean byEnd){
        return page(source,from,to,alarm,slot,run,direction,levels,offset,limit,byEnd,null);
    }
    Page<Event> page(String source,Instant from,Instant to,Boolean alarm,Integer slot,String run,String direction,
                     Set<String> levels,int offset,int limit,boolean byEnd,String beforeEventCode) {
        if (Boolean.FALSE.equals(alarm)) return new Page<>(List.of(),0);
        long site=db.site(source);
        boolean bySource = alarm == null && run == null;
        String scope = bySource ? "e.system_id=:site AND e.source_id=:source" : "e.system_id=:site";
        String where=" FROM "+ALARM_ROWS+" WHERE "+scope+" AND e.event_snapshot IS NOT NULL AND e."
                +(byEnd?"ended_at":"at_time")+">=:from AND e."+(byEnd?"ended_at":"at_time")+"<:to";
        var p=args("site",site,"from",time(from),"to",time(to),"slot",slot,"run",run,
                "direction",direction,"levels",levels,"limit",limit,"offset",offset);
        if (bySource) p.addValue("source",db.source(source));
        if (slot!=null) where+=" AND JSON_EXTRACT(e.event_snapshot,'$.winchSlot')=:slot";
        if (run!=null) where+=" AND e.run_code=(SELECT run_code FROM run_record"
                +" WHERE system_id=:site AND (record_key=:run OR run_code=:run) AND "+CONFIRMED_RUN
                +" ORDER BY record_key=:run DESC LIMIT 1)";
        if(direction!=null)where+=" AND JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.trigger.status.direction'))=:direction";
        if(levels!=null){if(levels.isEmpty())return new Page<>(List.of(),0);where+=" AND JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.severity')) IN (:levels)";}
        if (beforeEventCode!=null) {
            p.addValue("before",beforeEventCode);
            where+="""
                     AND EXISTS (SELECT 1 FROM alarm_event anchor
                       WHERE anchor.event_code=:before AND anchor.system_id=e.system_id
                         AND (e.at_time<anchor.occurred_at OR (e.at_time=anchor.occurred_at AND e.code>anchor.event_code)))
                    """;
        }
        return new Page<>(db.jdbc.query(HISTORY_COLUMNS+where+" ORDER BY e."+(byEnd?"ended_at":"at_time")+" DESC,e.code LIMIT :limit OFFSET :offset",p,this::readEvent),db.id("SELECT COUNT(*)"+where,p));
    }
    List<Event> active(String source) {
        return db.jdbc.query("SELECT event_snapshot,"+VISIBLE_ALARM_CODE+"""
                 FROM alarm_event e
                 WHERE e.system_id=:site AND e.source_id=:source AND e.event_state='ACTIVE'
                   AND e.ended_at IS NULL AND e.event_snapshot IS NOT NULL
                """,args("site",db.site(source),"source",db.source(source)),this::readEvent);
    }
    List<Event> systemActiveAlarms(String source) {
        return systemActiveAlarms(db.site(source));
    }
    private List<Event> systemActiveAlarms(long site) {
        return db.jdbc.query("""
                SELECT event_snapshot,%s AS run_code FROM alarm_event e
                WHERE system_id=:site AND event_state='ACTIVE' AND event_snapshot IS NOT NULL
                ORDER BY occurred_at DESC,event_code
                """.formatted(VISIBLE_ALARM_CODE),args("site",site),this::readEvent);
    }
    Optional<Event> event(String source,String code){
        return db.jdbc.query("SELECT event_snapshot,"+VISIBLE_ALARM_CODE+"""
                 FROM alarm_event e
                 WHERE e.system_id=:site AND e.event_code=:code AND e.event_snapshot IS NOT NULL
                """,args("site",db.site(source),"code",code),this::readEvent).stream().findFirst();
    }
}
