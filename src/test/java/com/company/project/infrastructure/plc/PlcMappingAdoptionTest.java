package com.company.project.infrastructure.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.RequestResult;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.State;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.Status;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise actual scheduler adoption while communication is blocked; no TCP connection or PLC writes. */
class PlcMappingAdoptionTest {
    @Test void onlyReadyAndRunningMappingsRequestAnEarlyWakeup() {
        var service = service();
        try {
            assertEquals(50, service.nextIoDelayMs());
            service.publishDefinitions(Map.of("plc-001", mapping(7)));
            service.runCycle(false);
            assertEquals(50, service.nextIoDelayMs());
            service.publishReadyMappings(Map.of("plc-001",7L));
            assertEquals(1, service.nextIoDelayMs());
            maintenance(service, State.STOPPED);
            assertEquals(50, service.nextIoDelayMs());
            assertNull(service.connection("plc-001").orElseThrow().lastSuccessAt());
        } finally { service.shutdown(); }
    }

    @Test void pendingDefinitionDoesNotBecomeAnAdoptedVersionUntilTheWorkerAppliesIt() {
        var service = service();
        try {
            maintenance(service, State.STOPPED);
            var mapping = mapping(7);
            service.publishDefinitions(Map.of("plc-001", mapping));
            assertTrue(service.appliedMappingVersion("plc-001").isEmpty());
            service.runCycle(false);
            assertEquals(7L, service.appliedMappingVersion("plc-001").orElseThrow());
            assertEquals(7L, service.appliedPolicy("plc-001").orElseThrow().version());
            assertTrue(service.communicationBlocked("plc-001"));
            var connection = service.connection("plc-001").orElseThrow();
            assertFalse(connection.online());
            assertNull(connection.lastSuccessAt());
        } finally { service.shutdown(); }
    }

    @Test void pendingReplacementKeepsTheOldAdoptedVersionUntilStoppingCompletes() {
        var service = service();
        try {
            maintenance(service, State.STOPPED);
            service.publishDefinitions(Map.of("plc-001", mapping(7)));
            service.runCycle(false);
            maintenance(service, State.STOPPING);
            service.publishDefinitions(Map.of("plc-001", mapping(9)));
            service.runCycle(false);
            assertEquals(7L, service.appliedMappingVersion("plc-001").orElseThrow());
            maintenance(service, State.STOPPED);
            service.runCycle(false);
            assertEquals(9L, service.appliedMappingVersion("plc-001").orElseThrow());
            assertTrue(service.communicationBlocked("plc-001"));
            assertNull(service.connection("plc-001").orElseThrow().lastSuccessAt());
        } finally { service.shutdown(); }
    }

    @Test void firstReadRequiresTheSnapshotsMappingToMatchTheActuallyAdoptedMapping() {
        var service = service();
        try {
            maintenance(service, State.STOPPED);
            service.publishDefinitions(Map.of("plc-001", mapping(7)));
            service.runCycle(false);
            var observedAt = Instant.parse("2026-11-27T00:00:00Z");
            // Policy 7 matches the worker; mapping 9 does not. It must not form first-read evidence.
            ReflectionTestUtils.invokeMethod(service, "publishRead", snapshot(9, observedAt));
            assertTrue(service.firstMappingRead("plc-001", 9).isEmpty());
            assertTrue(service.firstSamples("plc-001", 7L).isEmpty());
            ReflectionTestUtils.invokeMethod(service, "publishRead", snapshot(7, observedAt.plusSeconds(5)));
            assertEquals(observedAt.plusSeconds(5), service.firstMappingRead("plc-001", 7).orElseThrow().observedAt());
            ReflectionTestUtils.invokeMethod(service, "publishRead", snapshot(9, observedAt.plusSeconds(10)));
            assertEquals(observedAt.plusSeconds(5), service.firstMappingRead("plc-001", 7).orElseThrow().observedAt());
        } finally { service.shutdown(); }
    }

    private static PlcReadSnapshotDto snapshot(long mapping, Instant at) {
        var point = new PlcReadSnapshotDto.PointValue("automatic-run-stage", "automaticRunState", 1,
                null, null, null, null, null, BigDecimal.ONE, true, BigDecimal.ONE, at);
        var batch = new PlcAcquisition(PlcAcquisition.Group.RUNTIME, "test-session", 7L, null,
                Set.of(PlcReadGroup.RUN_STATE), null, mapping);
        return new PlcReadSnapshotDto("plc-001", true, 1, at, List.of(point), false, null, batch);
    }

    private static PlcDeviceService service() {
        var properties = new PlcAccessProperties();
        properties.setEnabled(true);
        properties.setDatabaseConfiguration(true);
        return new PlcDeviceService(properties, new PlcMessageBuffer());
    }

    private static Definition mapping(long version) {
        var device = new PlcAccessProperties.Device();
        device.setId("plc-001");
        device.setHost("do-not-connect.invalid");
        device.setEnabled(true);
        device.setConfigurationVersion(version);
        var phase = new PlcAccessProperties.Point();
        phase.setId("automatic-run-stage");
        phase.setField("automaticRunState");
        phase.setAddress(200);
        phase.setSymbol("D200");
        phase.setDataType(PlcAccessProperties.DataType.INT16);
        phase.setEnabled(true);
        phase.setReadGroupKey(PlcReadGroup.RUN_STATE);
        device.setPoints(List.of(phase));
        return new Definition(device, device.collectionPolicy().bind(device), version);
    }

    private static void maintenance(PlcDeviceService service, State state) {
        var status = new Status(state, null, "test-maintenance", Instant.now());
        service.requestMaintenance("plc-001", () -> new RequestResult(status, status));
    }
}
