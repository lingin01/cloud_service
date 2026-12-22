package com.company.project.repository.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveIdleGuardTest {
    @Test void databaseBlocksActiveOrPendingRunsAndImportEvenBeforeMemoryRecovery(@TempDir Path temp) {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var named=new NamedParameterJdbcTemplate(source);
        var db=named.getJdbcTemplate();
        db.execute("CREATE TABLE ingestion_checkpoint(last_committed_sequence BIGINT)");
        db.execute("CREATE TABLE run_record(state VARCHAR,runtime_pending_owner VARCHAR)");
        db.execute("CREATE TABLE site_system(trend_history_importing INT)");
        var dao=new JdbcRuntimeHistoryDao(named,new ObjectMapper().findAndRegisterModules(),null,"UTC",temp.toString());
        var evidence=new EvidenceCommitCheck(db);
        assertTrue(evidence.idle());
        assertFalse(dao.settledForArchive());
        db.update("INSERT INTO ingestion_checkpoint VALUES(1)");
        db.update("INSERT INTO run_record VALUES('ENDED',NULL),('INTERRUPTED',NULL)");
        assertTrue(evidence.idle());
        assertTrue(dao.settledForArchive());
        for (String state:java.util.List.of("RUNNING","PAUSED")) {
            db.update("INSERT INTO run_record VALUES(?,NULL)",state);
            assertFalse(dao.settledForArchive());
            assertFalse(evidence.idle());
            db.update("DELETE FROM run_record WHERE state=?",state);
        }
        db.update("UPDATE run_record SET runtime_pending_owner='pending'");
        assertFalse(dao.settledForArchive());
        assertFalse(evidence.idle());
        db.update("UPDATE run_record SET runtime_pending_owner=NULL");
        db.update("INSERT INTO site_system VALUES(0),(1)");
        assertFalse(dao.settledForArchive());
        assertFalse(evidence.idle());
    }
}
