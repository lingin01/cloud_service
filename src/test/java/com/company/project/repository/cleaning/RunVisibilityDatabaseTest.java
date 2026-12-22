package com.company.project.repository.cleaning;

import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD", matches=".+")
class RunVisibilityDatabaseTest {
    @Test
    void hiddenRowsDoNotConsumePagesOrExposeDetailAndKeepTheirIdentity(@TempDir Path root) throws Exception {
        try (var mysql = new MeterTestDatabase(root)) {
            var named = new NamedParameterJdbcTemplate(mysql.dataSource());
            var jdbc = named.getJdbcTemplate();
            var db = new SchemaJdbc(named, new ObjectMapper());
            var runs = new RunDataStore(db);
            jdbc.update("INSERT INTO site_system(id,system_code,system_name,runtime_key,enabled,archive_snapshot) VALUES(81,'VIS','VIS','VIS',1,JSON_OBJECT())");
            jdbc.update("INSERT INTO data_source(id,system_id,source_code,source_name,source_kind,protocol,enabled) VALUES(81,81,'vis','vis','PLC','MODBUS_TCP',1)");
            jdbc.update("INSERT INTO user_account(id,username,display_name,role,password_hash,enabled) VALUES(81,'vis','vis','NORMAL','fixture',1)");
            jdbc.update("INSERT INTO system_config_version(id,system_id,version_no,status,config_json,created_by,published_by,published_at) VALUES(81,81,1,'PUBLISHED',JSON_OBJECT(),81,81,UTC_TIMESTAMP(3))");
            for (int day=1;day<=3;day++) {
                var date = LocalDate.of(2026,11,day);
                jdbc.update("""
                        INSERT INTO run_record(id,run_code,run_date,daily_run_seq,system_id,source_id,started_at,ended_at,
                            time_basis,observed_through,state,result,duration_ms,config_version_id,participant_snapshot,
                            runtime_snapshot,rule_version,updated_at,record_key)
                        VALUES(?,?,?,1,81,81,?,?,'ADAPTER_OBSERVED',?,'ENDED','NORMAL_COMPLETED',1000,81,
                            JSON_OBJECT(),JSON_OBJECT(),'test',NOW(),?)
                        """,day+80,"2026110"+day+"001",date,date.atStartOfDay(),date.atStartOfDay().plusSeconds(1),
                        date.atStartOfDay().plusSeconds(1),"vis-"+day);
            }
            jdbc.update("""
                    INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,
                        rule_version,requested_version,computed_version)
                    VALUES(81,'DAY','2026-11-03','2026-11-04',UTC_TIMESTAMP(3),'test',4,4)
                    """);
            jdbc.update("UPDATE run_record SET deleted=1 WHERE id=83");
            assertEquals(1,jdbc.queryForObject("""
                    SELECT COUNT(*) FROM period_run_summary WHERE system_id=81 AND requested_version=5
                      AND computed_version=4 AND actual_height_rebuild_pending=1
                    """,Integer.class));
            jdbc.update("UPDATE run_record SET voided_at=NOW(),voided_by=81,void_reason='fixture' WHERE id=82");
            assertEquals(List.of(LocalDate.of(2026,11,1)),runs.dates("vis",0,1));
            assertTrue(runs.dates("vis",1,1).isEmpty());
            assertTrue(runs.run("vis","vis-3").isEmpty());
            assertTrue(runs.comparisonRun("vis","20261103001").isEmpty());
            assertEquals(83L,db.runId("vis-3"));
            jdbc.update("UPDATE run_record SET deleted=0 WHERE id=83");
            assertEquals(6L,jdbc.queryForObject("SELECT requested_version FROM period_run_summary WHERE system_id=81",Long.class));
            assertEquals(List.of(LocalDate.of(2026,11,3),LocalDate.of(2026,11,1)),runs.dates("vis",0,10));
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM run_record WHERE voided_at IS NOT NULL AND system_id=81",Integer.class));
            jdbc.update("""
                    UPDATE run_record SET run_evidence=JSON_OBJECT('confirmedRunForces',JSON_OBJECT(
                       'policy','STANDARD','fields',JSON_OBJECT('SYSTEM/ROPE_TOTAL',JSON_OBJECT(
                       'minimum',2300,'maximum',2970,'average',2830)))) WHERE id IN (82,83)
                    """);
            jdbc.update("""
                    INSERT INTO run_metric_summary(run_id,scope,scope_id,metric_code,value_basis,aggregation_key,
                       sum_value,expected_count,valid_count,min_value,max_value,min_at,max_at,rule_version,updated_at)
                    VALUES (81,'SYSTEM',81,'ROPE_TOTAL','DISPLAY','RUN_PARTICIPANTS',5600,2,2,2500,3100,NOW(),NOW(),'test',NOW()),
                           (81,'SYSTEM',81,'ROPE_TOTAL','DISPLAY','SAVED_05M_SYNCHRONOUS',900,1,1,900,900,NOW(),NOW(),'test',NOW())
                    """);
            var force=new ForceDataQueries(named,new ObjectMapper());
            var first=force.totals("vis",null,null,List.of(),null,null,0,1);
            assertEquals(2,first.total());
            var confirmed=first.entries().get(0);
            assertEquals("20261103001",confirmed.runNo());
            assertEquals(2830,confirmed.average().intValueExact());
            assertNull(confirmed.maximumHeightM());
            var next=force.totals("vis",null,null,List.of(),null,
                    new ForceDataQueries.Cursor(confirmed.startedAt(),Long.parseLong(confirmed.id())),0,10);
            assertEquals(1,next.entries().size());
            assertEquals(2800,next.entries().get(0).average().intValueExact());
            jdbc.update("UPDATE run_record SET deleted=1 WHERE id=83");
            assertEquals(1,force.totals("vis",null,null,List.of(),null,null,0,10).total());
        }
    }
}
