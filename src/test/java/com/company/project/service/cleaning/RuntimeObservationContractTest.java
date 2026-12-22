package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.presentation.web.PageSnapshotConverter;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimeObservationContractTest extends HistorySpoolTestSupport {
    static PlcDeviceSnapshotBo idle(long sequence,int active) {
        var raw=RunHistoryTrackerTest.raw(sequence,true,active,0,0,"1",0,0);
        var points=raw.points().stream().map(p->Set.of("winchUp","winchDown").contains(p.field())
                ?new PlcDeviceSnapshotBo.Point(p.pointId(),p.field(),p.index(),p.ropeId(),p.sensorId(),p.winchId(),p.unit(),p.activeValue(),BigDecimal.ZERO,true):p).toList();
        return new PlcDeviceSnapshotBo(raw.deviceId(),raw.online(),raw.sequence(),raw.sampledAt(),points);
    }
    @Test void fixedHeightAndPlcBitsCannotOpenOrFinishARound() {
        var flow=new TravelFlow();
        flow.observe("1",true);
        flow.observe("1",true);
        assertTrue(flow.writes.stream().noneMatch(w->w.run()!=null));
        flow.observe("1.2",true);
        String code=flow.last().recordCode();
        flow.observe("18",true);
        flow.observe("18",true);
        assertTrue(flow.tracker.hasActiveRun("plc"));
        assertTrue(flow.writes.stream().noneMatch(w->w.run()!=null));
        assertNull(flow.last().result());
        assertEquals(code,flow.last().recordCode());
        flow.observe("27",true);
        assertNull(flow.last().result());
        flow.observe("8",true);
        flow.observe("1",true);
        assertNull(flow.last().result());
        flow.observe("1",true);
        assertEquals("NORMAL_COMPLETED",flow.last().result());
        assertEquals("TRAVEL_COMPLETED",flow.last().endReason());
        assertEquals(code,flow.last().recordCode());
    }

    @Test void earlyReturnAndRecoveredReversalUseActualTravel() {
        var early=new TravelFlow();
        early.observe("1","1","1.2","18","12","1","1");
        assertEquals("ABNORMAL_ENDED",early.last().result());
        assertEquals("EARLY_RETURN",early.last().endReason());
        assertTrue(early.writes.stream().filter(w->w.run()!=null).allMatch(w->w.run().startPoints().isEmpty()));

        var recovered=new TravelFlow();
        recovered.observe("1","1","1.2","18","17","17","19","27","14","1","1");
        assertEquals("ABNORMAL_COMPLETED",recovered.last().result());
        assertEquals("TRAVEL_COMPLETED",recovered.last().endReason());
    }

    @Test void fourWinchesMayReachTheUpperPositionAtDifferentTimes() {
        var flow=new TravelFlow();
        flow.observe("1","1","1.2","18","27,26.9,26.9,26.9","27","27","10","1","1");
        assertEquals("NORMAL_COMPLETED",flow.last().result());
        assertEquals(4,flow.last().startPoints().size());
    }

    @Test void unknownReturnAfterGapKeepsResultEmpty() {
        var flow=new TravelFlow();
        flow.observe("1","1","1.2","18");
        String code=flow.last().recordCode();
        flow.observe(null,false);
        flow.tracker.expire(flow.previous.sampledAt().plusSeconds(7200),flow.writes::add);
        flow.observe("1");
        assertEquals(code,flow.last().recordCode());
        assertEquals("INTERRUPTED",flow.last().state());
        assertNull(flow.last().result());
        assertNull(flow.last().endedAt());
        assertTrue(flow.last().startPoints().isEmpty());
    }

    @Test void shortPositionGapPreservesOnlyTheVerifiedPreDepartureStart() {
        var flow=new TravelFlow();
        flow.observe("1","1","1.2","18");
        String code=flow.last().recordCode();
        flow.observe(null,false);
        flow.observe("18.1","18.2","27","14","1","1");
        assertEquals(code,flow.last().recordCode());
        assertEquals("NORMAL_COMPLETED",flow.last().result());
        assertEquals(4,flow.last().startPoints().size());
        flow.last().startPoints().values().forEach(start -> {
            assertEquals(0,start.speed().signum());
            assertTrue(start.readings().get("ROPE1").sampleKey().endsWith(":2"));
        });
    }

    @Test void stationaryStartIsSavedWithZeroSpeedWhenTheAscentIsConfirmed() {
        var flow=new TravelFlow();
        flow.observe("1","1","1.2","18");
        assertTrue(flow.last().startPoints().isEmpty());
        flow.observe("27");
        assertNull(flow.last().result());
        var point=flow.last().startPoints().get("W1");
        assertEquals(0,BigDecimal.ONE.compareTo(point.height()));
        assertEquals(0,point.speed().signum());
        assertEquals(0,new BigDecimal("101").compareTo(point.readings().get("ROPE1").value()));
        assertEquals("S1",point.readings().get("ROPE1").sourceId());
        assertEquals(flow.last().recordCode(),point.readings().get("ROPE1").recordCode());
        assertTrue(point.readings().get("ROPE1").sampleKey().endsWith(":2"));
        flow.observe("14","1","1");
        assertEquals(point,flow.last().startPoints().get("W1"));
    }

    private final class TravelFlow {
        private final ForceDetailSpool spool=new ForceDetailSpool(new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules(),directory.resolve(UUID.randomUUID().toString()).toString());
        private final ForceDisplayResolver forces=new ForceDisplayResolver();
        private com.company.project.domain.bo.TelemetrySample previous;
        private final BigDecimal[] positions=new BigDecimal[4];
        private final RunHistoryTracker tracker=new RunHistoryTracker();
        private final CleaningDeviceConverter converter=new CleaningDeviceConverter();
        private final PlcAccessProperties.Device config=new PlcAccessProperties.Device();
        private final List<Write> writes=new ArrayList<>();
        private int sequence;
        TravelFlow() {
            config.setHeightMin(BigDecimal.ONE);
            config.setHeightMax(new BigDecimal("27"));
            config.setConfigurationVersion(1L);
            tracker.setDetailSpool(spool);
            tracker.enableIndependentAutoDetail();
        }
        void observe(String... heights) {
            for(String height:heights)observe(height,false);
        }
        void observe(String height,boolean misleadingPlcBits) {
            int next=++sequence;
            boolean online=height!=null;
            int bit=misleadingPlcBits?1:0;
            String[] heights=online?height.split(","):new String[]{"1"};
            int[] directions=new int[4];
            if(online) for(int i=0;i<4;i++) {
                var at=new BigDecimal(heights.length==4?heights[i]:heights[0]);
                directions[i]=positions[i]==null?0:at.compareTo(positions[i]);
                positions[i]=at;
            }
            var base=RunHistoryTrackerTest.raw(next,online,bit,bit,bit,heights[0],
                    Arrays.stream(directions).anyMatch(d->d!=0)?1:2,0);
            var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
            for(var point:base.points()) {
                if(heights.length==4&&"winchHeight".equals(point.field()))
                    point=new PlcDeviceSnapshotBo.Point(point.pointId(),point.field(),point.index(),point.ropeId(),
                            point.sensorId(),point.winchId(),point.unit(),point.activeValue(),
                            new BigDecimal(heights[point.index()-1]),true);
                if("winchUp".equals(point.field())||"winchDown".equals(point.field())) {
                    boolean moving=directions[point.index()-1]==("winchUp".equals(point.field())?1:-1);
                    point=new PlcDeviceSnapshotBo.Point(point.pointId(),point.field(),point.index(),point.ropeId(),
                            point.sensorId(),point.winchId(),point.unit(),point.activeValue(),
                            moving?BigDecimal.ONE:BigDecimal.ZERO,true);
                }
                points.add(point);
            }
            points.add(new PlcDeviceSnapshotBo.Point("M204","cycleCompleted",1,null,null,null,null,
                    BigDecimal.ONE,BigDecimal.valueOf(bit),true));
            var raw=new PlcDeviceSnapshotBo(base.deviceId(),online,next,base.sampledAt(),online?points:List.of());
            var batch=HistoryTestBatch.automatic(raw);
            var sample=forces.apply(batch,converter.toRealtime(batch,previous,config),previous,HistoryTestBatch.FORCES);
            tracker.accept(batch,sample,config,Map.of(),false,null,false,0L,null,writes::add);
            previous=sample;
        }
        Run last(){
            if(tracker.hasActiveRun("plc")) return spool.loadTracking("plc").active().snapshot();
            return writes.stream().map(Write::run).filter(Objects::nonNull).reduce((a,b)->b).orElseThrow();
        }
    }
    @Test void zeroSystemRegisterUsesConfirmedLocalFeedbackAndPreservesOriginalZero() {
        var sample=new CleaningDeviceConverter().toRealtime(idle(1,1),null);
        assertTrue(sample.status().statusValid());assertEquals("STANDBY",sample.status().systemStatus().name());
        assertEquals("WINCH_FEEDBACK",sample.status().source());assertEquals(0,sample.status().plcValues().get("systemState").signum());
        assertTrue(sample.winches().stream().allMatch(w->"STANDBY".equals(w.status())));
        assertEquals("MANUAL",PageSnapshotConverter.operationMode(sample));
    }
    @Test void absentLocalFeedbackDoesNotInventAConfirmedSystemState() {
        var raw=idle(1,1);var incomplete=new PlcDeviceSnapshotBo(raw.deviceId(),true,raw.sequence(),raw.sampledAt(),raw.points().stream().filter(p->!"winchUp".equals(p.field())).toList());
        assertFalse(new CleaningDeviceConverter().toRealtime(incomplete,null).status().statusValid());
    }
    @Test void homeSeparatesThirtyMetreTankFromOneToTwentySevenMetreTravel() {
        var plc=new PlcAccessProperties();var device=new PlcAccessProperties.Device();device.setId("plc");device.setHeightMin(BigDecimal.ONE);device.setHeightMax(new BigDecimal("27"));plc.setEnabled(true);device.setEnabled(true);plc.getDevices().add(device);
        var winches=new ArrayList<PageSystemBo.Winch>();for(int i=1;i<=4;i++)winches.add(new PageSystemBo.Winch("WJ-0"+i,"动力"+i,"W"+i,i,List.of()));
        var page=new PageSnapshotConverter(plc).home(new PageSystemBo("QJXT-01","系统","plc",winches,Set.of()),Optional.of(new CleaningDeviceConverter().toRealtime(idle(1,1),null)));
        assertEquals(0,new BigDecimal("30").compareTo(page.systemHeight()));assertEquals(0,BigDecimal.ONE.compareTo(page.heightLimits().min()));assertEquals(0,new BigDecimal("27").compareTo(page.heightLimits().max()));
        assertEquals("IDLE",page.systemStatus());assertTrue(page.winches().stream().allMatch(w->"IDLE".equals(w.operatingStatus())));
    }
}
