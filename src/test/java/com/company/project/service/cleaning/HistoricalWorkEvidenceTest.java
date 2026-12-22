package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HistoricalWorkEvidenceTest {
    private static final Instant START=Instant.parse("2026-11-10T00:00:00Z");

    @Test void completeRawTravelCountsOutboundAndReturnAndKeepsTurnaroundOnlyInSystemWork() {
        var replay=replay(7L);
        journey(replay,false,false);
        var result=replay.finish();
        assertTrue(result.complete(),result.reason());
        assertEquals(39_000,result.intervals().motionMs());
        assertEquals(40_000,result.intervals().workIntervals().stream().mapToLong(i->i.endMs()-i.startMs()).sum());
        assertEquals(START.minusSeconds(1),result.firstEvidence());
        assertEquals(START.plusSeconds(42),result.lastEvidence());
    }

    @Test void ascentOnlyAndDisconnectedEvidenceNeverProduceACompleteRun() {
        var ascent=replay(7L);
        journey(ascent,true,false);
        var partial=ascent.finish();
        assertFalse(partial.complete());
        assertEquals("DOWNWARD_EVIDENCE_MISSING",partial.reason());
        assertEquals(19_000,partial.intervals().motionMs());
        assertFalse(partial.intervals().workIntervals().isEmpty());

        var disconnected=replay(7L);
        journey(disconnected,false,true);
        var recovered=disconnected.finish();
        assertFalse(recovered.complete());
        assertEquals("DISCONTINUOUS_OR_INVALID_FRAMES",recovered.reason());
        assertTrue(recovered.intervals().motionMs()<39_000);
    }

    @Test void oldOrUnidentifiedMappingProvidesNoTimingEvidence() {
        var wrong=replay(8L);
        journey(wrong,false,false);
        assertEquals(0,wrong.finish().intervals().motionMs());
        var missing=replay(null);
        assertEquals("ARCHIVED_MAPPING_MISSING",missing.finish().reason());
    }

    private static HistoricalWorkEvidence replay(Long mapping) {
        var config = new Device();
        config.setHeightMin(BigDecimal.ONE);
        config.setHeightMax(BigDecimal.valueOf(3));
        return new HistoricalWorkEvidence(START,START.plusSeconds(42),config,mapping,9L,false);
    }

    private static void journey(HistoricalWorkEvidence replay,boolean ascentOnly,boolean disconnected) {
        replay.accept(frame(-1,10,0,0,true));
        for (int i=0;i<20;i++) replay.accept(frame(i,11+i,1,1,true));
        replay.accept(frame(20,30,0,2,true));
        replay.accept(frame(21,30,0,2,true));
        if (ascentOnly) return;
        for (int i=22;i<42;i++) replay.accept(frame(i,51-i,-1,3,!disconnected||i!=30));
        replay.accept(frame(42,10,0,0,true));
    }

    private static HistoricalWorkEvidence.Capture frame(int second,int tenths,int direction,int stage,boolean online) {
        var at=START.plusSeconds(second);
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(point("systemState",null,BigDecimal.valueOf(stage==0?2:1),at));
        points.add(point("operationMode",null,BigDecimal.ONE,at));
        points.add(point("automaticCycleActive",null,BigDecimal.valueOf(stage==0?0:1),at));
        points.add(point("automaticRunState",null,BigDecimal.valueOf(stage),at));
        points.add(point("fault",null,BigDecimal.ZERO,at));
        points.add(point("winchUp","axis",BigDecimal.valueOf(direction==1?1:0),at));
        points.add(point("winchDown","axis",BigDecimal.valueOf(direction==-1?1:0),at));
        points.add(point("winchHeight","axis",BigDecimal.valueOf(tenths,1),at));
        var identity=new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"capture",9L,null,
                Set.of(PlcReadGroup.HEIGHT_SPEED,PlcReadGroup.RUN_STATE),null,7L,Map.of("axis",Set.of("rope")));
        return new HistoricalWorkEvidence.Capture("test",new PlcDeviceSnapshotBo("site",online,second+2,at,points,true,at,identity));
    }

    private static PlcDeviceSnapshotBo.Point point(String field,String winch,BigDecimal value,Instant at) {
        return new PlcDeviceSnapshotBo.Point(field,field,1,null,null,winch,null,BigDecimal.ONE,value,true,value,at);
    }
}
