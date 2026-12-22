package com.company.project.service.cleaning;

import com.company.project.config.PageAccessProperties;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.*;
import java.math.BigDecimal;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.repository.cleaning.*;
import com.company.project.repository.cleaning.AlarmRuleStore.Draft;
import com.company.project.repository.cleaning.AlarmRuleStore.Publication;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasIsolatedDatabase")
class RuntimePlan08DatabaseTest {
    @TempDir Path temporary;
    @Configuration @EnableTransactionManagement static class Transactions {}

    static boolean hasIsolatedDatabase() {
        String url=System.getProperty("plan08.jdbc");
        return url==null ? !System.getenv().getOrDefault("METER_IT_MYSQLD","").isBlank()
                : url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/plan08_test[?].*");
    }

    @Test void checksRunVisibilityAndAlarmPublicationOnMySql() throws Exception {
        if (System.getProperty("plan08.jdbc")==null) {
            try(var mysql=new MeterTestDatabase(temporary,"plan08_test")) {
                mysql.installDetailSchema();
                verifyDatabase(mysql.dataSource(),temporary.resolve("mysql").toRealPath(),false);
            }
        } else {
            Path expected=Path.of(System.getProperty("plan08.datadir")).toRealPath();
            assertTrue(expected.startsWith(Path.of("target").toRealPath()));
            verifyDatabase(new DriverManagerDataSource(System.getProperty("plan08.jdbc"),"root",""),expected,false);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void sameCheckpointReplayMustRestorePendingRunAfterOwnerExit() throws Exception {
        try(var mysql=new MeterTestDatabase(temporary,"plan08_test")) {
            mysql.installDetailSchema();
            verifyDatabase(mysql.dataSource(),temporary.resolve("mysql").toRealPath(),true);
        }
    }

    private void verifyDatabase(DriverManagerDataSource ds,Path expected,boolean legacyReplay) throws Exception {
        var jdbc=new JdbcTemplate(ds);
        assertEquals("plan08_test",jdbc.queryForObject("SELECT DATABASE()",String.class));
        assertEquals(expected,Path.of(jdbc.queryForObject("SELECT @@datadir",String.class)).toRealPath());
        jdbc.update("INSERT INTO user_account(username,display_name,role,password_hash) VALUES('plan08','test','SUPER','unused')");
        jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES('S08','test','S08',1)");
        jdbc.update("""
                INSERT INTO data_source(system_id,source_code,source_name,source_kind,protocol,enabled)
                SELECT id,'P08','test','PLC','MODBUS_TCP',1 FROM site_system WHERE system_code='S08'
                """);
        jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,published_by,published_at)
                SELECT id,1,'PUBLISHED',JSON_OBJECT(),1,1,'2026-01-01' FROM site_system WHERE system_code='S08'
                """);
        var mapper=new ObjectMapper().findAndRegisterModules();
        var mapping=MeterTestDatabase.mapping(502);
        mapping.setId("P08");
        MeterTestDatabase.point(mapping,"fault",1,3,null,PlcAccessProperties.DataType.BOOLEAN)
                .setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        MeterTestDatabase.point(mapping,"faultCode",1,3,null,PlcAccessProperties.DataType.INT16)
                .setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        MeterTestDatabase.createDevices(jdbc,1);
        jdbc.update("UPDATE system_config_version SET config_json=? WHERE system_id=1 AND version_no=1",
                mapper.writeValueAsString(MeterTestDatabase.configuration(1,mapping)));
        var named=new NamedParameterJdbcTemplate(jdbc);
        try (var context=new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class);
            context.registerBean(PlatformTransactionManager.class,()->new DataSourceTransactionManager(ds));
            context.registerBean(RuntimeHistoryDao.class,()->new JdbcRuntimeHistoryDao(named,mapper,new PageAccessProperties(),
                    "UTC",temporary.resolve("identity").toString()));
            context.registerBean(AlarmRuleStore.class,()->new AlarmRuleStore(named,mapper));
            context.refresh();
            var dao=context.getBean(RuntimeHistoryDao.class);
            var rules=context.getBean(AlarmRuleStore.class);
            dao.prepare();
            Instant at=Instant.parse("2026-11-18T02:00:00Z");
            var failed=run("RUN-ROLLBACK",1,at);
            var sampleRaw=RunHistoryTrackerTest.raw(1,true,0,0,0,"1",2,0);
            var bad=new SavedFrame("invalid","unknown-run",1,at,Map.of(),sampleRaw,
                    new CleaningDeviceConverter().toRealtime(sampleRaw,null));
            assertThrows(RuntimeException.class,()->dao.stageFinishedRun(new Write("rollback","P08",1,at,null,failed,bad,List.of())));
            assertEquals(0L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE record_key='RUN-ROLLBACK'"));

            var confirmed=write("RUN-CONFIRMED",1,at);
            dao.stageFinishedRun(confirmed);
            assertTrue(dao.run("P08","RUN-CONFIRMED").isEmpty());
            dao.confirmFinishedRun(confirmed);
            dao.confirmFinishedRun(confirmed);
            assertTrue(dao.run("P08","RUN-CONFIRMED").isPresent());

            var pending=write("RUN-PENDING",2,at.plusSeconds(400));
            dao.stageFinishedRun(pending);
            dao.cleanupUnconfirmedRuns();
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE record_key='RUN-PENDING'"));
            assertTrue(dao.run("P08","RUN-PENDING").isEmpty());
            if (legacyReplay) {
                String owner=jdbc.queryForObject("SELECT runtime_pending_owner FROM run_record WHERE record_key='RUN-PENDING'",String.class);
                var fields=owner.split("/");
                String exited=fields[0]+"/"+fields[1]+"/"+(Long.parseLong(fields[2])-1000)+"/"+fields[3];
                // 现场 22 版只回收已退出实例的未确认轮。模拟持有者退出时，列和证据必须指向同一实例。
                jdbc.update("UPDATE run_record SET runtime_pending_owner=?,run_evidence=JSON_SET(run_evidence,'$.pendingRuntimeOwner',?) WHERE record_key='RUN-PENDING'",exited,exited);
                assertThrows(IllegalStateException.class,()->dao.confirmFinishedRun(pending));
                dao.cleanupUnconfirmedRuns();dao.cleanupUnconfirmedRuns();
                assertEquals(0L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE record_key='RUN-PENDING'"));
                assertTrue(dao.run("P08","RUN-PENDING").isEmpty());
                assertThrows(IllegalStateException.class,()->dao.confirmFinishedRun(pending));
                // 同一批次的写入进度仍存在。保留恢复要求，不能把当前未恢复的结果当作成功。
                assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM ingestion_checkpoint WHERE last_committed_sequence=2"));
                dao.stageFinishedRun(pending);
                assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE record_key='RUN-PENDING'"),
                        "同一会话重放后，应恢复刚回收的待确认记录");
                dao.confirmFinishedRun(pending);
                dao.confirmFinishedRun(pending);
                assertTrue(dao.run("P08","RUN-PENDING").isPresent());
                assertTrue(dao.run("P08","RUN-CONFIRMED").isPresent());
                return;
            }
            dao.confirmFinishedRun(pending);
            dao.confirmFinishedRun(pending);
            assertTrue(dao.run("P08","RUN-PENDING").isPresent());
            assertTrue(dao.run("P08","RUN-CONFIRMED").isPresent());
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM ingestion_checkpoint WHERE last_committed_sequence=2"));
            var next=write("RUN-NEXT",3,at.plusSeconds(800));
            dao.stageFinishedRun(next);dao.confirmFinishedRun(next);
            assertTrue(dao.run("P08","RUN-NEXT").orElseThrow().runNo().endsWith("003"));

            // 当前独立明细入口在同一事务内完成写入，重复交付只保留一条已确认记录。
            var atV3=at.plusSeconds(1200);
            var v3=new Run("RUN-INDEPENDENT","P08",atV3,atV3.plusSeconds(200),atV3.plusSeconds(200),
                    "ENDED","NORMAL_COMPLETED","TRAVEL_COMPLETED",false,false,4L,Map.of(),Map.of(),
                    java.util.Set.of(),Map.of("operationMode",1,"detailRuleVersion",
                            com.company.project.domain.bo.telemetry.RunHistoryBo.INDEPENDENT_DETAIL_RULE));
            var independent=new Write("test-session","P08",4L,v3.endedAt(),null,v3,null,List.of());
            assertTrue(independent.detailWork());
            dao.commitDetailWrite(independent);
            dao.cleanupUnconfirmedRuns();
            dao.commitDetailWrite(independent);
            assertTrue(dao.run("P08","RUN-INDEPENDENT").isPresent());
            assertEquals(1L,count(jdbc,"SELECT COUNT(*) FROM run_record WHERE record_key='RUN-INDEPENDENT' AND runtime_pending_owner IS NULL"));

            var firstRequest=publication(1,"old","旧标题","NOTICE","001-88 转 1");
            var rejected=assertThrows(com.company.project.domain.exception.PageApiException.class,
                    ()->rules.publish("P08","plan08",firstRequest));
            assertTrue(rejected.getMessage().contains("停发"),rejected.getMessage());
            // 仅在临时库提供停发回执，发布涉及触发条件的变更必须核验回执。
            jdbc.update("""
                    INSERT INTO operation_record(operation_code,system_id,source_id,origin,operation_type,operator_user_id,
                        operator_name_snapshot,target_type,target_id,request_id,request_hash,requested_value,before_value,
                        after_value,requested_at,confirmed_at,status,execution_state,result_code,updated_at)
                    VALUES('plan08-stop',1,1,'ADMIN','PLC_COMMUNICATION_MAINTENANCE',1,'plan08','SOURCE',1,'stop',
                        REPEAT('a',64),JSON_OBJECT('action','STOP'),JSON_OBJECT('state','RUNNING'),JSON_OBJECT('state','STOPPED'),
                        NOW(3),NOW(3),'CONFIRMED','NOT_APPLICABLE','STOPPED',NOW(3))
                    """);
            var first=rules.publish("P08","plan08",firstRequest);
            assertEquals(first.version(),rules.publish("P08","plan08",firstRequest).version());
            var events=new java.util.HashMap<String,Event>();
            var old=saveAlarm(dao,first,mapping,events,true,1);
            var second=rules.publish("P08","plan08",publication(first.version(),"new","新标题","SERIOUS","02-99"));
            assertThrows(com.company.project.domain.exception.PageApiException.class,
                    ()->rules.publish("P08","plan08",publication(first.version(),"stale","过期版本","NOTICE","02-99")));
            assertEquals(old,saveAlarm(dao,second,mapping,events,false,2));
            events.clear();
            var fresh=saveAlarm(dao,second,mapping,events,true,3);
            var previous=dao.event("P08",old).orElseThrow();
            var current=dao.event("P08",fresh).orElseThrow();
            assertNotNull(previous.endedAt());
            assertNull(current.endedAt());
            assertEquals("旧标题",previous.content());
            assertEquals("NORMAL",previous.severity());
            assertEquals("新标题",current.content());
            assertEquals("SERIOUS",current.severity());
            assertEquals(first.version(),previous.ruleSnapshot().ruleVersion());
            assertEquals(second.version(),current.ruleSnapshot().ruleVersion());
            assertEquals("001-88 转 1",previous.ruleSnapshot().contactPhone());
            assertEquals("02-99",current.ruleSnapshot().contactPhone());
            assertEquals(2L,count(jdbc,"SELECT COUNT(*) FROM operation_record WHERE operation_type='ALARM_RULE_PUBLISH' AND request_id IS NOT NULL AND request_hash IS NOT NULL"));
        }
    }

    private static Publication publication(long version,String id,String title,String severity,String phone) {
        var scenario=new AlarmRules.Scenario("motor",new AlarmRules.Trigger("fault-1",1,false),
                new AlarmRules.ClearWhen("POINT_EQUALS","fault-1",0),severity,"UNTIL_CLEAR",null);
        var draft=new Draft("41","POWER_DEVICE",title,severity,"值班人员",phone,List.of("检查现场","联系维护"),true,
                null,"1","faultCode-1","2",null,Map.of(),List.of(scenario),1L,null);
        return new Publication(version,null,"plan08-"+id,draft,null,false);
    }

    private static long count(JdbcTemplate jdbc,String sql) { return jdbc.queryForObject(sql,Long.class); }

    private static String saveAlarm(RuntimeHistoryDao dao,AlarmRuleStore.Rules published,
                                    PlcAccessProperties.Device mapping,Map<String,Event> events,boolean active,long seq) {
        var rule=published.entries().get(0).rule();
        var target=new AlarmRules.Target("W2","动力设备2","W2","动力设备2",2);
        var effective=new AlarmRules.Effective(1,"S08",published.version(),List.of(rule),true,1L,Map.of(rule.key(),target));
        var at=Instant.parse("2026-11-18T03:00:00Z").plusSeconds(seq);
        var points=new java.util.ArrayList<PlcDeviceSnapshotBo.Point>();
        for(String field:List.of("fault","faultCode")) {
            var value=BigDecimal.valueOf(!active?0:field.equals("fault")?1:41);
            points.add(new PlcDeviceSnapshotBo.Point(field+"-1",field,1,null,null,null,null,BigDecimal.ONE,value,true,value,at));
        }
        var batch=new PlcAcquisition(PlcAcquisition.Group.ALARM,"alarm-test",1L,null,
                java.util.Set.of(PlcReadGroup.FAULT_STATUS),null,1L);
        var raw=new PlcDeviceSnapshotBo("P08",true,seq,at,points,false,null,batch);
        var observed=new ConfiguredAlarmEvaluator.Observation(raw,new CleaningDeviceConverter().toRealtime(raw,null,mapping),
                mapping,null,false,false);
        assertTrue(ConfiguredAlarmEvaluator.advance(events,effective,observed,null));
        assertEquals(1,events.size());
        var event=events.values().iterator().next();
        dao.save(new Write("alarm-test","P08",seq,at,null,null,null,List.of(event)));
        return event.eventCode();
    }

    private static Write write(String key,long seq,Instant at) {
        var run=run(key,seq,at);
        return new Write("test-session","P08",seq,run.endedAt(),null,run,null,List.of());
    }

    private static Run run(String key,long seq,Instant at) {
        var end=at.plusSeconds(200);
        return new Run(key,"P08",at,end,end,"ENDED","NORMAL_COMPLETED","TRAVEL_COMPLETED",
                false,false,seq,Map.of(),Map.of(),java.util.Set.of(),Map.of("operationMode",1));
    }
}
