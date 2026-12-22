package com.company.project.repository.cleaning;

import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DailyJournalBackfillTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test void workIntervalSurvivesMidnightButNeverSpansAProcessRestart() throws Exception {
        String process = UUID.randomUUID().toString();
        var at = Instant.parse("2026-12-02T15:59:59Z");
        var first = journal("2026-12-02", process, 1, at);
        var second = journal("2026-12-03", process, 2, at.plusSeconds(1));
        var restart = journal("2026-12-03", UUID.randomUUID().toString(), 1, at.plusSeconds(2));
        var intervals = new TreeMap<Long,Long>();
        SystemWorkBackfill.collectJournals(List.of(second,restart,first),json,Set.of("plc-001"),
                at.toEpochMilli(),at.plusSeconds(2).toEpochMilli(),intervals);
        assertEquals(Map.of(at.toEpochMilli(),at.plusSeconds(1).toEpochMilli()),intervals);
    }

    private Path journal(String day, String process, long sequence, Instant at) throws Exception {
        var state = new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"session",1L,null,
                Set.of(PlcReadGroup.RUN_STATE),null,1L);
        var fields = List.of("systemState","operationMode","automaticCycleActive","systemUp");
        var points = fields.stream().map(field -> new PlcDeviceSnapshotBo.Point(field,field,1,null,null,null,
                "",BigDecimal.ONE,BigDecimal.ONE,true,BigDecimal.ONE,at)).toList();
        var batch = new PlcDeviceSnapshotBo("plc-001",true,sequence,at,points,false,null,state);
        return Files.writeString(directory.resolve("application-raw-" + day + "-" + process + ".jsonl"),
                json.writeValueAsString(Map.of("snapshot",batch,"processId",process)) + "\n");
    }
}
