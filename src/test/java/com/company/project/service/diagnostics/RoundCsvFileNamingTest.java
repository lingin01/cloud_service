package com.company.project.service.diagnostics;

import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.service.cleaning.TestDeviceConverter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RoundCsvFileNamingTest {
    @TempDir Path root;
    private static final String PLC = "plc-001";
    private static final Instant BEFORE_MIDNIGHT = Instant.parse("2040-12-03T15:59:59Z");
    private static final Instant MIDNIGHT = BEFORE_MIDNIGHT.plusSeconds(1);
    private static final PlcAcquisition ACQUISITION = new PlcAcquisition(PlcAcquisition.Group.RUNTIME, "session", 1L, null);

    private RoundCsvRecorder open(Path root) { return new RoundCsvRecorder(root.toString(), PLC, true); }

    private void record(RoundCsvRecorder writer, String source, String id, Instant start, Instant snapshotAt, int seq) {
        var up = new PlcDeviceSnapshotBo.Point("up", "winchUp", 1, null, null, "W1", "",
                BigDecimal.ONE, BigDecimal.ONE, true, BigDecimal.ONE);
        var down = new PlcDeviceSnapshotBo.Point("down", "winchDown", 1, null, null, "W1", "",
                BigDecimal.ONE, BigDecimal.ZERO, true, BigDecimal.ZERO);
        var raw = new PlcDeviceSnapshotBo(source, true, seq, snapshotAt, List.of(up, down), true, snapshotAt, ACQUISITION);
        writer.record(id, start, raw, new TestDeviceConverter().toRealtime(raw, null));
        assertNull(writer.status(source).error());
    }

    private Path source(RoundCsvRecorder recorder, String plc) { return Path.of(recorder.status(plc).directory()); }

    private List<Path> csvFiles(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            return paths.filter(p -> p.getFileName().toString().endsWith(".csv")
                    && !p.getParent().endsWith("诊断明细")).sorted().toList();
        }
    }

    @Test void midnightKeepsThePreviousRoundTogetherAndTheNextDayStartsAtOne() throws Exception {
        var writer = open(root);
        record(writer, PLC, "RUN-1", BEFORE_MIDNIGHT, BEFORE_MIDNIGHT, 1);
        record(writer, PLC, "RUN-1", BEFORE_MIDNIGHT, MIDNIGHT, 2);
        record(writer, PLC, "RUN-2", MIDNIGHT.plusSeconds(1), MIDNIGHT.plusSeconds(1), 3);
        Path origin = source(writer, PLC);
        Path first = origin.resolve("2040-12-03/2040.12.3.23.59.csv");
        Path second = origin.resolve("2040-12-04/2040.12.4.00.00.csv");
        assertEquals(List.of(first, second), csvFiles(origin));
        var rows = Files.readAllLines(first);
        assertEquals(3, rows.size());
        assertEquals("2040-12-04 00:00:00.000 北京时间",rows.get(2).split(",",-1)[2]);
        assertEquals(2, Files.readAllLines(second).size());
    }

    @Test void sourceAndDailySequenceSurviveRestartEvenWhenStartTimesAreIdentical() throws Exception {
        var writer = open(root);
        String other = "plc-002";
        writer.setEnabled(other, true);
        record(writer, PLC, "RUN-a", MIDNIGHT, MIDNIGHT, 1);
        record(writer, other, "RUN-a", MIDNIGHT, MIDNIGHT, 1);
        record(writer, PLC, "RUN-b", MIDNIGHT, MIDNIGHT, 2);
        var restarted = open(root);
        record(restarted, PLC, "RUN-b", MIDNIGHT, MIDNIGHT, 2);
        record(restarted, PLC, "RUN-b", MIDNIGHT, MIDNIGHT.plusSeconds(1), 3);
        record(restarted, PLC, "RUN-c", MIDNIGHT, MIDNIGHT.plusSeconds(2), 4);

        var day = source(restarted, PLC).resolve("2040-12-04");
        var first = day.resolve("2040.12.4.00.00.csv");
        var second = day.resolve("2040.12.4.00.00-02.csv");
        var third = day.resolve("2040.12.4.00.00-03.csv");
        assertEquals(List.of(second, third, first), csvFiles(source(restarted, PLC)));
        assertEquals(2, Files.readAllLines(first).size());
        var secondRows = Files.readAllLines(second);
        assertEquals(3, secondRows.size());
        assertFalse(Files.exists(RoundCsvView.details(second)));
        assertTrue(secondRows.subList(1,3).stream()
                .allMatch(s -> s.contains(",RUN-b,")));
        assertEquals(List.of(source(restarted, other).resolve("2040-12-04").resolve(first.getFileName())),
                csvFiles(source(restarted, other)));
    }

    @Test void continuedUuidFileStaysInPlace() throws Exception {
        String run = "RUN-00000000-0000-4000-8000-000000000120";
        // 以真实 CSV 表头及完整字段构造旧文件，保留旧轮在服务启动前已写入的采样。
        var fixture = open(root.resolve("fixture"));
        record(fixture, PLC, run, MIDNIGHT, MIDNIGHT, 10);
        var previous = Files.readString(csvFiles(source(fixture, PLC)).get(0)).replace("2040-12-04", "2020-12-04");
        var restarted = open(root.resolve("live"));
        Path origin = source(restarted, PLC);
        Files.createDirectories(origin);
        Path legacy = origin.resolve(run + ".csv");
        Files.writeString(legacy, previous);
        Instant oldStart = Instant.parse("2020-12-03T16:00:00Z");
        record(restarted, PLC, run, oldStart, MIDNIGHT, 10);
        record(restarted, PLC, run, oldStart, MIDNIGHT.plusSeconds(1), 11);

        Path migrated = legacy;
        assertEquals(List.of(migrated), csvFiles(origin));
        String content = Files.readString(migrated);
        assertTrue(content.startsWith(previous));
        assertTrue(content.substring(previous.length()).startsWith("11,session,"));
        assertEquals(3, Files.readAllLines(migrated).size());
    }

    @Test void enablingDuringAnUnrecordedRoundDoesNotConsumeTodaysFirstNumber() throws Exception {
        var recorder = new RoundCsvRecorder(root.toString(), "", true);
        recorder.setEnabled(PLC, true);
        record(recorder, PLC, "RUN-already-started", Instant.EPOCH, MIDNIGHT, 1);
        record(recorder, PLC, "RUN-new", MIDNIGHT.plusSeconds(1), MIDNIGHT.plusSeconds(1), 2);
        Path origin = source(recorder, PLC);
        assertEquals(List.of(origin.resolve("2040-12-04/2040.12.4.00.00.csv")), csvFiles(origin));
    }

    @Test void oldIndexAndUnindexedFilesAreProtected() throws Exception {
        Path day=Files.createDirectories(root.resolve("2040-12-04"));
        String old="2040-12-04_00-00-01_第001轮.csv";
        Files.writeString(day.resolve("round-index.tsv"),"轮次标识\t诊断文件\nold\t"+old+"\n");
        Files.writeString(day.resolve("2040.12.4.00.00.csv"),"保留");
        assertEquals(day.resolve(old),RoundCsvFiles.resolve(root,"old",MIDNIGHT,false));
        assertEquals(day.resolve("2040.12.4.00.00-02.csv"),RoundCsvFiles.resolve(root,"new",MIDNIGHT,true));
        assertEquals("保留",Files.readString(day.resolve("2040.12.4.00.00.csv")));
    }
}
