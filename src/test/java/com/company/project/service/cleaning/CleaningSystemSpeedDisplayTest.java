package com.company.project.service.cleaning;

import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CleaningSystemSpeedDisplayTest {
    @Test void preservesLastValidSpeedAndTimestampAndKeepsAnActualZero() {
        var state=new CleaningSystemState();
        state.update(sample(1,true,null,false));
        assertNull(state.realtime("plc").orElseThrow().speedDisplay());

        state.update(sample(2,true,new BigDecimal("3.2"),true));
        state.update(sample(3,false,BigDecimal.ZERO,false));
        var offline=state.realtime("plc").orElseThrow().speedDisplay();
        assertEquals(new BigDecimal("3.2"),offline.system().value());
        assertEquals("LAST_KNOWN",offline.devices().get("W1").quality());
        assertEquals("AXIS",offline.devices().get("W1").source());
        assertEquals(Instant.EPOCH.plusSeconds(2),offline.devices().get("W1").observedAt());

        state.update(sample(4,true,BigDecimal.ZERO,false));
        assertEquals("LAST_KNOWN",state.realtime("plc").orElseThrow().speedDisplay().system().quality());
        state.update(sample(5,true,BigDecimal.ZERO,true));
        var zero=state.realtime("plc").orElseThrow().speedDisplay();
        assertEquals(BigDecimal.ZERO,zero.system().value());
        assertEquals("GOOD",zero.system().quality());
        assertEquals("AXIS",zero.system().source());
        assertEquals(Instant.EPOCH.plusSeconds(5),zero.system().observedAt());
    }

    private static TelemetrySample sample(long seq,boolean online,BigDecimal speed,boolean valid) {
        var state=new SystemRealtimeStatusBo(online?SystemRealtimeStatusBo.Status.STANDBY:SystemRealtimeStatusBo.Status.OFFLINE,
                online,true,false,null,"STOP");
        var axis=new TelemetrySample.WinchSample("W1",null,speed,null,online,false,null,null,false,false,valid,
                online?"STANDBY":"OFFLINE","STOP",0);
        return new TelemetrySample("plc",seq,Instant.EPOCH.plusSeconds(seq),List.of(),List.of(axis),null,speed,null,null,state,
                null,false,0,valid?1:0,null);
    }
}
