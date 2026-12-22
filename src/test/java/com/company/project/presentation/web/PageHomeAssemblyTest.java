package com.company.project.presentation.web;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.SystemRealtimeStatusBo;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.page.PageSystemBo;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 首页组装的外部行为：身份绑定、分机汇总、缺测和稳速边界。 */
class PageHomeAssemblyTest {
    private static final Instant TIME = Instant.parse("2026-11-17T03:00:00Z");

    private PageSystemBo system() {
        return new PageSystemBo("SYS", "清洗系统", "plc", List.of(
                new PageSystemBo.Winch("W1", "动力一号", "axis-1", 1, List.of(
                        new PageSystemBo.Sensor("S1", "钢绳一", "sensor-1", "rope-1", 1))),
                new PageSystemBo.Winch("W2", "动力二号", "axis-2", 2, List.of(
                        new PageSystemBo.Sensor("S2", "钢绳二", "sensor-2", "rope-2", 1)))), Set.of());
    }

    private PageSnapshotConverter converter() {
        var device = new PlcAccessProperties.Device();
        device.setId("plc");
        device.setEnabled(true);
        device.setHeightMin(new BigDecimal("1"));
        device.setHeightMax(new BigDecimal("20"));
        var properties = new PlcAccessProperties();
        properties.setEnabled(true);
        properties.setDevices(List.of(device));
        return new PageSnapshotConverter(properties);
    }

    private TelemetrySample.WinchSample winch(String id, String height, String speed) {
        return new TelemetrySample.WinchSample(id, new BigDecimal(height), new BigDecimal(speed), null,
                true, true, "", new BigDecimal("500"), true, true, true, "RUNNING", "UP", 1,
                new BigDecimal("500"), null);
    }

    private TelemetrySample.RopeSample rope(String axis, String sensor, String rope, String value) {
        var force = value == null ? null : new BigDecimal(value);
        return new TelemetrySample.RopeSample(rope, sensor, axis, force, force != null, force, force);
    }

    private TelemetrySample sample(List<TelemetrySample.RopeSample> ropes) {
        var state = new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING, true, true,
                false, "", "UP", "D201", Map.of("fault", BigDecimal.ZERO));
        // 顺序与档案相反；中段速度允许贴近设定值，顶部附近仍保留测量速度。
        return new TelemetrySample("plc", 7, TIME, ropes,
                List.of(winch("axis-2", "19.5", "5.8"), winch("axis-1", "10", "5.8")),
                null, null, null, null, state, new BigDecimal("10"), true, 2, 2,
                new BigDecimal("6"), "capture");
    }

    @Test void bindsByIdentityAndKeepsEachWinchTotalSeparate() {
        var sample = sample(List.of(
                rope("axis-2", "sensor-2", "rope-2", "2000"),
                rope("axis-1", "sensor-1", "rope-1", "1000"),
                rope("other-axis", "sensor-1", "rope-1", "99999")));
        var view = converter().home(system(), Optional.of(sample));

        assertEquals(List.of("W1", "W2"), view.winches().stream().map(w -> w.winchCode()).toList());
        assertEquals(List.of("S1", "S2"), view.sensors().stream().map(s -> s.sensorCode()).toList());
        assertEquals(new BigDecimal("1000"), view.winches().get(0).totalTension());
        assertEquals(new BigDecimal("2000"), view.winches().get(1).totalTension());
        assertEquals(new BigDecimal("3000"), view.totalTension());
        assertEquals(new BigDecimal("1500"), view.averageTension());
        assertEquals(new BigDecimal("6"), view.winches().get(0).speed());
        assertEquals(new BigDecimal("5.8"), view.winches().get(1).speed());
        assertEquals(new BigDecimal("5.9"), view.averageSpeed());
        assertEquals(TIME, view.updatedAt());
        assertEquals("7", view.sequence());
        assertEquals("kg", view.forceUnit());
        assertThrows(UnsupportedOperationException.class, () -> view.sensors().clear());
    }

    @Test void averageUsesMeasuredZeroAndRequiresACompleteSet() {
        var view = converter().home(system(), Optional.of(sample(List.of(
                rope("axis-1", "sensor-1", "rope-1", "0"),
                rope("axis-2", "sensor-2", "rope-2", null)))));
        assertEquals(BigDecimal.ZERO, view.sensors().get(0).pressure());
        assertEquals("GOOD", view.sensors().get(0).quality());
        assertEquals(BigDecimal.ZERO, view.sensors().get(1).pressure());
        assertEquals("NO_MEASUREMENT", view.sensors().get(1).quality());
        assertEquals(BigDecimal.ZERO, view.winches().get(1).totalTension());
        assertEquals(BigDecimal.ZERO, view.totalTension());
        assertNull(view.averageTension());

        var complete = converter().home(system(), Optional.of(sample(List.of(
                rope("axis-1", "sensor-1", "rope-1", "0"),
                rope("axis-2", "sensor-2", "rope-2", "1000")))));
        assertEquals(new BigDecimal("500"), complete.averageTension());
    }

    @Test void missingSnapshotPreservesConfiguredCardsAndInitialHeight() {
        var pages = converter();
        var view = pages.home(system(), Optional.empty());
        assertFalse(view.available());
        assertFalse(view.online());
        assertEquals("OFFLINE", view.systemStatus());
        assertEquals(2, view.winches().size());
        assertEquals(2, view.sensors().size());
        assertEquals(0, BigDecimal.ONE.compareTo(view.systemCurrentHeight()));
        assertTrue(view.winches().stream().allMatch(winch -> BigDecimal.ONE.compareTo(winch.currentHeight()) == 0
                && winch.speed().signum() == 0 && winch.totalTension().signum() == 0));
        assertEquals(BigDecimal.ZERO, view.averageSpeed());
        assertFalse(view.operationModeConfirmed());
        assertEquals(BigDecimal.ONE, pages.detailSnapshot(system(), Optional.empty()).winches().get(0).currentHeight());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(view);
        assertTrue(json.get("systemCurrentHeight").isNumber());
        assertFalse(json.has("updatedAt"));
        assertFalse(json.has("averageSpeedObservedAt"));
        assertFalse(json.get("winches").get(0).has("speedObservedAt"));
        assertEquals(BigDecimal.ONE, view.initialHeight());
        assertEquals(BigDecimal.ZERO, view.totalTension());
        assertNull(view.isMoving());
        assertNull(view.updatedAt());
        assertTrue(view.notices().isEmpty());
    }

    @Test void confirmedDisconnectionKeepsLastHeightAndForce() {
        var offline = sample(List.of(rope("axis-1", "sensor-1", "rope-1", "1000")))
                .withStatus(new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.MAINTENANCE,
                        false, true, false, "", "STOP", "D201"));
        var view = converter().home(system(), Optional.of(offline));
        assertTrue(view.available());
        assertFalse(view.online());
        assertEquals("OFFLINE", view.systemStatus());
        assertEquals(new BigDecimal("10"), view.systemCurrentHeight());
        assertEquals(new BigDecimal("1000"), view.totalTension());
        assertEquals(BigDecimal.ZERO, view.winches().get(0).speed());
        assertFalse(view.operationModeConfirmed());
        assertEquals("UNCONFIRMED",view.winches().get(0).speedSource());
        assertEquals(BigDecimal.ZERO, view.averageSpeed());
        assertEquals("LAST_KNOWN", view.sensors().get(0).quality());
        assertEquals(TIME, view.updatedAt());
        assertTrue(view.notices().isEmpty());
    }
}
