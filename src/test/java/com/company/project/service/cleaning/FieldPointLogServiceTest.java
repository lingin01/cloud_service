package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcPointEvidence;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.cleaning.OrdinaryWriteBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.service.CleaningStatisticsService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FieldPointLogServiceTest {
    static FieldPointLogService recordingService(CleaningStatisticsService stats, OrdinaryWriteBuffer queue) {
        var journal=mock(FieldEventJournal.class);
        doAnswer(call->{
            assertTrue(queue.offerLog(call.getArgument(0)));
            return null;
        }).when(journal).enqueue(any());
        return new FieldPointLogService(stats,journal,mock(BackgroundWorkerRegistrar.class));
    }

    @Test void retainsActualReadTimesAndResetsTheBaselineOnSessionChange() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        service.observe(snapshot("A",1,"1","1"));
        service.observe(snapshot("A",2,"1","1"));
        service.observe(snapshot("A",3,"2","0"));
        service.observe(snapshot("B",1,"2","1"));
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(3,logs.size());
        assertTrue(logs.get(0).beforeState().isEmpty());
        var change=logs.get(1);
        assertEquals(Instant.EPOCH.plusSeconds(2),change.beforeState().get("top").observedAt());
        assertEquals("1",change.beforeState().get("top").rawValue());
        assertEquals(Instant.EPOCH.plusSeconds(3),change.afterState().get("top").observedAt());
        assertEquals("2",change.afterState().get("top").rawValue());
        assertEquals("0",change.afterState().get("m15").rawValue());
        assertTrue(logs.get(2).beforeState().isEmpty());
    }

    @Test void scheduleChangesAreRecordedEvenInStandby() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"A",1L,null,Set.of(PlcReadGroup.RUN_STATE),null);
        for (int i=0;i<=5;i++) {
            var at=Instant.EPOCH.plusSeconds(i);
            service.observe(new PlcReadSnapshotDto("plc",true,i+1,at,List.of(
                    point("D20","nextStartHour","8",at),point("D21","nextStartMinute",i<2?"30":"45",at)),false,null,acq));
        }
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(2,logs.size());
        assertEquals(Set.of("D21"),logs.get(1).afterState().keySet());
        assertEquals(Instant.EPOCH.plusSeconds(2),logs.get(1).afterState().get("D21").since());
        assertEquals(Instant.EPOCH.plusSeconds(5),logs.get(1).observedAt());
        assertTrue(FieldEventJournal.describe(logs.get(1),null).contains("30 → 45"));
    }

    @Test void topWaitHasOneEntryAndOneExitEvenAcrossManyPeriodicIntervals() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"A",1L,null,Set.of(PlcReadGroup.RUN_STATE),null);
        for(int i=0;i<=65;i++) {
            var at=Instant.EPOCH.plusSeconds(i);
            var state=point("D201","systemState",i==0 || i==65 ? "1" : "7",at);
            service.observe(new PlcReadSnapshotDto("plc",true,i+1,at,List.of(state),false,null,acq));
        }
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(List.of("1","7","1"),logs.stream().map(l->l.afterState().get("D201").rawValue()).toList());
        assertEquals(Instant.EPOCH.plusSeconds(1),logs.get(1).afterState().get("D201").observedAt());
        assertEquals(Instant.EPOCH.plusSeconds(65),logs.get(2).afterState().get("D201").observedAt());
        assertTrue(FieldEventJournal.describe(logs.get(1),null).contains("顶部等待"));
        assertTrue(FieldEventJournal.describe(logs.get(2),null).contains("D201=7，持续 1分4秒，64000 毫秒"));
    }

    @Test void oldMappingUsesOriginalAddressAndCannotReplaceNewBaseline() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        service.observe(mapped(1,10L,103,10));
        service.observe(mapped(3,11L,113,30));
        service.observe(mapped(2,10L,103,20));
        service.observe(mapped(4,11L,113,40));
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(4,logs.size());
        assertTrue(logs.get(1).beforeState().isEmpty());
        assertEquals(103,logs.get(2).groups().get(PlcReadGroup.RUN_PARAMETERS).points().get(0).address());
        assertEquals(10L,logs.get(2).mappingVersion());
        assertEquals("30",logs.get(3).beforeState().get("top").rawValue());
        assertEquals(PlcReadGroup.RUN_PARAMETERS,logs.get(3).mainGroups().iterator().next());
    }

    @Test void oneSecondSampleKeepsFiftyPointsTogetherAndStoresThePriorPeriodicObservation() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("fieldLog",Map.of("enabled",true,"snapshotIntervalSeconds",1)));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        service.changeOnly=false; // 兼容仍需周期快照的部署。
        service.observe(periodic(1,1000,15));
        service.observe(periodic(2,1500,19));
        service.observe(periodic(3,2000,21));
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(2,logs.size());
        assertEquals(55,logs.get(0).afterState().size());
        var next=logs.get(1);
        assertEquals("POINT_SNAPSHOT",next.kind());
        assertEquals(54,next.afterState().size());
        assertEquals("15",next.beforeState().get("axis1").rawValue());
        assertEquals("21",next.afterState().get("axis1").rawValue());
        assertEquals(Instant.EPOCH.plusSeconds(1),next.beforeState().get("axis1").observedAt());
    }

    @Test void changeOnlyKeepsDiscreteTransitionsWithoutPeriodicMeasurements() {
        var stats=mock(CleaningStatisticsService.class);
        when(stats.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var queue=new OrdinaryWriteBuffer();
        var service=recordingService(stats,queue);
        service.observe(periodic(1,1000,20));
        service.observe(periodic(2,10000,21));
        var logs=new ArrayList<FieldPointLog>();
        queue.writeLogs(8,logs::add);
        assertEquals(1,logs.size());
        assertEquals("POINT_BASELINE",logs.get(0).kind());
        assertEquals(Set.of("m106"),logs.get(0).afterState().keySet());
        assertEquals(Set.of(PlcReadGroup.RUN_STATE),logs.get(0).groups().keySet());
        assertEquals(54,FieldPointLogService.groupSnapshots(periodic(3,11000,21))
                .get(PlcReadGroup.HEIGHT_SPEED).points().size());
    }

    private final OrdinaryWriteBuffer buffer=new OrdinaryWriteBuffer();
    private final CleaningStatisticsService statistics=mock(CleaningStatisticsService.class);
    private final FieldPointLogService recorder=recordingService(statistics,buffer);

    @Test void recordsBrakeAndBuzzerEdgesWithoutRepeatedLevelsOrPeriodicSnapshots() {
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("fieldLog",Map.of("enabled",false)));
        var names=List.of("一号电机抱闸","二号电机抱闸","三号电机抱闸","四号电机抱闸","蜂鸣器报警");
        int seq=0;
        for(int level:new int[]{0,0,1,1,0,0}) {
            var at=Instant.EPOCH.plusMillis(100L*++seq);
            var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
            for(int i=0;i<=5;i++) {
                String symbol="Y"+i;
                var evidence=new PlcPointEvidence(PlcReadGroup.FAULT_STATUS,symbol,64512+i,1,"BOOLEAN",
                        null,null,PlcPointEvidence.LogMode.NONE,null);
                var raw=BigDecimal.valueOf(level);
                points.add(new PlcReadSnapshotDto.PointValue("event-"+symbol,"fieldEvent_"+symbol,1,null,null,
                        null,null,BigDecimal.ONE,raw,true,raw,at,evidence));
            }
            var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"Y",1L,null,Set.of(PlcReadGroup.FAULT_STATUS),null);
            recorder.observe(new PlcReadSnapshotDto("plc",true,seq,at,points,false,null,acq));
        }
        var events=drain();
        assertEquals(List.of("POINT_BASELINE","POINT_CHANGE","POINT_CHANGE"),events.stream().map(FieldPointLog::kind).toList());
        assertTrue(events.stream().allMatch(e->e.afterState().size()==5));
        assertEquals(Set.of("Y0","Y1","Y2","Y3","Y4"),FieldEventJournal.firstOutputs(events.get(0)));
        assertTrue(FieldEventJournal.firstOutputs(events.get(1)).isEmpty());
        assertTrue(FieldEventJournal.firstOutputs(events.get(2)).isEmpty());
        var rising=FieldEventJournal.describe(events.get(1),null);
        var falling=FieldEventJournal.describe(events.get(2),null);
        var readable=String.join(" ",new FieldReading().lines(events.get(2),null));
        for(int i=0;i<5;i++) {
            assertTrue(rising.contains("Y"+i+" "+names.get(i)+" 0 → 1"),rising);
            assertTrue(falling.contains("Y"+i+" "+names.get(i)+" 1 → 0"),falling);
            assertTrue(readable.contains(names.get(i)+"（Y"+i+"）"),readable);
        }
        assertTrue(falling.contains("200 毫秒"),falling);
    }

    private PlcReadSnapshotDto schedule(long ms,String hour,String minute,String stage) {
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        return scheduleFrame(ms,hour,minute,stage);
    }

    static PlcReadSnapshotDto scheduleFrame(long ms,String hour,String minute,String stage) {
        var at=Instant.parse("2026-12-07T15:59:58Z").plusMillis(ms);
        var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
        points.add(point("hour","nextStartHour",hour,at));
        if (minute!=null) points.add(point("minute","nextStartMinute",minute,at));
        points.add(point("D201","systemState",stage,at));
        var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"A",1L,null,Set.of(PlcReadGroup.RUN_STATE),null);
        return new PlcReadSnapshotDto("plc",true,ms+1,at,points,false,null,acq);
    }

    private List<FieldPointLog> drain() {
        var logs=new ArrayList<FieldPointLog>();
        buffer.writeLogs(512,logs::add);
        return logs;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={0,2,3})
    void fastSwitchPollsOnlyLogTheBaselineAndObservedEdges(int changed) {
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var acq=new PlcAcquisition(PlcAcquisition.Group.ALARM,"A",1L,null,Set.of(PlcReadGroup.FAULT_STATUS),null);
        for (int i=0;i<=21;i++) {
            var at=Instant.EPOCH.plusMillis(i*50L);
            var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
            for (int x : List.of(0,2,3)) {
                var proof=new PlcPointEvidence(PlcReadGroup.FAULT_STATUS,"X"+x,20480+x,
                        2,"BOOLEAN",null,null,PlcPointEvidence.LogMode.CHANGE,null);
                var value=x==changed && i>0 && i<21 ? BigDecimal.ONE : BigDecimal.ZERO;
                points.add(new PlcReadSnapshotDto.PointValue("event-X"+x,"fieldEvent_X"+x,1,null,null,null,null,
                        BigDecimal.ONE,value,true,value,at,proof));
            }
            recorder.observe(new PlcReadSnapshotDto("plc",true,i+1,at,points,false,null,acq));
        }
        var events=drain();
        assertEquals(List.of("POINT_BASELINE","POINT_CHANGE","POINT_CHANGE"),events.stream().map(FieldPointLog::kind).toList());
        assertEquals(Set.of("event-X"+changed),events.get(1).afterState().keySet());
        assertEquals(Set.of("event-X"+changed),events.get(2).afterState().keySet());
        assertTrue(FieldEventJournal.describe(events.get(2),null).contains("X"+changed+"=1，持续 1秒，1000 毫秒"));
    }

    @Test void midnightIsOneConfirmedPairAndPartialReadBreaksContinuity() {
        recorder.observe(schedule(0,"23","59","7"));
        recorder.observe(schedule(1000,"0","0","7"));
        recorder.observe(schedule(2000,"0","0","7"));
        recorder.observe(schedule(3000,"0","0","7"));
        assertEquals(1,drain().size());
        recorder.observe(schedule(4000,"0","0","7"));
        var changed=drain().get(0);
        assertEquals(Set.of("hour","minute"),changed.beforeState().keySet());
        recorder.observe(schedule(5000,"0","1","7"));
        recorder.observe(schedule(6000,"0",null,"7"));
        recorder.observe(schedule(7000,"0","1","7"));
        recorder.observe(schedule(11000,"0","2","7"));
        var events=drain();
        assertEquals(List.of("SCHEDULE_FLUCTUATION","POINT_BASELINE","POINT_BASELINE"),
                events.stream().map(FieldPointLog::kind).toList());
        assertEquals("00:00",events.get(0).schedule().confirmed());
    }

    @Test void phaseExitAndSummarySurviveDiskRetryInSameBatch() {
        var disk=mock(FieldEventJournal.class);
        var recorder=new FieldPointLogService(statistics,disk,mock(BackgroundWorkerRegistrar.class));
        recorder.observe(schedule(0,"21","39","7"));
        recorder.observe(schedule(500,"21","40","7"));
        var exit=schedule(1000,"21","39","1");
        doThrow(new IllegalStateException("disk")).doNothing().when(disk).enqueue(argThat(e->e.schedule()!=null));
        assertThrows(IllegalStateException.class,()->recorder.observe(exit));
        recorder.observe(exit);
        recorder.observe(exit);
        verify(disk,times(2)).enqueue(argThat(e->e.schedule()!=null && e.schedule().transitions()==2));
        verify(disk,times(1)).enqueue(argThat(e->e.sequence()==1001 && e.afterState().containsKey("D201")
                && e.beforeState().get("D201").rawValue().equals("7")));
    }

    @Test void longOscillationHasBoundedSummariesAndShutdownFlushesTheTail() {
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("ordinaryLogEnabled",true));
        var start=schedule(0,"21","39","7");
        for (int i=0;i<=7200;i++) {
            var at=start.sampledAt().plusSeconds(i);
            recorder.observe(new PlcReadSnapshotDto("plc",true,i+1,at,List.of(
                    point("hour","nextStartHour","21",at),point("minute","nextStartMinute",i%2==0?"39":"40",at),
                    point("D201","systemState","7",at)),false,null,start.acquisition()));
        }
        recorder.stop();
        var all=drain();
        assertEquals(25,all.size());
        assertEquals(7200,all.stream().filter(e->e.schedule()!=null).mapToLong(e->e.schedule().transitions()).sum());
        assertTrue(new FieldReading().lines(all.get(24),null).get(0).contains("正常停服"));
        assertTrue(FieldEventJournal.describe(all.get(1),null).contains("最大 21:40"));
    }

    @Test void briefReturnsToTheSameSettingDoNotProduceSeparateEvents() {
        for (int i=0;i<=41;i++) recorder.observe(schedule(i*1000L,"21",i==4 || i==10?"40":"39","7"));
        var events=drain();
        assertEquals(2,events.size());
        assertEquals(4,events.get(1).schedule().transitions());
        assertEquals("21:39",events.get(1).schedule().confirmed());
        assertEquals("21:40",events.get(1).schedule().maximum());
    }

    @Test void disconnectFinishesWaveAndRestartsWithBaseline() {
        recorder.observe(schedule(0,"21","39","7"));
        recorder.observe(schedule(500,"21","40","7"));
        var lost=schedule(600,"21","40","7");
        recorder.observe(new PlcReadSnapshotDto("plc",false,lost.sequence(),lost.sampledAt(),List.of(),false,null,lost.acquisition()));
        recorder.observe(schedule(700,"21","40","7"));
        var events=drain();
        assertEquals(2,events.stream().filter(e->"LINK".equals(e.kind())).count());
        var changes=events.stream().filter(e->!"LINK".equals(e.kind())).toList();
        assertEquals(3,changes.size());
        assertEquals("通信断开",changes.get(1).schedule().reason());
        assertEquals("POINT_BASELINE",changes.get(2).kind());
    }

    @Test void readbacksAreKeptAndSameBatchStopIsImmediateDuringOscillation() {
        for (int i=0;i<3;i++) {
            var frame=schedule(i*100,"21",i==1?"40":"39","7");
            var at=frame.sampledAt();
            var ps=new ArrayList<>(frame.points());
            ps.add(point("top","settingsTopDwellRaw","120",at));
            var proof=new com.company.project.domain.bo.plc.PlcPointEvidence(PlcReadGroup.FAULT_STATUS,"X7",20487,
                    2,"BOOLEAN",null,null,com.company.project.domain.bo.plc.PlcPointEvidence.LogMode.CHANGE,null);
            var value=i==0?BigDecimal.ONE:BigDecimal.ZERO;
            ps.add(new PlcReadSnapshotDto.PointValue("stop","fieldEvent_X7",1,null,null,null,null,
                    BigDecimal.ONE,value,true,value,at,proof));
            var acquisition=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"A",1L,"request-"+i,
                    Set.of(PlcReadGroup.RUN_STATE,PlcReadGroup.RUN_PARAMETERS,PlcReadGroup.FAULT_STATUS),null);
            recorder.observe(new PlcReadSnapshotDto("plc",true,i+1,at,ps,false,null,acquisition));
        }
        var events=drain();
        assertEquals(3,events.size());
        var stop=events.get(1);
        assertEquals("POINT_CHANGE",stop.kind());
        assertEquals(Set.of("stop","top"),stop.afterState().keySet());
        assertEquals("0",stop.afterState().get("stop").rawValue());
        assertTrue(FieldEventJournal.describe(stop,null).contains("1 → 0"));
        assertTrue(new FieldReading().lines(stop,null).stream().anyMatch(s->s.contains("信号触发")));
        assertEquals("PARAMETER_READBACK",events.get(2).kind());
    }

    @Test void oldMappingCannotResetNewScheduleAndConfigurationSwitchEndsWindow() {
        for (long ms:new long[]{0,1000,2000,1500,3000,4000,5000,6000}) {
            var frame=schedule(ms,"21",ms<1000 || ms==2000?"39":"40","7");
            var acq=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"A",1L,null,Set.of(PlcReadGroup.RUN_STATE),null,
                    ms<2000?1L:2L);
            recorder.observe(new PlcReadSnapshotDto("plc",true,frame.sequence(),frame.sampledAt(),frame.points(),false,null,acq));
        }
        var events=drain();
        assertEquals(4,events.size());
        assertEquals("会话或配置切换",events.get(1).schedule().reason());
        assertEquals(2L,events.get(3).mappingVersion());
        assertEquals("40",events.get(3).afterState().get("minute").rawValue());
    }

    private static PlcReadSnapshotDto periodic(long seq,long ms,int value) {
        var at=Instant.EPOCH.plusMillis(ms);
        var points=new ArrayList<PlcReadSnapshotDto.PointValue>();
        points.add(point("m106","automaticCycleActive","1",at));
        for(int i=1;i<=54;i++) points.add(point("axis"+i,"winchSpeed",Integer.toString(value),at));
        var groups=Set.of(PlcReadGroup.RUN_STATE,PlcReadGroup.HEIGHT_SPEED);
        return new PlcReadSnapshotDto("plc",true,seq,at,points,false,null,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"P",2L,null,groups,null,10L));
    }

    private static PlcReadSnapshotDto mapped(long sequence,long version,int address,int value) {
        var at=Instant.EPOCH.plusSeconds(sequence);
        var group=PlcReadGroup.RUN_PARAMETERS;
        var evidence=new com.company.project.domain.bo.plc.PlcPointEvidence(group,"D"+address,address,3,"UINT16","min","INTEGER",
                com.company.project.domain.bo.plc.PlcPointEvidence.LogMode.CHANGE,null);
        var point=new PlcReadSnapshotDto.PointValue("top","settingsTopDwellRaw",1,null,null,null,"min",BigDecimal.ONE,
                BigDecimal.valueOf(value),true,BigDecimal.valueOf(value),at,evidence);
        return new PlcReadSnapshotDto("plc",true,sequence,at,List.of(point),false,null,
                new PlcAcquisition(PlcAcquisition.Group.CONTROL,"A",2L,null,Set.of(group),null,version));
    }

    private static PlcReadSnapshotDto snapshot(String session,long seq,String dwell,String stop) {
        var at=Instant.EPOCH.plusSeconds(seq);
        var acquisition=new PlcAcquisition(PlcAcquisition.Group.CONTROL,session,1L,null,
                Set.of(PlcReadGroup.RUN_PARAMETERS,PlcReadGroup.EMERGENCY_FEEDBACK),null);
        return new PlcReadSnapshotDto("plc",true,seq,at,List.of(point("top","settingsTopDwellRaw",dwell,at),
                point("m15","emergencyWriteValue",stop,at)),false,null,acquisition);
    }

    private static PlcReadSnapshotDto.PointValue point(String id,String field,String value,Instant at) {
        var number=new BigDecimal(value);
        return new PlcReadSnapshotDto.PointValue(id,field,1,null,null,null,null,BigDecimal.ONE,number,true,number,at);
    }
}
