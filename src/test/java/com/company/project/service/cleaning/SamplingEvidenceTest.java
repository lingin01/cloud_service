package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point;
import com.company.project.domain.bo.plc.PlcReadGroup;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SamplingEvidenceTest {
    private static final Instant START = Instant.parse("2026-11-27T06:32:36Z");
    private static final String[] FORCES = {"319.9868808", "142.2503820", "518.4236144", "600.4087808",
            "724.6101896", "386.2684208", "548.9131228", "72.8077224"};
    private final PlcAccessProperties.Device mapping = new PlcAccessProperties.Device();
    private final SamplingEvidence evidence = new SamplingEvidence();
    private final ForceDisplayResolver force = new ForceDisplayResolver();

    @Test
    void bothPathsRetainTheSameCompleteUnroundedGroupAfterPartialAndAllZero() {
        var fast = new CleaningSystemState(evidence);
        var ordered = new CleaningSystemState(evidence);
        var trusted = batch(6296, 0, true, false, false, "1", 1000, "UP", "5");
        update(fast, trusted);
        update(ordered, trusted);
        var partial = batch(6297, 1, true, false, true, "1", 1600, "UP", "5");
        update(fast, partial);
        var zero = batch(6298, 2, true, true, false, "1", 0, "STOP", "0");
        update(fast, zero);
        update(ordered, partial);
        update(ordered, zero);
        assertTrue(fast.latest("p").orElseThrow().ropes().stream().noneMatch(TelemetrySample.RopeSample::valid));
        assertEquals(0, zero.points().stream().filter(p -> "encoderCount".equals(p.field())).findFirst().orElseThrow().rawValue().signum());
        var offline = batch(6299, 3, false, false, true, "1", 0, "STOP", null);
        update(fast, offline);
        update(ordered, offline);
        for (var lane : List.of(fast, ordered)) {
            var view = lane.realtime("p").orElseThrow();
            assertEquals(new BigDecimal("3313.6691136"), view.ropes().stream().map(TelemetrySample.RopeSample::displayTensionKg)
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
            assertTrue(view.ropes().stream().allMatch(r -> START.equals(r.observedAt())));
            assertEquals(8,view.retainedRealtimeValues().stream().filter(key -> key.startsWith("FORCE/")).count());
        }
    }

    @Test
    void directSpeedWinsWithZeroAxisTimerAndFrozenDifferentialUsesEncoderTime() {
        var first = batch(1, 0, true, false, false, "1", 1000, "UP", "5");
        var next = batch(2, 1, true, false, false, "1", 1628, "UP", null);
        var restored = batch(3, 2, true, false, false, "1", 2256, "UP", "5");
        assertEquals("MEASURED", resolve(first).speedDisplay().devices().get("W1").source());
        var speed = resolve(next).speedDisplay().devices().get("W1");
        assertEquals("HEIGHT_DELTA", speed.source());
        assertEquals(4.8, speed.value().doubleValue(), 0.02);
        assertEquals(START.plusSeconds(1),speed.observedAt());
        assertEquals("MEASURED", resolve(restored).speedDisplay().devices().get("W1").source());
        assertEquals(speed,resolve(next).speedDisplay().devices().get("W1"));
        var firstStop = batch(4, 3, true, false, false, "1", 2256, "STOP", "0");
        var confirmed = batch(5, 4, true, false, false, "1", 2256, "STOP", "5");
        var measuredStop = resolve(firstStop).speedDisplay().devices().get("W1");
        assertEquals("CONFIRMED_STOP",measuredStop.source());
        assertEquals(0,measuredStop.value().signum());
        assertEquals("CONFIRMED_STOP",resolve(confirmed).speedDisplay().devices().get("W1").source());
        assertEquals(0,resolve(confirmed).speedDisplay().devices().get("W1").value().signum());
        var reconnect = batch(1, 5, true, false, false, "2", 2256, "UP", "5");
        assertEquals("MEASURED",resolve(reconnect).speedDisplay().devices().get("W1").source());
    }

    @Test void offlineWithoutAxisOrRopeBindingsRetainsEachIdentityAndTheSystemSpeed() {
        var raw=batch(1,0,true,false,false,"1",1000,"UP","5");
        var display=force.apply(raw,resolve(raw),null,null);
        var state=new CleaningSystemState(evidence);
        assertTrue(state.update(display,raw,mapping,null));
        var disconnect=batch(2,1,false,false,true,"2",0,"STOP",null);
        var empty=force.apply(disconnect,resolve(disconnect),display,null)
                .withForceReadings(List.of(),List.of()).withForcePolicy(null,OperationMode.AUTO,START,2L);
        assertTrue(state.update(empty,disconnect,mapping,null));
        var view=state.realtime("p").orElseThrow();
        assertEquals(4,view.winches().size());
        assertTrue(view.winches().stream().allMatch(w->view.retainedRealtimeValues().contains(w.winchId()+"/HEIGHT") && !w.heightValid()));
        assertEquals(8,view.ropes().size());
        assertEquals(new BigDecimal("3313.6691136"),view.ropes().stream().map(TelemetrySample.RopeSample::displayTensionKg)
                .reduce(BigDecimal.ZERO,BigDecimal::add));
        assertFalse(view.speedDisplay().system().current());
    }

    private void update(CleaningSystemState state, PlcDeviceSnapshotBo raw) {
        var previous = state.latest("p").orElse(null);
        var sample = force.apply(raw,resolve(raw),previous,null);
        assertTrue(state.update(sample,raw,mapping,null));
    }

    private TelemetrySample resolve(PlcDeviceSnapshotBo raw) {
        var state = new SystemRealtimeStatusBo(raw.online()?SystemRealtimeStatusBo.Status.RUNNING:SystemRealtimeStatusBo.Status.OFFLINE,
                raw.online(),false,false,null,"UP","D201",Map.of(),Set.of());
        var ropes = raw.points().stream().filter(p -> "ropeTension".equals(p.field()))
                .map(p -> new TelemetrySample.RopeSample(p.ropeId(),p.sensorId(),p.winchId(),p.value(),p.valid())).toList();
        var winches = new ArrayList<TelemetrySample.WinchSample>();
        for (int i = 1; i <= 4; i++) winches.add(new TelemetrySample.WinchSample("W"+i,BigDecimal.ONE,null,
                null,raw.online(),true,null,null,false,raw.online(),false,"RUNNING","UP",0));
        var sample = new TelemetrySample("p",raw.sequence(),raw.sampledAt(),ropes,winches,null,null,null,null,state,
                null,false,0,0,null).withForcePolicy(OperationMode.MANUAL,OperationMode.MANUAL,raw.sampledAt(),null);
        return evidence.resolve(raw,sample,mapping,null);
    }

    private PlcDeviceSnapshotBo batch(long seq, int seconds, boolean online, boolean zero, boolean partial,
                                      String session, int count, String direction, String direct) {
        Instant at = START.plusSeconds(seconds);
        var points = new ArrayList<Point>();
        var expected = new HashMap<String,Set<String>>();
        for (int i = 1; i <= 4; i++) {
            String winch = "W" + i;
            int rope = i*2 - 1;
            expected.put(winch,Set.of("S"+rope,"S"+(rope+1)));
            points.add(point("encoderCount", i, winch,null,null,"count",BigDecimal.valueOf(count),at));
            points.add(point("winchUp",i,winch,null,null,"", "UP".equals(direction)?BigDecimal.ONE:BigDecimal.ZERO,at));
            points.add(point("winchDown",i,winch,null,null,"", "DOWN".equals(direction)?BigDecimal.ONE:BigDecimal.ZERO,at));
            points.add(point("axisRunSeconds",i,winch,null,null,"s",BigDecimal.ZERO,at));
            if (direct != null) points.add(point("winchSpeed",i,winch,null,null,"m/min",new BigDecimal(direct),at));
            if (!partial || i == 1) for (int j : new int[]{rope,rope+1})
                points.add(point("ropeTension",j,winch,"S"+j,"R"+j,"kg",
                        zero?BigDecimal.ZERO:partial?BigDecimal.ONE:new BigDecimal(FORCES[j-1]),at));
        }
        points.add(point("operationMode",1,null,null,null,"",BigDecimal.ZERO,at));
        return new PlcDeviceSnapshotBo("p",online,seq,at.plusMillis(20),points,true,at,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,session,1L,null,
                        Set.of(PlcReadGroup.SENSOR_FORCE,PlcReadGroup.HEIGHT_SPEED),null,1L,expected));
    }

    private Point point(String field,int index,String winch,String sensor,String rope,String unit,BigDecimal value,Instant at) {
        String id = field+"-"+index;
        if (mapping.getPoints().stream().noneMatch(p -> id.equals(p.getId()))) {
            var config = new PlcAccessProperties.Point();
            config.setId(id);
            config.setField(field);
            config.setIndex(index);
            config.setEnabled(true);
            config.setWinchId(winch);
            config.setSensorId(sensor);
            config.setRopeId(rope);
            config.setUnit(unit);
            if ("winchSpeed".equals(field)) {
                config.setDataType(PlcAccessProperties.DataType.INT16);
                config.setAddress(84+index);
                config.setFunctionCode(3);
            }
            mapping.getPoints().add(config);
            if ("encoderCount".equals(field)) mapping.getEncoderBottomCounts().put(index,BigDecimal.valueOf(1000));
        }
        return new Point(id,field,index,rope,sensor,winch,unit,BigDecimal.ONE,value,true,value,at);
    }
}
