package com.company.project.presentation.web;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.exception.PageApiException;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.AlarmChangesQuery;
import com.company.project.dto.page.PageRequests.LatestAlarmQuery;
import com.company.project.dto.page.PageRequests.AlarmHistoryQuery;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AlarmQueryContractTest {
    private final PageAccess access=mock(PageAccess.class);
    private final HistoryReader reader=mock(HistoryReader.class);
    private final PageSystemBo.Winch winch=new PageSystemBo.Winch("WJ1","一号","W1",1,List.of());
    private final PageSystemBo system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
    private final PageAccess.Resolved resolved=new PageAccess.Resolved(system,new CleaningOperationContext(null,"plc","alice",Set.of("alarm:read")));
    private final AlarmEventPresentation presentation=new AlarmEventPresentation(access);
    AlarmQueryContractTest() {
        when(access.resolve("SYS",null,"alarm:read",null)).thenReturn(resolved);
        when(access.winch(system,"WJ1")).thenReturn(winch);
        when(access.history(resolved)).thenReturn(reader);
    }
    private LatestAlarmQuery query() { var q=new LatestAlarmQuery();q.setSystemCode("SYS");q.setDeviceCode("WJ1");return q; }
    private AlarmChangesQuery changesQuery(String cursor) {
        var query = new AlarmChangesQuery();
        query.setSystemCode("SYS");
        query.setDeviceCode("WJ1");
        query.setCursor(cursor);
        return query;
    }
    private Event event(String code,int slot,boolean alarm,String source,Instant ended) {
        return new Event(code,"plc",null,code,source,15,slot,"电机","原码",alarm,alarm?"SERIOUS":null,
                Instant.now().minusSeconds(3*86400),ended,1,null,null);
    }
    @Test void filteringDeviceDoesNotHideSystemAttentionFromAnotherDevice() {
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(event("other",2,true,"PLC",null)), 4));
        var result=presentation.latest(query(),null);
        assertTrue(result.hasAttention());assertTrue(result.recent().isEmpty());
        assertEquals("SYSTEM_ALL",result.attentionScope());assertTrue(result.complete());
        assertNotNull(result.nextCursor());
    }
    @Test void legacyConnectionDoesNotCreateSystemAttention() {
        var connection=new Event("connection","plc",null,"TCP","CONNECTION",null,0,"通信","与现场控制系统连接断开",false,null,Instant.now(),null,1,null,null);
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(connection), 0));
        var result=presentation.latest(query(),null);
        assertFalse(result.hasAttention());assertTrue(result.recent().isEmpty());
        var systemQuery=new LatestAlarmQuery();systemQuery.setSystemCode("SYS");
        assertTrue(presentation.latest(systemQuery,null).recent().isEmpty());
    }
    @Test void latestUsesActiveSnapshotWithoutReadingEndedAlarms() {
        var active = event("active", 1, true, "PLC", null);
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(active), 12));

        var result = presentation.latest(query(), null);

        assertEquals(List.of("active"), result.recent().stream().map(item -> item.eventCode()).toList());
        assertEquals("ACTIVE", result.recent().get(0).eventState());
        verify(reader, never()).recentEndedAlarms(any(), any(), any(), anyInt());
        verify(reader,never()).events(any(),any(),any(),any(),any(),anyInt(),anyInt());
    }

    @Test void shortAlarmCanOpenAndEndBetweenPolls() {
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(), 12));
        var open = event("short", 1, true, "PLC", null);
        var end = event("short", 1, true, "PLC", Instant.now());
        when(reader.alarmChanges(12L, null, 101)).thenReturn(new AlarmChanges(List.of(
                new AlarmChange(13, "OPENED", open), new AlarmChange(14, "ENDED", end)), 14));
        var snapshot = presentation.latest(query(), null);

        var updates = presentation.changes(changesQuery(snapshot.nextCursor()), null);

        assertEquals(List.of("OPENED", "ENDED"), updates.changes().stream().map(change -> change.kind()).toList());
        assertEquals(List.of("short", "short"), updates.changes().stream().map(change -> change.event().eventCode()).toList());
        assertNull(updates.changes().get(0).event().endedAt());
        assertEquals(end.endedAt(), updates.changes().get(1).event().endedAt());
        assertFalse(updates.hasMore());
        assertNotEquals(snapshot.nextCursor(), updates.nextCursor());
    }

    @Test void latestReturnsMoreThanOneThousandActiveAlarms() {
        var active = IntStream.range(0, 1001).mapToObj(i -> event("active-" + i, 1, true, "PLC", null)).toList();
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(active, 1001));

        var result = presentation.latest(query(), null);

        assertEquals(1001, result.recent().size());
        assertTrue(result.complete());
    }

    @Test void continuationAndRetryUseTheOriginalUpperWatermark() {
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(), 100));
        var changes = IntStream.rangeClosed(101, 201)
                .mapToObj(i -> new AlarmChange(i, "OPENED", event("event-" + i, 1, true, "PLC", null))).toList();
        when(reader.alarmChanges(100L, null, 101)).thenReturn(new AlarmChanges(changes, 201));
        when(reader.alarmChanges(200L, 201L, 101)).thenReturn(new AlarmChanges(List.of(changes.get(100)), 201));
        var first = presentation.changes(changesQuery(presentation.latest(query(), null).nextCursor()), null);

        var continuation = changesQuery(first.nextCursor());
        var second = presentation.changes(continuation, null);

        assertEquals(100, first.changes().size());
        assertTrue(first.hasMore());
        assertEquals("event-201", second.changes().get(0).event().eventCode());
        assertFalse(second.hasMore());
        assertEquals(second, presentation.changes(continuation, null));
    }
    @Test void normalAndSeriousHistoryFiltersReachReaderBeforePagination() {
        for(var levels:List.of(Set.of("NORMAL"),Set.of("SERIOUS"),Set.of("NORMAL","SERIOUS"))) {
            var q=new AlarmHistoryQuery();q.setSystemCode("SYS");q.setLevels(String.join(",",levels));q.setPage(2);q.setPageSize(10);
            var entry=new Event("normal","plc",null,"FAULT/20","PLC",20,1,"钢绳/连接","拉力异常",true,"NORMAL",Instant.now(),null,1,null,null);
            when(reader.alarmHistory(any(),any(),isNull(),eq(levels),eq(10),eq(10)))
                    .thenReturn(new Page<>(List.of(entry),21));
            var result=presentation.history(q,null);
            assertEquals(21,result.total());assertEquals("NORMAL",result.list().get(0).level());
            verify(reader).alarmHistory(any(),any(),isNull(),eq(levels),eq(10),eq(10));
        }
    }
    @Test void noSelectedLevelsReturnsAnEmptyHistoryWithoutQueryingAllAlarms() {
        var q=new AlarmHistoryQuery();q.setSystemCode("SYS");q.setLevels("");
        var result=presentation.history(q,null);assertEquals(0,result.total());assertTrue(result.list().isEmpty());
        verify(reader,never()).alarmHistory(any(),any(),any(),anySet(),anyInt(),anyInt());
    }
    @Test void latestPreservesOrdinarySeverityAndKnownLevelFlag() {
        var ordinary=new Event("normal","plc",null,"FAULT/20","PLC",20,1,"钢绳/连接","拉力异常",true,"NORMAL",Instant.now(),null,1,null,null);
        when(reader.alarmSnapshot()).thenReturn(new AlarmSnapshot(List.of(ordinary), 1));
        var result=presentation.latest(query(),null);
        assertEquals("NORMAL",result.recent().get(0).level());assertTrue(result.recent().get(0).levelConfirmed());
    }
    @Test void connectionEventDoesNotHaveAnAlarmDetail() {
        var connection=new Event("TCP","plc",null,"TCP","CONNECTION",null,0,"通信","与现场控制系统连接断开",false,null,Instant.EPOCH,null,1,null,null);
        when(reader.event("TCP")).thenReturn(Optional.of(connection));
        var error = assertThrows(PageApiException.class, () -> presentation.event("SYS", "TCP", null));
        assertEquals("EVENT_NOT_FOUND", error.errorCode());
    }
}
