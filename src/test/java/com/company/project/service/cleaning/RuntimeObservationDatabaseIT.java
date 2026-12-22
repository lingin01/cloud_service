package com.company.project.service.cleaning;

import com.company.project.config.PageAccessProperties;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.repository.cleaning.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import java.nio.file.*;import java.time.*;import java.util.*;import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="runtime.it.url",matches="jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/fresh_db\\?.*")
class RuntimeObservationDatabaseIT {
    @Configuration @EnableTransactionManagement static class Transactions { }
    @Test void onlyUpwardFramesAreSavedAndLegacyNonUpFramesAreExcludedBeforePaging() throws Exception {
        Path owned=Path.of(System.getProperty("runtime.it.datadir")).toRealPath();
        assertTrue(owned.startsWith(Path.of("archive/database-validation").toAbsolutePath().normalize()));
        assertEquals(System.getProperty("runtime.it.owner"),Files.readString(owned.getParent().resolve(".owner-token")));
        var ds=new DriverManagerDataSource(System.getProperty("runtime.it.url"),"root","");var jdbc=new JdbcTemplate(ds);
        assertEquals(owned,Path.of(jdbc.queryForObject("SELECT @@datadir",String.class)).toRealPath());
        var mappings=new PageAccessProperties();var system=new PageAccessProperties.SystemMapping();system.setDeviceId("plc");system.setSystemCode("SYS-OBS");system.setSystemName("观测验证");mappings.getSystems().add(system);
        for(int i=1;i<=4;i++) {
            var w=new PageAccessProperties.WinchMapping();w.setWinchId("W"+i);w.setWinchCode("WJ-"+i);w.setWinchName("动力"+i);w.setGroupNo(i);system.getWinches().add(w);
            for(int j=1;j<=2;j++){var s=new PageAccessProperties.SensorMapping();String id="S"+((i-1)*2+j);s.setSensorId(id);s.setSensorCode(id);s.setSensorName(id);s.setRopeNo(j);w.getSensors().add(s);}
        }
        try(var context=new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class);context.registerBean(PlatformTransactionManager.class,()->new DataSourceTransactionManager(ds));
            context.registerBean(RuntimeHistoryDao.class,()->new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(ds),new ObjectMapper().findAndRegisterModules(),mappings,"Asia/Shanghai"));context.refresh();
            var dao=context.getBean(RuntimeHistoryDao.class);dao.prepare();
            assertTrue(dao.lastMaintenanceAt("plc","W1").isEmpty());
            jdbc.update("UPDATE cleaning_winch SET last_maintenance_at=? WHERE winch_id='W1'",LocalDateTime.of(2026,10,31,0,0));
            assertEquals(Instant.parse("2026-10-30T16:00:00Z"),dao.lastMaintenanceAt("plc","W1").orElseThrow());
            assertTrue(dao.lastMaintenanceAt("other-device","W1").isEmpty());
            assertTrue(dao.lastMaintenanceAt("plc","W2").isEmpty());
            var tracker=new RunHistoryTracker();var converter=new CleaningDeviceConverter();var writes=new ArrayList<Write>();
            for(int i=0;i<=55;i++){var raw=RuntimeObservationContractTest.idle(i,i==0?0:1);tracker.accept(raw,converter.toRealtime(raw,null),null,Map.of(),writes::add);}
            dao.save(writes.get(0));dao.save(writes.get(1));var code=writes.get(1).run().recordCode();var work=dao.pendingPeriods(20).stream().filter(w->"DAY".equals(w.periodType())).findFirst().orElseThrow();
            var period=new com.company.project.domain.bo.telemetry.RunHistoryBo.Period(work.systemId(),work.systemId(),work.periodType(),work.start(),work.end(),1,0,0,0,1,Map.of(),work.version(),Instant.now());
            var executor=Executors.newFixedThreadPool(2);
            try {
                var saving=executor.submit(()->{for(var w:writes.subList(2,writes.size()))dao.save(w);});
                var statistics=executor.submit(()->{for(int i=0;i<30;i++)dao.storePeriod(work,List.of(period),List.of());});
                saving.get(45,TimeUnit.SECONDS);statistics.get(45,TimeUnit.SECONDS);
            }finally{executor.shutdownNow();}
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_up_sample",Integer.class));
            assertTrue(dao.run("other-device",code).isEmpty());
            dao.save(writes.get(2));assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_up_sample",Integer.class));
            assertTrue(jdbc.queryForObject("SELECT requested_version>computed_version AND needs_rebuild=1 FROM cleaning_period_summary WHERE scope_kind='SYSTEM' AND period_type='DAY' AND period_start=?",Boolean.class,LocalDateTime.ofInstant(work.start(),ZoneId.of("Asia/Shanghai"))));
            assertTrue(dao.selectedFrames("plc",code,0,100).isEmpty());
            var raw=RuntimeObservationContractTest.idle(56,1);tracker.accept(raw,converter.toRealtime(raw,null),null,Map.of(),writes::add);
            var next=writes.get(writes.size()-1);
            assertNull(next.frame());
            // 直接构造旧版写入，模拟已在正式库中的非上行观测。
            var legacy=new SavedFrame(next.captureId()+":"+next.sequence(),code,next.sequence(),next.observedAt(),Map.of(),raw,next.latest());
            dao.save(new Write(next.captureId(),next.deviceId(),next.sequence(),next.observedAt(),next.latest(),next.run(),legacy,next.events(),null,null,false,List.of()));
            assertTrue(dao.frame("plc",code,legacy.sampleKey()).isPresent());
            assertTrue(dao.upwardFrame("plc",code,legacy.sampleKey()).isEmpty());
            assertFalse(dao.run("plc",code).orElseThrow().measures().containsKey("OBSERVED/SYSTEM/ROPE_TOTAL"));

            // 真正跨过高度窗口时只落上一窗口的代表点。
            for (int sequence = 57; sequence <= 58; sequence++) {
                var upward = RunHistoryTrackerTest.raw(sequence, true, 1, 0, 0,
                        sequence == 57 ? "1.34" : "1.64", 1, 0);
                tracker.accept(upward, converter.toRealtime(upward, null), null, Map.of(), dao::save);
            }
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM cleaning_up_sample WHERE sample_seq=57
                    AND w2_selection_reason_mask=224 AND w2_height_selected=1 AND w2_target_height_m=1.5
                    """, Integer.class));
            var firstUp=dao.upwardChartFrames("plc",code,0,1,1);
            assertEquals(List.of(57L),firstUp.stream().map(SavedFrame::sequence).toList());
            assertTrue(dao.upwardChartFrames("plc",code,1,1,1).isEmpty());
            var stop=RuntimeObservationContractTest.idle(59,1);
            tracker.accept(stop,converter.toRealtime(stop,null),null,Map.of(),dao::save);
            assertEquals(List.of(58L),dao.upwardChartFrames("plc",code,1,1,1).stream().map(SavedFrame::sequence).toList());
            assertTrue(dao.upwardFrame("plc",code,firstUp.get(0).sampleKey()).isPresent());
            assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_up_sample",Integer.class));
            var revisited=RunHistoryTrackerTest.raw(60,true,1,0,0,"1.35",1,0);
            tracker.accept(revisited,converter.toRealtime(revisited,null),null,Map.of(),dao::save);
            var nextStop=RuntimeObservationContractTest.idle(61,1);
            tracker.accept(nextStop,converter.toRealtime(nextStop,null),null,Map.of(),dao::save);
            var matching=dao.upwardChartFrames("plc",code,0,100,1).stream()
                    .filter(f->f.selections().get(1).targetHeight().compareTo(new java.math.BigDecimal("1.5"))==0).toList();
            assertEquals(List.of(57L),matching.stream().map(SavedFrame::sequence).toList());
            var selection=matching.get(0).selections().get(1);
            assertEquals(Set.of("ROPE1","ROPE2","ROPE_TOTAL","SERVO","SPEED"),selection.sources());
            assertEquals(2,selection.intervalMeasures().get("ROPE1").count());
            assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_up_sample",Integer.class));
            assertTrue(dao.pendingPeriods(20,work.start()).stream().noneMatch(p->"DAY".equals(p.periodType())));
            var invalid = assertThrows(org.springframework.dao.DataAccessException.class, () ->
                    jdbc.update("UPDATE cleaning_up_sample SET w2_height_selected=0 WHERE sample_seq=57"));
            assertEquals(3819, assertInstanceOf(java.sql.SQLException.class, invalid.getMostSpecificCause()).getErrorCode());

            var lastRaw=RunHistoryTrackerTest.raw(62,true,1,0,0,"2.10",1,0);
            tracker.accept(lastRaw,converter.toRealtime(lastRaw,null),null,Map.of(),writes::add);
            var lastWrite=writes.get(writes.size()-1);
            var current=lastWrite.run();
            var oldCandidate=new SavedFrame(lastWrite.captureId()+":62",code,62,lastRaw.sampledAt(),Map.of(),
                    lastRaw,lastWrite.latest());
            var legacyRun=new Run(current.recordCode(),current.deviceId(),current.startedAt(),current.endedAt(),
                    current.observedThrough(),current.state(),current.result(),current.endReason(),current.hadAbnormal(),
                    current.hadAbnormalEnd(),current.lastSequence(),current.measures(),current.motionMillis(),
                    current.eventCodes(),current.configuration(),current.extrema(),List.of(oldCandidate));
            dao.save(new Write(lastWrite.captureId(),lastWrite.deviceId(),62,lastWrite.observedAt(),
                    lastWrite.latest(),legacyRun,null,lastWrite.events()));
            dao.recoverInterruptedRuns(lastRaw.sampledAt().plusSeconds(5));
            var recovered=dao.run("plc",code).orElseThrow();
            assertEquals("INTERRUPTED",recovered.state());
            assertNull(recovered.result());
            assertNull(recovered.endedAt());
            assertEquals("BACKEND_RESTART",recovered.endReason());
            assertEquals(1,recovered.pendingHeightFrames().size());
            assertEquals(3,jdbc.queryForObject("SELECT COUNT(*) FROM cleaning_up_sample",Integer.class));
        }
    }
}
