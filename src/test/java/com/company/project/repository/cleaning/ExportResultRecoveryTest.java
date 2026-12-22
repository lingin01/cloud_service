package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ExportTaskBo;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class ExportResultRecoveryTest {
    @Test void retriesOnlyTheSameActiveAttemptAndNeverReversesACommit() {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var db=new SchemaJdbc(new NamedParameterJdbcTemplate(source),new ObjectMapper().findAndRegisterModules());
        var jdbc=db.jdbc.getJdbcTemplate();
        jdbc.execute("""
                CREATE TABLE export_task(task_code VARCHAR PRIMARY KEY,store_id VARCHAR,deleted TINYINT,
                    status VARCHAR,phase VARCHAR,runtime_snapshot VARCHAR,updated_at TIMESTAMP)
                """);
        var store=new ExportDataStore(db,null);
        var start=Instant.parse("2026-12-14T18:00:00.123456700Z");
        var active=ExportTaskBo.builder().taskCode("T1").storeId("local").startedAt(start)
                .exportType("RUN_MERGED").state("RUNNING").phase("GENERATING").build();
        jdbc.update("INSERT INTO export_task VALUES('T1','local',0,'RUNNING','GENERATING',?,NULL)",db.json(active));
        var ready=active.toBuilder().phase("PUBLISHED").state("SUCCESS").build();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.executeWithoutResult(status->{
            store.retryResult(ready.toBuilder().storeId("other").build());
            store.retryResult(ready.toBuilder().startedAt(start.minusSeconds(5)).build());
            assertEquals("RUNNING",jdbc.queryForObject("SELECT status FROM export_task",String.class));
            store.retryResult(ready);
        });
        tx.executeWithoutResult(status->store.retryResult(ready.toBuilder().state("FAILED").build()));
        assertEquals("SUCCESS",jdbc.queryForObject("SELECT status FROM export_task",String.class));
        assertEquals("PUBLISHED",jdbc.queryForObject("SELECT phase FROM export_task",String.class));
    }
}
