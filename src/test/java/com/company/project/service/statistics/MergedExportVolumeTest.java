package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.repository.cleaning.*;
import com.company.project.repository.device.PageSystemRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 用模拟的 360 轮、每轮 4 台各 51 个高度和三路拉力测试真实 XLSX 写出、回队及复用。 */
@EnabledIfEnvironmentVariable(named="SMARTWASH_LARGE_EXPORT_TEST",matches="1")
class MergedExportVolumeTest {
    @Test void tenOwnersAndARealtimeInterruption(@TempDir Path root) throws Exception {
        var from=Instant.parse("2026-09-30T16:00:00Z");
        var to=Instant.parse("2026-11-30T16:00:00Z");
        var filters=new ExportTaskBo.Selection(from,to,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var dao=mock(RuntimeHistoryDao.class);
        var queries=mock(ForceDataQueries.class);
        var data=mock(ForceManagementData.class);
        var ready=new AtomicBoolean(true);
        var calls=new AtomicInteger();
        when(queries.management()).thenReturn(data);
        when(data.mergedExportVersion("plc",from,to)).thenReturn("360-confirmed");
        var queue=new ArrayDeque<ExportTaskBo>();
        var results=new ArrayList<ExportTaskBo>();
        for(int n=1;n<=10;n++) queue.add(ExportTaskBo.builder().taskCode("EXP-"+n).operatorId("user"+n)
                .creatorUserId((long)n).systemId("1").systemCode("ZQJ-01").deviceId("plc").unit("t")
                .createdAt(Instant.now()).filters(filters).exportType("RUN_MERGED").build());
        // 与 ExportDataStore.claim 一致，原任务重新领取时必须离开 QUEUED。
        when(dao.claimExport(anyString())).thenAnswer(call -> Optional.ofNullable(queue.poll())
                .map(t -> t.toBuilder().state("RUNNING").phase("PREPARING").storeId(call.getArgument(0))
                        .startedAt(Instant.now()).build()));
        doAnswer(call->{ call.<Runnable>getArgument(0).run(); return null; }).when(dao).exportSnapshot(any());
        doAnswer(call->{
            ExportTaskBo task=call.getArgument(0);
            if ("QUEUED".equals(task.state())) queue.addFirst(task);
            if ("SUCCESS".equals(task.state())) results.add(task);
            if ("FAILED".equals(task.state())) fail(task.errorMessage());
            return null;
        }).when(dao).updateExport(any());
        var runs=new ArrayList<Run>();
        for(int i=359;i>=0;i--) {
            var start=from.plusSeconds(i*14400L);
            runs.add(new Run("r"+i,"plc",start,start.plusSeconds(800),start.plusSeconds(800),"ENDED",
                    "NORMAL_COMPLETED","NORMAL",false,false,1,Map.of(),Map.of(),Set.of(),Map.of(),
                    Map.of(),List.of(),"N"+i,Map.of(),null,624000L,WorkTiming.BASIS,800000L));
        }
        when(dao.historyRuns(eq("plc"),eq(from),eq(to),isNull(),eq("ALL"),eq(false),anyInt(),anyInt()))
                .thenAnswer(call->{
                    int offset=call.getArgument(6), size=call.getArgument(7);
                    assertTrue(size<=64);
                    return new RunHistoryBo.Page<>(runs.subList(offset,offset+size),360);
                });
        doAnswer(call->{
            String run=call.getArgument(1);
            int slot=call.getArgument(2);
            var time=LocalDateTime.ofInstant(from.plusSeconds(14400L*Integer.parseInt(run.substring(1))),ZoneId.of("Asia/Shanghai"));
            java.util.function.Consumer<ForceManagementData.SheetValue> output=call.getArgument(4);
            for(int point=0;point<51;point++) {
                for(int channel=1;channel<=3;channel++) {
                    output.accept(new ForceManagementData.SheetValue(DetailMotion.UP,BigDecimal.valueOf(15+5L*point,1),
                            time.plusSeconds(15L*point),1,run,point+1,slot,channel,BigDecimal.valueOf(250+slot+channel,2),BigDecimal.TEN));
                }
            }
            if(calls.incrementAndGet()==2) ready.set(false);
            return null;
        }).when(data).streamRunSheet(eq("plc"),anyString(),anyInt(),eq(true),any());
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),root.toString(),queries,ready::get)) {
            jobs.cycle();
            assertEquals(2,calls.get());
            assertEquals(10,queue.size());
            assertEquals("EXP-1",queue.getFirst().taskCode());
            assertTrue(queue.getFirst().files().isEmpty());
            try(var list=Files.list(root)) {
                assertTrue(list.noneMatch(p->p.toString().endsWith(".xlsx")||Files.isDirectory(p)));
            }
            jobs.cycle();
            verify(dao,times(1)).claimExport(anyString());
            ready.set(true);
            for(int i=0;i<10;i++) jobs.cycle();
            assertTrue(queue.isEmpty());
            assertEquals(10,results.size());
            assertEquals(10,results.stream().map(ExportTaskBo::taskCode).distinct().count());
            assertEquals(10,results.stream().map(ExportTaskBo::creatorUserId).distinct().count());
            assertEquals(10,results.stream().map(t->t.files().get(0).fileCode()).distinct().count());
            assertEquals(1,results.stream().map(t->t.files().get(0).relativePath()).distinct().count());
            assertEquals(2+360*4,calls.get());
            for(var result:results) {
                assertEquals(147240,result.outputRows());
                assertEquals(List.of(360L,73440L,18360L,18360L,18360L,18360L),
                        result.tableCounts().stream().map(ExportTaskBo.TableCount::rows).toList());
            }
            var f=results.get(0).files().get(0);
            try(var zip=new ZipFile(root.resolve(f.relativePath()).toFile())) {
                for(int sheet=1;sheet<=6;sheet++) {
                    var entry=zip.getEntry("xl/worksheets/sheet"+sheet+".xml");
                    assertNotNull(entry);
                    try(var in=zip.getInputStream(entry)) {
                        assertEquals(entry.getSize(),in.transferTo(java.io.OutputStream.nullOutputStream()));
                    }
                }
            }
            System.out.println("VOLUME_OK owners=10 jobs=10 files=1 runs=360 rows=147240 sheets=6 bytes="+f.sizeBytes());
        }
    }
}
