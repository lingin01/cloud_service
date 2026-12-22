package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcEngineering;
import com.company.project.presentation.web.PageSnapshotConverter;
import com.company.project.repository.device.DeviceManager;
import com.company.project.service.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RealtimeEncoderFilteringTest {
    private static BigDecimal n(long v){return BigDecimal.valueOf(v);}
    private static PlcAccessProperties.Device configuration(String device) {
        var d=new PlcAccessProperties.Device();d.setId(device);d.setEnabled(true);
        d.setHeightMin(BigDecimal.ZERO);d.setHeightMax(n(27));
        d.setEncoderBottomCounts(Map.of(1,n(1000),2,n(2000),3,n(3000),4,n(4000)));return d;
    }
    private static PlcDeviceSnapshotBo.Point point(String field,int i,long value) {
        int axis="ropeTension".equals(field)?(i-1)/2+1:i;
        return new PlcDeviceSnapshotBo.Point(field+i,field,i,"R"+i,"S"+i,"W"+axis,"kg",BigDecimal.ONE,n(value),true,n(value));
    }
    private static PlcDeviceSnapshotBo raw(String device,long seq,Set<Integer> zeros) {
        var p=new ArrayList<PlcDeviceSnapshotBo.Point>();p.add(point("systemState",1,1));p.add(point("fault",1,0));
        p.add(point("automaticCycleActive",1,seq==1?0:1));p.add(point("cycleCompleted",1,0));
        for(int i=1;i<=4;i++) {
            p.add(point("encoderCount",i,zeros.contains(i)?0:i*1000+seq*100));
            p.add(point("winchUp",i,1));p.add(point("winchDown",i,0));p.add(point("axisRunSeconds",i,seq));
            p.add(point("winchTorque",i,100+seq));
        }
        for(int i=1;i<=8;i++)p.add(point("ropeTension",i,200+seq));
        return new PlcDeviceSnapshotBo(device,true,seq,Instant.EPOCH.plusSeconds(seq),p);
    }
    private static PageSystemBo system(String device) {
        var winches=new ArrayList<PageSystemBo.Winch>();
        for(int i=1;i<=4;i++) {
            var sensors=new ArrayList<PageSystemBo.Sensor>();
            for(int rope=1;rope<=2;rope++) {
                int slot=(i-1)*2+rope;
                sensors.add(new PageSystemBo.Sensor("S"+slot,"传感器"+slot,"S"+slot,"R"+slot,rope));
            }
            winches.add(new PageSystemBo.Winch("WJ"+i,"动力"+i,"W"+i,i,sensors));
        }
        return new PageSystemBo("SYS-"+device,"系统",device,winches,Set.of());
    }
    @Test void archiveArrivingAfterTheFirstPartialFrameCannotReplaceNewerRealMeasurements() throws Exception {
        var converter=new CleaningDeviceConverter();
        var source=configuration("A");
        var raw=raw("A",20,Set.of(4));
        var at=raw.sampledAt().minusMillis(320);
        var stamped=raw.points().stream().map(p ->new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),
                p.ropeId(),p.sensorId(),p.winchId(),p.unit(),p.activeValue(),p.value(),p.valid(),p.rawValue(),at)).toList();
        var frame=new PlcDeviceSnapshotBo("A",true,20,raw.sampledAt(),stamped);
        var actual=converter.toRealtime(frame,null,source);
        var cache=new HomeMeasuredHeights();
        var seen=LastMeasuredHeight.fromRaw(frame,actual,source);
        assertEquals(at,seen.get("W3").observedAt());
        assertFalse(seen.containsKey("W4"));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var oldTask=new com.company.project.domain.bo.telemetry.RunHistoryBo.Write("session","A",20,raw.sampledAt(),actual,null,null,List.of());
        var oldJson=mapper.writeValueAsString(oldTask);
        assertFalse(mapper.readTree(oldJson).has("measuredHeights"));
        assertNull(mapper.readValue(oldJson,oldTask.getClass()).measuredHeights());
        var newTask=oldTask.withMeasuredHeights(seen);
        assertEquals(seen,mapper.readValue(mapper.writeValueAsString(newTask),oldTask.getClass()).measuredHeights());
        assertEquals(Map.of(),mapper.readValue(mapper.writeValueAsString(oldTask.withMeasuredHeights(Map.of())),oldTask.getClass()).measuredHeights());
        cache.observe("A",seen);
        var thirdOld=new LastMeasuredHeight(n(5),at.minusSeconds(1));
        var fourthOld=new LastMeasuredHeight(n(7),at.minusSeconds(2));
        var known=cache.latest("A",Map.of("W3",thirdOld,"W4",fourthOld));
        assertEquals(seen.get("W3"),known.get("W3"));
        assertEquals(fourthOld,known.get("W4"));
        assertTrue(cache.latest("B",Map.of()).isEmpty());
        cache.observe("A",Map.of("W3",thirdOld));
        assertEquals(seen.get("W3"),cache.latest("A",Map.of()).get("W3"));
        assertNull(actual.winches().get(3).heightMeters());
    }
    private static TelemetrySample accept(CleaningSystemState state,CleaningDeviceConverter converter,PlcDeviceSnapshotBo raw) {
        var previous=state.latest(raw.deviceId()).orElse(null);
        raw=HistoryTestBatch.automatic(raw);
        var sample=new ForceDisplayResolver().apply(raw,converter.toRealtime(raw,previous,configuration(raw.deviceId())),
                previous,HistoryTestBatch.FORCES);
        state.update(sample,raw);return sample;
    }
    @Test void retainsTheLastDisplayedPeerForMoreThanTenSecondsAndSwitchesBackToEachOwnHeight() {
        var state=new CleaningSystemState();
        var converter=new CleaningDeviceConverter();
        var pages=new PageSnapshotConverter();
        var source=configuration("A");
        var last=new ArrayList<BigDecimal>();
        for (int seq=1;seq<=17;seq++) {
            Set<Integer> invalid=switch (seq) {
                case 1,17 -> Set.of();
                case 2 -> Set.of(3,4);
                case 3 -> Set.of(1);
                case 4 -> Set.of(1,2,4);
                default -> Set.of(1,2,3,4);
            };
            var raw=HistoryTestBatch.automatic(raw("A",seq,invalid));
            var sample=converter.toRealtime(raw,state.latest("A").orElse(null),source);
            assertTrue(state.update(sample,raw,source,null));
            var page=pages.home(system("A"),state.display("A"),state.heights("A",Map.of()));
            int donor=seq==4?3:seq==3?2:1;
            for (int slot=1;slot<=4;slot++) {
                var card=page.winches().get(slot-1);
                if (invalid.size()==4) {
                    assertEquals("LAST_KNOWN",card.heightQuality());
                    assertEquals(last.get(slot-1),card.currentHeight());
                    assertEquals(Instant.EPOCH.plusSeconds(4),state.heights("A",Map.of()).get("W"+slot).observedAt());
                } else {
                    int ref=invalid.contains(slot)?donor:slot;
                    assertEquals(ref==slot?"GOOD":"REFERENCE_W"+ref,card.heightQuality());
                    assertEquals(sample.winches().get(ref-1).heightMeters(),card.currentHeight());
                    if (seq==4) last.add(card.currentHeight());
                }
                if (invalid.contains(slot)) assertFalse(state.latest("A").orElseThrow().winches().get(slot-1).heightValid());
            }
            assertEquals(page.winches().get(0).currentHeight(),page.systemCurrentHeight());
        }
    }

    @Test void allFourFrozenHoldOnlyHeightsAndKeepLiveForcesAcrossRecovery() {
        var state=new CleaningSystemState();
        var converter=new CleaningDeviceConverter();
        var pages=new PageSnapshotConverter();
        var source=configuration("A");
        BigDecimal previousTotal=null;
        for(int seq=1;seq<=20;seq++) {
            var input=raw("A",seq,Set.of());
            var stamped=new ArrayList<PlcDeviceSnapshotBo.Point>();
            for(var p:input.points()) {
                BigDecimal value=p.value();
                if("encoderCount".equals(p.field())) {
                    int count=p.index()*1000+100;
                    if(seq>=19 && p.index()==2) count+=10*(seq-18);
                    value=n(count);
                }
                stamped.add(new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),
                        p.winchId(),p.unit(),p.activeValue(),value,p.valid(),value,input.sampledAt()));
            }
            var frame=HistoryTestBatch.automatic(new PlcDeviceSnapshotBo("A",true,seq,input.sampledAt(),stamped));
            var prev=state.latest("A").orElse(null);
            var sample=new ForceDisplayResolver().apply(frame,converter.toRealtime(frame,prev,source),prev,HistoryTestBatch.FORCES);
            assertTrue(state.update(sample,frame,source,null));
            var display=state.display("A").orElseThrow();
            var last=state.heights("A",Map.of());
            var page=pages.home(system("A"),Optional.of(display),last);
            assertEquals(seq,display.sequence());
            assertEquals(input.sampledAt(),page.updatedAt());
            assertEquals(sample.systemTotalTension(),page.totalTension());
            assertNotEquals(previousTotal,page.totalTension());
            previousTotal=page.totalTension();
            for(int i=0;i<4;i++) {
                assertEquals(sample.winches().get(i).torqueKg(),page.winches().get(i).torqueForce());
                assertEquals(sample.winches().get(i).direction(),display.winches().get(i).direction());
                assertEquals(sample.status(),display.status());
                assertNotNull(page.winches().get(i).currentHeight());
                if(seq>=5 && seq<=18) {
                    assertFalse(display.winches().get(i).heightValid());
                    assertEquals("LAST_KNOWN",page.winches().get(i).heightQuality());
                    assertTrue(last.get("W"+(i+1)).observedAt().isBefore(input.sampledAt()));
                }
                if(seq>=19) {
                    assertEquals(i==1?"GOOD":"REFERENCE_W2",page.winches().get(i).heightQuality());
                    assertEquals(sample.winches().get(1).heightMeters(),page.winches().get(i).currentHeight());
                }
            }
        }
    }

    @Test void repeatedZerosHoldDisplayedHeightAndSpeedWhileActualSamplesAndOtherReadingsAdvance() {
        var state=new CleaningSystemState();var converter=new CleaningDeviceConverter();var pages=new PageSnapshotConverter();
        accept(state,converter,raw("A",1,Set.of()));accept(state,converter,raw("A",2,Set.of()));
        var before=pages.home(system("A"),state.realtime("A"));assertNotNull(before.averageSpeed());
        for(int seq=3;seq<=5;seq++) {
            var actual=accept(state,converter,raw("A",seq,Set.of(1,2,3,4)));
            var display=state.realtime("A").orElseThrow();var page=pages.home(system("A"),Optional.of(display));
            assertNull(actual.ringHeightMeters());assertFalse(actual.heightValid());
            assertTrue(actual.retainedRealtimeValues().isEmpty());assertSame(actual,state.latest("A").orElseThrow());
            assertEquals(before.systemCurrentHeight(),page.systemCurrentHeight());assertEquals(before.averageSpeed(),page.averageSpeed());
            assertEquals(actual.sampledAt(),page.updatedAt());assertEquals(actual.systemTotalTension(),page.totalTension());
            assertNotEquals(before.totalTension(),page.totalTension());
            for(int i=0;i<4;i++) {
                assertEquals(before.winches().get(i).currentHeight(),page.winches().get(i).currentHeight());
                assertEquals(before.winches().get(i).speed(),page.winches().get(i).speed());
                assertEquals("AXIS",page.winches().get(i).speedSource());
                assertEquals("LAST_KNOWN",page.winches().get(i).speedQuality());
                assertEquals(before.winches().get(i).speedObservedAt(),page.winches().get(i).speedObservedAt());
                assertNull(actual.winches().get(i).heightMeters());assertFalse(display.winches().get(i).heightValid());
                assertEquals(actual.winches().get(i).torqueKg(),page.winches().get(i).torqueForce());
            }
        }
    }
    @Test void firstZeroDoesNotInventDataAndRecoveryUpdatesImmediatelyWithoutCrossingTheGapForSpeed() {
        var state=new CleaningSystemState();var converter=new CleaningDeviceConverter();var pages=new PageSnapshotConverter();
        accept(state,converter,raw("A",1,Set.of(1,2,3,4)));
        assertNull(state.realtime("A").orElseThrow().ringHeightMeters());
        assertNull(pages.home(system("A"),state.realtime("A")).systemCurrentHeight());
        accept(state,converter,raw("A",2,Set.of()));var before=accept(state,converter,raw("A",3,Set.of()));
        accept(state,converter,raw("A",4,Set.of(1,2,3,4)));
        var fresh=accept(state,converter,raw("A",5,Set.of()));var display=state.realtime("A").orElseThrow();
        assertEquals(fresh.ringHeightMeters(),display.ringHeightMeters());assertNotEquals(before.ringHeightMeters(),display.ringHeightMeters());
        assertTrue(fresh.winches().stream().noneMatch(TelemetrySample.WinchSample::speedValid));
        for(int i=0;i<fresh.winches().size();i++) {
            assertEquals(before.winches().get(i).speed(),display.winches().get(i).speed());
            assertTrue(display.retainedRealtimeValues().contains(display.winches().get(i).winchId()+"/SPEED"));
        }
        var next=accept(state,converter,raw("A",6,Set.of()));assertTrue(next.winches().stream().allMatch(TelemetrySample.WinchSample::speedValid));
    }
    @Test void homeBorrowsCurrentPeerWithoutChangingRawHeightValidity() {
        var state = new CleaningSystemState(); var converter = new CleaningDeviceConverter(); var pages = new PageSnapshotConverter();
        var system = system("A");
        var partial = accept(state, converter, raw("A",1,Set.of(3,4)));
        var first = pages.home(system,state.realtime("A"));
        assertNull(partial.ringHeightMeters()); // 原始四轴平均仍要求齐全。
        assertEquals(partial.winches().get(0).heightMeters(), first.systemCurrentHeight());
        assertEquals("GOOD",first.systemHeightQuality());
        for (int i : List.of(2,3)) {
            assertEquals(first.systemCurrentHeight(),first.winches().get(i).currentHeight());
            assertEquals("REFERENCE_W1",first.winches().get(i).heightQuality());
        }
        var all = accept(state,converter,raw("A",2,Set.of()));
        var next = accept(state,converter,raw("A",3,Set.of(3,4)));
        var home = pages.home(system,state.realtime("A"));
        assertEquals("3",home.sequence());
        assertEquals(next.sampledAt(),home.updatedAt());
        assertEquals(next.winches().get(0).heightMeters(),home.systemCurrentHeight());
        assertNotEquals(first.systemCurrentHeight(),home.systemCurrentHeight());
        assertEquals("GOOD",home.winches().get(1).heightQuality());
        for (int i : List.of(2,3)) {
            assertEquals(home.systemCurrentHeight(),home.winches().get(i).currentHeight());
            assertEquals("REFERENCE_W1",home.winches().get(i).heightQuality());
            assertFalse(next.winches().get(i).heightValid());
        }
        assertEquals(8,next.validTensionCount());
        accept(state,converter,raw("A",4,Set.of(1)));
        var held = pages.home(system,state.realtime("A"));
        assertEquals(held.winches().get(1).currentHeight(),held.systemCurrentHeight());
        assertEquals("REFERENCE_W2",held.systemHeightQuality());
        assertEquals("GOOD",held.winches().get(2).heightQuality());
        var manual=com.company.project.domain.bo.OperationMode.MANUAL;
        var separate=pages.home(system,state.realtime("A").map(s->s.withForcePolicy(manual,manual,s.sampledAt(),1L)));
        assertEquals("REFERENCE_W2",separate.systemHeightQuality());
        accept(state,converter,raw("A",5,Set.of(1,2,3,4)));
        var missing=pages.home(system,state.realtime("A"));
        assertTrue(missing.winches().stream().noneMatch(w->w.heightQuality().startsWith("REFERENCE_")));
        accept(state,converter,raw("A",6,Set.of()));
        assertEquals("GOOD",pages.home(system,state.realtime("A")).systemHeightQuality());
    }
    @Test void oneZeroOnlyRetainsTheAffectedWinchAndDoesNotBorrowFromAnotherDevice() {
        var state=new CleaningSystemState();var converter=new CleaningDeviceConverter();
        var before=accept(state,converter,raw("A",1,Set.of()));accept(state,converter,raw("B",20,Set.of()));
        var actual=accept(state,converter,raw("A",2,Set.of(3)));var display=state.realtime("A").orElseThrow();
        assertEquals(before.winches().get(2).heightMeters(),display.winches().get(2).heightMeters());
        for(int i:List.of(0,1,3))assertEquals(actual.winches().get(i).heightMeters(),display.winches().get(i).heightMeters());
        assertEquals(before.ringHeightMeters(),display.ringHeightMeters());assertNull(actual.ringHeightMeters());
        var firstZero=accept(state,converter,raw("C",1,Set.of(1,2,3,4)));assertNull(state.realtime("C").orElseThrow().ringHeightMeters());
        assertEquals(firstZero,state.realtime("C").orElseThrow());
    }
    private static CleaningServiceImpl historyService(CleaningStatisticsService statistics) {
        var devices=mock(DeviceManager.class);
        var config=configuration("A");
        config.setConfigurationVersion(1L);
        config.setEncoderReferenceHeight(BigDecimal.ONE);
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(PlcEngineering.height(config,1,n(4200)));
        when(devices.activeDevice("A")).thenReturn(Optional.of(config));
        when(devices.captureMapping(any())).thenReturn(Optional.of(config));
        when(statistics.runtimeEnabled()).thenReturn(true);
        when(statistics.workTimingCutoverMs("A")).thenReturn(Long.MAX_VALUE);
        when(statistics.runtimeConfiguration("A")).thenReturn(Map.of("forceDisplaySettings",HistoryTestBatch.FORCES));
        return new CleaningServiceImpl(devices,mock(CleaningCommandService.class),statistics);
    }

    // 每秒约 10 cm，先上行四步再返回底部，按本测试覆盖的旧版行程规则停稳两分钟结轮。
    private static PlcDeviceSnapshotBo travel(int seq,Set<Integer> zeros,boolean jump) {
        int step=Math.max(0,4-Math.abs(5-seq));
        var source=raw("A",seq,zeros);
        var points=source.points().stream().map(p->{
            if (!"encoderCount".equals(p.field())) return p;
            int slot=p.index();
            long count=zeros.contains(slot)?0:jump && slot==3?11000:slot*1000L+800L*step;
            return point("encoderCount",slot,count);
        }).toList();
        int direction=seq<=1 || seq>9?0:seq<=5?1:-1;
        return HistoryTestBatch.travel(new PlcDeviceSnapshotBo("A",true,seq,source.sampledAt(),points),direction);
    }

    private static com.company.project.domain.bo.telemetry.RunHistoryBo.Write finishRound(
            CleaningServiceImpl service,CleaningStatisticsService statistics) {
        for (int seq=4;seq<=130;seq++) service.acceptDeviceSnapshot(travel(seq,Set.of(),false));
        var writes=org.mockito.ArgumentCaptor.forClass(com.company.project.domain.bo.telemetry.RunHistoryBo.Write.class);
        verify(statistics,atLeastOnce()).acceptRuntimeWrite(writes.capture());
        var completed=writes.getAllValues().stream().filter(w->w.run()!=null).toList();
        assertEquals(1,completed.size());
        var saved=completed.get(0);
        assertEquals("NORMAL_COMPLETED",saved.run().result());
        assertNotNull(saved.run().displayedTotal(), "四机结轮后应有整轮同期总力");
        for (int slot=1;slot<=4;slot++) for(int rope=1;rope<=2;rope++) {
            var force=saved.run().displayedForce("W"+slot,"ROPE"+rope);
            assertNotNull(force,"单绳上行摘要缺失 W"+slot+"/ROPE"+rope);
            assertTrue(force.maximum().compareTo(force.minimum())>=0);
        }
        assertTrue(Boolean.TRUE.equals(saved.run().configuration().get("hasDataGap")));
        assertTrue(saved.additionalFrames().stream().anyMatch(f->f.sequence()==2 && !f.detailPoints().isEmpty()));
        return saved;
    }

    @Test void serviceOmitsZeroEncoderValuesFromHistoryAndReturnsRetentionOnlyForRealtime() {
        var statistics=mock(CleaningStatisticsService.class);
        var service=historyService(statistics);
        service.acceptDeviceSnapshot(travel(1,Set.of(),false));
        service.acceptDeviceSnapshot(travel(2,Set.of(),false));
        var before=service.latest("A").orElseThrow();
        service.acceptDeviceSnapshot(travel(3,Set.of(1,2,3,4),false));
        assertNotNull(before.ringHeightMeters());
        assertEquals(before.ringHeightMeters(),service.latest("A").orElseThrow().ringHeightMeters());
        var samples=org.mockito.ArgumentCaptor.forClass(TelemetrySample.class);
        verify(statistics,times(3)).acceptSample(samples.capture());
        var actual=samples.getValue();
        assertNull(actual.ringHeightMeters());
        assertTrue(actual.retainedRealtimeValues().isEmpty());
        assertEquals(8,actual.validTensionCount());
        assertEquals(0,n(1624).compareTo(actual.systemTotalTension()));
        assertTrue(RunHistoryTracker.completeRunForce(actual));
        var partial=new java.util.ArrayList<>(actual.ropes());
        var unavailable=partial.get(0);
        partial.set(0,new TelemetrySample.RopeSample(unavailable.ropeId(),unavailable.sensorId(),
                unavailable.winchId(),null,false,null,null,null,"INVALID_RAW"));
        assertFalse(RunHistoryTracker.completeRunForce(actual.withRopeValidity(partial)));
        partial.remove(0);
        assertFalse(RunHistoryTracker.completeRunForce(actual.withRopeValidity(partial)));
        var saved=finishRound(service,statistics);
        assertTrue(saved.additionalFrames().stream().noneMatch(f->f.sequence()==3),
                "四轴均缺测时不能使用实时保留高度生成历史代表点");
    }

    @Test void serviceOmitsJumpingEncoderOnlyForTheAffectedWinch() {
        var statistics=mock(CleaningStatisticsService.class);
        var service=historyService(statistics);
        service.acceptDeviceSnapshot(travel(1,Set.of(),false));
        service.acceptDeviceSnapshot(travel(2,Set.of(),false));
        var before=service.latest("A").orElseThrow();
        service.acceptDeviceSnapshot(travel(3,Set.of(),true));
        assertEquals(before.winches().get(2).heightMeters(),service.latest("A").orElseThrow().winches().get(2).heightMeters());
        var samples=org.mockito.ArgumentCaptor.forClass(TelemetrySample.class);
        verify(statistics,times(3)).acceptSample(samples.capture());
        var gap=samples.getValue();
        assertNull(gap.winches().get(2).heightMeters());
        assertNull(gap.winches().get(2).speed());
        assertTrue(gap.winches().get(2).torqueValid());
        assertEquals(8,gap.validTensionCount());
        var saved=finishRound(service,statistics);
        var partial=saved.additionalFrames().stream().filter(f->f.sequence()==3).findFirst().orElseThrow();
        assertEquals(Set.of(1,2,3,4),partial.detailPoints().keySet());
        assertEquals(1,partial.detailPoints().get(3).heightReferenceSlot());
        assertEquals(partial.sample().winches().get(0).heightMeters().setScale(6,java.math.RoundingMode.HALF_UP),partial.detailPoints().get(3).height());
        assertFalse(partial.selections().containsKey(3));
        assertNull(partial.sample().winches().get(2).heightMeters());
        assertTrue(saved.additionalFrames().stream().anyMatch(f->f.sequence()==4 && f.detailPoints().containsKey(3)));
    }
    @Test void retentionMetadataIsMemoryOnlyAndDoesNotChangeSerializedHistorySchema()throws Exception {
        var state=new CleaningSystemState();var converter=new CleaningDeviceConverter();
        var actual=accept(state,converter,raw("A",1,Set.of()));accept(state,converter,raw("A",2,Set.of(1,2,3,4)));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var encoded=mapper.writeValueAsString(state.realtime("A").orElseThrow());assertFalse(encoded.contains("retainedRealtimeValues"));
        var restored=mapper.readValue(mapper.writeValueAsString(actual),TelemetrySample.class);
        assertEquals(actual,restored);assertTrue(restored.retainedRealtimeValues().isEmpty());
    }
    @Test void disconnectAfterAZeroKeepsDisplayedMeasurementsWhileReportingOffline() {
        var state=new CleaningSystemState();var converter=new CleaningDeviceConverter();var pages=new PageSnapshotConverter();
        accept(state,converter,raw("A",1,Set.of()));accept(state,converter,raw("A",2,Set.of()));
        var before=pages.home(system("A"),state.realtime("A"));accept(state,converter,raw("A",3,Set.of(1,2,3,4)));
        var next=raw("A",4,Set.of(1,2,3,4));
        accept(state,converter,new PlcDeviceSnapshotBo(next.deviceId(),false,next.sequence(),next.sampledAt(),next.points()));
        var offline=pages.home(system("A"),state.realtime("A"));
        assertFalse(offline.online());assertEquals("OFFLINE",offline.systemStatus());
        assertEquals(before.systemCurrentHeight(),offline.systemCurrentHeight());assertEquals(before.averageSpeed(),offline.averageSpeed());
        for(int i=0;i<4;i++)assertEquals(before.winches().get(i).currentHeight(),offline.winches().get(i).currentHeight());
        assertNull(state.latest("A").orElseThrow().ringHeightMeters());
    }
}
