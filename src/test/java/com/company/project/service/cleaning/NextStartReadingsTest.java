package com.company.project.service.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;

class NextStartReadingsTest {
    @Test void keepsTheOriginalDateAcrossRestartAndWritesOnlyChangedSchedules(@TempDir Path directory) throws Exception {
        var spool = new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(), directory.toString());
        var readings = new NextStartReadings(spool);
        String source = "ZQJ-01/plc-001";
        var scheduled = LocalDateTime.of(2026, 12, 3, 23, 58);
        var now = Instant.parse("2026-12-03T15:55:00Z");
        assertTrue(readings.retained(source).isEmpty());
        readings.remember(source, scheduled, now);
        Path checkpoint;
        try (var files = Files.list(directory)) {
            checkpoint = files.findFirst().orElseThrow();
        }
        var earlier = FileTime.fromMillis(100000);
        Files.setLastModifiedTime(checkpoint, earlier);
        readings.remember(source, scheduled, now.plusSeconds(1));
        assertEquals(earlier, Files.getLastModifiedTime(checkpoint));

        var restarted = new NextStartReadings(spool);
        var retained = restarted.retained(source).orElseThrow();
        assertEquals(scheduled, retained.scheduledFor());
        assertTrue(retained.retained());
        assertTrue(restarted.retained("ZQJ-02/plc-002").isEmpty());
        assertTrue(restarted.retained("ZQJ-02/plc-001").isEmpty());
        restarted.remember(source, scheduled.plusDays(1), now.plusSeconds(86400));
        assertEquals(scheduled.plusDays(1), new NextStartReadings(spool).retained(source).orElseThrow().scheduledFor());
    }
}
