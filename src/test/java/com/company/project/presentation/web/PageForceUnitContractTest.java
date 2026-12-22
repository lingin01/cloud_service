package com.company.project.presentation.web;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.param.cleaning.CleaningOperationContext;
import com.company.project.dto.page.PageRequests.*;
import com.company.project.service.CleaningLobbyService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 公斤读取契约：原精度、四机身份、历史来源和吨阈值写入分别核对。 */
class PageForceUnitContractTest {
    private static final Instant TIME = Instant.parse("2026-10-27T01:00:00Z");
    private final CleaningLobbyService lobby = mock(CleaningLobbyService.class);
    private final PageAccess access = mock(PageAccess.class);
    private final HistoryReader reader = mock(HistoryReader.class);
    private final PageSnapshotConverter converter = new PageSnapshotConverter();
    private final CleaningOperationContext context = new CleaningOperationContext(null, "plc", "alice", Set.of("device:read", "device:write"));
    private final PageSystemBo system;
    private final TelemetrySample sample;
    private final CommandCenterPresentation pages;

    PageForceUnitContractTest() {
        List<PageSystemBo.Winch> configured = new ArrayList<>();
        List<TelemetrySample.WinchSample> winches = new ArrayList<>();
        List<TelemetrySample.RopeSample> ropes = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            var a = n("910.25").add(BigDecimal.valueOf((i - 1) * 100L));
            var b = a.add(n("0.01"));
            configured.add(new PageSystemBo.Winch("WINCH-" + i, "动力" + i, "W" + i, i, List.of(
                    new PageSystemBo.Sensor("S" + i + "A", "左索", "sensor" + i + "A", "rope" + i + "A", 1),
                    new PageSystemBo.Sensor("S" + i + "B", "右索", "sensor" + i + "B", "rope" + i + "B", 2))));
            winches.add(new TelemetrySample.WinchSample("W" + i, n("12.34").add(BigDecimal.valueOf((i - 1) * 10L)),
                    n("9.87"), a.add(b).divide(BigDecimal.valueOf(2)), true, true, "", n("1234.5678"),
                    true, true, true, "RUNNING", "UP", 2, n("1234.5678"), n("1234.5678")));
            ropes.add(new TelemetrySample.RopeSample("rope" + i + "A", "sensor" + i + "A", "W" + i, a, true, a, a, TIME));
            ropes.add(new TelemetrySample.RopeSample("rope" + i + "B", "sensor" + i + "B", "W" + i, b, true, b, b, TIME));
        }
        // 来源顺序与页面顺序不同，必须按身份关联。
        Collections.reverse(winches);
        Collections.reverse(ropes);
        system = new PageSystemBo("SYS", "现场系统", "plc", configured, Set.of("alice"));
        sample = new TelemetrySample("plc", 10, TIME, ropes, winches, n("1060.255"), n("9.87"), n("27.34"), n("30"),
                new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING, true, true, false, "", "UP", "D201"),
                null, false, 8, 4, null, "capture-1").withForcePolicy(OperationMode.AUTO,OperationMode.AUTO,TIME,null);
        var resolved = new PageAccess.Resolved(system, context);
        when(access.resolve(eq("SYS"), nullable(String.class), anyString(), isNull())).thenReturn(resolved);
        for (var winch : configured) when(access.winch(system, winch.winchCode())).thenReturn(winch);
        when(lobby.queryRealtime(context)).thenReturn(Optional.of(sample));
        when(lobby.history(context)).thenReturn(reader);
        when(access.history(resolved)).thenReturn(reader);
        pages = new CommandCenterPresentation(lobby, access, converter);
    }

    @Test void homeReturnsFourOwnHeightsAndEightKgValuesWithoutDisplayRounding() throws Exception {
        var home = pages.homeSnapshot("SYS", null);
        assertEquals(4, home.winches().size());
        assertEquals(8, home.sensors().size());
        assertEquals("kg",home.forceUnit());
        assertEquals("kg",home.winches().get(0).forceUnit());
        number("8482.04", home.totalTension());
        number("1060.255", home.averageTension());
        number("12.34", home.systemCurrentHeight());
        for (int i = 1; i <= 4; i++) {
            var winch = home.winches().get(i - 1);
            assertEquals("WINCH-" + i, winch.winchCode());
            number(n("12.34").add(BigDecimal.valueOf((i - 1) * 10L)).toPlainString(), winch.currentHeight());
            number("9.87", winch.speed());
            number("1234.5678", winch.torqueForce());
            var first = home.sensors().get((i - 1) * 2);
            var second = home.sensors().get((i - 1) * 2 + 1);
            assertEquals(winch.winchCode(), first.winchCode());
            assertEquals(winch.winchCode(), second.winchCode());
            number("0.01", second.pressure().subtract(first.pressure()));
            assertEquals("kg", first.unit());
            number(first.pressure().add(second.pressure()).toPlainString(), winch.totalTension());
        }
        var json = new ObjectMapper().findAndRegisterModules().valueToTree(home);
        number("910.25", json.path("sensors").get(0).path("pressure").decimalValue());
        number("12.34", json.path("winches").get(0).path("currentHeight").decimalValue());
    }

    @Test void emptyRecordedHistoryReturnsRealZeroCountersAndAutomaticMode() {
        var applied=new CleaningSettingsBo(java.time.LocalTime.of(8,30),1800L,n("6"));
        when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(1,applied,1L,applied,"APPLIED",""));
        when(reader.runtimeSummary(eq("W1"),any(),any())).thenReturn(new DeviceRuntimeSummaryBo(0,0));
        var q=new WinchQuery();q.setSystemCode("SYS");q.setWinchCode("WINCH-1");
        var detail=pages.winchDetail(q,null);
        assertEquals("AUTO",detail.currentMode());assertEquals(0L,detail.todayCompletedCount());
        assertEquals(0,detail.runningHours().signum());number("6",detail.setSpeedMPerMinute());
        assertEquals("READY",detail.statisticsState());
    }
    @Test void emptyParameterStoreCanBeReadWithoutClaimingDefaultsAreAlreadyApplied() {
        when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(0,null,null,null,"NOT_READY",""));
        var parameters=pages.parameterSettings("SYS",null);
        assertNull(parameters.savedVersion());assertNull(parameters.savedSettings());
        assertNull(parameters.appliedSettings());assertNull(parameters.speedMPerMinute());
    }

    @Test void cumulativeDeviceHoursDoNotDependOnTodaysPeriodCache() {
        when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(0,null,null,null,"NOT_READY",""));
        when(reader.runtimeSummary(eq("W1"),any(),any())).thenReturn(new DeviceRuntimeSummaryBo(3,9_000_000));
        var q=new WinchQuery();q.setSystemCode("SYS");q.setWinchCode("WINCH-1");
        var detail=pages.winchDetail(q,null);assertEquals(3L,detail.todayCompletedCount());number("2.5",detail.runningHours());
    }

    @Test void missingThirdAndFourthEncodersKeepAllEightCurrentForcesAndAdvanceTheTotal() {
        var axes = sample.winches().stream().map(w -> Set.of("W3","W4").contains(w.winchId())
                ? new TelemetrySample.WinchSample(w.winchId(),null,null,null,true,false,"",null,false,false,false,"RUNNING","UP",2)
                : w).toList();
        for (int kg : List.of(100,101)) {
            var force = BigDecimal.valueOf(kg);
            var ropes = sample.ropes().stream().map(r -> new TelemetrySample.RopeSample(
                    r.ropeId(),r.sensorId(),r.winchId(),force,true,force,force,TIME)).toList();
            var page = converter.home(system,Optional.of(sample.withForceReadings(ropes,axes)));
            assertEquals(8,page.sensors().size());
            assertTrue(page.sensors().stream().allMatch(s -> "GOOD".equals(s.quality()) && TIME.equals(s.observedAt()) && force.equals(s.pressure())));
            assertEquals(force.multiply(BigDecimal.valueOf(8)),page.totalTension());
            assertTrue(page.winches().stream().filter(w -> w.groupNo()>=3)
                    .allMatch(w -> n("12.34").equals(w.currentHeight()) && "REFERENCE_W1".equals(w.heightQuality())));
            assertTrue(axes.stream().filter(w->!w.heightValid()).allMatch(w->w.heightMeters()==null));
            var restored=converter.home(system,Optional.of(sample));
            for(int index=2;index<4;index++) {
                var card=restored.winches().get(index);
                assertEquals("GOOD",card.heightQuality());
                number(n("12.34").add(BigDecimal.TEN.multiply(BigDecimal.valueOf(index))).toPlainString(),card.currentHeight());
            }
            assertEquals("GOOD",page.systemHeightQuality());
            number("12.34",page.systemCurrentHeight());
        }
    }

    @Test void invalidReadingsRemainNullAndValidZerosSurvive() {
        var invalid = new TelemetrySample.WinchSample("W1", n("12.34"), n("9.87"), null, true, false, "",
                n("1234.5678"), false, false, false, "STANDBY", "STOP", 0);
        var zero = new TelemetrySample.WinchSample("W2", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, true, false, "",
                BigDecimal.ZERO, true, true, true, "STANDBY", "STOP", 2,BigDecimal.ZERO,BigDecimal.ZERO);
        var source = new TelemetrySample("plc", 11, TIME,
                List.of(new TelemetrySample.RopeSample("rope1A", "sensor1A", "W1", n("910.25"), false),
                        new TelemetrySample.RopeSample("rope2A", "sensor2A", "W2", BigDecimal.ZERO, true, BigDecimal.ZERO, BigDecimal.ZERO, TIME)),
                List.of(invalid, zero), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                sample.status(), null, false, 1, 1, null);
        var home = converter.home(system, Optional.of(source));
        assertFalse(invalid.heightValid());
        number("0",home.winches().get(0).currentHeight());
        assertEquals("REFERENCE_W2",home.winches().get(0).heightQuality());
        assertEquals("GOOD",home.winches().get(1).heightQuality());
        assertNull(home.winches().get(0).torqueForce());
        assertEquals("NO_MEASUREMENT",home.winches().get(0).speedQuality());
        assertEquals("NO_MEASUREMENT",home.sensors().get(0).quality());
        assertEquals("GOOD",home.sensors().get(2).quality());
        var actual=converter.detailSnapshot(system,Optional.of(source));
        assertNull(actual.winches().get(0).speed());
        assertNull(actual.sensors().get(0).pressure());
        number("0", home.winches().get(1).currentHeight());
        number("0", home.winches().get(1).torqueForce());
        number("0", home.sensors().get(2).pressure());
        assertEquals(1,home.sensors().stream().filter(s->"GOOD".equals(s.quality())).count());
        number("0",home.totalTension());
    }

    @Test void overviewOmitsStationaryStartAndKeepsUpwardBoundaryRepresentatives() {
        var start = new StartPoint(n("1.20"), BigDecimal.ZERO, Map.of("SERVO","W1"),
                Map.of("SERVO",new StartReading(n("350"),"W1","RUN-EDGE","bottom",TIME)));
        var run = new Run("RUN-EDGE","plc",TIME,TIME.plusSeconds(100),TIME.plusSeconds(100),"ENDED",
                "NORMAL_COMPLETED","TRAVEL_COMPLETED",false,false,100,Map.of(),Map.of(),Set.of(),
                Map.of("heightMin",n("1.20"),"heightMax",n("27.20")),Map.of(),List.of(),"edge",Map.of("W1",start));
        var frames = List.of("1.20","1.5","12.34","27.0","27.20").stream().map(h -> new SavedFrame("at-"+h,
                run.recordCode(),10,TIME,Map.of(1,new Selection(n(h),true,"up",128,Set.of("SERVO"),Map.of(),Map.of())),null,sample)).toList();
        when(reader.run("RUN-EDGE")).thenReturn(Optional.of(run));
        when(reader.selectedFrames("RUN-EDGE",0,500,1)).thenReturn(frames);
        when(reader.events(any(),any(),eq(true),isNull(),eq("RUN-EDGE"),eq(0),eq(101))).thenReturn(new Page<>(List.of(),0));
        var q=new RunDetailQuery();
        q.setSystemCode("SYS"); q.setRecordCode("RUN-EDGE"); q.setGroupNos("1"); q.setSources("SERVO");
        q.setResolution("OVERVIEW");
        var points=pages.historyDetail(q,null).servos().get(0).points();
        assertEquals("at-1.20",points.get(0).sampleKey());
        assertEquals(List.of("1.20","1.50","27.00","27.20"),
                points.stream().map(p->p.height().setScale(2).toPlainString()).toList());
    }

    @Test void historyDetailPointAndCountTrendKeepKgForEveryForceSource() {
        var measure = new Measure(n("1820.51"), 2, n("910.25"), n("910.26"), TIME, TIME, n("12.34"), n("12.35"));
        var run = new Run("RUN-1", "plc", TIME, TIME.plusSeconds(10), TIME.plusSeconds(10), "ENDED",
                "NORMAL_COMPLETED", "M106_ENDED", false, false, 10, Map.of("SYSTEM/DISPLAY_ROPE_TOTAL", measure), Map.of(), Set.of(), Map.of());
        var frame = new SavedFrame("FRAME-1", "RUN-1", 10, TIME, Map.of(1, new Selection(n("12.5"), true, "segment-1", 1)), null, sample);
        var heights = List.of(new Height("SYS", "W1", "ROPE1", "DAY", TIME, n("12.5"), measure, null, 1));
        when(reader.run("RUN-1")).thenReturn(Optional.of(run));
        when(reader.upwardFrames(eq("RUN-1"), eq(0), anyInt(), anyInt())).thenReturn(List.of(frame));
        when(reader.upwardFrame("RUN-1", "FRAME-1")).thenReturn(Optional.of(frame));
        when(reader.runHeights("RUN-1", "W1")).thenReturn(heights);
        var systemHeights = List.of(new Height("SYS", "SYS", "ROPE_TOTAL", "DAY", TIME, n("12.5"), measure, null, 1));
        when(reader.systemRunHeights(run,null,null)).thenReturn(systemHeights);
        when(reader.events(any(), any(), eq(true), isNull(), eq("RUN-1"), eq(0), eq(101))).thenReturn(new Page<>(List.of(), 0));
        when(reader.runs(any(), any(), isNull(), eq(0), anyInt())).thenReturn(new Page<>(List.of(run), 1));
        var q = new RunDetailQuery(); q.setSystemCode("SYS"); q.setRecordCode("RUN-1"); q.setResolution("RAW");
        var detail = pages.historyDetail(q, null);
        number("910.26", detail.entry().maxTension());
        assertEquals("kg", detail.entry().unit());
        number("910.25", detail.sensors().get(0).points().get(0).value());
        assertEquals(1,detail.sensors().get(0).ropeNo());
        assertEquals(2,detail.sensors().get(1).ropeNo());
        assertEquals("ROPE1",detail.sensors().get(0).sourceRole());
        number("1234.5678", detail.servos().get(0).points().get(0).value());
        number("1820.51", detail.winchTotals().get(0).points().get(0).value());
        number("12.34", detail.sensors().get(0).points().get(0).actualHeight());
        number("9.87", detail.speeds().get(0).points().get(0).value());
        assertEquals("m/min", detail.speeds().get(0).unit());
        assertEquals("kg", detail.systemTotals().get(0).unit());
        number("910.255", detail.systemTotals().get(0).points().get(0).value());
        var point = new SamplePointQuery(); point.setSystemCode("SYS"); point.setRecordCode("RUN-1"); point.setSampleKey("FRAME-1");
        var sources = pages.historyPoint(point, null).winchReadings().get(0).sources();
        assertTrue(sources.stream().allMatch(s -> "kg".equals(s.unit())));
        number("910.25", sources.get(0).value());
        var trend = new WinchTrendQuery(); trend.setSystemCode("SYS"); trend.setWinchCode("WINCH-1"); trend.setComparisonView("COUNT");
        when(reader.runHeaders(any(),any(),isNull(),eq(0),anyInt())).thenReturn(new Page<>(List.of(run),1));
        when(reader.selectedFrames("RUN-1",0,500,1)).thenReturn(List.of(frame));
        var series = pages.winchTrend(trend, null).series();
        verify(reader,times(2)).systemRunHeights(run,null,null);
        var expected=Map.of("ROPE1","910.25","ROPE2","910.26","ROPE_TOTAL","1820.51","SERVO","1234.5678","SPEED","9.87");
        expected.forEach((role,value)->{
            var channel=series.stream().filter(s->role.equals(s.sourceRole())).findFirst().orElseThrow();
            number(value,channel.points().get(0).value());
            assertEquals("SPEED".equals(role)?"m/min":"kg",channel.unit());
        });
        var combined=series.stream().filter(s->"SYSTEM_ROPE_TOTAL".equals(s.sourceRole())).findFirst().orElseThrow();
        number("910.255",combined.points().get(0).value());
        number("910.25",combined.points().get(0).minimum());
        number("910.26",combined.points().get(0).maximum());
    }

    @Test void thresholdReadsAreKgWhileWriteInputStillUsesTonnesExactlyOnce() {
        var stored = new StoredThresholdsBo(9, List.of(new StoredThresholdsBo.Value("S1A", n("1400.25"), n("3000.5"))),
                8L, List.of(new StoredThresholdsBo.Value("S1A", n("1200.125"), n("2500.25"))), "SAVED");
        when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(0, null, null, null, "NOT_READY", ""));
        when(lobby.thresholds(context, "W1")).thenReturn(stored);
        var q = new WinchQuery(); q.setSystemCode("SYS"); q.setWinchCode("WINCH-1");
        var detail = pages.winchDetail(q, null);
        assertEquals("kg",detail.forceUnit());
        assertEquals("kg",detail.thresholdSettings().forceUnit());
        assertEquals("9",detail.thresholdSettings().savedVersion());
        assertEquals("8",detail.thresholdSettings().appliedVersion());
        assertEquals("SAVED",detail.thresholdSettings().applyStatus());
        number("1400.25", detail.thresholdSettings().savedThresholds().get(0).alarmThreshold());
        number("1200.125", detail.thresholdSettings().effectiveThresholds().get(0).alarmThreshold());
        assertEquals("kg", detail.torqueForce().unit());
        number("1234.5678", detail.torqueForce().value());
        when(lobby.saveThresholds(eq(context), eq("W1"), eq(9L), anyList())).thenAnswer(invocation -> {
            List<StoredThresholdsBo.Value> values = invocation.getArgument(3);
            number("1400.25", values.get(0).alarmThresholdKg());
            number("3000.5", values.get(0).safetyValueKg());
            return stored;
        });
        var request = new ThresholdUpdateRequest("SYS", "WINCH-1", "save-1", "9", List.of(
                new ThresholdValue("S1A", n("1.40025"), n("3.0005")), new ThresholdValue("S1B", n("1.5"), n("3.5"))));
        var response = pages.updateThresholds(request, null);
        assertEquals("SAVED", response.status());
        assertEquals("kg",response.forceUnit());
        number("1200.125", response.effectiveThresholds().get(0).alarmThreshold());
        assertEquals("LAST_CONFIRMED", response.confirmationState());
        when(lobby.saveThresholds(eq(context), eq("W1"), eq(9L), anyList())).thenReturn(new StoredThresholdsBo(10, stored.saved(), null, null, "SAVED"));
        var unconfirmed = pages.updateThresholds(request, null);
        assertNull(unconfirmed.effectiveThresholds());
        assertEquals("UNCONFIRMED", unconfirmed.confirmationState());
        when(lobby.thresholds(context,"W1")).thenReturn(new StoredThresholdsBo(10,stored.saved(),null,null,"SAVED"));
        var pending=pages.winchDetail(q,null).thresholdSettings();
        assertEquals("10",pending.savedVersion());
        assertNull(pending.appliedVersion());
        assertNull(pending.effectiveThresholds());
    }

    @Test void datesDirectoryIsOnlyCompleteAfterItWasRequested() {
        when(reader.runs(any(),any(),isNull(),eq(0),anyInt())).thenReturn(new Page<>(List.of(),0));
        var q=new RunListQuery();q.setSystemCode("SYS");q.setStartTime(TIME.atOffset(java.time.ZoneOffset.UTC));
        q.setEndTime(TIME.plusSeconds(60).atOffset(java.time.ZoneOffset.UTC));
        var unrequested=pages.historyList(q,null);
        assertFalse(unrequested.availableDatesComplete());assertNull(unrequested.availableDatesNextCursor());
        verify(reader,never()).dates(anyInt(),anyInt());
        q.setIncludeAvailableDates(true);
        var dates=java.util.stream.IntStream.range(0,501).mapToObj(i->java.time.LocalDate.of(2020,1,1).plusDays(i)).toList();
        when(reader.dates(0,501)).thenReturn(dates);
        var first=pages.historyList(q,null);assertEquals(500,first.availableDates().size());
        assertFalse(first.availableDatesComplete());assertNotNull(first.availableDatesNextCursor());
        q.setAvailableDatesCursor(first.availableDatesNextCursor());when(reader.dates(500,501)).thenReturn(List.of(dates.get(500)));
        var last=pages.historyList(q,null);assertTrue(last.availableDatesComplete());assertNull(last.availableDatesNextCursor());
    }

    @Test void historyHttpKeepsBusinessFieldsAndOmitsInternalObservationsOnEveryPage() throws Exception {
        var measured = new Measure(n("9000"),3,n("1000"),n("6000"),TIME,TIME,null,null);
        var witness=new com.company.project.domain.bo.telemetry.RoundEvidence.Observation("session",9L,11,0,TIME,1);
        var round=new com.company.project.domain.bo.telemetry.RoundEvidence("NEW",TIME,2,
                List.of(new com.company.project.domain.bo.telemetry.RoundEvidence.Phase(witness,false)),witness,witness,
                true,TIME.plusSeconds(30),new com.company.project.domain.bo.telemetry.RoundEvidence.Wait(
                        List.of(),TIME.plusSeconds(30),TIME.plusSeconds(31),null,true,"PENDING",null));
        var recent=new Run("NEW","plc",TIME,TIME.plusSeconds(30),TIME.plusSeconds(30),"ENDED","NORMAL_COMPLETED",
                "TRAVEL_COMPLETED",false,false,15,Map.of("SYSTEM/DISPLAY_ROPE_TOTAL",measured),Map.of(),Set.of(),
                Map.of(com.company.project.domain.bo.telemetry.RunHistoryBo.ROUND_EVIDENCE_KEY,round));
        var empty=new Measure(BigDecimal.ZERO,0,n("1000"),n("6000"),TIME,TIME,null,null);
        var earlier=new Run("OLD","plc",TIME.minusSeconds(100),TIME.minusSeconds(50),TIME.minusSeconds(50),"ENDED",
                "NORMAL_COMPLETED","TRAVEL_COMPLETED",false,false,2,Map.of("SYSTEM/DISPLAY_ROPE_TOTAL",empty),Map.of(),Set.of(),Map.of());
        when(reader.runs(any(),any(),isNull(),eq(0),eq(1))).thenReturn(new Page<>(List.of(recent),2));
        when(reader.runs(any(),any(),isNull(),eq(1),eq(1))).thenReturn(new Page<>(List.of(earlier),2));
        when(reader.run("NEW")).thenReturn(Optional.of(recent));
        when(reader.run("OLD")).thenReturn(Optional.of(earlier));
        when(reader.systemRunHeights(any(Run.class),isNull(),isNull())).thenReturn(List.of());
        when(reader.events(any(),any(),eq(true),isNull(),anyString(),anyInt(),eq(101))).thenReturn(new Page<>(List.of(),0));
        var saved=new SavedFrame("one","NEW",10,TIME,Map.of(),null,sample);
        when(reader.storedForceFrames(eq("NEW"),eq(0),eq(2),anyInt(),eq(true))).thenReturn(List.of(saved,saved));
        when(reader.storedForceFrames(eq("NEW"),eq(1),eq(2),anyInt(),eq(true))).thenReturn(List.of(saved));
        when(reader.storedForceFrames(eq("OLD"),anyInt(),anyInt(),anyInt(),eq(true))).thenReturn(List.of());
        var mockMvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.company.project.controller.CommandCenterController(pages,null,access,null)).build();
        var mapper = new ObjectMapper();
        var list = "/api/command-center/history/list";
        var detail = "/api/command-center/history/detail";
        var forbidden=List.of("fieldPhases","fieldCompletion","fieldPhaseHasGap","trajectoryEndedAt","roundEvidence");
        for (int page:List.of(1,2)) {
            var reply=mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(list)
                    .param("systemCode","SYS").param("scope","RUN").param("endExclusive","true")
                    .param("startTime",TIME.minusSeconds(1000).toString())
                    .param("endTime",TIME.plusSeconds(1000).toString()).param("pageSize","1").param("page",Integer.toString(page)))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
            var body=mapper.readTree(reply.getResponse().getContentAsString()).path("data");
            forbidden.forEach(key->assertTrue(body.findValues(key).isEmpty(),key));
            var entry=body.path("entries").get(0);
            assertTrue(entry.get("waitDurationSeconds").isNull());
            if (page==1) number("3000",entry.path("averageTension").decimalValue());
            else assertTrue(entry.get("maxTension").isNull());
        }
        for (String code:List.of("NEW","OLD")) {
            var query=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(detail)
                    .param("systemCode","SYS").param("recordCode",code).param("forceUnit","t")
                    .param("resolution","RAW").param("maxPointsPerSeries","1");
            var result=mockMvc.perform(query).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
            var body=mapper.readTree(result.getResponse().getContentAsString()).path("data");
            forbidden.forEach(key->assertTrue(body.findValues(key).isEmpty(),key));
            var entry=body.path("entry");
            assertTrue(entry.get("waitDurationSeconds").isNull());
            if ("NEW".equals(code)) {
                number("3",entry.path("averageTension").decimalValue());
                number("6",entry.path("maxTension").decimalValue());
                number("1",entry.path("minTension").decimalValue());
                var cursor=body.get("nextCursor");
                assertNotNull(cursor);
                assertTrue(cursor.isTextual());
                var next=mockMvc.perform(query.param("cursor",cursor.asText())).andExpect(
                        org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
                var continuation=mapper.readTree(next.getResponse().getContentAsString()).path("data");
                forbidden.forEach(key->assertTrue(continuation.findValues(key).isEmpty(),key));
            }
        }
        assertEquals(witness,recent.roundEvidence().completion());
    }
    @Test void exportsActualResponseFixturesForFrontendContractChecks() throws Exception {
        var values=List.of(new StoredThresholdsBo.Value("S1A",n("1400.25"),n("3000.5")),
                new StoredThresholdsBo.Value("S1B",n("1500.25"),n("3500.5")));
        var stored=new StoredThresholdsBo(9,values,null,null,"SAVED");
        when(lobby.storedSettings(context)).thenReturn(new StoredSettingsBo(7,
                new CleaningSettingsBo(java.time.LocalTime.of(8,30),1800L,n("10")),null,null,"SAVED","平台已保存"));
        when(lobby.thresholds(context,"W1")).thenReturn(stored);
        when(lobby.saveThresholds(eq(context),eq("W1"),eq(9L),anyList())).thenReturn(new StoredThresholdsBo(10,values,null,null,"SAVED"));
        var q=new WinchQuery();q.setSystemCode("SYS");q.setWinchCode("WINCH-1");
        var request=new ThresholdUpdateRequest("SYS","WINCH-1","fixture-save","9",List.of(
                new ThresholdValue("S1A",n("1.40025"),n("3.0005")),new ThresholdValue("S1B",n("1.50025"),n("3.5005"))));
        var fixtures=Map.of("home",pages.homeSnapshot("SYS",null),"detail",pages.winchDetail(q,null),
                "thresholdReceipt",pages.updateThresholds(request,null),"parameters",pages.parameterSettings("SYS",null));
        var path=java.nio.file.Path.of("target/frontend-contract-fixtures.json");
        new ObjectMapper().findAndRegisterModules().writerWithDefaultPrettyPrinter().writeValue(path.toFile(),fixtures);
        assertTrue(java.nio.file.Files.size(path)>0);
    }
    private static BigDecimal n(String value) { return new BigDecimal(value); }
    private static void number(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, n(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }
}
