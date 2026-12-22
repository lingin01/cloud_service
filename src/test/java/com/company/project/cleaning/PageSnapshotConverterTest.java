package com.company.project.cleaning;

import com.company.project.domain.bo.LastMeasuredHeight;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.presentation.web.CleaningWebConverter;
import com.company.project.service.cleaning.TestDeviceConverter;
import com.company.project.presentation.web.PageSnapshotConverter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PageSnapshotConverterTest {
    private final PageSnapshotConverter converter = new PageSnapshotConverter();

    @Test void topWaitIsValidAndPreservesHomeStatusContract() {
        var config=new PageSystemBo("SYS-01","现场","plc",List.of(),Set.of("alice"));
        var raw=new PlcDeviceSnapshotBo("plc",true,1,Instant.now(),List.of(
                new PlcDeviceSnapshotBo.Point("state","systemState",1,null,null,null,"",BigDecimal.ONE,BigDecimal.valueOf(7),true)));
        var sample=new TestDeviceConverter().toRealtime(raw,null);
        assertEquals(SystemRealtimeStatusBo.Status.TOP_WAIT,sample.status().systemStatus());
        var home=converter.home(config,Optional.of(sample),Map.of());
        assertTrue(home.statusValid());
        assertEquals("IDLE",home.systemStatus());
        assertEquals("待机",home.systemStatusText());
    }

    @Test void firstOnlinePageDisplaysEachRestoredAxisHeightAndReplacesOnlyTheRecoveredAxis() {
        var config = new PageSystemBo("SYS-01", "现场", "plc-internal",
                List.of(1, 2, 3, 4).stream().map(n ->
                        new PageSystemBo.Winch("WINCH-" + n, "动力" + n, "axis-" + n, n, List.of())).toList(),
                Set.of("alice"));
        var state = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.STANDBY,true,true,false,"","STOP");
        var at = Instant.parse("2026-12-03T00:00:00Z");
        // 本轮首批没有四号身份，三号仍是旧显示值。历史按明确绑定的本轴设备 id 恢复。
        var history = Map.of("axis-3",new LastMeasuredHeight(new BigDecimal("2.345"),at.minusSeconds(60)),
                "axis-4",new LastMeasuredHeight(new BigDecimal("7.891"),at.minusSeconds(30)));
        var first = new TelemetrySample("plc-internal",1,at,List.of(),List.of(
                cardAxis(1,"5.123",true),cardAxis(3,"1.000",false),cardAxis(2,"4.567",true)),
                null,null,null,null,state,null,false,0,0,null,"new-session",Set.of("axis-3/HEIGHT"));
        var page = converter.home(config,Optional.of(first),history);
        assertTrue(page.online());
        assertTrue(page.available());
        assertEquals(new BigDecimal("5.123"),page.systemCurrentHeight());
        assertEquals(new BigDecimal("5.123"),page.winches().get(2).currentHeight());
        assertEquals(new BigDecimal("5.123"),page.winches().get(3).currentHeight());
        assertEquals("REFERENCE_W1",page.winches().get(2).heightQuality());
        assertEquals("REFERENCE_W1",page.winches().get(3).heightQuality());
        assertNull(page.winches().get(2).initialHeight());
        assertNull(page.winches().get(3).initialHeight());
        var next = new TelemetrySample("plc-internal",2,at.plusSeconds(1),List.of(),List.of(
                cardAxis(1,"5.223",true),cardAxis(2,"4.667",true),
                cardAxis(3,"2.400",true),cardAxis(4,"7.891",false)),
                null,null,null,null,state,null,false,0,0,null,"new-session",Set.of("axis-4/HEIGHT"));
        var fresh = converter.home(config,Optional.of(next),history);
        assertEquals(new BigDecimal("2.400"),fresh.winches().get(2).currentHeight());
        assertEquals("GOOD",fresh.winches().get(2).heightQuality());
        assertEquals(new BigDecimal("5.223"),fresh.winches().get(3).currentHeight());
        assertEquals("REFERENCE_W1",fresh.winches().get(3).heightQuality());
        var noHistory = converter.home(config,Optional.of(first),Map.of("axis-2",history.get("axis-4")));
        assertEquals(page.systemCurrentHeight(),noHistory.winches().get(3).currentHeight());
        assertEquals("REFERENCE_W1",noHistory.winches().get(3).heightQuality());
        var beforeHistory = converter.home(config,Optional.of(first),Map.of("axis-4",
                new LastMeasuredHeight(BigDecimal.TEN,at.plusSeconds(1))));
        assertEquals(page.systemCurrentHeight(),beforeHistory.winches().get(3).currentHeight());
        var waiting = converter.home(config,Optional.empty(),history);
        assertEquals(new BigDecimal("7.891"),waiting.winches().get(3).currentHeight());
        assertNull(waiting.winches().get(3).initialHeight());
    }

    private static TelemetrySample.WinchSample cardAxis(int slot,String height,boolean measured) {
        return new TelemetrySample.WinchSample("axis-"+slot,new BigDecimal(height),null,null,true,false,"",
                null,false,measured,false,"STANDBY","STOP",0);
    }

    private PageSystemBo system() {
        return new PageSystemBo("SYS-01", "实际系统名称", "plc-internal", List.of(
                new PageSystemBo.Winch("WINCH-01", "现场一号", "axis-A", 1, List.of(
                        new PageSystemBo.Sensor("SENSOR-01", "左索", "load-A", "rope-A", 1),
                        new PageSystemBo.Sensor("SENSOR-02", "右索", "load-B", "rope-B", 2)))), Set.of("alice"));
    }

    private TelemetrySample sample(SystemRealtimeStatusBo status) {
        var at = Instant.parse("2000-01-01T00:00:00Z");
        var right = new BigDecimal("1200");
        // 首页接收已完成展示换算的采样，原值、展示值和观测时间都要提供。
        return new TelemetrySample("plc-internal", 12L, at,
                List.of(new TelemetrySample.RopeSample("rope-A", "load-A", "axis-A", BigDecimal.ZERO, true, BigDecimal.ZERO, BigDecimal.ZERO, at),
                        new TelemetrySample.RopeSample("rope-B", "load-B", "axis-A", right, true, right, right, at)),
                List.of(new TelemetrySample.WinchSample("axis-A", new BigDecimal("8"), new BigDecimal("12"),
                        new BigDecimal("600"), true, false, "", new BigDecimal("2200"), true, true, true,
                        "STANDBY", "STOP", 2)),
                new BigDecimal("600"), new BigDecimal("12"), new BigDecimal("8"), BigDecimal.ZERO,
                status, null, false, 2, 1, null);
    }

    @Test void confirmedFaultReportsZeroAndUsesOnlyHealthySiblingForTotalAndAverage() {
        var state = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.STANDBY,true,true,false,"","STOP");
        var seed = sample(state);
        var at = seed.sampledAt();
        var healthy = new TelemetrySample.RopeSample("rope-A","load-A","axis-A",new BigDecimal("520"),true,
                new BigDecimal("520"),new BigDecimal("520"),at);
        var faulty = new TelemetrySample.RopeSample("rope-B","load-B","axis-A",null,false,null,null,at,"SENSOR_FAULT");
        var mixed = seed.withForceReadings(List.of(healthy,faulty),seed.winches());
        var page = converter.home(system(),Optional.of(mixed));
        assertEquals("INVALID",page.sensors().get(1).quality());
        assertEquals("SENSOR_FAULT",page.sensors().get(1).missingReason());
        assertEquals(0,page.sensors().get(1).pressure().signum());
        assertEquals(0,new BigDecimal("520").compareTo(page.winches().get(0).totalTension()));
        assertEquals(0,new BigDecimal("520").compareTo(page.totalTension()));
        assertEquals(0,new BigDecimal("520").compareTo(page.averageTension()));
        assertEquals(0,mixed.systemDisplayTension().compareTo(new BigDecimal("520")));
        var missing = new TelemetrySample.RopeSample("rope-B","load-B","axis-A",null,false);
        assertNull(seed.withForceReadings(List.of(healthy,missing),seed.winches()).systemDisplayTension());
    }

    @Test void preservesActualIdentitiesAndKgWithoutDiscardingOldTimestampOrValidZero() throws Exception {
        var state = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.STANDBY, true, true, false, "", "STOP");
        var view = converter.home(system(), Optional.of(sample(state)));
        assertEquals("IDLE", view.systemStatus());
        assertEquals("现场一号", view.winches().get(0).winchName());
        assertEquals("WINCH-01", view.sensors().get(0).winchCode());
        assertEquals(0, view.sensors().get(0).pressure().compareTo(BigDecimal.ZERO));
        assertEquals(0, view.sensors().get(1).pressure().compareTo(new BigDecimal("1200")));
        assertEquals(0, view.averageTension().compareTo(new BigDecimal("600")));
        assertEquals("GOOD",view.sensors().get(0).quality());
        assertEquals("kg", view.sensors().get(0).unit());
        assertEquals("AXIS", view.winches().get(0).speedSource());
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"), view.updatedAt());
        assertEquals("12", view.sequence());
        assertNull(view.isMoving(), "overall or axis state is not independent movement evidence");
        assertEquals(new BigDecimal("8"), view.systemCurrentHeight());
        assertNull(view.sensors().get(0).status(), "a valid tension is not a PLC NORMAL signal");
        assertFalse(view.sensors().get(0).statusValid());
        var json = new ObjectMapper().findAndRegisterModules().setSerializationInclusion(JsonInclude.Include.NON_NULL)
                .valueToTree(view);
        assertTrue(json.has("systemHeight"));
        assertEquals(0,json.get("systemHeight").decimalValue().compareTo(new BigDecimal("30")), "physical tank height is independent of telemetry availability");
        assertTrue(json.get("sensors").get(0).has("alarmThreshold"));
        assertTrue(json.get("sensors").get(0).get("alarmThreshold").isNull());
    }

    @Test void d201ResettingDisplaysRunningWithoutInventingMovement() {
        var points = new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(PlcMessageFlowTest.point("systemState", 1, "", "", "", "5"));
        for (int slot = 1; slot <= 4; slot++) {
            points.add(PlcMessageFlowTest.point("winchUp", slot, "axis-A", "", "", "0"));
            points.add(PlcMessageFlowTest.point("winchDown", slot, "axis-A", "", "", "0"));
        }
        var snapshot = new PlcDeviceSnapshotBo("plc-internal", true, 12L, Instant.now(), points);
        var actual = new TestDeviceConverter().toRealtime(snapshot, null);
        assertEquals(SystemRealtimeStatusBo.Status.RESETTING, actual.status().systemStatus());
        assertEquals(new BigDecimal("5"), actual.status().plcValues().get("systemState"));
        assertEquals("D201", actual.status().source());

        var home = converter.home(system(), Optional.of(actual));
        assertTrue(home.statusValid());
        assertEquals("RUNNING", home.systemStatus());
        assertEquals("运行", home.systemStatusText());
        assertEquals("RUNNING", home.winches().get(0).operatingStatus());
        assertEquals(Boolean.FALSE, home.isMoving());

        var realtime = new CleaningWebConverter(null, null).realtimeVo("plc-internal", Optional.of(actual));
        assertEquals("RUNNING", realtime.data().status().systemStatus());
        assertEquals("运行", realtime.data().status().systemStatusTextZh());
        assertEquals("运行", realtime.data().winches().get(0).statusTextZh());
        assertFalse(realtime.data().winches().get(0).running());
    }

    @Test void initialOfflinePlaceholdersAndUnknownOnlineStateRemainDistinct() {
        var empty = converter.home(system(), Optional.empty());
        assertFalse(empty.available());
        assertFalse(empty.online());
        assertEquals("OFFLINE",empty.systemStatus());
        assertTrue(empty.statusValid());
        assertEquals(1, empty.winches().size());
        assertEquals(2, empty.sensors().size());
        assertEquals(BigDecimal.ZERO,empty.sensors().get(0).pressure());
        assertNull(empty.sensors().get(0).observedAt());
        assertNull(empty.averageTension());
        assertEquals("PLC_OFFLINE", empty.sensors().get(0).missingReason());

        var unknown = converter.home(system(), Optional.of(sample(new SystemRealtimeStatusBo(
                SystemRealtimeStatusBo.Status.OFFLINE, true, false, false, "", "UNKNOWN"))));
        assertTrue(unknown.online());
        assertNull(unknown.systemStatus());
        assertNull(unknown.winches().get(0).operatingStatus());
        assertNull(unknown.movementDirection());
    }

    @Test void confirmedConnectionFailureKeepsLastReadingsWithoutUsingElapsedTime() {
        var view = converter.home(system(), Optional.of(sample(new SystemRealtimeStatusBo(
                SystemRealtimeStatusBo.Status.OFFLINE, false, false, false, "", "UNKNOWN"))));
        assertEquals("OFFLINE", view.systemStatus());
        assertTrue(view.statusValid());
        assertEquals(new BigDecimal("600"),view.averageTension());
        assertEquals(new BigDecimal("1200"),view.sensors().get(1).pressure());
        assertEquals("LAST_KNOWN", view.sensors().get(1).quality());
        assertEquals(new BigDecimal("8"),view.winches().get(0).currentHeight());
        assertEquals(BigDecimal.ZERO,view.winches().get(0).torqueForce());
        assertEquals(new BigDecimal("1200"),view.winches().get(0).totalTension());
        assertEquals(Instant.parse("2000-01-01T00:00:00Z"),view.updatedAt());
        assertTrue(view.notices().isEmpty());
    }
}
