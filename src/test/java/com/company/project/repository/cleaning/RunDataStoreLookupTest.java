package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RunDataStoreLookupTest {
    @Test
    void stableKeyUsesOneQueryAndLegacyNumberKeepsTheSameVisibility() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var statements = new ArrayList<String>();
        var named = new NamedParameterJdbcTemplate(ds) {
            @Override public <T> List<T> query(String sql, SqlParameterSource params, RowMapper<T> mapper) {
                statements.add(sql);
                return super.query(sql,params,mapper);
            }
        };
        var runs = new RunDataStore(new SchemaJdbc(named,new ObjectMapper()));
        var db = named.getJdbcTemplate();
        db.execute("CREATE TABLE data_source(id INT,source_code VARCHAR,system_id INT)");
        db.execute("INSERT INTO data_source VALUES(1,'plc',11),(2,'other',22)");
        db.execute("""
                CREATE TABLE run_record(record_key VARCHAR UNIQUE,run_code VARCHAR,source_id INT,system_id INT DEFAULT 11,
                    runtime_snapshot VARCHAR,force_display_policy VARCHAR DEFAULT 'STANDARD',run_evidence VARCHAR,
                    started_at TIMESTAMP,ended_at TIMESTAMP,motion_ms BIGINT,motion_timing_basis VARCHAR,
                    duration_ms BIGINT,summary_version BIGINT,deleted INT DEFAULT 0,voided_at TIMESTAMP,runtime_pending_owner VARCHAR)
                """);
        db.update("""
                INSERT INTO run_record(record_key,run_code,source_id,runtime_snapshot)
                VALUES('old-id','20261204006',1,?)
                ""","""
                {"recordCode":"old-id","measures":{},"motionMillis":{},"eventCodes":[],"configuration":{}}
                """);
        var direct = runs.run("plc","RUN-ARCHIVE-old-id").orElseThrow();
        assertEquals("old-id",direct.recordCode());
        assertEquals(1,statements.size());
        assertTrue(statements.get(0).contains("r.record_key=:code"));
        assertFalse(statements.get(0).contains("r.run_code=:code"));
        statements.clear();
        assertEquals(direct,runs.run("plc","RUN-ARCHIVE-20261204006").orElseThrow());
        assertEquals(2,statements.size());
        assertTrue(statements.get(1).contains("r.run_code=:code"));
        for (String code : List.of("old-id","20261204006")) assertTrue(runs.run("other",code).isEmpty());
        // 业务轮号兼容查询也必须遵守运行记录和采集来源的系统归属。
        db.update("UPDATE run_record SET system_id=22");
        assertTrue(runs.run("plc","RUN-ARCHIVE-20261204006").isEmpty());
        db.update("UPDATE run_record SET system_id=11");
        for (String condition : List.of("deleted=1","voided_at=CURRENT_TIMESTAMP","runtime_pending_owner='pending'","runtime_snapshot=NULL")) {
            db.update("UPDATE run_record SET "+condition);
            assertTrue(runs.run("plc","old-id").isEmpty(),condition);
            assertTrue(runs.run("plc","20261204006").isEmpty(),condition);
            db.update("UPDATE run_record SET deleted=0,voided_at=NULL,runtime_pending_owner=NULL");
        }
    }
}
