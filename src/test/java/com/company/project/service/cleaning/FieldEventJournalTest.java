package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.*;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.service.CleaningStatisticsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FieldEventJournalTest {
    @TempDir Path dir;
    private FieldEventJournal journal() {
        return new FieldEventJournal(new ObjectMapper().findAndRegisterModules(),dir.toString(),dir.resolve("logs").toString());
    }

    @Test void textOnlySurvivesRestartAndReplayWithoutAnyDatabaseCall() throws Exception {
        var j=new FieldEventJournal(new ObjectMapper().findAndRegisterModules(),dir.toString(),dir.resolve("logs").toString());
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        for (int i=0;i<2;i++) {
            var service=new FieldPointLogService(stats,j,mock(BackgroundWorkerRegistrar.class));
            service.observe(sample(1,1));
            service.observe(sample(2,0));
            assertFalse(j.settledForArchive());
            journal().drain();
            assertTrue(j.settledForArchive());
        }
        var lines=Files.readAllLines(dir.resolve("logs/plc-events/2026-12-05.log"));
        assertEquals(2,lines.size());
        assertTrue(lines.get(1).contains("现场急停（X7=0）信号触发"));
    }
    private PlcReadSnapshotDto sample(int seq,Integer value) {
        var at=Instant.parse("2026-12-04T16:01:00Z").plusSeconds(seq);
        var n=value==null?null:BigDecimal.valueOf(value);
        var proof=new PlcPointEvidence(PlcReadGroup.FAULT_STATUS,"X7",20487,2,"BOOLEAN",null,null,PlcPointEvidence.LogMode.CHANGE,null);
        var p=new PlcReadSnapshotDto.PointValue("event-X7","fieldEvent_X7",1,null,null,null,null,BigDecimal.ONE,n,n!=null,n,at,proof);
        var acq=new PlcAcquisition(PlcAcquisition.Group.ALARM,"session",1L,null,Set.of(PlcReadGroup.FAULT_STATUS),null);
        return new PlcReadSnapshotDto("plc",true,seq,at,List.of(p),false,null,acq);
    }
    private static PlcReadSnapshotDto switches(int seq, int value) {
        var at=Instant.parse("2026-12-04T16:01:00Z").plusMillis(seq*50L);
        var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
        for (int x : List.of(0,2,3,4)) {
            var proof=new PlcPointEvidence(PlcReadGroup.FAULT_STATUS,"X"+x,20480+x,
                    2,"BOOLEAN",null,null,PlcPointEvidence.LogMode.CHANGE,null);
            var n=BigDecimal.valueOf(value);
            points.add(new PlcReadSnapshotDto.PointValue("event-X"+x,"fieldEvent_X"+x,1,null,null,null,null,
                    BigDecimal.ONE,n,true,n,at,proof));
        }
        var acq=new PlcAcquisition(PlcAcquisition.Group.ALARM,"session",1L,null,Set.of(PlcReadGroup.FAULT_STATUS),null);
        return new PlcReadSnapshotDto("plc",true,seq,at,points,false,null,acq);
    }
    @Test void fastInputsKeepBothEdgesInTextLogsWithOrdinaryLoggingOff() throws Exception {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("fieldLog",Map.of("enabled",false)));
        var journal=new FieldEventJournal(new ObjectMapper().findAndRegisterModules(),dir.toString(),dir.resolve("logs").toString());
        var service=new FieldPointLogService(stats,journal,mock(BackgroundWorkerRegistrar.class));
        service.offerCritical(switches(1,0));
        service.offerCritical(switches(2,1));
        service.offerCritical(switches(3,0));
        service.offerCritical(switches(4,0));
        ReflectionTestUtils.invokeMethod(service,"stageReads",128);
        journal.drain();
        var lines=Files.readAllLines(dir.resolve("logs/plc-events/2026-12-05.log"));
        assertEquals(3,lines.size());
        for (String name:List.of("X0 自动选择","X2 启动开关","X3 系统上电")) {
            assertTrue(lines.get(0).contains(name+" 首次发现 0"));
            assertTrue(lines.get(1).contains(name+" 0 → 1"));
            assertTrue(lines.get(2).contains(name+" 1 → 0"));
        }
        assertTrue(lines.stream().noneMatch(line->line.contains("X4")||line.contains("电机故障")));
        assertTrue(lines.get(2).contains("X2=1，持续 0.05秒"));
    }
    @Test void connectionRecoveryReestablishesTheSwitchBaselineEvenWhenOrdinaryLogsAreOff() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",false));
        var journal=mock(FieldEventJournal.class);
        var service=new FieldPointLogService(stats,journal,mock(BackgroundWorkerRegistrar.class));
        service.observe(switches(1,1));
        var lost=switches(2,1);
        service.observe(new PlcReadSnapshotDto("plc",false,2,lost.sampledAt(),List.of(),false,null,lost.acquisition()));
        service.observe(switches(3,0));
        var captor=org.mockito.ArgumentCaptor.forClass(FieldPointLog.class);
        verify(journal,times(2)).enqueue(captor.capture());
        var entries=captor.getAllValues();
        assertEquals(List.of("POINT_BASELINE","POINT_BASELINE"),entries.stream().map(FieldPointLog::kind).toList());
        var lines=new FieldReading().lines(entries.get(1),null);
        assertEquals(3,lines.size());
        assertTrue(lines.stream().allMatch(line->line.contains("首次读取")&&!line.contains("→")&&!line.contains("持续")));
        assertTrue(FieldFaultSignals.report(entries.get(1)).changes().isEmpty());
    }
    @Test void motorContextSurvivesOrdinaryLogSwitchAndOnlyUsesThisBatch() throws Exception {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",false));
        var journal=journal();
        var service=new FieldPointLogService(stats,journal,mock(BackgroundWorkerRegistrar.class));
        for(int seq=1;seq<=4;seq++){
            var base=sample(seq,1);
            var at=base.sampledAt();
            var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
            for(String s:List.of("M3","D126","D146","D166","D186","M10")){
                boolean valid=!(seq==4 && s.equals("D146"));
                BigDecimal n=!valid?null:((s.equals("M3") && seq>=2 && seq<4)||s.equals("D146")||s.equals("D186"))?BigDecimal.ONE:BigDecimal.ZERO;
                var proof=new PlcPointEvidence(PlcReadGroup.FAULT_STATUS,s,1,1,"BOOLEAN",null,null,PlcPointEvidence.LogMode.CHANGE,null);
                points.add(new PlcReadSnapshotDto.PointValue("id-"+s,"field-"+s,1,null,null,null,null,BigDecimal.ONE,n,valid,n,at,proof));
            }
            service.observe(new PlcReadSnapshotDto("plc",true,seq,at,points,false,null,base.acquisition()));
        }
        List<Path> pending;
        try (var files=Files.list(dir.resolve("plc-events"))) { pending=files.sorted().toList(); }
        assertEquals(3,pending.size());
        var mapper=new ObjectMapper().findAndRegisterModules();
        for(Path file:pending){
            var e=mapper.readValue(file.toFile(), FieldPointLog.class);
            assertFalse(e.afterState().containsKey("id-M10"));
            String message=FieldFaultSignals.report(e).text();
            var reading=new FieldReading().lines(e,null);
            if(e.sequence()==2)assertTrue(message.contains("动力2号、动力4号电机故障"));
            if(e.sequence()==4)assertTrue(message.contains("D146=缺测") && message.contains("信号解除"));
            if(e.sequence()==2)assertTrue(reading.stream().anyMatch(line->line.contains("电机总故障（M3）：0→1，信号触发，设备停机")));
            if(e.sequence()==4)assertTrue(reading.stream().anyMatch(line->line.contains("电机总故障（M3）：1→0，信号解除")
                    && line.contains("M3=1，持续 2秒")));
        }
        journal.drain();
        assertTrue(journal.settledForArchive());
        var lines=Files.readAllLines(dir.resolve("logs/plc-events/2026-12-05.log"));
        assertEquals(3,lines.size());
        assertTrue(lines.get(1).contains("动力2号、动力4号电机故障"));
        assertTrue(lines.get(2).contains("D146=缺测"));
    }
    @Test void missingIsNotReleaseAndReplayAfterDiskFailureIsIdempotent() throws Exception {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var journal=journal();
        var service=new FieldPointLogService(stats,journal,mock(BackgroundWorkerRegistrar.class));
        service.offerCritical(sample(1,1));
        service.offerCritical(sample(2,1));
        service.offerCritical(sample(3,null));
        service.offerCritical(sample(4,0));
        service.offerCritical(sample(5,1));
        service.offerCritical(sample(6,0));
        assertFalse(Files.exists(dir.resolve("plc-events")));
        assertFalse(service.settledForArchive());
        ReflectionTestUtils.invokeMethod(service,"stageReads",128);
        // 模拟目标不可写，交付失败不得确认队列文件。
        var blocked=Files.writeString(dir.resolve("logs"),"blocked");
        journal.drain();
        assertFalse(journal.settledForArchive());
        Files.delete(blocked);
        Path first;
        try (var files=Files.list(dir.resolve("plc-events"))) {
            var list=files.sorted().toList();
            assertEquals(4,list.size());
            first=list.get(0);
        }
        var replay=Files.readAllBytes(first);
        Path malformed=first.resolveSibling("000-damaged.json");
        Files.writeString(malformed,"{");
        var file=dir.resolve("logs/plc-events/2026-12-05.log");
        Files.createDirectories(file.getParent());
        Files.write(file,new byte[]{(byte)0xe4});
        journal().drain();
        assertFalse(Files.exists(first));
        assertTrue(Files.exists(malformed));
        assertFalse(service.settledForArchive());
        Files.write(first,replay);
        journal().drain();
        assertFalse(Files.exists(first));
        // 损坏记录占满整个窗口时，下一次扫描仍需处理后面的正常记录。
        for(int i=0;i<35;i++) Files.writeString(first.resolveSibling("000-bad-"+i+".json"),"{");
        Files.write(first,replay);
        var recovery=journal();
        recovery.drain();
        assertTrue(Files.exists(first));
        recovery.drain();
        assertFalse(Files.exists(first));
        assertTrue(Files.exists(malformed));
        assertFalse(service.settledForArchive());
        var lines=new String(Files.readAllBytes(file),java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        assertEquals(5,lines.size());
        assertTrue(lines.get(1).contains("现场急停（X7=1）信号未触发"));
        assertTrue(lines.get(2).contains("现场急停（X7=0）信号触发，观测有缺口"));
        assertTrue(lines.get(3).contains("轮号 未关联"));
        assertTrue(lines.get(3).contains("信号解除，X7=0 持续 1秒（1000 毫秒）"));
    }
}
