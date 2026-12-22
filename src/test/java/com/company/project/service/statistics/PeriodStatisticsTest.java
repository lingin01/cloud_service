package com.company.project.service.statistics;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import org.junit.jupiter.api.Test;
import java.math.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PeriodStatisticsTest {
    private static final Instant AT=Instant.parse("2026-10-26T00:00:00Z");
    private static SavedFrame frame(String run,int sequence,int force,boolean fourth) {
        List<TelemetrySample.WinchSample> winches=new ArrayList<>();
        List<TelemetrySample.RopeSample> sensors=new ArrayList<>();
        Map<Integer,Selection> nodes=new LinkedHashMap<>();
        for(int i=1;i<=4;i++) {
            winches.add(new TelemetrySample.WinchSample("W"+i,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.valueOf(force),true,true,"",BigDecimal.TEN,true,true,true,"RUNNING","UP",2));
            var observedForce=BigDecimal.valueOf(force);
            for(int j=1;j<=2;j++)sensors.add(new TelemetrySample.RopeSample("S"+i+j,"S"+i+j,"W"+i,observedForce,true)
                    .withDisplayTension(observedForce));
            if(i<4||fourth)nodes.put(i,new Selection(BigDecimal.ONE,true,UUID.randomUUID().toString(),1));
        }
        var sample=new TelemetrySample("plc",sequence,AT.plusSeconds(sequence),sensors,winches,null,null,null,null,
                new SystemRealtimeStatusBo(SystemRealtimeStatusBo.Status.RUNNING,true,true,false,"","UP"),null,false,8,4,null);
        return new SavedFrame(run+sequence,run,sequence,sample.sampledAt(),nodes,new PlcDeviceSnapshotBo("plc",true,sequence,sample.sampledAt(),List.of()),sample);
    }
    @Test void eachRunGetsOneHeightVoteAndSystemUsesFourCompleteDevices() {
        var engine=new PeriodStatistics(mock(RuntimeHistoryDao.class));
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",AT,AT.plusSeconds(86400),1);
        var output=engine.dayHeights(work,List.of(frame("A",1,100,true),frame("A",2,300,true),frame("B",3,1000,true)));
        var sensor=output.stream().filter(h->h.scopeId().equals("W1")&&h.source().equals("ROPE1")).findFirst().orElseThrow();
        assertEquals(0,new BigDecimal("600").compareTo(sensor.value().average()));
        assertEquals(2,sensor.contributingRuns());assertEquals(2,sensor.value().count());
        assertEquals(0,new BigDecimal("100").compareTo(sensor.value().minimum()));
        var system=output.stream().filter(h->h.scopeId().equals("SYSTEM")).findFirst().orElseThrow();
        assertEquals(0,new BigDecimal("4800").compareTo(system.value().average()));
        var missing=engine.dayHeights(work,List.of(frame("A",1,100,true),frame("B",2,1000,false)));
        var onlyComplete=missing.stream().filter(h->h.scopeId().equals("SYSTEM")).findFirst().orElseThrow();
        assertEquals(1,onlyComplete.contributingRuns());assertEquals(0,new BigDecimal("800").compareTo(onlyComplete.value().average()));
    }
    @Test void backlogYieldsAfterFourPeriodsAndContinuesFromTheDatabase() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var today=PeriodStatistics.businessDay(AT);
        var days=java.util.stream.IntStream.rangeClosed(1,5).mapToObj(n->{
            var start=today.minusSeconds((6L-n)*86400);
            return new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",start,start.plusSeconds(86400),2);
        }).toList();
        doReturn(days).doReturn(List.of(days.get(4))).when(dao).pendingDays(200,today);
        doReturn(Map.of()).when(dao).winches("SYSTEM");
        doReturn(List.of()).when(dao).periodRuns(eq("SYSTEM"),any(),any());
        doReturn(List.of()).when(dao).measuredRuns(eq("SYSTEM"),any(),any());
        doAnswer(call->java.util.stream.Stream.empty()).when(dao).periodFrames(eq("SYSTEM"),any(),any());
        var periods=new PeriodStatistics(dao);
        assertEquals(new PeriodStatistics.Result(false,true),periods.calculate(AT,true,()->true));
        verify(dao,times(4)).storePeriod(any(),anyList(),anyList());
        verify(dao,never()).periodRuns("SYSTEM",days.get(4).start(),days.get(4).end());
        assertEquals(new PeriodStatistics.Result(false,false),periods.calculate(AT,true,()->true));
        for(var day:days) verify(dao).storePeriod(eq(day.withDataThrough(day.end())),anyList(),anyList());
    }

    @Test void resumedMotionStopsTheNextQueryAndKeepsTheDayPendingForRetry() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var start=PeriodStatistics.businessDay(AT);
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",start,start.plusSeconds(86400),2);
        doReturn(List.of(work)).when(dao).pendingDays(200,start);
        var idle=new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call->{idle.set(false);return List.of();}).doReturn(List.of())
                .when(dao).periodRuns("SYSTEM",start,AT);
        var periods=new PeriodStatistics(dao);
        assertEquals(new PeriodStatistics.Result(false,true),periods.calculate(AT,true,idle::get));
        verify(dao,never()).measuredRuns(any(),any(),any());
        verify(dao,never()).storePeriod(any(),anyList(),anyList());
        idle.set(true);
        doReturn(Map.of()).when(dao).winches("SYSTEM");
        doReturn(List.of()).when(dao).measuredRuns("SYSTEM",start,AT);
        doReturn(java.util.stream.Stream.empty()).when(dao).periodFrames("SYSTEM",start,AT);
        assertEquals(new PeriodStatistics.Result(false,false),periods.calculate(AT,true,idle::get));
        verify(dao).storePeriod(eq(work.withDataThrough(AT)),anyList(),anyList());
    }

    @Test void openDayWritesTheCommittedHeightAverageAndUsesTheObservedCutoff() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var start=LocalDate.of(2026,10,26).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        var end=start.plusSeconds(86400);
        var now=AT.plusSeconds(10);
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",start,end,2);
        doReturn(List.of(work)).when(dao).pendingPeriods(200,start);
        doReturn(List.of()).when(dao).periodRuns("SYSTEM",start,now);
        doReturn(List.of()).when(dao).measuredRuns("SYSTEM",start,now);
        doReturn(Map.of("W1",1,"W2",2,"W3",3,"W4",4)).when(dao).winches("SYSTEM");
        var closed=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call->java.util.stream.Stream.of(frame("A",1,100,true),frame("A",2,300,true))
                .onClose(closed::incrementAndGet)).when(dao).periodFrames("SYSTEM",start,now);
        new PeriodStatistics(dao).cycle(now);
        verify(dao).reopenClosedDays(start);
        verify(dao).storePeriod(eq(work.withDataThrough(now)),anyList(),
                argThat(heights->heights.stream().anyMatch(h->"W1".equals(h.scopeId()) && "ROPE1".equals(h.source())
                        && new BigDecimal("200").compareTo(h.value().average())==0)));
        assertEquals(1,closed.get());
    }

    @Test void movementDuringAFrameReadClosesTheStreamButDoesNotPublishTheDay() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var start=PeriodStatistics.businessDay(AT);
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",start,start.plusSeconds(86400),2,null,true);
        doReturn(List.of(work)).when(dao).pendingDays(200,start);
        doReturn(Map.of()).when(dao).winches("SYSTEM");
        doReturn(List.of()).when(dao).periodRuns("SYSTEM",start,AT);
        doReturn(List.of()).when(dao).measuredRuns("SYSTEM",start,AT);
        var idle=new java.util.concurrent.atomic.AtomicBoolean(true);
        doReturn(java.util.stream.Stream.of(frame("A",1,100,true)).onClose(()->idle.set(false)))
                .when(dao).periodFrames("SYSTEM",start,AT);
        var result=new PeriodStatistics(dao).calculate(AT,true,idle::get);
        assertFalse(idle.get());
        assertEquals(new PeriodStatistics.Result(false,true),result);
        verify(dao,never()).storePeriod(any(),anyList(),anyList(),anyList());
    }

    @Test void rebuildingBothHeightSeriesOpensAndClosesTheDayStreamOnce() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var start=LocalDate.of(2026,10,26).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        var now=AT.plusSeconds(10);
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",start,start.plusSeconds(86400),2,null,true);
        doReturn(List.of(work)).when(dao).pendingPeriods(200,start);
        doReturn(List.of()).when(dao).periodRuns("SYSTEM",start,now);
        doReturn(List.of()).when(dao).measuredRuns("SYSTEM",start,now);
        doReturn(Map.of("W1",1,"W2",2,"W3",3,"W4",4)).when(dao).winches("SYSTEM");
        var closed=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call->java.util.stream.Stream.of(frame("A",1,100,true))
                .onClose(closed::incrementAndGet)).when(dao).periodFrames("SYSTEM",start,now);
        new PeriodStatistics(dao).cycle(now);
        verify(dao).periodFrames("SYSTEM",start,now);
        verify(dao).storePeriod(eq(work.withDataThrough(now)),anyList(),anyList(),anyList());
        assertEquals(1,closed.get());
    }

    @Test void currentDayIsIncludedWithoutAddingTomorrowAtMidnight(){
        var midnight=Instant.parse("2026-12-06T16:00:00Z");
        assertEquals(midnight,PeriodStatistics.exclusiveDayEnd(midnight));
        assertEquals(midnight.plusSeconds(86400),PeriodStatistics.exclusiveDayEnd(midnight.plusMillis(1)));
        assertThrows(com.company.project.domain.exception.PageApiException.class,()->ExportJobs.requireExportSpace(1024));
        ExportJobs.requireExportSpace(1024L*1024*1024);
    }

    @Test void monthReadsAtMostSevenDaysAndIncludesTodayWithRunWeights() {
        var dao=mock(RuntimeHistoryDao.class);
        Instant start=Instant.parse("2026-11-30T16:00:00Z"),today=start.plus(Duration.ofDays(7));
        Instant through=today.plusSeconds(120),end=today.plus(Duration.ofDays(1));
        var work=new RuntimeHistoryDao.PeriodWork("SYSTEM","MONTH",Instant.parse("2026-11-30T16:00:00Z"),
                Instant.parse("2026-12-31T16:00:00Z"),1,null,true);
        var day=new com.company.project.domain.bo.telemetry.RunHistoryBo.Period("SYSTEM","SYSTEM","DAY",start,
                start.plusSeconds(86400),1,1,0,0,0,Map.of(),1,start,0);
        when(dao.pendingPeriods(200,today)).thenReturn(List.of(work));
        when(dao.completeDailyBasis("SYSTEM")).thenReturn(true);
        when(dao.dailyPeriods("SYSTEM",work.start(),end)).thenReturn(List.of(day));
        var first=new Height("SYSTEM","W1","ROPE1","DAY",start,BigDecimal.ONE,
                new Measure(BigDecimal.ONE,1,BigDecimal.ONE,BigDecimal.ONE,start,start,null,null),null,1);
        var last=new Height("SYSTEM","W1","ROPE1","DAY",today,new BigDecimal("1.00"),
                new Measure(BigDecimal.valueOf(6),2,BigDecimal.valueOf(3),BigDecimal.valueOf(3),today,today,null,null),null,2);
        when(dao.dailyHeights("SYSTEM",start,today)).thenReturn(List.of(first));
        when(dao.dailyHeights("SYSTEM",today,end)).thenReturn(List.of(last));
        when(dao.dailyActualHeights("SYSTEM",today,end)).thenReturn(List.of(last));
        assertFalse(new PeriodStatistics(dao).calculate(through).failed());
        verify(dao).dailyActualHeights("SYSTEM",start,today);
        verify(dao).storeMonth(eq(work.withDataThrough(through)),anyList(),
                argThat(h->h.size()==1 && h.get(0).contributingRuns()==3 && h.get(0).value().count()==3
                        && h.get(0).value().sum().intValueExact()==7),
                argThat(h->h.size()==1 && h.get(0).contributingRuns()==2),
                argThat(h->h.size()==1 && h.get(0).contributingRuns()==3 && h.get(0).value().count()==2
                        && h.get(0).value().average().intValueExact()==2));
    }

    @Test void monthlyDayMeansKeepIndependentSpeedDaysAndNormalizeServoSigns() {
        var start=Instant.parse("2026-10-31T16:00:00Z");
        var tomorrow=start.plusSeconds(86400);
        var means=new PeriodStatistics.DayMeans(new RuntimeHistoryDao.PeriodWork("S","MONTH",start,start.plusSeconds(2592000),1));
        var a=new Measure(BigDecimal.valueOf(100),1,null,null,start,start,null,null);
        var b=new Measure(BigDecimal.valueOf(-900),3,BigDecimal.valueOf(-450),BigDecimal.ONE,tomorrow,tomorrow,null,null);
        means.add(List.of(new Height("S","W1","SERVO","DAY",start,BigDecimal.ONE,a,a,1),
                new Height("S","W1","SERVO","DAY",tomorrow,new BigDecimal("1.00"),b,null,3)));
        var point=means.finish().get(0);
        assertEquals(2,point.value().count());
        assertEquals(200,point.value().average().intValueExact());
        assertEquals(100,point.speed().average().intValueExact());
        assertEquals(1,point.speed().count());
        assertEquals(start,point.value().firstAt());
        assertEquals(tomorrow,point.value().lastAt());
    }

    @Test void longerPeriodsReadOnlyMonthlyTotalsAndKeepWeightsAndExtrema() {
        var dao=mock(RuntimeHistoryDao.class);
        var start=Instant.parse("2026-06-30T16:00:00Z");
        var next=Instant.parse("2026-07-31T16:00:00Z");
        var end=next.plusSeconds(86400);
        var through=next.plusSeconds(22*3600);
        var jobs=List.of("QUARTER","HALF_YEAR","YEAR").stream().map(type->new RuntimeHistoryDao.PeriodWork(
                "SYSTEM",type,start,end,2,null,true)).toList();
        when(dao.pendingPeriods(200,next)).thenReturn(jobs);
        var first=new Height("SYSTEM","W1","ROPE1","MONTH",start,BigDecimal.ONE,
                new Measure(BigDecimal.TEN,1,BigDecimal.TEN,BigDecimal.TEN,start,start,null,null),null,1);
        var second=new Height("SYSTEM","W1","ROPE1","MONTH",next,new BigDecimal("1.00"),
                new Measure(BigDecimal.valueOf(90),3,BigDecimal.valueOf(20),BigDecimal.valueOf(40),next,next,null,null),null,3);
        when(dao.monthlyHeights("SYSTEM",start,end,false)).thenReturn(List.of(first,second));
        when(dao.monthlyHeights("SYSTEM",start,end,true)).thenReturn(List.of(second));
        assertFalse(new PeriodStatistics(dao).calculate(through).failed());
        for (var job:jobs) verify(dao).storePeriod(eq(job.withDataThrough(through)),anyList(),
                argThat(h->h.size()==1 && h.get(0).contributingRuns()==4 && h.get(0).value().average().intValueExact()==25
                        && h.get(0).value().minimum().intValueExact()==10 && h.get(0).value().maximum().intValueExact()==40),
                argThat(h->h.size()==1 && h.get(0).contributingRuns()==3));
        verify(dao,never()).dailyPeriods(any(),any(),any());
        verify(dao,never()).dailyHeights(any(),any(),any());
        verify(dao,never()).dailyActualHeights(any(),any(),any());
    }

    @Test void onlyMonthReconstructsMissingLegacyActualDays() {
        var dao=mock(RuntimeHistoryDao.class,CALLS_REAL_METHODS);
        var start=LocalDate.of(2026,10,1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
        var end=start.plusSeconds(86400);
        var month=new RuntimeHistoryDao.PeriodWork("SYSTEM","MONTH",start,end.plusSeconds(86400),1,null,true);
        var quarter=new RuntimeHistoryDao.PeriodWork("SYSTEM","QUARTER",start,end.plusSeconds(172800),1,null,true);
        var day=new com.company.project.domain.bo.telemetry.RunHistoryBo.Period("SYSTEM","SYSTEM","DAY",start,end,1,1,0,0,0,Map.of(),1,end,0);
        doReturn(List.of(month,quarter)).when(dao).pendingPeriods(200,end);
        doReturn(List.of(day)).when(dao).dailyPeriods("SYSTEM",start,end.plusSeconds(86400));
        doReturn(List.of()).when(dao).dailyHeights("SYSTEM",start,end.plusSeconds(86400));
        doAnswer(call->java.util.stream.Stream.empty()).when(dao).periodFrames("SYSTEM",start,end);
        var engine=new PeriodStatistics(dao);
        engine.cycle(end.plusSeconds(1));
        verify(dao).periodFrames("SYSTEM",start,end);
        engine.cycle(end.plusSeconds(2));
        verify(dao,times(2)).periodFrames("SYSTEM",start,end);
    }

    @Test void mergingPeriodSourcesUsesSumsAndCountsInsteadOfAveragesOfAverages() {
        var a=new Measure(new BigDecimal("400"),2,new BigDecimal("100"),new BigDecimal("300"),AT,AT,null,null);
        var b=new Measure(new BigDecimal("1000"),1,new BigDecimal("1000"),new BigDecimal("1000"),AT,AT,null,null);
        var merged=PeriodStatistics.merge(a,b);
        assertEquals(3,merged.count());assertEquals(new BigDecimal("466.666667"),merged.average());
    }

    @Test void recoveredMotionUsesConfirmedIntervalsAtMidnightWhenTheDailySnapshotIsMissing() {
        var midnight=Instant.parse("2026-11-27T16:00:00Z");
        long at=midnight.toEpochMilli();
        var timing=new WorkTiming.Automatic(List.of(new Interval(at-1000,at+2000)),
                List.of(new Interval(at-3000,at+5000)));
        var earlier=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",midnight.minusSeconds(86400),midnight,1);
        var later=new RuntimeHistoryDao.PeriodWork("SYSTEM","DAY",midnight,midnight.plusSeconds(86400),1)
                .withDataThrough(midnight.plusSeconds(1));
        var run=new Run("REC","plc",midnight.minusSeconds(3),midnight.plusSeconds(5),midnight.plusSeconds(5),
                "ENDED","NORMAL_COMPLETED","TRAVEL_COMPLETED",false,false,7,Map.of(),Map.of("2026-11-27/W1",250L),
                Set.of(),Map.of(),Map.of(),List.of(),null,Map.of(),timing,3000L,WorkTiming.BASIS,8000L);
        assertEquals(1000,PeriodStatistics.dailyMotionMillis(earlier,run,"2026-11-27","SYSTEM"));
        assertEquals(1000,PeriodStatistics.dailyMotionMillis(later,run,"2026-11-28","SYSTEM"));
        assertEquals(250,PeriodStatistics.dailyMotionMillis(earlier,run,"2026-11-27","W1"));
        assertEquals(0,PeriodStatistics.dailyMotionMillis(later,run,"2026-11-28","W1"));
        assertEquals(0,PeriodStatistics.dailyMotionMillis(later,run.withTiming(new WorkTiming.Automatic(List.of(),List.of())),
                "2026-11-28","SYSTEM"));
    }
}
