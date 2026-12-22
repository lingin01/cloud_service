package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.PlcPointEvidence.LogMode;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import com.company.project.domain.exception.PageApiException;
import java.nio.file.Files;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 旧点位队列仍须可恢复。历史接口停用后不读取旧表。 */
class FieldBehaviorSummaryTest {
    private static final Instant START=Instant.parse("2026-11-27T00:00:00Z");
    private static final String SOURCE="plc-001";

    @Test void legacyQueueAndScheduleKeepSeparateReplayKeys(@TempDir Path temp) throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        var source=SOURCE;
        var g=PlcReadGroup.RUN_STATE;
        var raw=new FieldPointLog.RawPoint("m","nextStartMinute",1,null,null,"D21",21,3,"INT16",
                BigDecimal.TEN,START,"GOOD","CAPTURED","POINT_READ","min","IDENTITY",null,BigDecimal.ONE,BigDecimal.ZERO);
        var value=new FieldPointLog.ConvertedPoint("m",BigDecimal.TEN,"min",null);
        var group=new FieldPointLog.GroupSnapshot("s",1,1L,START,List.of(raw),List.of(value),1L,START);
        var after=Map.of("m",new FieldPointLog.PointObservation("10",START,BigDecimal.TEN,"min","POINT_READ",LogMode.CHANGE));
        var event=new FieldPointLog(source,"s",1,1L,START,"POINT_CHANGE",
                Map.of("m",new FieldPointLog.PointObservation("9",START.minusSeconds(4))),after,Map.of(g,group),1L,Set.of(g));
        var wave=new FieldPointLog(source,"s",1,1L,START,"SCHEDULE_FLUCTUATION",Map.of(),after,Map.of(g,group),
                1L,Set.of(g),null,new FieldPointLog.ScheduleSummary(START.minusSeconds(5),START,4,
                "08:10","08:09","08:10","08:10",null,"运行阶段切换"));
        var old=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(event);
        old.remove("schedule");
        var inbox=Files.createDirectories(temp.resolve("plc-events"));
        for (int i=0;i<2;i++) {
            Files.write(inbox.resolve("01-old.json"),mapper.writeValueAsBytes(old));
            var journal=new FieldEventJournal(mapper,temp.toString(),temp.resolve("logs").toString());
            journal.enqueue(wave);
            journal.drain();
            assertTrue(journal.settledForArchive());
        }
        var lines=Files.readAllLines(temp.resolve("logs/plc-events/2026-11-27.log"));
        assertEquals(2,lines.size());
        assertTrue(lines.stream().anyMatch(line->line.contains("D21") && line.contains("9 → 10")));
        assertTrue(lines.stream().anyMatch(line->line.contains("变化 4 次")));
    }

    @Test void legacyAndNewSnapshotsRetainOriginalAndConvertedValues(@TempDir Path temp) throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        var group=PlcReadGroup.HEIGHT_SPEED;
        var raw=new FieldPointLog.RawPoint("height","encoderCount",1,"W1",null,"D53",53,3,"INT32",
                BigDecimal.TEN,START,"GOOD","CAPTURED","POINT_READ","count","IDENTITY",null,BigDecimal.ONE,BigDecimal.ZERO);
        var converted=new FieldPointLog.ConvertedPoint("height",new BigDecimal("2.5"),"m",new BigDecimal("2.5"));
        var values=new FieldPointLog.GroupSnapshot("s",1,1L,START,List.of(raw),List.of(converted),1L,START);
        var event=new FieldPointLog(SOURCE,"s",1,1L,START,"POINT_SNAPSHOT",Map.of(),
                Map.of("height",new FieldPointLog.PointObservation("10",START)),Map.of(group,values),1L,Set.of(group));
        var inbox=Files.createDirectories(temp.resolve("plc-events"));
        Files.write(inbox.resolve("00-legacy.json"),mapper.writeValueAsBytes(event));
        var journal=new FieldEventJournal(mapper,temp.toString(),temp.resolve("logs").toString());
        journal.enqueue(event);
        journal.drain();
        assertTrue(journal.settledForArchive());
        var lines=Files.readAllLines(temp.resolve("logs/plc-events/2026-11-27.log"));
        assertEquals(1,lines.size());
        var text=lines.get(0);
        String marker=" POINT_SNAPSHOT ";
        assertTrue(text.contains(marker));
        var restored=mapper.readValue(text.substring(text.indexOf(marker)+marker.length(),text.lastIndexOf(" #")),FieldPointLog.class);
        assertEquals(event,restored);
    }

    @Test void retiredBehaviorQueriesNeverUseJdbc() {
        var jdbc=mock(NamedParameterJdbcTemplate.class);
        var queries=new ForceDataQueries(jdbc,new ObjectMapper().findAndRegisterModules());
        clearInvocations(jdbc);
        for (org.junit.jupiter.api.function.Executable request : List.<org.junit.jupiter.api.function.Executable>of(
                ()->queries.behaviors(SOURCE,START,START.plusSeconds(2),null,null,0,1),
                ()->queries.behaviors(SOURCE,START,START.plusSeconds(2),null,null,PlcReadGroup.RUN_STATE,"m",0,1),
                ()->queries.behaviorDetail(SOURCE,1,PlcReadGroup.RUN_STATE))) {
            var failure=assertThrows(PageApiException.class,request);
            assertEquals(410,failure.status());
            assertEquals("BEHAVIOR_HISTORY_RETIRED",failure.errorCode());
        }
        verifyNoInteractions(jdbc);
    }
}
