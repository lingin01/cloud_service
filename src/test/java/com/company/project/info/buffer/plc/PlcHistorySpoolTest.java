package com.company.project.info.buffer.plc;

import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.message.Message;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.attribute.BasicFileAttributes;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlcHistorySpoolTest {
    private Path temp;
    @BeforeEach void createTemp() throws IOException { temp=Files.createTempDirectory("plc-history-spool-ut-"); }
    @AfterEach void removeTemp() throws Exception { removeTestDirectory(temp); }
    static void removeTestDirectory(Path temp) throws Exception {
        // Only walk this test's private directory. walkFileTree does not follow symbolic links.
        int[] delays={25,50,100,200,400,800,1000,1500};
        for(int attempt=0;!Files.notExists(temp,LinkOption.NOFOLLOW_LINKS);attempt++) {
            try {
                Files.walkFileTree(temp,new SimpleFileVisitor<>() {
                    @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs) throws IOException {
                        Files.deleteIfExists(file); return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult postVisitDirectory(Path dir,IOException failure) throws IOException {
                        if(failure!=null) throw failure;
                        Files.deleteIfExists(dir); return FileVisitResult.CONTINUE;
                    }
                });
            } catch(IOException failure) {
                if(attempt>=delays.length || !(PlcHistorySpool.windowsSharing(failure)
                        || java.io.File.separatorChar=='\\' && failure instanceof DirectoryNotEmptyException)) throw failure;
                Thread.sleep(delays[attempt]);
            }
        }
        assertTrue(Files.notExists(temp,LinkOption.NOFOLLOW_LINKS),"test directory must really be removed");
    }
    private PlcHistorySpool open(long reserve) throws Exception {
        return new PlcHistorySpool(temp.toString(), reserve, JsonMapper.builder().findAndAddModules().build(),
                mock(BackgroundWorkerRegistrar.class));
    }
    private static PlcReadSnapshotDto raw(int sequence,boolean online) {
        var at=Instant.parse("2026-12-03T07:19:11.633Z").plusMillis(sequence);
        var point=new PlcReadSnapshotDto.PointValue("p","ropeTension",1,"r","s","w","kg",null,
                new BigDecimal("21.45"),true,new BigDecimal("2145"),at);
        if (sequence == 4199) return new PlcReadSnapshotDto("plc-test", true, sequence, at, List.of(), false, null,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME, "s1", 1L, null,
                        Set.of(PlcReadGroup.RUN_STATE), null, 1L));
        return new PlcReadSnapshotDto("plc-test",online,sequence,at,online?List.of(point):List.of(),false,null,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,"s1",1L,null));
    }
    static Message<PlcReadSnapshotDto> msg(int seq,boolean online) {
        return Message.create(null,"plc-test",Message.Type.DEVICE_SNAPSHOT,0,null,raw(seq,online));
    }
    @Test void persistenceRequiresBothExplicitSwitches() {
        var workers=mock(BackgroundWorkerRegistrar.class);
        when(workers.registerDedicatedPeriodic(anyString(),any(),any())).thenReturn(true);
        var context=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(com.fasterxml.jackson.databind.ObjectMapper.class,()->JsonMapper.builder().findAndAddModules().build())
                .withBean(BackgroundWorkerRegistrar.class,()->workers)
                .withPropertyValues("cleaning.plc.history-directory="+temp.toString())
                .withUserConfiguration(PlcHistorySpool.class);
        context.run(c->assertTrue(c.getBeansOfType(PlcHistorySpool.class).isEmpty()));
        context.withPropertyValues("cleaning.plc.enabled=true")
                .run(c->assertTrue(c.getBeansOfType(PlcHistorySpool.class).isEmpty()));
        context.withPropertyValues("cleaning.plc.history-spool-enabled=true","cleaning.plc.enabled=false")
                .run(c->assertTrue(c.getBeansOfType(PlcHistorySpool.class).isEmpty()));
        context.withPropertyValues("cleaning.plc.enabled=true","cleaning.plc.history-spool-enabled=true")
                .run(c->assertEquals(1,c.getBeansOfType(PlcHistorySpool.class).size()));
    }
    @Test void blockedHistoryCrosses4096AndNewRealtimeStillArrives() throws Exception {
        var buffer=new PlcMessageBuffer();
        try(var disk=open(0)) {
            ReflectionTestUtils.setField(buffer,"historySpool",disk);
            for(int i=1;i<=4200;i++) {
                assertTrue(buffer.hasSnapshotCapacity());
                buffer.offerSnapshot(raw(i,i!=100));
                if (i % 128 == 0) {
                    disk.writeCycle();
                    assertEquals(i, buffer.takeSnapshots().get(0).payload().sequence());
                }
                if (i == 4199) assertEquals(4198, buffer.takeSnapshots().get(0).payload().sequence());
            }
            disk.writeCycle();
            assertEquals(4200,buffer.takeSnapshots().get(0).payload().sequence());
            assertEquals(4200,disk.diskCount()); assertEquals(0,disk.stagingCount());
            assertTrue(buffer.hasPendingCommunication("plc-test"));
        }
        try(var reopened=open(0)) {
            for(int i=1;i<=4200;i++) {
                var row=reopened.peek(); assertEquals(raw(i,i!=100),row.payload());
                assertEquals(row.messageId(),reopened.peek().messageId());
                reopened.begin(row.messageId());
                reopened.complete(row.messageId());
            }
            assertNull(reopened.peek()); assertFalse(reopened.pending()); assertEquals(0,reopened.diskCount());
        }
        try(var again=open(0)) { assertNull(again.peek()); }
        try(var files=Files.list(temp)) {
            assertTrue(files.anyMatch(f->f.getFileName().toString().matches("\\d{19}-\\d{19}\\.json")));
        }
    }
    @Test void offlineHeadIsRetriedBeforeRecoveryAndRawForceDoesNotRequireHeight() throws Exception {
        try(var spool=open(0)) {
            spool.offer(msg(2,false)); spool.offer(msg(3,true)); spool.writeCycle();
            var offline=spool.peek(); assertFalse(offline.payload().online());
            spool.begin(offline.messageId());
            // Simulated unavailable downstream: it returns without calling complete.
            assertEquals(offline,spool.peek()); assertEquals(2,spool.diskCount());
            assertThrows(IllegalStateException.class,()->spool.complete("different"));
            spool.complete(offline.messageId()); var online=spool.peek();
            assertEquals(3,online.payload().sequence());
            assertEquals(new BigDecimal("2145"),online.payload().points().get(0).rawValue());
            spool.begin(online.messageId()); spool.complete(online.messageId()); assertNull(spool.peek());
        }
    }
    @Test void unstartedHeadCanResumeAfterRestartWhenPrerequisitesWereMissing() throws Exception {
        var one = msg(1, true);
        try (var spool = open(0)) {
            spool.offer(one);
            spool.writeCycle();
            assertEquals(one, spool.peek());
            assertFalse(Files.exists(temp.resolve("dispatch.json")));
        }
        try (var recovered = open(0)) {
            assertEquals(one, recovered.peek());
            recovered.begin(one.messageId());
            recovered.complete(one.messageId());
            assertNull(recovered.peek());
        }
    }
    @Test void ambiguousDispatchAtShutdownDoesNotDuplicatePossibleBusinessSideEffects() throws Exception {
        try(var spool=open(0)) { spool.offer(msg(1,true)); spool.writeCycle(); spool.begin(spool.peek().messageId()); }
        try(var recovered=open(0)) {
            recovered.offer(msg(2,true)); recovered.writeCycle();
            assertThrows(IllegalStateException.class,recovered::peek); assertEquals(2,recovered.diskCount());
        }
    }
    @Test void diskFailureRetainsMemoryHeadAndOriginalIdentityUntilRetry() throws Exception {
        try(var spool=open(0)) {
            var one=msg(1,true); spool.offer(one);
            var obstacle=temp.resolve("0000000000000000001-0000000000000000001.json.part");
            Files.createDirectory(obstacle);
            assertThrows(IllegalStateException.class,spool::writeCycle);
            assertFalse(spool.capacity()); assertEquals(1,spool.stagingCount()); assertNull(spool.peek());
            var edge=msg(2,false); spool.offer(edge); // A critical read can generate an offline edge despite backpressure.
            Files.delete(obstacle); spool.writeCycle(); assertTrue(spool.capacity());
            assertEquals(one,spool.peek()); spool.begin(one.messageId()); spool.complete(one.messageId());
            assertEquals(1,spool.stagingCount()); spool.writeCycle();
            assertEquals(edge,spool.peek()); spool.begin(edge.messageId()); spool.complete(edge.messageId());
        }
    }
    @Test void saturatedMemoryStillPublishesLatestAndDoesNotEvictUnacknowledgedHistory() {
        var b=new PlcMessageBuffer();
        for(int i=1;i<=4100;i++) b.offerSnapshot(raw(i,true));
        assertFalse(b.hasSnapshotCapacity());
        assertEquals(4100,b.takeSnapshots().get(0).payload().sequence());
        assertTrue(b.takeSnapshots().isEmpty());
        for(int i=1;i<=4096;i++) {
            var head=b.peekOrderedSnapshot();
            assertEquals(i,head.payload().sequence());
            b.completeSnapshot(head.messageId());
        }
        b.offerSnapshot(raw(4101,true));
        assertEquals(4101,b.peekOrderedSnapshot().payload().sequence());
    }

    @Test void insufficientSpaceRetainsPendingHistoryAndBoundsMemory() throws Exception {
        var spool = open(Long.MAX_VALUE);
        var first = msg(1, true);
        spool.offer(first);
        assertThrows(IllegalStateException.class, spool::writeCycle);
        assertFalse(spool.capacity());
        for (int sequence = 2; sequence <= 4097; sequence++) spool.offer(msg(sequence, false));
        assertEquals(4096, spool.stagingCount());
        assertEquals(0, spool.diskCount());
        assertEquals(Set.of("plc-test"), spool.pendingSources());
        assertThrows(IllegalStateException.class, spool::close);
        try (var reopened = open(0)) {
            assertNull(reopened.peek());
            assertTrue(reopened.capacity());
        }
    }
    @Test @EnabledOnOs(OS.WINDOWS) void lockedDispatchFileRetriesWithoutCallingTheConsumerAgain() throws Exception {
        var one=msg(1,true); var two=msg(2,true);
        try(var disk=open(0)) {
            disk.offer(one); disk.offer(two); disk.writeCycle(); assertEquals(one,disk.peek());
            disk.begin(one.messageId());
            var path=temp.resolve("dispatch.json");
            try(var locked=FileChannel.open(path,StandardOpenOption.READ,com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                assertThrows(IllegalStateException.class,()->disk.complete(one.messageId()));
                assertEquals(2,disk.diskCount()); assertTrue(Files.exists(temp.resolve("dispatch.json.part")));
            }
            assertEquals(two,disk.peek()); assertEquals(1,disk.diskCount()); // Re-checkpoints the first result without re-dispatch.
            disk.begin(two.messageId());
            var executor=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            try(var locked=FileChannel.open(path,StandardOpenOption.READ,com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                var release=executor.schedule(()->{locked.close();return null;},150,java.util.concurrent.TimeUnit.MILLISECONDS);
                disk.complete(two.messageId()); release.get(2,java.util.concurrent.TimeUnit.SECONDS);
            } finally { executor.shutdownNow(); }
            assertNull(disk.peek()); assertEquals(0,disk.diskCount());
        }
    }
    @Test void nonSharingIoErrorsAreNeverRetried() {
        var n=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(FileAlreadyExistsException.class,()->PlcHistorySpool.retrySharing(()->{
            n.incrementAndGet(); throw new FileAlreadyExistsException("keep-existing-segment");
        })); assertEquals(1,n.get());
    }
    @Test @EnabledOnOs(OS.WINDOWS) void localizedSharingViolationsRetryWithinBudgetAndRespectInterrupts() throws Exception {
        var n=new java.util.concurrent.atomic.AtomicInteger();
        PlcHistorySpool.retrySharing(()->{
            if(n.incrementAndGet()<3) throw new FileSystemException("staging",null,"另一个程序正在使用此文件，进程无法访问。");
        });
        assertEquals(3,n.get());
        try {
            Thread.currentThread().interrupt();
            assertThrows(AccessDeniedException.class,()->PlcHistorySpool.retrySharing(()->{throw new AccessDeniedException("blocked");}));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }
    @Test void refusesSecondWriterAndRetainsInterruptedFileForReconciliation() throws Exception {
        try(var first=open(0)) { assertThrows(Exception.class,()->open(0)); }
        var unfinished=temp.resolve("0000000000000000001-0000000000000000001.json.part");
        Files.writeString(unfinished,"truncated");
        assertThrows(java.io.IOException.class,()->open(0));
        assertEquals("truncated",Files.readString(unfinished));
    }
}
