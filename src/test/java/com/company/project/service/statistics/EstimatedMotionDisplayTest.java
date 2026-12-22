package com.company.project.service.statistics;

import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RoundEvidence;
import com.company.project.domain.bo.telemetry.HistoryTimingDisplay;
import com.company.project.domain.bo.plc.WorkTiming;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class EstimatedMotionDisplayTest {
    private Run run(String basis, Long motion) {
        return run(basis, motion, Map.of());
    }
    private Run run(String basis, Long motion, Map<String,Object> configuration) {
        var start = Instant.parse("2026-11-10T00:00:00Z");
        return new Run("run", "plc-001", start, start.plusSeconds(3303), start.plusSeconds(3303),
                "ENDED", "NORMAL_COMPLETED", null, false, false, 1,
                Map.of(), Map.of(), Set.of(), configuration, Map.of(), List.of(), "20261110005", Map.of(),
                null, motion, basis, 3303839L);
    }

    @Test void exportSeparatesEvidenceFromTheSelectedDuration() {
        var reviewed = new RunHistoryBo.HistoricalTiming(1071L, "MANUAL_REVIEW", null, null);
        var wait = new RoundEvidence.Wait(List.of(), null, null, Instant.EPOCH, true, "ESTIMATED", 634L, null, null,
                RoundEvidence.Wait.INTERVAL_AND_TRANSFER);
        var archived = run(WorkTiming.BASIS, 1010910L, Map.of("settingsApplied", Map.of("intervalSeconds",300,"topDwellSeconds",300),
                RunHistoryBo.HISTORICAL_TIMING_KEY, reviewed, RunHistoryBo.ROUND_EVIDENCE_KEY,
                new RoundEvidence("R", null, 1, List.of(), null, null, true, null, wait)));
        var result = HistoryTimingDisplay.resolve(archived);
        assertEquals("17分51秒", result.motion().exported());
        assertTrue(result.motion().explanation().contains("1010.910"));
        assertEquals("10分34秒", result.waiting().exported());
        assertTrue(result.waiting().page().contains("已采"));
        assertEquals("—", HistoryTimingDisplay.resolve(run(null,null)).motion().exported());
        assertEquals("0分0秒", HistoryTimingDisplay.resolve(run(WorkTiming.BASIS,0L)).motion().exported());
        assertEquals("26分0秒", HistoryTimingDisplay.resolve(run(WorkTiming.PLAN_ESTIMATE,1560123L)).motion().exported());
    }

    @Test void reviewedTimeChangesOnlyTheSingleRunDisplay() {
        var reviewed = new RunHistoryBo.HistoricalTiming(1432L, "MANUAL_REVIEW", null, null);
        var archived = run(WorkTiming.BASIS, 2980791L, Map.of("hasDataGap", true,
                "settingsApplied", Map.of("intervalSeconds", 300, "topDwellSeconds", 300),
                RunHistoryBo.HISTORICAL_TIMING_KEY, reviewed));
        assertEquals(new HistoryTimingDisplay("23分52秒", "10分"), HistoryTimingDisplay.from(archived));
        assertEquals(2981L, archived.motionDurationSeconds());
        assertEquals(WorkTiming.BASIS, archived.reportedTimingBasis());
    }

    @Test void invalidReviewAndOldEstimatesDoNotOverrideRecordedMotion() {
        for (var timing : List.of(new RunHistoryBo.HistoricalTiming(-1L, "MANUAL_REVIEW", null, null),
                new RunHistoryBo.HistoricalTiming(null, "MANUAL_REVIEW", null, null),
                new RunHistoryBo.HistoricalTiming(1432L, "ESTIMATED", null, null))) {
            var archived = run(WorkTiming.BASIS, 2980791L, Map.of("hasDataGap", true,
                    RunHistoryBo.HISTORICAL_TIMING_KEY, timing));
            assertEquals("已采 49分41秒", HistoryTimingDisplay.from(archived).motion());
        }
    }

    @Test void configuredWaitUsesOnlyTheTwoAppliedSettingsFromThisRun() {
        var previous = new RunHistoryBo.HistoricalTiming(1068L, "RECORDED", 14292L, "ESTIMATED");
        var archived = run(null, null, Map.of("settingsApplied", Map.of("intervalSeconds",7200L,"topDwellSeconds",7200),
                RunHistoryBo.HISTORICAL_TIMING_KEY, previous));
        assertEquals(new HistoryTimingDisplay("已记录 17分48秒", "4小时"), HistoryTimingDisplay.from(archived));
        var typed = new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.NOON,3600L,
                java.math.BigDecimal.valueOf(2), 1805);
        assertEquals("1小时30分5秒", HistoryTimingDisplay.from(run(null,null,Map.of("settingsApplied",typed))).waiting());
        assertEquals("5分", HistoryTimingDisplay.from(run(null,null,Map.of("settingsApplied",
                Map.of("intervalSeconds",300,"topDwellSeconds",0)))).waiting());
        for (var incomplete : List.of(Map.of("intervalSeconds",120), Map.of("intervalSeconds",120,"topDwellSeconds",-1),
                Map.of("intervalSeconds",120,"topDwellSeconds",0.5))) {
            assertEquals("预计 3小时58分12秒", HistoryTimingDisplay.from(run(null,null,Map.of(
                    "settingsApplied",incomplete,RunHistoryBo.HISTORICAL_TIMING_KEY,previous))).waiting());
        }
    }

    @Test void settledZeroWinsAndIncompleteWaitFallsBackOnlyToAWholeRoundEstimate() {
        var estimate = new RunHistoryBo.HistoricalTiming(71L, "ESTIMATED", 1206L, "ESTIMATED");
        var evidence = new RoundEvidence("R", null, 1, List.of(), null, null, false, null,
                new RoundEvidence.Wait(List.of(), null, null, null, false, "SETTLED", 0L));
        var complete = run(WorkTiming.BASIS, 0L, Map.of(RunHistoryBo.HISTORICAL_TIMING_KEY, estimate,
                RunHistoryBo.ROUND_EVIDENCE_KEY, evidence));
        assertEquals(new HistoryTimingDisplay("0分0秒", "0分0秒"), HistoryTimingDisplay.from(complete));
        var gap = new RoundEvidence("R", null, 1, List.of(), null, null, true, null,
                new RoundEvidence.Wait(List.of(), null, null, null, true, "SETTLED", 88L));
        var historical = run(null, null, Map.of(RunHistoryBo.HISTORICAL_TIMING_KEY, estimate,
                RunHistoryBo.ROUND_EVIDENCE_KEY, gap));
        assertEquals(new HistoryTimingDisplay("预计 1分11秒", "预计 20分6秒"), HistoryTimingDisplay.from(historical));
        var partial = run(WorkTiming.BASIS, 888956L, Map.of("historicalScheduleTiming", Map.of("recordedInRoundWaitMs", 601204),
                RunHistoryBo.HISTORICAL_TIMING_KEY, new RunHistoryBo.HistoricalTiming(null, null, 601L, "RECORDED")));
        assertEquals(new HistoryTimingDisplay("14分49秒", "— · 记录不足"), HistoryTimingDisplay.from(partial));
    }

    @Test void estimatesAreVisibleWithDistinctExportAndApiBasis() {
        var run = run(WorkTiming.PLAN_ESTIMATE, 1560123L);
        assertEquals(1560L, run.motionDurationSeconds());
        assertEquals(WorkTiming.PLAN_ESTIMATE, run.reportedTimingBasis());
        assertEquals(3303L, run.elapsedDurationSeconds());
        assertEquals("预计 26分0秒",HistoryTimingDisplay.from(run).motion());
    }

    @Test void oldDatabaseWaitTriggerPreservesNativeObservedCoverage() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var wait = new RoundEvidence.Wait(List.of(),null,null,Instant.EPOCH,false,"SETTLED",600L,null,null,
                RoundEvidence.Wait.INTERVAL_AND_TRANSFER);
        var json = (com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(wait);
        json.put("state","ESTIMATED");
        assertTrue(mapper.treeToValue(json,RoundEvidence.Wait.class).complete());
        json.put("hasGap",true);
        assertFalse(mapper.treeToValue(json,RoundEvidence.Wait.class).complete());
        json.remove("basis");
        json.put("hasGap",false);
        assertEquals("ESTIMATED",mapper.treeToValue(json,RoundEvidence.Wait.class).state());
    }

    @Test void ascentPlanUsesBothSpeedsFromTheRoundAndKeepsMissingValuesUnknown() {
        var settings = new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.NOON,600L,
                java.math.BigDecimal.valueOf(2),180,java.math.BigDecimal.valueOf(4));
        var estimate = RunHistoryBo.HistoricalTiming.ascentPlan(settings,1,11);
        assertEquals(450L,estimate.motionSeconds());
        assertEquals(780L,estimate.waitSeconds());
        var legacy = new com.company.project.domain.bo.CleaningSettingsBo(java.time.LocalTime.NOON,600L,java.math.BigDecimal.valueOf(2));
        assertEquals(600L,RunHistoryBo.HistoricalTiming.ascentPlan(legacy,1,11).motionSeconds());
        assertNull(RunHistoryBo.HistoricalTiming.ascentPlan(legacy,null,11));
    }

    @Test void confirmedZeroAndUnverifiedValuesRetainTheirMeaning() {
        assertEquals(0L, run(WorkTiming.BASIS, 0L).motionDurationSeconds());
        assertEquals(WorkTiming.BASIS, run(WorkTiming.BASIS, 0L).reportedTimingBasis());
        for (String basis : new String[]{null, "UNKNOWN"}) {
            assertNull(run(basis, 1500000L).motionDurationSeconds());
            assertEquals("UNVERIFIED_MOTION", run(basis, 1500000L).reportedTimingBasis());
        }
        assertNull(run(WorkTiming.PLAN_ESTIMATE, -1L).motionDurationSeconds());
        assertNull(run(WorkTiming.PLAN_ESTIMATE, null).motionDurationSeconds());
    }
}
