package com.company.project.repository.cleaning;

import com.company.project.domain.bo.*;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HeightCheckpointTest {
    private final NamedParameterJdbcTemplate jdbc=mock(NamedParameterJdbcTemplate.class);
    private final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    private final SchemaJdbc db=new SchemaJdbc(jdbc,mapper);
    private static Instant at(int second){return Instant.ofEpochSecond(second);}
    private static LastMeasuredHeight h(int meters,int second){return new LastMeasuredHeight(BigDecimal.valueOf(meters),at(second));}

    @Test void changedAxesAreMergedIndividuallyAndEqualTimesAreIdempotent() {
        var known=Map.of("W3",h(3,10),"W4",h(4,20));
        assertEquals(Map.of("W3",h(7,13)),HeightCheckpoint.newer(known,Map.of("W3",h(7,13),"W4",h(9,14))));
        assertTrue(HeightCheckpoint.newer(known,Map.of("W3",h(99,10),"W4",h(-1,21))).isEmpty());
    }

    @Test void absentLegacyMetadataUsesBatchTimeButEmptyNewGroupDoesNotRefreshAnyAxis() {
        var sample=mock(TelemetrySample.class);var status=mock(SystemRealtimeStatusBo.class);
        when(sample.status()).thenReturn(status);when(status.online()).thenReturn(true);
        when(sample.sampledAt()).thenReturn(at(15));when(sample.retainedRealtimeValues()).thenReturn(Set.of());
        var axes=List.of(axis("W3",3),axis("W4",4));when(sample.winches()).thenReturn(axes);
        assertEquals(Map.of("W3",h(3,15),"W4",h(4,15)),HeightCheckpoint.measurements(sample,null));
        assertTrue(HeightCheckpoint.measurements(sample,Map.of()).isEmpty());
        assertEquals(Map.of("W3",h(3,12)),HeightCheckpoint.measurements(sample,Map.of("W3",h(3,12),"W4",h(4,16))));
        assertTrue(HeightCheckpoint.measurements(sample,Map.of("W3",h(33,12),"OTHER",h(4,12))).isEmpty());
    }

    @Test void firstChangePreservesLegacySourceBeforeReplacingItsSystemFrame() {
        String old="""
                {"deviceId":"A","sampledAt":"1970-01-01T00:00:10Z","status":{"online":true},
                 "winches":[{"winchId":"W3","heightValid":true,"heightMeters":6.5},
                            {"winchId":"W4","heightValid":false,"heightMeters":2}]}
                """;
        var previous=new HeightCheckpoint.Previous(at(12),1,at(10),"A",null,old);
        when(jdbc.queryForList(contains("FROM data_source"),any(SqlParameterSource.class),eq(Long.class))).thenReturn(List.of(1L));
        var values=mapper.valueToTree(HeightCheckpoint.changes(db,11,2,"B",previous,Map.of("W4",h(4,14))));
        assertEquals(6.5,values.path("1").path("W3").path("meters").asDouble());
        assertFalse(values.path("1").has("W4"));
        assertEquals(4,values.path("2").path("W4").path("meters").asInt());
    }

    @Test void olderSystemFrameCanAdvanceOneLocalAxisWithoutRollingBackSystemOrOtherAxes() throws Exception {
        String bucket="""
                {"W3":{"meters":2,"observedAt":"1970-01-01T00:00:05Z"},
                 "W4":{"meters":8,"observedAt":"1970-01-01T00:00:12Z"}}
                """;
        var previous=new HeightCheckpoint.Previous(at(13),1,at(13),"A",bucket,null);
        doReturn(List.of(previous)).when(jdbc).query(contains("FOR UPDATE"),any(SqlParameterSource.class),
                org.mockito.ArgumentMatchers.<RowMapper<HeightCheckpoint.Previous>>any());
        var sample=mock(TelemetrySample.class); var status=mock(SystemRealtimeStatusBo.class);
        when(sample.deviceId()).thenReturn("B");when(sample.sampledAt()).thenReturn(at(10));
        when(sample.status()).thenReturn(status);when(status.online()).thenReturn(true);
        when(sample.retainedRealtimeValues()).thenReturn(Set.of());
        var axes=List.of(axis("W3",3),axis("W4",4));
        when(sample.winches()).thenReturn(axes);
        var dao=new JdbcRuntimeHistoryDao(jdbc,mapper,null);
        ReflectionTestUtils.invokeMethod(dao,"saveLastState",11L,2L,new Write("cap","B",123,at(10),sample,null,null,List.of()));
        var sql=ArgumentCaptor.forClass(String.class);
        var parameters=ArgumentCaptor.forClass(SqlParameterSource.class);
        verify(jdbc,times(1)).update(sql.capture(),parameters.capture());
        assertFalse(sql.getValue().contains("last_received_at="));
        assertFalse(sql.getValue().contains(":sample"));
        var heights=mapper.readTree((String)parameters.getValue().getValue("heights"));
        assertEquals(3,heights.path("2").path("W3").path("meters").asInt());
        assertFalse(heights.path("2").has("W4"));assertFalse(heights.has("1"));
    }

    private static TelemetrySample.WinchSample axis(String id,int meters) {
        var w=mock(TelemetrySample.WinchSample.class);
        when(w.winchId()).thenReturn(id);when(w.heightMeters()).thenReturn(BigDecimal.valueOf(meters));
        when(w.heightValid()).thenReturn(true);when(w.online()).thenReturn(true);
        return w;
    }
}
