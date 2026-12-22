package com.company.project.info.buffer.plc;

import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.company.project.info.buffer.plc.PlcHistorySpoolTest.msg;
import static com.company.project.info.buffer.plc.PlcSegmentArchive.*;

class PlcSegmentRetentionTest {
    private Path temp;
    private final JsonMapper mapper=JsonMapper.builder().findAndAddModules().build();
    private final BackgroundWorkerRegistrar workers=mock(BackgroundWorkerRegistrar.class);
    private final Instant initial=Instant.now().plusSeconds(300);
    private final Instant mature=initial.plus(Duration.ofHours(2));
    private Path dir,root;
    private PlcHistorySpool spool;
    private PlcSegmentRetention job;
    private PlcSegmentArchive archive;
    @BeforeEach void init() throws Exception {
        temp=Files.createTempDirectory("plc-retention-ut-");
        dir=temp.resolve("plc-ordered");root=temp.resolve("plc-ordered-archive");
        open();
    }
    private void open() throws Exception {
        spool=new PlcHistorySpool(dir.toString(),0,mapper,workers);
        job=new PlcSegmentRetention(spool,workers,mapper,"ARCHIVE",2,7);
        job.travelDirectory(temp.toString());
        archive=new PlcSegmentArchive(spool,mapper,root,()->true);
    }
    @AfterEach void close() throws Exception {
        if(spool!=null)spool.close();
        if(temp!=null)PlcHistorySpoolTest.removeTestDirectory(temp);
    }
    private Path file(int first,int last){return dir.resolve(String.format(Locale.ROOT,"%019d-%019d.json",first,last));}
    private void write(int first,int last){
        for(int n=first;n<=last;n++)assertTrue(spool.offer(msg(n,true)));
        spool.writeCycle();
    }
    private void ack(){
        var id=spool.peek().messageId();spool.begin(id);spool.complete(id);
    }
    private Path packed() throws Exception {
        try(var paths=Files.walk(root)){return paths.filter(p->p.toString().endsWith(".tar.gz")).findFirst().orElseThrow();}
    }
    @Test void graceStartsAtConfirmationAndRestartDoesNotReplayArchivedRows() throws Exception {
        write(1,1);write(2,3);write(4,4);ack();ack();
        var first=Files.readAllBytes(file(1,1));
        Files.setLastModifiedTime(file(1,1),java.nio.file.attribute.FileTime.from(Instant.EPOCH));
        assertEquals(0,job.run(initial).removed());
        assertEquals(0,job.run(mature.minusMillis(1)).removed());
        assertEquals(1,job.run(mature).removed());
        assertFalse(Files.exists(file(1,1)));
        assertTrue(Files.exists(file(2,3)));assertTrue(Files.exists(file(4,4)));
        try(var in=new TarArchiveInputStream(new GZIPInputStream(Files.newInputStream(packed())))){
            assertEquals(file(1,1).getFileName().toString(),in.getNextEntry().getName());
            assertArrayEquals(first,in.readAllBytes());
            assertEquals(MANIFEST,in.getNextEntry().getName());
            var m=mapper.readValue(in.readAllBytes(),Manifest.class);
            assertEquals(1,m.entries().size());assertEquals("plc-test",m.sources().get(0).source());
        }
        spool.close();open();
        assertEquals(2,spool.diskCount());assertEquals(3,spool.peek().payload().sequence());
        ack();ack();
        assertEquals(0,job.run(mature.plusSeconds(5)).removed());
        assertEquals(1,job.run(mature.plusSeconds(7205)).removed());
        assertTrue(Files.exists(file(4,4)));
        spool.close();open();assertNull(spool.peek());
        write(5,5);assertEquals(5,spool.peek().payload().sequence());
    }
    @Test void previewAndHoldsPreserveOriginalsAndForeignFiles() throws Exception {
        write(1,1);write(2,2);write(3,3);ack();ack();ack();
        Files.createFile(dir.resolve(file(1,1).getFileName()+".keep"));
        Files.writeString(dir.resolve("other.json"),"keep");
        var checkpoint=Files.readAllBytes(dir.resolve("dispatch.json"));
        job.run(initial);
        var preview=new PlcSegmentRetention(spool,workers,mapper,"PREVIEW",2,7);
        assertEquals(1,preview.run(mature).eligible());
        assertTrue(Files.exists(file(2,2)));
        assertEquals(1,job.run(mature).removed());
        assertTrue(Files.exists(file(1,1)));assertTrue(Files.exists(file(3,3)));
        assertEquals("keep",Files.readString(dir.resolve("other.json")));
        assertTrue(Files.exists(dir.resolve("owner.lock")));
        assertArrayEquals(checkpoint,Files.readAllBytes(dir.resolve("dispatch.json")));
        var later=mature.plus(Duration.ofDays(8));
        assertEquals(1,job.inventory(later).expired());assertTrue(Files.exists(packed()));
        Files.createFile(Path.of(packed()+".keep"));
        assertEquals(1,job.inventory(later).held());assertEquals(0,job.inventory(later).expired());
    }
    @Test void unresolvedInFlightStopsMaintenance() throws Exception {
        write(1,1);write(2,2);write(3,3);ack();ack();job.run(initial);
        spool.begin(spool.peek().messageId());spool.close();open();
        assertThrows(java.io.IOException.class,()->job.run(mature));
        assertTrue(Files.exists(file(1,1)));
    }
    @Test void damagedProgressOrRegressedClockCannotRetireData() throws Exception {
        write(1,1);write(2,2);ack();ack();job.run(initial);
        assertThrows(java.io.IOException.class,()->job.run(initial.minusSeconds(1)));
        Files.writeString(dir.resolve("dispatch.json"),"{");
        assertThrows(java.io.IOException.class,()->job.run(mature));
        assertTrue(Files.exists(file(1,1)));
    }
    @Test void corruptSourceDoesNotPublishAndDiskPressureKeepsFiles() throws Exception {
        write(1,1);write(2,2);ack();ack();job.run(initial);
        spool.close();
        spool=new PlcHistorySpool(dir.toString(),Long.MAX_VALUE,mapper,workers);
        job=new PlcSegmentRetention(spool,workers,mapper,"ARCHIVE",2,7);
        assertThrows(java.io.IOException.class,()->job.run(mature));
        assertTrue(Files.exists(file(1,1)));
        spool.close();open();
        Files.writeString(file(1,1),"{}");
        assertThrows(java.io.IOException.class,()->job.run(mature));
        assertTrue(Files.exists(file(1,1)));
    }
    private void interrupted() throws Exception {
        write(1,1);write(2,2);write(3,3);ack();ack();ack();job.run(initial);
        var tool=new PlcSegmentArchive(spool,mapper,root,()->Files.exists(file(1,1)));
        var batch=new ArrayList<Part>();
        for(int i=1;i<=2;i++)batch.add(part(file(i,i),Files.size(file(i,i))));
        assertThrows(java.io.IOException.class,()->tool.pack(batch,mature,3));
        assertFalse(Files.exists(file(1,1)));assertTrue(Files.exists(file(2,2)));
        assertTrue(Files.exists(root.resolve("pending.json")));
    }
    @Test void interruptedRemovalResumesAfterRestartWithoutRepacking() throws Exception {
        interrupted();Path original=packed();spool.close();open();
        assertEquals(1,job.run(mature.plusSeconds(1)).removed());
        assertFalse(Files.exists(file(2,2)));assertTrue(Files.exists(file(3,3)));
        assertFalse(Files.exists(root.resolve("pending.json")));
        assertEquals(original,packed());assertEquals(1,job.inventory(mature.plusSeconds(2)).files());
        assertEquals(0,job.run(mature.plusSeconds(3)).removed());
    }
    @Test void damagedArchiveKeepsRemainingOriginal() throws Exception {
        interrupted();Files.writeString(packed(),"broken");
        assertThrows(java.io.IOException.class,()->job.run(mature.plusSeconds(1)));
        assertTrue(Files.exists(file(2,2)));assertTrue(Files.exists(root.resolve("pending.json")));
    }
    private static List<com.company.project.domain.bo.plc.ArchiveSettlement> healthy(){
        return Arrays.stream(com.company.project.domain.bo.plc.ArchiveSettlement.Stage.values()).map(stage->{
            var check=mock(com.company.project.domain.bo.plc.ArchiveSettlement.class);
            when(check.archiveStage()).thenReturn(stage);
            when(check.checkpoints()).thenReturn(List.of(new com.company.project.domain.bo.plc.ArchiveSettlement.Commit(
                    "plc-test","processor","committed-task",12)));
            when(check.stillCommitted(any())).thenReturn(true);
            when(check.settledForArchive()).thenReturn(true);
            return check;
        }).toList();
    }
    private void processed(){
        var id=spool.peek().messageId();spool.begin(id);spool.complete(id,true);
    }
    private Path prepare(boolean handled)throws Exception{
        write(1,2);write(3,3);
        if(handled){processed();processed();}else{ack();ack();}
        processed();job.checks=healthy();job.run(initial);
        assertEquals(1,job.run(mature).removed());
        return packed();
    }
    private Instant expired(){return mature.plus(Duration.ofDays(7));}
    @Test void checksAndSevenFullDaysRequiredAndAuditSurvivesRestart()throws Exception{
        var file=prepare(true);
        job.review(expired());assertTrue(Files.exists(file)); // no proof yet
        var checks=healthy();
        job.checks=checks.subList(1,checks.size());
        assertNotNull(job.certify(mature));
        job.checks=checks;
        for(var check:checks){
            when(check.settledForArchive()).thenReturn(false);
            assertNotNull(job.certify(mature));
            assertFalse(Files.exists(Path.of(file+".business.json")));
            when(check.settledForArchive()).thenReturn(true);
        }
        assertNull(job.certify(mature));
        assertTrue(Files.exists(Path.of(file+".business.json")));
        spool.close();open();job.checks=healthy();
        job.review(expired().minusMillis(1));assertTrue(Files.exists(file));
        job.purgeEnabled=false;job.review(expired());assertTrue(Files.exists(file));
        job.purgeEnabled=true;
        var preview=new PlcSegmentRetention(spool,workers,mapper,"PREVIEW",2,7);
        preview.checks=healthy();preview.review(expired());assertTrue(Files.exists(file));
        var db=job.checks.get(job.checks.size()-1);
        when(db.stillCommitted(any())).thenReturn(false);
        job.review(expired());assertTrue(Files.exists(file));
        when(db.settledForArchive()).thenThrow(new IllegalStateException("offline"));
        assertEquals(1,job.review(expired()).unverified());assertTrue(Files.exists(file));
        job.checks=healthy();job.review(expired());
        assertFalse(Files.exists(file));assertTrue(Files.exists(file(3,3)));
        assertTrue(Files.readString(Path.of(file+".purge.json")).contains("已清除"));
        assertEquals(0,job.review(expired()).files());
        write(4,4);assertEquals(4,spool.peek().payload().sequence());
    }
    @Test void legacyRequiresExplicitDigestBoundBusinessProof()throws Exception{
        var file=prepare(false);job.certify(mature);job.review(expired());
        assertTrue(Files.exists(file));
        var proof=Path.of(file+".business.json");
        assertFalse(Files.exists(proof));
        for(var bad:List.of("{}", "{\"allHandled\":true}",mapper.writeValueAsString(
                new PlcArchiveClearance.Business(1,"other","review","checked",mature.toEpochMilli(),true,true,true,null)))){
            Files.writeString(proof,bad);job.review(expired());assertTrue(Files.exists(file));
        }
        for(boolean complete:List.of(false,true)){
            mapper.writeValue(proof.toFile(),new PlcArchiveClearance.Business(1,hash(file),"review","source/session and commit review",
                    mature.toEpochMilli(),true,complete,true,null));
            job.review(expired());assertEquals(!complete,Files.exists(file));
        }
    }
    @Test void allHoldLevelsPendingAndChangedPackBlockPurge()throws Exception{
        var file=prepare(true);job.certify(mature);
        for(Path flag:List.of(temp.resolve("travel-2026-12-03.keep"),dir.resolve(".keep"),root.resolve(".keep"),file.getParent().resolve(".keep"),
                Path.of(file+".keep"),Path.of(file(1,2)+".keep"),root.resolve("pending.json"),file(1,2))){
            Files.createFile(flag);job.review(expired());assertTrue(Files.exists(file));Files.delete(flag);
        }
        Files.writeString(file,"damaged");
        assertEquals(1,job.review(expired()).unverified());assertTrue(Files.exists(file));
    }
    @Test void missingOneDispatchOrChangingOriginalCannotProduceProof()throws Exception{
        write(1,2);write(3,3);write(4,4);
        processed();ack();processed();processed();
        Files.writeString(file(3,3)," ",StandardOpenOption.APPEND);
        job.checks=healthy();job.run(initial);assertEquals(2,job.run(mature).removed());
        job.certify(mature);job.review(expired());
        assertEquals(2,job.inventory(expired()).files());
        try(var paths=Files.walk(root)){assertFalse(paths.anyMatch(p->p.toString().endsWith(".business.json")));}
    }
    @Test void interruptedProcessCannotCertifyPastDispatchByInference()throws Exception{
        var file=prepare(true);spool.close();open();job.checks=healthy();
        job.certify(mature);job.review(expired());assertTrue(Files.exists(file));
        assertFalse(Files.exists(Path.of(file+".business.json")));
    }
    @Test void delayedResumeRestartsFullRetentionPeriod()throws Exception{
        interrupted();job.run(expired());
        assertEquals(0,job.inventory(expired()).expired());
        assertEquals(1,job.inventory(expired().plus(Duration.ofDays(7))).expired());
    }
    @Test void springRegistersSeparateWorkerAndHonorsPurgeSwitch(){
        when(workers.registerDedicatedPeriodic(anyString(),any(),any())).thenReturn(true);
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withPropertyValues("cleaning.plc.enabled=true","cleaning.plc.history-spool-enabled=true",
                        "cleaning.plc.history-directory="+temp.resolve("context").toString().replace('\\','/'),
                        "cleaning.plc.segment-retention.purge-enabled=false")
                .withBean(com.fasterxml.jackson.databind.ObjectMapper.class,()->mapper)
                .withBean(BackgroundWorkerRegistrar.class,()->workers)
                .withUserConfiguration(PlcHistorySpool.class,PlcSegmentRetention.class)
                .run(context->{
                    assertNull(context.getStartupFailure());
                    assertFalse(context.getBean(PlcSegmentRetention.class).purgeEnabled);
                    verify(workers).registerDedicatedPeriodic(eq("plc-segment-retention"),any(),eq(Duration.ofMinutes(1)));
                });
        verify(workers).unregister("plc-segment-retention");
    }
    @Test void slowDatabaseCheckDoesNotOwnTheQueueOrBlockDelivery()throws Exception{
        var file=prepare(true);
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var db=job.checks.get(job.checks.size()-1);
        when(db.settledForArchive()).thenAnswer(call->{
            entered.countDown();
            if(!release.await(15,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("timeout");
            return false;
        });
        var background=java.util.concurrent.Executors.newSingleThreadExecutor();
        try{
            var check=background.submit(()->job.certify(mature));
            try{
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                write(4,6);processed();processed();processed();assertNull(spool.peek());
            }finally{release.countDown();}
            assertNotNull(check.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(Files.exists(Path.of(file+".business.json")));
        }finally{background.shutdownNow();}
    }
    @Test void anUnrelatedDatabaseSourceCannotCertifyThisPack()throws Exception{
        var file=prepare(true);
        var db=job.checks.get(job.checks.size()-1);
        when(db.checkpoints()).thenReturn(List.of(new com.company.project.domain.bo.plc.ArchiveSettlement.Commit(
                "different-plc","processor","task",111)));
        assertNotNull(job.certify(mature));
        assertFalse(Files.exists(Path.of(file+".business.json")));
    }
    @Test void changedOriginalIsNeverRetired() throws Exception {
        interrupted();Files.writeString(file(2,2),"changed");
        assertThrows(java.io.IOException.class,()->job.run(mature.plusSeconds(1)));
        assertEquals("changed",Files.readString(file(2,2)));
    }
}
