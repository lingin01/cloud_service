package com.company.project.repository.cleaning;

import com.company.project.config.PageAccessProperties;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.service.cleaning.HistoricalRunReplayTest;
import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class HistoricalRunRecoveryTest {
    @TempDir Path directory;

    @Test
    @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void correctsUnassignedDetailsAndRecoversAndRollsBackTheSameRun() throws Exception {
        try (var mysql=new MeterTestDatabase(directory)) {
            var jdbc=new JdbcTemplate(mysql.dataSource());
            var named=new NamedParameterJdbcTemplate(jdbc);
            var mapper=new ObjectMapper().findAndRegisterModules().disable(
                    com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
            var dates=Files.readString(Path.of("docs/database/migrations/V20261125__force_collection_days.sql"));
            jdbc.execute(dates.substring(0,dates.indexOf("-- Direct SQL maintenance")));
            jdbc.execute(Files.readString(Path.of("docs/database/migrations/V20261127_03__allow_manual_detail_missing_speed.sql")));
            jdbc.execute(Files.readString(Path.of("docs/database/migrations/V20261128__confirmed_motion_stop.sql")));
            var target=HistoricalRunReplayTest.mapping();
            var original=HistoricalRunReplayTest.mapping();
            original.setConfigurationVersion(9L);
            original.setVerifiedLowestEncoderCounts(new TreeMap<>(HistoricalLowestAnchorTest.OLD));
            seed(jdbc,mapper,original,target);
            var history=HistoricalRunReplayTest.travel().stream().map(HistoricalRunRecoveryTest::withForcePoints).toList();
            var tx=new TransactionTemplate(new DataSourceTransactionManager(mysql.dataSource()));
            var dao=new JdbcRuntimeHistoryDao(named,mapper,new PageAccessProperties(),"UTC",directory.toString());
            for (var raw:history.subList(1,13)) {
                var frame=sample(raw,original);
                tx.executeWithoutResult(status->dao.saveIndependentMeasurement(new Write("fixture",raw.deviceId(),
                        raw.sequence(),raw.sampledAt(),null,null,null,List.of(),null,null,false,List.of(frame))));
            }
            var oldIds=jdbc.queryForList("SELECT id FROM component_sample ORDER BY id",Long.class);
            assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM device_force_total WHERE quality='GOOD' AND actual_kg IS NOT NULL",Integer.class)>0);
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM device_force_total WHERE quality='MISSING' AND actual_kg IS NOT NULL",Integer.class));
            int oldReports=count(jdbc,"operation_record");
            var db=new SchemaJdbc(named,mapper);
            var heights=new HistoricalHeightStore(db,tx,com.company.project.service.cleaning.HistoricalReplayRules.heights());
            var runs=new HistoricalRunRecovery(db,heights,tx);
            var start=HistoricalRunReplayTest.START;
            var scope=new HistoricalHeightBackfill.Scope("meter_e2e",1L,1L,9L,14L,start.minusSeconds(1),
                    start.plusSeconds(60),Set.of(1,2,3,4),Map.of(),false,HistoricalHeightEvidence.Rule.VERIFIED_LOWEST_100);
            var report=tx.execute(status->heights.plan(scope));
            assertEquals(12,report.plannedCorrectedFrames());
            assertTrue(report.plannedTotalRows()>0);
            assertEquals(oldReports,count(jdbc,"operation_record"));
            var path=directory.resolve("height-plan.json");
            String hash=HistoricalHeightFiles.write(path,mapper,report);
            heights.execute(report,path,hash,false);
            heights.execute(report,path,hash,false);
            assertEquals(12,count(jdbc,"operation_record")-oldReports);

            var recovery=tx.execute(status->runs.plan(new HistoricalRunRecovery.Request(scope,List.of(history))));
            assertEquals("READY",recovery.units().get(0).reason());
            assertEquals(0,count(jdbc,"run_record"));
            String recoveryHash=HistoricalHeightFiles.write(directory.resolve("round-plan.json"),mapper,recovery);
            runs.execute(recovery,recoveryHash,false,directory);
            runs.execute(recovery,recoveryHash,false,directory);
            assertEquals(1,count(jdbc,"run_record"));
            assertEquals(1,count(jdbc,"system_work_settlement"));
            assertTrue(count(jdbc,"run_force_representative")>0);
            assertTrue(oldIds.containsAll(jdbc.queryForList("SELECT source_sample_id FROM run_force_representative",Long.class)));

            jdbc.update("UPDATE run_record SET run_evidence=JSON_SET(run_evidence,'$.fixtureLaterUpdate',true)");
            assertThrows(IllegalStateException.class,()->runs.execute(recovery,recoveryHash,true,directory));
            assertEquals(1,count(jdbc,"run_record"));
            jdbc.update("UPDATE run_record SET run_evidence=JSON_REMOVE(run_evidence,'$.fixtureLaterUpdate')");
            runs.execute(recovery,recoveryHash,true,directory);
            runs.execute(recovery,recoveryHash,true,directory);
            assertEquals(0,count(jdbc,"run_record"));
            assertEquals(0,count(jdbc,"system_work_settlement"));
            assertEquals(oldIds,jdbc.queryForList("SELECT id FROM component_sample WHERE run_id IS NULL ORDER BY id",Long.class));
            heights.execute(report,path,hash,true);
            assertEquals(oldIds,jdbc.queryForList("SELECT id FROM component_sample WHERE run_id IS NULL ORDER BY id",Long.class));

            var proven=recovery.units().get(0).run();
            var interrupted=new Run("fixture-interrupted",proven.deviceId(),proven.startedAt(),null,
                    proven.startedAt().plusSeconds(5),"INTERRUPTED",null,"MOTION_DATA_GAP",false,false,13,
                    Map.of(),Map.of(),Set.of(),proven.configuration());
            var write=new Write("fixture-interrupted",proven.deviceId(),13,proven.startedAt().plusSeconds(20),null,
                    interrupted,null,List.of());
            tx.executeWithoutResult(status->dao.commitDetailWrite(write));
            tx.executeWithoutResult(status->dao.commitDetailWrite(write));
            assertEquals(1,count(jdbc,"run_record"));
            assertEquals(0,count(jdbc,"system_work_settlement"));
            assertEquals(0,dao.endedRuns(proven.deviceId(),start.minusSeconds(10),start.plusSeconds(60),null,0,10).total());
            var overlapping=dao.historyRuns(proven.deviceId(),proven.startedAt().plusSeconds(2),
                    proven.startedAt().plusSeconds(4),null,"INTERRUPTED",true,0,10);
            assertEquals(1,overlapping.total());
            assertNull(overlapping.entries().get(0).endedAt());
            assertNull(overlapping.entries().get(0).motionDurationSeconds());
            assertEquals(1,dao.historyRuns(proven.deviceId(),null,null,null,"INTERRUPTED",false,0,10).total());
            assertEquals(List.of(java.time.LocalDate.of(2026,11,27)),dao.historyDates(proven.deviceId(),"INTERRUPTED",null,true,0,10));
        }
    }

    private static int count(JdbcTemplate jdbc,String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);
    }

    private static void seed(JdbcTemplate jdbc,ObjectMapper mapper,Device original,Device target) throws Exception {
        jdbc.update("INSERT INTO user_account(username,display_name,role,password_hash,enabled) VALUES('fixture','fixture','NORMAL','fixture',1)");
        jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES('ZQJ-01','fixture','ZQJ-01',1)");
        jdbc.update("INSERT INTO data_source(system_id,source_code,source_name,source_kind,protocol,enabled) VALUES(1,'plc-001','fixture','PLC','MODBUS_TCP',1)");
        MeterTestDatabase.createDevices(jdbc,1L);
        for (var mapping:List.of(original,target)) jdbc.update("""
                INSERT INTO system_config_version(system_id,version_no,status,config_json,created_by,published_by,published_at)
                VALUES(1,?,'PUBLISHED',?,1,1,?)
                """,mapping.getConfigurationVersion(),mapper.writeValueAsString(Map.of("plcSources",Map.of("1",mapping))),
                java.sql.Timestamp.from(HistoricalRunReplayTest.START.plusSeconds(mapping==target?600:-600)));
    }

    private static PlcDeviceSnapshotBo withForcePoints(PlcDeviceSnapshotBo raw) {
        var points=new ArrayList<>(raw.points());
        var sensors=new LinkedHashMap<String,Set<String>>();
        for (int i=1;i<=4;i++) {
            String axis="W"+i;
            sensors.put(axis,Set.of("S"+(i*2-1),"S"+i*2));
            for (int k=i*2-1;k<=i*2;k++) points.add(new PlcDeviceSnapshotBo.Point("rope-"+k,"ropeTension",k,"R"+k,"S"+k,
                    axis,"kg",BigDecimal.ONE,BigDecimal.valueOf(100),true,BigDecimal.valueOf(100),raw.sampledAt()));
        }
        var acq=raw.acquisition();
        return new PlcDeviceSnapshotBo(raw.deviceId(),true,raw.sequence(),raw.sampledAt(),points,true,
                raw.operationModeObservedAt(),new PlcAcquisition(acq.group(),acq.sessionId(),acq.policyVersion(),null,
                Set.of(PlcReadGroup.HEIGHT_SPEED,PlcReadGroup.RUN_STATE,PlcReadGroup.SENSOR_FORCE),null,acq.mappingVersion(),sensors));
    }

    private static SavedFrame sample(PlcDeviceSnapshotBo raw,Device definition) {
        var ropes=raw.points().stream().filter(p->"ropeTension".equals(p.field()))
                .map(p->new TelemetrySample.RopeSample(p.ropeId(),p.sensorId(),p.winchId(),p.value(),true,p.value(),p.value())).toList();
        var winches=new ArrayList<TelemetrySample.WinchSample>();
        var detail=new TreeMap<Integer,DetailPoint>();
        for (var point:raw.points().stream().filter(p->"encoderCount".equals(p.field())).toList()) {
            int slot=point.index();
            var height=PlcEngineering.height(definition,slot,point.rawValue());
            var speed=BigDecimal.valueOf(5);
            winches.add(new TelemetrySample.WinchSample(point.winchId(),height,speed,BigDecimal.valueOf(100),
                    true,true,null,null,false,true,true,"RUNNING","UP",2));
            detail.put(slot,new DetailPoint("fixture-"+slot,RunHistoryBo.detailGridHeight(BigDecimal.ONE,height,DetailMotion.UP),
                    DetailMotion.UP,height,speed,DetailSpeedBasis.MEASURED,raw.acquisition().expectedRopeSensors().get(point.winchId()),
                    false,point.observedAt(),null,null,9L,RunHistoryBo.INDEPENDENT_DETAIL_RULE,null));
        }
        var sample=new TelemetrySample(raw.deviceId(),raw.sequence(),raw.sampledAt(),ropes,winches,null,null,null,null,
                new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING,true,true,false,null,"UP","D201"),
                null,false,ropes.size(),4,null).withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),1L);
        return new SavedFrame("fixture-"+raw.sequence(),null,raw.sequence(),raw.sampledAt(),Map.of(),raw,sample,detail);
    }
}
