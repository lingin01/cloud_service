package com.company.project.repository.cleaning;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.ExportCreateRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ForceManagementRangeTest {
    private static final String SOURCE = "PLC-A";
    private static final Instant START = Instant.parse("2026-11-05T16:00:00Z");
    private static final Instant END = Instant.parse("2026-11-10T16:00:00Z");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-24T01:00:00Z"), ZoneOffset.UTC);
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final SchemaJdbc db = new SchemaJdbc(jdbc, new ObjectMapper().findAndRegisterModules());
    private final ForceManagementData management = new ForceManagementData(db, CLOCK);

    @Test void fiveCalendarDaysIncludeBothEdgesAndRejectAnyPartOfASixthDay(){
        clearInvocations(jdbc);
        ForceManagementData.requireManagementWindow(START,END);
        assertEquals("INVALID_RANGE",invalidWindow(START,END.plusMillis(1)));
        assertEquals("INVALID_RANGE",invalidWindow(START.plusSeconds(86000),END.plusSeconds(1)));
        verifyNoInteractions(jdbc);
    }
    private static String invalidWindow(Instant from,Instant to){
        return assertThrows(PageApiException.class,()->ForceManagementData.requireManagementWindow(from,to)).errorCode();
    }

    @Test
    void checksOnlyFirstAndLastCollectionDaysWithoutDeviceOrSourceFilter() {
        when(jdbc.queryForObject(startsWith("SELECT EXISTS"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(1L);

        var filter = management.validateRange(SOURCE, START, END, 12L, "ROPE_1", false);

        assertEquals(new ForceManagementData.Filter(START, END, 12L, "ROPE_1", null), filter);
        for (Instant day : List.of(START, END.minusSeconds(86400))) {
            verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("FROM component_sample")
                            && sql.contains("p.run_id IS NULL OR") && sql.contains("r.voided_at IS NULL")
                            && sql.contains("r.runtime_pending_owner IS NULL") && !sql.contains("r.state=")
                            && !sql.contains("r.run_date") && !sql.contains(":device") && !sql.contains(":sourceKey")
                            && sql.contains("p.sample_origin='MEASURED'")),
                    argThat((SqlParameterSource args) -> SOURCE.equals(args.getValue("scope"))
                            && LocalDateTime.ofInstant(day, ZoneOffset.UTC).equals(args.getValue("from"))
                            && LocalDateTime.ofInstant(day.plusSeconds(86400), ZoneOffset.UTC).equals(args.getValue("to"))), eq(Long.class));
        }
    }

    @Test
    void checksSameDayOnceAndKeepsTheExactIntradayBounds() {
        Instant first = Instant.parse("2026-10-31T16:00:00.000000001Z");
        Instant last = first.plusSeconds(5400);
        when(jdbc.queryForObject(startsWith("SELECT EXISTS"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(1L);

        var filter = management.validateRange(SOURCE, first, last, null, null, true);

        assertEquals(first, filter.from());
        assertEquals(last, filter.to());
        verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("FROM device_force_total")
                        && sql.contains("p.quality IN ('GOOD','PARTIAL')")),
                argThat((SqlParameterSource args) -> LocalDateTime.of(2026,10,31,16,0).equals(args.getValue("from"))
                        && LocalDateTime.of(2026,11,1,16,0).equals(args.getValue("to"))), eq(Long.class));
    }

    @Test
    void rejectsIllegalRangesBeforeSqlAndDistinguishesUnavailableDates() {
        clearInvocations(jdbc); // 构造时已经取得共享的变更通知对象。单独核对校验阶段。
        Instant tomorrow = Instant.parse("2026-11-24T16:00:00Z");
        assertEquals("INVALID_RANGE", error(null, END));
        assertEquals("INVALID_RANGE", error(END, START));
        assertEquals("INVALID_RANGE", error(START, START));
        assertEquals("INVALID_RANGE", error(Instant.parse("2026-10-31T15:59:59.999999999Z"), START));
        assertEquals("INVALID_RANGE", error(START, tomorrow.plusNanos(1)));
        verifyNoInteractions(jdbc);

        when(jdbc.queryForObject(startsWith("SELECT EXISTS"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L, 1L, 0L);
        assertEquals("COLLECTION_DATE_UNAVAILABLE", error(START, START.plusSeconds(1)));
        assertEquals("COLLECTION_DATE_UNAVAILABLE", error(tomorrow.minusSeconds(2*86400), tomorrow));
    }

    @Test
    void bothDatasetsBindEquivalentHalfOpenMillisecondPredicates() {
        var filter = new ForceManagementData.Filter(START.plusNanos(1), END.plusNanos(1), null, null, null);
        when(jdbc.queryForObject(argThat((String sql)->sql.contains(" COUNT(*)") || sql.contains(" COALESCE(SUM(p.row_count)")), any(SqlParameterSource.class), eq(Long.class))).thenReturn(0L);
        for (boolean totals : new boolean[]{false, true}) {
            assertEquals(0, management.rows(SOURCE, filter, totals, null, 0, 12, true).total());
            String table = totals ? "device_force_total" : "component_sample";
            verify(jdbc).queryForObject(argThat((String sql) -> sql.contains("FROM " + table)
                            && sql.contains("p.sampled_at>=:from") && sql.contains("p.sampled_at<:to")
                            && !sql.contains("r.run_date")),
                    argThat((SqlParameterSource args) -> LocalDateTime.ofInstant(START.plusMillis(1), ZoneOffset.UTC).equals(args.getValue("from"))
                            && LocalDateTime.ofInstant(END.plusMillis(1), ZoneOffset.UTC).equals(args.getValue("to"))), eq(Long.class));
        }
    }

    @Test
    void lastDetailPageKeepsTimestampTiesAndTheFullRowOrder() {
        var boundary = LocalDateTime.of(2026, 11, 7, 1, 30);
        when(jdbc.queryForObject(argThat((String sql)->sql.contains(" COUNT(*)") || sql.contains(" COALESCE(SUM(p.row_count)")), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(25L);
        when(jdbc.query(startsWith("SELECT /*+"), any(SqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(boundary));

        var page = management.rows(SOURCE, new ForceManagementData.Filter(START, END, null, null, null),
                false, null, 24, 12, true);

        assertEquals(25, page.total());
        verify(jdbc).query(argThat(sql -> sql.contains("ORDER BY p.sampled_at ASC LIMIT 1 OFFSET :pageLastOffset")),
                argThat((SqlParameterSource args) -> Long.valueOf(0).equals(args.getValue("pageLastOffset"))),
                any(RowMapper.class));
        verify(jdbc).query(argThat(sql -> sql.contains("COALESCE(p.detail_height_m,p.context_height_m) height_m")
                        && sql.contains("p.sampled_at<=:pageBoundary")
                        && sql.contains("w.slot_no DESC,p.device_id DESC,source_slot DESC,p.id DESC LIMIT :limit OFFSET :offset")),
                argThat((SqlParameterSource args) -> boundary.equals(args.getValue("pageBoundary"))
                        && Long.valueOf(1).equals(args.getValue("limit")) && Long.valueOf(0).equals(args.getValue("offset"))),
                any(RowMapper.class));
    }

    @Test
    void managementExportPreservesTheInitialRangeAndSkipsDateChecksOnReplay() {
        var commands = new CommandDataStore(db);
        var store = new ExportDataStore(db, commands, management);
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class))).thenReturn(1L);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM export_task"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        when(jdbc.queryForObject(startsWith("SELECT EXISTS"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L, 1L, 1L);
        when(jdbc.queryForObject(startsWith("SELECT s.runtime_key"), any(SqlParameterSource.class), eq(String.class)))
                .thenReturn("SITE-A");

        var task = export("FORCE_READINGS", START.plusNanos(1), END);
        assertEquals("COLLECTION_DATE_UNAVAILABLE", assertThrows(PageApiException.class, () -> store.create(task)).errorCode());
        verify(jdbc, never()).update(anyString(), any(SqlParameterSource.class));

        var saved = store.create(task);
        assertEquals(task.filters(), saved.filters());
        assertEquals("全部动力设备拉力明细", saved.exportContent());
        verify(jdbc).update(startsWith("INSERT INTO export_task"), argThat((SqlParameterSource args) ->
                saved.filters().equals(db.read((String) args.getValue("runtime_snapshot"), ExportTaskBo.class).filters())));

        var hash = commands.hash(List.of(saved.exportType(), saved.unit(), saved.filters()));
        when(jdbc.queryForList(startsWith("SELECT request_hash"), any(SqlParameterSource.class)))
                .thenReturn(List.of(Map.of("request_hash", hash, "runtime_snapshot", db.json(saved))));

        assertEquals(saved, store.create(task));
        var conflict = assertThrows(PageApiException.class, () -> store.create(export("DEVICE_FORCE_TOTALS", START, END)));
        assertEquals(409, conflict.status());
        assertEquals("REQUEST_ID_CONFLICT", conflict.errorCode());
        verify(jdbc, times(3)).queryForObject(startsWith("SELECT EXISTS"),
                any(SqlParameterSource.class), eq(Long.class));
        verify(jdbc).update(anyString(), any(SqlParameterSource.class));
    }

    @Test
    void managementTimeErrorsReachTheSharedValidatorAndOtherExportsKeepTheirFilterRules() throws Exception {
        String request = """
                {"systemCode":"SITE-A","requestId":"test","exportType":"%s","unit":"t",
                 "filters":{"startTime":"2026-11-07T12:00:00+08:00"}}
                """;
        for (String type : List.of("FORCE_READINGS", "DEVICE_FORCE_TOTALS")) {
            var body = db.mapper.readValue(request.formatted(type), ExportCreateRequest.class);
            assertTrue(body.isTypeSelectionValid());
            assertTrue(body.isSelectionValid());
        }
        assertFalse(db.mapper.readValue(request.formatted("RUN_LIST"), ExportCreateRequest.class).isSelectionValid());
    }

    @Test void totalExportChecksTotalCollectionDaysAndPreservesPreciseFrozenBounds() {
        var store = new ExportDataStore(db, new CommandDataStore(db), management);
        when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class))).thenReturn(1L);
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM export_task"), any(SqlParameterSource.class), eq(Long.class)))
                .thenReturn(0L);
        when(jdbc.queryForObject(startsWith("SELECT s.runtime_key"), any(SqlParameterSource.class), eq(String.class)))
                .thenReturn("SITE-A");
        var task = export("DEVICE_FORCE_TOTALS", START.plusNanos(123), END.minusNanos(456));
        var saved = store.create(task);
        assertEquals(task.filters(), saved.filters());
        assertEquals("全部动力设备总拉力", saved.exportContent());
        verify(jdbc,times(2)).queryForObject(argThat((String sql) -> sql.startsWith("SELECT EXISTS")
                        && sql.contains("FROM device_force_total") && sql.contains("p.quality IN ('GOOD','PARTIAL')")
                        && !sql.contains("r.run_date") && !sql.contains("FROM component_sample")),
                any(SqlParameterSource.class), eq(Long.class));
        verify(jdbc).update(startsWith("INSERT INTO export_task"), argThat((SqlParameterSource args) ->
                task.filters().equals(db.read((String)args.getValue("runtime_snapshot"),ExportTaskBo.class).filters())));
    }

    private String error(Instant first, Instant last) {
        return assertThrows(PageApiException.class, () -> management.validateRange(SOURCE, first, last, null, null, false)).errorCode();
    }

    private static ExportTaskBo export(String type, Instant first, Instant last) {
        var filters = new ExportTaskBo.Selection(first, last, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        return ExportTaskBo.builder().taskCode("EXP-A").requestId("REQ-A").systemCode("SITE-A").deviceId(SOURCE)
                .operatorId("operator").exportType(type).unit("t").filters(filters).createdAt(CLOCK.instant()).build();
    }
}
