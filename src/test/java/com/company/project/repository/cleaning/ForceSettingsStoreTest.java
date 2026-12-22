package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class ForceSettingsStoreTest {
    private final ObjectMapper json = new ObjectMapper();
    private SingleConnectionDataSource database;
    private JdbcTemplate sql;
    private ForceSettingsStore store;
    private TransactionTemplate transaction;

    @BeforeEach void setup() {
        database = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true);
        sql = new JdbcTemplate(database);
        store = new ForceSettingsStore(new NamedParameterJdbcTemplate(database),json);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        sql.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.company.project.repository.cleaning.RunParameterPublicationTest.jsonExtract'");
        sql.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.company.project.repository.cleaning.RunParameterPublicationTest.jsonUnquote'");
        sql.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY)");
        sql.execute("CREATE TABLE data_source(system_id BIGINT,source_code VARCHAR,enabled INT,deleted INT)");
        sql.execute("CREATE TABLE user_account(id BIGINT,username VARCHAR,deleted INT,enabled INT)");
        sql.execute("CREATE TABLE run_record(system_id BIGINT, state VARCHAR,voided_at TIMESTAMP)");
        sql.execute("""
                CREATE TABLE system_config_version(id BIGINT AUTO_INCREMENT PRIMARY KEY, system_id BIGINT, version_no BIGINT,
                    status VARCHAR, config_json VARCHAR, created_by BIGINT, created_at TIMESTAMP,
                    published_by BIGINT, published_at TIMESTAMP, change_note VARCHAR, UNIQUE(system_id,version_no))
                """);
        sql.execute("""
                CREATE TABLE operation_record(operation_code VARCHAR,system_id BIGINT,origin VARCHAR,operation_type VARCHAR,
                    operator_user_id BIGINT,operator_name_snapshot VARCHAR,target_type VARCHAR,target_id BIGINT,request_id VARCHAR UNIQUE,
                    request_hash VARCHAR,requested_value VARCHAR,before_value VARCHAR,after_value VARCHAR,requested_at TIMESTAMP,
                    confirmed_at TIMESTAMP,status VARCHAR,execution_state VARCHAR,result_code VARCHAR,config_version_id BIGINT,updated_at TIMESTAMP)
                """);
        sql.update("INSERT INTO site_system VALUES(1)");
        sql.update("INSERT INTO data_source VALUES(1,'plc-test',1,0),(1,'other-source',1,0)");
        sql.update("INSERT INTO user_account VALUES(3,'operator',0,1)");
    }

    @AfterEach void close() { database.destroy(); }

    @Test void checksRuleAndOccupancyWithoutChangingThePublishedSnapshot() throws Exception {
        seed(Map.of("alarmRules",Map.of("key","retained")));
        assertEquals("FORCE_RULE_INCOMPLETE", assertThrows(PageApiException.class,
                () -> save("missing",0,40,1400,source -> false)).errorCode());
        assertEquals("INVALID_FORCE_LIMITS", assertThrows(PageApiException.class,
                () -> save("step",0,45,1400,source -> false)).errorCode());
        assertEquals("RUN_IN_PROGRESS", assertThrows(PageApiException.class,
                () -> save("active",0,40,1400,"other-source"::equals)).errorCode());
        assertEquals(1, count("system_config_version"));
        assertEquals(0, count("operation_record"));
    }

    @Test void repairsSameLimitsThenReplaysAndRecordsAnUnchangedSubmission() throws Exception {
        var old = Map.of("version",4,"sensorLowerKg",40,"sensorUpperKg",1400);
        seed(Map.of("forceDisplaySettings",old,"alarmRules",Map.of("key","retained"),"forceDisplayProfiles", profiles()));
        var saved = save("repair",4,40,1400,source -> false);
        assertEquals(5,saved.version());
        assertEquals(0,BigDecimal.valueOf(1500).compareTo(saved.sensorMarkerRange().triggerKg()));
        assertEquals(0,BigDecimal.valueOf(3100).compareTo(saved.motorMarkerRange().triggerKg()));
        assertEquals(com.company.project.domain.bo.ForceDisplaySettings.UpperTrigger.AT_OR_ABOVE,saved.upperTrigger());
        assertEquals(com.company.project.domain.bo.ForceDisplaySettings.UpperTrigger.ABOVE,saved.motorMarkerRange().upperTrigger());
        assertEquals(saved,save("repair",4,40,1400,source -> true));
        assertEquals(saved,save("same",5,40,1400,source -> false));
        assertEquals("REQUEST_ID_REUSED", assertThrows(PageApiException.class,
                () -> save("same",5,50,1400,source -> false)).errorCode());
        assertEquals(2,count("system_config_version"));
        assertEquals(2,count("operation_record"));
        String latest = sql.queryForObject("SELECT config_json FROM system_config_version ORDER BY version_no DESC LIMIT 1",String.class);
        assertEquals("retained",json.readTree(latest).path("alarmRules").path("key").asText());
    }

    @Test void initialSaveWithBothRulesRollsBackWhenTheReceiptCannotCommit() throws Exception {
        seed(Map.of("forceDisplayProfiles",profiles()));
        sql.execute("ALTER TABLE operation_record ADD CHECK (result_code <> 'FORCE_RULE_SAVED')");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> save("first",0,40,1400,source -> false));
        assertNull(store.current("plc-test"));
        assertEquals(1,count("system_config_version"));
        assertEquals(0,count("operation_record"));
    }

    private static Map<String,Object> profiles() {
        // Test-only motor values. The fixture is never used by the application.
        return Map.of("1400",Map.of("upperTrigger","ABOVE","motorMarkerRange",
                Map.of("minimumKg",3000,"maximumKg",3090,"stepKg",10,"triggerKg",3100,"distribution","UNIFORM_DISCRETE")));
    }

    private void seed(Map<String,Object> configuration) throws Exception {
        sql.update("INSERT INTO system_config_version(system_id,version_no,status,config_json) VALUES(1,9,'PUBLISHED',?)",
                json.writeValueAsString(configuration));
    }

    private com.company.project.domain.bo.ForceDisplaySettings save(String request,long version,int lower,int upper,Predicate<String> active) {
        return transaction.execute(status -> store.save("plc-test","operator",request,version,
                BigDecimal.valueOf(lower),BigDecimal.valueOf(upper),active));
    }

    private int count(String table) { return sql.queryForObject("SELECT COUNT(*) FROM " + table,Integer.class); }

}
