package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MissingEncoderForceHistoryTest extends HistorySpoolTestSupport {
    private final java.util.List<ForceDetailSpool> open=new java.util.ArrayList<>();
    @org.junit.jupiter.api.AfterEach void closeJournals() throws java.io.IOException {
        for(var spool:open) spool.closeTravel();
    }
    private final Device config=new Device();
    private final CleaningDeviceConverter converter=new CleaningDeviceConverter();
    private final ForceDisplayResolver forces=new ForceDisplayResolver();
    private final SamplingEvidence speeds=new SamplingEvidence();
    private final ForceDisplaySettings policy=new ForceDisplaySettings(1L,BigDecimal.ONE,new BigDecimal("1500"),
            ForceDisplaySettings.UpperTrigger.ABOVE,ForceDisplaySettings.LowerPolicy.ACTUAL,null,null);
    private final List<Write> writes=new ArrayList<>();
    private TelemetrySample previous;
    private boolean includeRawCounts;
    private Instant start=Instant.parse("2026-11-30T02:00:00Z");
    private int forceStep=100;
    private int forceBase;
    private boolean descending,completed;
    private Set<Integer> withoutForce=Set.of();
    private Map<String,String> speedReadings=Map.of();

    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void persistsAdoptedSpeedsForBothMissingAxesWithoutChangingOriginals()throws Exception {
        try(var server=new MeterTestDatabase(directory)) {
            var sql=server.db;
            server.installDetailSchema();
            server.publish(1502);
            sql.update("UPDATE data_source SET source_code='site' WHERE source_code=?",MeterTestDatabase.SOURCE);
            var mapper=new ObjectMapper().findAndRegisterModules();
            var dao=new com.company.project.repository.cleaning.JdbcRuntimeHistoryDao(
                    new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(sql),mapper,
                    new com.company.project.config.PageAccessProperties(),"UTC",directory.resolve("owner").toString());
            var txn=new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(server.dataSource()));
            config.setConfigurationVersion(1L);
            config.setHeightMin(BigDecimal.ONE);
            config.setHeightMax(new BigDecimal("2.00"));
            var spool=new ForceDetailSpool(mapper,directory.resolve("journal").toString());
            open.add(spool);
            var tracker=new RunHistoryTracker();
            tracker.setDetailSpool(spool);
            tracker.enableIndependentAutoDetail();
            tracker.setReferenceRounds(true);
            includeRawCounts=true;
            for(int i=1;i<=3;i++)frame(tracker,i,"1.00",Set.of(),false,false);
            frame(tracker,4,"1.10",Set.of(),true,true);
            speedReadings=Map.of("W1","1.93","W2","2.10");
            // 完整走完一米，正常轴和中途换用参考高度的轴都能封口。
            for(int i=5;i<=13;i++)
                frame(tracker,i,BigDecimal.valueOf(i+7,1).toPlainString(),Set.of(3,4),true,true);
            speedReadings=Map.of();
            frame(tracker,14,"2.00",Set.of(3,4),false,false);
            for(int pass=0;pass<2;pass++) for(var write:writes) if(write.run()==null && write.detailWork())
                txn.executeWithoutResult(status->dao.commitDetailWrite(write));
            // 独立选点可在不同序号命中不同的轴。对照实际投递的轴集合，防止整轴漏写。
            Map<Long,Set<Integer>> selected=new TreeMap<>();
            for(var write:writes) if(write.run()==null && write.detailWork()) {
                var frames=new ArrayList<>(write.additionalFrames());
                if(write.frame()!=null) frames.add(write.frame());
                for(var frame:frames) if(frame.sequence()>=5 && frame.sequence()<=13)
                    selected.computeIfAbsent(frame.sequence(),k->new TreeSet<>()).addAll(frame.detailPoints().keySet());
            }
            assertEquals(Set.of(1,2,3,4),selected.get(13L),"整米点必须同时选中四台设备");
            assertEquals(new ArrayList<>(selected.keySet()),sql.queryForList("""
                    SELECT DISTINCT sample_seq FROM component_sample
                    WHERE source_session='s' AND sample_seq BETWEEN 5 AND 13 ORDER BY sample_seq
                    """,Long.class));
            for(long seq:selected.keySet()){
                var rows=sql.queryForList("""
                        SELECT device_id,metric_code,point_key,raw_value,actual_value,context_height_m,speed_mpm
                        FROM component_sample WHERE source_session='s' AND sample_seq=?
                        """,seq);
                assertEquals(3*selected.get(seq).size(),rows.size(),"应逐轴保留双绳和电机力，序号 "+seq);
                Set<String> channels=new HashSet<>();
                for(var row:rows) {
                    int axis=((Number)row.get("device_id")).intValue();
                    String key=(String)row.get("point_key");
                    boolean motor="MOTOR_FORCE".equals(row.get("metric_code"));
                    assertTrue(channels.add(key));
                    assertTrue(selected.get(seq).contains(axis));
                    if(motor) assertEquals("M"+axis,key);
                    else assertTrue(Set.of("S"+(2*axis-1),"S"+(2*axis)).contains(key));
                    long expected=motor?100:100*seq+Integer.parseInt(key.substring(1));
                    for(String field:List.of("raw_value","actual_value"))
                        assertEquals(0,BigDecimal.valueOf(expected).compareTo(new BigDecimal(row.get(field).toString())),key+" "+field);
                    assertEquals(0,BigDecimal.valueOf(seq+7,1).compareTo((BigDecimal)row.get("context_height_m")));
                    assertEquals(0,new BigDecimal(axis==2?"2.10":"1.93").compareTo((BigDecimal)row.get("speed_mpm")));
                }
            }
            for(int slot:List.of(3,4)) {
                int count=sql.queryForObject("""
                        SELECT COUNT(*) FROM component_sample WHERE device_id=? AND sample_seq BETWEEN 5 AND 13
                        AND speed_mpm=1.93 AND speed_basis='MEASURED' AND direction='UP'
                        AND JSON_EXTRACT(origin_snapshot,'$.speedReferenceSlot')=1
                        AND JSON_EXTRACT(origin_snapshot,'$.heightReferenceSlot')=1
                        AND JSON_EXTRACT(origin_snapshot,'$.originalSpeedValid')=false
                        """,Integer.class,slot);
                assertTrue(count>=3 && count%3==0,"未取得完整的三路速度，设备 "+slot+" 记录数 "+count);
                assertEquals(count/3*2,sql.queryForObject("""
                        SELECT COUNT(*) FROM device_force_total WHERE device_id=? AND sample_seq BETWEEN 5 AND 13
                        AND direction='UP' AND speed_mpm=1.9
                        """,Integer.class,slot));
            }
        }
    }

    @Test void realtimePrefersTheFirstHealthyAxisAndReturnsToLocalSpeed() {
        var state=new CleaningSystemState(speeds);
        var tracker=new RunHistoryTracker();
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(BigDecimal.TEN);
        config.setConfigurationVersion(1L);
        speedReadings=Map.of("W1","1.93","W2","2.10");
        var raw=frame(tracker,1,"1.20",Set.of(3,4),true,true);
        state.update(previous,raw,config,null);
        var display=state.display("site").orElseThrow().speedDisplay();
        assertEquals(new BigDecimal("2.10"),display.devices().get("W2").value());
        assertEquals(previous.speedDisplay().system(),display.system());
        for(var axis:List.of("W3","W4")) {
            var ref=display.devices().get(axis);
            assertNotNull(ref);
            assertEquals(1,ref.referenceSlot());
            assertEquals("REFERENCE",ref.quality());
            assertEquals(new BigDecimal("1.93"),ref.value());
            assertEquals(raw.sampledAt(),ref.observedAt());
            assertFalse(display.missingReasons().containsKey(axis));
            assertFalse(state.latest("site").orElseThrow().speedDisplay().devices().containsKey(axis));
        }
        speedReadings=Map.of("W2","2.14");
        raw=frame(tracker,2,"1.24",Set.of(1,3,4),true,true);
        state.update(previous,raw,config,null);
        display=state.display("site").orElseThrow().speedDisplay();
        for(var axis:List.of("W1","W3","W4")) assertEquals(2,display.devices().get(axis).referenceSlot());
        speedReadings=Map.of("W1","2.00","W3","1.88");
        raw=frame(tracker,3,"1.28",Set.of(3,4),true,false);
        state.update(previous,raw,config,null);
        display=state.display("site").orElseThrow().speedDisplay();
        assertEquals("MEASURED",display.devices().get("W3").source());
        assertEquals(new BigDecimal("1.88"),display.devices().get("W3").value());
        assertNull(display.devices().get("W4"));
        speedReadings=Map.of();
        raw=frame(tracker,4,"1.32",Set.of(1,2,3,4),true,true);
        state.update(previous,raw,config,null);
        assertTrue(state.display("site").orElseThrow().speedDisplay().devices().values().stream()
                .noneMatch(v->v.referenceSlot()!=null || v.current()));
        speedReadings=Map.of("W1","2","W3","2.30","W4","1.75");
        raw=frame(tracker,5,"1.36",Set.of(),true,true);
        state.update(previous,raw,config,null);
        display=state.display("site").orElseThrow().speedDisplay();
        assertEquals(new BigDecimal("2.30"),display.devices().get("W3").value());
        assertEquals(new BigDecimal("1.75"),display.devices().get("W4").value());
        assertNull(display.devices().get("W4").referenceSlot());
    }

    @Test void oneMovingAxisCanSupplyDescentButStaleManualAndStoppedDataCannot() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(BigDecimal.TEN);
        descending=true;
        speedReadings=Map.of("W4","3.1");
        var raw=frame(new RunHistoryTracker(),1,"4.00",Set.of(1,2,3),false,false);
        var readings=previous.speedDisplay().devices();
        assertEquals(4,SameFrameSpeed.reference(raw,previous,0,readings).referenceSlot());
        var calculated=new TelemetrySample.DisplaySpeed(new BigDecimal("2.735"),raw.sampledAt(),true,
                "HEIGHT_DELTA",0L,raw.sampledAt().minusSeconds(1),null);
        var setting=new TelemetrySample.DisplaySpeed(new BigDecimal("3"),raw.sampledAt(),true,"APPLIED_SETTING");
        var adopted=SameFrameSpeed.reference(raw,previous,0,Map.of("W4",calculated,"W1",setting));
        assertEquals(calculated.value(),adopted.value());
        assertEquals(4,adopted.referenceSlot());
        var manual=previous.withForcePolicy(com.company.project.domain.bo.OperationMode.MANUAL,null,null,1L);
        assertNull(SameFrameSpeed.reference(raw,manual,0,readings));
        var fault=previous.withStatus(new com.company.project.domain.bo.SystemRealtimeStatusBo(
                com.company.project.domain.bo.SystemRealtimeStatusBo.Status.FAULT,true,true,false,"M3","STOP"));
        assertNull(SameFrameSpeed.reference(raw,fault,0,readings));
        for(var bad:List.of(readings.get("W4").retained(),
                new TelemetrySample.DisplaySpeed(BigDecimal.ONE,raw.sampledAt().minusSeconds(6),true,"MEASURED"),
                new TelemetrySample.DisplaySpeed(BigDecimal.ONE,raw.sampledAt(),true,"APPLIED_SETTING"),
                new TelemetrySample.DisplaySpeed(BigDecimal.ONE,raw.sampledAt(),true,"SAME_FRAME_REFERENCE"),
                new TelemetrySample.DisplaySpeed(BigDecimal.ZERO,raw.sampledAt(),true,"CONFIRMED_STOP")))
            assertNull(SameFrameSpeed.reference(raw,previous,0,Map.of("W4",bad)));
    }

    @Test void allZeroDoesNotResubmitTheLastHeightAndRestartClosesEachOutageOnce() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(BigDecimal.TEN);
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        frame(tracker,1,"1.00",Set.of(),false,false);
        frame(tracker,2,"1.02",Set.of(),false,false);
        for(int seq=3;seq<=7;seq++) frame(tracker,seq,"1.02",Set.of(1,2,3,4),false,false);
        assertEquals(1,writes.stream().filter(w->w.captureId().endsWith("-display") && w.sequence()==2).count());
        assertTrue(writes.stream().noneMatch(w->w.captureId().endsWith("-display") && w.sequence()>2));
        tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        frame(tracker,8,"1.02",Set.of(1,2,3,4),false,false);
        // 恢复必须有本机非零原码，单独的换算高度不能解除离线。
        includeRawCounts=true;
        frame(tracker,9,"1.03",Set.of(),false,false);
        var events=writes.stream().flatMap(w->w.events().stream()).filter(e->"ENCODER".equals(e.sourceKind())).toList();
        assertEquals(12,events.size());
        assertEquals(4,events.stream().filter(e->e.sourceKey().endsWith("/ZERO_OFFLINE")).count());
        var recovered=events.stream().filter(e->e.sourceKey().endsWith("/RECOVERED")).toList();
        assertEquals(4,recovered.size());
        for(var e:recovered) assertEquals(6000,e.faultDetails().get("knownOfflineMs").intValueExact());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,0","false,2","false,3","true,2","true,3"})
    void onlyOneTopAndOnePredeparturePointSurviveRepeatedStopsRestartAndReturn(boolean reference,int missingCount) {
        Set<Integer> missing=switch (missingCount) {
            case 2 -> Set.of(3,4);
            case 3 -> Set.of(1,3,4);
            default -> Set.of();
        };
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(new BigDecimal("1.50"));
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        if (reference) tracker.setReferenceRounds(true);
        frame(tracker,1,"1.00",Set.of(),false,false);
        frame(tracker,2,"1.00",Set.of(),false,false);
        frame(tracker,3,"1.00",Set.of(),false,false);
        frame(tracker,4,"1.10",Set.of(),true,true);
        if (missingCount>0) speedReadings=Map.of("W2","2.0");
        for (int n=5;n<=8;n++) frame(tracker,n,"1."+(n-3)+"0",missing,true,true);
        speedReadings=Map.of();
        frame(tracker,9,"1.50",missing,false,false);
        assertEquals(4,spool.loadState("site").stops().top().size());
        tracker=new RunHistoryTracker();
        tracker.enableIndependentAutoDetail();
        tracker.setDetailSpool(spool);
        frame(tracker,10,"1.50",missing,false,false);
        frame(tracker,11,"1.50",missing,false,false);
        descending=true;
        for (int n=12;n<=16;n++) frame(tracker,n,"1."+(16-n)+"0",missing,false,false);
        descending=false;
        frame(tracker,17,"1.00",missing,false,false);
        // 已有连续回底及待机证据，不再额外等待 cycleCompleted。
        assertNull(spool.loadTracking("site").active());
        var finalWrite=spool.loadState("site").conclusion();
        assertNotNull(finalWrite);
        assertEquals(9000L,finalWrite.run().timing().motionMs());
        assertEquals(reference ? RoundFrameAnalysis.RULE : AutomaticTravelTiming.RULE_VERSION,
                finalWrite.run().configuration().get("cycleRuleVersion"));
        assertEquals(4,finalWrite.run().startPoints().size());
        // 检查独立入库的原始任务。进程重启可能重放相同任务，数据库按任务号幂等。
        var enqueued=new LinkedHashMap<String,Write>();
        writes.stream().filter(w->w.run()==null && w.detailWork()).forEach(w->enqueued.putIfAbsent(w.captureId(),w));
        var stored=enqueued.values().stream().flatMap(w->w.additionalFrames().stream()).toList();
        var endpoints=stored.stream().filter(f->f.detailPoints().values().stream()
                .anyMatch(d->d.motion().name().endsWith("_STOP"))).toList();
        assertEquals(List.of(3L,9L),endpoints.stream().map(f->f.sequence()).toList());
        assertTrue(endpoints.stream().allMatch(f->f.detailPoints().size()==4));
        if (missingCount>0) {
            var borrowed=stored.stream().filter(f->f.sequence()>=5 && f.sequence()<=8)
                    .map(f->f.detailPoints().get(3)).filter(Objects::nonNull).toList();
            assertFalse(borrowed.isEmpty());
            for(var point:borrowed) {
                assertEquals(2,point.speedReferenceSlot());
                assertEquals(0,point.speed().compareTo(new BigDecimal("2.0")));
            }
        }
        assertTrue(stored.stream().allMatch(f->f.sequence()>=3 && f.sequence()<=9));
        // 结论经 JSON 暂存后 configuration 为通用 Map，与 RunDataStore 的恢复口径一致。
        var evidence=new ObjectMapper().findAndRegisterModules().convertValue(
                finalWrite.run().configuration().get("roundEvidence"),com.company.project.domain.bo.telemetry.RoundEvidence.class);
        assertEquals(1,evidence.waitEvidence().intervals().stream()
                .filter(i->"TRANSFER".equals(i.kind())).count());
        for (int slot=1;slot<=4;slot++) {
            int axis=slot;
            var points=finalWrite.additionalFrames().stream().filter(f->f.detailPoints().containsKey(axis)).toList();
            assertTrue(points.size()>2, "axis "+axis+" frames "+points.stream().map(f->f.sequence()).toList());
            assertTrue(points.subList(1,points.size()-1).stream().allMatch(f->f.detailPoints().get(axis).motion().name().equals("UP")
                    && f.sequence()>3 && f.sequence()<9));
            var stops=finalWrite.additionalFrames().stream().filter(f->f.detailPoints().containsKey(axis)
                    && f.detailPoints().get(axis).motion().name().endsWith("_STOP")).toList();
            assertEquals(List.of(3L,9L),stops.stream().map(f->f.sequence()).toList());
            assertEquals(List.of("BOTTOM_STOP","TOP_STOP"),stops.stream().map(f->f.detailPoints().get(axis).motion().name()).toList());
            for (var stop:stops) {
                assertEquals(0,stop.detailPoints().get(axis).speed().signum());
                assertEquals(stop.raw().sampledAt(),stop.sampledAt());
            }
        }
    }

    @Test void csvKeepsMovingFramesAndBothEdgesOfSteadyPeriodsDespiteChangingForce() throws Exception {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(new BigDecimal("1.50"));
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        var folder=directory.resolve("csv");
        var csv=new com.company.project.service.diagnostics.RoundCsvRecorder(folder.toString(),"site",true);
        tracker.setDiagnosticCsv(csv);
        start=Instant.now().plusSeconds(1);
        // 始终在有效原码区间模拟逐帧波动，不能把八个通道依次从异常恢复混进停稳测试。
        forceBase=500;
        forceStep=1;
        for(int n=1;n<=15;n++) frame(tracker,n,"1.00",Set.of(),false,false);
        for(int n=16;n<=20;n++) frame(tracker,n,"1."+(n-15)+"0",Set.of(),true,true);
        for(int n=21;n<=34;n++) frame(tracker,n,"1.50",Set.of(),false,false);
        assertEquals(34,csv.status("site").latest().sequence());
        descending=true;
        for (int n=35;n<=39;n++) frame(tracker,n,"1."+(39-n)+"0",Set.of(),false,false);
        descending=false;
        frame(tracker,40,"1.00",Set.of(),false,false);
        assertNull(csv.status("site").error());
        try(var paths=java.nio.file.Files.walk(folder)) {
            var files=paths.filter(f->f.toString().endsWith(".csv")).toList();
            assertEquals(1,files.size());
            var lines=java.nio.file.Files.readAllLines(files.get(0));
            var numbers=lines.stream().skip(1).map(line->Integer.valueOf(line.split(",",2)[0])).toList();
            assertEquals(List.of(2,15,16,17,18,19,20,21,34,35,36,37,38,39,40),numbers);
            assertFalse(files.get(0).getParent().endsWith("诊断明细"));
        }
        var write=spool.loadState("site").conclusion();
        assertEquals(9000L,write.run().timing().motionMs());
        assertEquals(List.of(15L,21L),write.additionalFrames().stream()
                .filter(f->f.detailPoints().get(1).motion().name().endsWith("_STOP")).map(f->f.sequence()).toList());
    }

    @Test void onlyOneEncoderCanCoverBothEndpointsButNoEncoderCannotCloseTheRun() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(new BigDecimal("1.50"));
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        var missing=Set.of(1,2,3);
        for(int n=1;n<=3;n++) frame(tracker,n,"1.00",missing,false,false);
        for(int n=4;n<=8;n++) frame(tracker,n,"1."+(n-3)+"0",missing,true,true);
        assertNotNull(spool.loadTracking("site").active());
        frame(tracker,9,"1.50",missing,false,false);
        frame(tracker,10,"1.50",missing,false,false);
        descending=true;
        for (int n=11;n<=15;n++) frame(tracker,n,"1."+(15-n)+"0",missing,false,false);
        descending=false;
        for (int n=16;n<=27;n++) frame(tracker,n,"1.00",Set.of(1,2,3,4),false,false);
        assertNotNull(spool.loadTracking("site").active());
        includeRawCounts=true;
        frame(tracker,28,"1.00",missing,false,false);
        assertNotNull(spool.loadTracking("site").active());
        frame(tracker,29,"1.00",missing,false,false);
        assertNull(spool.loadTracking("site").active());
        var end=spool.loadState("site").conclusion().run();
        assertEquals("TRAVEL_COMPLETED",end.endReason());
        assertNull(end.motionMillis().get("W1"));
        assertEquals(end.motionMillis().get("W4"),end.motionMillis().get("SYSTEM"));
    }

    @Test void endpointsUseEachDevicesOwnLastAndFirstValidForceBatch() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(new BigDecimal("1.50"));
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        withoutForce=Set.of(4);
        frame(tracker,1,"1.00",Set.of(),false,false);
        frame(tracker,2,"1.00",Set.of(),false,false);
        withoutForce=Set.of(2,4);
        frame(tracker,3,"1.00",Set.of(),false,false);
        withoutForce=Set.of();
        for (int n=4;n<=8;n++) frame(tracker,n,"1."+(n-3)+"0",Set.of(),true,true);
        withoutForce=Set.of(3,4);
        frame(tracker,9,"1.50",Set.of(),false,false);
        withoutForce=Set.of(4);
        frame(tracker,10,"1.50",Set.of(),false,false);
        var active=spool.loadTracking("site").active().snapshot();
        var stored=spool.loadOwnedFrames(active.recordCode());
        var snapshots=new TreeMap<Integer,List<Long>>();
        for (var f:stored) f.detailPoints().forEach((axis,d)->{
            if (d.motion().name().endsWith("_STOP")) snapshots.computeIfAbsent(axis,k->new ArrayList<>()).add(f.sequence());
        });
        snapshots.values().forEach(values->values.sort(Long::compareTo));
        assertEquals(Map.of(1,List.of(3L,9L),2,List.of(2L,9L),3,List.of(3L,10L)),snapshots);
        assertEquals(Set.of("W1","W2","W3"),active.startPoints().keySet());
    }

    @Test void referenceTimingCountsOnlyTheCommonAxesAndKeepsOpeningRuleOverRestart() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(new BigDecimal("1.50"));
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        tracker.setReferenceRounds(true);
        frame(tracker,1,"1.00",Set.of(),false,false);
        frame(tracker,2,"1.00",Set.of(),false,false);
        frame(tracker,3,"1.10",Set.of(),true,true);
        var raw=frame(tracker,4,"1.20",Set.of(3,4),true,true);
        var active=spool.loadTracking("site").active();
        assertNotNull(active);
        assertEquals(1000L,active.snapshot().motionMillis().get("SYSTEM"));
        assertEquals(1000L,active.snapshot().motionMillis().get("W1"));
        assertNull(active.snapshot().motionMillis().get("W3"));
        assertEquals(Set.of(1,2,3,4),spool.loadState("site").stops().bottom());
        var bottom=spool.loadOwnedFrames(active.snapshot().recordCode()).stream()
                .filter(f->f.sequence()==2).flatMap(f->f.detailPoints().values().stream()).toList();
        assertEquals(4,bottom.size());
        assertTrue(bottom.stream().allMatch(d->d.motion().name().equals("BOTTOM_STOP")));

        var evidence=previous.withSpeedDisplay(new TelemetrySample.SpeedDisplay(null,Map.of(
                "W1",new TelemetrySample.DisplaySpeed(new BigDecimal("2.0"),raw.sampledAt(),true,"MEASURED"),
                "W2",new TelemetrySample.DisplaySpeed(new BigDecimal("2.00"),raw.sampledAt(),true,"MEASURED"),
                "W3",new TelemetrySample.DisplaySpeed(new BigDecimal("4"),raw.sampledAt(),true,"APPLIED_SETTING"))));
        var movement=new RoundFrameAnalysis.Interval(new RunHistoryTracker.Motion(List.of("UP","UP","UNOBSERVED","UNOBSERVED")),1,null);
        var speeds=RoundFrameAnalysis.speeds(raw,evidence,movement);
        assertEquals("1",speeds.axes().get(2).speedAxes());
        assertEquals("SAME_FRAME_REFERENCE",speeds.axes().get(2).speedSource());
        assertNull(speeds.local().winches().get(2).speed());
        var conflict=evidence.withSpeedDisplay(new TelemetrySample.SpeedDisplay(null,Map.of(
                "W1",new TelemetrySample.DisplaySpeed(new BigDecimal("1.928"),raw.sampledAt(),true,"MEASURED"),
                "W2",new TelemetrySample.DisplaySpeed(new BigDecimal("2"),raw.sampledAt(),true,"MEASURED"))));
        var different=RoundFrameAnalysis.speeds(raw,conflict,movement);
        assertEquals("1",different.axes().get(2).speedAxes());
        assertEquals(new BigDecimal("1.928"),different.axes().get(2).speed());
        assertEquals(new BigDecimal("2"),different.axes().get(1).speed());

        tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        tracker.setReferenceRounds(false);
        frame(tracker,5,"1.30",Set.of(1,3,4),true,true);
        frame(tracker,5,"1.30",Set.of(1,3,4),true,true);
        assertEquals(2000L,spool.loadTracking("site").active().snapshot().motionMillis().get("SYSTEM"));
        frame(tracker,6,"1.40",Set.of(1,2,3,4),true,true);
        frame(tracker,7,"1.50",Set.of(1,3,4),true,true);
        assertEquals(2000L,spool.loadTracking("site").active().snapshot().motionMillis().get("SYSTEM"));
    }

    @Test void missingPeerHeightsPreserveOwnedForcesAndTimeOnlyTheMeasuredAxes() {
        config.setConfigurationVersion(1L);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(BigDecimal.TEN);
        var tracker=new RunHistoryTracker();
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        frame(tracker,1,"1.00",Set.of(),false,false);
        frame(tracker,2,"1.00",Set.of(),false,false);
        frame(tracker,3,"1.10",Set.of(),true,true);
        var established=spool.loadTracking("site").active();
        assertNotNull(established);
        var input=frame(tracker,4,"1.20",Set.of(3,4),true,true);
        var partial=spool.loadTracking("site").active();
        assertEquals(established.snapshot().recordCode(),partial.snapshot().recordCode());
        assertEquals(1000L,partial.snapshot().motionMillis().get("SYSTEM"));
        assertEquals(1000L,partial.snapshot().motionMillis().get("W1"));
        assertNull(partial.snapshot().motionMillis().get("W3"));
        for (int slot=1;slot<=4;slot++) {
            String key="W"+slot+"/ROPE_TOTAL";
            assertEquals(established.snapshot().measures().get(key).count()+1,partial.snapshot().measures().get(key).count());
        }
        String system="SYSTEM/ROPE_TOTAL";
        assertEquals(established.snapshot().measures().get(system).count()+1,partial.snapshot().measures().get(system).count());
        assertEquals(0,new BigDecimal("1.20").compareTo(partial.snapshot().extrema().get("SYSTEM_MAX").heights().get(2)));
        assertEquals(0,new BigDecimal("1.20").compareTo(partial.snapshot().extrema().get("SYSTEM_MAX").heights().get(3)));
        checkPartialChannels(input,previous);
        frame(tracker,5,"1.30",Set.of(3,4),true,false);
        var stoppedPeer=spool.loadTracking("site").active().snapshot().measures();
        assertEquals(partial.snapshot().measures().get("W4/ROPE_TOTAL").count(),stoppedPeer.get("W4/ROPE_TOTAL").count());
        assertEquals(partial.snapshot().measures().get("W3/ROPE_TOTAL").count()+1,stoppedPeer.get("W3/ROPE_TOTAL").count());
        frame(tracker,6,"1.40",Set.of(1,3,4),true,true);
        assertEquals(stoppedPeer.get(system).count()+1,spool.loadTracking("site").active().snapshot().measures().get(system).count());
        // 二号一直健康，切换其他轴的参考不会封口二号。让其独立窗口也结束再核对。
        frame(tracker,7,"1.50",Set.of(1,2,3,4),true,true);
        var queued=writes.stream().filter(Write::detailWork).flatMap(w->w.additionalFrames().stream())
                .filter(f->f.sequence()==4).toList();
        var owned=spool.loadOwnedFrames(established.snapshot().recordCode()).stream().filter(f->f.sequence()==4)
                .flatMap(f->f.detailPoints().keySet().stream()).collect(java.util.stream.Collectors.toSet());
        assertEquals(Set.of(1,2,3,4),owned);
        for (int slot:List.of(1,2,3,4)) {
            var frame=queued.stream().filter(f->f.detailPoints().containsKey(slot)).findFirst().orElseThrow();
            var point=frame.detailPoints().get(slot);
            assertEquals(Set.of("S"+(2*slot-1),"S"+(2*slot)),point.sensors());
            assertEquals(slot==2?2:1,point.heightReferenceSlot());
            assertEquals(0,new BigDecimal("1.20").compareTo(point.height()));
            if (slot>=3) {
                assertNull(frame.sample().winches().get(slot-1).heightMeters());
                assertNull(point.speed());
            }
        }
    }

    private static void checkPartialChannels(PlcDeviceSnapshotBo original,TelemetrySample converted) {
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        for (var p:original.points()) {
            if ("S5".equals(p.sensorId()) || "S6".equals(p.sensorId())) {
                // Both carry nonzero payloads. One is stale, the other explicitly invalid.
                var stale="S5".equals(p.sensorId());
                points.add(new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),
                        p.winchId(),p.unit(),p.activeValue(),p.value(),stale,p.rawValue(),
                        stale?p.observedAt().minusSeconds(6):p.observedAt()));
            } else points.add(p);
        }
        var input=new PlcDeviceSnapshotBo(original.deviceId(),true,original.sequence(),original.sampledAt(),points,
                true,original.sampledAt(),new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"s",1L,null,
                Set.of(PlcReadGroup.SENSOR_FORCE,PlcReadGroup.HEIGHT_SPEED),null,1L));
        var safe=SamplingEvidence.currentRoundForces(input,converted);
        assertNull(safe.winchRopeForce("W3",false));
        assertNull(safe.systemTotalTension());
        assertNotNull(safe.winchRopeForce("W4",false));
        assertTrue(safe.winches().stream().allMatch(w->!w.torqueValid() && w.torqueKg()==null));
    }

    private PlcDeviceSnapshotBo frame(RunHistoryTracker tracker,int seq,String height,Set<Integer> missing,boolean up,boolean fourthUp) {
        var at=start.plusSeconds(seq);
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(point("operationMode",1,null,null,"",1,at));
        points.add(point("systemState",1,null,null,"",up||descending?1:2,at));
        points.add(point("cycleCompleted",1,null,null,"",completed?1:0,at));
        points.add(point("automaticCycleActive",1,null,null,"",up?1:0,at));
        for (int slot=1;slot<=4;slot++) {
            var id="W"+slot;
            points.add(point("winchUp",slot,id,null,"",up && (slot!=4 || fourthUp)?1:0,at));
            points.add(point("winchDown",slot,id,null,"",descending?1:0,at));
            if (!speedReadings.isEmpty() && (speedReadings.containsKey(id) || up && (slot!=4 || fourthUp) || descending)) {
                String name="winchSpeed"+slot;
                if(config.getPoints().stream().noneMatch(p->name.equals(p.getId()))) {
                    var mapping=new PlcAccessProperties.Point();
                    mapping.setId(name);mapping.setField("winchSpeed");mapping.setIndex(slot);
                    mapping.setWinchId(id);mapping.setUnit("m/min");mapping.setEnabled(true);
                    mapping.setDataType(PlcAccessProperties.DataType.INT16);
                    mapping.setFunctionCode(3);mapping.setAddress(84+slot);
                    config.getPoints().add(mapping);
                }
                var speed=new BigDecimal(speedReadings.getOrDefault(id,"0"));
                points.add(new PlcDeviceSnapshotBo.Point(name,"winchSpeed",slot,null,null,id,"m/min",null,
                        speed,true,speed.movePointRight(2),at));
            }
            if(includeRawCounts && !missing.contains(slot)) points.add(point("encoderCount",slot,id,null,"count",1000+seq,at));
            if (missing.contains(slot)) points.add(point("encoderCount",slot,id,null,"count",0,at));
            else points.add(new PlcDeviceSnapshotBo.Point("height"+slot,"winchHeight",slot,null,null,id,"m",null,
                    new BigDecimal(height),true,new BigDecimal(height),at));
            if (withoutForce.contains(slot)) continue;
            for(int sensor=2*slot-1;sensor<=2*slot;sensor++)
                points.add(point("ropeTension",sensor,id,"S"+sensor,"kg",forceBase+forceStep*seq+sensor,at));
            points.add(point("winchTorque",slot,id,null,"kg",100,at));
        }
        var raw=new PlcDeviceSnapshotBo("site",true,seq,at,points,true,at,new PlcAcquisition(PlcAcquisition.Group.RUNTIME,
                "s",1L,null,Set.of(PlcReadGroup.HEIGHT_SPEED,PlcReadGroup.MOTOR_FORCE,PlcReadGroup.SENSOR_FORCE,PlcReadGroup.RUN_STATE),null,1L));
        var converted=converter.toRealtime(raw,previous,config,Map.of(),null);
        var sample=forces.apply(raw,speeds.resolve(raw,converted,config,null),previous,policy);
        tracker.accept(raw,sample,config,Map.of(),false,null,false,0L,null,writes::add);
        previous=sample;
        return raw;
    }

    private static PlcDeviceSnapshotBo.Point point(String field,int slot,String device,String sensor,String unit,int value,Instant at) {
        return new PlcDeviceSnapshotBo.Point(field+slot,field,slot,sensor,sensor,device,unit,BigDecimal.ONE,
                BigDecimal.valueOf(value),true,BigDecimal.valueOf(value),at);
    }
}
