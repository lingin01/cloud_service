package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point;
import com.company.project.domain.bo.plc.PlcReadGroup;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

public class HistoricalRunReplayTest extends HistorySpoolTestSupport {
    private final java.util.List<ForceDetailSpool> open=new java.util.ArrayList<>();
    @org.junit.jupiter.api.AfterEach void closeJournals() throws java.io.IOException {
        for (var spool:open) spool.closeTravel();
    }
    public static final Instant START=Instant.parse("2026-11-27T05:00:00Z");

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1.50,1.40,3.05,1000","1,1,3,1300"})
    void durableTrackerRestoresOpenIdentityAndReplaysConclusionAfterInboxFailure(
            BigDecimal reference,BigDecimal bottom,BigDecimal top,int countsPerStep) {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=durableTracker(spool);
        var definition=mapping();
        definition.setConfigurationVersion(9L);
        definition.setVerifiedLowestHeight(reference);
        definition.setHeightMin(bottom);
        definition.setHeightMax(top);
        var frames=new ArrayList<PlcDeviceSnapshotBo>();
        for (int t=0;t<=27;t++) {
            int position=t<=12?t:t<=14?12:Math.max(0,26-t);
            int direction=t==0 || t==13 || t==14 || t==27?0:t<=12?1:3;
            frames.add(frame(t,position*countsPerStep,direction,0,t==0 || t==27?2:1,0));
        }
        for (int t=0;t<=10;t++) accept(tracker,definition,frames.get(t),write->assertNull(write.run()));
        var active=spool.loadTracking("plc-001").active();
        assertNotNull(active);
        assertEquals(START.plusSeconds(1),active.snapshot().startedAt());
        assertEquals(4,active.participants().size());
        assertEquals(0,bottom.compareTo(new BigDecimal(active.snapshot().configuration().get("heightMin").toString())));

        var resumed=durableTracker(spool);
        resumed.recoverIndependentDetails(write->assertNull(write.run()));
        var ascents=new ArrayList<Run>();
        for (int t=11;t<27;t++) accept(resumed,definition,frames.get(t),write->{if (write.run()!=null) ascents.add(write.run());});
        assertEquals(1,ascents.size());
        assertEquals("ASCENT_ARCHIVED",ascents.get(0).endReason());
        assertEquals(active.snapshot().recordCode(),ascents.get(0).recordCode());
        assertTrue(ascents.get(0).endedAt().isBefore(frames.get(15).sampledAt()));
        assertThrows(IllegalStateException.class,()->accept(resumed,definition,frames.get(27),write->{
            if (write.run()!=null) throw new IllegalStateException("fixture inbox unavailable");
        }));

        var writes=new ArrayList<com.company.project.domain.bo.telemetry.RunHistoryBo.Write>();
        var restarted=durableTracker(spool);
        restarted.recoverIndependentDetails(writes::add);
        var committed=writes.stream().filter(w->w.run()!=null).map(w->w.run()).toList();
        assertEquals(1,committed.size());
        assertEquals(active.snapshot().recordCode(),committed.get(0).recordCode());
        assertEquals("NORMAL_COMPLETED",committed.get(0).result());
        assertEquals(23_000L,committed.get(0).timing().motionMs());
        assertFalse(restarted.hasActiveRun("plc-001"));
    }

    @Test void anExpiredConfirmedRunHasNoInventedEnd() {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=durableTracker(spool);
        var definition=mapping();definition.setConfigurationVersion(9L);
        accept(tracker,definition,frame(0,0,0,0,2,0),write->{});
        accept(tracker,definition,frame(1,1000,1,0,1,0),write->{});
        var lost=frame(2,1000,0,0,1,0);
        var offline=new PlcDeviceSnapshotBo(lost.deviceId(),false,lost.sequence(),lost.sampledAt(),List.of(),false,null,lost.acquisition());
        accept(tracker,definition,offline,write->assertNull(write.run()));
        assertTrue(tracker.hasActiveRun("plc-001"));
        var saved=new ArrayList<Run>();
        tracker.expire(START.plusSeconds(1900),write->{if (write.run()!=null) saved.add(write.run());});
        assertEquals(1,saved.size());
        assertEquals("INTERRUPTED",saved.get(0).state());
        assertNull(saved.get(0).endedAt());
        assertNull(saved.get(0).result());
        assertEquals(START.plusSeconds(1),saved.get(0).observedThrough());
    }

    @Test void queuedSourceUsesItsProgressWhileAnUnrelatedSourceStillExpires() {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=durableTracker(spool);
        var definition=mapping();
        definition.setConfigurationVersion(9L);
        var travel=travel();
        var written=new ArrayList<Run>();
        java.util.function.Consumer<com.company.project.domain.bo.telemetry.RunHistoryBo.Write> sink=write->{
            if (write.run()!=null) written.add(write.run());
        };
        for (String source:List.of("plc-001","plc-002")) {
            for (var frame:travel.subList(0,11))
                accept(tracker,definition,fromSource(frame,source),sink);
            var lost=fromSource(travel.get(11),source);
            accept(tracker,definition,new PlcDeviceSnapshotBo(source,false,lost.sequence(),lost.sampledAt(),List.of(),
                    false,null,lost.acquisition()),sink);
        }
        var original=spool.loadTracking("plc-001").active().snapshot().recordCode();
        tracker.expire(START.plusSeconds(1900),Set.of("plc-001"),sink);
        assertTrue(tracker.hasActiveRun("plc-001"));
        assertFalse(tracker.hasActiveRun("plc-002"));
        assertEquals(List.of("plc-002"),written.stream().map(Run::deviceId).toList());

        for (var frame:travel.subList(12,travel.size())) accept(tracker,definition,frame,sink);
        var recovered=written.stream().filter(run->run.deviceId().equals("plc-001")).toList();
        assertFalse(recovered.isEmpty());
        assertTrue(recovered.stream().allMatch(run->original.equals(run.recordCode())));
        assertTrue(recovered.stream().noneMatch(run->"INTERRUPTED".equals(run.state())));
    }

    private static PlcDeviceSnapshotBo fromSource(PlcDeviceSnapshotBo frame,String source) {
        return new PlcDeviceSnapshotBo(source,frame.online(),frame.sequence(),frame.sampledAt(),frame.points(),
                frame.operationModeAligned(),frame.operationModeObservedAt(),frame.acquisition());
    }

    @Test void lossAfterTopKeepsCompletedAscentOnTheSameRecord() {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var tracker=durableTracker(spool);
        var definition=mapping();
        definition.setConfigurationVersion(9L);
        var archived=new ArrayList<Run>();
        var frames=travel();
        for (var raw:frames.subList(0,16))
            accept(tracker,definition,raw,w->{if (w.run()!=null) archived.add(w.run());});
        assertEquals(1,archived.size());
        var resumed=durableTracker(spool);
        resumed.recoverIndependentDetails(w->{});
        resumed.expire(START.plusSeconds(2000),w->{if (w.run()!=null) archived.add(w.run());});
        assertEquals(2,archived.size());
        var top=archived.get(0);
        var closed=archived.get(1);
        assertEquals(top.recordCode(),closed.recordCode());
        assertEquals(top.endedAt(),closed.endedAt());
        assertEquals("ENDED",closed.state());
        assertEquals("ASCENT_COMPLETED_BEFORE_GAP",closed.endReason());
        assertTrue(closed.timing().motionMs()>0);
        assertTrue(closed.timing().workIntervals().stream().allMatch(i->i.endMs()<=top.endedAt().toEpochMilli()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void shortObservationGapAtTheTopRetainsTheOriginalRound(boolean newSession) {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var definition=mapping();
        definition.setConfigurationVersion(9L);
        var tracker=durableTracker(spool);
        var writes=new ArrayList<Run>();
        java.util.function.Consumer<com.company.project.domain.bo.telemetry.RunHistoryBo.Write> sink=w->{
            if (w.run()!=null) writes.add(w.run());
        };
        var frames=travel();
        for (var raw:frames.subList(0,15)) accept(tracker,definition,raw,sink);
        if (!newSession) {
            var lost=frame(15,12000,2,0,1);
            accept(tracker,definition,new PlcDeviceSnapshotBo(lost.deviceId(),false,lost.sequence(),lost.sampledAt(),
                    List.of(),false,null,lost.acquisition()),sink);
        }
        tracker=durableTracker(spool);
        tracker.recoverIndependentDetails(sink);
        int position=12000;
        // Checkpoints during a two-hour top dwell. Each interruption is shorter than the retention window.
        var offsets=new ArrayList<Integer>();
        for (int t=1214;t<=7214;t+=1200) { offsets.add(t); offsets.add(t+1); }
        for (int t=7216;t<=7228;t++) offsets.add(t);
        for (var t:offsets) {
            int stage=t<=7215?2:t==7228?0:3;
            if (stage==3) position-=1000;
            var raw=frame(t,position,stage,t==7228?1:0,t==7228?2:1);
            if (newSession) {
                var a=raw.acquisition();
                raw=new PlcDeviceSnapshotBo(raw.deviceId(),true,t-1213,raw.sampledAt(),raw.points(),true,raw.sampledAt(),
                        new PlcAcquisition(a.group(),"restarted-session",a.policyVersion(),null,a.readGroups(),null,a.mappingVersion()));
            }
            accept(tracker,definition,raw,sink);
        }
        assertEquals(2,writes.size());
        assertEquals("ASCENT_ARCHIVED",writes.get(0).endReason());
        assertEquals("TRAVEL_COMPLETED",writes.get(1).endReason());
        assertEquals(writes.get(0).recordCode(),writes.get(1).recordCode());
        assertEquals(START.plusSeconds(1),writes.get(1).startedAt());
        assertTrue(writes.get(1).timing().motionMs()<30_000L);
    }

    @Test void validDataAtTheThirtyMinuteLimitCannotReviveAnExpiredRound() {
        var spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),directory.toString());
        open.add(spool);
        var definition=mapping();
        definition.setConfigurationVersion(9L);
        var tracker=durableTracker(spool);
        accept(tracker,definition,frame(0,0,0,0,2,0),w->{});
        accept(tracker,definition,frame(1,1000,1,0,1,0),w->{});
        tracker.expire(START.plusSeconds(1800),w->assertNull(w.run()));
        var writes=new ArrayList<Run>();
        accept(tracker,definition,frame(1801,2000,1,0,1,0),w->{if (w.run()!=null) writes.add(w.run());});
        assertEquals(1,writes.size());
        assertEquals("INTERRUPTED",writes.get(0).state());
        assertEquals("MOTION_DATA_GAP",writes.get(0).endReason());
        assertNull(writes.get(0).endedAt());
        assertEquals(START.plusSeconds(1),writes.get(0).observedThrough());
    }

    private static RunHistoryTracker durableTracker(ForceDetailSpool spool) {
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(spool);
        tracker.enableIndependentAutoDetail();
        return tracker;
    }

    private static void accept(RunHistoryTracker tracker,PlcAccessProperties.Device definition,PlcDeviceSnapshotBo raw,
                               java.util.function.Consumer<com.company.project.domain.bo.telemetry.RunHistoryBo.Write> sink) {
        var sample=new CleaningDeviceConverter().toRealtime(raw,null,definition);
        if (raw.online()) sample=sample.withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
        tracker.accept(raw,sample,definition,Map.of(),false,null,false,0L,sink);
    }

    @Test void replaysActualRoundAndUsesStableIdentity() {
        var mapping=mapping();
        var history=travel();
        var result=HistoricalRunReplay.confirm(1,1,"plc-001",9,mapping,history);
        assertEquals("NORMAL_COMPLETED",result.result());
        assertEquals(START.plusSeconds(1),result.startedAt());
        assertEquals(history.get(history.size()-1).sampledAt(),result.endedAt());
        assertTrue(result.timing().motionMs()>0);
        assertEquals(result.recordCode(),HistoricalRunReplay.confirm(1,1,"plc-001",9,mapping,history).recordCode());
        assertEquals(1,result.roundEvidence().completion().raw());
    }

    @Test void liveAndReplayOpenOnlyOnBottomDepartureWhenStageAndCompletionAreZero() {
        for (boolean fromTop : List.of(false, true)) {
            var config = mapping();
            config.setConfigurationVersion(9L);
            var frames = new ArrayList<PlcDeviceSnapshotBo>();
            for (int t = 0; t <= 27; t++) {
                int position = t <= 12 ? t : t <= 14 ? 12 : Math.max(0,26-t);
                int direction = t == 0 || t == 13 || t == 14 || t == 27 ? 0 : t <= 12 ? 1 : 3;
                if (fromTop) {
                    position = 12-position;
                    if (direction != 0) direction = direction == 1 ? 3 : 1;
                }
                frames.add(frame(t, position*1000, direction, 0, t==0 || t==27 ? 2 : 1, 0));
            }
            var tracker = new RunHistoryTracker();
            var converter = new CleaningDeviceConverter();
            TelemetrySample previous = null;
            var finished = new ArrayList<Run>();
            var applied = new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.of(13,0),600L,BigDecimal.ONE);
            for (var raw : frames) {
                var sample = converter.toRealtime(raw,previous,config).withForcePolicy(
                        OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
                tracker.accept(raw,sample,config,Map.of("settingsApplied",applied),false,null,false,0L, write -> {
                    if (write.run()!=null && write.run().endedAt()!=null) finished.add(write.run());
                });
                previous = sample;
            }
            if (fromTop) {
                assertThrows(IllegalArgumentException.class, () -> HistoricalRunReplay.confirm(1,1,"plc-001",9,config,frames));
                assertTrue(finished.isEmpty());
                continue;
            }
            var replay = HistoricalRunReplay.confirm(1,1,"plc-001",9,config,frames);
            assertEquals("NORMAL_COMPLETED", replay.result());
            assertNull(replay.roundEvidence().completion());
            assertEquals(START.plusSeconds(1), replay.startedAt());
            assertEquals(23_000L, replay.timing().motionMs());
            assertEquals(1, finished.size());
            var live = finished.get(0);
            assertEquals(replay.startedAt(), live.startedAt());
            assertEquals(replay.endedAt(), live.endedAt());
            assertEquals(replay.result(), live.result());
            assertEquals(replay.timing().motionMs(), live.timing().motionMs());
            assertEquals(live.endedAt(),live.roundEvidence().waitEvidence().settledAt());
            assertEquals(601L,live.roundEvidence().waitEvidence().seconds());
        }
    }

    @Test void contradictoryDirectionCannotOpenARoundEvenWithAnAscentStage() {
        var frames = new ArrayList<>(travel());
        frames.set(1,frame(1,1000,3,0,1,1));
        assertThrows(IllegalArgumentException.class, () -> HistoricalRunReplay.confirm(1,1,"plc-001",9,mapping(),frames));
    }

    @Test void phaseAndCompletionBitsCannotStartFromRestOrFromMidTravel() {
        for (boolean parked : List.of(true,false)) {
            var config = mapping();
            config.setHeightMax(new BigDecimal("28"));
            var tracker = new RunHistoryTracker();
            var converter = new CleaningDeviceConverter();
            TelemetrySample previous = null;
            var frames = new ArrayList<PlcDeviceSnapshotBo>();
            for (int t=0; t<4; t++) {
                var raw = frame(t,parked ? 0 : 40000+t*1000,1,t==2?1:0,1,1);
                var sample = converter.toRealtime(raw,previous,config)
                        .withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,raw.sampledAt(),null);
                tracker.accept(raw,sample,config,Map.of(),false,null,false,0L,write -> assertNull(write.run()));
                assertFalse(tracker.hasActiveRun("plc-001"));
                previous=sample;
                frames.add(raw);
            }
            assertThrows(IllegalArgumentException.class,
                    () -> HistoricalRunReplay.confirm(1,1,"plc-001",9,config,frames));
        }
    }

    @Test void rejectsIncompleteReturnAndObservationsAcrossGap() {
        var history=travel();
        assertThrows(IllegalArgumentException.class,()->HistoricalRunReplay.confirm(1,1,"plc-001",9,mapping(),history.subList(0,14)));
        var sparse=new ArrayList<>(history);
        sparse.subList(2,8).clear();
        assertThrows(IllegalArgumentException.class,()->HistoricalRunReplay.confirm(1,1,"plc-001",9,mapping(),sparse));
    }

    public static PlcAccessProperties.Device mapping() {
        var definition=new PlcAccessProperties.Device();
        definition.setId("plc-001");
        definition.setConfigurationVersion(14L);
        definition.setHeightMin(BigDecimal.ONE);
        definition.setEncoderReferenceHeight(BigDecimal.ONE);
        definition.setHeightMax(new BigDecimal("2.70"));
        int[] anchors={813892,117975,714159,719503};
        int[] references={810518,114606,710827,716125};
        for (int i=1;i<=4;i++) {
            var encoder=new PlcAccessProperties.Point();
            encoder.setId("encoderCount-"+i);
            encoder.setEnabled(true);
            encoder.setWinchId("W"+i);
            encoder.setField("encoderCount");
            encoder.setIndex(i);
            encoder.setDataType(PlcAccessProperties.DataType.INT32);
            encoder.setByteOrder(PlcAccessProperties.ByteOrder.CDAB);
            encoder.setAddress(51+2*i);
            encoder.setReadGroupKey(PlcReadGroup.HEIGHT_SPEED);
            definition.getPoints().add(encoder);
            definition.getEncoderBottomCounts().put(i,BigDecimal.valueOf(references[i-1]));
            definition.getVerifiedLowestEncoderCounts().put(i,BigDecimal.valueOf(anchors[i-1]));
        }
        return definition;
    }

    public static List<PlcDeviceSnapshotBo> travel() {
        var frames=new ArrayList<PlcDeviceSnapshotBo>();
        frames.add(frame(0,0,0,0,2));
        for (int i=1;i<=12;i++) frames.add(frame(i,i*1000,1,0,1));
        frames.add(frame(13,12000,2,0,1));
        frames.add(frame(14,12000,2,0,1));
        for (int i=1;i<=12;i++) frames.add(frame(14+i,(12-i)*1000,3,0,1));
        frames.add(frame(27,0,0,1,2));
        return frames;
    }

    private static PlcDeviceSnapshotBo frame(int offset,int counts,int stage,int completed,int status) {
        return frame(offset,counts,stage,completed,status,stage);
    }

    private static PlcDeviceSnapshotBo frame(int offset,int counts,int stage,int completed,int status,int reportedStage) {
        int[] anchors={813892,117975,714159,719503};
        var at=START.plusSeconds(offset);
        var points=new ArrayList<Point>();
        points.add(point("operationMode",1,null,1,at));
        points.add(point("automaticRunState",1,null,reportedStage,at));
        points.add(point("automaticCycleActive",1,null,stage==0?0:1,at));
        points.add(point("cycleCompleted",1,null,completed,at));
        points.add(point("systemState",1,null,status,at));
        for (int i=1;i<=4;i++) {
            points.add(point("encoderCount",i,"W"+i,anchors[i-1]+counts,at));
            points.add(point("winchUp",i,"W"+i,stage==1?1:0,at));
            points.add(point("winchDown",i,"W"+i,stage==3?1:0,at));
        }
        return new PlcDeviceSnapshotBo("plc-001",true,offset+1,at,points,true,at,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"reviewed-session",9L,null,
                        Set.of(PlcReadGroup.HEIGHT_SPEED,PlcReadGroup.RUN_STATE),null,9L));
    }

    private static Point point(String field,int index,String axis,int value,Instant at) {
        var reading=BigDecimal.valueOf(value);
        return new Point(field+"-"+index,field,index,null,null,axis,"",BigDecimal.ONE,reading,true,reading,at);
    }
}
