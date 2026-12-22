package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RoundEvidence.Interval;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RoundObservationsTest {
    private static final Instant START = Instant.parse("2026-11-27T15:59:50Z");

    @Test
    void recordsAdjacentChangesAndDoesNotBridgeACompletionEdgeAcrossSessions() {
        var round = new RoundObservations("run",START);
        round.status(raw(0,1,0,1,"a",true));
        round.status(raw(1,1,0,1,"a",true));
        round.status(raw(2,0,0,0,"a",true));
        round.status(raw(3,1,0,1,"a",true));
        round.status(raw(4,1,1,1,"b",true));
        assertNull(round.snapshot().completion());
        round.status(raw(5,2,0,1,"b",true));
        round.status(raw(6,3,1,1,"b",true));
        round.status(raw(7,3,1,1,"b",true));
        var evidence = round.snapshot();
        assertEquals(List.of(1,0,1,1,2,3),evidence.phases().stream().map(p -> p.observation().raw()).toList());
        assertTrue(evidence.phases().get(3).afterGap());
        assertEquals(START.plusSeconds(6),evidence.completion().observedAt());
        assertEquals(START.plusSeconds(5),evidence.completionFrom().observedAt());
    }

    @Test
    void missingStageDoesNotHideAValidCompletionEdge() {
        var round = new RoundObservations("run", START);
        for (int i=0; i<2; i++) {
            var source=raw(i,0,i,1,"a",true);
            var points=source.points().stream().filter(p -> !"automaticRunState".equals(p.field())).toList();
            round.status(new PlcDeviceSnapshotBo(source.deviceId(),true,source.sequence(),source.sampledAt(),
                    points,true,source.sampledAt(),source.acquisition()));
        }
        assertTrue(round.snapshot().phases().isEmpty());
        assertEquals(START.plusSeconds(1),round.continuousCompletion().observedAt());
        round.interrupt();
        assertNull(round.continuousCompletion());
    }

    @Test
    void countsConfiguredIntervalAndObservedTransferButExcludesOrdinaryPauseAndPrecedingDelay() {
        var settings=new CleaningSettingsBo(LocalTime.NOON,600L,BigDecimal.ONE);
        var previous=new RoundWaitOpening.Standby("previous",START.minusMillis(607900),false);
        var opening=RoundWaitOpening.resolve(START,settings,previous);
        assertEquals(607900L,opening.millis());
        var round = new RoundObservations("original",START,opening);
        observe(round,0,1,1,false,true);
        observe(round,1,0,0,true,false);
        observe(round,3,2,1,true,false);
        observe(round,4,2,1,true,false);
        observe(round,7,3,1,false,true);
        observe(round,9,0,0,true,false);
        round.end(START.plusSeconds(9),settings.intervalSeconds());
        var saved=round.snapshot();
        assertEquals(601L,saved.waitEvidence().seconds());
        assertEquals(START.plusSeconds(9), saved.waitEvidence().settledAt());
        assertTrue(saved.waitEvidence().complete());
        var recovered = new RoundObservations(saved);
        observe(recovered,14,1,1,false,true);
        recovered.gap();
        assertEquals(saved,recovered.snapshot());
        assertEquals(3L,RoundObservations.unionDuration(List.of(
                new Interval(START, START.plusSeconds(3),"PAUSE"),
                new Interval(START.plusSeconds(1), START.plusSeconds(3),"TRANSFER"))).toSeconds());
    }

    @Test void missingObservationsDoNotBecomeWaitAndMissingIntervalIsExplicit() {
        var at=Instant.parse("2026-11-28T23:23:01.756Z");
        var settings=new CleaningSettingsBo(LocalTime.of(7,23),300L,BigDecimal.ONE);
        var first=RoundWaitOpening.resolve(at,settings,null);
        assertEquals(0L,first.millis());
        var round=new RoundObservations("first",at,first);
        round.gap();
        round.end(at.plusMillis(2963008),300L);
        assertEquals("ESTIMATED",round.snapshot().waitEvidence().state());
        assertEquals(300L,round.snapshot().waitEvidence().seconds());
        var missing=new RoundObservations("incomplete",at,first);
        missing.gap();
        missing.end(at.plusSeconds(15),null);
        assertEquals("INTERVAL_UNKNOWN",missing.snapshot().waitEvidence().state());
        assertNull(missing.snapshot().waitEvidence().seconds());
        var ambiguous=RoundWaitOpening.resolve(at,settings,new RoundWaitOpening.Standby("prev",at.minusSeconds(300),false));
        var unknown=new RoundObservations("unknown",at,ambiguous);
        unknown.end(at.plusSeconds(15),300L);
        assertEquals("ESTIMATED",unknown.snapshot().waitEvidence().state());
        assertEquals(300L,unknown.snapshot().waitEvidence().seconds());
        assertNull(RoundWaitOpening.resolve(at.plusSeconds(1000),settings,
                new RoundWaitOpening.Standby("prev",at,true)).millis());
    }

    private static void observe(RoundObservations round,int second,int stage,int active,boolean stopped,boolean moving) {
        var raw = raw(second,stage,0,active,"a",true);
        round.measurement(raw,sample(raw,OperationMode.AUTO,active==0 && stopped
                ? SystemRealtimeStatusBo.Status.STANDBY : SystemRealtimeStatusBo.Status.RUNNING),stopped,moving,stage==2);
    }

    private static TelemetrySample sample(PlcDeviceSnapshotBo raw, OperationMode mode, SystemRealtimeStatusBo.Status status) {
        var value = new SystemRealtimeStatusBo(status,true,true,false,null,"STOP","D201",Map.of(),Set.of());
        return new TelemetrySample("source",raw.sequence(),raw.sampledAt(),List.of(),List.of(),null,null,null,null,value,
                null,false,0,0,null).withForcePolicy(mode,mode,raw.sampledAt(),1L);
    }

    private static PlcDeviceSnapshotBo raw(int seconds,int stage,int completed,int active,String session,boolean online) {
        var at = START.plusSeconds(seconds);
        return new PlcDeviceSnapshotBo("source",online,seconds+1,at,List.of(point("automaticRunState",stage,at),
                point("cycleCompleted",completed,at),point("automaticCycleActive",active,at)),true,at,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,session,1L,null,Set.of(PlcReadGroup.RUN_STATE),null,1L));
    }

    private static PlcDeviceSnapshotBo.Point point(String field,int value,Instant at) {
        return new PlcDeviceSnapshotBo.Point(field,field,1,null,null,null,"",BigDecimal.ONE,
                BigDecimal.valueOf(value),true,BigDecimal.valueOf(value),at);
    }
}
