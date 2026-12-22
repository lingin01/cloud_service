package com.company.project.service.statistics;

import com.company.project.repository.cleaning.HistoryChanges;
import com.company.project.repository.cleaning.JdbcRuntimeHistoryDao;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 连同 Spring 事务代理一起验证，防止空闲检查虽然没有 SQL，却仍每秒借用连接。 */
@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
class HistoryIdleDatabaseTest {
    @Test void daytimeChangesDoNotOpenReportTransactionsAndEveningDrainsDependencies(@TempDir Path root) throws Exception {
        try(var mysql=new MeterTestDatabase(root)) {
            var connections=new AtomicInteger();
            var source=new DelegatingDataSource(mysql.dataSource()) {
                @Override public Connection getConnection() throws SQLException {
                    connections.incrementAndGet();
                    return super.getConnection();
                }
            };
            var target=new JdbcRuntimeHistoryDao(new NamedParameterJdbcTemplate(source),
                    new ObjectMapper().findAndRegisterModules(),null,"UTC",root.resolve("identity").toString());
            var proxy=new ProxyFactory();
            proxy.setTarget(target);
            proxy.setInterfaces(RuntimeHistoryDao.class);
            proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source),
                    new AnnotationTransactionAttributeSource()));
            var dao=(RuntimeHistoryDao)proxy.getProxy();
            var clock=mock(Clock.class);
            var time=new AtomicReference<>(Instant.parse("2026-12-06T02:00:00Z"));
            when(clock.instant()).thenAnswer(call->time.get());
            var jobs=new HistoryMaintenance(dao,new PeriodStatistics(dao),clock);
            Runnable tick=()->{
                jobs.statistics((instant,daily)->true);
                jobs.cleanup();
                jobs.exports(()->dao.claimExport("test"));
            };
            tick.run();
            int startup=connections.getAndSet(0);
            assertEquals(3,startup,"白天启动只检查整机工时、清理和导出");
            for (int i=1;i<=59;i++) {
                time.set(time.get().plusSeconds(1));
                tick.run();
            }
            assertEquals(0,connections.get(),"空闲时无需数据库连接");
            for(int i=0;i<100;i++) dao.historyChanges().request(HistoryChanges.Task.PERIODS);
            tick.run();
            tick.run();
            assertEquals(0,connections.get(),"白天结轮不触发统计查询");
            time.set(time.get().plusSeconds(1));
            tick.run();
            assertEquals(1,connections.get(),"第 60 秒仅补查导出");

            var jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);
            jdbc.update("INSERT INTO site_system(system_code,system_name,runtime_key,enabled) VALUES('NIGHT','fixture','NIGHT',1)");
            jdbc.update("""
                    INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,
                        requested_version,computed_version)
                    VALUES(1,'DAY','2026-12-07','2026-12-08',NOW(),'test',1,0)
                    """);
            time.set(Instant.parse("2026-12-07T00:00:00Z"));
            jobs.statistics((instant,daily)->false);
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM period_run_summary WHERE computed_version>0",Integer.class));
            connections.set(0);
            for (int i=0;i<30;i++) jobs.statistics((instant,daily)->false);
            assertEquals(0,connections.get(),"等待停稳时不轮询统计表");
            tick.run();
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM period_run_summary WHERE computed_version>0",Integer.class));
            assertEquals(4,dao.pendingPeriods(20).size());
            assertEquals(java.util.List.of("MONTH"),dao.pendingPeriods(20,time.get()).stream().map(RuntimeHistoryDao.PeriodWork::periodType).toList());
            time.set(Instant.parse("2026-12-07T14:00:00Z"));
            jobs.statistics((instant,daily)->false);
            assertEquals(4,dao.pendingPeriods(20).size(),"设备仍在运行时保持月报及上级待办");
            time.set(Instant.parse("2026-12-07T16:10:00Z"));
            tick.run();
            assertEquals(3,dao.pendingPeriods(20).size(),"提交月报后才允许上级统计");
            tick.run();
            assertTrue(dao.pendingPeriods(20).isEmpty());
            assertEquals(5,jdbc.queryForObject("SELECT COUNT(*) FROM period_run_summary WHERE computed_version=requested_version AND computed_version>0",Integer.class));
            connections.set(0);
            tick.run();
            assertEquals(0,connections.get());
            time.set(Instant.parse("2026-12-08T00:00:00Z"));
            tick.run();
            assertTrue(dao.pendingPeriods(20).isEmpty(),"跨天但没有补录，不能再次重算昨天及其上级");
            jdbc.update("UPDATE period_run_summary SET requested_version=requested_version+1 WHERE period_type='DAY'");
            time.set(Instant.parse("2026-12-08T02:00:00Z"));
            tick.run();
            assertEquals(1,dao.pendingPeriods(20).size(),"白天补录保留到晚间");
            time.set(Instant.parse("2026-12-08T14:00:00Z"));
            tick.run();
            assertEquals(4,dao.pendingPeriods(20).size());
            tick.run();
            tick.run();
            assertTrue(dao.pendingPeriods(20).isEmpty(),"晚间合并只需日、月、上级三次取数");
        }
    }
}
