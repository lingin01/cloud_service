package com.company.project.presentation.web;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.RunDetailQuery;
import com.company.project.dto.page.PageRequests.RunListQuery;
import com.company.project.dto.page.PageRequests.WinchTrendQuery;
import com.company.project.service.CleaningLobbyService;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;import java.time.Instant;import java.time.LocalDate;import java.time.ZoneId;import java.util.*;
import static org.junit.jupiter.api.Assertions.*;import static org.mockito.Mockito.*;import static org.mockito.ArgumentMatchers.*;

class RuntimeObservationReadbackTest {
    @Test void onlyExplicitTopDownArchivesFlagTheHistoricalStartBoundary() {
        var at = Instant.parse("2026-12-01T01:05:07.314Z");
        var pages = new HistoryPageQueries(mock(CleaningLobbyService.class),mock(PageAccess.class));
        for (var config : List.<Map<String,Object>>of(Map.of("startingEnd","TOP","firstDirection","DOWN"),
                Map.of("startingEnd","TOP"),Map.of("firstDirection","DOWN"),Map.of("startingEnd","BOTTOM","firstDirection","UP"),Map.of())) {
            var run = new Run("RUN-TEST","plc",at,at.plusSeconds(5),at.plusSeconds(5),"ENDED","NORMAL_COMPLETED",
                    "TRAVEL_COMPLETED",false,false,2,Map.of(),Map.of(),Set.of(),config);
            var entry = pages.entry(run);
            assertEquals(at,entry.startedAt());
            boolean topDown = "TOP".equals(config.get("startingEnd")) && "DOWN".equals(config.get("firstDirection"));
            assertEquals(topDown ? "旧记录从顶部下行计时" : "PLC自动运行",entry.startMethodText());
        }
    }

    @Test void annualCurveUsesOnlyTheSelectedSourcesContributingDates() {
        var lobby=mock(CleaningLobbyService.class);var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        var winch=new PageSystemBo.Winch("WJ1","动力1","W1",1,List.of());
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(access.winch(system,"WJ1")).thenReturn(winch);
        when(lobby.history(context)).thenReturn(reader);
        var start=Instant.parse("2025-12-31T16:00:00Z");
        var end=Instant.parse("2026-12-31T16:00:00Z");
        var first=Instant.parse("2026-11-03T16:30:00Z");
        var last=Instant.parse("2026-11-04T16:30:00Z");
        var ropeAt=Instant.parse("2026-11-02T16:30:00Z");
        var servo=new Measure(new BigDecimal("-220"),2,new BigDecimal("-120"),new BigDecimal("-100"),last,first,null,null);
        var rope=new Measure(BigDecimal.TEN,1,BigDecimal.TEN,BigDecimal.TEN,ropeAt,ropeAt,null,null);
        var annual=new RunHistoryBo.Period("SYS","SYS","YEAR",start,end,2,2,0,0,0,Map.of(),1,last,0);
        when(reader.periodTrend("YEAR",start,"W1")).thenReturn(new PeriodTrend(annual,List.of(
                new Height("SYS","W1","SERVO","YEAR",start,BigDecimal.ONE,servo,null,2),
                new Height("SYS","W1","ROPE1","YEAR",start,BigDecimal.ONE,rope,null,1)),List.of(),last,false));
        var query=new WinchTrendQuery();query.setSystemCode("SYS");query.setWinchCode("WJ1");query.setComparisonView("YEAR");
        query.setPeriodStartDate(LocalDate.of(2026,11,5));
        var trend=new HistoryPageQueries(lobby,access).trend(query,null);
        assertEquals("2026-11-03 至 2026-11-05",trend.units().get(0).rangeLabel());
        var servoCurve=trend.series().stream().filter(s->"SERVO".equals(s.sourceRole())).findFirst().orElseThrow();
        assertEquals("2026-11-04 至 2026-11-05",servoCurve.rangeLabel());
        assertEquals(0,new BigDecimal("110").compareTo(servoCurve.points().get(0).value()));
        assertEquals(start,trend.units().get(0).startAt());
    }

    @Test void todayReadsCommittedSummaryAndDistinguishesPendingFromEmpty() {
        var lobby=mock(CleaningLobbyService.class);var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        var winch=new PageSystemBo.Winch("WJ1","动力1","W1",1,List.of());
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(access.winch(system,"WJ1")).thenReturn(winch);
        when(lobby.history(context)).thenReturn(reader);
        var zone=ZoneId.of("Asia/Shanghai");
        var today=LocalDate.now(zone);
        var start=today.atStartOfDay(zone).toInstant();
        var end=today.plusDays(1).atStartOfDay(zone).toInstant();
        var period=new RunHistoryBo.Period("SYS","SYS","DAY",start,end,3,1,0,1,1,Map.of(),0,start,0);
        var measure=new Measure(new BigDecimal("220"),2,new BigDecimal("100"),new BigDecimal("120"),null,null,null,null);
        var height=new Height("SYS","W1","ROPE1","DAY",start,new BigDecimal("1.5"),measure,null,2);
        var through=start.plusSeconds(600);
        var total=new Height("SYS","W1","ROPE_TOTAL","DAY",start,new BigDecimal("1.5"),measure,null,2);
        var wholeSystem=new Height("SYS","SYS","ROPE_TOTAL","DAY",start,new BigDecimal("1.5"),measure,null,2);
        when(reader.periodTrend("DAY",start,"W1")).thenReturn(
                new PeriodTrend(period,List.of(height,total),List.of(wholeSystem),through,true),
                new PeriodTrend(null,List.of(),List.of(),null,true),
                new PeriodTrend(period,List.of(),List.of(),through,false));
        var query=new WinchTrendQuery();query.setSystemCode("SYS");query.setWinchCode("WJ1");query.setComparisonView("DAY");
        query.setPeriodStartDate(today);
        query.setSources("ROPE_TOTAL");
        var pages=new HistoryPageQueries(lobby,access);
        var trend=pages.trend(query,null);
        assertFalse(trend.units().get(0).empty());
        assertEquals(1,trend.units().get(0).counts().completed());
        assertEquals(0,new BigDecimal("110").compareTo(trend.series().get(0).points().get(0).value()));
        assertEquals(2L,trend.series().get(0).points().get(0).contributingRuns());
        assertEquals(List.of("ROPE_TOTAL"),trend.series().stream().map(s1->s1.sourceRole()).toList());
        assertTrue(trend.units().get(0).statisticsPending());
        assertEquals(through,trend.units().get(0).dataThrough());
        assertEquals("STATISTICS_PENDING",pages.trend(query,null).units().get(0).emptyReason());
        assertEquals("NO_VALID_UPWARD_DATA",pages.trend(query,null).units().get(0).emptyReason());
        verify(reader,never()).periods(anyString(),any(),any(),isNull());
        verify(reader,never()).heights(anyString(),any(),any());
        query.setPeriodStartDate(today.minusDays(1));
        var yesterday=today.minusDays(1).atStartOfDay(zone).toInstant();
        when(reader.periodTrend("DAY",yesterday,"W1")).thenReturn(new PeriodTrend(null,List.of(),List.of(),null,false));
        assertEquals("NO_VALID_UPWARD_DATA",pages.trend(query,null).units().get(0).emptyReason());
        verify(reader).periodTrend("DAY",yesterday,"W1");
    }

    @Test void controllerReturns202OnlyWithoutAUsableCommittedVersion() {
        var presentation=mock(CommandCenterPresentation.class);
        var query=new WinchTrendQuery();
        var controller=new com.company.project.controller.CommandCenterController(presentation,null,null,null);
        var pending=com.company.project.vo.page.PageResponses.ChartUnit.builder().empty(true)
                .statisticsPending(true).emptyReason("STATISTICS_PENDING").build();
        var available=com.company.project.vo.page.PageResponses.ChartUnit.builder().statisticsPending(true).build();
        when(presentation.winchTrend(query,null)).thenReturn(
                com.company.project.vo.page.PageResponses.WinchTrendResponse.builder().units(List.of(pending)).build(),
                com.company.project.vo.page.PageResponses.WinchTrendResponse.builder().units(List.of(available)).build());
        var waiting=controller.winchTrend(query,null);
        assertEquals(202,waiting.getStatusCode().value());
        assertEquals("5",waiting.getHeaders().getFirst("Retry-After"));
        assertEquals(200,waiting.getBody().getCode());
        assertEquals(200,controller.winchTrend(query,null).getStatusCode().value());
    }

    @Test void absentUpSelectionsStillExposeActualHistoryAndNeverClaimAnUpwardCurve() {
        var lobby=mock(CleaningLobbyService.class);var access=mock(PageAccess.class);var reader=mock(HistoryReader.class);
        var winch=new PageSystemBo.Winch("WJ1","动力1","W1",1,List.of(new PageSystemBo.Sensor("P1","钢绳1-1","S1","R1",1),new PageSystemBo.Sensor("P2","钢绳1-2","S2","R2",2)));
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));when(lobby.history(context)).thenReturn(reader);
        var time=Instant.parse("2026-11-01T02:00:00Z");
        var run=new Run("RUN-TEST","plc",time,time.plusSeconds(3),time.plusSeconds(3),"ENDED","ABNORMAL_ENDED","PLC_DISCONNECTED",false,false,3,Map.of(),Map.of(),Set.of(),Map.of());
        var sample=new TelemetrySample("plc",1,time,List.of(new TelemetrySample.RopeSample("R1","S1","W1",BigDecimal.TEN,true,BigDecimal.TEN,BigDecimal.TEN),new TelemetrySample.RopeSample("R2","S2","W1",BigDecimal.ONE,true,BigDecimal.ONE,BigDecimal.ONE)),
                List.of(new TelemetrySample.WinchSample("W1",BigDecimal.ONE,BigDecimal.ZERO,new BigDecimal("5.5"),true,true,"",new BigDecimal("80"),true,true,true,"RUNNING","UP",2)),null,null,null,null,null,BigDecimal.ONE,true,2,1,null);
        var frame=new SavedFrame("FRAME-1",run.recordCode(),1,time,Map.of(),null,sample);
        when(reader.run(run.recordCode())).thenReturn(Optional.of(run));when(reader.upwardFrames(eq(run.recordCode()),eq(0),anyInt(),eq(1))).thenReturn(List.of(frame));
        when(reader.events(any(),any(),eq(true),isNull(),eq(run.recordCode()),eq(0),eq(101))).thenReturn(new Page<>(List.of(),0));
        var query=new RunDetailQuery();query.setSystemCode("SYS");query.setRecordCode(run.recordCode());
        var pages=new HistoryPageQueries(lobby,access);
        query.setGroupNos("1");query.setSources("ROPE1");
        var overview=pages.detail(query,null);
        assertTrue(overview.sensors().get(0).empty());
        assertEquals("SAVED_HEIGHT_WINDOW_REPRESENTATIVES",overview.aggregation().method());
        verify(reader,never()).frames(anyString(),anyInt(),anyInt());

        var node1=new SavedFrame("FRAME-2",run.recordCode(),2,time.plusSeconds(1),
                Map.of(1,new Selection(new BigDecimal("1.0"),true,"UP/1",0)),null,sample);
        var duplicate=new SavedFrame("FRAME-3",run.recordCode(),3,time.plusSeconds(2),
                Map.of(1,new Selection(new BigDecimal("1.00"),true,"UP/2",0)),null,sample);
        var node2=new SavedFrame("FRAME-4",run.recordCode(),4,time.plusSeconds(3),
                Map.of(1,new Selection(new BigDecimal("1.5"),true,"UP/2",0)),null,sample);
        when(reader.selectedFrames(run.recordCode(),0,500,1)).thenReturn(List.of(node1,duplicate,node2));
        overview=pages.detail(query,null);
        assertTrue(overview.complete());
        assertEquals(1,overview.sensors().size());assertTrue(overview.servos().isEmpty());assertTrue(overview.systemTotals().isEmpty());
        assertEquals(List.of(new BigDecimal("1.0"),new BigDecimal("1.5")),overview.sensors().get(0).points().stream().map(p->p.height()).toList());
        assertEquals("FRAME-2",overview.sensors().get(0).points().get(0).sampleKey());

        query.setResolution("RAW");var detail=pages.detail(query,null);
        assertFalse(detail.sensors().get(0).empty());assertEquals(BigDecimal.TEN,detail.sensors().get(0).points().get(0).value());
        assertEquals("UP",detail.sensors().get(0).points().get(0).direction());assertEquals("PRODUCTION_UP",detail.sensors().get(0).segments().get(0).motionRole());
        assertEquals("SAVED_RUNTIME_OBSERVATIONS",detail.aggregation().method());
        assertNull(detail.entry().runResult());
        assertEquals("中断待核对",detail.entry().runResultText());
        assertTrue(detail.entry().hasDataGap());
        assertFalse(detail.entry().boundaryConfirmed());
        clearInvocations(reader);
        when(reader.runHeaders(any(),any(),isNull(),eq(0),eq(6))).thenReturn(new Page<>(List.of(run),1));
        var trendQuery=new WinchTrendQuery();trendQuery.setSystemCode("SYS");trendQuery.setWinchCode("WJ1");trendQuery.setComparisonView("COUNT");
        when(access.winch(system,"WJ1")).thenReturn(winch);
        trendQuery.setMetadataOnly(true);
        var headers=pages.trend(trendQuery,null);
        assertEquals(run.recordCode(),headers.units().get(0).recordCode());
        assertTrue(headers.series().isEmpty());
        verify(reader,never()).selectedFrames(anyString(),anyInt(),anyInt(),anyInt());
        verify(reader,never()).frames(anyString(),anyInt(),anyInt());

        trendQuery.setMetadataOnly(false);trendQuery.setSources("ROPE1");trendQuery.setRecordCode(run.recordCode());
        when(reader.runHeaders(any(),any(),eq(run.recordCode()),eq(0),eq(6))).thenReturn(new Page<>(List.of(run),1));
        var trend=pages.trend(trendQuery,null);
        assertEquals(1,trend.series().size());
        assertEquals(List.of(new BigDecimal("1.0"),new BigDecimal("1.5")),trend.series().get(0).points().stream().map(p->p.height()).toList());
        when(reader.selectedFrames(run.recordCode(),0,500,1)).thenReturn(List.of());
        assertTrue(pages.trend(trendQuery,null).series().get(0).points().isEmpty());
        verify(reader,never()).frames(anyString(),anyInt(),anyInt());
        verify(reader,never()).systemRunHeights(any(Run.class),any(),any());

        trendQuery.setResolution("RAW");
        trend=pages.trend(trendQuery,null);
        assertEquals("SAVED_RUNTIME_OBSERVATIONS",trend.aggregation().method());
        assertEquals(BigDecimal.TEN,trend.series().get(0).points().get(0).value());
        assertEquals("UP",trend.series().get(0).points().get(0).direction());

        var compact=new Run(run.recordCode(),run.deviceId(),run.startedAt(),run.endedAt(),run.observedThrough(),
                run.state(),run.result(),run.endReason(),false,false,run.lastSequence(),Map.of(),Map.of(),Set.of(),
                Map.of("historySamplePolicy",RunHistoryBo.REPRESENTATIVE_STORAGE));
        when(reader.run(run.recordCode())).thenReturn(Optional.of(compact));
        var rope1=new SavedFrame("ONLY-ROPE1",run.recordCode(),2,time,Map.of(1,
                new Selection(BigDecimal.ONE,true,"UP/1",224,Set.of("ROPE1"),Map.of(),Map.of())),null,sample);
        var rope2=new SavedFrame("ONLY-ROPE2",run.recordCode(),3,time,Map.of(1,
                new Selection(BigDecimal.ONE,true,"UP/1",224,Set.of("ROPE2"),Map.of(),Map.of())),null,sample);
        when(reader.selectedFrames(eq(run.recordCode()),eq(0),anyInt(),eq(1))).thenReturn(List.of(rope1,rope2));
        var compactDetail=pages.detail(query,null);
        assertEquals("SAVED_HEIGHT_WINDOW_REPRESENTATIVES",compactDetail.aggregation().method());
        assertEquals(List.of("ONLY-ROPE1"),compactDetail.sensors().get(0).points().stream().map(p->p.sampleKey()).toList());
    }
    @Test void countOverviewBatchesOnlyVisibleModernRunsAndFallsBackForOlderHistory() {
        var reader=mock(HistoryReader.class);
        var lobby=mock(CleaningLobbyService.class);
        var access=mock(PageAccess.class);
        var winch=new PageSystemBo.Winch("WJ1","动力1","W1",1,List.of(
                new PageSystemBo.Sensor("P1","钢绳1-1","S1","R1",1),new PageSystemBo.Sensor("P2","钢绳1-2","S2","R2",2)));
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(access.winch(system,"WJ1")).thenReturn(winch);
        when(lobby.history(context)).thenReturn(reader);
        var time=Instant.parse("2026-11-29T01:00:00Z");
        var runs=List.of("A","B","OLD","NEXT").stream().map(code->new Run(code,"plc",time,time,time,
                "ENDED","NORMAL_COMPLETED",null,false,false,1,Map.of(),Map.of(),Set.of(),
                code.equals("OLD")?Map.of():Map.of("detailRuleVersion",RunHistoryBo.INDEPENDENT_DETAIL_RULE))).toList();
        when(reader.runHeaders(any(),any(),isNull(),eq(0),eq(4))).thenReturn(new Page<>(runs,4));
        var query=new WinchTrendQuery();
        query.setComparisonView("COUNT");query.setSystemCode("SYS");query.setWinchCode("WJ1");
        query.setUnitPageSize(3);query.setSources("SERVO");
        var pages=new HistoryPageQueries(lobby,access);
        query.setMetadataOnly(true);
        assertTrue(pages.trend(query,null).series().isEmpty());
        verify(reader,never()).overviewFrames(anyList(),anyInt(),anyBoolean());
        query.setMetadataOnly(false);
        when(reader.overviewFrames(List.of("A","B"),1,false)).thenReturn(Map.of("A",List.of(),"B",List.of()));
        var result=pages.trend(query,null);
        assertFalse(result.complete());
        assertEquals(List.of("A","B","OLD"),result.series().stream().map(s->s.unitId()).toList());
        verify(reader).overviewFrames(List.of("A","B"),1,false);
        verify(reader).selectedFrames("OLD",0,500,1);
        verify(reader,never()).selectedFrames(eq("A"),anyInt(),anyInt(),anyInt());
        verify(reader,never()).selectedFrames(eq("B"),anyInt(),anyInt(),anyInt());
        verify(reader,never()).selectedFrames(eq("NEXT"),anyInt(),anyInt(),anyInt());

        var detail=new RunDetailQuery();
        detail.setSystemCode("SYS");detail.setRecordCode("A");detail.setGroupNos("1");detail.setSources("SERVO");
        detail.setForceUnit("t");
        when(reader.run("A")).thenReturn(Optional.of(runs.get(0)));
        when(reader.events(any(),any(),eq(true),isNull(),eq("A"),eq(0),eq(101))).thenReturn(new Page<>(List.of(),0));
        when(reader.overviewFrames(List.of("A"),1,true)).thenReturn(Map.of("A",List.of()));
        assertTrue(pages.detail(detail,null).servos().get(0).empty());
        verify(reader,never()).storedForceFrames(anyString(),anyInt(),anyInt(),anyInt(),anyBoolean());
        when(reader.overviewFrames(List.of("A"),1,true)).thenReturn(Map.of());
        assertTrue(pages.detail(detail,null).servos().get(0).empty());
        verify(reader).storedForceFrames("A",0,500,1,false);

        clearInvocations(reader);
        detail.setComparisonOnly(true);
        when(reader.comparisonRun("A")).thenReturn(Optional.of(runs.get(0)));
        when(reader.comparisonPoints("A",1,4)).thenReturn(List.of(new RunHistoryBo.ComparisonPoint(
                "W1","motor","SERVO","sample",17,time,BigDecimal.ONE,new BigDecimal("1234.50"),BigDecimal.TEN,"up")));
        var comparison=pages.detail(detail,null);
        assertEquals(1,comparison.servos().get(0).points().size());
        assertEquals(new BigDecimal("1.23"),comparison.servos().get(0).points().get(0).value());
        assertTrue(comparison.servos().get(0).segments().isEmpty());
        verify(reader).comparisonRun("A");
        verify(reader).comparisonPoints("A",1,4);
        verifyNoMoreInteractions(reader);
        for (var channel:Map.of("ROPE1",1,"ROPE2",2,"ROPE1,SERVO",5,"ROPE2,ROPE1,SERVO",7).entrySet()) {
            clearInvocations(reader);
            detail.setSources(channel.getKey());
            var requested=List.of(channel.getKey().split(","));
            var rows=requested.stream().map(role->new RunHistoryBo.ComparisonPoint(
                    "W1",role.equals("SERVO")?"motor":role.equals("ROPE1")?"S1":"S2",role,"sample",17,time,
                    BigDecimal.ONE,new BigDecimal("1234.50"),BigDecimal.TEN,"up")).toList();
            when(reader.comparisonPoints("A",1,channel.getValue())).thenReturn(rows);
            var selected=pages.detail(detail,null);
            assertEquals(requested.size(),selected.sensors().size()+selected.servos().size());
            assertEquals(1,selected.loadedPointCount());
            assertEquals(requested.contains("SERVO")?1:0,selected.servos().size());
            for(var line:selected.sensors()) {
                assertTrue(requested.contains(line.sourceRole()));
                assertEquals(new BigDecimal("1.23"),line.points().get(0).value());
            }
            verify(reader).comparisonRun("A");
            verify(reader).comparisonPoints("A",1,channel.getValue());
            verifyNoMoreInteractions(reader);
        }
    }

    @Test void overviewRetainsActualChronologicalExtremaAndEndpointsWithinBudget() {
        var points=new ArrayList<com.company.project.vo.page.PageResponses.ChartPoint>();
        for(int i=0;i<100;i++)points.add(com.company.project.vo.page.PageResponses.ChartPoint.builder().sequence(""+i).value(BigDecimal.valueOf(i==30?900:i==70?-90:i)).height(BigDecimal.valueOf(i%27)).build());
        var reduced=HistoryPageQueries.overviewPoints(points,12);
        assertTrue(reduced.size()<=12);assertSame(points.get(0),reduced.get(0));assertSame(points.get(99),reduced.get(reduced.size()-1));
        assertTrue(reduced.contains(points.get(30)));assertTrue(reduced.contains(points.get(70)));
        for(int i=1;i<reduced.size();i++)assertTrue(Integer.parseInt(reduced.get(i-1).sequence())<Integer.parseInt(reduced.get(i).sequence()));
        assertEquals(100,points.size());
    }

    @Test void listKeepsRecordedAbnormalEndAndItsOriginalReason() {
        var lobby=mock(CleaningLobbyService.class);
        var access=mock(PageAccess.class);
        var reader=mock(HistoryReader.class);
        var system=new PageSystemBo("SYS","系统","plc",List.of(),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(lobby.history(context)).thenReturn(reader);
        var zone=ZoneId.of("Asia/Shanghai");
        var from=LocalDate.of(2026,11,10).atStartOfDay(zone);
        var start=from.plusHours(13).toInstant();
        var end=start.plusSeconds(60);
        var saved=new Run("RUN-RECORDED","plc",start,end,end,"ENDED","ABNORMAL_ENDED",
                "PLC_DISCONNECTED",false,true,4,Map.of(),Map.of(),Set.of(),Map.of());
        when(reader.historyRuns(from.toInstant(),from.plusDays(1).toInstant(),"ABNORMAL_ENDED","ENDED",false,0,10))
                .thenReturn(new Page<>(List.of(saved),1));
        var query=new RunListQuery();
        query.setSystemCode("SYS");
        query.setStartTime(from.toOffsetDateTime());
        query.setEndTime(from.plusDays(1).toOffsetDateTime());
        query.setRunResult("ABNORMAL_ENDED");
        var row=new HistoryPageQueries(lobby,access).list(query,null).entries().get(0);
        assertEquals("ENDED",row.state());
        assertEquals("ABNORMAL_ENDED",row.runResult());
        assertEquals("异常结束",row.runResultText());
        assertEquals(end,row.endedAt());
        assertEquals("PLC_DISCONNECTED",row.endReason());
        assertTrue(row.hasDataGap());
    }

    @Test void heightOverviewPagesUpwardRepresentativesEvenAtTheSavedStartHeight() {
        var lobby=mock(CleaningLobbyService.class);
        var access=mock(PageAccess.class);
        var reader=mock(HistoryReader.class);
        var winch=new PageSystemBo.Winch("WJ1","动力1","W1",1,List.of(
                new PageSystemBo.Sensor("P1","钢绳1-1","S1","R1",1)));
        var system=new PageSystemBo("SYS","系统","plc",List.of(winch),Set.of());
        var context=new CleaningOperationContext(null,"plc","user",Set.of("device:read"));
        when(access.resolve("SYS",null,"device:read",null)).thenReturn(new PageAccess.Resolved(system,context));
        when(lobby.history(context)).thenReturn(reader);
        var start=Instant.parse("2026-11-10T05:49:07Z");
        var reading=new StartReading(BigDecimal.valueOf(42),"S1","RUN-OLDER","OLDER",start.minusSeconds(15));
        var saved=new StartPoint(BigDecimal.ONE,BigDecimal.ZERO,Map.of("ROPE1","S1"),Map.of("ROPE1",reading));
        var run=new Run("RUN-CURRENT","plc",start,start.plusSeconds(10),start.plusSeconds(9),
                "ENDED","NORMAL_COMPLETED","TRAVEL_COMPLETED",false,false,4,Map.of(),Map.of(),Set.of(),
                Map.of(),Map.of(),List.of(),null,Map.of("W1",saved));
        when(reader.run(run.recordCode())).thenReturn(Optional.of(run));
        when(reader.events(any(),any(),eq(true),isNull(),eq(run.recordCode()),eq(0),eq(101))).thenReturn(new Page<>(List.of(),0));
        var current=meterFrame(run.recordCode(),"CURRENT",4,start.plusSeconds(5),"1.5",BigDecimal.TEN,Set.of("ROPE1"));
        var low=meterFrame(run.recordCode(),"LOW",3,start.plusSeconds(2),"1",BigDecimal.ONE,Set.of("ROPE1"));
        var observation=new SavedFrame("STATIONARY",run.recordCode(),2,start,
                Map.of(1,new Selection(BigDecimal.ONE,true,"BOTTOM",2|128,Set.of("ROPE1"),Map.of(),Map.of())),null,low.sample());
        when(reader.selectedFrames(run.recordCode(),0,500,1)).thenReturn(List.of(observation,low,current));
        var query=new RunDetailQuery();
        query.setSystemCode("SYS");query.setRecordCode(run.recordCode());query.setGroupNos("1");query.setSources("ROPE1");
        query.setMaxPointsPerSeries(1);
        var pages=new HistoryPageQueries(lobby,access);
        var first=pages.detail(query,null);
        var firstPoint=first.sensors().get(0).points().get(0);
        assertEquals("LOW",firstPoint.sampleKey());
        assertEquals(BigDecimal.ONE,firstPoint.height());
        assertEquals("PRODUCTION_UP",firstPoint.motionRole());
        assertEquals(1,first.loadedPointCount());
        assertFalse(first.complete());
        query.setCursor(first.nextCursor());
        var next=pages.detail(query,null);
        assertTrue(next.complete());
        assertEquals(List.of("CURRENT"),next.sensors().get(0).points().stream().map(p->p.sampleKey()).toList());
        query.setCursor(null);
        query.setResolution("RAW");
        when(reader.upwardFrames(run.recordCode(),0,2,1)).thenReturn(List.of(current));
        assertEquals("CURRENT",pages.detail(query,null).sensors().get(0).points().get(0).sampleKey());
        query.setResolution("OVERVIEW");
        var legacy=new Run(run.recordCode(),"plc",start,start.plusSeconds(10),start.plusSeconds(9),
                "ENDED","ABNORMAL_ENDED","PLC_DISCONNECTED",false,true,4,Map.of(),Map.of(),Set.of(),Map.of());
        when(reader.run(run.recordCode())).thenReturn(Optional.of(legacy));
        when(reader.selectedFrames(run.recordCode(),0,500,1)).thenReturn(List.of(current));
        assertEquals("CURRENT",pages.detail(query,null).sensors().get(0).points().get(0).sampleKey());
    }

    private static SavedFrame meterFrame(String run,String key,long sequence,Instant at,String height,
                                         BigDecimal value,Set<String> sources) {
        var meters=new BigDecimal(height);
        var sample=new TelemetrySample("plc",sequence,at,
                List.of(new TelemetrySample.RopeSample("R1","S1","W1",value,true)),
                List.of(new TelemetrySample.WinchSample("W1",value,BigDecimal.ZERO,meters,true,true,"",
                        value,true,true,true,"RUNNING","UP",1)),null,null,null,null,null,meters,true,1,1,null);
        return new SavedFrame(key,run,sequence,at,Map.of(1,new Selection(meters,true,"UP/1",224,sources,Map.of(),Map.of())),null,sample);
    }
}
