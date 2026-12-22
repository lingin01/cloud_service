package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.company.project.service.cleaning.AutomaticRunLifecycle.Decision.*;
import static com.company.project.service.cleaning.AutomaticRunLifecycle.Direction.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutomaticRunLifecycleTest {
    private static final Instant START = Instant.parse("2026-11-18T00:00:00Z");
    private final AutomaticRunLifecycle lifecycle = new AutomaticRunLifecycle();

    private AutomaticRunLifecycle.Decision observe(long seconds, boolean online, OperationMode mode,
            AutomaticRunLifecycle.Direction direction, boolean complete) {
        return lifecycle.observe(START.plusSeconds(seconds),online,mode,direction,true,complete,
                Duration.ofMinutes(30),Duration.ofMinutes(30));
    }

    @Test void offlineTimeoutDiscardsWithoutAnyMoreFrames() {
        assertEquals(WAIT,observe(0,false,null,UNKNOWN,false));
        assertEquals(KEEP,lifecycle.expire(START.plusSeconds(1799)));
        assertEquals(DISCARD,lifecycle.expire(START.plusSeconds(1800)));
    }

    @Test void recoveredDirectionUsesIndependentDeadline() {
        assertEquals(WAIT,observe(0,false,null,UNKNOWN,false));
        assertEquals(WAIT,observe(1200,true,OperationMode.AUTO,UNKNOWN,false));
        assertEquals(KEEP,lifecycle.expire(START.plusSeconds(2999)));
        assertEquals(END_DIRECTION_TIMEOUT,lifecycle.expire(START.plusSeconds(3000)));
    }

    @Test void longGapCanOnlyResumeWithConfirmedAscent() {
        observe(0,false,null,UNKNOWN,false);
        observe(601,true,OperationMode.AUTO,UNKNOWN,false);
        assertEquals(DISCARD,observe(602,true,OperationMode.AUTO,STOP,false));
    }

    @Test void shortGapAllowsValidStop() {
        observe(0,false,null,UNKNOWN,false);
        observe(30,true,OperationMode.AUTO,UNKNOWN,false);
        assertEquals(KEEP,observe(31,true,OperationMode.AUTO,STOP,false));
        assertEquals(KEEP,lifecycle.expire(START.plusSeconds(3000)));
    }

    @Test void ongoingManualMovementUsesAscentEvidenceFromBeforeSwitch() {
        assertEquals(WAIT,observe(0,true,OperationMode.MANUAL,DOWN,true));
        assertEquals(WAIT,observe(299,true,OperationMode.MANUAL,DOWN,true));
        assertEquals(FINISH_ABNORMAL,observe(300,true,OperationMode.MANUAL,DOWN,true));
    }

    @Test void manualRecoveryAscentDoesNotReclassifyLaterDescent() {
        observe(0,true,OperationMode.MANUAL,UNKNOWN,false);
        assertEquals(KEEP,observe(20,true,OperationMode.AUTO,UP,false));
        assertEquals(KEEP,observe(35,true,OperationMode.AUTO,DOWN,true));
    }

    @Test void trackerWritesSelectedFramesWithTheFinalRecordAfterTheTwoMinuteLowHold() {
        var tracker = new RunHistoryTracker();
        var converter = new CleaningDeviceConverter();
        var config = RunHistoryTrackerTest.travelConfig();
        var writes = new ArrayList<Write>();
        config.setConfigurationVersion(1L);
        config.setHeightMax(new java.math.BigDecimal("1.6"));
        var forces=new ForceDisplayResolver();
        // 第七秒首次进入最低位 0.2 m 范围，第 127 秒刚满两分钟。
        String[] heights={"1","1","1.2","1.4","1.6","1.4","1.2","1"};
        for (int seq=1;seq<=129;seq++) {
            String height=seq<=heights.length?heights[seq-1]:"1";
            int direction=seq<=2 || seq>8?0:seq<=5?1:-1;
            var raw=HistoryTestBatch.travel(RunHistoryTrackerTest.raw(seq,true,1,0,0,height,2,0),direction);
            var sample=forces.apply(raw,converter.toRealtime(raw,null),null,HistoryTestBatch.FORCES);
            tracker.accept(raw,sample,config,Map.of(),writes::add);
            if (seq==127) assertTrue(writes.stream().noneMatch(write -> write.run() != null));
        }

        var completed = writes.stream().filter(write -> Objects.nonNull(write.run())).toList();
        assertEquals(1, completed.size());
        assertEquals("NORMAL_COMPLETED", completed.get(0).run().result());
        assertEquals("ENDED", completed.get(0).run().state());
        assertTrue(completed.get(0).additionalFrames().size() > 1);
        assertTrue(completed.get(0).additionalFrames().stream().anyMatch(f->f.sequence()==4 && !f.detailPoints().isEmpty()));
    }

    @Test void completedRunRecordsOnlyObservedRecoveredAscentIntervals() {
        var tracker=new RunHistoryTracker();
        var converter=new CleaningDeviceConverter();
        var config=RunHistoryTrackerTest.travelConfig();
        var writes=new ArrayList<Write>();
        String[] heights={"1","1","2","5",null,"7","8","12",null,"14","15","26.5","20","1"};
        for (int i=0;i<heights.length;i++) observeHeight(tracker,converter,config,writes,i+1,heights[i]);
        for (int i=15;i<137;i++) observeHeight(tracker,converter,config,writes,i,"1");
        var run=writes.stream().filter(w->w.run()!=null).findFirst().orElseThrow().run();
        var intervals=(List<?>)run.configuration().get("recoveredAscentGaps");
        assertEquals(8,intervals.size());
        var first=(com.company.project.domain.bo.telemetry.RunHistoryBo.RecoveredAscentGap)intervals.get(0);
        var next=(com.company.project.domain.bo.telemetry.RunHistoryBo.RecoveredAscentGap)intervals.get(4);
        assertEquals("5",first.fromHeight().toPlainString());
        assertEquals("7",first.toHeight().toPlainString());
        assertEquals("12",next.fromHeight().toPlainString());
        assertEquals("14",next.toHeight().toPlainString());
    }

    @Test void eachAxisWaitsForItsOwnDirectionAfterTheSameDisconnect() {
        var tracker=new RunHistoryTracker();
        var converter=new CleaningDeviceConverter();
        var config=RunHistoryTrackerTest.travelConfig();
        var writes=new ArrayList<Write>();
        String[][] heights={{"1","1","1","1"},{"1","1","1","1"},{"2","2","2","2"},
                {"5","5","5","5"},null,{"7","8","10","5"},{"8","8","9","5"},
                {"9","8","9","5"},{"10","9","9","5"},{"27","27","27","27"},{"18","18","18","18"}};
        for (int i=0;i<heights.length;i++) {
            var source=RunHistoryTrackerTest.raw(i+1,heights[i]!=null,1,0,0,"1",2,0);
            var sample=converter.toRealtime(source,null).withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,source.sampledAt(),null);
            if (heights[i]!=null) {
                String[] positions=heights[i];
                var axes=new ArrayList<com.company.project.domain.bo.TelemetrySample.WinchSample>();
                for (int j=0;j<positions.length;j++) {
                    var w=sample.winches().get(j);
                    axes.add(new com.company.project.domain.bo.TelemetrySample.WinchSample(w.winchId(),
                            new java.math.BigDecimal(positions[j]),w.speed(),w.tensionAverage(),w.online(),w.running(),
                            w.faultCode(),w.torqueKg(),w.torqueValid(),true,w.speedValid(),w.status(),w.direction(),
                            w.validTensionCount(),w.displayTorqueKg(),w.signedTorqueKg()));
                }
                sample=sample.withWinches(axes);
            }
            tracker.accept(source,sample,config,Map.of(),writes::add);
        }
        for (int i=12;i<136;i++) observeHeight(tracker,converter,config,writes,i,"1");
        var run=writes.stream().filter(w->w.run()!=null).findFirst().orElseThrow().run();
        var intervals=(List<?>)run.configuration().get("recoveredAscentGaps");
        assertEquals(2,intervals.size());
        var first=(com.company.project.domain.bo.telemetry.RunHistoryBo.RecoveredAscentGap)intervals.get(0);
        var second=(com.company.project.domain.bo.telemetry.RunHistoryBo.RecoveredAscentGap)intervals.get(1);
        assertEquals("W1",first.deviceKey());
        assertEquals("7",first.toHeight().toPlainString());
        assertEquals("W2",second.deviceKey());
        assertEquals("8",second.toHeight().toPlainString());
        assertTrue(second.resumedAt().isAfter(first.resumedAt()));
    }

    private static void observeHeight(RunHistoryTracker tracker, CleaningDeviceConverter converter,
            PlcAccessProperties.Device config, List<Write> writes,
            long sequence, String height) {
        var raw = RunHistoryTrackerTest.raw(sequence,height!=null,1,0,0,height==null?"0":height,2,0);
        var sample = converter.toRealtime(raw, null)
                .withForcePolicy(OperationMode.AUTO, OperationMode.AUTO, raw.sampledAt(), null);
        tracker.accept(raw, sample, config, Map.of(), writes::add);
    }
}
