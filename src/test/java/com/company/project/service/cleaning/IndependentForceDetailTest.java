package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailSpeedBasis;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class IndependentForceDetailTest extends HistorySpoolTestSupport {
    private static final Instant START=Instant.parse("2026-11-26T15:59:58Z");
    private static final String SOURCE="force-test";

    @Test void unownedAscentRestoresTheFirstCandidateAndCommitsBeforeAnyRun() {
        var writes=new ArrayList<Write>();
        var tracker=tracker();
        accept(tracker,"a",1,0,"8.18",true,1L,writes::add);
        assertTrue(writes.stream().noneMatch(Write::detailWork));
        tracker=tracker();
        accept(tracker,"a",2,1,"8.28",true,1L,writes::add);
        tracker=tracker();
        for (int i=3;i<=8;i++) accept(tracker,"a",i,i-1,"8."+(i+1)+"0",true,1L,writes::add);
        accept(tracker,"a",9,8,"9.00",true,1L,writes::add);
        accept(tracker,"a",10,9,"9.10",true,1L,writes::add);
        var details=writes.stream().filter(Write::detailWork).flatMap(write->write.additionalFrames().stream()).toList();
        assertTrue(details.stream().allMatch(frame->frame.recordCode()==null));
        var first=details.stream().filter(frame->frame.sampleKey().equals("a:1")).findFirst().orElseThrow();
        assertEquals(START,first.sampledAt());
        var point=first.detailPoints().get(1);
        assertEquals(DetailMotion.UP,point.motion());
        assertNull(point.speed());
        assertEquals(DetailSpeedBasis.UNAVAILABLE,point.speedBasis());
        assertTrue(point.servo(),"电机有效零力可留样");
        assertEquals(Set.of("S1"),point.sensors(),"缺一根绳时另一根绳仍有效");
        assertFalse(tracker.hasActiveRun(SOURCE));
        assertTrue(writes.stream().noneMatch(write->write.run()!=null));
    }

    @Test void interruptionSeparatesSessionsAndReplaysTheSameDraftedDatabaseTask() {
        var writes=new ArrayList<Write>();
        var tracker=tracker();
        accept(tracker,"old",1,0,"8.18",true,1L,writes::add);
        accept(tracker,"old",2,1,"8.28",true,1L,writes::add);
        var pending=new ArrayList<Write>();
        var interrupted=tracker;
        assertThrows(IllegalStateException.class,()->accept(interrupted,"old",3,2,"8.29",false,1L,write->{
            if (write.detailWork()) { pending.add(write);throw new IllegalStateException("fixture inbox failure"); }
        }));
        tracker=tracker();
        tracker.recoverIndependentDetails(writes::add);
        assertEquals(pending.get(0).captureId(),writes.stream().filter(Write::detailWork).findFirst().orElseThrow().captureId());
        var oldSegments=segments(writes,"old:");
        accept(tracker,"new",1,3,"10.10",true,1L,writes::add);
        assertEquals(0,segments(writes,"new:").size());
        accept(tracker,"new",2,4,"10.20",true,1L,writes::add);
        accept(tracker,"new",3,5,"10.22",false,1L,writes::add);
        assertFalse(segments(writes,"new:").isEmpty());
        assertTrue(java.util.Collections.disjoint(oldSegments,segments(writes,"new:")));
        assertTrue(writes.stream().noneMatch(write->write.run()!=null));
    }

    @Test void changingMappingDoesNotUseTheOldHeightAsTheNextAscentBaseline() {
        var writes=new ArrayList<Write>();
        var tracker=tracker();
        accept(tracker,"a",1,0,"8.18",true,1L,writes::add);
        accept(tracker,"a",2,1,"8.28",true,2L,writes::add);
        accept(tracker,"a",3,2,"8.30",false,2L,writes::add);
        assertTrue(writes.stream().noneMatch(Write::detailWork));
    }

    @Test void exactGridSampleIsQueuedWhileItsWindowIsStillOpen() {
        var writes=new ArrayList<Write>();
        var tracker=tracker();
        accept(tracker,"a",1,0,"8.18",true,1L,true,writes::add);
        accept(tracker,"a",2,1,"8.20",true,1L,true,writes::add);
        var latest=writes.stream().filter(Write::detailWork).findFirst().orElseThrow();
        assertEquals(List.of("a:2"),latest.additionalFrames().stream().map(frame->frame.sampleKey()).toList());
        var checkpoint=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString()).loadState(SOURCE);
        assertNotNull(checkpoint.axes().get(1).meter());
        assertTrue(checkpoint.windows().isEmpty());
    }

    @Test void sharedBatchPersistsBothWinchSelectionsAndReplaysThemTogether() {
        var tracker = tracker();
        var writes = new ArrayList<Write>();
        accept(tracker, "a", 1, 0, "8.18", true, 1L, true, 2, writes::add);
        accept(tracker, "a", 2, 1, "8.20", true, 1L, true, 2, writes::add);

        var queued = writes.stream().filter(Write::detailWork).findFirst().orElseThrow();
        assertEquals(1, queued.additionalFrames().size());
        var batch = queued.additionalFrames().get(0);
        assertEquals("a:2", batch.sampleKey());
        assertEquals(Set.of(1, 2), batch.detailPoints().keySet());
        assertEquals(Set.of("S1", "S2"), batch.detailPoints().get(1).sensors());
        assertEquals(Set.of("S3", "S4"), batch.detailPoints().get(2).sensors());
        assertEquals(2, batch.sample().winches().size());

        var replayed = new ArrayList<Write>();
        tracker().recoverIndependentDetails(replayed::add);
        var recovered = replayed.stream().filter(Write::detailWork).findFirst().orElseThrow();
        assertEquals(queued.captureId(), recovered.captureId());
        assertEquals(1, recovered.additionalFrames().size());
        var recoveredBatch = recovered.additionalFrames().get(0);
        assertEquals(batch.sampleKey(), recoveredBatch.sampleKey());
        assertEquals(batch.detailPoints(), recoveredBatch.detailPoints());
        assertEquals(batch.raw().points().size(), recoveredBatch.raw().points().size());
    }

    @Test void healthyAxesUseTheirOwnHeightsAndOnlyMissingAxisBorrows() {
        var tracker=tracker();
        var writes=new ArrayList<Write>();
        var first=List.of("8.18","8.38","9.58","3.18");
        var second=List.of("8.20","8.40","9.60","3.20");
        acceptHeights(tracker,"field",1,0,first,true,1L,true,BigDecimal.TEN,true,writes::add);
        acceptHeights(tracker,"field",2,1,second,true,1L,true,BigDecimal.TEN,true,writes::add);
        var frame=writes.stream().filter(Write::detailWork).flatMap(w->w.additionalFrames().stream())
                .filter(f->f.sequence()==2).findFirst().orElseThrow();
        assertEquals(4,frame.detailPoints().size());
        frame.detailPoints().forEach((slot,point)->{
            assertEquals(slot,point.heightReferenceSlot());
            assertEquals(0,new BigDecimal(second.get(slot-1)).compareTo(point.height()));
        });
        var representatives=HeightWindowCompression.replay(List.of(frame),Map.of(2L,Map.of(3,"third")),
                BigDecimal.valueOf(5),new BigDecimal(".05"),BigDecimal.ONE,BigDecimal.valueOf(20));
        assertEquals(0,new BigDecimal("10.00").compareTo(representatives.get(0).selections().get(3).plotHeight()));
        writes.clear();
        acceptHeights(tracker,"field",3,3,java.util.Arrays.asList(null,"8.50","9.70","3.30"),true,1L,true,BigDecimal.TEN,true,writes::add);
        // 封口后检查最终保留的明细，避免依赖未结束窗口的提交时机。
        acceptHeights(tracker,"field",4,4,java.util.Collections.nCopies(4,null),true,1L,true,BigDecimal.TEN,true,writes::add);
        var borrowed=writes.stream().flatMap(w->w.additionalFrames().stream())
                .filter(f->f.sequence()==3 && f.detailPoints().containsKey(1)).findFirst().orElseThrow();
        assertEquals(2,borrowed.detailPoints().get(1).heightReferenceSlot());
        assertEquals(0,new BigDecimal("8.50").compareTo(borrowed.detailPoints().get(1).height()));
    }

    @Test void usesSecondAxisWhenFirstIsMissingAndSwitchesBackWithoutInventingSpeed() {
        var tracker=tracker();
        var writes=new ArrayList<Write>();
        for (int n=1;n<=4;n++) {
            String h=n%2==1?"8.18":"8.20";
            acceptHeights(tracker,"peer",n,n,java.util.Arrays.asList(n<=2?null:h,h,null),true,1L,true,
                    BigDecimal.TEN,true,writes::add);
        }
        for (int n:List.of(2,4)) {
            var selected=writes.stream().filter(Write::detailWork).flatMap(w->w.additionalFrames().stream())
                    .filter(f->f.sequence()==n).findFirst().orElseThrow();
            assertEquals(Set.of(1,2,3),selected.detailPoints().keySet());
            selected.detailPoints().forEach((slot,detail)->assertEquals(n==2 || slot==2?2:1,detail.heightReferenceSlot()));
            assertEquals(Set.of("S1","S2"),selected.detailPoints().get(1).sensors());
            assertNull(selected.detailPoints().get(3).speed());
            if (n==2) assertFalse(selected.sample().winches().get(0).heightValid());
        }
    }

    @Test void keepsCurrentForcesAndRecordsTheMissingPeerHeight() throws IOException {
        var tracker=tracker();
        var writes=new ArrayList<Write>();
        acceptHeights(tracker,"field",1,0,List.of("8.18","8.31"),true,1L,true,writes::add);
        acceptHeights(tracker,"field",2,1,java.util.Arrays.asList("8.20",null),true,1L,true,writes::add);
        var selected=writes.stream().flatMap(w->w.additionalFrames().stream())
                .filter(frame->frame.sequence()==2).findFirst().orElseThrow();
        assertNull(selected.sample().winches().get(1).heightMeters());
        assertEquals(Set.of("S3","S4"),selected.detailPoints().get(2).sensors());
        assertEquals(1,selected.detailPoints().get(2).heightReferenceSlot());
        try (var files=Files.newDirectoryStream(directory,"detail-*.jsonl")) {
            var mapper=new ObjectMapper();
            boolean recorded=false;
            for (var file:files) for (var line:Files.readAllLines(file)) {
                var event=mapper.readTree(line);
                if (event.path("key").asText().contains("/field:2/") && event.path("slot").asInt()==2
                        && "OWN_HEIGHT_UNCONFIRMED".equals(event.path("decision").asText())) recorded=true;
            }
            assertTrue(recorded);
        }
    }

    @Test void aCompleteMeterWithMissingTenCentimeterBinsUsesFiveRealCoarseBins() {
        var tracker=tracker();
        var writes=new ArrayList<Write>();
        var heights=List.of("8.00","8.10","8.11","8.29","8.49","8.69","8.89","9.00","9.10");
        for(int i=0;i<heights.size();i++)
            accept(tracker,"sparse",i+1,i,heights.get(i),true,1L,true,writes::add);
        var grids=new java.util.TreeMap<BigDecimal,Long>();
        writes.stream().filter(Write::detailWork).flatMap(w->w.additionalFrames().stream()).forEach(frame->{
            var point=frame.detailPoints().get(1);
            if (point.gridHeight()==null || point.gridHeight().compareTo(new BigDecimal("8.00"))<=0
                    || point.gridHeight().compareTo(new BigDecimal("9.00"))>0) return;
            var previous=grids.putIfAbsent(point.gridHeight(),frame.sequence());
            assertTrue(previous==null || previous==frame.sequence());
            assertEquals(0,new BigDecimal(heights.get((int)frame.sequence()-1)).compareTo(point.height()));
        });
        assertEquals(List.of("8.20","8.40","8.60","8.80","9.00"),
                grids.keySet().stream().map(h->h.setScale(2).toPlainString()).toList());
    }

    @ParameterizedTest
    @CsvSource({
            "0.10, 8.10 8.20 8.30 8.40 8.50 8.60 8.70 8.80 8.90 9.00, 8.10 8.20 8.30 8.40 8.50 8.60 8.70 8.80 8.90 9.00",
            "0.30, 8.20 8.42 8.83 8.96, 8.30 8.60 8.90 9.00",
            "0.40, 8.20 8.49 8.82, 8.40 8.80 9.00",
            "0.40, 8.20 8.82, 8.40 9.00"
    })
    void commitsOnlyTheChosenGridIncludingTheShortFinalBin(String step, String readings, String expected) {
        var heights = new ArrayList<>(List.of("8.00"));
        heights.addAll(List.of(readings.split(" ")));
        heights.add("9.04");
        var writes = new ArrayList<Write>();
        var tracker = tracker();
        for (int i=0; i<heights.size(); i++) {
            if (i==2) tracker=tracker(); // 恢复已持久化的窗口，再接收后半段。
            accept(tracker,"grid",i+1,i*4,heights.get(i),true,1L,true,writes::add);
        }

        var grids = new java.util.TreeMap<BigDecimal,Long>();
        for (var write : writes) for (var frame : write.additionalFrames()) {
            var point = frame.detailPoints().get(1);
            if (point==null || point.gridHeight()==null || point.gridHeight().compareTo(new BigDecimal("8.00"))<=0) continue;
            assertTrue(point.gridHeight().compareTo(new BigDecimal("9.00"))<=0);
            assertEquals(0,point.height().compareTo(new BigDecimal(heights.get((int)frame.sequence()-1))));
            var previous = grids.putIfAbsent(point.gridHeight(),frame.sequence());
            assertTrue(previous==null || previous==frame.sequence());
        }
        assertEquals(List.of(expected.split(" ")),grids.keySet().stream().map(g->g.setScale(2).toPlainString()).toList());
        var spool = new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        var decision = spool.loadState(SOURCE).windows().stream().filter(w->w.slot()==1 && w.meter()==7).findFirst().orElseThrow();
        assertEquals("COMPLETE",decision.reason());
        assertEquals(0,new BigDecimal(step).compareTo(decision.gridStepM()));
        assertEquals(grids.size(),decision.selected().size());
    }

    @Test void oldOpenWindowFinishesUsingItsOriginalTwentyCentimeterFallback() throws IOException {
        var writes = new ArrayList<Write>();
        var tracker = tracker();
        var heights = List.of("8.00","8.20","8.49","8.82","9.04");
        accept(tracker,"old-grid",1,0,heights.get(0),true,1L,true,writes::add);
        accept(tracker,"old-grid",2,4,heights.get(1),true,1L,true,writes::add);
        Path checkpoint;
        try (var files=Files.newDirectoryStream(directory,"auto-*.json")) { checkpoint=files.iterator().next(); }
        var mapper = new ObjectMapper();
        var state = mapper.readTree(Files.readAllBytes(checkpoint));
        ((com.fasterxml.jackson.databind.node.ObjectNode)state.at("/axes/1/meter")).remove("maximumGridCm");
        Files.write(checkpoint,mapper.writeValueAsBytes(state));
        var restored = tracker();
        for (int i=2; i<heights.size(); i++)
            accept(restored,"old-grid",i+1,i*4,heights.get(i),true,1L,true,writes::add);
        var spool = new ForceDetailSpool(mapper.findAndRegisterModules(),directory.toString());
        var decision=spool.loadState(SOURCE).windows().stream().filter(w->w.meter()==7).findFirst().orElseThrow();
        assertEquals(0,new BigDecimal("0.20").compareTo(decision.gridStepM()));
    }

    @Test void comparableHeightAccuracyKeepsTheMeasuredForceChange() {
        var tracker=tracker();
        var writes=new ArrayList<Write>();
        var heights=List.of("8.18","8.191","8.193","8.199");
        for(int i=0;i<heights.size();i++)
            acceptHeights(tracker,"change",i+1,i,List.of(heights.get(i)),true,1L,true,
                    i==2?BigDecimal.valueOf(50):BigDecimal.TEN,writes::add);
        accept(tracker,"change",5,4,"8.199",false,1L,true,writes::add);
        var saved=writes.stream().filter(Write::detailWork).flatMap(w->w.additionalFrames().stream()).toList();
        assertEquals(List.of(3L),saved.stream().map(f->f.sequence()).toList());
        assertEquals(new BigDecimal("8.193"),saved.get(0).sample().winches().get(0).heightMeters());
        assertEquals(BigDecimal.valueOf(50),saved.get(0).sample().ropes().get(0).tension());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void lockedCheckpointRetainsLastBatchAndReplayQueuesTheSelectedSampleOnce() throws IOException {
        var writes = new ArrayList<Write>();
        var tracker = tracker();
        accept(tracker, "a", 1, 0, "8.18", true, 1L, true, writes::add);
        Path checkpoint;
        try (var files = Files.newDirectoryStream(directory, "auto-*.json")) {
            checkpoint = files.iterator().next();
        }
        byte[] original = Files.readAllBytes(checkpoint);
        try (var lock = new FileInputStream(checkpoint.toFile())) {
            assertThrows(UncheckedIOException.class,
                    () -> accept(tracker, "a", 2, 1, "8.20", true, 1L, true, writes::add));
            assertArrayEquals(original, Files.readAllBytes(checkpoint));
            assertTrue(writes.stream().noneMatch(Write::detailWork));
        }
        accept(tracker, "a", 2, 1, "8.20", true, 1L, true, writes::add);
        accept(tracker, "a", 2, 1, "8.20", true, 1L, true, writes::add);
        assertEquals(List.of("a:2"), writes.stream().filter(Write::detailWork)
                .flatMap(write -> write.additionalFrames().stream()).map(frame -> frame.sampleKey()).toList());
        var spool = new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(), directory.toString());
        assertEquals(2L, spool.loadState(SOURCE).sequence());
    }

    @Test
    void recoveryReaderCanFinishItsSnapshotWhileNewCheckpointReplacesIt() {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var spool = new ForceDetailSpool(mapper, directory.toString());
        var original = new RoundObservations.Checkpoint(SOURCE, null, null);
        var updated = new RoundObservations.Checkpoint(SOURCE, null, new RoundObservations("run", START).snapshot());
        spool.saveRoundEvidence(original);

        var module = new SimpleModule();
        module.addDeserializer(RoundObservations.Checkpoint.class, new JsonDeserializer<>() {
            @Override
            public RoundObservations.Checkpoint deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                // 在解析原快照期间推进检查点，读方应能读完原有内容。
                spool.saveRoundEvidence(updated);
                return mapper.readValue(parser, RoundObservations.Checkpoint.class);
            }
        });
        var reader = new ForceDetailSpool(mapper.copy().registerModule(module), directory.toString());
        assertEquals(original, reader.loadRoundEvidence(SOURCE));
        assertEquals(updated, spool.loadRoundEvidence(SOURCE));
    }

    private static Set<String> segments(List<Write> writes,String prefix) {
        return writes.stream().flatMap(write->write.additionalFrames().stream()).filter(frame->frame.sampleKey().startsWith(prefix))
                .flatMap(frame->frame.detailPoints().values().stream()).map(point->point.segment()).collect(java.util.stream.Collectors.toSet());
    }

    private RunHistoryTracker tracker() {
        var tracker=new RunHistoryTracker();
        tracker.setDetailSpool(new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString()));
        tracker.enableIndependentAutoDetail();
        return tracker;
    }

    private static void accept(RunHistoryTracker tracker,String session,long sequence,int second,String height,
                               boolean online,Long mapping,Consumer<Write> sink) {
        accept(tracker,session,sequence,second,height,online,mapping,false,sink);
    }

    private static void accept(RunHistoryTracker tracker,String session,long sequence,int second,String height,
                               boolean online,Long mapping,boolean full,Consumer<Write> sink) {
        accept(tracker,session,sequence,second,height,online,mapping,full,1,sink);
    }

    private static void accept(RunHistoryTracker tracker,String session,long sequence,int second,String height,
                               boolean online,Long mapping,boolean full,int winchCount,Consumer<Write> sink) {
        acceptHeights(tracker,session,sequence,second,java.util.Collections.nCopies(winchCount,height),online,mapping,full,sink);
    }

    private static void acceptHeights(RunHistoryTracker tracker,String session,long sequence,int second,List<String> heights,
                                      boolean online,Long mapping,boolean full,Consumer<Write> sink) {
        acceptHeights(tracker,session,sequence,second,heights,online,mapping,full,BigDecimal.TEN,sink);
    }

    private static void acceptHeights(RunHistoryTracker tracker,String session,long sequence,int second,List<String> heights,
                                      boolean online,Long mapping,boolean full,BigDecimal firstForce,Consumer<Write> sink) {
        acceptHeights(tracker,session,sequence,second,heights,online,mapping,full,firstForce,false,sink);
    }

    private static void acceptHeights(RunHistoryTracker tracker,String session,long sequence,int second,List<String> heights,
                                      boolean online,Long mapping,boolean full,BigDecimal firstForce,boolean moving,Consumer<Write> sink) {
        var at=START.plusSeconds(second);
        var points=new ArrayList<>(List.of(point("operationMode","W1",null,BigDecimal.ONE,at),
                point("automaticRunState","W1",null,BigDecimal.ZERO,at)));
        var ropes=new ArrayList<TelemetrySample.RopeSample>();
        var winches=new ArrayList<TelemetrySample.WinchSample>();
        for (int index=1; index<=heights.size(); index++) {
            var position=heights.get(index-1)==null?null:new BigDecimal(heights.get(index-1));
            String id="W"+index;
            int firstSensor=2*index-1;
            if (position!=null) points.add(point("winchHeight",id,null,position,at));
            points.add(point("ropeTension",id,"S"+firstSensor,firstForce,at));
            points.add(point("winchTorque",id,null,BigDecimal.ZERO,at));
            if (full) points.add(point("ropeTension",id,"S"+(firstSensor+1),BigDecimal.TEN,at));
            ropes.add(new TelemetrySample.RopeSample("R"+firstSensor,"S"+firstSensor,id,firstForce,true,firstForce,firstForce));
            ropes.add(full?new TelemetrySample.RopeSample("R"+(firstSensor+1),"S"+(firstSensor+1),id,BigDecimal.TEN,true,BigDecimal.TEN,BigDecimal.TEN)
                    :new TelemetrySample.RopeSample("R"+(firstSensor+1),"S"+(firstSensor+1),id,null,false));
            var direction=index>1 && !java.util.Objects.equals(heights.get(0),heights.get(index-1))?"UP":"STOP";
            winches.add(new TelemetrySample.WinchSample(id,position,null,null,online,false,null,BigDecimal.ZERO,true,position!=null,false,null,direction,1,
                    BigDecimal.ZERO,BigDecimal.ZERO));
        }
        if (moving) winches.replaceAll(w->w.withMotion(true,"UP"));
        var raw=new PlcDeviceSnapshotBo(SOURCE,online,sequence,at,points,true,at,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,session,1L,null,Set.of(PlcReadGroup.HEIGHT_SPEED),null,mapping));
        var sample=new TelemetrySample(SOURCE,sequence,at,ropes,winches,null,null,null,null,null,null,false,1,0,null)
                .withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,at,1L);
        var config=new Device();
        config.setHeightMin(BigDecimal.ONE);config.setHeightMax(BigDecimal.valueOf(20));config.setConfigurationVersion(mapping);
        tracker.accept(raw,sample,config,Map.of(),false,null,false,0L,null,sink);
    }

    private static PlcDeviceSnapshotBo.Point point(String field,String winch,String sensor,BigDecimal value,Instant at) {
        return new PlcDeviceSnapshotBo.Point(field,field,1,null,sensor,winch,null,null,value,true,value,at);
    }
}
