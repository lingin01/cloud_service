package com.company.project.repository.cleaning;

import com.company.project.domain.bo.telemetry.RoundEvidence;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.junit.jupiter.api.Assertions.*;

class RoundEvidenceStoreTest {
    @ParameterizedTest @ValueSource(strings={"01.755","01.756"})
    void updatesOnlyTheOriginalRunAndRetainsTheLatestRevision(String storedSecond) throws Exception {
        try (var ds=new SingleConnectionDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL",true)) {
            var jdbc=new JdbcTemplate(ds);
            var mapper=new ObjectMapper().findAndRegisterModules();
            var store=new RunDataStore(new SchemaJdbc(new NamedParameterJdbcTemplate(ds),mapper));
            jdbc.execute("CREATE TABLE data_source(id BIGINT PRIMARY KEY,source_code VARCHAR)");
            jdbc.execute("INSERT INTO data_source VALUES(1,'plc-001')");
            jdbc.execute("""
                    CREATE TABLE run_record(deleted TINYINT NOT NULL DEFAULT 0,id BIGINT PRIMARY KEY, source_id BIGINT, record_key VARCHAR,
                     started_at TIMESTAMP(3), voided_at TIMESTAMP, runtime_snapshot VARCHAR, state VARCHAR, run_evidence VARCHAR)
                    """);
            jdbc.update("INSERT INTO run_record(id,source_id,record_key,started_at,voided_at,runtime_snapshot,state,run_evidence) VALUES(1,1,'run',?,NULL,'{}','ENDED','{}')",
                    "2026-11-28 23:23:"+storedSecond);
            var start=Instant.parse("2026-11-28T23:23:01.755954300Z");
            store.saveRoundEvidence("plc-001",evidence("run",start,2));
            store.saveRoundEvidence("plc-001",evidence("run",start,1));
            var saved=mapper.readTree(jdbc.queryForObject("SELECT run_evidence FROM run_record",String.class));
            assertEquals(2,saved.path(RunHistoryBo.ROUND_EVIDENCE_KEY).path("revision").asLong());
            assertThrows(IllegalStateException.class,()->store.saveRoundEvidence("plc-001",evidence("another",start,3)));
            assertThrows(IllegalStateException.class,()->store.saveRoundEvidence("plc-001",evidence("run",start.plusMillis(5),3)));
        }
    }
    private static RoundEvidence evidence(String key,Instant start,long revision) {
        return new RoundEvidence(key,start,revision,List.of(),null,null,false,null,null);
    }
}
