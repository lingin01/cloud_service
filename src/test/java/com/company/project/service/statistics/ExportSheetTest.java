package com.company.project.service.statistics;

import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipFile;

import static com.company.project.service.statistics.ExportSheet.column;
import static org.junit.jupiter.api.Assertions.*;

class ExportSheetTest {
    @TempDir Path root;
    record Sample(String code, BigDecimal force) {}

    @Test void differentLayoutsKeepTheirOwnTitleOrderPrecisionFilterAndCsvHeader() throws Exception {
        var summary = new ExportSheet<Sample>("概况", "SUMMARY", false, List.of(
                column("轮号", 18, Sample::code), column("拉力", 16, 2, Sample::force)));
        var detail = new ExportSheet<Sample>("对比", "COMPARE", true, "两轮对比", List.of(
                column("总拉力", 30, 4, Sample::force), column("运行编号", 20, Sample::code)));
        var sample = new Sample("0007", new BigDecimal("2.85673"));
        try (var writer = new ExportRows(root, true)) {
            var first = writer.open(summary);
            first.write(sample);
            var second = writer.open(detail);
            assertThrows(IllegalStateException.class, () -> first.write(sample));
            second.write(sample);
            second.write(new Sample("0008", null));
            writer.appendSummary("有效轮次", "1");
            var result = writer.finish();
            assertEquals(List.of(2L, 2L), result.tables().stream().map(t -> t.rows()).toList());
            var format = new DataFormatter(Locale.ROOT);
            try (var book = WorkbookFactory.create(result.path().toFile(), null, true)) {
                var a = book.getSheetAt(0);
                var b = (XSSFSheet) book.getSheetAt(1);
                assertEquals("0007", a.getRow(1).getCell(0).getStringCellValue());
                assertEquals("2.86", format.formatCellValue(a.getRow(1).getCell(1)));
                assertEquals("有效轮次", a.getRow(2).getCell(0).getStringCellValue());
                assertEquals("A1:B1", b.getMergedRegion(0).formatAsString());
                assertEquals("两轮对比", b.getRow(0).getCell(0).getStringCellValue());
                assertEquals("A2:B4", b.getCTWorksheet().getAutoFilter().getRef());
                assertEquals(2, b.getPaneInformation().getHorizontalSplitPosition());
                assertEquals(30 * 256, b.getColumnWidth(0));
                assertEquals("2.8567", format.formatCellValue(b.getRow(2).getCell(0)));
                assertEquals(2.85673, b.getRow(2).getCell(0).getNumericCellValue());
                assertNull(b.getRow(3).getCell(0));
            }
            try (var zip = new ZipFile(result.path().resolveSibling("output.zip").toFile())) {
                String csv = new String(zip.getInputStream(zip.getEntry("对比-001.csv")).readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(csv.startsWith("\uFEFF\"总拉力\",\"运行编号\"\r\n\"2.85673\",\"0007\""));
            }
        }
    }

    @Test void selectedRunsCanBuildColumnsAtRuntimeEvenWhenThereAreNoRows() throws Exception {
        var columns = new ArrayList<ExportSheet.Column<List<Double>>>();
        columns.add(column("高度", 14, 2, values -> values.get(0)));
        for (String code : List.of("20261204005", "20261204006")) {
            int index = columns.size();
            columns.add(column(code, 20, 4, values -> values.get(index)));
        }
        var spec = new ExportSheet<>("按高度对比", "HEIGHTS", true, columns);
        columns.clear();
        assertArrayEquals(new Object[]{1.5, 2.3, 2.4}, spec.values(List.of(1.5, 2.3, 2.4)));
        try (var writer = new ExportRows(root)) {
            writer.open(spec);
            var result = writer.finish();
            assertEquals(0, result.tables().get(0).rows());
            try (var book = WorkbookFactory.create(result.path().toFile(), null, true)) {
                assertEquals("20261204006", book.getSheetAt(0).getRow(0).getCell(2).getStringCellValue());
            }
        }
    }

    @Test void largeManagementExportKeepsCsvHeadersAndEscapesTextAfterExcelIsReleased() throws Exception {
        var spec = new ExportSheet<String>("明细", "DATA", true, List.of(column("编号", 18, x -> x)));
        try (var writer = new ExportRows(root)) {
            var rows = writer.open(spec);
            for (int i = 0; i < 100_001; i++) rows.write("=1+1");
            writer.open(ManagementSheets.deviceTotals());
            var result = writer.finish();
            assertEquals(".zip", result.extension());
            assertEquals(List.of(100_000L, 1L, 0L), result.tables().stream().map(t -> t.rows()).toList());
            try (var zip = new ZipFile(result.path().toFile())) {
                var entry = zip.getEntry("明细-002.csv");
                assertEquals("\uFEFF\"编号\"\r\n\"'=1+1\"\r\n",
                        new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        try (var children = Files.list(root)) {
            assertEquals(0, children.count());
        }
    }
}
