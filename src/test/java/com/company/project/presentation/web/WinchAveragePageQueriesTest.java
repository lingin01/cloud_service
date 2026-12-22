package com.company.project.presentation.web;

import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.exception.PageApiException;
import com.company.project.dto.page.PageRequests.WinchAverageQuery;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WinchAveragePageQueriesTest {
    private final PageAccess access = mock(PageAccess.class);
    private final HistoryReader history = mock(HistoryReader.class);
    private final WinchAverageQuery query = new WinchAverageQuery();

    WinchAveragePageQueriesTest() {
        var winch=new PageSystemBo.Winch("WJ-01","动力一号","axis",1,List.of());
        var system=new PageSystemBo("SYS","系统","source",List.of(winch),Set.of());
        var resolved=new PageAccess.Resolved(system,null);
        when(access.resolve("SYS","req","device:read",null)).thenReturn(resolved);
        when(access.winch(system,"WJ-01")).thenReturn(winch);
        when(access.history(resolved)).thenReturn(history);
        query.setSystemCode("SYS"); query.setWinchCode("WJ-01"); query.setSources("ROPE1"); query.setComparisonView("DAY");
    }

    @Test void dayViewUsesOneBatchOfDaysAndOmitsMissingCurves() {
        when(history.displayAverages(eq("axis"),anyList(),eq(Set.of("ROPE1")))).thenAnswer(call -> {
            var windows=call.<List<AverageWindow>>getArgument(1);
            assertEquals(windows.size(),new java.util.HashSet<>(windows).size());
            assertEquals(3,windows.size());
            assertTrue(windows.get(2).byDay());
            var window=windows.get(0);
            assertEquals("DAY",window.periodType());
            assertEquals(java.time.LocalDate.now(ZoneId.of("Asia/Shanghai")),window.startDate());
            var start=window.startDate().atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
            var point=new Height("sys","axis","ROPE1","DAY",start,new BigDecimal("1.5"),
                    new Measure(new BigDecimal("820"),1,null,null,null,null,null,null),null,1);
            return java.util.Map.of(window,new SavedAverage(List.of(point),Instant.now(),1,1,null));
        });
        var response=new WinchAveragePageQueries(access).query(query,null,"req");
        assertEquals(List.of("TODAY"),response.periods().stream().map(p->p.id()).toList());
        assertEquals(0,new BigDecimal("0.82").compareTo(response.periods().get(0).series().get(0).points().get(0).valueT()));
    }

    @Test void dayComparisonReadsThreePublishedWindowsAndNeverRequestsEveryDayOfLastMonth() {
        var today=java.time.LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var first=today.withDayOfMonth(1).minusMonths(1);
        when(history.displayAverages(eq("axis"),anyList(),eq(Set.of("ROPE1")))).thenAnswer(call -> {
            var windows=call.<List<AverageWindow>>getArgument(1);
            assertEquals(List.of(new AverageWindow("DAY",today),new AverageWindow("DAY",today.minusDays(1)),
                    new AverageWindow("MONTH",first,true)),windows);
            var result=new LinkedHashMap<AverageWindow,SavedAverage>();
            for (var window:windows) {
                var start=window.startDate().atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
                var force=new Measure(BigDecimal.valueOf(window.byDay()?400:100),2,null,null,start,start,null,null);
                var speed=new Measure(BigDecimal.valueOf(100),1,null,null,start,start,null,null);
                var height=new Height("sys","axis","ROPE1",window.periodType(),start,new BigDecimal("1.5"),force,speed,4);
                result.put(window,new SavedAverage(List.of(height),start.plusSeconds(1),1,1,null));
            }
            return result;
        });
        var response=new WinchAveragePageQueries(access).query(query,null,"req");
        assertEquals(List.of("TODAY","YESTERDAY","PREVIOUS_MONTH_DAILY"),
                response.periods().stream().map(p->p.id()).toList());
        var period=response.periods().get(2);
        assertEquals(first,period.startDate());
        var points=period.series().get(0).points();
        assertEquals(1,points.size());
        var expected=BigDecimal.valueOf(200);
        assertEquals(0,expected.compareTo(points.get(0).valueKg()));
        assertEquals(0,BigDecimal.valueOf(100).compareTo(points.get(0).avgSpeedMPerMin()));
    }

    @Test void confirmedEmptyAndUnresolvedResultsUseDifferentResponses() {
        when(history.displayAverages(eq("axis"),anyList(),eq(Set.of("ROPE1")))).thenAnswer(call -> {
            var result=new LinkedHashMap<AverageWindow,SavedAverage>();
            for (AverageWindow window:call.<List<AverageWindow>>getArgument(1)) result.put(window,new SavedAverage(List.of(),null,0,0,null));
            return result;
        });
        var service=new WinchAveragePageQueries(access);
        assertTrue(service.query(query,null,"req").periods().isEmpty());
        when(history.displayAverages(eq("axis"),anyList(),eq(Set.of("ROPE1")))).thenReturn(java.util.Map.of());
        var unavailable=assertThrows(PageApiException.class,()->service.query(query,null,"req"));
        assertEquals("AVERAGE_COMPARISON_UNAVAILABLE",unavailable.errorCode());
    }
}
