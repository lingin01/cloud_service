package com.company.project.service.diagnostics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;

class FieldMaintenanceIndexTest {
    @Test void indexFindsCrossMidnightRoundAndPreservesOriginalFiles(@TempDir Path dir) throws Exception {
        var day=LocalDate.of(2026,12,6);
        var logs=dir.resolve("logs");
        var csv=dir.resolve("逐轮 资料");
        var source=Files.createDirectories(csv.resolve("source-one").resolve(day.minusDays(1).toString()));
        var data=Files.writeString(source.resolve("2026.12.5.23.55.csv"),"original");
        Files.writeString(source.resolve("round-index.tsv"),"轮次标识\t诊断文件\nRUN-123\t"+data.getFileName());
        Files.createDirectories(logs.resolve("plc-events"));
        Files.writeString(logs.resolve("plc-events/2026-12-06.log"),"event");
        var index=new FieldMaintenanceIndex(logs.toString(),csv.toString(),null);
        index.index(day);index.index(day.minusDays(1));
        var current=logs.resolve("运行资料/2026-12-06/2026-12-06_现场记录.html");
        assertTrue(Files.readString(current).contains("plc-events/2026-12-06.log"));
        var old=logs.resolve("运行资料/2026-12-05/2026-12-05_现场记录.html");
        var html=Files.readString(old);
        assertTrue(html.contains("RUN-123"));
        var href=html.split("href='")[1].split("'")[0];
        assertEquals(data,Path.of(old.toUri().resolve(href)));
        var stamp=Files.getLastModifiedTime(old);
        index.index(day.minusDays(1));
        assertEquals(stamp,Files.getLastModifiedTime(old));
        assertEquals("original",Files.readString(data));
    }
}
