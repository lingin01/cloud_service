package com.company.project.config;

import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcPointEvidence.LogMode;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.StartupCheckException;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CutoverOutputCheckTest {
    private static final String SOURCE = "--smartwash.cutover.output-source-id=42";
    private static final String VERSION = "--smartwash.cutover.mapping-version=22";
    private static final String CODE = "plc-001";
    private final PlcAccessProperties plc = new PlcAccessProperties();
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final PlcPublishedConfigurationStore store = mock(PlcPublishedConfigurationStore.class);
    private final CutoverOutputCheck check = new CutoverOutputCheck(plc, jdbc, store);

    @Test void registeredOnlyDuringProductionPreview() {
        for (String profiles : List.of("prod", "cutover", "dev", "prod,cutover")) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profiles.split(","));
                context.registerBean(PlcAccessProperties.class, () -> plc);
                context.registerBean(NamedParameterJdbcTemplate.class, () -> jdbc);
                context.registerBean(PlcPublishedConfigurationStore.class, () -> store);
                context.register(CutoverOutputCheck.class);
                context.refresh();
                assertEquals(profiles.equals("prod,cutover") ? 1 : 0,
                        context.getBeansOfType(CutoverOutputCheck.class).size());
            }
        }
        verifyNoInteractions(jdbc, store);
    }

    @Test void requiresExplicitPairedArgumentsAndBothAcquisitionSwitchesOff() {
        check.run(new DefaultApplicationArguments("--spring.profiles.active=prod,cutover"));
        for (String[] args : List.of(new String[]{SOURCE}, new String[]{VERSION},
                new String[]{SOURCE, VERSION, VERSION}, new String[]{SOURCE + "x", VERSION},
                new String[]{SOURCE, VERSION.replace("22", "0")}, new String[]{SOURCE, VERSION + "9".repeat(18)})) {
            assertThrows(StartupCheckException.class, () -> check.run(new DefaultApplicationArguments(args)));
        }
        plc.setEnabled(true);
        assertThrows(StartupCheckException.class, this::runCheck);
        plc.setEnabled(false);
        plc.setDatabaseConfiguration(true);
        assertThrows(StartupCheckException.class, this::runCheck);
        verifyNoInteractions(jdbc, store);
    }

    @Test void usesExpandedPolicyAndDeviceMappingVersionWithoutPublishingOrWriting() {
        var device = device();
        device.getPoints().add(output(5));
        given(device, policy(device));
        runCheck();
        verify(jdbc).queryForList(startsWith("SELECT"), eq(Map.of("sourceId", 42L)), eq(String.class));
        verify(store).active();
        verifyNoMoreInteractions(jdbc, store);
    }

    @Test void requiresUniqueSourceAndMatchingPublishedDevice() {
        when(jdbc.queryForList(anyString(), anyMap(), eq(String.class)))
                .thenReturn(List.of()).thenReturn(List.of(CODE, "plc-002")).thenReturn(List.of(CODE));
        assertThrows(StartupCheckException.class, this::runCheck);
        assertThrows(StartupCheckException.class, this::runCheck);
        verifyNoInteractions(store);
        when(store.active()).thenReturn(Map.of());
        assertThrows(StartupCheckException.class, this::runCheck);
        var device = device();
        given(device, policy(device));
        device.setConfigurationVersion(21L);
        assertThrows(StartupCheckException.class, this::runCheck);
        device.setConfigurationVersion(22L);
        device.setId("plc-002");
        assertThrows(StartupCheckException.class, this::runCheck);
    }

    @Test void rejectsEachMissingPointConflictsAndIncorrectReadOrLogSettings() {
        for (int i = 0; i < 5; i++) {
            var device = device();
            device.getPoints().remove(i);
            given(device, policy(device));
            assertThrows(StartupCheckException.class, this::runCheck);
        }
        for (Consumer<PlcAccessProperties.Point> change : List.<Consumer<PlcAccessProperties.Point>>of(
                p -> p.setEnabled(false), p -> p.setAddress(64517), p -> p.setFunctionCode(5),
                p -> p.setDataType(PlcAccessProperties.DataType.INT16), p -> p.setLogMode(LogMode.PERIODIC),
                p -> p.setField("other"), p -> p.setSymbol("Y5"), p -> p.setReadGroupKey(PlcReadGroup.RUN_STATE))) {
            var device = device();
            change.accept(device.getPoints().get(4));
            given(device, policy(device));
            assertThrows(StartupCheckException.class, this::runCheck);
        }
        var device = device();
        var alias = output(5);
        alias.setAddress(64512);
        device.getPoints().add(alias);
        given(device, policy(device));
        assertThrows(StartupCheckException.class, this::runCheck);
    }

    @Test void rejectsDisabledGroupOrPointNotSelected() {
        var device = device();
        for (boolean enabled : List.of(true, false)) {
            var groups = policy(device).groups().stream().map(g -> g.groupKey() != PlcReadGroup.FAULT_STATUS ? g
                    : new PlcCollectionPolicy.GroupConfig(g.groupKey(), g.category(), enabled, g.intervalMs(),
                    enabled ? g.pointIds().subList(0, 4) : g.pointIds())).toList();
            given(device, new PlcCollectionPolicy(100, 100, 100, 100, 1000, groups));
            assertThrows(StartupCheckException.class, this::runCheck);
        }
    }

    @Test void rejectsAnAdditionalWriteToTheSameCoilEvenWithAnotherName() {
        var device = device();
        var write = output(0);
        write.setSymbol("other");
        write.setFunctionCode(5);
        device.setParameterCommit(write);
        given(device, policy(device));
        assertThrows(StartupCheckException.class, this::runCheck);
    }

    private void runCheck() {
        check.run(new DefaultApplicationArguments(SOURCE, VERSION));
    }

    private void given(PlcAccessProperties.Device device, PlcCollectionPolicy policy) {
        when(jdbc.queryForList(anyString(), eq(Map.of("sourceId", 42L)), eq(String.class))).thenReturn(List.of(CODE));
        when(store.active()).thenReturn(Map.of(CODE, new PlcPublishedConfigurationStore.Definition(device, policy, 23L)));
    }

    private static PlcCollectionPolicy policy(PlcAccessProperties.Device device) {
        return new PlcCollectionPolicy(100, 100, 100, 100, 1000).bind(device);
    }

    private static PlcAccessProperties.Device device() {
        var device = new PlcAccessProperties.Device();
        device.setId(CODE);
        device.setEnabled(true);
        device.setConfigurationVersion(22L);
        for (int i = 0; i < 5; i++) device.getPoints().add(output(i));
        return device;
    }

    private static PlcAccessProperties.Point output(int n) {
        var point = new PlcAccessProperties.Point();
        point.setEnabled(true);
        point.setSymbol("Y" + n);
        point.setId("event-Y" + n);
        point.setField("fieldEvent_Y" + n);
        point.setAddress(64512 + n);
        point.setFunctionCode(1);
        point.setDataType(PlcAccessProperties.DataType.BOOLEAN);
        point.setReadGroupKey(PlcReadGroup.FAULT_STATUS);
        point.setLogMode(LogMode.CHANGE);
        return point;
    }
}
