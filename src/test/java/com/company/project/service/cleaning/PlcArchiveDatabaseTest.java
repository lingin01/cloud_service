package com.company.project.service.cleaning;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
class PlcArchiveDatabaseTest {
    @Test void receiptRequiresACommittedSourceAndStopsOnRollbackOrImport(@TempDir Path root)throws Exception{
        try(var mysql=new MeterTestDatabase(root)){
            mysql.publish(12345);
            var dao=new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(mysql.dataSource()),
                    new ObjectMapper().findAndRegisterModules(),null,"UTC",root.resolve("identity").toString());
            var tx=new TransactionTemplate(new DataSourceTransactionManager(mysql.dataSource()));
            assertFalse(dao.settledForArchive());
            var write=new Write("archive-check",MeterTestDatabase.SOURCE,123,Instant.now(),null,null,null,List.of());
            tx.executeWithoutResult(status->{dao.save(write);status.setRollbackOnly();});
            var check=dao.checkpoints().get(0);
            assertFalse(dao.stillCommitted(check));
            tx.executeWithoutResult(status->dao.save(write));
            assertTrue(dao.stillCommitted(check));
            assertTrue(dao.settledForArchive());
            mysql.db.update("UPDATE site_system SET trend_history_importing=1");
            assertFalse(dao.settledForArchive());
            mysql.db.update("UPDATE ingestion_checkpoint SET last_committed_sequence=122");
            assertFalse(dao.stillCommitted(check));
        }
    }
}
