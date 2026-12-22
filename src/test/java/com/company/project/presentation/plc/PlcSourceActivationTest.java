package com.company.project.presentation.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.RequestResult;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.SourceStatus;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.State;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.Status;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import com.company.project.service.CleaningStatisticsService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlcSourceActivationTest {
    @Test void aManualStopBeforeTheFirstDatabaseLoadIsKept() {
        var devices = new PlcDeviceService(new PlcAccessProperties(), new PlcMessageBuffer());
        var oldStop = new SourceStatus(1, 1, "old", new Status(State.STOPPED, null, "old-stop", Instant.now()));
        var newStop = new SourceStatus(1, 2, "new", new Status(State.STOPPING, null, "new-stop", Instant.now()));
        devices.requestMaintenance("new", () -> new RequestResult(newStop.status(), newStop.status()));

        assertEquals(List.of(oldStop), devices.restoreMaintenance(() -> List.of(oldStop, newStop)));
        assertTrue(devices.communicationBlocked("new"));
    }

    @Test void loadsRuntimeRulesBeforePollingNewSourcesAndRetriesOnlyFailedChanges() {
        var props=new PlcAccessProperties();
        props.setEnabled(true);
        props.setDatabaseConfiguration(true);
        var workers=mock(BackgroundWorkerRegistrar.class);
        when(workers.registerDedicatedPeriodic(anyString(),any(),any())).thenReturn(true);
        when(workers.registerDedicatedAdaptive(anyString(),any(),any())).thenReturn(true);
        var transport=mock(PlcDeviceService.class);
        var statistics=mock(CleaningStatisticsService.class);
        when(statistics.runtimeEnabled()).thenReturn(true);
        var store=mock(PlcPublishedConfigurationStore.class);
        var ingress=new PlcDataIngress(props,workers,transport,new PlcMessageBuffer(),mock(PlcDevicePresentation.class));
        ReflectionTestUtils.setField(ingress,"published",store);
        ReflectionTestUtils.setField(ingress,"statistics",statistics);

        var field=definition("field",1);
        var meter=definition("meter",1);
        var revised=definition("meter",2);
        var original=Map.of("field",field);
        var both=Map.of("field",field,"meter",meter);
        var updated=Map.of("field",field,"meter",revised);
        when(store.active()).thenReturn(original,both,both,updated,updated,updated);
        doThrow(new IllegalStateException("新来源暂未加载")).doNothing()
                .doThrow(new IllegalStateException("新点表暂未加载")).doNothing().when(statistics).refreshRuntimeConfiguration("meter");

        ingress.start();
        try {
            var order=inOrder(statistics,transport);
            ingress.dispatchCycle();
            order.verify(statistics).refreshRuntimeConfiguration("field");
            order.verify(transport).publishDefinitions(original);
            for (var expected:java.util.List.of(original,both,both,updated)) {
                ReflectionTestUtils.setField(ingress,"nextPolicyLoad",0L);
                ingress.dispatchCycle();
                order.verify(statistics).refreshRuntimeConfiguration("meter");
                order.verify(transport).publishDefinitions(expected);
            }
            ReflectionTestUtils.setField(ingress,"nextPolicyLoad",0L);
            ingress.dispatchCycle();
            verify(statistics,times(1)).refreshRuntimeConfiguration("field");
            verify(statistics,times(4)).refreshRuntimeConfiguration("meter");
        } finally { ingress.stop(); }
    }

    private static Definition definition(String id,long version) {
        var device=new PlcAccessProperties.Device();
        device.setId(id);
        device.setConfigurationVersion(version);
        return new Definition(device,device.collectionPolicy(),version);
    }
}
