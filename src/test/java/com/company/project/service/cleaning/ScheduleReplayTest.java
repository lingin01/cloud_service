package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.plc.PlcPointEvidence.LogMode;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.buffer.cleaning.OrdinaryWriteBuffer;
import com.company.project.service.CleaningStatisticsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Offline RUN_STATE payloads in sequence order, one PlcReadSnapshotDto per line. No site connection. */
class ScheduleReplayTest {
    private static final class Recorder {
        final OrdinaryWriteBuffer queue=new OrdinaryWriteBuffer();
        final FieldPointLogService service;
        final List<FieldPointLog> events=new ArrayList<>();
        Recorder(boolean compact) {
            var stats=mock(CleaningStatisticsService.class);
            when(stats.runtimeConfiguration(anyString())).thenReturn(Map.of("ordinaryLogEnabled",true));
            service=FieldPointLogServiceTest.recordingService(stats,queue);
            service.changeOnly=compact;
        }
        void read(PlcReadSnapshotDto frame) {
            service.observe(frame);
            queue.writeLogs(16,events::add);
        }
        void finish() {
            service.stop();
            queue.writeLogs(512,events::add);
            events.removeIf(e->"POINT_SNAPSHOT".equals(e.kind()));
        }
        List<List<Object>> otherChanges(Set<String> schedule) {
            List<List<Object>> values=new ArrayList<>();
            for (var e:events) for (var id:new TreeSet<>(e.afterState().keySet())) {
                var p=e.afterState().get(id);
                if (p.logMode()==LogMode.CHANGE && !schedule.contains(id))
                    values.add(Arrays.asList(e.sourceCode(),e.session(),e.sequence(),e.observedAt(),id,e.beforeState().get(id),p));
            }
            return values;
        }
    }

    @Test void preservesEveryOtherPointAndTimestamp(@TempDir Path directory) throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        String supplied=System.getenv("SMARTWASH_SCHEDULE_REPLAY");
        boolean synthetic=supplied==null || supplied.isBlank();
        Path input=synthetic ? directory.resolve("synthetic-schedule.jsonl") : Path.of(supplied);
        if (synthetic) {
            // 待机期间分值往返 20 次，最后一次状态切换必须单独保留。
            try (var out=Files.newBufferedWriter(input)) {
                for(int i=0;i<=21;i++) {
                    var frame=FieldPointLogServiceTest.scheduleFrame(i*500L,"21",i<20 && i%2==1?"40":"39",i==21?"1":"7");
                    out.write(mapper.writeValueAsString(frame));
                    out.newLine();
                }
            }
        }
        var old=new Recorder(false);
        var compact=new Recorder(true);
        var ids=new HashSet<String>();
        int frames=0;
        try (var in=Files.newBufferedReader(input)) {
            for (String line;(line=in.readLine())!=null;) {
                var p=mapper.readValue(line,PlcReadSnapshotDto.class);
                p.points().stream().filter(v->"nextStartHour".equals(v.field()) || "nextStartMinute".equals(v.field()))
                        .forEach(v->ids.add(v.pointId()));
                old.read(p);
                compact.read(p);
                frames++;
            }
        }
        old.finish();
        compact.finish();
        var other=old.otherChanges(ids);
        assertFalse(other.isEmpty());
        assertEquals(other,compact.otherChanges(ids));
        var waves=compact.events.stream().filter(e->e.schedule()!=null).toList();
        long edges=waves.stream().mapToLong(e->e.schedule().transitions()).sum();
        System.out.printf("frames=%d original=%d compact=%d summaries=%d summarizedEdges=%d otherPointObservations=%d%n",
                frames,old.events.size(),compact.events.size(),waves.size(),edges,other.size());
        assertFalse(waves.isEmpty());
        if (synthetic) assertEquals(20,edges);
        assertTrue(compact.events.size()<old.events.size());
        for (var e:compact.events) System.out.println(FieldEventJournal.describe(e,null));
    }
}
