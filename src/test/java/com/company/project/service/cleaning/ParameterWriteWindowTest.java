package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.CleaningCommand;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.StoredSettingsBo;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.ParameterWriteInterlock;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.repository.cleaning.CleaningDeviceDao;
import com.company.project.repository.device.DeviceManager;
import com.company.project.security.RolePermissionService;
import com.company.project.service.CleaningCommandService;
import com.company.project.service.CleaningStatisticsService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ParameterWriteWindowTest {
    @Test void homepageUsesOnlyFreshPairedScheduleRegistersFromTheActiveMapping() {
        var definition = new PlcAccessProperties.Device();
        definition.setConfigurationVersion(24L);
        var group = com.company.project.domain.bo.plc.PlcReadGroup.RUN_STATE;
        var fields = java.util.List.of("nextStartHour", "nextStartMinute");
        var now = Instant.parse("2026-12-03T06:12:00Z");
        var readings = new ArrayList<PlcDeviceSnapshotBo.Point>();
        for (int i = 0; i < fields.size(); i++) {
            var mapping = new PlcAccessProperties.Point();
            mapping.setEnabled(true);
            mapping.setAddress(20 + i);
            mapping.setField(fields.get(i));
            mapping.setReadGroupKey(group);
            mapping.setDataType(PlcAccessProperties.DataType.INT16);
            definition.getPoints().add(mapping);
            var value = BigDecimal.valueOf(i == 0 ? 14 : 20);
            readings.add(new PlcDeviceSnapshotBo.Point(fields.get(i), fields.get(i), 1, null, null, null,
                    null, null, value, true, value, now));
        }
        var acquisition = new com.company.project.domain.bo.plc.PlcAcquisition(
                group.category(), "current", 2L, null, Set.of(group), null, 24L);
        java.util.function.Function<Instant, com.company.project.domain.bo.plc.NextStartReading> next = at -> ParameterWriteWindow.nextStartTime(
                definition, definition.collectionPolicy(), new PlcDeviceSnapshotBo("plc", true, 1, now,
                        readings, false, null, acquisition), at);
        assertEquals(java.time.LocalDateTime.of(2026, 12, 3, 14, 20), next.apply(now).scheduledFor());
        assertFalse(next.apply(now).retained());
        var devices = mock(DeviceManager.class);
        when(devices.activeDevice("plc")).thenReturn(java.util.Optional.of(definition));
        var registry = mock(com.company.project.repository.device.PageSystemRegistry.class);
        when(registry.all()).thenReturn(java.util.List.of(new com.company.project.domain.bo.page.PageSystemBo(
                "ZQJ-01", "一号", "plc", java.util.List.of(), Set.of())));
        var service = new CleaningServiceImpl(devices, mock(CleaningCommandService.class),
                mock(CleaningStatisticsService.class), registry);
        var good = new PlcDeviceSnapshotBo("plc", true, 1, now, readings, false, null, acquisition);
        var offline = new PlcDeviceSnapshotBo("plc", false, 2, now.plusSeconds(1),
                java.util.List.of(), false, null, acquisition);
        try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
            clock.when(Instant::now).thenReturn(now);
            // 即使有序历史还没分发，首页也可直接读取当前连接的同组排程。
            when(devices.displayGroup("plc",group)).thenReturn(java.util.Optional.of(
                    new com.company.project.repository.device.DisplayReadings.View(true,good)));
            assertEquals(next.apply(now),service.nextStartTime("plc").orElseThrow());
            when(devices.displayGroup("plc",group)).thenReturn(java.util.Optional.empty());
            service.acceptDeviceSnapshot(good);
            // 第一次打开首页时 PLC 已离线，排程必须来自采集路径。
            service.acceptDeviceSnapshot(offline);
            var retained = service.nextStartTime("plc").orElseThrow();
            assertTrue(retained.retained());
            assertEquals(next.apply(now).scheduledFor(), retained.scheduledFor());
        }
        assertNull(next.apply(now.plusSeconds(30)));
        definition.setConfigurationVersion(25L);
        assertNull(next.apply(now));
        definition.setConfigurationVersion(24L);
        definition.getPoints().get(0).setEnabled(false);
        assertNull(next.apply(now));
        definition.getPoints().get(0).setEnabled(true);
        assertTrue(next.apply(now).dateConfirmed());
        for (int minute : new int[]{12, 5, 60}) {
            var value = BigDecimal.valueOf(minute);
            readings.set(1, new PlcDeviceSnapshotBo.Point("nextStartMinute", "nextStartMinute", 1,
                    null, null, null, null, null, value, true, value, now));
            if (minute == 60) assertNull(next.apply(now));
            else {
                assertFalse(next.apply(now).dateConfirmed());
                assertFalse(next.apply(now).retained());
                assertEquals(java.time.LocalTime.of(14, minute), next.apply(now).scheduledFor().toLocalTime());
            }
        }
        var twenty = BigDecimal.valueOf(20);
        readings.set(1, new PlcDeviceSnapshotBo.Point("nextStartMinute", "nextStartMinute", 1,
                null, null, null, null, null, twenty, true, twenty, now));
        var hour = readings.get(0);
        readings.set(0, new PlcDeviceSnapshotBo.Point(hour.pointId(), hour.field(), 1, null, null, null, null,
                null, hour.value(), true, hour.value(), now.minusMillis(100)));
        assertNull(next.apply(now));
        readings.remove(0);
        assertNull(next.apply(now));
    }

    @Test void fiveMinuteBoundaryUsesShanghaiTimeAndRejectsAnUnconfirmedSchedule() {
        var values = stationaryAt(0, 0);
        var before = Instant.parse("2026-12-02T06:14:59Z");
        assertNull(ParameterWriteInterlock.blockedReason((field,slot) -> values.get(field+slot),false,before,before));
        assertNotNull(ParameterWriteInterlock.blockedReason((field,slot) -> values.get(field+slot),false,before,before.plusSeconds(1)));
        assertNotNull(ParameterWriteInterlock.blockedReason((field,slot) -> values.get(field+slot),false,null,before));
        assertNotNull(ParameterWriteInterlock.blockedReason((field,slot) -> values.get(field+slot),false,before,before.plusSeconds(302)));
        values.remove("nextStartMinute1");
        assertNotNull(ParameterWriteInterlock.blockedReason((field,slot) -> values.get(field+slot),false,before,before));
    }

    @Test void topStayAllowsAnActiveRoundOnlyWhileAllFourWinchesAndTheSystemAreStopped() {
        var values = stationaryAt(2, 1);
        var now = Instant.parse("2026-12-02T06:00:00Z");
        java.util.function.Supplier<String> reason = () -> ParameterWriteInterlock.blockedReason(
                (field,slot) -> values.get(field+slot),true,now,now);
        assertNull(reason.get());
        for (String field : java.util.List.of("winchDown4","winchUp3","fault1","systemState1","automaticRunState1")) {
            var prior = values.put(field,BigDecimal.ONE);
            assertNotNull(reason.get(),field);
            values.put(field,prior);
        }
    }

    private static java.util.Map<String,BigDecimal> stationaryAt(int stage, int cycle) {
        var values = new java.util.HashMap<String,BigDecimal>();
        values.put("systemState1",BigDecimal.valueOf(2));
        values.put("automaticRunState1",BigDecimal.valueOf(stage));
        values.put("automaticCycleActive1",BigDecimal.valueOf(cycle));
        values.put("fault1",BigDecimal.ZERO);
        values.put("nextStartHour1",BigDecimal.valueOf(14));
        values.put("nextStartMinute1",BigDecimal.valueOf(20));
        for (int slot=1;slot<=4;slot++) {
            values.put("winchDown"+slot,BigDecimal.ZERO);
            values.put("winchUp"+slot,BigDecimal.ZERO);
        }
        return values;
    }

    @Test void rejectsUnsafeWindowsAndRegistersOnlyWhenAllFourDevicesAreStopped() {
        var statistics = mock(CleaningStatisticsService.class);
        when(statistics.runtimeEnabled()).thenReturn(true);
        var baseline=new CleaningSettingsBo(LocalTime.of(8, 30), 1800L, new BigDecimal("3"));
        when(statistics.storedSettings("plc")).thenReturn(new StoredSettingsBo(0,baseline,0L,baseline,"APPLIED",""));
        var commands = mock(CleaningCommandService.class);
        when(commands.reject(any(),eq("PARAMETER_WINDOW_CLOSED"),anyString())).thenAnswer(call ->
                receipt(call.getArgument(0),CleaningCommandStatusBo.State.REJECTED,call.getArgument(1)));
        when(commands.submit(any())).thenAnswer(call -> receipt(call.getArgument(0),CleaningCommandStatusBo.State.QUEUED,"QUEUED"));
        var props=new PlcAccessProperties();
        props.setEnabled(true);
        var definition=new PlcAccessProperties.Device();
        definition.setId("plc");
        definition.setEnabled(true);
        definition.setWritesEnabled(true);
        props.getDevices().add(definition);
        var devices=new DeviceManager(props,mock(CleaningDeviceDao.class));
        var service = new CleaningServiceImpl(devices, commands, statistics);
        var context = new CleaningOperationContext("params-1", "plc", "operator", Set.of(RolePermissionService.WRITE_RUN_PARAMETERS));
        var maxInterval = new CleaningSettingsBo(LocalTime.of(8, 30), 604800L, new BigDecimal("4"));

        devices.recordSnapshot(snapshot(1, true, true, true, 0, Instant.now()));
        var blocked=service.saveStoredSettings(context, 0, maxInterval);
        assertEquals("PARAMETER_WINDOW_CLOSED",blocked.receipt().code());
        assertEquals(baseline,blocked.saved());
        assertEquals(0,blocked.savedVersion());
        verify(statistics, never()).saveSettings(any(), anyLong(), any());
        verify(commands, never()).submit(any());

        devices.recordSnapshot(snapshot(2, true, false, true, 4, Instant.now()));
        assertNotNull(service.parameterEditBlockedReason("plc"));
        devices.recordSnapshot(snapshot(3, true, false, true, 0, Instant.now().minusSeconds(60)));
        assertNotNull(service.parameterEditBlockedReason("plc"));
        devices.recordSnapshot(snapshot(4, true, false, true, 0, Instant.now()));
        assertNull(service.parameterEditBlockedReason("plc"));
        assertThrows(IllegalArgumentException.class, () -> service.saveStoredSettings(context, 0,
                new CleaningSettingsBo(LocalTime.of(8, 30), 604860L, BigDecimal.ONE)));
        assertThrows(IllegalArgumentException.class, () -> service.saveStoredSettings(context, 0,
                new CleaningSettingsBo(LocalTime.of(8, 30), 5400L, new BigDecimal("5.5"))));
        assertThrows(IllegalArgumentException.class, () -> service.saveStoredSettings(context, 0,
                new CleaningSettingsBo(LocalTime.of(8, 30), 5400L, BigDecimal.ONE, 61)));
        verify(statistics, never()).saveSettings(any(), anyLong(), any());
        verify(commands, never()).submit(any());
        var allowed=service.saveStoredSettings(new CleaningOperationContext("params-2","plc","operator",context.permissions()),0,maxInterval);
        assertEquals("QUEUED",allowed.receipt().code());
        assertEquals(baseline,allowed.saved());
        verify(statistics).saveSettings(any(), eq(0L), eq(maxInterval));
        verify(commands).submit(any());

        devices.recordSnapshot(snapshot(5, false, false, true, 0, Instant.now()));
        assertNotNull(service.parameterEditBlockedReason("plc"));
    }

    private static CleaningCommandStatusBo receipt(CleaningCommand command,CleaningCommandStatusBo.State state,String code) {
        return new CleaningCommandStatusBo(command.requestId(),command.commandId(),command.deviceId(),command.type(),state,
                code,"",command.createdAt(),command.expiresAt(),Instant.now());
    }

    private static PlcDeviceSnapshotBo snapshot(long sequence,boolean online,boolean active,boolean standby,int missingSlot,Instant at) {
        var points=new ArrayList<PlcDeviceSnapshotBo.Point>();
        points.add(point("fault",1,0));
        points.add(point("automaticCycleActive",1,active?1:0));
        points.add(point("systemState",1,standby?2:1));
        for (int slot=1;slot<=4;slot++) {
            points.add(point("winchUp",slot,0));
            if (slot!=missingSlot) points.add(point("winchDown",slot,0));
        }
        return new PlcDeviceSnapshotBo("plc",online,sequence,at,points);
    }

    private static PlcDeviceSnapshotBo.Point point(String field, int slot, int value) {
        return new PlcDeviceSnapshotBo.Point(field + "-" + slot, field, slot, null, null, null, null,
                BigDecimal.ONE, BigDecimal.valueOf(value), true);
    }
}
