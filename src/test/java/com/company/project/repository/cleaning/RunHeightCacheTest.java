package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.junit.jupiter.api.Assertions.*;

class RunHeightCacheTest {
    @Test void readsTheSavedHeightForVisibleRunsByInternalPublicAndDisplayIdentifiers() {
        try (var ds = new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true)) {
            var jdbc = new JdbcTemplate(ds);
            var store = new RunDataStore(new SchemaJdbc(new NamedParameterJdbcTemplate(ds), new ObjectMapper()));
            jdbc.execute("CREATE TABLE data_source(id BIGINT PRIMARY KEY, source_code VARCHAR)");
            jdbc.execute("INSERT INTO data_source VALUES(1,'plc-001')");
            jdbc.execute("""
                    CREATE TABLE run_record(deleted TINYINT NOT NULL DEFAULT 0,source_id BIGINT, record_key VARCHAR, run_code VARCHAR, state VARCHAR,
                        voided_at TIMESTAMP, runtime_pending_owner VARCHAR, runtime_snapshot VARCHAR, height_snapshot VARCHAR)
                    """);
            jdbc.update("INSERT INTO run_record(source_id,record_key,run_code,state,voided_at,runtime_pending_owner,runtime_snapshot,height_snapshot) VALUES(1,'old-key','20261129001','ENDED',NULL,NULL,'{}',?)",
                    "[{\"source\":\"ROPE_TOTAL\",\"targetHeight\":1.5}]");
            for (String code : List.of("old-key", "RUN-ARCHIVE-old-key", "20261129001")) {
                var heights = store.heights("plc-001", code).orElseThrow();
                assertEquals(new BigDecimal("1.5"), heights.get(0).targetHeight());
            }
            assertTrue(store.heights("another-plc", "old-key").isEmpty());
            jdbc.update("UPDATE run_record SET height_snapshot='[]'");
            assertEquals(List.of(), store.heights("plc-001", "old-key").orElseThrow());
            for (String excluded : List.of("deleted=1", "height_snapshot=NULL", "runtime_snapshot=NULL", "voided_at=CURRENT_TIMESTAMP",
                    "runtime_pending_owner='pending'", "state='INTERRUPTED'")) {
                jdbc.update("UPDATE run_record SET deleted=0, height_snapshot='[]', runtime_snapshot='{}', voided_at=NULL, runtime_pending_owner=NULL, state='ENDED'");
                jdbc.update("UPDATE run_record SET " + excluded);
                assertTrue(store.heights("plc-001", "old-key").isEmpty(), excluded);
            }
        }
    }
}
