package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SchemaJdbcConfigurationTest {
    @Test void reportingStartDoesNotResetLifetimeHours() {
        var ds=new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL","sa","",true);
        try {
            var jdbc=new NamedParameterJdbcTemplate(ds);
            var sql=jdbc.getJdbcTemplate();
            sql.execute("CREATE TABLE data_source(source_code VARCHAR,system_id BIGINT,deleted INT)");
            sql.execute("CREATE TABLE system_work_total(system_id BIGINT,work_ms BIGINT,last_evidence_ms BIGINT)");
            sql.execute("CREATE TABLE run_record(deleted TINYINT NOT NULL DEFAULT 0,system_id BIGINT,started_at TIMESTAMP,end_reason VARCHAR,state VARCHAR,result VARCHAR,operation_mode INT,voided_at TIMESTAMP,runtime_pending_owner VARCHAR)");
            sql.update("INSERT INTO data_source VALUES ('test',1,0)");
            sql.update("INSERT INTO system_work_total VALUES (1,84921934,1)");
            sql.update("INSERT INTO run_record(system_id,started_at,end_reason,state,result,operation_mode,voided_at,runtime_pending_owner) VALUES (1,'2026-11-25',NULL,'ENDED','NORMAL_COMPLETED',1,NULL,NULL),(1,'2026-12-01',NULL,'ENDED','NORMAL_COMPLETED',1,NULL,NULL)");
            var db=new SchemaJdbc(jdbc,new ObjectMapper());
            db.statistics=new SchemaJdbc.StatisticsStart(1,java.time.Instant.parse("2026-11-28T11:27:04Z"));
            var v=new SystemWorkStore(db).summary("test",java.time.Instant.EPOCH,java.time.Instant.parse("2027-01-01T00:00:00Z"));
            assertEquals(84921934L,v.motionMillis());
            assertEquals(1L,v.todayCompletedCount());
            assertTrue(v.hasWorkEvidence());
        } finally {ds.destroy();}
    }
    @Test void readsNestedAndLegacySettingsWithoutChangingValueTypes() {
        var ds=new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL","sa","",true);
        try {
            var jdbc=new NamedParameterJdbcTemplate(ds);
            var sql=jdbc.getJdbcTemplate();
            sql.execute("CREATE TABLE data_source(source_code VARCHAR,system_id BIGINT)");
            sql.execute("CREATE TABLE site_system(id BIGINT,ordinary_log_enabled BOOLEAN)");
            sql.execute("CREATE TABLE system_config_version(id BIGINT AUTO_INCREMENT PRIMARY KEY,system_id BIGINT,version_no BIGINT,status VARCHAR,config_json VARCHAR)");
            sql.execute("CREATE TABLE operation_record(config_version_id BIGINT,system_id BIGINT,operation_type VARCHAR,status VARCHAR)");
            sql.update("INSERT INTO data_source VALUES ('test',1)");
            sql.update("INSERT INTO site_system VALUES (1,TRUE)");
            var db=new SchemaJdbc(jdbc,new ObjectMapper());
            String insert="INSERT INTO system_config_version(system_id,version_no,status,config_json) VALUES (1,?,'PUBLISHED',?)";
            sql.update(insert,1,"{\"speed\":1.25,\"plcSources\":[]}");
            var legacy=db.configuration("test");
            assertEquals(new BigDecimal("1.25"),legacy.get("speed"));
            assertFalse(legacy.containsKey("plcSources"));

            sql.update(insert,2,"""
                    {"speed":1,"runtime":{"speed":2.50,"axes":[1,2],"extra":{"enabled":true},"optional":null},
                     "fieldLog":{"enabled":false}}
                    """);
            sql.update("INSERT INTO operation_record VALUES (2,1,'PROCESSING_SETTINGS','CONFIRMED')");
            var nested=db.configuration("test");
            assertEquals(2L,nested.get(RuntimeProcessingSettingsStore.REVISION_KEY));
            assertEquals(new BigDecimal("2.50"),nested.get("speed"));
            assertEquals(List.of(1,2),nested.get("axes"));
            assertEquals(Map.of("enabled",true),nested.get("extra"));
            assertTrue(nested.containsKey("optional"));
            assertNull(nested.get("optional"));
            assertEquals(Map.of("enabled",false),nested.get("fieldLog"));
            assertEquals(true,nested.get("ordinaryLogEnabled"));
        } finally {
            ds.destroy();
        }
    }
}
