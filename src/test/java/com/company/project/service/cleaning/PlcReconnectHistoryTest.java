package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.plc.PlcHistorySpool;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.presentation.plc.PlcDataIngress;
import com.company.project.presentation.plc.PlcDevicePresentation;
import com.company.project.repository.device.DeviceManager;
import com.company.project.service.CleaningCommandService;
import com.company.project.service.CleaningSafetyService;
import com.company.project.service.CleaningStatisticsService;
import com.company.project.service.lobby.CleaningLobbyServiceImpl;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlcReconnectHistoryTest {
    @TempDir Path directory;

    @Test void delayedOfflineAndRecoveryAdvanceRealtimeAndKeepTheOriginalRun() throws Exception {
        var properties = new PlcAccessProperties();
        properties.setEnabled(true);
        var mapping = RunHistoryTrackerTest.travelConfig();
        mapping.setId("plc");
        mapping.setEnabled(true);
        mapping.setConfigurationVersion(1L);
        properties.setDevices(List.of(mapping));

        var scheduled = new HashMap<String, Runnable>();
        var workers = mock(BackgroundWorkerRegistrar.class);
        org.mockito.stubbing.Answer<Boolean> register = call -> {
            String name = call.getArgument(0);
            Runnable work = call.getArgument(1);
            return scheduled.putIfAbsent(name, work) == null;
        };
        when(workers.registerDedicatedPeriodic(anyString(), any(), any())).thenAnswer(register);
        when(workers.registerDedicatedAdaptive(anyString(), any(), any())).thenAnswer(register);
        var messages = new PlcMessageBuffer();
        var writes = new ArrayList<Write>();
        var statistics = mock(CleaningStatisticsService.class);
        when(statistics.runtimeEnabled()).thenReturn(true);
        when(statistics.runtimeConfiguration("plc")).thenReturn(Map.of("forceDisplaySettings", HistoryTestBatch.FORCES));
        doAnswer(call -> { writes.add(call.getArgument(0)); return null; }).when(statistics).acceptRuntimeWrite(any());
        var cleaning = new CleaningServiceImpl(new DeviceManager(properties, null), mock(CleaningCommandService.class), statistics);
        var mapper = JsonMapper.builder().findAndAddModules().build();
        var details = new ForceDetailSpool(mapper, directory.resolve("force-details").toString());
        details.travelGzip = true;
        cleaning.setForceDetailSpool(details, true);
        var presentation = spy(new PlcDevicePresentation(new CleaningLobbyServiceImpl(
                cleaning, mock(CleaningSafetyService.class), statistics)));
        var source = mock(PlcDeviceService.class);
        var reads = new ArrayDeque<PlcReadSnapshotDto>();
        doAnswer(call -> { messages.offerSnapshot(reads.removeFirst()); return null; }).when(source).runCycle(true);

        try (var spool = new PlcHistorySpool(directory.resolve("raw-queue").toString(), 0, mapper, workers)) {
            ReflectionTestUtils.setField(messages, "historySpool", spool);
            ReflectionTestUtils.invokeMethod(spool, "start");
            var ingress = new PlcDataIngress(properties, workers, source, messages, presentation);
            ReflectionTestUtils.setField(ingress, "cleaning", cleaning);
            ingress.start();
            try {
                var io = scheduled.get("plc-device-io");
                var writer = scheduled.get("plc-history-spool");
                var consumer = scheduled.get("plc-device-dispatch");
                var standby = batch(1, true, 0, "1");
                var ready = batch(2, true, 0, "1");
                var online = batch(3, true, 1, "1.2");
                for (var frame : List.of(standby, ready, online)) {
                    reads.add(frame);
                    io.run();
                }
                writer.run();
                consumer.run();
                assertTrue(cleaning.hasActiveAutomaticRun("plc"));
                String run = details.loadTracking("plc").active().snapshot().recordCode();

                var offline = batch(4, false, 0, "1.2");
                reads.add(offline);
                io.run();
                writer.run();
                consumer.run();

                var resumed = batch(5, true, 1, "1.4");
                var following = batch(6, true, 1, "1.6");
                reads.add(resumed);
                io.run();
                assertEquals(resumed.sequence(), cleaning.latest("plc").orElseThrow().sequence());
                assertTrue(cleaning.latest("plc").orElseThrow().status().online());
                reads.add(following);
                io.run();
                assertEquals(following.sequence(), cleaning.latest("plc").orElseThrow().sequence());

                // The frames were captured long before this test's wall clock. Keep the pending recovery on its source clock.
                writer.run();
                consumer.run();
                var order = inOrder(presentation);
                for (var frame : List.of(standby, ready, online, offline, resumed, following))
                    order.verify(presentation).onSnapshot(frame);
                assertTrue(cleaning.hasActiveAutomaticRun("plc"));
                var checkpoint = details.loadTracking("plc");
                assertEquals(following.sequence(), checkpoint.sequence());
                assertEquals(run, checkpoint.active().snapshot().recordCode());
                assertTrue(writes.stream().map(Write::run).filter(Objects::nonNull).map(Run::recordCode).allMatch(run::equals));
                assertFalse(messages.hasOrderedSnapshots());
            } finally {
                ingress.stop();
            }
        } finally {
            details.closeTravel();
        }
    }

    private static PlcReadSnapshotDto batch(int sequence, boolean online, int direction, String height) {
        var raw = HistoryTestBatch.travel(RunHistoryTrackerTest.raw(sequence, online, direction, 0, 0, height, 2, 0), direction);
        var points = online ? raw.points().stream().map(point -> new PlcReadSnapshotDto.PointValue(
                point.pointId(), point.field(), point.index(), point.ropeId(), point.sensorId(), point.winchId(), point.unit(),
                point.activeValue(), point.value(), point.valid(), point.rawValue(), point.observedAt())).toList()
                : List.<PlcReadSnapshotDto.PointValue>of();
        return new PlcReadSnapshotDto(raw.deviceId(), raw.online(), raw.sequence(), raw.sampledAt(), points,
                raw.operationModeAligned(), raw.operationModeObservedAt(), raw.acquisition());
    }
}
