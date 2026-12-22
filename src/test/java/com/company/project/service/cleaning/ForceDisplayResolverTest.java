package com.company.project.service.cleaning;

import com.company.project.domain.bo.ForceDisplaySettings;
import com.company.project.domain.bo.ForceDisplaySettings.*;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ForceDisplayResolverTest {
    private static final Instant AT = Instant.parse("2026-11-27T00:00:00Z");
    private static final MarkerRange SENSOR = new MarkerRange(kg(1410), kg(1490), kg(10), Distribution.UNIFORM_DISCRETE, kg(1500));
    private static final MarkerRange LEGACY = new MarkerRange(kg(1300), kg(1390), kg(10), Distribution.UNIFORM_DISCRETE);
    private static final ForceDisplaySettings RULE = new ForceDisplaySettings(4,kg(40),kg(1400),
            UpperTrigger.AT_OR_ABOVE, LowerPolicy.FLOOR, SENSOR, null);
    private final ForceDisplayResolver resolver = new ForceDisplayResolver();

    @Test void boundaryAndFrozenSampleKeepActualAndDisplayIndependent() {
        for (int value : List.of(1400,1420,1490))
            assertEquals(0,kg(value).compareTo(apply(value,1,true,value,RULE).ropes().get(0).displayTensionKg()));
        var first = apply(1500,1,true,1500,RULE);
        assertMarker(first.ropes().get(0).displayTensionKg());
        var actual = apply(1650,1,true,1650,RULE);
        assertEquals(kg(1650),actual.ropes().get(0).tension());
        assertMarker(actual.ropes().get(0).displayTensionKg());
        var newer = new ForceDisplaySettings(5,kg(40),kg(1400),UpperTrigger.ABOVE,LowerPolicy.ACTUAL,LEGACY,null);
        var repeated = apply(1650,1,true,1650,newer);
        assertEquals(actual.ropes(),repeated.ropes());
        assertEquals(4L,repeated.forceRuleVersion());
        assertEquals(0,kg(0).compareTo(apply(0,1,true,2,RULE).ropes().get(0).tension()));
        assertEquals(0,kg(40).compareTo(apply(0,1,true,2,RULE).ropes().get(0).displayTensionKg()));
        assertEquals(0,kg(1650).compareTo(apply(1650,0,true,3,null).ropes().get(0).displayTensionKg()));
        assertNull(apply(1650,0,false,5,RULE).ropes().get(0).displayTensionKg());
    }

    @Test void oldRangeStillUsesConfiguredUpperLimit() {
        var legacy = new ForceDisplaySettings(1,kg(40),kg(1400),UpperTrigger.ABOVE,LowerPolicy.ACTUAL,LEGACY,null);
        assertEquals(0,kg(1400).compareTo(apply(1400,1,true,1,legacy).ropes().get(0).displayTensionKg()));
        assertTrue(apply(1401,1,true,2,legacy).ropes().get(0).displayTensionKg().compareTo(kg(1390)) <= 0);
    }

    @Test void motorTriggerKeepsItsOwnBoundaryRule() {
        var motor = new MarkerRange(kg(3000),kg(3090),kg(10),Distribution.UNIFORM_DISCRETE,kg(3100),UpperTrigger.ABOVE);
        var configured = new ForceDisplaySettings(1,kg(40),kg(1400),UpperTrigger.AT_OR_ABOVE,LowerPolicy.FLOOR,SENSOR,motor);
        var atTrigger = apply(1500,3100,1,true,1,configured);
        assertMarker(atTrigger.ropes().get(0).displayTensionKg());
        assertEquals(0,kg(3100).compareTo(atTrigger.winches().get(0).displayTorqueKg()));
        var afterTrigger = apply(1500,3101,1,true,2,configured).winches().get(0);
        assertEquals(kg(3101),afterTrigger.torqueKg());
        assertTrue(afterTrigger.displayTorqueKg().compareTo(kg(3090)) <= 0);
    }

    private TelemetrySample apply(int force, int mode, boolean aligned, long sequence, ForceDisplaySettings rule) {
        return apply(force,0,mode,aligned,sequence,rule);
    }

    private TelemetrySample apply(int force, int motor, int mode, boolean aligned, long sequence, ForceDisplaySettings rule) {
        var modePoint = new PlcDeviceSnapshotBo.Point("mode","operationMode",1,null,null,null,null,null,kg(mode),true);
        var raw = new PlcDeviceSnapshotBo("test",true,sequence,AT,List.of(modePoint),aligned,AT);
        var rope = new TelemetrySample.RopeSample("rope","sensor","winch",kg(force),true);
        var winch = new TelemetrySample.WinchSample("winch",null,null,null,true,false,null,kg(motor),true,false,false,null,null,1);
        var data = new TelemetrySample("test",sequence,AT,List.of(rope),List.of(winch),null,null,null,null,
                null,null,false,1,0,null,"session");
        return resolver.apply(raw,data,null,rule);
    }

    private static void assertMarker(BigDecimal display) {
        assertTrue(display.compareTo(kg(1410))>=0 && display.compareTo(kg(1490))<=0);
        assertEquals(0,display.remainder(kg(10)).signum());
    }

    private static BigDecimal kg(int value) { return BigDecimal.valueOf(value); }
}
