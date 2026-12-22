package com.company.project.presentation.web;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Page;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.RunDetailQuery;
import com.company.project.service.CleaningLobbyService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecentRunDetailTest {
    private static Run ended(Instant at, String reason) {
        return new Run("RUN-TEST","plc",at.minusSeconds(900),at,at,"ENDED","NORMAL_COMPLETED",
                reason,false,false,2,Map.of(),Map.of(),Set.of(),Map.of());
    }

    @Test void graceUsesOnlyConfirmedReturnAndEndsAtTenSeconds() {
        var now=Instant.parse("2026-12-03T02:00:00Z");
        assertEquals(10000,HistoryPageQueries.remainingDetailDelayMillis(ended(now,"TRAVEL_COMPLETED"),now));
        assertEquals(1,HistoryPageQueries.remainingDetailDelayMillis(ended(now.minusMillis(9999),"EARLY_RETURN"),now));
        assertEquals(0,HistoryPageQueries.remainingDetailDelayMillis(ended(now.minusSeconds(10),"TRAVEL_COMPLETED"),now));
        assertEquals(0,HistoryPageQueries.remainingDetailDelayMillis(ended(now.plusSeconds(1),"TRAVEL_COMPLETED"),now));
        for (var reason: List.of("ASCENT_ARCHIVED","ASCENT_COMPLETED_BEFORE_GAP","PLC_DISCONNECTED"))
            assertEquals(0,HistoryPageQueries.remainingDetailDelayMillis(ended(now,reason),now));
    }

    @Test void automaticFirstVisitReturnsSummaryWithoutReadingCurvesOrEvents() {
        var lobby=mock(CleaningLobbyService.class);
        var access=mock(PageAccess.class);
        var reader=mock(HistoryReader.class);
        var system=new PageSystemBo("SYS","系统","plc",List.of(),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(lobby.history(context)).thenReturn(reader);
        var q=new RunDetailQuery();
        q.setSystemCode("SYS");
        q.setRecordCode("RUN-TEST");
        q.setForceUnit("t");
        q.setDeferRecentCompletion(true);
        when(reader.run("RUN-TEST")).thenAnswer(call -> Optional.of(ended(Instant.now().minusSeconds(1),"TRAVEL_COMPLETED")));
        var pages=new HistoryPageQueries(lobby,access);
        var first=pages.detail(q,null);
        assertNotNull(first.entry().endedAt());
        assertEquals("t",first.entry().unit());
        assertTrue(first.detailRetryAfterMs()>0 && first.detailRetryAfterMs()<=9000);
        assertFalse(first.complete());
        verify(reader).run("RUN-TEST");
        verifyNoMoreInteractions(reader);

        q.setDeferRecentCompletion(false);
        when(reader.events(any(),any(),eq(true),isNull(),eq("RUN-TEST"),eq(0),eq(101)))
                .thenReturn(new Page<>(List.of(),0));
        var full=pages.detail(q,null);
        assertNull(full.detailRetryAfterMs());
        assertTrue(full.complete());
        verify(reader).events(any(),any(),eq(true),isNull(),eq("RUN-TEST"),eq(0),eq(101));
    }

    @Test void comparisonOmitsTimingEvidenceAndNeverLoadsEventsOrDuplicateSegments() {
        var lobby=mock(CleaningLobbyService.class);
        var access=mock(PageAccess.class);
        var reader=mock(HistoryReader.class);
        var system=new PageSystemBo("SYS","系统","plc",List.of(),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(lobby.history(context)).thenReturn(reader);
        var q=new RunDetailQuery();
        q.setSystemCode("SYS");
        q.setRecordCode("RUN-TEST");
        q.setSources("ROPE1,ROPE2,SERVO");
        q.setComparisonOnly(true);
        var at=Instant.now();
        var run=new Run("RUN-TEST","plc",at.minusSeconds(900),at,at,"ENDED","NORMAL_COMPLETED",
                "TRAVEL_COMPLETED",false,false,2,Map.of(),Map.of(),Set.of(),
                Map.of("settingsApplied",Map.of("intervalSeconds",123L,"topDwellSeconds",77)));
        when(reader.comparisonRun("RUN-TEST")).thenReturn(Optional.of(run));
        var pages=new HistoryPageQueries(lobby,access);
        var detail=pages.detail(q,null);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var json=mapper.valueToTree(detail).path("entry");
        for (var name:List.of("elapsedDurationSeconds","endedAt","timingEvidence","timingBasis","historicalTiming","topDwellSeconds","waitSettledAt"))
            assertFalse(json.has(name),name);
        assertEquals(123,json.path("configuredIntervalSeconds").asLong());
        assertEquals("3分20秒",json.path("timingDisplay").path("waiting").asText());
        assertNotNull(pages.entry(run).timingEvidence());
        assertEquals(at,pages.entry(run).endedAt());
        verify(reader).comparisonRun("RUN-TEST");
        verifyNoMoreInteractions(reader);
    }
}
