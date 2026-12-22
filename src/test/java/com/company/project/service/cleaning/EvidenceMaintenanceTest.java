package com.company.project.service.cleaning;

import com.company.project.domain.bo.plc.ArchiveSettlement;
import com.company.project.info.buffer.plc.PlcHistorySpool;
import com.company.project.info.thread.core.BackgroundWorkerRegistrar;
import com.company.project.repository.cleaning.EvidenceCommitCheck;
import com.company.project.repository.cleaning.EvidenceCommitCheck.Acquisition;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvidenceMaintenanceTest {
    @TempDir Path root;
    private static final String DAY="2026-12-05",STAMP="2026-12-04T18:00:00Z";
    private static final Instant NOW=Instant.parse("2026-12-13T16:00:00Z");
    private static final String ID="12345678-1234-1234-1234-123456789abc",RUN="RUN-"+ID;
    private final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
    private final DefaultListableBeanFactory beans=new DefaultListableBeanFactory();
    private final EvidenceCommitCheck db=mock(EvidenceCommitCheck.class);
    private final PlcHistorySpool plc=mock(PlcHistorySpool.class);
    private final BackgroundWorkerRegistrar workers=mock(BackgroundWorkerRegistrar.class);
    private Path source,archive,backup,travel,detail,owned,csv,diagnostics;
    private ForceDetailSpool spool;
    private EvidenceMaintenance job;
    private boolean externalTemp;
    private String zip(){return "evidence-"+DAY+".zip";}

    @BeforeEach void before()throws Exception {
        root=root.toRealPath();
        source=Files.createDirectory(root.resolve("evidence"));
        archive=root.resolve("archive");
        diagnostics=root.resolve("csv");
        backup=Files.createDirectory(root.resolve("backup"));
        spool=new ForceDetailSpool(mapper,source.toString());
        beans.registerSingleton("queue",plc);
        when(plc.settledForEvidence()).thenReturn(true);
        when(db.idle()).thenReturn(true);
        for(var stage:ArchiveSettlement.Stage.values()){
            var s=mock(ArchiveSettlement.class);
            when(s.archiveStage()).thenReturn(stage);
            when(s.settledForArchive()).thenReturn(true);
            beans.registerSingleton(stage.name(),s);
        }
        Files.createDirectories(diagnostics.resolve("source-cGxj/"+DAY));
        travel=source.resolve("travel-"+DAY+"-"+ID+".jsonl.gz");
        detail=source.resolve("detail-"+DAY+"-"+ID+".jsonl");
        owned=source.resolve("owned-"+ForceDetailSpool.key(RUN)+"-"+ID+".jsonl");
        csv=diagnostics.resolve("source-cGxj/"+DAY+"/test.csv");
        seed();
        job=create(db,true,backup.toString());
    }

    private EvidenceMaintenance create(EvidenceCommitCheck database,boolean enabled,String copy) {
        var settings=new EvidenceMaintenance.Settings(true,enabled,source.toString(),archive.toString(),copy,7,7,0,false);
        return new EvidenceMaintenance(settings,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,database,mapper,diagnostics.toString(),7);
    }
    private EvidenceMaintenance direct(EvidenceCommitCheck database,boolean enabled,int days) {
        var settings=new EvidenceMaintenance.Settings(true,enabled,source.toString(),null,null,days,days,0,true);
        return new EvidenceMaintenance(settings,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,database,mapper,diagnostics.toString(),days);
    }
    @Test void organizedAndLegacyFilesShareOneValidationAndProtectionBoundary() throws Exception {
        travel=Files.move(travel,EvidenceLayout.destination(source,"travel",java.time.LocalDate.parse(DAY),travel.getFileName().toString()));
        owned=Files.move(owned,EvidenceLayout.destination(source,"owned",null,owned.getFileName().toString()));
        Path hold=Files.createFile(source.resolve("travel-"+DAY+".keep"));
        assertEquals(0,direct(db,true,1).maintain(NOW,true).deleted);
        Files.delete(hold);
        assertEquals(3,direct(db,false,1).maintain(NOW,true).eligible);
        assertEquals(3,direct(db,true,1).maintain(NOW,true).deleted);
        assertFalse(Files.exists(travel)||Files.exists(detail)||Files.exists(owned));
    }
    @Test void duplicateNamesAcrossVersionsCannotAuthorizeRemoval() throws Exception {
        var copy=Files.copy(detail,EvidenceLayout.destination(source,"detail",java.time.LocalDate.parse(DAY),detail.getFileName().toString()));
        assertEquals(0,direct(db,true,1).maintain(NOW,true).deleted);
        assertTrue(Files.exists(detail)&&Files.exists(copy));
    }

    private void age(Path path)throws IOException { Files.setLastModifiedTime(path,FileTime.from(Instant.EPOCH.plusSeconds(86400))); }
    private void seed()throws IOException {
        var raw=mapper.createObjectNode().put("deviceId","plc").put("online",true).put("sampledAt",STAMP).put("sequence",5);
        raw.putObject("acquisition").put("sessionId","s").put("group","RUNTIME");
        var points=raw.putArray("points");
        var frame=mapper.createObjectNode().put("sampleKey","s:5").put("recordCode",RUN).put("sequence",5).put("sampledAt",STAMP);
        frame.set("raw",raw);
        var sample=frame.putObject("sample");
        var winches=sample.putArray("winches");
        var ropes=sample.putArray("ropes");
        var details=frame.putObject("detailPoints");
        StringBuilder header=new StringBuilder("采集序号,采集会话,来源,轮次标识");
        for(int i=1;i<=4;i++) {
            String w="W"+i;
            winches.addObject().put("winchId",w).put("torqueValid",true).put("torqueKg",100);
            points.addObject().put("field","winchTorque").put("winchId",w).put("rawValue",1000);
            points.addObject().put("field","encoderCount").put("index",i).put("rawValue",i);
            var sensors=details.putObject(""+i).put("height",2).put("speed",1).put("servo",true).put("motion","UP").putArray("sensors");
            for(int j=i*2-1;j<=i*2;j++) {
                String s="S"+j;
                sensors.add(s);
                ropes.addObject().put("winchId",w).put("sensorId",s).put("valid",true).put("tension",100);
                points.addObject().put("field","ropeTension").put("sensorId",s).put("winchId",w).put("rawValue",1000);
            }
            header.append(",轴").append(i).append("_编码器原值（D54）");
        }
        Files.writeString(csv,header+"\n5,s,plc,"+RUN+",1,2,3,4\n");
        Files.writeString(detail,mapper.writeValueAsString(Map.of("key","plc/s:5/"+RUN,"frame",frame,
                "decision","CANDIDATE","slot",1,"detail",details.get("1")))+"\n");
        Files.writeString(owned,frame+"\n");
        try(var z=new GZIPOutputStream(Files.newOutputStream(travel))){
            z.write(mapper.writeValueAsBytes(Map.of("sample",raw,"run",RUN,"key","plc/s/5/"+STAMP+"/RUNTIME")));z.write('\n');
        }
        for(var file:List.of(travel,owned,detail,csv))age(file);
    }

    @AfterEach void finish()throws IOException {
        spool.closeTravel();
        if(externalTemp){Files.deleteIfExists(backup.resolve(zip()));Files.deleteIfExists(backup);}
    }
    private void assertKept() {
        for(var path:List.of(owned,detail,travel,csv))assertTrue(Files.isRegularFile(path),path.toString());
    }
    private void prepare() {
        var r=job.maintain(NOW,false);
        assertEquals(3,r.archived,r.reason);assertKept();
    }
    private void secondVolume() throws IOException {
        // 使用真实不同文件系统，不模拟独立性检查。仅新建一次性测试目录。
        var paths=new ArrayList<Path>();
        if(System.getenv("TEMP")!=null)paths.add(Path.of(System.getenv("TEMP")));
        paths.add(Path.of("target"));
        paths.add(Path.of("/dev/shm"));
        for(var path:paths){
            if(Files.isDirectory(path) && Files.isWritable(path)
                    && !Files.getFileStore(path).equals(Files.getFileStore(source))) {
                backup=Files.createTempDirectory(path,"evidence-copy-test-").toRealPath();
                externalTemp=true;
                Files.copy(archive.resolve(zip()),backup.resolve(zip()));
                job=create(db,true,backup.toString());return;
            }
        }
        Assumptions.abort("需要另一独立临时卷来验证实际清理");
    }
    @Test void dailyOnlyAndNoImmediateCleanup() {
        when(workers.registerDedicatedDaily(anyString(),any(),any(),any())).thenReturn(true);
        job.start();
        verify(workers).registerDedicatedDaily(anyString(),any(),eq(LocalTime.of(2,30)),eq(EvidenceDay.ZONE));
        verify(workers).registerDedicatedDaily(anyString(),any(),eq(LocalTime.of(3,15)),eq(EvidenceDay.ZONE));
        verifyNoInteractions(db);
        assertKept();
        job.stop();
    }
    @Test void registeringLocalSettingsDoesNotTouchEvidence() {
        when(workers.registerDedicatedDaily(anyString(),any(),any(),any())).thenReturn(true);
        try(var context=new AnnotationConfigApplicationContext()) {
            String prefix="cleaning.history.evidence-retention.";
            TestPropertyValues.of("cleaning.history.runtime-enabled=true",prefix+"enabled=true",
                    prefix+"cleanup-enabled=true",prefix+"source-directory="+source,
                    prefix+"archive-directory="+archive,prefix+"backup-directory=",
                    prefix+"detail-days=7",prefix+"owned-days=7",prefix+"reserve-bytes=10737418240")
                    .applyTo(context);
            context.getBeanFactory().registerSingleton("workers",workers);
            context.getBeanFactory().registerSingleton("spool",spool);
            context.getBeanFactory().registerSingleton("db",db);
            context.getBeanFactory().registerSingleton("mapper",mapper);
            context.register(EvidenceMaintenance.class);
            context.refresh();
            assertTrue(context.getBean(EvidenceMaintenance.Settings.class).cleanupEnabled());
            verify(workers,times(2)).registerDedicatedDaily(anyString(),any(),any(),any());
            verifyNoInteractions(db);
            assertKept();
        }
        verify(workers,times(2)).unregister(anyString());
    }
    @Test void realRemovalOnlyAfterIndependentRestoreAndNoRepeat()throws Exception {
        var inputs=List.of(owned,detail,travel);
        Map<String,byte[]> bytes=new HashMap<>();
        for(var file:inputs)bytes.put(file.getFileName().toString(),Files.readAllBytes(file));
        prepare();secondVolume();
        var r=job.maintain(NOW,true);
        assertEquals(3,r.deleted,r.reason);
        assertEquals(bytes.values().stream().mapToLong(b->b.length).sum(),r.released);
        for(var file:inputs) assertFalse(Files.exists(file));
        assertTrue(Files.exists(csv));
        for(Path copy:List.of(backup,archive))try(var z=new java.util.zip.ZipFile(copy.resolve(zip()).toFile())){
            for(var e:bytes.entrySet())assertArrayEquals(e.getValue(),z.getInputStream(z.getEntry(e.getKey())).readAllBytes());
        }
        assertEquals(0,job.maintain(NOW,true).deleted);
    }
    @Test void missingOrSameVolumeBackupAndPreviewNeverDelete()throws Exception {
        prepare();
        assertEquals(3,create(db,false,"").maintain(NOW,true).eligible);
        assertEquals(0,create(db,true,"").maintain(NOW,true).deleted);
        assertEquals(0,job.maintain(NOW,true).deleted);
        Files.copy(archive.resolve(zip()),backup.resolve(zip()));
        var r=job.maintain(NOW,true);
        assertTrue(r.reason.contains("同盘"),r.reason);
        assertKept();
    }
    @Test void dbFailureOrUnconfirmedRunAfterBackupBlocksAllFiles()throws Exception {
        prepare();secondVolume();
        doThrow(new IllegalStateException("断连")).when(db).verify(any());
        assertEquals("断连",job.maintain(NOW,true).reason);
        assertKept();
    }
    @Test void queueOrUnresolvedStageBlocksArchive() {
        when(plc.settledForEvidence()).thenReturn(false);
        assertEquals(0,job.maintain(NOW,false).archived);
        when(plc.settledForEvidence()).thenReturn(true);
        when(beans.getBean("WRITES",ArchiveSettlement.class).settledForArchive()).thenReturn(false);
        assertEquals(0,job.maintain(NOW,false).archived);
        assertKept();
    }
    @Test void corruptArchiveOrCopyAndLastMinuteHold()throws Exception {
        prepare();secondVolume();
        Files.writeString(backup.resolve(zip()),"bad");
        assertEquals(0,job.maintain(NOW,true).deleted);
        Files.copy(archive.resolve(zip()),backup.resolve(zip()),StandardCopyOption.REPLACE_EXISTING);
        doAnswer(inv->{Files.createFile(source.resolve("travel-"+DAY+".keep"));return null;}).when(db).verify(any());
        assertEquals(0,job.maintain(NOW,true).deleted);
        assertKept();
    }
    @Test void corruptPrimaryKeepsOriginals()throws Exception {
        prepare();secondVolume();
        Files.writeString(archive.resolve(zip()),"bad");
        var r=job.maintain(NOW,true);
        assertEquals(0,r.deleted);
        assertTrue(r.reason.contains("ZipException"),r.reason);
        assertKept();
    }
    @Test void keepWindowMissingCsvAndRawMismatch()throws Exception {
        assertEquals(0,job.maintain(Instant.parse("2026-12-12T15:59:59Z"),false).archived);
        Files.writeString(csv,Files.readString(csv).replace("1,2,3,4","1,2,3,5"));age(csv);
        assertEquals(0,job.maintain(NOW,false).archived);
        Files.writeString(csv,"");age(csv);
        assertEquals(0,job.maintain(NOW,false).archived);assertKept();
    }
    @Test void crossDayRecoveryAndCorruptCheckpoint()throws Exception {
        Path cp=source.resolve("auto-test.json");
        Files.writeString(cp,"{\"source\":\"plc\",\"finished\":false,\"observedAt\":\"2026-12-04T15:59:00Z\"}");
        assertEquals(0,job.maintain(NOW,false).archived);
        Files.writeString(cp,"{");
        assertEquals(0,job.maintain(NOW,false).archived);
        assertKept();
    }
    @Test void laterModificationAndTruncatedJournalAreProtected()throws Exception {
        prepare();secondVolume();
        Files.writeString(owned,"{",StandardOpenOption.APPEND);age(owned);
        assertEquals(0,job.maintain(NOW,true).deleted);assertKept();
    }
    @Test void interruptedNextGzipMemberBlocksArchive()throws Exception {
        Files.write(travel,new byte[]{0x1f,(byte)0x8b},StandardOpenOption.APPEND);
        age(travel);
        var r=job.maintain(NOW,false);
        assertEquals(0,r.archived);
        assertEquals(1,r.held);
        assertKept();
    }
    @Test void concatenatedGzipAndMotionWithoutOwner()throws Exception {
        var raw=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(Files.readString(owned)).get("raw");
        raw.put("sequence",6);
        try(var z=new GZIPOutputStream(Files.newOutputStream(travel,StandardOpenOption.APPEND))) {
            z.write(mapper.writeValueAsBytes(Map.of("sample",raw,"run",RUN,"key","plc/s/6/"+STAMP+"/RUNTIME")));
            z.write('\n');
        }
        age(travel);
        prepare();
        raw.put("sequence",7);
        raw.withArray("points").addObject().put("field","winchUp").put("value",1);
        try(var z=new GZIPOutputStream(Files.newOutputStream(travel,StandardOpenOption.APPEND))) {
            z.write(mapper.writeValueAsBytes(Map.of("sample",raw,"key","plc/s/7/"+STAMP+"/RUNTIME")));
            z.write('\n');
        }
        age(travel);
        assertTrue(create(db,false,"").maintain(NOW,true).reason.contains("运动信号"));
        assertKept();
    }
    @Test void finishedCheckpointReferencingSourcePreventsRemoval()throws Exception {
        prepare();secondVolume();
        Files.writeString(source.resolve("auto-plc.json"),mapper.writeValueAsString(Map.of(
                "source","plc","session",detail.getFileName().toString(),"finished",true,"observedAt",STAMP)));
        var r=job.maintain(NOW,true);
        assertEquals(0,r.deleted);
        assertTrue(r.reason.contains("检查点引用"),r.reason);
        assertKept();
    }
    @Test void backupDisappearsDuringFinalDatabaseCheck()throws Exception {
        prepare();secondVolume();
        doNothing().doAnswer(call->{Files.delete(backup.resolve(zip()));return null;}).when(db).verify(any());
        var result=job.maintain(NOW,true);
        assertEquals(0,result.deleted);
        assertTrue(result.reason.contains("缺失"),result.reason);
        assertKept();
    }
    @Test void protectedDetailAndLowSpaceKeepAllFiles()throws Exception {
        var limited=new EvidenceMaintenance.Settings(true,true,source.toString(),archive.toString(),"",7,7,Long.MAX_VALUE,false);
        var guarded=new EvidenceMaintenance(limited,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,db,mapper,diagnostics.toString(),7);
        assertTrue(guarded.maintain(NOW,false).reason.contains("空间不足"));
        assertFalse(Files.exists(archive.resolve(zip())));
        prepare();secondVolume();
        Files.createFile(source.resolve("detail-"+DAY+".keep"));
        assertTrue(job.maintain(NOW,true).reason.contains("保留标记"));
        assertKept();
    }
    @Test void alteredEvidenceOfSameLengthEvenWithOldTimestampCannotBeReleased()throws Exception {
        prepare();secondVolume();
        String altered=Files.readString(owned).replaceFirst("1000","1090");
        assertNotEquals(Files.readString(owned),altered);
        Files.writeString(owned,altered);age(owned);
        var r=job.maintain(NOW,true);
        assertEquals(0,r.deleted);
        assertTrue(r.reason.contains("摘要不符"),r.reason);
        assertKept();
    }
    @Test void unverifiedSecondRunBlocksWholeDay()throws Exception {
        var second="RUN-"+UUID.randomUUID();
        Files.writeString(detail,Files.readString(detail).replace(RUN,second),StandardOpenOption.APPEND);
        age(detail);
        var r=job.maintain(NOW,false);
        assertTrue(r.reason.contains("缺少已归轮"),r.reason);
        assertEquals(0,r.archived);
        assertKept();
    }
    @Test void modeUnknownUsesDeviceKeyButUnownedCandidateBlocksDay()throws Exception {
        var line=mapper.readTree(Files.readString(detail));
        var frame=(com.fasterxml.jackson.databind.node.ObjectNode)line.get("frame");
        frame.remove("recordCode");
        frame.put("sampleKey","plc:5");
        Files.writeString(detail,mapper.writeValueAsString(Map.of("key","plc/plc:5/null","frame",frame,
                "decision","MODE_UNCONFIRMED"))+"\n",StandardOpenOption.APPEND);
        age(detail);
        prepare();
        frame.put("sampleKey","s:5");
        Files.writeString(detail,mapper.writeValueAsString(Map.of("key","plc/s:5/null","frame",frame,
                "decision","CANDIDATE","slot",1,"detail",frame.get("detailPoints").get("1")))+"\n",StandardOpenOption.APPEND);
        age(detail);
        assertTrue(create(db,false,"").maintain(NOW,true).reason.contains("未归属"));
        assertKept();
    }
    private Path candidateFrame(int seq,Set<Integer> selected)throws IOException {
        var frame=(ObjectNode)mapper.readTree(Files.readString(owned));
        frame.remove("recordCode");
        String key="s:"+seq;
        frame.put("sampleKey",key).put("sequence",seq);
        frame.putObject("selections");
        ((ObjectNode)frame.get("sample")).put("operationMode","AUTO");
        var raw=(ObjectNode)frame.get("raw");
        raw.put("sequence",seq);
        ((ObjectNode)raw.get("acquisition")).put("mappingVersion",20);
        String task=UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        var result=mapper.createObjectNode().put("source","plc").put("task",task).put("observedAt",STAMP);
        var windows=result.putArray("windows");
        for(int slot=1;slot<=4;slot++){
            var d=(ObjectNode)frame.get("detailPoints").get(""+slot);
            d.put("segment","segment-"+slot).put("mappingVersion",20);
            var row=mapper.createObjectNode().put("key","plc/"+key+"/null").put("decision","CANDIDATE").put("slot",slot);
            row.set("detail",d);
            if(slot==1 || seq%2==0)row.set("frame",frame);
            Files.writeString(detail,row+"\n",StandardOpenOption.APPEND);
            var decision=windows.addObject().put("slot",slot).put("segment","segment-"+slot)
                    .put("mappingVersion",20).put("reason","INTERRUPTED");
            decision.putArray("selected");decision.putArray("declined");
            decision.withArray(selected.contains(slot)?"selected":"declined").add(key);
        }
        var path=Files.writeString(source.resolve("window-"+task+".json"),result.toString());
        Files.writeString(csv,seq+",s,plc,"+RUN+",1,2,3,4\n",StandardOpenOption.APPEND);
        try(var out=new GZIPOutputStream(Files.newOutputStream(travel,StandardOpenOption.APPEND))){
            out.write(mapper.writeValueAsBytes(Map.of("sample",raw,"run",RUN,"key","plc/s/"+seq+"/"+STAMP+"/RUNTIME")));
            out.write('\n');
        }
        for(var file:List.of(path,detail,csv,travel))age(file);
        return path;
    }

    @Test void resolvesMixedAndDeclinedFramesByAxisWithoutEditingJournals()throws Exception {
        for(int seq=6;seq<19;seq++)
            candidateFrame(seq,seq==6?Set.of(1,3):seq<=11?Set.of(2):Set.of());
        doAnswer(inv->{
            Map<EvidenceCommitCheck.Axis,EvidenceCommitCheck.Candidate> axes=inv.getArgument(0);
            assertEquals(52,axes.size());
            assertEquals(45,axes.values().stream().filter(c->c.selectedRun()==null).count());
            assertEquals(7,axes.values().stream().filter(c->RUN.equals(c.selectedRun())).count());
            return null;
        }).when(db).verifyCandidates(anyMap());
        var preview=direct(db,false,7).maintain(NOW,true);
        assertEquals(3,preview.eligible,preview.reason);
        assertKept();
        var report=direct(db,true,7).maintain(NOW,true);
        assertEquals(3,report.deleted,report.reason);
        verify(db,times(3)).verifyCandidates(anyMap());
        verify(db,times(3)).verify(argThat(run->run.points().size()==12+7*3));
        assertTrue(Files.exists(csv));
        assertFalse(Files.exists(archive));
        try(var files=Files.list(source)){assertEquals(13,files.filter(f->f.getFileName().toString().startsWith("window-")).count());}
    }

    @Test void missingConflictingOrMismatchedDecisionsKeepWholeDay()throws Exception {
        var path=candidateFrame(6,Set.of());
        var result=mapper.readTree(Files.readString(path));
        Files.delete(path);
        assertEquals(0,direct(db,true,7).maintain(NOW,true).deleted);
        for(String change:List.of("duplicate","segment","mapping","source","slot","earlier","reason","incomplete")){
            var bad=(ObjectNode)result.deepCopy();
            var window=(ObjectNode)bad.get("windows").get(0);
            switch(change){
                case "duplicate"->window.withArray("selected").add("s:6");
                case "segment"->window.put("segment","other");
                case "mapping"->window.put("mappingVersion",21);
                case "source"->bad.put("source","other");
                case "slot"->window.put("slot",2);
                case "earlier"->bad.put("observedAt","2026-12-04T17:59:59Z");
                case "reason"->window.put("reason","UNKNOWN");
                case "incomplete"->window.putArray("declined");
            }
            Files.writeString(path,bad.toString());
            assertEquals(0,direct(db,true,7).maintain(NOW,true).deleted,change);
            assertKept();
        }
        verify(db,never()).verifyCandidates(anyMap());
    }

    @Test void declinedAxesNeedStableWindowsAndNoCheckpointOrLateReference()throws Exception {
        var path=candidateFrame(6,Set.of());
        var real=direct(db,true,7);
        var cp=source.resolve("auto-plc.json");
        Files.writeString(cp,mapper.writeValueAsString(Map.of("source","plc","session","s:6","finished",true,"observedAt",STAMP)));
        var report=real.maintain(NOW,true);
        assertTrue(report.reason.contains("检查点引用候选帧"),report.reason);
        Files.delete(cp);
        doNothing().doThrow(new IllegalStateException("晚到合力")).when(db).verifyCandidates(anyMap());
        assertEquals(0,real.maintain(NOW,true).deleted);
        assertKept();
        doNothing().doAnswer(inv->{
            Files.writeString(path,Files.readString(path).replace("segment-1","segment-9"));age(path);
            return null;
        }).when(db).verifyCandidates(anyMap());
        var changed=real.maintain(NOW,true);
        assertEquals(0,changed.deleted);
        assertTrue(changed.reason.contains("摘要已变化"),changed.reason);
        assertKept();
    }

    @Test void candidateRequiresConsistentTravelAndCsvContext()throws Exception {
        candidateFrame(6,Set.of(1));
        var good=Files.readString(csv);
        for(String bad:List.of(good.replace("6,s,","7,s,"),good.replace("1,2,3,4\n","9,2,3,4\n"))){
            Files.writeString(csv,bad);age(csv);
            assertEquals(0,direct(db,true,7).maintain(NOW,true).deleted);
            assertKept();
        }
        Files.writeString(csv,good);age(csv);
        candidateFrame(6,Set.of(1));
        assertEquals(0,direct(db,true,7).maintain(NOW,true).deleted);
        assertKept();
    }

    private ObjectNode legacy(long seq) {
        var row=mapper.createObjectNode().put("key","plc/"+ID+":"+seq+"/null")
                .put("decision","MODE_UNCONFIRMED").put("slot",0);
        var frame=row.putObject("frame").put("sampleKey",ID+":"+seq).put("sampledAt",STAMP).put("sequence",seq);
        frame.putObject("selections");
        frame.putObject("detailPoints");
        frame.putObject("sample").put("deviceId","plc");
        frame.putObject("raw").put("deviceId","plc").put("online",true).put("sampledAt",STAMP)
                .put("sequence",seq).putObject("acquisition").put("sessionId","s");
        return row;
    }
    private void appendLegacy(ObjectNode row)throws IOException {
        Files.writeString(detail,row+"\n",StandardOpenOption.APPEND);
        age(detail);
    }
    @Test void sevenUnassignedModeRowsCanExpireAfterBothIdentitiesChecked()throws Exception {
        var identities=new HashSet<Acquisition>();
        for(long seq=6;seq<=12;seq++){
            appendLegacy(legacy(seq));
            identities.add(new Acquisition("plc",ID,seq));
            identities.add(new Acquisition("plc","s",seq));
        }
        var r=direct(db,true,7).maintain(NOW,true);
        assertEquals(3,r.deleted,r.reason);
        verify(db,times(2)).verifyUnused(identities);
        assertTrue(Files.exists(csv));
        assertFalse(Files.exists(archive));
    }
    @Test void lateSelectionDuringSecondCheckBlocksRemoval()throws Exception {
        appendLegacy(legacy(6));
        doNothing().doThrow(new IllegalStateException("新增选点引用")).when(db).verifyUnused(anySet());
        var r=direct(db,true,7).maintain(NOW,true);
        assertEquals("新增选点引用",r.reason);
        assertKept();
    }
    @Test void unconfirmedFrameCannotShadowFormalDetail()throws Exception {
        Files.writeString(detail,legacy(5)+"\n"+Files.readString(detail));
        age(detail);
        var r=direct(db,true,7).maintain(NOW,true);
        assertTrue(r.reason.contains("有归属明细"),r.reason);
        assertKept();
    }
    @Test void eitherLegacyOrOriginalCsvKeyPreventsCleanup()throws Exception {
        appendLegacy(legacy(6));
        String original=Files.readString(csv);
        for(String session:List.of(ID,"s")){
            Files.writeString(csv,original+"6,"+session+",plc,"+RUN+",1,2,3,4\n");
            age(csv);
            var r=direct(db,true,7).maintain(NOW,true);
            assertTrue(r.reason.contains("已有逐轮 CSV"),r.reason);
            assertKept();
        }
    }
    @Test void oldModeFrameMustBeCompleteUnownedAndWithoutSelections()throws Exception {
        var original=Files.readString(detail);
        for(String invalid:List.of("selections","detailPoints","assigned","sequence","candidate","missing","time","frameKey","slot")){
            var row=legacy(6);
            var frame=(ObjectNode)row.get("frame");
            switch(invalid){
                case "selections","detailPoints" -> ((ObjectNode)frame.get(invalid)).put("1",1);
                case "assigned" -> {frame.put("recordCode",RUN);row.put("key","plc/"+ID+":6/"+RUN);}
                case "sequence" -> {frame.put("sequence",7);((ObjectNode)frame.get("raw")).put("sequence",7);}
                case "candidate" -> row.put("decision","CANDIDATE");
                case "missing" -> frame.remove("detailPoints");
                case "time" -> frame.put("sampledAt","2026-12-04T18:00:01Z");
                case "frameKey" -> frame.put("sampleKey",ID+":7");
                case "slot" -> row.put("slot",1);
            }
            Files.writeString(detail,original);
            appendLegacy(row);
            var r=direct(db,true,7).maintain(NOW,true);
            assertEquals(0,r.deleted,invalid);
            assertEquals(1,r.held,invalid);
            assertKept();
        }
    }
    @Test void checkpointCanBlockAnUnassignedModeKey()throws Exception {
        appendLegacy(legacy(6));
        var cp=source.resolve("auto-plc.json");
        Files.writeString(cp,mapper.writeValueAsString(Map.of("source","plc","session","s:6","finished",true,"observedAt",STAMP)));
        var r=direct(db,true,7).maintain(NOW,true);
        assertTrue(r.reason.contains("检查点引用旧模式帧"),r.reason);
        assertKept();
    }
    @Test void directConfigurationSchedulesOnlyCleanupAndUsesOneRetentionValue() {
        when(workers.registerDedicatedDaily(anyString(),any(),any(),any())).thenReturn(true);
        try(var context=new AnnotationConfigApplicationContext()) {
            String prefix="cleaning.history.evidence-retention.";
            TestPropertyValues.of("cleaning.history.runtime-enabled=true","cleaning.history.travel-keep-days=3",
                    prefix+"enabled=true",prefix+"cleanup-enabled=true",prefix+"direct-cleanup=true",
                    prefix+"source-directory="+source,"cleaning.diagnostics.csv-directory="+diagnostics,
                    prefix+"detail-days=${cleaning.history.travel-keep-days:7}",
                    prefix+"owned-days=${cleaning.history.travel-keep-days:7}").applyTo(context);
            context.getBeanFactory().registerSingleton("workers",workers);
            context.getBeanFactory().registerSingleton("spool",spool);
            context.getBeanFactory().registerSingleton("db",db);
            context.getBeanFactory().registerSingleton("mapper",mapper);
            context.register(EvidenceMaintenance.class,TravelEvidenceRetention.class);
            context.refresh();
            var settings=context.getBean(EvidenceMaintenance.Settings.class);
            assertTrue(settings.directCleanup());
            assertEquals(3,settings.detailDays());
            assertEquals(3,settings.ownedDays());
            assertTrue(context.getBeansOfType(TravelEvidenceRetention.class).isEmpty());
            verify(workers).registerDedicatedDaily(anyString(),any(),eq(LocalTime.of(3,15)),eq(EvidenceDay.ZONE));
            verifyNoMoreInteractions(workers);
            verifyNoInteractions(db);
            assertKept();
        }
        verify(workers,times(1)).unregister(anyString());
    }
    @Test void directCleanupOnlyReleasesCheckedEvidenceAtBeijingBoundary()throws Exception {
        var real=direct(db,true,3);
        var log=Files.writeString(source.resolve("test.log"),"untouched");
        var dayOfExpiry=Instant.parse("2026-12-08T16:00:00Z");
        assertEquals(0,real.maintain(dayOfExpiry.minusNanos(1),true).deleted);
        assertEquals(0,real.maintain(dayOfExpiry,false).archived);
        assertKept();
        var r=real.maintain(dayOfExpiry,true);
        assertEquals(3,r.deleted,r.reason);
        assertEquals(0,r.archived);
        assertFalse(Files.exists(archive));
        assertTrue(Files.isRegularFile(csv));
        assertEquals("untouched",Files.readString(log));
        for(var f:List.of(owned,travel,detail))assertTrue(Files.notExists(f));
        assertEquals(0,real.maintain(dayOfExpiry,true).deleted);
    }
    private static final Instant NEXT_CHECK=Instant.parse("2026-12-05T19:15:00Z"); // 北京时间 12 月 6 日 03:15
    private static final EvidenceCommitCheck.Period PERIOD=new EvidenceCommitCheck.Period(
            Instant.parse(STAMP),Instant.parse(STAMP).plusSeconds(60));
    private EvidenceMaintenance withReceipt(EvidenceCommitCheck database, RemovedPrefix receipt) {
        var settings=new EvidenceMaintenance.Settings(true,true,source.toString(),null,null,2,2,0,true,
                true,root.resolve("logs").toString(),2,receipt);
        return new EvidenceMaintenance(settings,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,database,mapper,diagnostics.toString(),2);
    }

    private RemovedPrefix fixtureReceipt()throws IOException {
        var loader=new org.springframework.boot.env.YamlPropertySourceLoader();
        var environment=new org.springframework.core.env.StandardEnvironment();
        var file=new org.springframework.core.io.ClassPathResource("sw22-fixtures/cross-day.yml");
        environment.getPropertySources().addFirst(loader.load("fixture",file).get(0));
        var settings=org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("cleaning.history.evidence-retention",EvidenceMaintenance.Settings.class).get();
        assertTrue(settings.enabled() && settings.directCleanup() && settings.cleanupEnabled() && settings.cleanupAfterSettlement());
        assertEquals(2,settings.retainCalendarDays());
        var receipt=settings.removedPrefix();
        var key="RUN-00000000-0000-4000-8000-000000000001";
        assertEquals(UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                ForceDetailSpool.key(receipt.recordKey()));
        assertEquals("2026.12.17.23.30.csv",receipt.csv(diagnostics).getFileName().toString());
        assertEquals(LocalDate.parse("2026-12-18"),receipt.lastDay());
        return receipt;
    }

    private Path crossCsv(RemovedPrefix r)throws IOException {
        var folder=diagnostics.resolve("source-"+Base64.getUrlEncoder().withoutPadding()
                .encodeToString(r.source().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var file=r.csv(folder);
        Files.createDirectories(file.getParent());
        var fmt=java.time.format.DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS").withZone(EvidenceDay.ZONE);
        String tail=" 北京时间,"+r.source()+","+r.recordKey()+",1,2,3,4\n";
        Files.writeString(file,"采集序号,采集会话,采集时间（北京时间）,来源,轮次标识,轴1_编码器原值,轴2_编码器原值,轴3_编码器原值,轴4_编码器原值\n"
                +"5,s,"+fmt.format(r.start())+tail+"6,s,"+fmt.format(r.end())+tail);
        age(file);
        return file;
    }

    private static final Instant DEC20=Instant.parse("2026-12-19T19:15:00Z");
    private Path fixtureTail(RemovedPrefix r)throws Exception {
        var raw=(ObjectNode)mapper.readTree(Files.readString(owned)).path("raw");
        raw.put("deviceId",r.source()).put("sequence",6).put("sampledAt",r.end().toString());
        var path=source.resolve("travel-"+r.lastDay()+"-"+r.batch()+".jsonl");
        Files.writeString(path,mapper.writeValueAsString(Map.of("sample",raw,"run",r.recordKey(),
                "key",r.source()+"/s/6/"+r.end()+"/RUNTIME"))+"\n");
        age(path);
        var log=commitLog(r.lastDay().toString());
        Files.writeString(log,Files.readString(log).replace("来源=plc ","来源="+r.source()+" ")
                .replace("20261205001",r.runCode()).replace(RUN,r.recordKey()),StandardOpenOption.APPEND);
        crossCsv(r);
        when(db.periods(any(),any())).thenReturn(Map.of(r.recordKey(),new EvidenceCommitCheck.Period(r.start(),r.end())));
        return path;
    }

    // 把同一临时目录中的普通轮安排到指定日，验证同日和后续日期都不会套用回执。
    private EvidenceCommitCheck.Period ordinaryOn(LocalDate day)throws Exception {
        Instant stamp=day.atTime(9,0).atZone(EvidenceDay.ZONE).toInstant();
        for(var p:List.of(detail,owned)){
            Files.writeString(p,Files.readString(p).replace(STAMP,stamp.toString()));
            age(p);
        }
        detail=Files.move(detail,detail.resolveSibling(detail.getFileName().toString().replace(DAY,day.toString())));
        Files.delete(travel);
        travel=laterTravel(day.toString(),5,stamp,true);
        csv=Files.move(csv,Files.createDirectories(csv.getParent().resolveSibling(day.toString())).resolve("test.csv"));
        commitLog(day.toString());
        return new EvidenceCommitCheck.Period(stamp,stamp.plusSeconds(60));
    }

    @Test void fixtureReceiptDeletesOnlyExpiredTailAndChecksOtherRunsNormally()throws Exception {
        var r=fixtureReceipt();
        var regular=ordinaryOn(r.lastDay());
        Path tail=fixtureTail(r);
        var days=Map.of(RUN,regular,r.recordKey(),new EvidenceCommitCheck.Period(r.start(),r.end()));
        when(db.periods(any(),any())).thenReturn(days);
        var yesterday=Files.writeString(source.resolve("travel-2026-12-19-"+ID+".jsonl"),"保留");
        var today=Files.writeString(source.resolve("detail-2026-12-20-"+ID+".jsonl"),"保留");
        var task=withReceipt(db,r);
        assertEquals(0,task.maintain(DEC20.minus(Duration.ofDays(1)),true).deleted);
        assertKept();
        assertEquals(0,twoDays(db).maintain(DEC20,true).deleted);
        assertKept();
        var result=task.maintain(DEC20,true);
        assertEquals(4,result.deleted,result.reason);
        verify(db,times(2)).verifyAfterRemoval(argThat(run->run.record().equals(r.recordKey())),
                eq("20261217901"),eq(Instant.parse("2026-12-17T16:00:00Z")),eq(36),eq(24),eq(12));
        verify(db,times(2)).verify(argThat(run->run.record().equals(RUN) && run.points().size()==12));
        for(var p:List.of(tail,owned,travel,detail))assertFalse(Files.exists(p));
        for(var p:List.of(yesterday,today,csv,r.csv(diagnostics.resolve("source-Zml4dHVyZQ"))))assertTrue(Files.exists(p));
        assertEquals(0,task.maintain(DEC20,true).deleted);
    }

    @Test void failedReceiptHoldsOnlyItsOwnGroupAndDoesNotBlockNextDay()throws Exception {
        var r=fixtureReceipt();
        var regular=ordinaryOn(r.lastDay().plusDays(1));
        var tail=fixtureTail(r);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,regular,r.recordKey(),
                new EvidenceCommitCheck.Period(r.start(),r.end().plusMillis(1))));
        var result=withReceipt(db,r).maintain(DEC20.plus(Duration.ofDays(1)),true);
        assertEquals(3,result.deleted,result.reason);
        assertTrue(result.reason.contains("跨日回执"),result.reason);
        assertTrue(Files.exists(tail) && Files.exists(csv));
        assertFalse(Files.exists(travel)||Files.exists(detail)||Files.exists(owned));
    }

    @Test void receiptRejectsProtectedOrReappearingOriginalWrongBatchAndDamagedTailCsv()throws Exception {
        var r=fixtureReceipt();
        var tail=fixtureTail(r);
        for(var p:List.of(detail,owned,travel))Files.delete(p);
        var task=withReceipt(db,r);
        for(String name:List.of("travel-2026-12-17.keep","detail-2026-12-17-"+r.batch()+".jsonl",
                "owned-"+ForceDetailSpool.key(r.recordKey())+"-"+r.batch()+".jsonl")) {
            var hold=Files.writeString(source.resolve(name),"hold");
            assertEquals(0,task.maintain(DEC20,true).deleted,name);
            assertTrue(Files.exists(tail));
            Files.delete(hold);
        }
        var wrong=Files.move(tail,tail.resolveSibling("travel-2026-12-18-"+ID+".jsonl"));
        assertEquals(0,task.maintain(DEC20,true).deleted);
        Files.move(wrong,tail);
        var previous=r.csv(diagnostics.resolve("source-Zml4dHVyZQ"));
        var good=Files.readString(previous);
        Files.delete(previous);
        assertEquals(0,task.maintain(DEC20,true).deleted);
        Files.writeString(previous,good.substring(0,good.lastIndexOf("\n6,s,")+1));age(previous);
        assertTrue(task.maintain(DEC20,true).reason.contains("缺少开轮日或次日记录"));
        Files.writeString(previous,good.replace("00:30:00.123","00:30:00.122"));age(previous);
        assertTrue(task.maintain(DEC20,true).reason.contains("时间不符"));
        Files.writeString(previous,good.stripTrailing().replaceFirst("1,2,3,4$","1,2,3,8")+"\n");
        age(previous);
        var damaged=task.maintain(DEC20,true);
        assertTrue(damaged.reason.contains("编码器原值不符"),damaged.reason);
        assertEquals(0,damaged.deleted);
        assertTrue(Files.exists(tail));
        Files.writeString(previous,good);age(previous);
        commitLog("2026-12-18"); // 覆盖为其他轮的提交日志
        var missing=task.maintain(DEC20,true);
        assertTrue(missing.reason.contains("提交日志未确认"),missing.reason);
        assertEquals(0,missing.deleted);
        assertTrue(Files.exists(tail));
    }

    @Test void receiptDoesNotExcuseAnotherIncompleteCrossDayOrLateCheckFailure() throws Exception {
        var r=fixtureReceipt();
        var tail=fixtureTail(r);
        var after=r.lastDay().plusDays(1);
        var other=laterTravel(after.toString(),7,r.end().plus(Duration.ofDays(1)),true);
        for(var p:List.of(detail,owned,travel))Files.delete(p);
        var task=withReceipt(db,r);
        var all=Map.of(r.recordKey(),new EvidenceCommitCheck.Period(r.start(),r.end()),RUN,
                new EvidenceCommitCheck.Period(r.end(),r.end().plus(Duration.ofDays(1))));
        when(db.periods(any(),any())).thenReturn(all);
        doNothing().doThrow(new IllegalStateException("结算复核未通过"))
                .when(db).verifyAfterRemoval(any(),anyString(),any(),anyInt(),anyInt(),anyInt());
        var due=DEC20.plus(Duration.ofDays(1));
        var plan=new EvidenceSettlement(all,root.resolve("logs"),due,"none");
        assertThrows(IllegalStateException.class,()->plan.checkCoverage(RUN,Set.of(after),r));
        var held=task.maintain(due,true);
        assertEquals(0,held.deleted,held.reason);
        verify(db,times(2)).verifyAfterRemoval(any(),anyString(),any(),anyInt(),anyInt(),anyInt());
        assertTrue(Files.exists(tail) && Files.exists(other));
    }

    @Test @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void realMysqlReceiptNeedsSettlementAndExactPreMidnightCountsBeforeDeletingTail()throws Exception {
        try(var server=new MeterTestDatabase(root)) {
            seedDatabase(server);
            var sql=server.db;
            var end=Instant.parse("2026-12-05T16:01:00Z");
            var r=new RemovedPrefix("plc",RUN,"20261205001",UUID.fromString(ID),Instant.parse(STAMP),end,12,8,12);
            var tail=laterTravel("2026-12-06",6,end,true);
            for(Path p:List.of(travel,detail,owned,csv))Files.delete(p);
            var keepCsv=crossCsv(r);
            var log=commitLog("2026-12-06");
            sql.update("""
                    UPDATE run_record SET ended_at='2026-12-05 16:01:00',observed_through='2026-12-05 16:01:00',
                    duration_ms=79260000 WHERE id=1
                    """);
            var task=withReceipt(new EvidenceCommitCheck(sql),r);
            var due=NEXT_CHECK.plus(Duration.ofDays(2));
            assertEquals(0,task.maintain(due.minus(Duration.ofDays(1)),true).deleted);
            var missing=task.maintain(due,true);
            assertEquals(0,missing.deleted,missing.reason);
            assertTrue(missing.reason.contains("合力或代表点"),missing.reason);
            for(int i=1;i<=4;i++)for(String type:List.of("SENSOR_TOTAL","SERVO_TOTAL")){
                sql.update("""
                        INSERT INTO device_force_total(system_id,device_id,source_id,source_session,sample_seq,config_version_id,
                        mapping_version,read_group_key,run_id,total_source,sampled_at,direction,segment_id,
                        actual_kg,display_kg,quality,device_name)
                        VALUES(1,?,1,'s',5,1,20,'test',1,?,'2026-12-04 18:00:00','UP','segment',100,100,'GOOD','test')
                        """,i,type);
            }
            sql.update("UPDATE system_work_settlement SET motion_ms=54000 WHERE run_id=1");
            var pending=task.maintain(due,true);
            assertEquals(0,pending.deleted);
            assertTrue(pending.reason.contains("未结算"),pending.reason);
            sql.update("UPDATE system_work_settlement SET motion_ms=55000 WHERE run_id=1");
            sql.update("UPDATE device_force_total SET sampled_at='2026-12-05 16:00:00' WHERE device_id=2");
            assertEquals(0,task.maintain(due,true).deleted);
            assertTrue(Files.exists(tail));
            sql.update("UPDATE device_force_total SET sampled_at='2026-12-04 18:00:00' WHERE device_id=2");
            var done=task.maintain(due,true);
            assertEquals(1,done.deleted,done.reason);
            assertTrue(Files.notExists(tail) && Files.exists(keepCsv) && Files.exists(log));
            assertEquals(12,sql.queryForObject("SELECT COUNT(*) FROM component_sample WHERE run_id=1",Integer.class));
            assertEquals(8,sql.queryForObject("SELECT COUNT(*) FROM device_force_total WHERE run_id=1",Integer.class));
            assertEquals(12,sql.queryForObject("SELECT COUNT(*) FROM run_force_representative WHERE run_id=1",Integer.class));
        }
    }

    private EvidenceMaintenance twoDays(EvidenceCommitCheck db){
        var settings=new EvidenceMaintenance.Settings(true,true,source.toString(),null,null,2,2,0,true,
                true,root.resolve("logs").toString(),2);
        return new EvidenceMaintenance(settings,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,db,mapper,diagnostics.toString(),2);
    }
    @Test void twoCalendarDaysRetainYesterdayAndRetryBusyOrPendingAtThirtyMinutes()throws Exception{
        var task=twoDays(db);
        when(workers.registerDedicatedAdaptive(anyString(),any(),any())).thenReturn(true);
        task.start();
        verify(workers).registerDedicatedAdaptive(eq("cleaning-evidence-cleanup"),any(),any());
        verifyNoInteractions(db);
        assertEquals(LocalDate.parse("2026-12-17"),task.firstKept(LocalDate.parse("2026-12-18")));
        commitLog(DAY);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        assertEquals(NEXT_CHECK,task.scheduledCheck(NEXT_CHECK.minusSeconds(1)));
        Instant due=NEXT_CHECK.plus(Duration.ofDays(1));
        assertEquals(due,task.scheduledCheck(NEXT_CHECK));
        assertKept();
        when(db.idle()).thenReturn(false);
        assertEquals(due.plusSeconds(1800),task.scheduledCheck(due));
        assertKept();
        when(db.idle()).thenReturn(true);
        when(plc.settledForEvidence()).thenReturn(false);
        assertEquals(due.plusSeconds(3600),task.scheduledCheck(due.plusSeconds(1800)));
        when(plc.settledForEvidence()).thenReturn(true);
        task.scheduledCheck(due.plusSeconds(3599));
        assertKept();
        assertEquals(due.plus(Duration.ofDays(1)),task.scheduledCheck(due.plusSeconds(3600)));
        for(Path p:List.of(owned,detail,travel))assertTrue(Files.notExists(p));
        assertTrue(Files.exists(csv));
        task.stop();
    }
    @Test void twoCalendarDaysDeferCrossMidnightUntilLastMemberExpires()throws Exception{
        var end=Instant.parse("2026-12-05T16:01:00Z");
        var task=twoDays(db);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,new EvidenceCommitCheck.Period(Instant.parse(STAMP),end)));
        var log=commitLog("2026-12-06");
        var other=laterTravel("2026-12-06",6,end,true);
        var tomorrow=NEXT_CHECK.plus(Duration.ofDays(1));
        var held=task.maintain(tomorrow,true);
        assertEquals(0,held.deleted);
        assertTrue(held.reason.contains("保留期"),held.reason);
        assertKept();
        var cleared=task.maintain(tomorrow.plus(Duration.ofDays(1)),true);
        assertEquals(4,cleared.deleted,cleared.reason);
        assertFalse(Files.exists(other));assertTrue(Files.exists(log)&&Files.exists(csv));
    }
    @Test @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void twoDayRealMysqlDeletesOnlyExpiredVerifiedSubfolders()throws Exception{
        try(var server=new MeterTestDatabase(root)){
            seedDatabase(server);
            var checker=new EvidenceCommitCheck(server.db);
            var task=twoDays(checker);
            var log=commitLog(DAY);
            var day=LocalDate.parse(DAY);
            travel=Files.move(travel,EvidenceLayout.destination(source,"travel",day,travel.getFileName().toString()));
            detail=Files.move(detail,EvidenceLayout.destination(source,"detail",day,detail.getFileName().toString()));
            owned=Files.move(owned,EvidenceLayout.destination(source,"owned",null,owned.getFileName().toString()));
            var today=Files.writeString(source.resolve("travel-2026-12-07-"+ID+".jsonl"),"current");
            var yesterday=Files.writeString(source.resolve("detail-2026-12-06-"+ID+".jsonl"),"keep");
            assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
            assertKept();
            Instant due=NEXT_CHECK.plus(Duration.ofDays(1));
            var result=task.maintain(due,true);
            assertEquals(3,result.deleted,result.reason);
            assertEquals(0,task.maintain(due,true).deleted);
            for(Path p:List.of(owned,travel,detail))assertFalse(Files.exists(p));
            for(Path p:List.of(csv,log,today,yesterday))assertTrue(Files.exists(p));
            assertEquals(12,server.db.queryForObject("SELECT COUNT(*) FROM component_sample WHERE run_id=1",Integer.class));
        }
    }

    private EvidenceMaintenance afterSettlement(EvidenceCommitCheck database,boolean enabled) {
        var settings=new EvidenceMaintenance.Settings(true,enabled,source.toString(),null,null,7,7,0,true,
                true,root.resolve("logs").toString());
        return new EvidenceMaintenance(settings,workers,beans.getBeanProvider(PlcHistorySpool.class),
                beans.getBeanProvider(ArchiveSettlement.class),spool,database,mapper,diagnostics.toString(),7);
    }
    private Path commitLog(String day)throws IOException {
        var logs=Files.createDirectories(root.resolve("logs/运行资料/"+day));
        return Files.writeString(logs.resolve(day.replace('-','.')+"_采集队列与入库.log"),
                "INFO  c.c.p.r.cleaning.RunCommitStore - 运行记录已提交 来源=plc 轮号=20261205001 轮次键="+RUN
                        +" 阶段=TRAVEL_COMPLETED 状态=ENDED 最近序号=5\n");
    }
    @Test void settlementCleanupRegistersOnlyOneDailyCheckInBeijingAndDoesNotRunAtStartup() {
        when(workers.registerDedicatedDaily(anyString(),any(),any(),any())).thenReturn(true);
        var maintenance=afterSettlement(db,true);
        maintenance.start();
        verify(workers).registerDedicatedDaily(eq("cleaning-evidence-cleanup"),any(),
                eq(LocalTime.of(3,15)),eq(ZoneId.of("Asia/Shanghai")));
        verifyNoInteractions(db);
        verifyNoMoreInteractions(workers);
        maintenance.stop();
        verify(workers).unregister("cleaning-evidence-cleanup");
        assertKept();
    }
    @Test void currentDayStaysUntouchedEvenWhenSettledAndLedgerIsComplete()throws Exception {
        var task=afterSettlement(db,true);
        commitLog(DAY);
        var midnight=Instant.parse("2026-12-05T16:00:00Z");
        assertEquals(0,task.maintain(NEXT_CHECK.minus(Duration.ofDays(1)),true).eligible);
        assertEquals(0,task.maintain(midnight.minusNanos(1),true).eligible);
        assertKept();
        verifyNoInteractions(db,plc);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        var result=task.maintain(NEXT_CHECK,true);
        assertEquals(3,result.deleted,result.reason);
    }
    @Test void previousDayRequiresAnActualFinalLogAndRetainsPreviousCsvAndLogs()throws Exception {
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        var task=afterSettlement(db,true);
        var previous=Files.writeString(csv.resolveSibling("previous.csv"),Files.readString(csv)
                .replace(RUN,"RUN-"+UUID.randomUUID()).replace("5,s,","1,s,"));
        age(previous);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        var log=commitLog(DAY);
        var original=Files.readString(log);
        for(String invalid:List.of(original.replace("plc ","other "),original.replace("ENDED","RUNNING"),
                original.replace("TRAVEL_COMPLETED","ASCENT_ARCHIVED"),original.replace(ID,UUID.randomUUID().toString()))) {
            Files.writeString(log,invalid);
            assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
            assertKept();
        }
        Files.writeString(log,original);
        var preview=afterSettlement(db,false).maintain(NEXT_CHECK,true);
        assertEquals(3,preview.eligible,preview.reason);
        assertKept();
        var r=task.maintain(NEXT_CHECK,true);
        assertEquals(3,r.deleted,r.reason);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        assertTrue(Files.notExists(archive));
        assertEquals(original,Files.readString(log));
        assertTrue(Files.isRegularFile(csv) && Files.isRegularFile(previous));
    }
    @Test void pendingQueueMissingCsvAndLateDatabaseFailureRetryOnNextPass()throws Exception {
        var task=afterSettlement(db,true);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        commitLog(DAY);
        when(plc.settledForEvidence()).thenReturn(false);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        when(plc.settledForEvidence()).thenReturn(true);
        var original=Files.readString(csv);
        Files.delete(csv);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        Files.writeString(csv,original.stripTrailing());
        age(csv);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        Files.writeString(csv,original);
        age(csv);
        doNothing().doThrow(new IllegalStateException("暂未结算")).doNothing().when(db).verify(any());
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        assertKept();
        var r=task.maintain(NEXT_CHECK.plus(Duration.ofDays(1)),true);
        assertEquals(3,r.deleted,r.reason);
    }
    @Test void recoveryInputRemainsProtectedUntilItsTrackingCheckpointCatchesUp()throws Exception {
        var task=afterSettlement(db,true);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        commitLog(DAY);
        var raw=new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo("plc",true,6,PERIOD.end(),List.of(),
                false,null,new com.company.project.domain.bo.plc.PlcAcquisition(
                com.company.project.domain.bo.plc.PlcAcquisition.Group.RUNTIME,"s",1L,null));
        spool.saveTrackingInput(new RunHistoryTracker.TrackingInput(raw,null,null,Map.of(),0,null));
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        spool.saveTracking("plc",new RunHistoryTracker.TrackingState("s",5,null,null,false,null,null,
                null,null,PERIOD.start(),null,null,null,null));
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        spool.saveState("plc",new IndependentForceDetail.State("plc","s",6,PERIOD.end(),PERIOD.end(),null,
                false,Map.of(),List.of(),null,List.of(),null));
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        spool.saveTracking("plc",new RunHistoryTracker.TrackingState("s",6,null,null,false,null,null,
                null,null,PERIOD.end(),null,null,null,null));
        assertNotNull(spool.recoveryFrom());
        assertNull(spool.recoveryFrom(true));
        var r=task.maintain(NEXT_CHECK,true);
        assertEquals(3,r.deleted,r.reason);
        assertEquals(1,spool.trackingInputs().size());
        assertNotNull(spool.loadState("plc"));
    }
    @Test void newRunDuringVerificationCannotBeIgnoredAsIdleData()throws Exception {
        var task=afterSettlement(db,true);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        commitLog(DAY);
        doAnswer(i->{
            spool.saveTravelEvidence(new com.company.project.domain.bo.plc.PlcDeviceSnapshotBo(
                    "plc",true,6,PERIOD.end(),List.of()),RUN);
            return null;
        }).when(db).verify(any());
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        assertKept();
    }
    private Path laterTravel(String day,int seq,Instant time,boolean online)throws IOException {
        var raw=(ObjectNode)mapper.readTree(Files.readString(owned)).path("raw");
        raw.put("sequence",seq).put("sampledAt",time.toString()).put("online",online);
        if(!online)raw.putArray("points");
        var path=source.resolve("travel-"+day+"-"+ID+".jsonl");
        Files.writeString(path,mapper.writeValueAsString(Map.of("sample",raw,"run",RUN,
                "key","plc/s/"+seq+"/"+time+"/RUNTIME"))+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        Files.setLastModifiedTime(path,FileTime.from(time));
        return path;
    }
    @Test void acrossMidnightWaitsForBothDaysAndRespectsEitherHold()throws Exception {
        var next="2026-12-06";
        var end=Instant.parse("2026-12-05T16:01:00Z");
        var task=afterSettlement(db,true);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,new EvidenceCommitCheck.Period(Instant.parse(STAMP),end)));
        commitLog(next);
        var laterCheck=NEXT_CHECK.plus(Duration.ofDays(1));
        assertEquals(0,task.maintain(laterCheck,true).deleted); // 缺少跨日后半段
        var other=laterTravel(next,6,end,true);
        var early=task.maintain(NEXT_CHECK,true); // 已于当天 00:01 结束，次日凌晨再核验
        assertEquals(0,early.deleted);
        assertTrue(early.reason.contains("跨日轮次包含当日"),early.reason);
        assertKept();
        assertTrue(Files.exists(other));
        var hold=Files.createFile(source.resolve("travel-"+next+".keep"));
        assertEquals(0,task.maintain(laterCheck,true).deleted);
        assertKept();
        assertTrue(Files.exists(other));
        Files.delete(hold);
        var r=task.maintain(laterCheck,true);
        assertEquals(4,r.deleted,r.reason);
        assertTrue(Files.notExists(other));
    }
    @Test void disconnectRequiresSubsequentOnlineFrameAndSuccessfulSettlement()throws Exception {
        var task=afterSettlement(db,true);
        when(db.periods(any(),any())).thenReturn(Map.of(RUN,PERIOD));
        commitLog(DAY);
        laterTravel(DAY,6,Instant.parse(STAMP).plusSeconds(5),false);
        assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
        assertKept();
        laterTravel(DAY,7,PERIOD.end(),true);
        var r=task.maintain(NEXT_CHECK,true);
        assertEquals(4,r.deleted,r.reason);
    }
    @Test @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void settlementModeRechecksMysqlAndDoesNotModifyHistory()throws Exception {
        try(var server=new MeterTestDatabase(root)){
            seedDatabase(server);
            var checker=new EvidenceCommitCheck(server.db);
            assertEquals(PERIOD,checker.periods(Instant.parse(STAMP),NEXT_CHECK).get(RUN));
            var task=afterSettlement(checker,true);
            commitLog(DAY);
            server.db.update("UPDATE system_work_settlement SET motion_ms=54999 WHERE run_id=1");
            assertEquals(0,task.maintain(NEXT_CHECK,true).deleted);
            assertKept();
            server.db.update("UPDATE system_work_settlement SET motion_ms=55000 WHERE run_id=1");
            var r=task.maintain(NEXT_CHECK,true);
            assertEquals(3,r.deleted,r.reason);
            assertEquals(12,server.db.queryForObject("SELECT COUNT(*) FROM component_sample WHERE run_id=1",Integer.class));
            checker.verifyUnused(Set.of(new Acquisition("plc","s",6)));
        }
    }
    @Test void shorterWindowCatchesUpWithoutClearingAllDaysAtOnce()throws Exception {
        for(int n=1;n<=2;n++) {
            String day=LocalDate.parse(DAY).plusDays(n).toString();
            String stamp=Instant.parse(STAMP).plus(Duration.ofDays(n)).toString();
            String run="RUN-"+UUID.randomUUID();
            String session="session"+n;
            var csvCopy=Files.createDirectories(csv.getParent().resolveSibling(day)).resolve("test.csv");
            var detailCopy=source.resolve(detail.getFileName().toString().replace(DAY,day));
            var ownedCopy=source.resolve("owned-"+ForceDetailSpool.key(run)+"-"+ID+".jsonl");
            var travelCopy=source.resolve("travel-"+day+"-"+ID+".jsonl");
            Files.writeString(csvCopy,Files.readString(csv).replace(RUN,run).replace(",s,",","+session+","));
            for(var pair:Map.of(detail,detailCopy,owned,ownedCopy).entrySet()){
                Files.writeString(pair.getValue(),Files.readString(pair.getKey()).replace(RUN,run).replace(STAMP,stamp)
                        .replace("\"s\"","\""+session+"\"").replace("s:5",session+":5"));
            }
            try(var in=new java.util.zip.GZIPInputStream(Files.newInputStream(travel))){
                Files.writeString(travelCopy,new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)
                        .replace(RUN,run).replace(STAMP,stamp).replace("\"s\"","\""+session+"\"")
                        .replace("plc/s/","plc/"+session+"/"));
            }
            for(var file:List.of(csvCopy,detailCopy,ownedCopy,travelCopy))age(file);
        }
        var direct=direct(db,true,3);
        var first=direct.maintain(NOW,true);
        assertEquals(6,first.deleted,first.reason);
        assertTrue(Files.exists(source.resolve("travel-2026-12-07-"+ID+".jsonl")));
        assertEquals(3,direct.maintain(NOW.plus(Duration.ofDays(1)),true).deleted);
        assertFalse(Files.exists(archive));
    }
    @Test void directPreviewAndLateDbFailureDoNotDeleteOrArchive()throws Exception {
        var r=direct(db,false,7).maintain(NOW,true);
        assertEquals(3,r.eligible,r.reason);
        assertKept();
        doNothing().doThrow(new IllegalStateException("结算已变化")).when(db).verify(any());
        assertEquals("结算已变化",direct(db,true,7).maintain(NOW,true).reason);
        assertKept();
        assertFalse(Files.exists(archive));
    }
    @Test void directCleanupStillChecksCsvProtectionAndPendingWrites()throws Exception {
        var direct=direct(db,true,7);
        when(plc.settledForEvidence()).thenReturn(false);
        assertTrue(direct.maintain(NOW,true).reason.contains("队列"));
        when(plc.settledForEvidence()).thenReturn(true);
        var marker=Files.createFile(source.resolve("travel-"+DAY+".keep"));
        assertTrue(direct.maintain(NOW,true).reason.contains("保留标记"));
        Files.delete(marker);
        Files.writeString(csv,Files.readString(csv).replace("1,2,3,4","1,2,3,8"));age(csv);
        assertTrue(direct.maintain(NOW,true).reason.contains("编码器原值不符"));
        assertKept();
        assertFalse(Files.exists(archive));
    }
    @Test @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void mysqlRequiresExactlyTheSelectedAxisAndBothTotals()throws Exception {
        try(var server=new MeterTestDatabase(root)){
            seedDatabase(server);
            var sql=server.db;
            var real=direct(new EvidenceCommitCheck(sql),true,7);
            candidateFrame(6,Set.of(2));
            candidateFrame(7,Set.of());
            sql.update("""
                    INSERT INTO component_sample(system_id,device_id,component_id,source_id,source_session,
                        sample_seq,point_key,config_version_id,run_id,metric_code,sampled_at,received_at,time_basis,
                        read_group_key,raw_value,actual_value,display_value,unit,context_height_m,speed_mpm,quality,
                        sample_key,motion_event,selection_reason,direction,segment_id)
                    SELECT system_id,device_id,component_id,source_id,source_session,6,point_key,config_version_id,
                        NULL,metric_code,sampled_at,received_at,time_basis,read_group_key,raw_value,actual_value,
                        display_value,unit,context_height_m,speed_mpm,quality,'s:6',motion_event,'FORCE_DETAIL',direction,'segment-2'
                    FROM component_sample WHERE device_id=2 AND sample_seq=5
                    """);
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE component_sample SET run_id=1 WHERE sample_seq=6");
            assertEquals(0,real.maintain(NOW,true).deleted);
            String total="""
                    INSERT INTO device_force_total(system_id,device_id,source_id,source_session,sample_seq,config_version_id,
                        mapping_version,read_group_key,run_id,total_source,sampled_at,direction,segment_id,
                        actual_kg,display_kg,quality,device_name)
                    VALUES(1,?,1,'s',?,1,20,'test',?,?,'2026-12-04 18:00:00','UP','segment-2',?,?,'GOOD','test')
                    """;
            sql.update(total,2,6,1,"SENSOR_TOTAL",200,200);
            sql.update(total,2,6,null,"SERVO_TOTAL",100,100);
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE device_force_total SET run_id=1,actual_kg=99 WHERE total_source='SERVO_TOTAL'");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE device_force_total SET actual_kg=100 WHERE total_source='SERVO_TOTAL'");
            sql.update("UPDATE component_sample SET segment_id='wrong' WHERE sample_seq=6");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE component_sample SET segment_id='segment-2' WHERE sample_seq=6");
            for(int seq:List.of(6,7)) {
                sql.update(total,1,seq,null,"SENSOR_TOTAL",200,200);
                var blocked=real.maintain(NOW,true);
                assertEquals(0,blocked.deleted);
                assertTrue(blocked.reason.contains("舍弃"),blocked.reason);
                sql.update("DELETE FROM device_force_total WHERE device_id=1");
            }
            assertKept();
            var report=real.maintain(NOW,true);
            assertEquals(3,report.deleted,report.reason);
            assertTrue(Files.exists(csv));
            assertEquals(15,sql.queryForObject("SELECT COUNT(*) FROM component_sample",Integer.class));
            assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM device_force_total",Integer.class));
        }
    }

    private void seedDatabase(MeterTestDatabase server)throws Exception {
        var sql=server.db;
        server.publish(1502);
        sql.update("UPDATE data_source SET source_code='plc' WHERE source_code=?",MeterTestDatabase.SOURCE);
        sql.update("""
                INSERT INTO run_record(id,record_key,run_code,run_date,daily_run_seq,system_id,source_id,
                   started_at,ended_at,time_basis,observed_through,state,result,end_reason,duration_ms,
                   motion_ms,config_version_id,participant_snapshot,run_evidence,rule_version,updated_at)
                VALUES(1,?,'20261205001','2026-12-05',1,1,1,'2026-12-04 18:00:00','2026-12-04 18:01:00',
                   'ADAPTER_OBSERVED','2026-12-04 18:01:00','ENDED','NORMAL_COMPLETED','TRAVEL_COMPLETED',
                   60000,55000,1,JSON_OBJECT('ascentArchivedAt','2026-12-04T18:00:30Z'),JSON_OBJECT(),'test',NOW())
                """,RUN);
        sql.update("""
                INSERT INTO system_work_settlement(system_id,source_id,settlement_type,segment_key,
                   run_id,motion_ms,interval_snapshot,settled_at)
                VALUES(1,1,'AUTOMATIC','test',1,55000,JSON_ARRAY(),NOW())
                """);
        for(int i=1;i<=4;i++){
            for(int j=0;j<3;j++){
                int id=(i-1)*3+j+1;
                sql.update("""
                        INSERT INTO component_sample(id,system_id,device_id,component_id,source_id,source_session,
                            sample_seq,point_key,config_version_id,run_id,metric_code,sampled_at,received_at,time_basis,
                            read_group_key,raw_value,actual_value,display_value,unit,context_height_m,speed_mpm,quality,
                            sample_key,motion_event,selected_height_m,selection_reason,direction)
                        VALUES(?,1,?,?,1,'s',5,?,1,1,?,'2026-12-04 18:00:00','2026-12-04 18:00:00',
                            'ADAPTER_OBSERVED','test',1000,100,100,'kg',2,1,'GOOD','s:5','UP',2,'HEIGHT_REPRESENTATIVE','UP')
                        """,id,i,id,j==2?"M"+i:"S"+(i*2-1+j),j==2?"MOTOR_FORCE":"ROPE_FORCE");
                sql.update("""
                        INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,
                            source_sample_id,actual_height_m,display_kg,speed_mpm,sampled_at)
                        VALUES(1,?,?,2,?,2,100,1,'2026-12-04 18:00:00')
                        """,i,id,id);
            }
        }
        sql.update("""
                INSERT INTO run_metric_summary(run_id,scope,scope_id,metric_code,value_basis,aggregation_key,
                   sum_value,expected_count,valid_count,min_value,max_value,min_at,max_at,rule_version,updated_at)
                SELECT 1,'COMPONENT',component_id,'ROPE_FORCE','DISPLAY','RUN_PARTICIPANTS',
                   100,1,1,100,100,NOW(),NOW(),'test',NOW() FROM component_sample WHERE run_id=1 AND metric_code='ROPE_FORCE'
                UNION ALL SELECT 1,'SYSTEM',1,'ROPE_TOTAL','DISPLAY','RUN_PARTICIPANTS',
                   800,1,1,800,800,NOW(),NOW(),'test',NOW()
                """);
    }

    @Test @EnabledIfEnvironmentVariable(named="METER_IT_MYSQLD",matches=".+")
    void independentMysqlChecksFourAxesAndRejectsChangedHistory()throws Exception {
        try(var server=new MeterTestDatabase(root)){
            var sql=server.db;
            seedDatabase(server);
            var checker=new EvidenceCommitCheck(sql);
            checker.verifyUnused(Set.of(new Acquisition("plc","s",6),new Acquisition("plc",ID,6)));
            assertThrows(IllegalStateException.class,()->checker.verifyUnused(Set.of(
                    new Acquisition("plc","s",5),new Acquisition("plc",ID,5))));
            appendLegacy(legacy(6));
            job=create(checker,true,backup.toString());
            prepare();
            secondVolume();
            var real=create(new EvidenceCommitCheck(sql),true,backup.toString());
            sql.update("UPDATE run_metric_summary SET value_basis='ACTUAL' WHERE scope='COMPONENT' LIMIT 1");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE run_metric_summary SET value_basis='DISPLAY' WHERE scope='COMPONENT'");
            sql.update("UPDATE run_metric_summary SET aggregation_key='SAVED_05M_SYNCHRONOUS' WHERE scope='SYSTEM'");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE run_metric_summary SET aggregation_key='RUN_PARTICIPANTS' WHERE scope='SYSTEM'");
            sql.update("UPDATE component_sample SET raw_value=1001 WHERE id=3");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE component_sample SET raw_value=1000 WHERE id=3");
            sql.update("UPDATE component_sample SET sampled_at=DATE_ADD(sampled_at,INTERVAL 1 SECOND) WHERE id=3");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE component_sample SET sampled_at=DATE_SUB(sampled_at,INTERVAL 1 SECOND) WHERE id=3");
            sql.update("UPDATE component_sample SET speed_mpm=2 WHERE id=3");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE component_sample SET speed_mpm=1 WHERE id=3");
            sql.update("UPDATE run_record SET runtime_pending_owner='test' WHERE id=1");
            assertEquals(0,real.maintain(NOW,true).deleted);
            sql.update("UPDATE run_record SET runtime_pending_owner=NULL WHERE id=1");
            assertKept();
            var report=real.maintain(NOW,true);
            assertEquals(3,report.deleted,report.reason);
            assertEquals(12,sql.queryForObject("SELECT COUNT(*) FROM component_sample",Integer.class));
            seed();
            // 直接清理无需 ZIP，并且必须重新核对实际数据库。
            var direct=direct(new EvidenceCommitCheck(sql),true,7);
            sql.update("UPDATE component_sample SET context_height_m=5 WHERE id=3");
            assertEquals(0,direct.maintain(NOW,true).deleted);
            assertKept();
            sql.update("UPDATE component_sample SET context_height_m=2 WHERE id=3");
            var directReport=direct.maintain(NOW,true);
            assertEquals(3,directReport.deleted,directReport.reason);
            assertEquals(12,sql.queryForObject("SELECT COUNT(*) FROM component_sample",Integer.class));
            assertTrue(Files.isRegularFile(csv));
        }
    }
}
