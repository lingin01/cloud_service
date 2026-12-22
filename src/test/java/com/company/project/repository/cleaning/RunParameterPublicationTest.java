package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.exception.PageApiException;
import com.company.project.repository.cleaning.PlcPublishedConfigurationStore.Definition;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

import static com.company.project.repository.cleaning.PlcPublishedConfigurationStore.PublicationOutcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real SQL and transactions in an isolated in-memory database; never connects to the field PLC or production DB. */
public class RunParameterPublicationTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private SingleConnectionDataSource database;
    private JdbcTemplate sql;
    private TransactionTemplate transaction;
    private PlcPublishedConfigurationStore store;
    private AlarmRuleStore alarms;
    private Device cabinet;
    private Device previous;

    public static String jsonExtract(String json, String path) throws Exception {
        return JSON.readTree(json).path(path.substring(2)).toString();
    }

    public static String jsonUnquote(String json) throws Exception {
        return JSON.readTree(json).asText();
    }

    @BeforeEach void prepare() throws Exception {
        database = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true);
        sql = new JdbcTemplate(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        alarms = mock(AlarmRuleStore.class);
        store = new PlcPublishedConfigurationStore(new NamedParameterJdbcTemplate(database), JSON, alarms);
        sql.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.company.project.repository.cleaning.RunParameterPublicationTest.jsonExtract'");
        sql.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.company.project.repository.cleaning.RunParameterPublicationTest.jsonUnquote'");
        sql.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY, system_code VARCHAR, enabled INT, deleted INT)");
        sql.execute("CREATE TABLE data_source(id BIGINT PRIMARY KEY, system_id BIGINT, source_code VARCHAR, source_name VARCHAR, protocol VARCHAR, enabled INT, deleted INT)");
        sql.execute("CREATE TABLE user_account(id BIGINT PRIMARY KEY, username VARCHAR, enabled INT, deleted INT)");
        sql.execute("CREATE TABLE run_record(system_id BIGINT, state VARCHAR, voided_at TIMESTAMP)");
        sql.execute("CREATE TABLE power_device(id BIGINT PRIMARY KEY, system_id BIGINT, runtime_key VARCHAR, slot_no INT, enabled INT, deleted INT)");
        sql.execute("CREATE TABLE device_component(device_id BIGINT, component_type VARCHAR, runtime_key VARCHAR, rope_key VARCHAR, slot_no INT, enabled INT, deleted INT)");
        sql.execute("""
                CREATE TABLE system_config_version(system_id BIGINT, version_no BIGINT, status VARCHAR,
                  config_json VARCHAR, created_by BIGINT, created_at TIMESTAMP, published_by BIGINT,
                  published_at TIMESTAMP, change_note VARCHAR, UNIQUE(system_id,version_no))
                """);
        sql.execute("""
                CREATE TABLE operation_record(id BIGINT AUTO_INCREMENT PRIMARY KEY, target_type VARCHAR,
                  target_id BIGINT, operation_type VARCHAR, request_id VARCHAR, request_hash VARCHAR,
                  after_value VARCHAR, result_code VARCHAR, updated_at TIMESTAMP)
                """);
        // H2 内的业务代号必须匹配 requireRunParameterSource 的硬编码校验。
        sql.update("INSERT INTO site_system VALUES(1,'ZQJ-01',1,0)");
        sql.update("INSERT INTO data_source VALUES(2,1,'plc-001','cabinet','MODBUS_TCP',1,0)");
        sql.update("INSERT INTO user_account VALUES(3,'operator',1,0)");
        var env = new StandardEnvironment();
        for (var source : new YamlPropertySourceLoader().load("cabinet", new ClassPathResource("sw22-fixtures/plc.yml")))
            env.getPropertySources().addFirst(source);
        cabinet = Binder.get(env).bind("cleaning.plc", PlcAccessProperties.class).get().getDevices().get(0);
        previous = JSON.convertValue(cabinet, Device.class);
        previous.setConfigurationVersion(5L);
        previous.setHost("retained-cabinet.example");
        previous.setWritesEnabled(false);
        previous.setParameterCommit(null);
        previous.setControlIdleIntervalMs(7300);
        var existingPoints = new ArrayList<>(previous.getPoints().stream()
                .filter(p -> p.getReadGroupKey() != PlcReadGroup.RUN_PARAMETERS)
                .filter(p -> !PlcParameterMapping.SCHEDULE_FIELDS.contains(p.getField())).toList());
        // The existing first-publication editor adds D200 to the published baseline.
        if (existingPoints.stream().noneMatch(p -> "automaticRunState".equals(p.getField()))) {
            var phase = new PlcAccessProperties.Point();
            phase.setId("automatic-run-stage");
            phase.setSymbol("D200");
            phase.setAddress(200);
            phase.setEnabled(true);
            phase.setDataType(PlcAccessProperties.DataType.INT16);
            phase.setField("automaticRunState");
            phase.setReadGroupKey(PlcReadGroup.RUN_STATE);
            existingPoints.add(phase);
        }
        previous.setPoints(existingPoints);
        previous.setParameters(List.of());
        seed(5, previous);
        // A personal draft occupies a version number but must never become the merge baseline.
        sql.update("INSERT INTO system_config_version(system_id,version_no,status,config_json) VALUES(1,8,'DRAFT','{}')");
        for (var point : previous.getPoints()) {
            if (!point.isEnabled() || point.getWinchId() == null || point.getWinchId().isBlank()) continue;
            boolean force = "ropeTension".equals(point.getField());
            int slot = force ? (point.getIndex() - 1) / 2 + 1 : point.getIndex();
            sql.update("MERGE INTO power_device KEY(id) VALUES(?,1,?,?,1,0)", slot, point.getWinchId(), slot);
            String kind = switch (point.getField()) {
                case "ropeTension" -> "TENSION_SENSOR";
                case "encoderCount" -> "HEIGHT_ENCODER";
                case "winchTorque", "motorEnableFaultCode", "motorRunningFaultCode" -> "DRIVE_MOTOR";
                default -> null;
            };
            if (kind == null) continue;
            int partSlot = force ? (point.getIndex() - 1) % 2 + 1 : 1;
            sql.update("DELETE FROM device_component WHERE device_id=? AND component_type=? AND slot_no=?", slot, kind, partSlot);
            sql.update("INSERT INTO device_component VALUES(?,?,?,?,?,1,0)", slot, kind, point.getSensorId(), point.getRopeId(), partSlot);
        }
    }

    @AfterEach void close() { database.destroy(); }

    @ParameterizedTest @ValueSource(ints = {107, 290})
    void preservesTheCustomersAdditionalControlPointAndItsCollectionPolicy(int address) throws Exception {
        var extra = JSON.convertValue(cabinet.getPoints().stream().filter(p -> "settingsSpeed".equals(p.getField()))
                .findFirst().orElseThrow(), PlcAccessProperties.Point.class);
        extra.setId("customer-control-read");
        extra.setField("customerControlWord");
        extra.setAddress(address);
        extra.setSymbol("D"+address);
        previous.getPoints().add(extra);
        seed(5, previous);
        stop("STOPPED", 2);
        var next = publish(5, cabinet).definition();
        assertTrue(next.device().getPoints().contains(extra));
        assertTrue(next.policy().group(PlcReadGroup.RUN_PARAMETERS).pointIds().contains(extra.getId()));
        assertTrue(PlcParameterMapping.writable(next.device()));
    }

    @ParameterizedTest @ValueSource(ints = {20, 90, 91, 108})
    void rejectsAConflictingCustomRegisterWithoutReplacingThePublishedMapping(int address) throws Exception {
        var extra = JSON.convertValue(cabinet.getPoints().stream().filter(p -> "settingsSpeed".equals(p.getField()))
                .findFirst().orElseThrow(), PlcAccessProperties.Point.class);
        extra.setId("customer-reserved-read");
        extra.setField("customerControlWord");
        extra.setAddress(address);
        extra.setSymbol("D"+address);
        previous.getPoints().add(extra);
        seed(5, previous);
        stop("STOPPED", 2);
        assertThrows(IllegalArgumentException.class, () -> publish(5, cabinet));
        assertEquals(5, store.current(store.source(1, 2)).version());
    }

    @Test void publishesOnlyTheParameterGroupAndReadsItBackWhileStopped() throws Exception {
        stop("STOPPED", 2);
        var before = store.current(store.source(1, 2)).definition();
        var published = publish(5, cabinet);
        assertEquals(PUBLISHED, published.outcome());
        assertEquals(9, published.version(), "draft version 8 is also occupied");
        var readback = store.current(store.source(1, 2));
        assertEquals(9, readback.version());
        assertEquals(published.definition(), readback.definition());
        var device = readback.definition().device();
        assertEquals(List.of(105,106,108,109,110,91,111,112), device.getPoints().stream()
                .filter(p -> p.getReadGroupKey() == PlcReadGroup.RUN_PARAMETERS).map(PlcAccessProperties.Point::getAddress).toList());
        assertEquals(List.of(100,101,102,103,104,90,113,114), device.getParameters().stream().map(PlcAccessProperties.Point::getAddress).toList());
        assertTrue(PlcParameterMapping.writable(device));
        assertEquals(20, PlcParameterMapping.commitWrite(device).address());
        assertTrue(device.getParameters().stream().allMatch(p -> p.isEnabled() && p.getDataType() == PlcAccessProperties.DataType.INT16));
        assertEquals(7300, readback.definition().policy().group(PlcReadGroup.RUN_PARAMETERS).intervalMs());
        assertEquals(before.device().getPoints(), device.getPoints().stream().filter(p -> p.getReadGroupKey() != PlcReadGroup.RUN_PARAMETERS)
                .filter(p -> !PlcParameterMapping.SCHEDULE_FIELDS.contains(p.getField())).toList());
        var retained = JSON.valueToTree(before.device());
        var actual = JSON.valueToTree(device);
        for (String key : List.of("points", "parameters", "parameterCommit", "configurationVersion")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) retained).remove(key);
            ((com.fasterxml.jackson.databind.node.ObjectNode) actual).remove(key);
        }
        assertEquals(retained, actual, "connection, hardware, calibration and write switch are retained");
        for (var group : before.policy().groups())
            if (group.groupKey() != PlcReadGroup.RUN_PARAMETERS && group.groupKey() != PlcReadGroup.RUN_STATE)
                assertEquals(group, readback.definition().policy().group(group.groupKey()));
        var stateIds = new ArrayList<>(before.policy().group(PlcReadGroup.RUN_STATE).pointIds());
        stateIds.addAll(device.getPoints().stream().filter(p -> PlcParameterMapping.SCHEDULE_FIELDS.contains(p.getField()))
                .map(PlcAccessProperties.Point::getId).toList());
        assertEquals(stateIds, readback.definition().policy().group(PlcReadGroup.RUN_STATE).pointIds());
        var root = JSON.readTree(sql.queryForObject("SELECT config_json FROM system_config_version WHERE version_no=9", String.class));
        assertEquals("retained", root.path("runtime").path("marker").asText());
        assertEquals("other-source", root.path("plcSources").path("99").path("marker").asText());
        assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM operation_record", Integer.class), "no PLC write operation is enqueued");
        assertEquals(3L, sql.queryForObject("SELECT published_by FROM system_config_version WHERE version_no=9", Long.class));
        assertNotNull(sql.queryForObject("SELECT published_at FROM system_config_version WHERE version_no=9", java.sql.Timestamp.class));
        var catalog = store.pointCatalog(1, 2);
        assertEquals(device.getConfigurationVersion(), catalog.mappingVersion());
        assertEquals(8, catalog.points().stream().filter(p -> p.readGroupKey() == PlcReadGroup.RUN_PARAMETERS).count());
        verify(alarms).validateSourceChange(eq(2L), any(), anyMap());
        verify(alarms).validateSourcePolicy(eq(2L), anyMap(), anySet());
        verify(alarms).initializeSource(eq(1L), eq(2L), eq(9L), any());
    }

    @Test void sameContentNeedsNeitherStopReceiptNorIdleRunAndDoesNotCreateVersion() throws Exception {
        var current = store.mergeRunParameterMapping(new Definition(previous, previous.collectionPolicy().bind(previous)), cabinet);
        seed(5, current.device());
        sql.update("INSERT INTO run_record VALUES(1,'RUNNING',NULL)");
        var result = publish(5, cabinet);
        assertEquals(UNCHANGED, result.outcome());
        assertEquals(5, result.version());
        assertEquals(1, publishedCount());
        verifyNoInteractions(alarms);
    }

    @ParameterizedTest @ValueSource(strings = {"RUNNING", "STOPPING", "RESUMING"})
    void actualChangeRequiresTheTargetsConfirmedStop(String state) {
        stop(state, 2);
        stop("STOPPED", 99);
        assertError("PLC_COMMUNICATION_NOT_STOPPED", () -> publish(5, cabinet));
        assertEquals(1, publishedCount());
        verifyNoInteractions(alarms);
    }

    @ParameterizedTest @ValueSource(strings = {"RUNNING", "PAUSED"})
    void activeRunBlocksActualChangeAfterStopReceipt(String state) {
        stop("STOPPED", 2);
        sql.update("INSERT INTO run_record VALUES(1,?,NULL)", state);
        assertError("SYSTEM_RUN_ACTIVE", () -> publish(5, cabinet));
        assertEquals(1, publishedCount());
        verifyNoInteractions(alarms);
    }

    @Test void repeatAndOldBaselineReplayDoNotInsertAnotherVersion() {
        stop("STOPPED", 2);
        var first = publish(5, cabinet);
        sql.update("DELETE FROM operation_record");
        assertEquals(UNCHANGED, publish(first.version(), cabinet).outcome());
        assertEquals(first, publish(5, cabinet));
        assertEquals(2, publishedCount());
        var different = JSON.convertValue(cabinet, Device.class);
        different.getParameters().get(0).setId("different-submission");
        assertError("VERSION_CONFLICT", () -> publish(5, different));
        assertError("VERSION_CONFLICT", () -> publish(4, cabinet));
        assertEquals(2, publishedCount());
    }

    @Test void unregisteredDeviceBindingsPreventPublication() {
        stop("STOPPED", 2);
        sql.update("DELETE FROM power_device");
        assertThrows(IllegalArgumentException.class, () -> publish(5, cabinet));
        assertEquals(1, publishedCount());
        verifyNoInteractions(alarms);
    }

    @Test void alarmFailureRollsBackTheInsertedPublication() {
        stop("STOPPED", 2);
        doThrow(new IllegalStateException("alarm init failed")).when(alarms).initializeSource(eq(1L), eq(2L), eq(9L), any());
        assertThrows(IllegalStateException.class, () -> publish(5, cabinet));
        assertEquals(1, publishedCount());
        assertEquals(5, store.current(store.source(1, 2)).version());
    }

    @Test void missingPublishedMappingCannotUsePersonalDraftAsBaseline() {
        sql.update("UPDATE system_config_version SET config_json='{}' WHERE version_no=5");
        assertError("PLC_MAPPING_NOT_PUBLISHED", () -> publish(5, cabinet));
        assertEquals(1, publishedCount());
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "disabled", "wrong-address"})
    void invalidLoadedTemplateReturnsTheDocumentedConflictCode(String invalid) {
        var template = JSON.convertValue(cabinet, Device.class);
        if ("missing".equals(invalid)) template = null;
        else if ("disabled".equals(invalid)) template.getParameters().get(0).setEnabled(false);
        else template.getParameters().get(0).setAddress(999);
        var candidate = template;
        assertError("PARAMETER_TEMPLATE_UNAVAILABLE", () -> publish(5, candidate));
        assertEquals(1, publishedCount());
        verifyNoInteractions(alarms);
    }

    private void seed(long version, Device device) throws Exception {
        var policy = device.collectionPolicy().bind(device);
        var root = Map.of("runtime", Map.of("marker", "retained"),
                "plcSources", Map.of("2", device, "99", Map.of("marker", "other-source")),
                "collectionPolicies", Map.of("2", new PlcCollectionPolicyStore.PublishedPolicy(version, policy)));
        sql.update("DELETE FROM system_config_version WHERE version_no=?", version);
        sql.update("INSERT INTO system_config_version(system_id,version_no,status,config_json) VALUES(1,?,'PUBLISHED',?)",
                version, JSON.writeValueAsString(root));
    }

    private void stop(String state, long source) {
        sql.update("""
                INSERT INTO operation_record(target_type,target_id,operation_type,request_id,after_value,updated_at)
                VALUES('SOURCE',?,'PLC_COMMUNICATION_MAINTENANCE',? ,?,CURRENT_TIMESTAMP)
                """, source, UUID.randomUUID().toString(), "{\"state\":\"" + state + "\"}");
    }

    private PlcPublishedConfigurationStore.PublicationView publish(long expected, Device template) {
        return transaction.execute(status -> store.publishRunParameterMapping(1, 2, expected, "operator", template));
    }

    private int publishedCount() {
        return sql.queryForObject("SELECT COUNT(*) FROM system_config_version WHERE status='PUBLISHED'", Integer.class);
    }

    private static void assertError(String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(PageApiException.class, action);
        assertEquals(409, error.status());
        assertEquals(code, error.errorCode());
    }
}
