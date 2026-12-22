package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class ExportAdmissionTest {
    @Test void concurrentSubmissionsFromTwoSourcesRespectTheCapWhileTheIngestionRowIsLocked() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()
                +";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000","sa","");
        var db = new SchemaJdbc(new NamedParameterJdbcTemplate(source),new ObjectMapper().findAndRegisterModules());
        var jdbc = db.jdbc.getJdbcTemplate();
        jdbc.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY,runtime_key VARCHAR)");
        jdbc.execute("INSERT INTO site_system VALUES(1,'site')");
        jdbc.execute("CREATE TABLE data_source(id BIGINT PRIMARY KEY,system_id BIGINT,source_code VARCHAR, UNIQUE(system_id,source_code))");
        jdbc.execute("INSERT INTO data_source VALUES(1,1,'A'),(2,1,'B')");
        jdbc.execute("CREATE TABLE user_account(id BIGINT PRIMARY KEY,username VARCHAR,deleted INT DEFAULT 0,enabled INT DEFAULT 1)");
        jdbc.execute("""
                CREATE TABLE export_task(task_code VARCHAR PRIMARY KEY,request_id VARCHAR,request_hash VARCHAR,
                  creator_user_id BIGINT,system_id BIGINT,export_type VARCHAR,status VARCHAR,phase VARCHAR,
                  runtime_snapshot VARCHAR,created_at TIMESTAMP,updated_at TIMESTAMP,deleted INT DEFAULT 0,
                  UNIQUE(system_id,creator_user_id,request_id))
                """);
        for (int n=0;n<40;n++) jdbc.update("INSERT INTO user_account(id,username) VALUES(?,?)",n,"user"+n);
        var store = new ExportDataStore(db,new CommandDataStore(db));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        var from = Instant.parse("2026-09-30T16:00:00Z");
        var filters = new ExportTaskBo.Selection(from,Instant.parse("2026-11-30T16:00:00Z"),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var base = ExportTaskBo.builder().exportType("RUN_MERGED").filters(filters).unit("t").requestId("request")
                .systemCode("system").createdAt(Instant.now()).state("QUEUED").build();
        var pool=Executors.newFixedThreadPool(20);
        try (var writer=source.getConnection(); var lock=writer.createStatement()) {
            writer.setAutoCommit(false);
            lock.executeQuery("SELECT id FROM site_system WHERE id=1 FOR UPDATE").close();
            var start=new CountDownLatch(1);
            var requests=new java.util.ArrayList<Future<String>>();
            for(int i=0;i<40;i++) {
                int n=i;
                requests.add(pool.submit(() -> {
                    start.await();
                    var task=base.toBuilder().taskCode("t"+n).deviceId(n%2==0?"A":"B").operatorId("user"+n).build();
                    try {
                        return tx.execute(status -> store.create(task)).state();
                    } catch (PageApiException ex) { return ex.errorCode(); }
                }));
            }
            start.countDown();
            int accepted=0;
            for (var future:requests) {
                String result=future.get(20,TimeUnit.SECONDS);
                if ("QUEUED".equals(result)) accepted++;
                else assertEquals("EXPORT_QUEUE_FULL",result);
            }
            assertEquals(32,accepted);
            assertEquals(32,jdbc.queryForObject("SELECT COUNT(*) FROM export_task",Integer.class));
            long winner=jdbc.queryForObject("SELECT MIN(creator_user_id) FROM export_task",Long.class);
            var replay=base.toBuilder().deviceId(winner%2==0?"A":"B").operatorId("user"+winner).taskCode("replay").build();
            assertEquals("t"+winner,tx.execute(status -> store.create(replay)).taskCode());
            var err=assertThrows(PageApiException.class,()->tx.execute(status ->
                    store.create(replay.toBuilder().requestId("another").build())));
            assertEquals("EXPORT_USER_BUSY",err.errorCode());
            writer.rollback();
        } finally {
            pool.shutdownNow();
        }
    }
}
