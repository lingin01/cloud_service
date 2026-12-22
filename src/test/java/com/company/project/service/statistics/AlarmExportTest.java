package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import com.company.project.repository.cleaning.RuntimeHistoryDao;
import com.company.project.repository.device.PageSystemRegistry;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AlarmExportTest {
    @TempDir Path temporary;

    @Test void realtimePressureDoesNotClaimAJobOrPublishAPartialWorkbook() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var filters=new ExportTaskBo.Selection(Instant.EPOCH,Instant.EPOCH.plusSeconds(60),null,null,null,null,null,null,null,null,null,null,"NORMAL",null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-defer").systemCode("SYS").deviceId("plc").exportType("EXCEPTIONS").filters(filters).build();
        when(dao.claimExport(anyString())).thenReturn(Optional.of(task));
        var available=new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call->{available.set(false);call.<Runnable>getArgument(0).run();return null;}).when(dao).exportSnapshot(any());
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),temporary.toString(),null,available::get)) {
            jobs.cycle();
            verify(dao,never()).claimExport(anyString());
            available.set(true);
            jobs.cycle();
        }
        verify(dao).claimExport(anyString());
        verify(dao).updateExport(argThat(t->"QUEUED".equals(t.state()) && t.files().isEmpty()
                && t.snapshotAt()==null && t.outputRows()==0 && t.taskCode().equals("EXP-defer")));
        assertFalse(Files.exists(temporary.resolve("EXP-defer.xlsx")));
    }
    private static Event event(String code,String severity) {
        return new Event(code,"plc",null,"FAULT/20","PLC",20,1,"钢绳/连接","拉力异常",true,severity,Instant.EPOCH,null,1,null,null);
    }
    private void assertOnlyNormalAlarm(String code) throws Exception {
        try (var book = WorkbookFactory.create(temporary.resolve(code + ".xlsx").toFile(), null, true)) {
            var sheet = book.getSheetAt(0);
            assertEquals(2, sheet.getPhysicalNumberOfRows());
            assertEquals("normal", sheet.getRow(1).getCell(1).getStringCellValue());
            assertEquals("NORMAL", sheet.getRow(1).getCell(6).getStringCellValue());
        }
    }
    @Test void normalOnlyExportQueriesNormalAlarmsAndWritesTheirActualLevel() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var filters=new ExportTaskBo.Selection(Instant.EPOCH,Instant.EPOCH.plusSeconds(60),null,null,null,null,null,null,null,null,null,null,"NORMAL",null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-normal").systemCode("SYS").deviceId("plc").exportType("EXCEPTIONS").filters(filters).build();
        when(dao.claimExport(anyString())).thenReturn(Optional.of(task));
        when(dao.events("plc",filters.startTime(),filters.endTime(),true,null,null,null,Set.of("NORMAL"),0,500))
                .thenReturn(new Page<>(List.of(event("normal","NORMAL")),1));
        doAnswer(call->{call.<Runnable>getArgument(0).run();return null;}).when(dao).exportSnapshot(any());
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),temporary.toString())) {jobs.cycle();}
        assertOnlyNormalAlarm(task.taskCode());
        var updates=ArgumentCaptor.forClass(ExportTaskBo.class);verify(dao,atLeastOnce()).updateExport(updates.capture());
        var result=updates.getValue();assertEquals("SUCCESS",result.state());assertEquals(1,result.outputRows());
    }
    @Test void uncertainCommitKeepsWorkbookAndRetriesBeforeClaimingTheNextExport() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var filters=new ExportTaskBo.Selection(Instant.EPOCH,Instant.EPOCH.plusSeconds(60),null,null,null,null,null,null,null,null,null,null,"NORMAL",null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-retry").systemCode("SYS").deviceId("plc").storeId("owner")
                .startedAt(Instant.now()).exportType("EXCEPTIONS").filters(filters).build();
        when(dao.claimExport(anyString())).thenReturn(Optional.of(task)).thenReturn(Optional.empty());
        when(dao.events("plc",filters.startTime(),filters.endTime(),true,null,null,null,Set.of("NORMAL"),0,500))
                .thenReturn(new Page<>(List.of(event("normal","NORMAL")),1));
        doAnswer(call->{call.<Runnable>getArgument(0).run();return null;}).when(dao).exportSnapshot(any());
        doThrow(new IllegalStateException("commit unknown")).when(dao).updateExport(argThat(t->"SUCCESS".equals(t.state())));
        doThrow(new IllegalStateException("still offline")).doNothing().when(dao).retryExportResult(any());
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),temporary.toString())) {
            assertThrows(IllegalStateException.class,jobs::cycle);
            assertOnlyNormalAlarm(task.taskCode());
            assertThrows(IllegalStateException.class,jobs::cycle);
            verify(dao).claimExport(anyString());
            jobs.cycle();
            verify(dao,times(2)).retryExportResult(argThat(t->"SUCCESS".equals(t.state()) && t.files().size()==1));
            verify(dao,never()).updateExport(argThat(t->"FAILED".equals(t.state())));
            verify(dao).exportSnapshot(any());
            assertOnlyNormalAlarm(task.taskCode());
        }
    }

    @Test void explicitlySelectedEventIdsStillRespectSeverityFilter() throws Exception {
        var dao=mock(RuntimeHistoryDao.class);
        var filters=new ExportTaskBo.Selection(Instant.EPOCH,Instant.EPOCH.plusSeconds(60),null,null,List.of("normal","serious"),null,null,null,null,null,null,null,"NORMAL",null,null,null,null,null);
        var task=ExportTaskBo.builder().taskCode("EXP-selected").systemCode("SYS").deviceId("plc").exportType("EXCEPTIONS").filters(filters).build();
        when(dao.claimExport(anyString())).thenReturn(Optional.of(task));
        when(dao.event("plc","normal")).thenReturn(Optional.of(event("normal","NORMAL")));
        when(dao.event("plc","serious")).thenReturn(Optional.of(event("serious","SERIOUS")));
        doAnswer(call->{call.<Runnable>getArgument(0).run();return null;}).when(dao).exportSnapshot(any());
        try(var jobs=new ExportJobs(dao,mock(PageSystemRegistry.class),temporary.toString())) {jobs.cycle();}
        assertOnlyNormalAlarm(task.taskCode());
    }
}
