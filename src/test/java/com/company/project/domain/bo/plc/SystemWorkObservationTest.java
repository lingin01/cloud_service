package com.company.project.domain.bo.plc;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static com.company.project.domain.bo.plc.SystemWorkObservation.State.*;
import static org.junit.jupiter.api.Assertions.*;

class SystemWorkObservationTest {
    private static final Instant START = Instant.parse("2026-11-20T08:00:00Z");

    @Test void automaticAscentPlannedDwellAndDescentCountAsSeventeenMinutes() {
        SystemWorkObservation previous = null;
        long total = 0;
        for (int second = 0; second <= 1020; second++) {
            boolean finished = second == 1020;
            int stage = second < 480 ? 1 : second < 600 ? 2 : 3;
            int direction = stage == 2 ? 0 : 1;
            var current = observe(second,finished ? 2 : 1,1,stage,finished ? 0 : 1,direction);
            total += current.workSince(previous).map(interval -> interval.endMs() - interval.startMs()).orElse(0L);
            previous = current;
        }
        assertEquals(1_020_000L,total);
    }

    @Test void manualWorkPauseAndResetUseOriginalFeedback() {
        assertEquals(WORKING,observe(0,3,0,0,0,1).state());
        assertEquals(STOPPED,observe(1,1,0,0,0,0).state());
        assertEquals(STOPPED,observe(2,1,1,2,0,0).state());
        assertEquals(RESETTING,observe(3,5,1,1,1,1).state());
    }

    @Test void unknownLongGapNewSessionAndDuplicateDoNotContribute() {
        var working = observe(0,1,1,1,1,1);
        var unknown = observe(1,0,1,1,1,1);
        assertEquals(UNKNOWN,unknown.state());
        assertTrue(unknown.workSince(working).isEmpty());
        assertTrue(observe(2,1,1,1,1,1).workSince(unknown).isEmpty());
        assertTrue(observe(6,1,1,1,1,1).workSince(working).isEmpty());
        var restarted = new SystemWorkObservation(working.source(),"new-session",1,working.timeMs()+1000,WORKING);
        assertTrue(restarted.follows(working));
        assertTrue(restarted.workSince(working).isEmpty());
        assertFalse(working.follows(working));
    }

    private static SystemWorkObservation observe(int second, int state, int mode, int stage, int active, int direction) {
        Instant at = START.plusSeconds(second);
        var acquisition = new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"session",1L,null,
                Set.of(PlcReadGroup.RUN_STATE),null,1L);
        var snapshot = new PlcDeviceSnapshotBo("source",true,second,at,
                List.of(point("systemState",state,at),point("operationMode",mode,at),point("automaticRunState",stage,at),
                        point("automaticCycleActive",active,at),point("systemUp",direction,at),point("systemDown",0,at)),
                false,null,acquisition);
        return SystemWorkObservation.from(snapshot,"process").orElseThrow();
    }

    private static PlcDeviceSnapshotBo.Point point(String field, int value, Instant at) {
        var numeric = BigDecimal.valueOf(value);
        return new PlcDeviceSnapshotBo.Point(field,field,1,null,null,null,"",BigDecimal.ONE,numeric,true,numeric,at);
    }
}
