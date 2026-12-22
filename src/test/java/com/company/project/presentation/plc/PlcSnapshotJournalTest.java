package com.company.project.presentation.plc;

import com.company.project.config.PlcAccessProperties;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlcSnapshotJournalTest {
    @TempDir Path directory;

    @Test void samplesStayOnTheirBeijingDateAndKeepTheProcessIdentityAcrossMidnight() throws Exception {
        var properties = new PlcAccessProperties();
        properties.setEvidenceDirectory(directory.toString());
        var json = new ObjectMapper().findAndRegisterModules();
        var journal = new PlcSnapshotJournal(properties, json);
        var first = new PlcReadSnapshotDto("plc-001", true, 1, Instant.parse("2026-12-02T15:59:59Z"), List.of());
        var second = new PlcReadSnapshotDto("plc-001", true, 2, Instant.parse("2026-12-02T16:00:00Z"), List.of());
        journal.record(first);
        journal.record(second);
        journal.record(second);
        try (var entries = Files.list(directory)) {
            var files = entries.sorted().toList();
            assertEquals(2, files.size());
            var process = json.readTree(Files.readString(files.get(0))).get("processId").asText();
            assertEquals("application-raw-2026-12-02-" + process + ".jsonl", files.get(0).getFileName().toString());
            assertEquals("application-raw-2026-12-03-" + process + ".jsonl", files.get(1).getFileName().toString());
            var lines = Files.readAllLines(files.get(1));
            assertEquals(1, lines.size());
            assertEquals(2, json.readTree(lines.get(0)).at("/snapshot/sequence").asLong());
        }
    }
}
