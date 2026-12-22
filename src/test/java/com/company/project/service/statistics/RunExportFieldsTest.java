package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.bo.CleaningSettingsBo;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Measure;
import com.company.project.domain.bo.telemetry.RunHistoryBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.ConfirmedForces;
import com.company.project.domain.bo.telemetry.RunHistoryBo.ForceSummary;
import com.company.project.repository.cleaning.ForceDataQueries;
import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.repository.cleaning.ForceManagementData;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.repository.device.PageSystemRegistry;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RunExportFieldsTest {
    @TempDir Path directory;
    @Test void explicitSelectionsReadEachKeyOnceEvenAcrossAFullyFilteredPage() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var codes=java.util.stream.IntStream.range(0,ExportJobs.SNAPSHOT_PAGE+1).mapToObj(i->"r"+i).toList();
        var filters=new ExportTaskBo.Selection(null,null,null,codes,null,null,null,null,null,null,null,"ABNORMAL_ENDED",null,null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-many").systemCode("SYS").deviceId("plc").exportType("RUN_LIST")
                .unit("t").snapshotAt(Instant.parse("2026-12-01T00:00:00Z")).filters(filters).build();
        var filtered=mock(Run.class);
        when(filtered.result()).thenReturn("NORMAL_COMPLETED");
        when(dao.run(eq("plc"),anyString())).thenReturn(Optional.of(filtered));
        when(dao.run("plc",codes.get(codes.size()-1))).thenReturn(Optional.of(run()));
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),directory.resolve("many").toString());
            var writer=new ExportRows(directory,true)) {
            assertEquals(1,jobs.writeReport(task,writer));
        }
        for(String code:codes) verify(dao).run("plc",code);
    }
    private Run run() {
        return run(new CleaningSettingsBo(LocalTime.NOON,120L,new BigDecimal("5"),1800));
    }
    private Run run(Object appliedSettings) {
        var start=Instant.parse("2026-11-10T00:00:00Z");
        return new Run("key","plc",start,start.plusSeconds(800),start.plusSeconds(800),"ENDED","ABNORMAL_ENDED",
                "EMERGENCY_STOP",true,true,1,Map.of(
                        "W1/DISPLAY_ROPE1", new Measure(new BigDecimal("960"),2,new BigDecimal("260"),new BigDecimal("700"),null,null,null,null),
                        "SYSTEM/SAVED_05M_ROPE_TOTAL", new Measure(BigDecimal.TEN,1,BigDecimal.TEN,BigDecimal.TEN,null,null,null,null),
                        "SYSTEM/DISPLAY_ROPE_TOTAL", new Measure(new BigDecimal("5600"),2,new BigDecimal("2600"),new BigDecimal("3000"),null,null,null,null)
                ),Map.of(),Set.of("FAULT"),
                Map.of("settingsApplied",appliedSettings),
                Map.of(),List.of(),"20261110001",Map.of(),null,624000L,WorkTiming.BASIS,800000L);
    }

    @Test void historicalConfirmationOnlyChangesExplicitFieldsOfMatchingPolicy() {
        var base=run();
        var confirmed=new ConfirmedForces("STANDARD",Map.of(
                "SYSTEM/ROPE_TOTAL",new ForceSummary(null,null,new BigDecimal("2840")),
                "W2/ROPE2",new ForceSummary(BigDecimal.TEN,new BigDecimal("570"),null)));
        var corrected=new Run("key","plc",base.startedAt(),base.endedAt(),base.observedThrough(),"ENDED",
                base.result(),base.endReason(),true,true,1,base.measures(),Map.of(),Set.of(),
                Map.of("forceDisplayPolicy","STANDARD",RunHistoryBo.CONFIRMED_FORCES,confirmed),Map.of(),List.of(),
                base.runNo(),Map.of(),null,624000L,WorkTiming.BASIS,800000L);
        assertEquals(new BigDecimal("3000"),corrected.displayedTotal().maximum());
        assertEquals(new BigDecimal("2840"),corrected.displayedTotal().average());
        assertEquals(new BigDecimal("570"),corrected.displayedForce("W2","ROPE2").maximum());
        assertNull(corrected.displayedForce("W2","ROPE1"));
        assertEquals(0,new BigDecimal("2800").compareTo(base.displayedTotal().average()));
        assertEquals(base.measures(),corrected.measures());
        var actual=new Run("key","plc",base.startedAt(),base.endedAt(),base.observedThrough(),"ENDED",
                base.result(),base.endReason(),true,true,1,base.measures(),Map.of(),Set.of(),
                Map.of("forceDisplayPolicy","ACTUAL",RunHistoryBo.CONFIRMED_FORCES,confirmed),Map.of(),List.of(),
                base.runNo(),Map.of(),null,624000L,WorkTiming.BASIS,800000L);
        assertNull(actual.displayedTotal());
        assertNull(actual.displayedForce("W2","ROPE2"));
    }

    @Test void separatePowerBooksKeepEmptyDevicesAndSortRepresentativeHeights() throws Exception {
        var systems = mock(PageSystemRegistry.class);
        var devices = java.util.stream.IntStream.rangeClosed(1,4)
                .mapToObj(i -> new PageSystemBo.Winch("W"+i,"动力"+i,"W"+i,i,List.of())).toList();
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",devices,Set.of())));
        var queries=mock(ForceDataQueries.class);
        var data=mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        var run=run();
        when(data.run("plc",run.recordCode())).thenReturn(Optional.of(run));
        doAnswer(call -> {
            boolean simple = call.getArgument(3);
            java.util.function.Consumer<ForceManagementData.SheetValue> out = call.getArgument(4);
            var at = LocalDateTime.of(2026,12,4,20,44,48);
            out.accept(new ForceManagementData.SheetValue(DetailMotion.BOTTOM_STOP,new BigDecimal("1.00"),
                    at.minusSeconds(1),1,"s",1,1,1,BigDecimal.ONE,BigDecimal.ZERO));
            int sequence=2;
            for (String height : simple ? List.of("1.50") : List.of("1.10","1.20")) {
                for (int channel : List.of(1,2,3)) out.accept(new ForceManagementData.SheetValue(
                        DetailMotion.UP,new BigDecimal(height),at.plusSeconds(sequence-2),1,"s",sequence,1,channel,
                        BigDecimal.valueOf(channel,1),BigDecimal.valueOf(2)));
                sequence++;
            }
            if (!simple)
                out.accept(new ForceManagementData.SheetValue(DetailMotion.UP,new BigDecimal("1.20"),at.plusSeconds(1),
                        1,"other",3,1,2,BigDecimal.ONE,null));
            out.accept(new ForceManagementData.SheetValue(DetailMotion.TOP_STOP,new BigDecimal("1.50"),
                    at.plusSeconds(2),1,"s",4,1,1,BigDecimal.ONE,BigDecimal.ZERO));
            return null;
        }).when(data).streamRunSheet(eq("plc"),eq(run.recordCode()),eq(1),anyBoolean(),any());
        doAnswer(call -> {
            java.util.function.Consumer<ForceManagementData.SheetValue> out = call.getArgument(4);
            out.accept(new ForceManagementData.SheetValue(DetailMotion.UP,new BigDecimal("27.00"),
                    LocalDateTime.of(2026,12,4,21,0),1,"s",1,2,1,BigDecimal.ONE,null));
            return null;
        }).when(data).streamRunSheet(eq("plc"),eq(run.recordCode()),eq(2),anyBoolean(),any());
        var filters=new ExportTaskBo.Selection(null,null,run.recordCode(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        try(var jobs=new ExportJobs(mock(RuntimeHistoryDao.class),systems,directory.resolve("jobs").toString(),queries)) {
            for(String type:List.of("RUN_SIMPLE","RUN_FULL")) try(var writer=new ExportRows(directory,true)) {
                var task=ExportTaskBo.builder().systemCode("ZQJ-01").deviceId("plc").filters(filters).exportType(type).build();
                long count=jobs.writeReport(task,writer);
                var result=writer.finish();
                assertEquals(count,result.tables().stream().mapToLong(ExportTaskBo.TableCount::rows).sum());
                try(var book=WorkbookFactory.create(result.path().toFile(),null,true)) {
                    assertEquals(5,book.getNumberOfSheets());
                    for (var page : book) for (var row : page) for (var cell : row) {
                        assertEquals(org.apache.poi.ss.usermodel.HorizontalAlignment.CENTER, cell.getCellStyle().getAlignment());
                        assertEquals(org.apache.poi.ss.usermodel.VerticalAlignment.CENTER, cell.getCellStyle().getVerticalAlignment());
                    }
                    boolean simple = type.equals("RUN_SIMPLE");
                    assertEquals(type+"_V4",ExportTaskBo.currentTemplateVersion(type));
                    assertFalse(task.toBuilder().templateVersion(type+"_V3").build().hasCurrentFileTemplate());
                    var summary=book.getSheetAt(0);
                    assertEquals("单次运行记录",summary.getSheetName());
                    assertEquals("单次运行记录",summary.getRow(0).getCell(0).getStringCellValue());
                    var fields=new HashMap<String,org.apache.poi.ss.usermodel.Cell>();
                    for (var r:summary) fields.put(r.getCell(0).getStringCellValue(),r.getCell(1));
                    assertFalse(fields.containsKey("运行用时说明"));
                    assertFalse(fields.containsKey("等待用时说明"));
                    assertEquals("10分24秒",fields.get("本轮运行用时（上行＋下行）").getStringCellValue());
                    assertEquals("32分0秒",fields.get("本轮等待用时").getStringCellValue());
                    assertFalse(fields.containsKey("运行编号"));
                    assertFalse(fields.containsKey("实际结束时间（北京时间）"));
                    assertEquals(3.0,fields.get("传感器最大总拉力（吨）").getNumericCellValue());
                    assertEquals(2.6,fields.get("传感器最小总拉力（吨）").getNumericCellValue());
                    assertEquals(2.8,fields.get("传感器平均总拉力（吨）").getNumericCellValue());
                    assertEquals(5.0,fields.get("设定上行速度（米/分）").getNumericCellValue());
                    assertNull(fields.get("设定下行速度（米/分）"));
                    assertEquals(simple ? 11 : 27, summary.getPhysicalNumberOfRows());
                    for (int slot = 1; slot <= 4; slot++) {
                        for (int rope = 1; rope <= 2; rope++) {
                            String sensor = "传感器" + slot + "-" + rope;
                            assertEquals(!simple, fields.containsKey(sensor + "最大拉力（吨）"), sensor);
                            assertEquals(!simple, fields.containsKey(sensor + "最小拉力（吨）"), sensor);
                        }
                    }
                    if(!simple) {
                        assertEquals(.70,fields.get("传感器1-1最大拉力（吨）").getNumericCellValue());
                        assertEquals(.26,fields.get("传感器1-1最小拉力（吨）").getNumericCellValue());
                        assertTrue(fields.containsKey("传感器4-2最小拉力（吨）"));
                        assertNull(fields.get("传感器4-2最小拉力（吨）"));
                    }
                    assertEquals(2,book.getSheet("动力四号").getPhysicalNumberOfRows());
                    var higher = book.getSheet("动力二号");
                    assertEquals(27.0,higher.getRow(higher.getLastRowNum()).getCell(0).getNumericCellValue());
                    assertEquals(1.0,higher.getRow(higher.getLastRowNum()).getCell(1).getNumericCellValue());
                    assertEquals(3,higher.getPhysicalNumberOfRows(),"前面没有采样的高度不能生成空行");
                    var sheet=book.getSheet("动力一号");
                    assertEquals(simple ? 3 : 7, sheet.getPhysicalNumberOfRows());
                    assertEquals("高度（米）",sheet.getRow(1).getCell(0).getStringCellValue());
                    assertEquals(6,sheet.getRow(1).getLastCellNum());
                    var first=sheet.getRow(2);
                    var last=sheet.getRow(sheet.getLastRowNum());
                    assertEquals(simple?1.50:1.00,first.getCell(0).getNumericCellValue());
                    assertEquals(1.50,last.getCell(0).getNumericCellValue());
                    assertEquals(simple?2:0,first.getCell(4).getNumericCellValue());
                    assertEquals(simple?2:0,last.getCell(4).getNumericCellValue());
                    assertEquals(simple?48:47,first.getCell(5).getLocalDateTimeCellValue().getSecond());
                    assertEquals(simple?48:50,last.getCell(5).getLocalDateTimeCellValue().getSecond());
                    for (int i=3;i<=sheet.getLastRowNum();i++) {
                        assertTrue(sheet.getRow(i).getCell(5).getNumericCellValue()>=sheet.getRow(i-1).getCell(5).getNumericCellValue());
                    }
                    var moving=sheet.getRow(simple?2:3);
                    assertEquals(simple?1.50:1.10,moving.getCell(0).getNumericCellValue());
                    for(int channel=1;channel<=3;channel++)
                        assertEquals(channel/10.0,moving.getCell(channel).getNumericCellValue());
                    assertEquals(simple?"POWER_REPRESENTATIVE":"POWER_DETAIL",result.tables().get(1).rowKind());
                    if(!simple) {
                        assertNull(sheet.getRow(5).getCell(1));
                        assertEquals(1.0,sheet.getRow(5).getCell(2).getNumericCellValue());
                    }
                }
            }
        }
    }
    @Test void simpleUsesOnlyMovingRepresentativesAndFullKeepsActualBatchesWithoutInventingGaps() throws Exception {
        var data=mock(ForceManagementData.class);
        var at=LocalDateTime.of(2026,12,13,15,44,38);
        doAnswer(call -> {
            int slot=call.getArgument(2);
            boolean simple=call.getArgument(3);
            java.util.function.Consumer<ForceManagementData.SheetValue> out=call.getArgument(4);
            if (slot!=3) {
                out.accept(new ForceManagementData.SheetValue(DetailMotion.UP,new BigDecimal("25.50"),
                        at.minusSeconds(30),1,"s",1,slot,1,BigDecimal.ONE,BigDecimal.ZERO));
                out.accept(new ForceManagementData.SheetValue(DetailMotion.UP,new BigDecimal(simple?"26.50":"26.10"),
                        at,1,"s",2,slot,3,BigDecimal.valueOf(.88),BigDecimal.valueOf(2)));
            }
            for(int channel=1;channel<=3;channel++)
                out.accept(new ForceManagementData.SheetValue(DetailMotion.TOP_STOP,
                        new BigDecimal(slot==2?"26.80":"26.43"),at.plusSeconds(11),1,"s",3,slot,channel,
                        BigDecimal.valueOf(.3),BigDecimal.ZERO));
            return null;
        }).when(data).streamRunSheet(eq("plc"),eq("run"),anyInt(),anyBoolean(),any());
        for(boolean simple:List.of(true,false)) try(var writer=new ExportRows(directory,true)) {
            for (int slot=1;slot<=3;slot++) {
                long count=simple?RunWorkbookSheets.simple(data,"plc","run",slot,writer)
                        :RunWorkbookSheets.full(data,"plc","run",slot,writer);
                assertEquals(slot==3?(simple?0:1):(simple?2:3),count);
            }
            try(var book=WorkbookFactory.create(writer.finish().path().toFile(),null,true)) {
                var sheet=book.getSheetAt(0);
                assertEquals(0,sheet.getRow(2).getCell(4).getNumericCellValue());
                assertEquals(simple?26.5:26.1,sheet.getRow(3).getCell(0).getNumericCellValue());
                assertEquals(.88,sheet.getRow(3).getCell(3).getNumericCellValue());
                if(!simple) {
                    assertEquals(26.43,sheet.getRow(4).getCell(0).getNumericCellValue());
                    assertEquals(26.8,book.getSheetAt(1).getRow(4).getCell(0).getNumericCellValue());
                    assertEquals(26.43,book.getSheetAt(2).getRow(2).getCell(0).getNumericCellValue());
                } else {
                    assertEquals(3,book.getSheetAt(1).getLastRowNum());
                    assertEquals(1,book.getSheetAt(2).getLastRowNum());
                }
            }
        }
    }

    @Test void twentyOwnersShareOneWorkbookButNeverADownloadIdentityOrAnOutdatedVersion() throws Exception {
        var dao = mock(RuntimeHistoryDao.class);
        var queries = mock(ForceDataQueries.class);
        var data = mock(ForceManagementData.class);
        var registry = mock(PageSystemRegistry.class);
        when(queries.management()).thenReturn(data);
        when(registry.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(),Set.of())));
        var from = Instant.parse("2026-09-30T16:00:00Z");
        var to = Instant.parse("2026-11-30T16:00:00Z");
        var filters = new ExportTaskBo.Selection(from,to,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var queue = new ArrayDeque<ExportTaskBo>();
        var results = new ArrayList<ExportTaskBo>();
        for (int n=1;n<=22;n++) {
            queue.add(ExportTaskBo.builder().taskCode("EXP-account-"+n).operatorId("user"+n).creatorUserId((long)n)
                    .systemId("site").systemCode("ZQJ-01").deviceId("plc").unit("t").createdAt(Instant.now())
                    .filters(filters).exportType("RUN_MERGED").build());
        }
        when(dao.claimExport(anyString())).thenAnswer(call -> Optional.ofNullable(queue.poll()));
        doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; }).when(dao).exportSnapshot(any());
        doAnswer(call -> {
            ExportTaskBo task=call.getArgument(0);
            if ("SUCCESS".equals(task.state())) results.add(task);
            return null;
        }).when(dao).updateExport(any());
        var version = new java.util.concurrent.atomic.AtomicReference<>("v1");
        when(data.mergedExportVersion("plc",from,to)).thenAnswer(inv -> version.get());
        when(dao.historyRuns("plc",from,to,null,"ALL",false,0,1)).thenReturn(new RunHistoryBo.Page<>(List.of(run()),1));
        var dir=directory.resolve("shared");
        try (var jobs = new ExportJobs(dao,registry,dir.toString(),queries)) {
            for (int i=0;i<20;i++) jobs.cycle();
            assertEquals(20,results.size());
            assertEquals(20,results.stream().map(ExportTaskBo::creatorUserId).distinct().count());
            assertEquals(20,results.stream().map(task->task.files().get(0).fileCode()).distinct().count());
            assertEquals(1,results.stream().map(task->task.files().get(0).relativePath()).distinct().count());
            assertEquals(1,results.stream().map(ExportTaskBo::snapshotAt).distinct().count());
            verify(data,times(20)).mergedExportVersion("plc",from,to);
            verify(data,times(4)).streamRunSheet(eq("plc"),eq("key"),anyInt(),eq(true),any());
            try (var files=Files.list(dir)) {
                assertEquals(1,files.filter(p->p.toString().endsWith(".xlsx")).count());
            }
            var first=results.get(0);
            var second=results.get(1);
            when(dao.export("plc","user2",second.taskCode())).thenReturn(Optional.of(second));
            var access=jobs.access(new com.company.project.domain.param.cleaning.CleaningOperationContext(
                    "request","plc","user2",Set.of("device:read")));
            var original=first.files().get(0);
            assertThrows(com.company.project.domain.exception.PageApiException.class,
                    ()->access.download(first.taskCode(),original.fileCode()));
            assertThrows(com.company.project.domain.exception.PageApiException.class,
                    ()->access.download(second.taskCode(),original.fileCode()));
            assertEquals(dir.resolve(original.relativePath()),access.download(second.taskCode(),second.files().get(0).fileCode()).path());
            var denied=jobs.access(new com.company.project.domain.param.cleaning.CleaningOperationContext(
                    "request","plc","user2",Set.of()));
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    ()->denied.download(second.taskCode(),second.files().get(0).fileCode()));
            version.set("v2");
            jobs.cycle();
            var changed=results.get(20).files().get(0);
            assertNotEquals(original.relativePath(),changed.relativePath());
            Files.delete(dir.resolve(changed.relativePath()));
            jobs.cycle();
            assertNotEquals(changed.relativePath(),results.get(21).files().get(0).relativePath());
            verify(data,times(12)).streamRunSheet(eq("plc"),eq("key"),anyInt(),eq(true),any());
        }
    }

    @Test void reuseExpiresWithoutDeletingOriginalAndNeverCrossesSystemOrRepairEpoch() throws Exception {
        var now=new java.util.concurrent.atomic.AtomicLong();
        var cache=new MergedExportCache(directory,now::get);
        var from=Instant.parse("2026-11-09T16:00:00Z");
        var filters=new ExportTaskBo.Selection(from,from.plusSeconds(86400),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var file=new ExportTaskBo.File("file","one.xlsx","one.xlsx","xlsx",3,45,"RUN_MERGED");
        var path=Files.writeString(directory.resolve(file.relativePath()),"abc");
        var task=ExportTaskBo.builder().systemId("1").systemCode("S").deviceId("device").unit("t").createdAt(from)
                .state("SUCCESS").filters(filters).exportType("RUN_MERGED").snapshotAt(from)
                .templateVersion(ExportTaskBo.currentTemplateVersion("RUN_MERGED")).files(List.of(file)).build();
        var marker=directory.resolve("epoch");
        var key=MergedExportCache.key(task,MergedExportCache.epoch(marker),"version");
        cache.remember(key,task);
        assertNotNull(cache.reuse(key,task));
        var other=task.toBuilder().systemId("2").build();
        assertNull(cache.reuse(MergedExportCache.key(other,"initial","version"),other));
        assertNull(MergedExportCache.key(task.toBuilder().templateVersion("past").build(),"initial","version"));
        assertNull(MergedExportCache.key(task,"initial",null));
        Files.writeString(marker,"busy");
        assertNull(MergedExportCache.key(task,MergedExportCache.epoch(marker),"version"));
        Files.writeString(marker,"a".repeat(32));
        assertNull(cache.reuse(MergedExportCache.key(task,MergedExportCache.epoch(marker),"version"),task));
        now.set(Duration.ofMinutes(10).toNanos());
        assertNull(cache.reuse(key,task));
        assertEquals("abc",Files.readString(path));
    }

    @Test void mergedLimitsNewJobsToTwoShanghaiCalendarMonthsBeforeEnqueueing() throws Exception {
        var dao = mock(RuntimeHistoryDao.class);
        var systems = mock(PageSystemRegistry.class);
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(),Set.of())));
        when(dao.createExport(any())).thenAnswer(call -> call.getArgument(0));
        var zone = ZoneId.of("Asia/Shanghai");
        try (var jobs = new ExportJobs(dao, systems, directory.resolve("months").toString(), mock(ForceDataQueries.class))) {
            var access = jobs.access(new com.company.project.domain.param.cleaning.CleaningOperationContext(
                    "request", "plc", "user", Set.of("device:read")));
            var windows = Map.of("2026-01-01", "2026-02-28", "2028-01-01", "2028-02-29",
                    "2026-07-01", "2026-08-31", "2026-12-18", "2027-02-17", "2026-12-31", "2027-02-27");
            for (var window : windows.entrySet()) {
                var from = LocalDate.parse(window.getKey()).atStartOfDay(zone).toInstant();
                var to = LocalDate.parse(window.getValue()).plusDays(1).atStartOfDay(zone).toInstant();
                var limit = new ExportTaskBo.Selection(from,to,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
                var over = new ExportTaskBo.Selection(from,to.plusSeconds(86400),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
                var error = assertThrows(com.company.project.domain.exception.PageApiException.class,
                        () -> access.create("over-" + from, "RUN_MERGED", "t", over));
                assertEquals("EXPORT_LIMIT_EXCEEDED", error.errorCode());
                assertTrue(error.getMessage().contains(window.getValue()));
                assertEquals(limit, access.create("ok-" + from, "RUN_MERGED", "t", limit).filters());
            }
            verify(dao, times(windows.size())).createExport(any());
            verifyNoMoreInteractions(dao);
        }
    }

    @Test void mergedRejectsMissingReadPermissionBeforeLookupAndEmptyDateRangeBeforeWriting() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var systems=mock(PageSystemRegistry.class);
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(),Set.of())));
        var from=Instant.parse("2026-11-09T16:00:00Z");
        var to=from.plusSeconds(86400);
        var filters=new ExportTaskBo.Selection(from,to,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var task=ExportTaskBo.builder().systemCode("ZQJ-01").deviceId("plc").snapshotAt(to)
                .filters(filters).exportType("RUN_MERGED").build();
        try(var jobs=new ExportJobs(dao,systems,directory.resolve("access").toString());
            var writer=new ExportRows(directory,true)) {
            var access=jobs.access(new com.company.project.domain.param.cleaning.CleaningOperationContext(
                    "request","plc","user",Set.of()));
            assertThrows(org.springframework.security.access.AccessDeniedException.class,
                    () -> access.create("req","RUN_MERGED","t",filters));
            verifyNoInteractions(dao);
            when(dao.historyRuns("plc",from,to,null,"ALL",false,0,1)).thenReturn(new RunHistoryBo.Page<>(List.of(),0));
            var error=assertThrows(com.company.project.domain.exception.PageApiException.class,
                    () -> jobs.writeReport(task,writer));
            assertEquals("NO_HISTORY_RUNS",error.errorCode());
        }
    }

    @Test void mergedWorkbookUsesOneOrderedBatchPerHalfMetreAndCopiesEachPointToItsDevice() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var queries=mock(ForceDataQueries.class);
        var data=mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        var run=run();
        var from=Instant.parse("2026-11-09T16:00:00Z");
        var to=from.plusSeconds(86400);
        var filters=new ExportTaskBo.Selection(from,to,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var task=ExportTaskBo.builder().systemCode("ZQJ-01").deviceId("plc").snapshotAt(to.plusSeconds(60))
                .filters(filters).exportType("RUN_MERGED").build();
        var at=LocalDateTime.of(2026,11,10,8,1,2,123000000);
        doAnswer(call -> {
            java.util.function.Consumer<ForceManagementData.SheetValue> out=call.getArgument(4);
            int seq=0;
            for (String height:List.of("26.50","26.43","6.50","6.50","6.50")) {
                seq++;
                for (int ch=1;ch<=(seq>=4?3:1);ch++)
                    out.accept(new ForceManagementData.SheetValue(DetailMotion.UP,new BigDecimal(height),
                            at.plusSeconds(seq),1,"s",seq,2,ch,BigDecimal.valueOf(seq*10+ch,2),BigDecimal.valueOf(2)));
            }
            return null;
        }).when(data).streamRunSheet(eq("plc"),eq("key"),eq(2),eq(true),any());
        when(dao.historyRuns("plc",from,to,null,"ALL",false,0,1)).thenReturn(new RunHistoryBo.Page<>(List.of(run),1));
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),directory.resolve("merged").toString(),queries);
            var writer=new ExportRows(directory,true)) {
            assertEquals(5,jobs.writeReport(task,writer));
            var result=writer.finish();
            assertEquals(List.of(1L,2L,0L,2L,0L,0L),result.tables().stream().map(ExportTaskBo.TableCount::rows).toList());
            try(var book=WorkbookFactory.create(result.path().toFile(),null,true)) {
                assertEquals(6,book.getNumberOfSheets());
                var summary=book.getSheet("运行批次汇总").getRow(1);
                assertEquals(LocalDateTime.of(2026,11,10,8,0),summary.getCell(1).getLocalDateTimeCellValue());
                assertEquals(10.4,summary.getCell(2).getNumericCellValue());
                assertEquals(32,summary.getCell(3).getNumericCellValue());
                assertEquals(2.8,summary.getCell(9).getNumericCellValue());
                var all=book.getSheet("全部明细（四设备合一）");
                assertTrue(all.getPaneInformation().isFreezePane());
                var point=all.getRow(1);
                assertEquals("动力二号",point.getCell(1).getStringCellValue());
                assertEquals(6.5,point.getCell(2).getNumericCellValue());
                assertEquals(.41,point.getCell(3).getNumericCellValue());
                assertEquals(.43,point.getCell(5).getNumericCellValue());
                assertEquals(at.plusSeconds(4),point.getCell(7).getLocalDateTimeCellValue());
                assertEquals(26.5,all.getRow(2).getCell(2).getNumericCellValue());
                for(int i=2;i<=7;i++) assertEquals(point.getCell(i).getNumericCellValue(),
                        book.getSheet("动力二号").getRow(1).getCell(i-1).getNumericCellValue());
            }
        }
    }

    @Test void reviewedDownSpeedIsScopedAndNeverOverwritesAnArchivedSetting() {
        String key = "RUN-00000000-0000-4000-8000-000000000001";
        var up = BigDecimal.valueOf(2);
        assertEquals(BigDecimal.valueOf(5),HistoricalExportValues.down("TEST-SYSTEM",key,up,null,false));
        assertEquals(BigDecimal.ONE,HistoricalExportValues.down("TEST-SYSTEM",key,up,BigDecimal.ONE,true));
        assertNull(HistoricalExportValues.down("OTHER",key,up,null,false));
        assertNull(HistoricalExportValues.down("TEST-SYSTEM","new-run",up,null,false));
        String shared = "RUN-00000000-0000-4000-8000-000000000002";
        assertEquals(up,HistoricalExportValues.down("TEST-SYSTEM",shared,up,null,false));
        assertNull(HistoricalExportValues.down("TEST-SYSTEM",shared,up,null,true));
        assertEquals(BigDecimal.ONE,HistoricalExportValues.down("TEST-SYSTEM","RUN-00000000-0000-4000-8000-000000000003",up,null,false));
        assertEquals(BigDecimal.valueOf(4),HistoricalExportValues.down("TEST-SYSTEM","RUN-00000000-0000-4000-8000-000000000004",up,null,false));
        assertEquals(BigDecimal.valueOf(5),HistoricalExportValues.down("TEST-SYSTEM","RUN-00000000-0000-4000-8000-000000000005",up,null,false));
    }

    @Test void runDownloadNamesUseRequestDayInBeijingRegardlessOfReportPeriodOrGenerationTime() {
        for (String type : List.of("RUN_MERGED", "RUN_SIMPLE", "RUN_FULL")) {
            var task = ExportTaskBo.builder().exportType(type).systemCode("ZQJ-01")
                    .exportContent("单次运行记录-简洁版-20261207-061422")
                    .createdAt(Instant.parse("2026-12-14T16:00:00Z"))
                    .snapshotAt(Instant.parse("2026-12-15T17:00:00Z")).build();
            String prefix = "rp310自清洁智能体装备_" + (type.equals("RUN_MERGED") ? "合并总表" : "单次运行记录");
            assertEquals(prefix + "_2026-12-15.xlsx", ExportJobs.downloadName(task, ".xlsx"));
            var earlier = task.toBuilder().createdAt(task.createdAt().minusSeconds(1)).build();
            assertEquals(prefix + "_2026-12-14.xlsx", ExportJobs.downloadName(earlier, ".xlsx"));
        }
    }

    @Test void onlyTheConfirmedMissingWaitIsFilledForCompletedRuns() {
        var base = run();
        String key = "RUN-00000000-0000-4000-8000-000000000006";
        java.util.function.BiFunction<String, Instant, Run> historical = (code, end) ->
                new Run(code, "plc", base.startedAt(), end, base.observedThrough(), end == null ? "RUNNING" : "ENDED",
                        base.result(), base.endReason(), true, true, 1, base.measures(), Map.of(), Set.of(),
                        Map.of(), Map.of(), List.of(), base.runNo(), Map.of(), null, 624000L, WorkTiming.BASIS, 800000L);
        var target = historical.apply(key, base.endedAt());
        var timing = HistoricalExportValues.timing("TEST-SYSTEM", target);
        assertEquals(10800L, timing.waiting().seconds());
        assertEquals("3小时0分0秒", timing.waiting().exported());
        assertEquals("10分24秒", timing.motion().exported());
        assertNull(HistoricalExportValues.timing("OTHER", target).waiting().seconds());
        assertNull(HistoricalExportValues.timing("TEST-SYSTEM", historical.apply("other", base.endedAt())).waiting().seconds());
        assertNull(HistoricalExportValues.timing("TEST-SYSTEM", historical.apply(key, null)).waiting().seconds());
        var existing = new Run(key, "plc", base.startedAt(), base.endedAt(), base.observedThrough(), "ENDED",
                base.result(), base.endReason(), true, true, 1, base.measures(), Map.of(), Set.of(),
                base.configuration(), Map.of(), List.of(), base.runNo(), Map.of(), null, 624000L, WorkTiming.BASIS, 800000L);
        assertEquals(1920L, HistoricalExportValues.timing("TEST-SYSTEM", existing).waiting().seconds());
    }

    @Test void reviewedBatchUsesFiveAndDoesNotOverrideReadings() {
        for (var key : List.of("RUN-00000000-0000-4000-8000-000000000007", "RUN-00000000-0000-4000-8000-000000000008",
                "RUN-00000000-0000-4000-8000-000000000009", "RUN-00000000-0000-4000-8000-000000000010",
                "RUN-00000000-0000-4000-8000-000000000011")) {
            assertEquals(BigDecimal.valueOf(5), HistoricalExportValues.down("TEST-SYSTEM", key, BigDecimal.valueOf(2), null, true));
            assertEquals(BigDecimal.ONE, HistoricalExportValues.down("TEST-SYSTEM", key, BigDecimal.valueOf(2), BigDecimal.ONE, true));
        }
    }

    @Test void archivedSpeedSettingsRespectIndependentDownSpeedAndMissingValues() throws Exception {
        var systems = mock(PageSystemRegistry.class);
        var winch = new PageSystemBo.Winch("W1","动力一号","W1",1,List.of());
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(winch),Set.of())));
        var queries = mock(ForceDataQueries.class);
        var data = mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        var filters = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue("{\"recordCode\":\"key\"}",ExportTaskBo.Selection.class);
        String up = "groupSpeedMetersPerMinute", down = "downSpeedMetersPerMinute";
        record Case(Map<String,Integer> settings, ForceManagementData.ArchivedSpeeds archive,
                    Double expectedUp, Double expectedDown) {}
        var shared = new ForceManagementData.ArchivedSpeeds(BigDecimal.valueOf(4),null,false);
        var independent = new ForceManagementData.ArchivedSpeeds(BigDecimal.valueOf(2),BigDecimal.valueOf(5),true);
        var missing = new ForceManagementData.ArchivedSpeeds(BigDecimal.valueOf(2),null,true);
        var cases = List.of(new Case(Map.of(up,2),null,2.0,null), new Case(Map.of(up,2,down,3),independent,2.0,3.0),
                new Case(Map.of(down,3),null,null,3.0), new Case(Map.of(),null,null,null),
                new Case(Map.of(),shared,4.0,null), new Case(Map.of(up,2),independent,2.0,5.0),
                new Case(Map.of(up,2),missing,2.0,null));
        try (var jobs = new ExportJobs(mock(RuntimeHistoryDao.class),systems,directory.resolve("jobs").toString(),queries)) {
            for (var example : cases) {
                when(data.run("plc","key")).thenReturn(Optional.of(run(example.settings())));
                when(data.archivedSpeeds("plc","key")).thenReturn(Optional.ofNullable(example.archive()));
                for (String type : List.of("RUN_SIMPLE","RUN_FULL")) try (var writer = new ExportRows(directory,true)) {
                    jobs.writeReport(ExportTaskBo.builder().systemCode("ZQJ-01").deviceId("plc")
                            .filters(filters).exportType(type).build(),writer);
                    try (var book = WorkbookFactory.create(writer.finish().path().toFile(),null,true)) {
                        var speeds = new HashMap<String,Double>();
                        for (var row : book.getSheetAt(0)) {
                            String label = row.getCell(0).getStringCellValue();
                            if (label.startsWith("设定") && row.getCell(1) != null)
                                speeds.put(label,row.getCell(1).getNumericCellValue());
                        }
                        assertEquals(example.expectedUp(),speeds.get("设定上行速度（米/分）"));
                        assertEquals(example.expectedDown(),speeds.get("设定下行速度（米/分）"));
                    }
                }
            }
        }
    }

    @Test void bothVersionsKeepWholeOverviewAndOnlySelectedSheetsAfterTaskRoundTrip() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var selection = mapper.readValue("{\"recordCode\":\"key\",\"winchSlots\":[3,1]}", ExportTaskBo.Selection.class);
        selection = mapper.readValue(mapper.writeValueAsString(selection), ExportTaskBo.Selection.class);
        assertEquals(List.of(1,3),selection.winchSlots());
        var systems = mock(PageSystemRegistry.class);
        var devices = java.util.stream.IntStream.rangeClosed(1,4)
                .mapToObj(i -> new PageSystemBo.Winch("W"+i,"动力"+i,"W"+i,i,List.of())).toList();
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",devices,Set.of())));
        var queries=mock(ForceDataQueries.class);
        var data=mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        when(data.run("plc","key")).thenReturn(Optional.of(run()));
        try(var jobs=new ExportJobs(mock(RuntimeHistoryDao.class),systems,directory.resolve("jobs").toString(),queries)) {
            for(String type:List.of("RUN_SIMPLE","RUN_FULL")) try(var writer=new ExportRows(directory,true)) {
                jobs.writeReport(ExportTaskBo.builder().deviceId("plc").filters(selection).exportType(type).build(),writer);
                var result=writer.finish();
                assertEquals(List.of("单次运行记录","动力一号","动力三号"),result.tables().stream().map(ExportTaskBo.TableCount::tableName).toList());
                try(var book=WorkbookFactory.create(result.path().toFile(),null,true)) {
                    assertEquals(3,book.getNumberOfSheets());
                    assertEquals("动力三号",book.getSheetName(2));
                    if ("RUN_FULL".equals(type))
                        assertEquals("传感器4-2最小拉力（吨）",book.getSheetAt(0).getRow(26).getCell(0).getStringCellValue());
                    else
                        assertEquals(10,book.getSheetAt(0).getLastRowNum());
                }
            }
        }
        verify(data,never()).streamRunSheet(anyString(),anyString(),eq(2),anyBoolean(),any());
    }

    @Test void runAndReadingExportsUseTheirOwnArchivedDisplayHeights() throws Exception {
        var systems = mock(PageSystemRegistry.class);
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(),Set.of())));
        var queries = mock(ForceDataQueries.class);
        var data = mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        var run = run();
        var runFilter = new ForceManagementData.Filter(null, null, null, null, run.recordCode());
        var allReadings = new ForceManagementData.Filter(run.startedAt(), run.startedAt().plusSeconds(3600), null, null, null);
        var time = run.startedAt().atOffset(ZoneOffset.UTC);
        var measured = new ForceManagementData.Row(null,"动力1","钢绳1",new BigDecimal("1.50"),
                new BigDecimal("1.29"),new BigDecimal("0.64"),null,time,false,"GOOD");
        var reference = new ForceManagementData.Row(null,"动力1","钢绳2",new BigDecimal("2.00"),
                null,new BigDecimal("0.61"),null,time,true,"REFERENCE");
        var detail = new ForceManagementData.Row(null,"动力1","钢绳1",new BigDecimal("1.30"),
                new BigDecimal("1.29"),new BigDecimal("0.64"),null,time,false,"GOOD");
        var total = new ForceManagementData.Row(null,"动力1","传感器合力",new BigDecimal("1.29"),
                new BigDecimal("1.29"),new BigDecimal("1.28"),null,time,false,"GOOD");
        when(data.run("plc", run.recordCode())).thenReturn(Optional.of(run));
        when(data.representativeRows("plc",runFilter,null,500))
                .thenReturn(new ForceDataQueries.Slice<>(List.of(measured,reference),2));
        when(data.rows("plc",runFilter,true,null,0,500,false))
                .thenReturn(new ForceDataQueries.Slice<>(List.of(total),1));
        when(data.rows("plc",allReadings,false,null,0,500,false))
                .thenReturn(new ForceDataQueries.Slice<>(List.of(detail),1));
        var filters = new ExportTaskBo.Selection(allReadings.from(),allReadings.to(),run.recordCode(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var task = ExportTaskBo.builder().systemCode("ZQJ-01").deviceId("plc").filters(filters).build();
        try (var jobs = new ExportJobs(mock(RuntimeHistoryDao.class),systems,directory.resolve("jobs").toString(),queries)) {
            for (boolean singleRun : List.of(true,false)) try (var writer = new ExportRows(directory)) {
                jobs.writeReport(task.toBuilder().exportType(singleRun ? "RUN_DETAIL" : "FORCE_READINGS").build(), writer);
                var result = writer.finish();
                String heightLabel = singleRun ? "代表高度（米）" : "高度（米）";
                String expectedHeight = singleRun ? "1.50" : "1.30";
                try (var input = Files.newInputStream(result.path()); var workbook = WorkbookFactory.create(input)) {
                    var sheet = workbook.getSheet("拉力明细");
                    assertEquals(heightLabel,sheet.getRow(0).getCell(3).getStringCellValue());
                    var formatter = new org.apache.poi.ss.usermodel.DataFormatter(Locale.ROOT);
                    assertEquals(expectedHeight,formatter.formatCellValue(sheet.getRow(1).getCell(3)));
                    assertEquals("0.64",formatter.formatCellValue(sheet.getRow(1).getCell(4)));
                    if (singleRun) {
                        assertEquals("2.00",formatter.formatCellValue(sheet.getRow(2).getCell(3)));
                        assertEquals("钢绳2（历史参考）",sheet.getRow(2).getCell(2).getStringCellValue());
                        assertEquals("1.29",formatter.formatCellValue(workbook.getSheet("总拉力").getRow(1).getCell(3)));
                    }
                }
                try (var zip = new ZipFile(result.path().resolveSibling("output.zip").toFile())) {
                    var entry = zip.getEntry("拉力明细-001.csv");
                    var csv = new String(zip.getInputStream(entry).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                    assertTrue(csv.contains(heightLabel));
                    assertTrue(csv.contains("\""+expectedHeight+"\",\"0.64\""));
                    assertFalse(csv.contains("1.29"));
                    if (singleRun) {
                        assertTrue(csv.contains("\"钢绳2（历史参考）\",\"2.00\",\"0.61\""));
                    }
                }
            }
        }
    }

    @Test void deviceTotalsFollowTheirOwnCursorAcrossPages() throws Exception {
        var queries = mock(ForceDataQueries.class);
        var data = mock(ForceManagementData.class);
        when(queries.management()).thenReturn(data);
        var filter = new ForceManagementData.Filter(Instant.parse("2026-12-04T12:00:00Z"), Instant.parse("2026-12-04T13:00:00Z"), null, null, null);
        var time = OffsetDateTime.parse("2026-12-04T20:44:48+08:00");
        var cursor = new ForceManagementData.Cursor(time.toLocalDateTime(), 1, "s", 1, 1, 1, 1, 500);
        var total = new ForceManagementData.Row(cursor, "动力一号", "传感器合力", BigDecimal.ONE,
                null, new BigDecimal("1.28"), null, time, false, "GOOD");
        when(data.rows("plc", filter, true, null, 0, 500, false))
                .thenReturn(new ForceDataQueries.Slice<>(Collections.nCopies(500, total), 501));
        when(data.rows("plc", filter, true, cursor, 0, 500, false))
                .thenReturn(new ForceDataQueries.Slice<>(List.of(total), 501));
        var filters = new ExportTaskBo.Selection(filter.from(),filter.to(),null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var task = ExportTaskBo.builder().deviceId("plc").filters(filters).exportType("DEVICE_FORCE_TOTALS").build();
        try (var jobs = new ExportJobs(mock(RuntimeHistoryDao.class), mock(PageSystemRegistry.class),
                directory.resolve("jobs").toString(), queries); var writer = new ExportRows(directory)) {
            assertEquals(501, jobs.writeReport(task, writer));
            var result = writer.finish();
            assertEquals("DEVICE_FORCE_TOTAL", result.tables().get(0).rowKind());
            try (var book = WorkbookFactory.create(result.path().toFile(), null, true)) {
                assertEquals(1, book.getNumberOfSheets());
                var last = book.getSheet("总拉力").getRow(501);
                assertEquals(501, last.getCell(0).getNumericCellValue());
                assertEquals(1.28, last.getCell(4).getNumericCellValue());
            }
            assertThrows(IllegalArgumentException.class,
                    () -> jobs.writeReport(task.toBuilder().exportType("UNKNOWN").build(), writer));
        }
    }

    @Test void listAndOverviewDropInternalFieldsAndKeepAlignedMotionAndResultInExcelAndCsv() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var systems=mock(PageSystemRegistry.class);
        when(systems.all()).thenReturn(List.of(new PageSystemBo("ZQJ-01","系统","plc",List.of(),Set.of())));
        when(dao.run("plc","key")).thenReturn(Optional.of(run()));
        var filters=new ExportTaskBo.Selection(null,null,"key",null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-TEST").systemCode("ZQJ-01").deviceId("plc")
                .unit("t").exportType("RUN_LIST").filters(filters).snapshotAt(Instant.parse("2026-11-11T00:00:00Z")).build();
        try(var jobs=new ExportJobs(dao,systems,directory.resolve("jobs").toString())) {
            for(boolean overview:new boolean[]{false,true}) try(var writer=new ExportRows(directory)) {
                var method=ExportJobs.class.getDeclaredMethod(overview?"writeRunOverview":"writeRuns",
                        overview?new Class<?>[]{ExportTaskBo.class,Run.class,ExportRows.class}:new Class<?>[]{ExportTaskBo.class,ExportRows.class});
                method.setAccessible(true);
                long count=(Long)(overview?method.invoke(jobs,task,run(),writer):method.invoke(jobs,task,writer));
                assertEquals(overview?10L:1L,count);
                var result=writer.finish();
                try(var input=Files.newInputStream(result.path());var workbook=WorkbookFactory.create(input)) {
                    var sheet=workbook.getSheetAt(0);
                    assertEquals(overview?11:2,sheet.getPhysicalNumberOfRows());
                    for (var row : sheet) for (var cell : row)
                        assertFalse(cell.toString().contains("用时说明"));
                    if(!overview) {
                        assertEquals(9,sheet.getRow(0).getLastCellNum());
                        assertEquals(9,sheet.getRow(1).getLastCellNum());
                        assertEquals("本轮运行用时",sheet.getRow(0).getCell(5).getStringCellValue());
                        assertEquals("10分24秒",sheet.getRow(1).getCell(5).getStringCellValue());
                        assertEquals("本轮等待用时",sheet.getRow(0).getCell(6).getStringCellValue());
                        assertEquals("32分0秒",sheet.getRow(1).getCell(6).getStringCellValue());
                        assertEquals("异常结束",sheet.getRow(1).getCell(4).getStringCellValue());
                    }
                }
                try(var zip=new ZipFile(result.path().getParent().resolve("output.zip").toFile())) {
                    var csv=new String(zip.getInputStream(zip.entries().nextElement()).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                    for(String field:List.of("运行用时说明","等待用时说明","计时口径","归档经过时长","启动方式","异常次数","顶部停留","中转时间","现场急停","异常原因"))
                        assertFalse(csv.contains(field),field);
                    assertTrue(csv.contains("10分24秒")); assertTrue(csv.contains("32分0秒")); assertTrue(csv.contains("异常结束"));
                    if(!overview) for(String line:csv.split("\\r?\\n")) assertEquals(9,line.split(",",-1).length);
                }
            }
        }
    }
}
