package com.company.project.presentation.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.AlarmRuleStore;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.Action;
import com.company.project.repository.cleaning.CommunicationMaintenanceStore.State;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Source;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.View;
import com.company.project.service.CleaningStatisticsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class PlcStartupCommunicationTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    public static String jsonExtract(String json, String path) throws Exception {
        return JSON.readTree(json).path(path.substring(2)).toString();
    }

    public static String jsonUnquote(String json) throws Exception {
        return JSON.readTree(json).asText();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restartRestoresOnlyThePreviousStopOnceConfigurationIsReady(boolean stopConfirmed) {
        try (var database = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true)) {
            var jdbc = new NamedParameterJdbcTemplate(database);
            var sql = jdbc.getJdbcTemplate();
            sql.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.company.project.presentation.plc.PlcStartupCommunicationTest.jsonExtract'");
            sql.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.company.project.presentation.plc.PlcStartupCommunicationTest.jsonUnquote'");
            sql.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY, enabled INT, deleted INT)");
            sql.execute("CREATE TABLE data_source(id BIGINT, system_id BIGINT, source_code VARCHAR, protocol VARCHAR, deleted INT)");
            sql.execute("CREATE TABLE user_account(id BIGINT, username VARCHAR, enabled INT, deleted INT)");
            sql.execute("CREATE TABLE run_record(system_id BIGINT, state VARCHAR, voided_at TIMESTAMP)");
            sql.execute("""
                    CREATE TABLE operation_record(id BIGINT AUTO_INCREMENT PRIMARY KEY, operation_code VARCHAR, system_id BIGINT,
                      source_id BIGINT, origin VARCHAR, operation_type VARCHAR, operator_user_id BIGINT, operator_name_snapshot VARCHAR,
                      target_type VARCHAR, target_id BIGINT, request_id VARCHAR UNIQUE, request_hash VARCHAR, requested_value VARCHAR,
                      before_value VARCHAR, after_value VARCHAR, requested_at TIMESTAMP, confirmed_at TIMESTAMP, status VARCHAR,
                      execution_state VARCHAR, result_code VARCHAR, updated_at TIMESTAMP, sent_at TIMESTAMP, expires_at TIMESTAMP)
                    """);
            sql.update("INSERT INTO site_system VALUES(1,1,0)");
            sql.update("INSERT INTO data_source VALUES(2,1,'plc','MODBUS_TCP',0)");
            sql.update("INSERT INTO user_account VALUES(3,'operator',1,0)");

            var configs = mock(PlcPublishedConfigurationStore.class);
            var alarms = mock(AlarmRuleStore.class);
            var source = new Source(1, 2, "plc", "PLC", "MODBUS_TCP", true);
            var device = new PlcAccessProperties.Device();
            device.setId(source.code());
            device.setConfigurationVersion(1L);
            var mapping = new Definition(device, device.collectionPolicy(), 1L);
            when(configs.source(1, 2)).thenReturn(source);
            when(configs.hasMapping(1, 2)).thenReturn(true);
            when(configs.current(source)).thenReturn(new View(1L, mapping));
            var maintenance = new CommunicationMaintenanceStore(jdbc, JSON, configs, alarms);
            maintenance.request(source, UUID.randomUUID().toString(), Action.STOP, "operator", false);
            var oldStop = maintenance.trackedSources().get(0);
            if (stopConfirmed) maintenance.complete(oldStop, false, null);

            var props = new PlcAccessProperties();
            props.setEnabled(true);
            props.setDatabaseConfiguration(true);
            var messages = new PlcMessageBuffer();
            var devices = spy(new PlcDeviceService(props, messages));
            doReturn(Optional.of(1L)).when(devices).appliedMappingVersion("plc");
            var workers = mock(BackgroundWorkerRegistrar.class);
            when(workers.registerDedicatedPeriodic(anyString(), any(), any())).thenReturn(true);
            when(workers.registerDedicatedAdaptive(anyString(), any(), any())).thenReturn(true);
            var ingress = new PlcDataIngress(props, workers, devices, messages, mock(PlcDevicePresentation.class));
            ReflectionTestUtils.setField(ingress, "maintenance", maintenance);
            ReflectionTestUtils.setField(ingress, "published", configs);
            ReflectionTestUtils.setField(ingress, "alarmRules", alarms);
            ReflectionTestUtils.setField(ingress, "statistics", mock(CleaningStatisticsService.class));
            ingress.start();
            try {
                dispatch(ingress);
                assertEquals(State.STOPPED, maintenance.status(source).state(), "没有可用点表时允许继续维护");
                when(configs.active()).thenReturn(Map.of("plc", mapping));
                dispatch(ingress);
                assertEquals(State.RESUMING, maintenance.status(source).state());
                assertTrue(messages.communicationBlocked("plc"));
                when(alarms.communicationReady("plc", 1L)).thenReturn(true);
                when(alarms.savedRevision(1)).thenReturn(7L);
                when(alarms.communicationReady("plc", 1L, 7L)).thenReturn(true);
                dispatch(ingress);
                assertEquals(State.RUNNING, maintenance.status(source).state());
                assertFalse(messages.communicationBlocked("plc"));

                String newStop = UUID.randomUUID().toString();
                devices.requestMaintenance("plc", () -> maintenance.request(source, newStop, Action.STOP, "operator", false));
                dispatch(ingress);
                dispatch(ingress);
                assertEquals(State.STOPPED, maintenance.status(source).state());
                assertTrue(messages.communicationBlocked("plc"));
                assertEquals(newStop, maintenance.resumeAfterRestart(oldStop).requestId());
                assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM operation_record WHERE operator_user_id IS NULL AND status='CONFIRMED'", Integer.class));
            } finally {
                ingress.stop();
            }
        }
    }

    private static void dispatch(PlcDataIngress ingress) {
        ReflectionTestUtils.setField(ingress, "nextPolicyLoad", 0L);
        ReflectionTestUtils.setField(ingress, "nextReadinessCheck", 0L);
        ReflectionTestUtils.setField(ingress, "nextMaintenancePoll", 0L);
        ingress.dispatchCycle();
    }
}
