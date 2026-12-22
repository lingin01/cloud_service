package com.company.project.presentation.web;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.ArchiveQuery;
import com.company.project.service.CleaningLobbyService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArchivePageQueriesTest {
    @Test void previousRunSkipsRecordsWithoutSelectedWinchSource() {
        var lobby=mock(CleaningLobbyService.class);var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        var winch=new PageSystemBo.Winch("WJ1","一号","W1",1,List.of());
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(access.winch(system,"WJ1")).thenReturn(winch);when(lobby.history(context)).thenReturn(reader);
        Instant start=Instant.parse("2026-10-01T06:00:00Z");
        var metric=new Measure(new BigDecimal("200"),2,BigDecimal.TEN,new BigDecimal("190"),null,null,null,null);
        var selected=run("selected",start,Map.of("W1/DISPLAY_ROPE_TOTAL",metric));
        var otherWinch=run("other",start.minusSeconds(10),Map.of("W2/DISPLAY_ROPE_TOTAL",metric));
        var empty=run("empty",start.minusSeconds(20),Map.of("W1/DISPLAY_ROPE_TOTAL",new Measure(BigDecimal.ZERO,0,null,null,null,null,null,null)));
        var usable=run("usable",start.minusSeconds(30),Map.of("W1/DISPLAY_ROPE_TOTAL",metric));
        when(reader.run("selected")).thenReturn(Optional.of(selected));
        when(reader.runs(any(),any(),eq("COMPLETED"),eq(0),eq(500))).thenReturn(new Page<>(List.of(otherWinch,empty,usable),3));
        when(reader.archive(eq("W1"),eq("DISPLAY_ROPE_TOTAL"),any(),any(),eq("DAY"))).thenReturn(new ArchiveMetricBo(List.of(),metric,true));
        var q=new ArchiveQuery();q.setSystemCode("SYS");q.setWinchCode("WJ1");q.setMetric("TENSION");q.setTensionMetric("TOTAL_TENSION");
        q.setPeriod("MONTH");q.setComparisonType("PREVIOUS_RUN");q.setRecordCode("selected");
        q.setChangeStartDate(LocalDate.of(2026,10,1));q.setChangeEndDate(LocalDate.of(2026,10,2));
        var result=new ArchivePageQueries(lobby,access).query(q,null);
        assertEquals(List.of("usable"),result.referenceRecordCodes());assertTrue(result.summary().comparable());
        verify(reader,never()).runHeights("other","W1");verify(reader,never()).runHeights("empty","W1");
    }
    private static Run run(String code,Instant start,Map<String,Measure> metrics) {
        return new Run(code,"plc",start,start.plusSeconds(1),start.plusSeconds(1),"ENDED","NORMAL_COMPLETED","M106_ENDED",
                false,false,1,metrics,Map.of(),Set.of(),Map.of());
    }
    @Test void pagesDoNotTruncateSummaryAndComparisonKeepsIndependentRanges() {
        var lobby=mock(CleaningLobbyService.class);var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        var w=new PageSystemBo.Winch("WJ1","一号","W1",1,List.of());
        var system=new PageSystemBo("SYS","系统","plc",List.of(w),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(access.winch(system,"WJ1")).thenReturn(w);when(lobby.history(context)).thenReturn(reader);
        var current=new Measure(new BigDecimal("6000"),3,new BigDecimal("1000"),new BigDecimal("3000"),null,null,null,null);
        var reference=new Measure(new BigDecimal("3000"),3,new BigDecimal("500"),new BigDecimal("1500"),null,null,null,null);
        var d=LocalDate.of(2026,10,1);var zone=ZoneId.of("Asia/Shanghai");
        var points=List.of(new ArchiveMetricBo.Point("2026-10-01",d.atStartOfDay(zone).toInstant(),current),
                new ArchiveMetricBo.Point("2026-10-02",d.plusDays(1).atStartOfDay(zone).toInstant(),current));
        when(reader.archive(eq("W1"),eq("DISPLAY_ROPE_TOTAL"),any(),any(),eq("DAY")))
                .thenReturn(new ArchiveMetricBo(points,current,true),new ArchiveMetricBo(points,current,true),new ArchiveMetricBo(List.of(),reference,true));
        var q=new ArchiveQuery();q.setSystemCode("SYS");q.setWinchCode("WJ1");q.setMetric("TENSION");q.setTensionMetric("TOTAL_TENSION");q.setPeriod("MONTH");
        q.setComparisonType("SELECTED_PERIODS");q.setChangeStartDate(d);q.setChangeEndDate(d.plusDays(2));
        q.setCurrentStartDate(d);q.setCurrentEndDate(d.plusDays(2));q.setReferenceStartDate(d.minusMonths(1));q.setReferenceEndDate(d.minusMonths(1).plusDays(2));q.setMaxPointsPerSeries(1);
        var response=new ArchivePageQueries(lobby,access).query(q,null);
        assertEquals(1,response.changePoints().size());assertFalse(response.complete());assertNotNull(response.nextCursor());
        assertEquals("kg",response.summary().unit());
        assertEquals(0,new BigDecimal("2000").compareTo(response.summary().average()));assertEquals(3,response.summary().currentStatistics().count());
        assertEquals(0,new BigDecimal("6000").compareTo(response.summary().currentStatistics().sum()));
        assertEquals("kg",response.summary().referenceStatistics().unit());
        assertEquals(0,new BigDecimal("2000").compareTo(response.changePoints().get(0).tension()));
        assertEquals(0,new BigDecimal("1000").compareTo(response.summary().minimum()));
        assertEquals(0,new BigDecimal("3000").compareTo(response.summary().maximum()));
        assertEquals(0,new BigDecimal("100").compareTo(response.summary().changeRate()));
        assertEquals(d.minusMonths(1),response.effectiveRanges().reference().startDate());
        q.setCursor(response.nextCursor());q.setTensionMetric("WINCH_TENSION");
        when(reader.archive(eq("W1"),eq("DISPLAY_ROPE1"),any(),any(),eq("DAY"))).thenReturn(new ArchiveMetricBo(List.of(),current,true));
        assertThrows(com.company.project.domain.exception.PageApiException.class,()->new ArchivePageQueries(lobby,access).query(q,null));
    }
}
