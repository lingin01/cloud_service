package com.company.project.service.cleaning;

import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class EncoderReviewRecoveryTest {
    @Test
    @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void retiredRowsAreIgnoredAndAlarmsWorkWithNoBehaviorTable(@TempDir Path root) throws Exception {
        try (var store=new MeterTestDatabase(root)) {
            store.publish(15020);
            var mapper=new ObjectMapper().findAndRegisterModules();
            var dao=new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(store.dataSource()),mapper,null,
                    "UTC",root.resolve("identity").toString());
            String source=MeterTestDatabase.SOURCE;
            String first="2026-12-04T16:02:43.851138545Z", last="2026-12-04T16:03:23.052389485Z";
            String old="ENC-20261205001-W3-REVIEW", recent="ENC-20261205002-W3-REVIEW";
            for (String key:new String[]{old,recent,"ENC-current"}) {
                var details=new java.util.LinkedHashMap<String,Object>();
                details.put("raw",711454);
                details.put("referenceSlot",1);
                if (key.equals(old)) {
                    details.put("start",first);
                    details.put("lastUnchanged",last);
                }
                var record=Map.of("eventCode",key,"deviceId",source,"sourceKind","ENCODER","winchSlot",3,
                        "sourceKey",key.equals("ENC-current")?"ENCODER/3/OFFLINE":"ENCODER/3/REVIEW",
                        "firstObservedAt",first,"updatedAt",last,"revision",1,"faultDetails",details);
                store.db.update("""
                        INSERT INTO field_behavior_log(system_id,source_id,object_type,object_id,object_name_snapshot,
                            behavior_type,after_state,raw_snapshot,converted_snapshot,occurred_at,config_version_id,
                            dedupe_key,event_snapshot,retention_class)
                        SELECT d.system_id,d.id,'SYSTEM',d.system_id,'fixture','STATE_CHANGE','{}','{}','{}',
                            '2026-12-04 16:02:43',c.id,?,?,'EVIDENCE'
                        FROM data_source d JOIN system_config_version c ON c.system_id=d.system_id
                        WHERE d.source_code=?
                        """,key,mapper.writeValueAsString(record),source);
            }
            assertTrue(dao.activeEvents(source).isEmpty());
            assertTrue(dao.event(source,old).isEmpty());
            assertTrue(dao.event(source,"ENC-current").isEmpty());
            assertEquals(3,store.db.queryForObject("SELECT COUNT(*) FROM field_behavior_log",Integer.class));
            // Only rename the fixture's table in its own temporary schema.
            store.db.execute("RENAME TABLE field_behavior_log TO retired_behavior_fixture");
            var now=Instant.parse(first);
            var alarm=new com.company.project.domain.bo.telemetry.RunHistoryBo.Event(
                    "ALARM-RETIRED",source,null,"FAULT/10","PLC",10,1,"电机","电机使能故障",true,
                    "SERIOUS",now,null,1,null,null);
            var write=new com.company.project.domain.bo.telemetry.RunHistoryBo.Write(
                    "alarm-after-retirement",source,17,now,null,null,null,java.util.List.of(alarm));
            dao.save(write);
            dao.save(write);
            var restarted=new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(store.dataSource()),mapper,null,
                    "UTC",root.resolve("identity").toString());
            assertEquals(1,restarted.activeEvents(source).size());
            assertTrue(restarted.event(source,alarm.eventCode()).orElseThrow().alarm());
            assertTrue(restarted.event(source,old).isEmpty());
            for (Boolean filter:new Boolean[]{Boolean.TRUE,Boolean.FALSE,null}) {
                var page=restarted.events(source,now.minusSeconds(1),now.plusSeconds(1),filter,null,null,0,10);
                assertEquals(Boolean.FALSE.equals(filter)?0:1,page.total());
                assertEquals(page.total(),page.entries().size());
            }
            assertEquals(1,store.db.queryForObject("SELECT COUNT(*) FROM alarm_event WHERE event_code='ALARM-RETIRED'",Integer.class));
        }
    }
}
