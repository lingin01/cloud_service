package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo.TableCount;
import com.company.project.domain.bo.ForceReadingPrecision;
import com.company.project.domain.bo.telemetry.HistoryTimingDisplay;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Run;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.DefaultIndexedColorMap;
import org.apache.poi.xssf.usermodel.XSSFColor;

/** 按批次流式生成一张汇总、一张四机明细和四张分表，不在内存中累积整个日期范围。 */
final class MergedRunWorkbook {
    private final SXSSFWorkbook workbook;
    private final List<TableCount> sheets;
    private final ExportRows.Rows<Object[]> counter;
    private final CellStyle heading, body, minutes, startTime, detailTime;
    private final int[] counts = new int[6];
    private final int[] columns = new int[6];

    MergedRunWorkbook(SXSSFWorkbook workbook, List<TableCount> sheets, ExportRows.Rows<Object[]> counter) {
        this.workbook = workbook;
        this.sheets = sheets;
        this.counter = counter;
        var font = workbook.createFont();
        font.setFontName("宋体");
        font.setFontHeightInPoints((short) 11);
        font.setColor(IndexedColors.WHITE.getIndex());
        font.setBold(true);
        body = bordered();
        heading = bordered();
        heading.setFont(font);
        heading.setAlignment(HorizontalAlignment.CENTER);
        heading.setVerticalAlignment(VerticalAlignment.CENTER);
        heading.setWrapText(true);
        heading.setFillForegroundColor(new XSSFColor(new java.awt.Color(0x1F4E79), new DefaultIndexedColorMap()));
        heading.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        minutes = bordered();
        minutes.setDataFormat(workbook.createDataFormat().getFormat("0.00"));
        startTime = bordered();
        startTime.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
        detailTime = workbook.createCellStyle();
        detailTime.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd h:mm:ss"));
        create("运行批次汇总", new int[]{6,20,18,18,11,16,16,16,16,16},
                "序号", "运行批次开始时间", "本轮运行用时(分钟)", "本轮等待用时(分钟)", "运行结果",
                "设定上行速度（米/分）", "设定下行速度（米/分）", "传感器最大总拉力（吨）",
                "传感器最小总拉力（吨）", "传感器平均总拉力（吨）");
        create("全部明细（四设备合一）", new int[]{20,11,10,15,15,16,14,20},
                "运行批次开始时间", "设备", "高度（米）", "拉力传感器1（吨）", "拉力传感器2（吨）",
                "伺服电机拉力（吨）", "速度（米/分）", "时间（北京时间）");
        for (int slot = 1; slot <= 4; slot++) {
            create(RunWorkbookSheets.title(slot), new int[]{20,10,16,16,16,14,20},
                    "运行批次开始时间", "高度（米）", "拉力传感器" + slot + "-1（吨）",
                    "拉力传感器" + slot + "-2（吨）", "伺服电机拉力（吨）", "速度（米/分）", "时间（北京时间）");
        }
    }

    private CellStyle bordered() {
        var style = workbook.createCellStyle();
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        short grey = IndexedColors.GREY_25_PERCENT.getIndex();
        style.setTopBorderColor(grey);
        style.setBottomBorderColor(grey);
        style.setLeftBorderColor(grey);
        style.setRightBorderColor(grey);
        return style;
    }

    private void create(String name, int[] widths, String... labels) {
        columns[workbook.getNumberOfSheets()] = labels.length;
        var sheet = workbook.createSheet(name);
        sheet.createFreezePane(0, 1);
        var row = sheet.createRow(0);
        row.setHeightInPoints(28.8f);
        for (int i = 0; i < labels.length; i++) {
            sheet.setColumnWidth(i, widths[i] * 256);
            var cell = row.createCell(i);
            cell.setCellValue(labels[i]);
            cell.setCellStyle(heading);
        }
    }

    private static BigDecimal minutes(Long seconds) {
        return seconds == null ? null : BigDecimal.valueOf(seconds).divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
    }

    void summary(Run run, LocalDateTime start, String result, BigDecimal up, BigDecimal down,
                 HistoryTimingDisplay.Values timing) throws IOException {
        var total = run.displayedTotal();
        write(0, counts[0] + 1, start, minutes(timing.motion().seconds()), minutes(timing.waiting().seconds()),
                result, up, down, total == null ? null : ForceReadingPrecision.tonnes(total.maximum()),
                total == null ? null : ForceReadingPrecision.tonnes(total.minimum()),
                total == null ? null : ForceReadingPrecision.tonnes(total.average()));
    }

    void point(LocalDateTime start, int slot, RunWorkbookSheets.Line p) throws IOException {
        write(1, start, RunWorkbookSheets.title(slot), p.height(), p.first(), p.second(), p.motor(), p.speed(), p.time());
        write(slot + 1, start, p.height(), p.first(), p.second(), p.motor(), p.speed(), p.time());
    }

    private void write(int index, Object... fields) throws IOException {
        counter.write(fields);
        var row = workbook.getSheetAt(index).createRow(++counts[index]);
        for (int i = 0; i < fields.length; i++) {
            var cell = row.createCell(i);
            if (index == 0) cell.setCellStyle(i == 2 || i == 3 ? minutes : body);
            if (fields[i] instanceof LocalDateTime time) {
                cell.setCellValue(time);
                cell.setCellStyle(index == 0 ? startTime : detailTime);
            } else if (fields[i] instanceof Number n) cell.setCellValue(n.doubleValue());
            else if (fields[i] instanceof String text) cell.setCellValue(text);
        }
    }

    long complete() {
        long rows = 0;
        for (int i = 0; i < counts.length; i++) {
            var sheet = workbook.getSheetAt(i);
            sheet.setAutoFilter(new CellRangeAddress(0, counts[i], 0, columns[i] - 1));
            String kind = i == 0 ? "RUN_OVERVIEW" : i == 1 ? "ALL_REPRESENTATIVES" : "POWER_REPRESENTATIVE";
            sheets.add(new TableCount(sheet.getSheetName(), kind, counts[i]));
            rows += counts[i];
        }
        return rows;
    }
}
