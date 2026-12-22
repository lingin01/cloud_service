package com.company.project.service.statistics;

import com.company.project.domain.bo.telemetry.HistoryReader;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Height;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Measure;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class RuntimeHistoryHeightReadTest {
    private static final Instant START=Instant.parse("2026-11-01T08:00:00Z");
    private final RuntimeHistoryDao dao=mock(RuntimeHistoryDao.class);
    @TempDir Path directory;
    private RuntimeHistory history;
    private HistoryReader reader;

    @BeforeEach void open() {
        history=new RuntimeHistory(dao,null,null,null,directory.toString());
        reader=history.reader("plc");
    }

    @AfterEach void close() { history.close(); }

    @Test void knownArchivedRunReadsOnlySavedSystemHeightsAndKeepsTimeBoundaries() {
        var from=START.plusSeconds(1);
        var to=START.plusSeconds(2);
        var within=height("SYS",from);
        when(dao.savedRepresentativeTotals("plc","R")).thenReturn(List.of(height("SYS",START),within,height("SYS",to)));

        assertEquals(List.of(within),reader.systemRunHeights(run(Map.of("operationMode",1)),from,to));
        verify(dao).savedRepresentativeTotals("plc","R");
        verifyNoMoreInteractions(dao);
    }

    @Test void knownLegacyRunUsesExistingSystemCacheWithoutReloadingHeader() {
        var within=height("SYS",START);
        when(dao.systemId("plc")).thenReturn("SYS");
        when(dao.runHeightCache("plc","R")).thenReturn(Optional.of(List.of(within,height("W1",START))));

        assertEquals(List.of(within),reader.systemRunHeights(run(Map.of()),null,null));
        verify(dao).systemId("plc");
        verify(dao).runHeightCache("plc","R");
        verifyNoMoreInteractions(dao);
    }

    private static Run run(Map<String,Object> configuration) {
        var end=START.plusSeconds(10);
        return new Run("R","plc",START,end,end,"ENDED","NORMAL_COMPLETED","TRAVEL_COMPLETED",
                false,false,10,Map.of(),Map.of(),Set.of(),configuration);
    }

    private static Height height(String scope,Instant sampledAt) {
        var value=new Measure(BigDecimal.TEN,1,BigDecimal.TEN,BigDecimal.TEN,sampledAt,sampledAt,
                BigDecimal.ONE,BigDecimal.ONE,sampledAt,sampledAt);
        return new Height("SYS",scope,"ROPE_TOTAL","RUN",START,BigDecimal.ONE,value,null,1);
    }
}
