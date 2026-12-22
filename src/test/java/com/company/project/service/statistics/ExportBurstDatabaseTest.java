package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.repository.cleaning.*;
import com.company.project.repository.device.PageSystemRegistry;
import com.company.project.service.cleaning.MeterTestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD", matches=".+")
class ExportBurstDatabaseTest {
    @Test void tenSameWindowsAndFiveDifferentWindows(@TempDir Path root) throws Exception {
        try (var mysql = new MeterTestDatabase(root)) {
            var named = new NamedParameterJdbcTemplate(mysql.dataSource());
            var jdbc = named.getJdbcTemplate();
            var mapper = new ObjectMapper().findAndRegisterModules();
            jdbc.update("INSERT INTO site_system(id,system_code,system_name,runtime_key,enabled,archive_snapshot) VALUES(81,'VIS','VIS','VIS',1,JSON_OBJECT())");
            jdbc.update("INSERT INTO data_source(id,system_id,source_code,source_name,source_kind,protocol,enabled) VALUES(81,81,'vis','vis','PLC','MODBUS_TCP',1)");
            for (int n=0;n<10;n++)
                jdbc.update("INSERT INTO user_account(id,username,display_name,role,password_hash,enabled) VALUES(?,?,'vis','NORMAL','fixture',1)",81+n,"operator"+n);
            jdbc.update("INSERT INTO system_config_version(id,system_id,version_no,status,config_json,created_by,published_by,published_at) VALUES(81,81,1,'PUBLISHED',JSON_OBJECT(),81,81,UTC_TIMESTAMP(3))");
            var zone=ZoneId.of("Asia/Shanghai");
            for (int i=0;i<360;i++) {
                var date=LocalDate.of(2026,10,1).plusDays(i/6);
                var start=date.atStartOfDay(zone).plusHours(4L*(i%6)).toInstant();
                var end=start.plusSeconds(800);
                var code=date.toString().replace("-","")+"00"+(i%6+1);
                var key="test-"+i;
                var run=new Run(key,"vis",start,end,end,"ENDED","NORMAL_COMPLETED","NORMAL",false,false,
                        1,Map.of(),Map.of(),Set.of(),Map.of(),Map.of(),List.of(),code,Map.of(),null,624000L,WorkTiming.BASIS,800000L);
                var utc=LocalDateTime.ofInstant(start,ZoneOffset.UTC);
                jdbc.update("""
                        INSERT INTO run_record(id,run_code,run_date,daily_run_seq,system_id,source_id,started_at,ended_at,
                        time_basis,observed_through,state,result,duration_ms,config_version_id,participant_snapshot,
                        runtime_snapshot,rule_version,updated_at,record_key)
                        VALUES(?,?,?,?,81,81,?,?,'ADAPTER_OBSERVED',?,'ENDED','NORMAL_COMPLETED',800000,81,
                        JSON_OBJECT(),?,'test',NOW(),?)
                        """,1000+i,code,date,1+i%6,utc,utc.plusSeconds(800),utc.plusSeconds(800),mapper.writeValueAsString(run),key);
            }
            var tx=new TransactionInterceptor();
            tx.setTransactionManager(new DataSourceTransactionManager(mysql.dataSource()));
            tx.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
            var factory=new ProxyFactory(new JdbcRuntimeHistoryDao(named,mapper,null,"UTC",root.resolve("identity").toString()));
            factory.addAdvice(tx);
            var dao=(RuntimeHistoryDao)factory.getProxy();
            var registry=mock(PageSystemRegistry.class);
            when(registry.all()).thenReturn(List.of(new PageSystemBo("VIS","VIS","vis",List.of(),Set.of())));
            var dir=root.resolve("files");
            try (var jobs=new ExportJobs(dao,registry,dir.toString(),new ForceDataQueries(named,mapper))) {
                for (int users : List.of(10,5)) {
                    var pool=Executors.newFixedThreadPool(users);
                    var latch=new CountDownLatch(1);
                    var all=new ArrayList<Future<ExportTaskBo>>();
                    try {
                        for(int i=0;i<users;i++) {
                            var who="operator"+i;
                            var start=LocalDate.of(2026,10,1).plusDays(users==10?0:i+1);
                            var f=new ExportTaskBo.Selection(start.atStartOfDay(zone).toInstant(),
                                    start.plusMonths(2).atStartOfDay(zone).toInstant(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
                            all.add(pool.submit(()->{
                                var access=jobs.access(new CleaningOperationContext("req","vis",who,Set.of("device:read")));
                                latch.await();
                                return access.create("batch-"+users,"RUN_MERGED","t",f);
                            }));
                        }
                        latch.countDown();
                        for(var submitted:all) assertEquals("QUEUED",submitted.get(30,TimeUnit.SECONDS).state());
                    } finally { pool.shutdownNow(); }
                    for(int i=0;i<users;i++) jobs.cycle();
                    var paths=new HashSet<Path>();
                    var fileCodes=new HashSet<String>();
                    for (var submitted:all) {
                        var t=submitted.get();
                        var access=jobs.access(new CleaningOperationContext("req","vis",t.operatorId(),Set.of("device:read")));
                        var result=access.task(t.taskCode());
                        assertEquals("SUCCESS",result.state(),result.errorMessage());
                        assertTrue(result.outputRows()>0);
                        var file=result.files().get(0);
                        fileCodes.add(file.fileCode());
                        var path=access.download(t.taskCode(),file.fileCode()).path();
                        assertTrue(Files.size(path)>0);
                        paths.add(path);
                    }
                    assertEquals(users,fileCodes.size());
                    assertEquals(users==10?1:5,paths.size());
                    System.out.println("EXPORT_BURST_OK users="+users+" workbooks="+paths.size()+" tokens="+fileCodes.size());
                }
            }
        }
    }
}
