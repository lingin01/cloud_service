package com.company.project.repository.cleaning;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Set;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PeriodSummaryIsolationTest {
    private static final Instant AT=Instant.parse("2026-11-10T16:00:00Z");
    private static final Instant END=AT.plusSeconds(86400);

    @Test void averageReadsOnlySelectedDeviceSourcesAndPublishedDates() {
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var named=new NamedParameterJdbcTemplate(ds);
        var schema=new SchemaJdbc(named,new ObjectMapper().findAndRegisterModules());
        var store=new SummaryDataStore(schema,new RunDataStore(schema));
        var db=named.getJdbcTemplate();
        db.execute("CREATE TABLE data_source(system_id INT,source_code VARCHAR,deleted INT)");
        db.execute("INSERT INTO data_source VALUES(1,'PLC',0)");
        db.execute("CREATE TABLE site_system(id INT,deleted INT,trend_backfill_verified_at TIMESTAMP,trend_history_importing INT)");
        db.execute("INSERT INTO site_system VALUES(1,0,CURRENT_TIMESTAMP,0)");
        db.execute("CREATE TABLE power_device(id INT,system_id INT,runtime_key VARCHAR,deleted INT)");
        db.execute("INSERT INTO power_device VALUES(1,1,'W1',0),(2,1,'W2',0),(3,1,'W1',1)");
        db.execute("CREATE TABLE device_component(id INT,device_id INT,slot_no INT,component_type VARCHAR)");
        db.execute("INSERT INTO device_component VALUES(1,1,1,'TENSION_SENSOR'),(2,1,2,'TENSION_SENSOR'),(3,2,1,'TENSION_SENSOR')");
        db.execute("""
                CREATE TABLE period_run_summary(system_id INT,period_type VARCHAR,period_start DATE,
                computed_version INT,requested_version INT,data_through TIMESTAMP,scope_snapshots VARCHAR,rule_version VARCHAR)
                """);
        db.execute("""
                CREATE TABLE period_height_summary(system_id INT,period_type VARCHAR,period_start DATE,
                scope VARCHAR,scope_id INT,metric_code VARCHAR,height_m DECIMAL,rule_version VARCHAR,data_through TIMESTAMP,
                height_snapshot VARCHAR,value_basis VARCHAR,aggregation_key VARCHAR,participating_run_count INT)
                """);
        var day=new AverageWindow("DAY",LocalDate.of(2026,11,11));
        var empty=new AverageWindow("DAY",day.startDate().plusDays(1));
        db.update("INSERT INTO period_run_summary VALUES(1,'DAY',?,1,1,?,'[]',?)",
                day.startDate(),SchemaJdbc.time(END),SummaryDataStore.DISPLAY_RULE);
        var force=new Measure(BigDecimal.TEN,1,BigDecimal.TEN,BigDecimal.TEN,null,null,null,null);
        for (String source:List.of("ROPE1","ROPE2","SERVO","ROPE_TOTAL","OTHER_DEVICE","DELETED_DEVICE")) {
            boolean component=source.startsWith("ROPE")&&!source.equals("ROPE_TOTAL")||source.equals("OTHER_DEVICE");
            int id=switch(source){case "ROPE2"->2;case "OTHER_DEVICE","DELETED_DEVICE"->3;default->1;};
            var point=new Height("S","W1",source,"DAY",AT,BigDecimal.ONE,force,null,1);
            db.update("INSERT INTO period_height_summary VALUES(1,'DAY',?,?,?,?,1,?,?,?,'DISPLAY','RUN_PARTICIPANTS',1)",
                    day.startDate(),component?"COMPONENT":"DEVICE",id,
                    component?"ROPE_FORCE":source.equals("ROPE_TOTAL")?"ROPE_TOTAL":"MOTOR_FORCE",
                    SummaryDataStore.DISPLAY_RULE,SchemaJdbc.time(END),schema.json(point));
        }
        for (var sources:List.of(Set.of("ROPE1"),Set.of("SERVO","ROPE_TOTAL","ROPE1","ROPE2"))) {
            var saved=store.displayAverages("PLC","W1",List.of(day,empty),sources);
            assertNull(saved.get(day).unresolvedReason());
            assertEquals(sources.stream().sorted().toList(),saved.get(day).heights().stream().map(Height::source).toList());
            assertTrue(saved.get(empty).heights().isEmpty());
        }
        var month=new AverageWindow("MONTH",day.startDate().withDayOfMonth(1));
        var mean=new AverageWindow("MONTH",month.startDate(),true);
        db.update("INSERT INTO period_run_summary VALUES(1,'MONTH',?,1,1,?,'[]',?)",
                month.startDate(),SchemaJdbc.time(END),SummaryDataStore.DISPLAY_RULE);
        for (String key:List.of("RUN_PARTICIPANTS","VALID_DAYS")) {
            var n=key.equals("VALID_DAYS")?2:4;
            var point=new Height("S","W1","ROPE1","MONTH",month.startDate().atStartOfDay(SchemaJdbc.BUSINESS_ZONE).toInstant(),
                    BigDecimal.ONE,new Measure(BigDecimal.TEN,n,null,null,null,null,null,null),null,4);
            db.update("INSERT INTO period_height_summary VALUES(1,'MONTH',?,'COMPONENT',1,'ROPE_FORCE',1,?,?,?,'DISPLAY',?,4)",
                    month.startDate(),SummaryDataStore.DISPLAY_RULE,SchemaJdbc.time(END),schema.json(point),key);
        }
        var results=store.displayAverages("PLC","W1",List.of(day,empty,mean),Set.of("ROPE1"));
        assertEquals(1,results.get(day).heights().get(0).value().count());
        assertEquals(2,results.get(mean).heights().get(0).value().count());
        assertEquals(4,store.displayAverages("PLC","W1",List.of(month),Set.of("ROPE1"))
                .get(month).heights().get(0).value().count());
        db.update("DELETE FROM period_height_summary WHERE aggregation_key='VALID_DAYS'");
        assertTrue(store.displayAverages("PLC","W1",List.of(mean),Set.of("ROPE1")).get(mean).heights().isEmpty());
    }

    @Test void requiresReconciliationOrAnExplicitCommittedVersion() {
        assertTrue(new SummaryDataStore.TrendStatus(false,false,0,0,null,false).pending());
        assertFalse(new SummaryDataStore.TrendStatus(true,false,0,0,null,false).pending());
        assertTrue(new SummaryDataStore.TrendStatus(true,true,0,0,null,false).pending());
        var reversed=new SummaryDataStore.TrendStatus(true,true,3,2,END,true);
        assertTrue(reversed.pending());
        assertTrue(reversed.hasCommittedDisplay());
        var old=new SummaryDataStore.TrendStatus(false,true,2,2,END,true);
        assertTrue(old.pending());
        assertTrue(old.hasCommittedDisplay());
        assertFalse(new SummaryDataStore.TrendStatus(true,true,2,2,END,true).pending());
        assertFalse(new SummaryDataStore.TrendStatus(true,true,2,2,END,false).hasCommittedDisplay());
    }

    @Test void trendReadUsesOnlyTheDisplayAggregationForBothScopes() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);
        var schema=new SchemaJdbc(jdbc,new ObjectMapper());
        var store=new SummaryDataStore(schema,new RunDataStore(schema));
        when(jdbc.queryForObject(contains("trend_backfill_verified_at"),any(SqlParameterSource.class),any(RowMapper.class)))
                .thenReturn(new SummaryDataStore.TrendStatus(false,true,2,3,END,true));
        when(jdbc.queryForList(contains("scope_snapshots"),any(SqlParameterSource.class),eq(String.class))).thenReturn(List.of());
        var trend=store.trend(1,"S","DAY",AT,"W1");
        assertEquals(END,trend.dataThrough());
        assertTrue(trend.pending());
        verify(jdbc,times(2)).query(argThat((String sql)->sql.contains("h.value_basis=:valueBasis")
                        && sql.contains("h.aggregation_key=:aggregationKey")),
                argThat((SqlParameterSource args)->"DISPLAY".equals(args.getValue("valueBasis"))
                        && "RUN_PARTICIPANTS".equals(args.getValue("aggregationKey"))),any(RowMapper.class));
    }

    @Test void emptyDisplayCommitDeletesOnlyOwnBasisAndStaleWorkDoesNotWrite() throws Exception {
        var jdbc=mock(NamedParameterJdbcTemplate.class);
        var schema=new SchemaJdbc(jdbc,new ObjectMapper().findAndRegisterModules());
        var store=new SummaryDataStore(schema,new RunDataStore(schema));
        when(jdbc.queryForObject(contains("runtime_key"),any(SqlParameterSource.class),eq(Long.class))).thenReturn(1L);
        when(jdbc.queryForObject(contains("trend_history_importing"),any(SqlParameterSource.class),eq(Long.class))).thenReturn(0L);
        when(jdbc.query(contains("FOR UPDATE"),any(SqlParameterSource.class),any(RowMapper.class)))
                .thenAnswer(call->{
                    var row=mock(java.sql.ResultSet.class);
                    when(row.getLong(1)).thenReturn(2L);
                    when(row.getLong(2)).thenReturn(1L);
                    RowMapper<?> mapper=call.getArgument(2);
                    return List.of(mapper.mapRow(row,0));
                });
        var work=new RuntimeHistoryDao.PeriodWork("S","MONTH",AT,END,1,END);
        store.save(work,List.of(),List.of());
        verify(jdbc,never()).update(anyString(),any(SqlParameterSource.class));
        store.save(new RuntimeHistoryDao.PeriodWork("S","MONTH",AT,END,2,END),List.of(),List.of());
        verify(jdbc).update(argThat((String sql)->sql.startsWith("DELETE FROM period_height_summary")
                        && sql.contains("value_basis=:valueBasis AND aggregation_key=:aggregationKey")),
                argThat((SqlParameterSource args)->"DISPLAY".equals(args.getValue("valueBasis"))
                        && "RUN_PARTICIPANTS".equals(args.getValue("aggregationKey"))));
        verify(jdbc).update(startsWith("UPDATE period_run_summary"),any(SqlParameterSource.class));
    }
}
