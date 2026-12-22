package com.company.project.service.statistics;

import com.company.project.repository.cleaning.HistoryChanges;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import java.time.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static com.company.project.repository.cleaning.HistoryChanges.Task.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HistoryMaintenanceTest {
    private final RuntimeHistoryDao dao=mock(RuntimeHistoryDao.class);
    private final HistoryChanges changes=new HistoryChanges();
    private Instant now=Instant.parse("2026-12-06T02:00:00Z");
    private final Clock clock=mock(Clock.class);
    private final PeriodStatistics periods=new PeriodStatistics(dao);
    private final HistoryMaintenance jobs;
    private final AtomicInteger exports=new AtomicInteger();

    HistoryMaintenanceTest() {
        when(clock.instant()).thenAnswer(call->now);
        when(dao.historyChanges()).thenReturn(changes);
        jobs=new HistoryMaintenance(dao,periods,clock);
    }

    private void tick() {
        jobs.statistics((at,daily)->true);
        jobs.cleanup();
        jobs.exports(exports::incrementAndGet);
    }

    @Test void morningWaitsForQuietTimeAndDoesNotStartAFreshBatchAtNine() {
        now=Instant.parse("2026-12-06T00:00:00Z");
        jobs.statistics((at,daily)->false);
        verify(dao,never()).repairDisplayPeriods();
        verify(dao,never()).pendingDays(anyInt(),any());
        now=now.plusSeconds(4800);
        jobs.statistics((at,daily)->daily);
        tick();
        verify(dao).pendingDays(200,Instant.parse("2026-12-05T16:00:00Z"));
        verify(dao,never()).pendingPeriods(anyInt(),any());
    }

    @Test void eveningCanWaitForTheLastCommitAfterMidnightAndRunsOnlyOnce() {
        now=Instant.parse("2026-12-06T14:00:00Z");
        jobs.statistics((at,daily)->false);
        now=now.plusSeconds(5400);
        jobs.statistics((at,daily)->false);
        verify(dao,never()).repairDisplayPeriods();
        now=Instant.parse("2026-12-06T16:08:00Z");
        jobs.statistics((at,daily)->!daily);
        changes.request(PERIODS);
        tick();
        verify(dao).pendingPeriods(200,Instant.parse("2026-12-06T16:00:00Z"));
        verify(dao,never()).pendingDays(anyInt(),any());
    }

    @Test void daytimeStartupAndIdleHourSkipReportQueriesButKeepOtherJobs() {
        for(int i=0;i<3600;i++) {
            tick();
            now=now.plusSeconds(1);
        }
        verify(dao,never()).repairDisplayPeriods();
        verify(dao,never()).reopenClosedDays(any());
        verify(dao,never()).pendingPeriods(anyInt(),any());
        verify(dao,never()).pendingDays(anyInt(),any());
        verify(dao,times(12)).refreshSystemWorkPeriods();
        verify(dao,times(6)).cleanupUnconfirmedRuns();
        assertEquals(60,exports.get());
        verify(dao,never()).periodFrames(any(),any(),any());
    }

    @Test void changesAreQueuedUntilTheNextWindowAndDoNotRestartAnEmptyBatch() {
        for(int i=0;i<100;i++) changes.request(PERIODS);
        tick();
        verify(dao,never()).pendingPeriods(anyInt(),any());
        now=Instant.parse("2026-12-06T14:00:00Z");
        tick();
        changes.request(PERIODS);
        now=now.plusSeconds(600);
        tick();
        verify(dao).pendingPeriods(200,Instant.parse("2026-12-05T16:00:00Z"));
        verify(dao).repairDisplayPeriods();
        now=Instant.parse("2026-12-07T00:00:00Z");
        tick();
        verify(dao).pendingDays(200,Instant.parse("2026-12-06T16:00:00Z"));
        verify(dao,times(1)).pendingPeriods(anyInt(),any());
    }

    @Test void workBurstIsMergedAndExportAndCleanupCanWakeIndependently() {
        tick();
        clearInvocations(dao);
        changes.request(WORK);
        tick();
        for(int i=0;i<29;i++) {
            now=now.plusSeconds(1);
            changes.request(WORK);
            tick();
        }
        verify(dao).refreshSystemWorkPeriods();
        changes.request(EXPORT);
        changes.request(CLEANUP);
        now=now.plusSeconds(1);
        tick();
        verify(dao,times(2)).refreshSystemWorkPeriods();
        verify(dao).cleanupUnconfirmedRuns();
        verify(dao,never()).pendingPeriods(anyInt(),any());
        assertEquals(2,exports.get());
    }

    @Test void shanghaiMidnightWaitsUntilMorningAndEveningAlsoIncludesParents() {
        now=Instant.parse("2026-12-06T16:00:00Z");
        var midnight=now;
        tick();
        verify(dao,never()).reopenClosedDays(any());
        now=midnight.plusSeconds(8*3600);
        tick();
        tick();
        verify(dao).reopenClosedDays(midnight);
        verify(dao).pendingDays(200,midnight);
        verify(dao,never()).pendingPeriods(anyInt(),any());
        now=midnight.plusSeconds(22*3600);
        tick();
        tick();
        verify(dao).pendingPeriods(200,midnight);
    }

    @Test void failedReadRetriesWithoutNewWritesAndDoesNotStopOtherJobs() {
        now=Instant.parse("2026-12-06T14:00:00Z");
        when(dao.pendingPeriods(eq(200),any())).thenThrow(new IllegalStateException("test outage")).thenReturn(List.of());
        tick();
        now=now.plusSeconds(4);
        tick();
        verify(dao).pendingPeriods(eq(200),any());
        verify(dao).refreshSystemWorkPeriods();
        now=now.plusSeconds(1);
        tick();
        tick();
        verify(dao,times(2)).pendingPeriods(eq(200),any());
        assertEquals(1,exports.get());
    }

    @Test void aFullPageContinuesAndFailureInsideOneDayIsRetried() {
        now=Instant.parse("2026-12-06T14:00:00Z");
        var calculator=mock(PeriodStatistics.class);
        when(calculator.inspect(any(),any())).thenReturn(true);
        when(calculator.calculate(any(),eq(false),any())).thenReturn(new PeriodStatistics.Result(false,true),
                new PeriodStatistics.Result(true,false),new PeriodStatistics.Result(false,false));
        var scheduler=new HistoryMaintenance(dao,calculator,clock);
        scheduler.statistics((at,daily)->true);
        scheduler.statistics((at,daily)->true);
        scheduler.statistics((at,daily)->true);
        verify(calculator,times(2)).calculate(any(),eq(false),any());
        now=now.plusSeconds(5);
        scheduler.statistics((at,daily)->true);
        verify(calculator,times(3)).calculate(any(),eq(false),any());
    }
}
