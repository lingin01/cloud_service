package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.PageApiException;
import com.company.project.repository.device.DeviceManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RunParameterConfigurationTest {
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final PlcPublishedConfigurationStore store = new PlcPublishedConfigurationStore(jdbc, mapper, null);
    private final CommandDataStore commands = new CommandDataStore(new SchemaJdbc(jdbc, mapper));

    @Test void previousIntegerVersionIsReadableAndUpgradesBeforeWriting() throws Exception {
        var cabinet = loadCabinet();
        var previous = mapper.convertValue(cabinet, PlcAccessProperties.Device.class);
        var points = new ArrayList<>(previous.getPoints().stream()
                .filter(p -> !PlcParameterMapping.SCHEDULE_FIELDS.contains(p.getField())).toList());
        var formerSecond = points.stream().filter(p -> "settingsDownSpeed".equals(p.getField())).findFirst().orElseThrow();
        formerSecond.setId("settings-start-second");
        formerSecond.setField("settingsStartSecond");
        formerSecond.setSymbol("D107");
        formerSecond.setAddress(107);
        formerSecond.setUnit("s");
        previous.setPoints(points);
        previous.setParameters(previous.getParameters().stream().filter(p -> !"settingDownSpeed".equals(p.getField())).toList());
        previous.setParameterCommit(null);
        assertDoesNotThrow(() -> PlcParameterMapping.validate(previous));
        assertTrue(com.company.project.domain.bo.plc.PlcSettingsCodec.topDwellReadable(previous));
        assertFalse(PlcParameterMapping.writable(previous));
        assertThrows(IllegalArgumentException.class, () -> PlcParameterMapping.commitWrite(previous));
        var next = store.mergeRunParameterMapping(new PlcPublishedConfigurationStore.Definition(previous,
                previous.collectionPolicy().bind(previous)), cabinet);
        assertDoesNotThrow(() -> PlcParameterMapping.validate(next.device()));
        assertTrue(PlcParameterMapping.writable(next.device()));
        assertEquals(Boolean.TRUE, PlcParameterMapping.commitWrite(next.device()).coil());
        assertEquals(next, store.mergeRunParameterMapping(next, cabinet));
    }

    private PlcAccessProperties.Device loadCabinet() throws Exception {
        var env = new StandardEnvironment();
        for (var source : new YamlPropertySourceLoader().load("cabinet", new ClassPathResource("sw22-fixtures/plc.yml")))
            env.getPropertySources().addFirst(source);
        return Binder.get(env).bind("cleaning.plc", PlcAccessProperties.class).get().getDevices().get(0);
    }

    @Test void onlyReplacesCabinetParametersAndRetainsExistingGroupCadence() throws Exception {
        var cabinet = loadCabinet();
        var previous = mapper.convertValue(cabinet, PlcAccessProperties.Device.class);
        previous.setHost("control-cabinet.example");
        previous.setWritesEnabled(false);
        var oldDwell = new PlcAccessProperties.Point();
        oldDwell.setId("settings-top-dwell");
        oldDwell.setField("settingsTopDwellRaw");
        oldDwell.setAddress(109);
        oldDwell.setReadGroupKey(PlcReadGroup.RUN_PARAMETERS);
        var otherPoints = previous.getPoints().stream().filter(point -> point.getReadGroupKey() != PlcReadGroup.RUN_PARAMETERS).toList();
        var oldPoints = new ArrayList<>(otherPoints);
        oldPoints.add(1, oldDwell);
        previous.setPoints(oldPoints);
        previous.setParameters(List.of());
        var policy = previous.collectionPolicy().bind(previous);

        var next = store.mergeRunParameterMapping(new PlcPublishedConfigurationStore.Definition(previous, policy), cabinet);
        var group = next.policy().group(PlcReadGroup.RUN_PARAMETERS);
        assertEquals(5000, group.intervalMs());
        assertEquals("control-cabinet.example", next.device().getHost());
        assertFalse(next.device().isWritesEnabled());
        assertEquals(previous.getVerifiedLowestEncoderCounts(), next.device().getVerifiedLowestEncoderCounts());
        assertEquals(otherPoints, next.device().getPoints().stream()
                .filter(p -> p.getReadGroupKey() != PlcReadGroup.RUN_PARAMETERS).toList());
        assertEquals(policy.group(PlcReadGroup.FAULT_STATUS), next.policy().group(PlcReadGroup.FAULT_STATUS));
        assertTrue(group.enabled());
        assertEquals(8, group.pointIds().size());
        assertEquals(List.of(105, 106, 108, 109, 110, 91, 111, 112), next.device().getPoints().stream()
                .filter(p -> group.pointIds().contains(p.getId())).map(PlcAccessProperties.Point::getAddress).toList());
        assertEquals("settingsIntervalMinute", next.device().getPoints().stream()
                .filter(p -> "D109".equals(p.getSymbol())).findFirst().orElseThrow().getField());
        assertEquals(List.of(100, 101, 102, 103, 104, 90, 113, 114), next.device().getParameters().stream()
                .map(PlcAccessProperties.Point::getAddress).toList());
        assertDoesNotThrow(() -> PlcParameterMapping.validate(next.device()));
        assertEquals(next, store.mergeRunParameterMapping(next, cabinet));
    }

    @Test void savedDisplayUsesPublishedDefinitionWhileNoDefinitionIsAdopted() {
        var properties = new PlcAccessProperties();
        properties.setDatabaseConfiguration(true);
        var manager = new DeviceManager(properties, null);
        var published = mock(PlcPublishedConfigurationStore.class);
        ReflectionTestUtils.setField(manager, "publishedConfigurations", published);
        when(published.topDwellMapped("TEST-SYSTEM", "mock-cabinet")).thenReturn(true);
        assertTrue(manager.activeDevice("mock-cabinet").isEmpty());
        assertTrue(manager.topDwellMapped("TEST-SYSTEM", "mock-cabinet"));
        assertFalse(manager.topDwellMapped("OTHER", "mock-cabinet"));
    }

    @Test void initializesOnlyTheMissingValueWithoutChangingObservationColumns() {
        parameterRows(null);
        when(jdbc.queryForObject(contains("operation_record"), any(MapSqlParameterSource.class), eq(Long.class))).thenReturn(0L);
        when(jdbc.queryForObject(contains("user_account"), any(MapSqlParameterSource.class), eq(Long.class))).thenReturn(1L);
        assertEquals(new PlcPublishedConfigurationStore.ParameterDefault("63", 1800, true),
                commands.initializeTopDwellDefault(1, 63, "admin"));
        verify(jdbc).update(argThat((String sql) -> sql.contains("'topDwellSeconds'")
                        && !sql.contains("observed_value") && !sql.contains("observed_at") && !sql.contains("applied_version")),
                argThat((MapSqlParameterSource params) -> "1800".equals(params.getValue("seconds"))));

        parameterRows("1800");
        assertEquals(new PlcPublishedConfigurationStore.ParameterDefault("63", 1800, false),
                commands.initializeTopDwellDefault(1, 63, "admin"));
        parameterRows("0");
        assertEquals(new PlcPublishedConfigurationStore.ParameterDefault("63", 0, false),
                commands.initializeTopDwellDefault(1, 63, "admin"));
        verify(jdbc, times(1)).update(anyString(), any(MapSqlParameterSource.class));
    }

    @Test void versionConflictAndInFlightSaveCannotWriteDefaults() {
        parameterRows(null);
        assertThrows(PageApiException.class, () -> commands.initializeTopDwellDefault(1, 62, "admin"));
        when(jdbc.queryForObject(contains("operation_record"), any(MapSqlParameterSource.class), eq(Long.class))).thenReturn(1L);
        assertThrows(PageApiException.class, () -> commands.initializeTopDwellDefault(1, 63, "admin"));
        verify(jdbc, never()).update(anyString(), any(MapSqlParameterSource.class));
    }

    private void parameterRows(String dwell) {
        var rows = new ArrayList<Map<String, Object>>();
        rows.add(Map.of("parameter_key", "startTime", "desired_value", "08:30", "desired_version", 63L, "apply_state", "SAVED"));
        rows.add(Map.of("parameter_key", "intervalSeconds", "desired_value", "1800", "desired_version", 63L));
        rows.add(Map.of("parameter_key", "groupSpeedMetersPerMinute", "desired_value", "5", "desired_version", 63L));
        if (dwell != null) rows.add(Map.of("parameter_key", "topDwellSeconds", "desired_value", dwell));
        when(jdbc.queryForList(contains("system_parameter"), any(MapSqlParameterSource.class))).thenReturn(rows);
    }
}
