package com.company.project.repository.cleaning;

import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Height;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Measure;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
class SummaryLockIsolationTest {
    @Test void monthlyDayMeansCommitAndReplaceTogetherWithoutAffectingLongerPeriods(@TempDir Path root) throws Exception {
        try (var mysql=new MeterTestDatabase(root)) {
            var source=mysql.dataSource();
            var named=new NamedParameterJdbcTemplate(source);
            var jdbc=named.getJdbcTemplate();
            var schema=new SchemaJdbc(named,new ObjectMapper().findAndRegisterModules());
            var store=new SummaryDataStore(schema,new RunDataStore(schema));
            var tx=new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
            jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES('S','fixture','S',1)");
            jdbc.update("INSERT INTO power_device(system_id,device_code,runtime_key,device_name,slot_no,enabled) VALUES(1,'W1','W1','W1',1,1)");
            jdbc.update("""
                    INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,
                        requested_version,computed_version)
                    VALUES(1,'MONTH','2026-11-01','2026-12-01',NOW(),'test',2,1)
                    """);
            var start=Instant.parse("2026-10-31T16:00:00Z");
            var end=Instant.parse("2026-11-30T16:00:00Z");
            var one=java.math.BigDecimal.ONE;
            var ten=java.math.BigDecimal.TEN;
            var weighted=new Height("S","W1","SERVO","MONTH",start,one,
                    new Measure(ten,4,one,ten,start,end,null,null),null,4);
            var daily=new Height("S","W1","SERVO","MONTH",start,one,
                    new Measure(ten,2,one,ten,start,end,null,null),null,4);
            var work=new RuntimeHistoryDao.PeriodWork("S","MONTH",start,end,2,end,false);
            Runnable write=()->store.save(work,java.util.List.of(),java.util.List.of(weighted),
                    java.util.List.of(),java.util.List.of(daily));
            tx.executeWithoutResult(status->{write.run();status.setRollbackOnly();});
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM period_height_summary",Integer.class));
            tx.executeWithoutResult(status->write.run());
            assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM period_height_summary",Integer.class));
            var dao=new JdbcRuntimeHistoryDao(named,schema.mapper,null);
            var carried=dao.monthlyHeights("S",start,end,false);
            assertEquals(1,carried.size());
            assertEquals(4,carried.get(0).value().count());
            jdbc.update("UPDATE period_run_summary SET requested_version=3 WHERE period_type='MONTH'");
            var updated=new RuntimeHistoryDao.PeriodWork("S","MONTH",start,end,3,end,false);
            tx.executeWithoutResult(status->store.save(updated,java.util.List.of(),java.util.List.of(weighted),
                    java.util.List.of(),java.util.List.of()));
            tx.executeWithoutResult(status->write.run());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM period_height_summary",Integer.class));
            assertEquals("RUN_PARTICIPANTS",jdbc.queryForObject("SELECT aggregation_key FROM period_height_summary",String.class));
        }
    }

    @Test void scanningHealthyPeriodsDoesNotWaitForAnUnrelatedSiteWriter(@TempDir Path root) throws Exception {
        try (var mysql=new MeterTestDatabase(root);
             var writer=mysql.dataSource().getConnection();
             var reader=mysql.dataSource().getConnection()) {
            var source=new SingleConnectionDataSource(reader,true);
            var named=new NamedParameterJdbcTemplate(source);
            var jdbc=named.getJdbcTemplate();
            var schema=new SchemaJdbc(named,new ObjectMapper().findAndRegisterModules());
            var store=new SummaryDataStore(schema,new RunDataStore(schema));
            jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES('LOCK_TEST','fixture','LOCK_TEST',1)");
            jdbc.update("""
                INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,
                    requested_version,computed_version)
                VALUES(1,'DAY','2026-12-01','2026-12-02',NOW(),'test',2,1)
                """);
            jdbc.execute("SET SESSION innodb_lock_wait_timeout=1");
            writer.setAutoCommit(false);
            try (var lock=writer.createStatement()) {
                lock.execute("SELECT id FROM site_system WHERE id=1 FOR UPDATE");
                lock.execute("SELECT id FROM period_run_summary WHERE system_id=1 FOR UPDATE");
                store.repairDisplayPeriods();
                store.reopenClosedDays(Instant.parse("2026-12-05T00:00:00Z"));
            } finally { writer.rollback(); }
            jdbc.update("UPDATE period_run_summary SET requested_version=0 WHERE period_type='DAY' AND system_id=1");
            store.repairDisplayPeriods();
            store.repairDisplayPeriods();
            assertEquals(2,jdbc.queryForObject("SELECT requested_version FROM period_run_summary WHERE system_id=1 AND period_type='DAY'",Integer.class));

            // 16 组各 51 档，覆盖完整批次及末尾不足 64 行的批次。两种口径分别核对。
            var start=Instant.parse("2026-11-30T16:00:00Z");
            var end=start.plusSeconds(86400);
            var one=java.math.BigDecimal.ONE;
            var value=new Measure(one,1,one,one,start,start,null,null);
            var heights=new java.util.ArrayList<Height>();
            for(int group=1;group<=16;group++) for(int half=3;half<=53;half++)
                heights.add(new Height("LOCK_TEST","SYSTEM","TEST_"+group,"DAY",start,
                        java.math.BigDecimal.valueOf(half*5L,1),value,null,1));
            jdbc.update("UPDATE period_run_summary SET actual_height_rebuild_pending=1 WHERE system_id=1 AND period_type='DAY'");
            var work=new RuntimeHistoryDao.PeriodWork("LOCK_TEST","DAY",start,end,2,end,true);
            store.save(work,java.util.List.of(),heights,heights);
            for(String basis:java.util.List.of("DISPLAY","ACTUAL")) {
                assertEquals(816,jdbc.queryForObject("SELECT COUNT(*) FROM period_height_summary WHERE value_basis=?",Integer.class,basis));
                assertEquals(816,jdbc.queryForObject("SELECT SUM(run_mean_sum) FROM period_height_summary WHERE value_basis=?",Integer.class,basis));
            }
            assertTrue(schema.changes.take(HistoryChanges.Task.PERIODS),"封账后需要继续处理长周期");
            var other=new SchemaJdbc(new NamedParameterJdbcTemplate(source),schema.mapper);
            var tx=new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
            var day=java.time.LocalDate.of(2026,12,2);
            tx.executeWithoutResult(status->{
                store.markDays(1,end,end);
                store.markWorkDays(1,java.util.Set.of(day));
                assertFalse(other.changes.take(HistoryChanges.Task.PERIODS));
                status.setRollbackOnly();
            });
            assertFalse(other.changes.take(HistoryChanges.Task.PERIODS),"回滚不唤醒统计");
            assertFalse(other.changes.take(HistoryChanges.Task.WORK));
            tx.executeWithoutResult(status->{
                store.markHistoricalHeightDays(1,java.util.Set.of(day));
                store.markWorkDays(1,java.util.Set.of(day));
                assertFalse(other.changes.take(HistoryChanges.Task.PERIODS),"补档提交前不可读取");
            });
            assertTrue(other.changes.take(HistoryChanges.Task.PERIODS));
            assertTrue(other.changes.take(HistoryChanges.Task.WORK));
            assertFalse(other.changes.take(HistoryChanges.Task.PERIODS));
            assertTrue(store.pending(200,end.plusSeconds(86400)).stream().anyMatch(w->
                    "DAY".equals(w.periodType()) && w.start().equals(end) && w.rebuildActualHeight()));
        }
    }
}
