package com.company.project.service.statistics;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DurableHistoryInboxTest {
    @TempDir Path temporary;
    @Test void onlySettlementAndUnclassifiedFilesHoldReportsUntilCommit() throws Exception {
        var mapper=new ObjectMapper().registerModule(new JavaTimeModule());
        var run=new com.company.project.domain.bo.telemetry.RunHistoryBo.Run("finished","plc",
                Instant.EPOCH,Instant.EPOCH,Instant.EPOCH,"ENDED","NORMAL_COMPLETED",
                "TRAVEL_COMPLETED",false,false,512,java.util.Map.of(),java.util.Map.of(),java.util.Set.of(),java.util.Map.of());
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            inbox.append(new Write("capture-display","plc",1,Instant.EPOCH,null,null,null,List.of()));
            assertFalse(inbox.hasPendingReportWrites());
            inbox.append(new Write("closure","plc",2,Instant.EPOCH,null,run,null,List.of()));
            assertTrue(inbox.hasPendingReportWrites());
            var closure=inbox.read(inbox.nextAfter(inbox.peek().orElseThrow().path()).orElseThrow());
            assertTrue(inbox.hasPendingReportWrites());
            inbox.acknowledge(closure);
            assertFalse(inbox.hasPendingReportWrites());
        }
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            assertTrue(inbox.hasPendingReportWrites());
            inbox.peek().orElseThrow();
            assertFalse(inbox.hasPendingReportWrites());
        }
    }

    @Test void occupiedDirectoryReportsClearFailureAndCanReopenAfterOwnerCloses() throws Exception {
        var mapper=new ObjectMapper().registerModule(new JavaTimeModule());
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            inbox.append(new Write("capture","plc",1,Instant.EPOCH,null,null,null,List.of()));
            var failure=assertThrows(DurableHistoryInbox.DirectoryInUseException.class,
                    ()->new DurableHistoryInbox(temporary.toString(),mapper));
            assertTrue(failure.getMessage().contains("历史待写目录已被另一个后端占用"));
        }
        try(var reopened=new DurableHistoryInbox(temporary.toString(),mapper)) {
            assertEquals(1,reopened.peek().orElseThrow().value().sequence());
        }
    }
    @Test void failedDatabaseSaveKeepsFilesAndRestartPreservesOrder() throws Exception {
        var mapper=new ObjectMapper().registerModule(new JavaTimeModule());
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            inbox.append(new Write("capture","plc",1,Instant.EPOCH,null,null,null,List.of()));
            inbox.append(new Write("capture","plc",2,Instant.EPOCH,null,null,null,List.of()));
            assertEquals(1,inbox.peek().orElseThrow().value().sequence());
            assertEquals(2,inbox.pendingCount());
        }
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            var first=inbox.peek().orElseThrow();assertEquals(1,first.value().sequence());
            inbox.acknowledge(first);assertEquals(2,inbox.peek().orElseThrow().value().sequence());
            inbox.acknowledge(inbox.peek().orElseThrow());assertTrue(inbox.peek().isEmpty());
        }
    }
    @Test void corruptEntryStopsProcessingInsteadOfLosingHistory() throws Exception {
        var mapper=new ObjectMapper().registerModule(new JavaTimeModule());
        Files.writeString(temporary.resolve("00000000000000000001.json"),"broken");
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            assertThrows(IllegalStateException.class,inbox::peek);
            assertEquals(1,inbox.pendingCount());
        }
    }
    @Test void restartRecoversCompleteTemporaryWriteAndPreservesIncompleteEvidenceWithoutBlockingNewWrites() throws Exception {
        var mapper=new ObjectMapper().registerModule(new JavaTimeModule());
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            inbox.append(new Write("capture","plc",1,Instant.EPOCH,null,null,null,List.of()));
        }
        mapper.writeValue(temporary.resolve("00000000000000000002.json.tmp").toFile(),
                new Write("capture","plc",2,Instant.EPOCH,null,null,null,List.of()));
        Path interrupted=temporary.resolve("00000000000000000003.json.tmp");
        Files.writeString(interrupted,"{\"captureId\":\"capture\",\"sequence\":");
        try(var inbox=new DurableHistoryInbox(temporary.toString(),mapper)) {
            assertEquals(2,inbox.pendingCount(),"写全但未改名的任务应恢复");
            assertEquals(1,inbox.peek().orElseThrow().value().sequence());
            inbox.acknowledge(inbox.peek().orElseThrow());
            assertEquals(2,inbox.peek().orElseThrow().value().sequence());
            inbox.acknowledge(inbox.peek().orElseThrow());
            inbox.append(new Write("capture","plc",4,Instant.EPOCH,null,null,null,List.of()));
            assertEquals(4,inbox.peek().orElseThrow().value().sequence());
            assertEquals("00000000000000000004.json",inbox.peek().orElseThrow().path().getFileName().toString());
            assertTrue(Files.exists(interrupted),"未写全的原件保留，不能伪造一批数据");
            assertFalse(Files.exists(temporary.resolve("00000000000000000003.json")));
        }
    }
}
