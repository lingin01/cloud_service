package com.company.project.repository.cleaning;

import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.CleaningCommand;
import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ParameterObservationsTest {
    private static final String DEVICE = "plc-001";

    @Test void partialBatchesKeepPriorCompleteValuesAndTimesWhileOtherFieldsAdvance() throws Exception {
        var database = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true);
        try {
            var sql = new JdbcTemplate(database);
            var json = new ObjectMapper().findAndRegisterModules();
            var store = new CommandDataStore(new SchemaJdbc(new NamedParameterJdbcTemplate(database),json));
            var txn = new TransactionTemplate(new DataSourceTransactionManager(database));
            sql.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY)");
            sql.execute("CREATE TABLE data_source(id BIGINT,system_id BIGINT,source_code VARCHAR)");
            sql.execute("CREATE TABLE system_config_version(system_id BIGINT, status VARCHAR,version_no BIGINT,config_json VARCHAR)");
            sql.execute("""
                    CREATE TABLE operation_record(id BIGINT,source_id BIGINT,system_id BIGINT,operation_type VARCHAR,
                        status VARCHAR,result_code VARCHAR,confirmed_at TIMESTAMP,requested_value VARCHAR,feedback_snapshot VARCHAR,
                        request_id VARCHAR,operation_code VARCHAR,request_hash VARCHAR,updated_at TIMESTAMP,
                        ack_at TIMESTAMP,confirmed_write_count INTEGER)
                    """);
            sql.execute("""
                    CREATE TABLE system_parameter(system_id BIGINT,parameter_key VARCHAR,parameter_name VARCHAR,unit VARCHAR,
                        value_type VARCHAR, desired_value VARCHAR,desired_version BIGINT DEFAULT 0,observed_value VARCHAR,
                        observed_at TIMESTAMP(3),observed_quality VARCHAR,applied_version BIGINT,apply_state VARCHAR DEFAULT 'UNSUPPORTED',
                        modified_by BIGINT,modified_at TIMESTAMP,last_operation_id BIGINT,PRIMARY KEY(system_id,parameter_key))
                    """);
            sql.update("INSERT INTO site_system VALUES (1)");
            sql.update("INSERT INTO data_source VALUES (2,1,?)", DEVICE);
            sql.update("INSERT INTO system_config_version VALUES (1,'PUBLISHED',12,?)",json.writeValueAsString(Map.of(
                    "plcSources",Map.of("2",Map.of("configurationVersion",9)),"collectionPolicies",Map.of("2",Map.of("version",10)))));
            var first = Instant.parse("2026-11-27T00:00:00Z");
            var partial = feedback(first,0,5,2,null,0,0,9,0);
            observe(store,txn,partial);
            var initial = store.settings(DEVICE);
            assertNull(initial.saved());
            assertEquals(300L,initial.applied().intervalSeconds());
            assertEquals(0,initial.applied().topDwellSeconds());

            var complete = feedback(first.plusSeconds(1),1,5,2,4,0,1,9,0);
            observe(store,txn,complete);
            var editing = store.settings(DEVICE);
            var changed = feedback(first.plusSeconds(2),2,null,3,6,0,null);
            observe(store,txn,changed);
            observe(store,txn,feedback(first.plusSeconds(3),2,null,3,6,0,null));
            var result = store.settings(DEVICE);
            assertEquals(LocalTime.of(9,0),result.applied().startTime());
            assertEquals(3900L,result.applied().intervalSeconds());
            assertEquals(60,result.applied().topDwellSeconds());
            assertEquals(2,result.saved().groupSpeedMetersPerMinute().intValueExact());
            assertEquals(3,result.applied().groupSpeedMetersPerMinute().intValueExact());
            assertEquals(4,result.saved().downSpeedMetersPerMinute().intValueExact());
            assertEquals(6,result.applied().downSpeedMetersPerMinute().intValueExact());
            assertEquals(first.plusSeconds(2),result.observations().get("downSpeedMetersPerMinute").observedAt());
            assertEquals(first.plusSeconds(1),result.observations().get("topDwellSeconds").observedAt());
            assertEquals(first.plusSeconds(2),result.observations().get("groupSpeedMetersPerMinute").observedAt());
            assertNull(result.appliedVersion());
            var stale = new CleaningCommand("cmd",DEVICE,"update_cleaning_parameters",
                    Map.of("settings",editing.saved(),"expectedVersion",editing.savedVersion(),
                            "expectedObservedVersion",CleaningSettingsBo.observedVersion(editing.applied())),
                    first,"edit-1","operator",first.plusSeconds(30));
            assertThrows(org.springframework.dao.OptimisticLockingFailureException.class,() ->
                    txn.executeWithoutResult(status -> store.saveSettings(stale,editing.savedVersion(),editing.saved())));
            assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM operation_record",Integer.class));
        } finally {
            database.destroy();
        }
    }

    private static void observe(CommandDataStore store, TransactionTemplate txn, PlcParameterMapping.Feedback feedback) {
        var value = PlcParameterMapping.observation(feedback).orElseThrow();
        txn.executeWithoutResult(status -> store.observe(DEVICE,value,feedback.sampledAt(),feedback));
    }

    private static PlcParameterMapping.Feedback feedback(Instant at, Integer intervalHour, Integer intervalMinute,
                                                          Integer speed, Integer downSpeed, Integer dwellHour, Integer dwellMinute, Integer... start) {
        var startReadings = start.length == 0 ? new Integer[2] : start;
        var readings = List.of(reading(105,startReadings[0],at),reading(106,startReadings[1],at),reading(91,downSpeed,at),
                reading(108,intervalHour,at),reading(109,intervalMinute,at),reading(110,speed,at),
                reading(111,dwellHour,at),reading(112,dwellMinute,at));
        return new PlcParameterMapping.Feedback(DEVICE,null,9L,10L,"session",at,readings,null);
    }

    private static PlcParameterMapping.Reading reading(int address, Integer value, Instant at) {
        return new PlcParameterMapping.Reading(address,"test-field",value==null?null:BigDecimal.valueOf(value),value,at,
                value==null?"MISSING":"GOOD");
    }
}
