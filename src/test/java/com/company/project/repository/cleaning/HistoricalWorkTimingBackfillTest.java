package com.company.project.repository.cleaning;

import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HistoricalWorkTimingBackfillTest {
    @Test void previewMatchesLedgerUnionAcrossShanghaiMidnightAndIsIdempotent() {
        long midnight=Instant.parse("2026-11-10T16:00:00Z").toEpochMilli();
        var existing=new TreeMap<Long,Long>();
        SystemWorkBackfill.add(existing,midnight-60_000,midnight+30_000);
        var requested=List.of(new Interval(midnight-90_000,midnight+10_000),new Interval(midnight,midnight+75_000));
        var days=new TreeMap<LocalDate,Long>();
        assertEquals(75_000,HistoricalWorkTimingBackfill.credit(existing,requested,days));
        assertEquals(Map.of(LocalDate.of(2026,11,10),30_000L,LocalDate.of(2026,11,11),45_000L),days);
        assertEquals(0,HistoricalWorkTimingBackfill.credit(existing,requested,new TreeMap<>()));
    }
}
