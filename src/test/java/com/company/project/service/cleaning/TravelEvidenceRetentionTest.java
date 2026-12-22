package com.company.project.service.cleaning;

import static org.junit.jupiter.api.Assertions.*;
import com.company.project.info.thread.core.ThreadCenter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

class TravelEvidenceRetentionTest {
    private static final Instant NOW = Instant.parse("2026-12-01T19:15:00Z"); // 北京时间 12 月 2 日
    private static final Instant OLD = Instant.parse("2020-01-01T00:00:00Z");
    private static final String SUFFIX = "-28786d80-ffcf-42e0-93cd-617da4ddda1c.jsonl";
    @TempDir Path directory;
    private Path mode;
    private TravelEvidenceRetention retention;
    private final ThreadCenter workers = new ThreadCenter();

    @BeforeEach void setUp() {
        mode = directory.resolve("mode");
        var spool = new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(), directory.toString());
        retention = new TravelEvidenceRetention(spool, workers, mode.toString(), 7);
    }

    @AfterEach void tearDown() { workers.shutdown(); }

    private Path file(String name, Instant modified) throws IOException {
        Path path = Files.writeString(directory.resolve(name), "evidence");
        Files.setLastModifiedTime(path, FileTime.from(modified));
        return path;
    }

    @Test void dailyTaskPreservesHistoryEvenWithLegacyDeleteMode() throws IOException {
        var old = file("travel-2020-01-01" + SUFFIX, OLD);
        retention.runDaily();
        assertTrue(Files.exists(old));
        Files.writeString(mode, "preview\n");
        retention.runDaily();
        assertTrue(Files.exists(old));
        Files.writeString(mode, "delete\n");
        retention.preview();
        assertTrue(Files.exists(old));
        retention.runDaily();
        assertTrue(Files.exists(old));
        retention.runDaily();
    }

    private void reviewed(Path file) throws IOException {
        Files.writeString(file.resolveSibling(file.getFileName()+".reviewed"),"archived csv backup restored queue-clear "
                +Files.size(file)+" "+Files.getLastModifiedTime(file).toMillis());
    }

    @Test void protectsInvestigationAndUsesBeijingMidnightWithoutDeleting() throws IOException {
        var now=Instant.parse("2026-12-20T16:00:00Z"); // 北京 21 日，14 日零点起不进入预览
        var old=file("travel-2026-12-07"+SUFFIX,OLD);
        var investigation=file("travel-2026-12-08"+SUFFIX,OLD);
        var outage=file("travel-2026-12-13"+SUFFIX+".gz",OLD);
        var fresh=file("travel-2026-12-14"+SUFFIX,OLD);
        for (var path:new Path[]{old,investigation,outage,fresh}) reviewed(path);
        assertEquals(1,retention.previewAt(now.minusMillis(1)).held().files());
        var result=retention.previewAt(now);
        assertEquals(1,result.expired().files());
        assertEquals(2,result.held().files());
        Files.writeString(old,"changed evidence");
        Files.setLastModifiedTime(old,FileTime.from(OLD));
        assertEquals(1,retention.previewAt(now).unverified().files());
        assertTrue(Files.exists(investigation));
        assertTrue(Files.exists(outage));
    }

    @Test void windowCanChangeWithoutEnablingDeletion() throws IOException {
        var now=Instant.parse("2026-12-13T16:00:00Z");
        var item=file("travel-2026-12-07"+SUFFIX+".gz",OLD);
        reviewed(item);
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),directory.toString());
        var shortWindow=new TravelEvidenceRetention(spool,workers,mode.toString(),3);
        assertEquals(0,retention.scan(now));
        assertEquals(1,shortWindow.scan(now));
        assertThrows(IllegalArgumentException.class,()->new TravelEvidenceRetention(spool,workers,mode.toString(),0));
        assertEquals("evidence",Files.readString(item));
    }

    @Test void independentTrackingCheckpointAlsoProtectsCrossMidnightRecovery() throws IOException {
        var file=file("travel-2026-11-21"+SUFFIX,OLD);
        reviewed(file);
        assertEquals(1,retention.previewAt(NOW).expired().files());
        var at=Instant.parse("2026-11-19T15:59:59Z");
        var candidate=new RunHistoryTracker.Candidate("a","site","s",1L,1,at,2,at.plusSeconds(2),"UP",false,null);
        var json=new ObjectMapper().findAndRegisterModules();
        var spool=new ForceDetailSpool(json,directory.toString());
        spool.saveTracking("site",new RunHistoryTracker.TrackingState("s",2,null,null,false,null,null,
                candidate,null,at,null,null,null,null));
        assertEquals(1,retention.previewAt(NOW).held().files());
        assertTrue(Files.exists(file));
    }

    @Test void checksBothDatesAndProtectsEvidenceAndRecoveryInputs() throws IOException {
        var expired = file("travel-2026-11-02" + SUFFIX, NOW.minusSeconds(30 * 86400L + 1));
        var exact = file("travel-2026-10-31" + SUFFIX, NOW.minusSeconds(30 * 86400L));
        var lateWrite = file("travel-2026-10-30" + SUFFIX, NOW);
        var freshDay = file("travel-2026-11-03" + SUFFIX, OLD);
        var held = file("travel-2026-10-29" + SUFFIX, OLD);
        var hold = file("travel-2026-10-29.keep", OLD);
        var recoveryFiles = new String[] {"detail-2026-10-01" + SUFFIX, "owned-run.jsonl", "auto-checkpoint.json",
                "round-checkpoint.json", "audit-001.json", "travel-2026-02-30" + SUFFIX, "travel-investigation.jsonl"};
        for (String name : recoveryFiles) file(name, OLD);
        var compressed = file("travel-2026-11-01" + SUFFIX + ".gz", OLD);
        reviewed(expired);
        reviewed(compressed);
        var preview=retention.previewAt(NOW);
        // 恢复检查点损坏，即使带核验凭据也须跳过。
        assertEquals(0,preview.expired().files());
        assertEquals(1,preview.active().files());
        assertEquals(1,preview.held().files());
        assertEquals(4,preview.unverified().files());
        assertTrue(Files.exists(expired));
        assertTrue(Files.exists(compressed));
        for (Path kept : new Path[] {exact, lateWrite, freshDay, held, hold}) assertTrue(Files.exists(kept), kept.toString());
        for (String name : recoveryFiles) assertTrue(Files.exists(directory.resolve(name)), name);
    }
}
