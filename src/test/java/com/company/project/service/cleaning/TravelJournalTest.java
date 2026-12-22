package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TravelJournalTest {
    @TempDir Path dir;

    @Test void newWritesUseBeijingDaysAndKeepRecoveryStateOutOfTheDailyFolders() throws Exception {
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),dir.toString());
        spool.organizeEvidence=true;
        var at=Instant.parse("2026-12-05T15:59:59Z");
        try {
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,1,at,List.of()),"r");
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,2,at.plusSeconds(1),List.of()),"r");
            spool.saveCandidate(new RunHistoryTracker.Candidate("c","plc","a",1L,1,at,2,at.plusSeconds(1),"UP",false,null));
            spool.saveWindowDecisions("plc",UUID.randomUUID().toString(),at,List.of());
            spool.saveNextStart("plc",java.time.LocalDateTime.parse("2026-12-06T10:30"));
            assertTrue(Files.isDirectory(dir.resolve("candidate/2026-12-05")));
            assertTrue(Files.isDirectory(dir.resolve("window/2026-12-05")));
            assertEquals(1,EvidenceDay.list(dir.resolve("travel/2026-12-05")).size());
            assertEquals(1,EvidenceDay.list(dir.resolve("travel/2026-12-06")).size());
            assertEquals(2,EvidenceLayout.maintenance(dir).stream().filter(p->p.getFileName().toString().startsWith("travel-")).count());
            assertEquals(10,spool.loadNextStart("plc").getHour());
        }finally{spool.closeTravel();}
    }

    @Test void sealingACompletedRunNeverReopensItsJournal() throws Exception {
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),dir.toString());
        var at=Instant.parse("2026-12-05T04:00:00Z");
        try {
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,1,at,List.of()),"r");
            var first=EvidenceDay.list(dir).get(0);
            byte[] original=Files.readAllBytes(first);
            assertTrue(spool.writingTravel(first));
            var batch=spool.sealCompletedBatch();
            assertFalse(spool.referenced(first));
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,2,at.plusSeconds(1),List.of()),null);
            assertEquals(batch,spool.sealCompletedBatch());
            assertEquals(2,EvidenceDay.list(dir).size());
            assertArrayEquals(original,Files.readAllBytes(first));
        } finally {spool.closeTravel();}
    }

    @Test void nextBottomSamplesAreSeparatedAsSoonAsThePreviousRoundFinishes()throws Exception {
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),dir.toString());
        spool.separateCompletedBatches=true;
        var at=Instant.parse("2026-12-05T04:00:00Z");
        try {
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,1,at,List.of()),"r");
            var path=EvidenceDay.list(dir).get(0);
            spool.saveState("plc",new IndependentForceDetail.State("plc","s",1,at,at,null,
                    true,Map.of(),List.of(),null,List.of(),null));
            spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,2,at.plusSeconds(1),List.of()),null);
            assertFalse(spool.referenced(path));
            assertEquals(2,EvidenceDay.list(dir).stream().filter(p->p.getFileName().toString().startsWith("travel-")).count());
        } finally {spool.closeTravel();}
    }

    @Test void changingCompressionOnlyAffectsNewFiles() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        var old=Files.writeString(dir.resolve("travel-2026-12-04-existing.jsonl"),"original\n");
        var detail=Files.writeString(dir.resolve("detail-2026-12-04-existing.jsonl"),"pointer target\n");
        var owned=Files.writeString(dir.resolve("owned-test.jsonl"),"selected\n");
        var at=Instant.parse("2026-12-04T01:00:00Z");
        for (boolean enabled:new boolean[]{true,false}) {
            var spool=new ForceDetailSpool(mapper,dir.toString());
            spool.travelGzip=enabled;
            try {
                for (int seq=1;seq<=4;seq++)
                    spool.saveTravelEvidence(new PlcDeviceSnapshotBo("plc",true,seq,at.plusSeconds(seq),List.of()),"r");
            } finally { spool.closeTravel(); }
        }
        try (var files=Files.list(dir)) {
            var travel=files.filter(p->p.getFileName().toString().startsWith("travel-") && !p.equals(old)).toList();
            assertEquals(2,travel.size());
            Path plain=travel.stream().filter(p->p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
            Path zipped=travel.stream().filter(p->p.toString().endsWith(".jsonl.gz")).findFirst().orElseThrow();
            try(var decoded=new GZIPInputStream(Files.newInputStream(zipped))) {
                assertArrayEquals(Files.readAllBytes(plain),decoded.readAllBytes());
            }
        }
        assertEquals("original\n",Files.readString(old));
        assertEquals("pointer target\n",Files.readString(detail));
        assertEquals("selected\n",Files.readString(owned));
    }

    @Test void gzipAndPlainPreserveEveryFrameAcrossMidnightLateWritesAndRetries() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules();
        List<List<String>> modes=new ArrayList<>();
        for(boolean gzip:new boolean[]{false,true}){
            Path folder=dir.resolve(String.valueOf(gzip));
            var spool=new ForceDetailSpool(mapper,folder.toString());
            spool.travelGzip=gzip;
            try {
                for(int i:new int[]{0,1,2,0}){
                    var at=Instant.parse("2026-12-04T15:59:59Z").plusSeconds(i==2?0:i);
                    var raw=new PlcDeviceSnapshotBo("plc",true,i,at,List.of());
                    spool.saveTravelEvidence(raw,"轮次");
                }
            } finally {spool.closeTravel();}
            var rows=new ArrayList<String>();
            try(var files=Files.list(folder)){
                for(Path f:files.sorted().toList()){
                    assertTrue(f.toString().endsWith(gzip?".jsonl.gz":".jsonl"));
                    try(var in=gzip?new GZIPInputStream(Files.newInputStream(f)):Files.newInputStream(f)){
                        rows.addAll(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).lines().toList());
                    }
                }
            }
            assertEquals(3,rows.size());
            modes.add(rows);
        }
        assertEquals(modes.get(0),modes.get(1));
    }

    @Test void failedWriteRemainsRetryable() throws Exception {
        Path folder=dir.resolve("blocked");
        var spool=new ForceDetailSpool(new ObjectMapper().findAndRegisterModules(),folder.toString());
        var raw=new PlcDeviceSnapshotBo("plc",true,1,Instant.EPOCH,List.of());
        Files.writeString(folder,"busy");
        assertThrows(UncheckedIOException.class,()->spool.saveTravelEvidence(raw,null));
        Files.delete(folder); // 仅移除本测试刚创建的阻塞文件。
        try {spool.saveTravelEvidence(raw,null);} finally {spool.closeTravel();}
        try(var paths=Files.list(folder)){assertEquals(1,Files.readAllLines(paths.findFirst().orElseThrow()).size());}
    }
}
