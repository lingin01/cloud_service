package com.company.project.repository.cleaning;

import com.company.project.domain.exception.PageApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 用隔离的内存数据库执行实际日期／存在性 SQL；不连接现场数据库。 */
class ForceCollectionDatesTest {
    private NamedParameterJdbcTemplate jdbc;
    private ForceManagementData data;
    private int next;

    @BeforeEach void fixture() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:dates" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new NamedParameterJdbcTemplate(source);
        var sql = jdbc.getJdbcTemplate();
        sql.execute("CREATE TABLE site_system(id BIGINT PRIMARY KEY)");
        sql.execute("INSERT INTO site_system VALUES(1),(2)");
        sql.execute("CREATE TABLE force_collection_day(system_id BIGINT,list_kind VARCHAR(24),collection_day DATE,PRIMARY KEY(system_id,list_kind,collection_day))");
        sql.execute("CREATE TABLE data_source(id BIGINT,system_id BIGINT,source_code VARCHAR(50),deleted INT)");
        sql.execute("CREATE TABLE power_device(id BIGINT,system_id BIGINT)");
        sql.execute("CREATE TABLE device_component(id BIGINT,device_id BIGINT)");
        sql.execute("CREATE TABLE run_record(deleted TINYINT NOT NULL DEFAULT 0,id BIGINT,system_id BIGINT,voided_at DATETIME,runtime_pending_owner VARCHAR(50))");
        sql.execute("CREATE TABLE component_sample(id BIGINT,system_id BIGINT,source_id BIGINT,device_id BIGINT,component_id BIGINT,run_id BIGINT,"
                + "metric_code VARCHAR(30),unit VARCHAR(10),sample_origin VARCHAR(30),operation_mode INT,sampled_at DATETIME(3))");
        sql.execute("CREATE TABLE device_force_total(id BIGINT,system_id BIGINT,source_id BIGINT,device_id BIGINT,run_id BIGINT,quality VARCHAR(20),sampled_at DATETIME(3))");
        sql.execute("INSERT INTO data_source VALUES(1,1,'PLC-A',0),(2,2,'PLC-B',0),(3,1,'DELETED',1),(4,1,'OTHER-SOURCE',0)");
        sql.execute("INSERT INTO power_device VALUES(10,1),(20,2)");
        sql.execute("INSERT INTO device_component VALUES(100,10),(200,20)");
        sql.execute("INSERT INTO run_record(id,system_id,voided_at,runtime_pending_owner) VALUES(100,1,'2026-11-01 00:00:00',NULL),(101,1,NULL,'pending'),(102,1,NULL,NULL),(103,2,NULL,NULL)");
        // A: only independent manual detail; B: only independent manual total; C: both.
        detail("2026-11-09 16:00:00",1,1,10,100,null,"MEASURED");
        total("2026-11-11 16:00:00",1,1,10,null,"GOOD");
        detail("2026-11-22 16:00:00",1,1,10,100,null,"MEASURED");
        detail("2026-11-23 15:59:59.999",1,1,10,100,null,"MEASURED");
        total("2026-11-22 16:00:00",1,1,10,null,"GOOD");
        // Hidden and mismatched run associations.
        detail("2026-11-13 16:00:00",1,1,10,100,100L,"MEASURED");
        detail("2026-11-14 16:00:00",1,1,10,100,101L,"MEASURED");
        detail("2026-11-18 16:00:00",1,1,10,100,999L,"MEASURED");
        detail("2026-11-18 16:00:00",1,1,10,100,103L,"MEASURED");
        // A visible linked run need not be ended. Old unmarked operation mode is retained.
        detail("2026-11-15 16:00:00",1,1,10,100,102L,"MEASURED");
        detail("2026-11-16 16:00:00",1,4,10,100,null,"MEASURED");
        sql.execute("UPDATE component_sample SET operation_mode=NULL WHERE source_id=4");
        detail("2026-11-17 16:00:00",1,1,10,100,null,"REFERENCE");
        detail("2026-11-18 16:00:00",1,3,10,100,null,"MEASURED");
        detail("2026-11-18 16:00:00",1,2,10,100,null,"MEASURED");
        detail("2026-11-19 16:00:00",2,2,20,200,null,"MEASURED");
        total("2026-11-19 16:00:00",2,2,20,null,"GOOD");
        total("2026-11-20 16:00:00",1,1,10,null,"BAD");
        total("2026-11-20 16:00:00",1,1,10,100L,"GOOD");
        // Beyond today's upper boundary, and before the permitted first date.
        detail("2026-11-24 16:00:00",1,1,10,100,null,"MEASURED");
        detail("2026-10-31 15:59:59.999",1,1,10,100,null,"MEASURED");
        detail("2026-10-31 16:00:00",1,1,10,100,null,"MEASURED");
        data = new ForceManagementData(new SchemaJdbc(jdbc,new ObjectMapper()),
                Clock.fixed(Instant.parse("2026-11-24T01:00:00Z"), ZoneOffset.UTC));
        new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper())).rebuild(1);
        new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper())).rebuild(2);
    }

    private void detail(String at,long site,long source,long device,long component,Long run,String origin) {
        jdbc.getJdbcTemplate().update("INSERT INTO component_sample VALUES(?,?,?,?,?,?, 'ROPE_FORCE','kg',?,0,?)",
                ++next,site,source,device,component,run,origin,at);
    }
    private void total(String at,long site,long source,long device,Long run,String quality) {
        jdbc.getJdbcTemplate().update("INSERT INTO device_force_total VALUES(?,?,?,?,?,?,?)",
                ++next,site,source,device,run,quality,at);
    }
    private static Instant day(int day) { return LocalDate.of(2026,11,day).atStartOfDay(SchemaJdbc.BUSINESS_ZONE).toInstant(); }

    @Test void singleDayDetailCountKeepsVisibleRowsAndRejectsInvalidLinks() {
        String at = "2026-11-23 01:04:00";
        detail(at,1,1,10,100,102L,"MEASURED");
        detail(at,1,1,10,100,101L,"MEASURED");
        detail(at,1,1,10,100,100L,"MEASURED");
        detail(at,1,1,10,100,999L,"MEASURED");
        detail(at,1,1,10,100,103L,"MEASURED");
        detail(at,1,1,10,200,null,"MEASURED");
        detail(at,1,3,10,100,null,"MEASURED");
        detail(at,1,1,10,100,null,"REFERENCE");

        var page = data.rows("PLC-A", new ForceManagementData.Filter(day(23),day(24),null,null,null),
                false,null,99,12,true);

        assertEquals(3,page.total());
        assertEquals(List.of(),page.entries());
    }

    @Test void calendarsUseTheirOwnVisibleSamplesAndShanghaiBoundaries() {
        assertEquals(List.of(LocalDate.of(2026,11,1),LocalDate.of(2026,11,10),LocalDate.of(2026,11,16),LocalDate.of(2026,11,17),LocalDate.of(2026,11,23)),
                data.collectionDates("PLC-A",false));
        assertEquals(List.of(LocalDate.of(2026,11,12),LocalDate.of(2026,11,23)), data.collectionDates("PLC-A",true));
        assertEquals(List.of(LocalDate.of(2026,11,20)), data.collectionDates("PLC-B",false));
        assertEquals(List.of(), data.collectionDates("UNKNOWN",true));
    }

    @Test void manualOnlyEndpointsAreValidWithoutCalendarFetchOrDeviceMatches() {
        var from=day(10).plusNanos(1);
        var filter=data.validateRange("PLC-A",from,day(11),999L,"SERVO",false);
        assertEquals(from,filter.from());
        assertEquals(day(11),filter.to());
        assertEquals(999L,filter.deviceId());
        assertEquals("COLLECTION_DATE_UNAVAILABLE",assertThrows(PageApiException.class,
                () -> data.validateRange("PLC-A",day(10),day(11),null,null,true)).errorCode());
        assertDoesNotThrow(() -> data.validateRange("PLC-A",day(12),day(13),null,null,true));
        assertDoesNotThrow(() -> data.validateRange("PLC-A",day(16),day(18),null,null,false));
        assertEquals("INVALID_RANGE",assertThrows(PageApiException.class,
                () -> data.validateRange("PLC-A",day(10),day(24),null,null,false)).errorCode());
        assertEquals("COLLECTION_DATE_UNAVAILABLE",assertThrows(PageApiException.class,
                () -> data.validateRange("PLC-A",day(13),day(14),null,null,false)).errorCode());
    }

    @Test void disappearedCollectionDateAndQueryFailuresRemainDistinct() {
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,10)));
        jdbc.getJdbcTemplate().update("DELETE FROM component_sample WHERE sampled_at='2026-11-09 16:00:00'");
        assertEquals("COLLECTION_DATE_UNAVAILABLE",assertThrows(PageApiException.class,
                () -> data.validateRange("PLC-A",day(10),day(11),null,null,false)).errorCode());
        jdbc.getJdbcTemplate().execute("DROP TABLE force_collection_day");
        assertThrows(DataAccessException.class,() -> data.collectionDates("PLC-A",true));
    }

    @Test void registeredCalendarDoesNotScanSamplesAndRebuildAgreesWithOriginalQuery() {
        assertEquals(data.collectionDatesFromSamples("PLC-A",false),data.collectionDates("PLC-A",false));
        assertEquals(data.collectionDatesFromSamples("PLC-A",true),data.collectionDates("PLC-A",true));
        var expected=data.collectionDates("PLC-A",false);
        jdbc.getJdbcTemplate().execute("DROP TABLE component_sample");
        jdbc.getJdbcTemplate().execute("DROP TABLE device_force_total");
        assertEquals(expected,data.collectionDates("PLC-A",false));
    }

    @Test void rolloutCanKeepOriginalReaderUntilRegistrationIsBackfilledAndVerified() {
        var legacyReader=new ForceManagementData(new SchemaJdbc(jdbc,new ObjectMapper()),
                Clock.fixed(Instant.parse("2026-11-24T01:00:00Z"),ZoneOffset.UTC),false);
        var expected=legacyReader.collectionDates("PLC-A",false);
        jdbc.getJdbcTemplate().update("DELETE FROM force_collection_day");
        assertEquals(List.of(),data.collectionDates("PLC-A",false));
        assertEquals(expected,legacyReader.collectionDates("PLC-A",false));
        new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper())).rebuild(1);
        assertEquals(expected,data.collectionDates("PLC-A",false));
    }

    @Test void samplingAndDayRegistrationCommitOrRollbackTogether() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        var transactions=new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getJdbcTemplate().getDataSource()));
        var date=LocalDate.of(2026,11,21);
        transactions.executeWithoutResult(status -> {
            jdbc.getJdbcTemplate().queryForObject("SELECT id FROM site_system WHERE id=1 FOR UPDATE",Long.class);
            detail("2026-11-20 16:00:00",1,1,10,100,null,"MEASURED");
            days.frameChanged(1,day(21),day(21));
        });
        assertTrue(data.collectionDates("PLC-A",false).contains(date));
        assertEquals(1,jdbc.getJdbcTemplate().queryForObject("SELECT COUNT(*) FROM force_collection_day WHERE system_id=1 AND list_kind='FORCE_READINGS' AND collection_day='2026-11-21'",Integer.class));
        transactions.executeWithoutResult(status -> {
            detail("2026-11-21 16:00:00",1,1,10,100,null,"MEASURED");
            days.frameChanged(1,day(22));
            status.setRollbackOnly();
        });
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,22)));
        assertEquals(0,jdbc.getJdbcTemplate().queryForObject("SELECT COUNT(*) FROM component_sample WHERE sampled_at='2026-11-21 16:00:00'",Integer.class));
    }

    @Test void voidRestoreAndTimestampCorrectionRefreshOldAndNewDaysWithoutRemovingManualDays() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        detail("2026-11-09 17:00:00",1,1,10,100,102L,"MEASURED");
        jdbc.getJdbcTemplate().update("UPDATE run_record SET voided_at=CURRENT_TIMESTAMP WHERE id=102");
        days.runChanged(1,102);
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,10)));
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,16)));
        jdbc.getJdbcTemplate().update("UPDATE run_record SET voided_at=NULL WHERE id=102");
        days.runChanged(1,102);
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,16)));
        jdbc.getJdbcTemplate().update("UPDATE component_sample SET sampled_at='2026-11-20 16:00:00' WHERE source_id=4");
        days.frameChanged(1,day(17),day(21));
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,17)));
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,21)));
    }

    @Test void hidingARunDoesNotTurnItsSamplesIntoIndependentReadings() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        total("2026-11-15 16:00:00",1,1,10,102L,"GOOD");
        var date=LocalDate.of(2026,11,16);
        for (int hidden:new int[]{0,1,0}) {
            jdbc.getJdbcTemplate().update("UPDATE run_record SET deleted=? WHERE id=102",hidden);
            days.runChanged(1,102);
            for (boolean totals:new boolean[]{false,true}) {
                assertEquals(hidden==0,data.collectionDates("PLC-A",totals).contains(date));
                assertEquals(hidden==0,data.collectionDatesFromSamples("PLC-A",totals).contains(date));
            }
            assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,10)));
        }
    }

    @Test void pendingRunOnlyRegistersAfterBecomingVisibleAndIsWithdrawnWhenStaged() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,15)));
        jdbc.getJdbcTemplate().update("UPDATE run_record SET runtime_pending_owner=NULL WHERE id=101");
        days.runChanged(1,101);
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,15)));
        jdbc.getJdbcTemplate().update("UPDATE run_record SET runtime_pending_owner='pending-again' WHERE id=101");
        days.runChanged(1,101);
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,15)));
    }

    @Test void nestedIndependentCommitDoesNotLoseItsDatesWhenOuterTransactionRollsBack() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        var manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getJdbcTemplate().getDataSource());
        var outer=new org.springframework.transaction.support.TransactionTemplate(manager);
        var inner=new org.springframework.transaction.support.TransactionTemplate(manager);
        inner.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            jdbc.getJdbcTemplate().queryForObject("SELECT id FROM site_system WHERE id=1 FOR UPDATE",Long.class);
            detail("2026-11-20 16:00:00",1,1,10,100,null,"MEASURED");
            days.frameChanged(1,day(21));
            inner.executeWithoutResult(nested -> {
                jdbc.getJdbcTemplate().queryForObject("SELECT id FROM site_system WHERE id=2 FOR UPDATE",Long.class);
                detail("2026-11-20 16:00:00",2,2,20,200,null,"MEASURED");
                days.frameChanged(2,day(21));
            });
            status.setRollbackOnly();
        });
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,21)));
        assertTrue(data.collectionDates("PLC-B",false).contains(LocalDate.of(2026,11,21)));
    }

    @Test void millisecondStorageRoundingAcrossMidnightUsesStoredDay() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        detail("2026-11-21 16:00:00",1,1,10,100,null,"MEASURED");
        days.frameChanged(1,Instant.parse("2026-11-21T15:59:59.999999Z"));
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,22)));
        assertFalse(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,21)));
    }

    @Test void dateRepairSeesCommittedPredecessorAcrossIndependentTransactions() {
        var days=new ForceCollectionDayStore(new SchemaJdbc(jdbc,new ObjectMapper()));
        var manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getJdbcTemplate().getDataSource());
        var outer=new org.springframework.transaction.support.TransactionTemplate(manager);
        // H2 的 RR 锁读仍按快照，不能模拟 MySQL InnoDB 的当前读；此处验证事务编排。
        outer.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        var inner=new org.springframework.transaction.support.TransactionTemplate(manager);
        inner.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        outer.executeWithoutResult(status -> {
            jdbc.getJdbcTemplate().queryForObject("SELECT COUNT(*) FROM component_sample",Integer.class);
            inner.executeWithoutResult(nested -> {
                jdbc.getJdbcTemplate().queryForObject("SELECT id FROM site_system WHERE id=1 FOR UPDATE",Long.class);
                detail("2026-11-20 16:00:00",1,1,10,100,null,"MEASURED");
                days.frameChanged(1,day(21));
            });
            jdbc.getJdbcTemplate().queryForObject("SELECT id FROM site_system WHERE id=1 FOR UPDATE",Long.class);
            days.frameChanged(1,day(21));
        });
        assertTrue(data.collectionDates("PLC-A",false).contains(LocalDate.of(2026,11,21)));
    }
}
