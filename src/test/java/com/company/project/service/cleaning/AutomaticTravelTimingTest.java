package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AutomaticTravelTimingTest {
    private static final Instant START = Instant.parse("2026-11-25T00:00:00Z");

    private TelemetrySample sample(long second, Integer stage, String feedback) {
        var values = stage == null ? Map.of("automaticCycleActive", BigDecimal.ONE)
                : Map.of("automaticCycleActive", BigDecimal.ONE, "automaticRunState", BigDecimal.valueOf(stage));
        var status = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING,
                true, true, false, null, "UP", "TEST", values);
        var at = START.plusSeconds(second);
        var winch = new TelemetrySample.WinchSample("W1", BigDecimal.ONE, null, null, true, false,
                null, null, false, true, false, null, feedback, 0);
        return new TelemetrySample("plc", second, at, List.of(), List.of(winch),
                null, null, null, null, status, null, false, 0, 0, null)
                .withForcePolicy(OperationMode.AUTO, OperationMode.AUTO, at, null);
    }

    @Test void roundMotionExcludesStationaryTurnaroundEvenWithStaleDirection() {
        var timing = new AutomaticTravelTiming(AutomaticTravelTiming.End.BOTTOM, START);
        assertNotNull(timing.movement(START, START.plusSeconds(480), sample(0,1,"UP"), sample(480,1,"UP"), motion("UP")));
        // 两分钟中转期间 PLC 仍报告自动运行，甚至残留向上方向；不应多计这两分钟。
        assertNull(timing.movement(START.plusSeconds(480), START.plusSeconds(600),
                sample(480,2,"UP"), sample(600,2,"UP"), motion("STOP")));
        assertNotNull(timing.movement(START.plusSeconds(600), START.plusSeconds(1020),
                sample(600,3,"DOWN"), sample(1020,3,"DOWN"), motion("DOWN")));
        assertEquals(900_000L, timing.result().motionMs());
    }

    private TelemetrySample position(int second,String feedback,String... heights) {
        var axes = new java.util.ArrayList<TelemetrySample.WinchSample>();
        for (String height : heights) axes.add(new TelemetrySample.WinchSample("W"+(axes.size()+1),new BigDecimal(height),
                null,null,true,false,null,null,false,true,false,"RUNNING",feedback,0));
        return sample(second,0,feedback).withWinches(axes);
    }

    @Test void actualRoundTripIncludesAxisBelowFormerTopCutoffAndExcludesMidTravelStop() {
        var low=position(0,"STOP","0.90","0.91","0.92","0.89");
        var high=position(2,"UP","26.70","26.68","26.51","26.48");
        var mid=position(1,"UP","14","14","14","14");
        var configLow=BigDecimal.ONE; var configTop=new BigDecimal("28");
        for (var start : AutomaticTravelTiming.End.values()) {
            var from=start==AutomaticTravelTiming.End.BOTTOM?low:high;
            var to=start==AutomaticTravelTiming.End.BOTTOM?high:low;
            var timing=new AutomaticTravelTiming(start,START);
            timing.anchor(from,configLow,configTop);
            assertEquals(start,timing.observedEnd(from,RunHistoryTracker.endpoint(from,configLow,configTop)));
            assertEquals(start.opposite(),timing.observedEnd(to,RunHistoryTracker.endpoint(to,configLow,configTop)));
            assertNull(timing.observedEnd(mid,RunHistoryTracker.endpoint(mid,configLow,configTop)));
            var shortReturn=position(4,"STOP","2","2","2","2");
            if (start==AutomaticTravelTiming.End.BOTTOM)
                assertNull(timing.observedEnd(shortReturn,RunHistoryTracker.endpoint(shortReturn,configLow,configTop)));
        }
        var timing=new AutomaticTravelTiming(AutomaticTravelTiming.End.BOTTOM,START);
        timing.anchor(low,configLow,configTop);
        var forward=new RunHistoryTracker.Motion(java.util.Collections.nCopies(4,"UP"));
        var reverse=new RunHistoryTracker.Motion(java.util.Collections.nCopies(4,"DOWN"));
        var stop=new RunHistoryTracker.Motion(java.util.Collections.nCopies(4,"STOP"));
        var atTop=position(3,"STOP","26.70","26.68","26.51","26.48");
        var back=position(4,"DOWN","0.93","0.94","0.95","0.92");
        var parked=position(5,"STOP","0.93","0.94","0.95","0.92");
        timing.movement(low.sampledAt(),high.sampledAt(),low,high,forward);
        timing.observe(AutomaticTravelTiming.End.BOTTOM,AutomaticTravelTiming.End.TOP,forward,low,high,false);
        timing.observe(AutomaticTravelTiming.End.TOP,AutomaticTravelTiming.End.TOP,stop,high,atTop,false);
        timing.observe(AutomaticTravelTiming.End.TOP,AutomaticTravelTiming.End.BOTTOM,reverse,atTop,back,false);
        assertEquals("TRAVEL_COMPLETED",timing.observe(AutomaticTravelTiming.End.BOTTOM,AutomaticTravelTiming.End.BOTTOM,
                stop,back,parked,true));
        var facts=new java.util.HashMap<String,Object>();
        timing.recordEndpoints(facts);
        assertEquals(new BigDecimal("26.48"),((Map<?,?>)facts.get("turnaroundHeightsM")).get("W4"));
    }

    private static RunHistoryTracker.Motion motion(String direction) {
        return new RunHistoryTracker.Motion(List.of(direction));
    }

    @Test void heightAndDirectionTakePrecedenceOverStage() {
        var timing = new AutomaticTravelTiming(AutomaticTravelTiming.End.BOTTOM, START);
        assertNull(timing.movement(START, START.plusSeconds(10), sample(0,0,"STOP"), sample(10,0,"STOP"), motion("DOWN")));
        assertNotNull(timing.movement(START.plusSeconds(10), START.plusSeconds(11),
                sample(10,0,"UP"), sample(11,0,"UP"), motion("UP")));
        assertNotNull(timing.movement(START.plusSeconds(11), START.plusSeconds(12),
                sample(11,null,"UP"), sample(12,null,"UP"), motion("UP")));
        assertEquals(2_000L, timing.result().motionMs());
    }
}
