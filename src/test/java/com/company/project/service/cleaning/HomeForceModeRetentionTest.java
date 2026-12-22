package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.presentation.web.PageSnapshotConverter;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HomeForceModeRetentionTest {
    private final Instant start = Instant.parse("2026-11-18T00:00:00Z");
    private final PageSnapshotConverter pages = new PageSnapshotConverter();
    private final PageSystemBo topology = new PageSystemBo("SYS", "清洗系统", "plc", List.of(
            new PageSystemBo.Winch("WINCH-1", "动力一号", "W1", 1, List.of(
                    new PageSystemBo.Sensor("LOAD-1", "钢绳 1-1", "S1", "R1", 1),
                    new PageSystemBo.Sensor("LOAD-2", "钢绳 1-2", "S2", "R2", 2)))), Set.of());

    private void accept(CleaningSystemState state, long sequence, OperationMode mode, Integer first, int second) {
        var at = start.plusSeconds(sequence);
        var status = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING,
                true, true, false, "", "UP");
        var height = new BigDecimal("8.50");
        var winch = new TelemetrySample.WinchSample("W1", height, BigDecimal.ZERO,
                null, true, true, "", null, false, true, true, "RUNNING", "UP", 1);
        var firstValue = first == null ? null : BigDecimal.valueOf(first);
        var secondValue = BigDecimal.valueOf(second);
        var sample = new TelemetrySample("plc", sequence, at, List.of(
                new TelemetrySample.RopeSample("R1","S1","W1",firstValue,first!=null,firstValue,firstValue,at),
                new TelemetrySample.RopeSample("R2","S2","W1",secondValue,true,secondValue,secondValue,at)),
                List.of(winch), null, null, height, null, status, height, true, 1, 1, null)
                .withForcePolicy(mode,mode,at,null);
        state.update(sample,new PlcDeviceSnapshotBo("plc",true,sequence,at,List.of()));
    }

    @Test void retainsOnlyTheSameModeAndRopeWithoutAddingOldForceToCurrentMeasurements() {
        var state = new CleaningSystemState();
        accept(state,1,OperationMode.MANUAL,900,700);
        var manual = state.realtime("plc");
        var transitioning = pages.home(topology,manual.map(sample -> state.withObservedMode(sample,OperationMode.AUTO,start.plusSeconds(2))));
        assertEquals(BigDecimal.ZERO, transitioning.sensors().get(0).pressure());
        assertEquals(BigDecimal.ZERO, transitioning.totalTension());
        assertEquals("AUTO", transitioning.operationMode());
        assertTrue(transitioning.operationModeConfirmed());

        accept(state,3,OperationMode.AUTO,820,740);
        accept(state,4,OperationMode.MANUAL,960,750);
        accept(state,5,OperationMode.AUTO,null,760);
        var view = pages.home(topology,state.realtime("plc"));
        assertEquals(BigDecimal.valueOf(820),view.sensors().get(0).pressure());
        assertEquals("LAST_KNOWN",view.sensors().get(0).quality());
        assertEquals(BigDecimal.valueOf(760),view.sensors().get(1).pressure());
        // 首页合计缺测时使用初始占位。保留值仍供单绳查看，不能混入本次均值。
        assertEquals(BigDecimal.ZERO,view.winches().get(0).totalTension());
        assertEquals(BigDecimal.ZERO,view.totalTension());
        assertNull(view.averageTension());
        accept(state,6,OperationMode.AUTO,820,760);
        var recovered=pages.home(topology,state.realtime("plc"));
        assertEquals(BigDecimal.valueOf(1580),recovered.winches().get(0).totalTension());
        assertEquals(BigDecimal.valueOf(1580),recovered.totalTension());
        assertEquals(BigDecimal.valueOf(790),recovered.averageTension());
        assertEquals(BigDecimal.ZERO,view.winches().get(0).speed());
        assertEquals("AXIS",view.winches().get(0).speedSource());
    }
}
