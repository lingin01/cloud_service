package com.company.project.service.statistics;

import com.company.project.domain.bo.ExportTaskBo;
import com.company.project.domain.exception.PageApiException;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Sheet;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 通用文件写入器。指定保留 Excel 的任务始终输出工作簿，其他任务超限后改发 CSV 分片。 */
final class ExportRows implements AutoCloseable {
    private static final int XLSX_LIMIT = 50_000;
    private static final int CSV_ROWS = 100_000;
    private static final int MAX_ROWS = 1_000_000;
    private static final long MAX_BYTES = 200L * 1024 * 1024;
    private static final byte[] UTF8_BOM = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final Path directory;
    private final Path archive;
    private final long deadline = System.nanoTime() + Duration.ofMinutes(20).toNanos();
    private final List<ExportTaskBo.TableCount> tables = new ArrayList<>();
    private final List<ExportTaskBo.TableCount> sheets = new ArrayList<>();
    private final Map<Integer, CellStyle> decimalStyles = new HashMap<>();
    private final ZipOutputStream zip;
    private SXSSFWorkbook workbook;
    private Sheet sheet;
    private byte[] header;
    private int count;
    private int tableCount, headerColumns;
    private int partNumber;
    private int partCount;
    private String partName;
    private String tableName = "数据";
    private String rowKind = "DATA";
    private boolean formatDecimals;
    private boolean filter;
    private ExportSheet<?> layout;
    private int headerIndex;
    private int[] widths = new int[0];
    private long sheetNumber;
    private long bytes;
    private boolean zipClosed;

    private final boolean alwaysXlsx;
    private CellStyle heading, dateTime, body;

    private CellStyle centeredStyle() {
        var style = workbook.createCellStyle();
        style.setAlignment(org.apache.poi.ss.usermodel.HorizontalAlignment.CENTER);
        style.setVerticalAlignment(org.apache.poi.ss.usermodel.VerticalAlignment.CENTER);
        return style;
    }

    ExportRows(Path root) throws IOException {
        this(root,false);
    }

    ExportRows(Path root, boolean alwaysXlsx) throws IOException {
        this.alwaysXlsx = alwaysXlsx;
        directory = Files.createTempDirectory(root, "export-");
        archive = directory.resolve("output.zip");
        try {
            workbook = new SXSSFWorkbook(100);
            workbook.setCompressTempFiles(true);
            zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(archive)), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException failure) {
            try { closeWorkbook(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            try { Files.deleteIfExists(archive); Files.delete(directory); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    void table(String name, String kind) throws IOException {
        table(name, kind, false);
    }

    void table(String name, String kind, boolean filter, int... widths) throws IOException {
        if (header != null) finishTable();
        tableName = name;
        rowKind = kind;
        formatDecimals = true;
        this.filter = filter;
        this.widths = widths.clone();
        layout = null;
        headerIndex = 0;
        sheetNumber++;
    }

    <T> Rows<T> open(ExportSheet<T> spec) throws IOException {
        table(spec.name(), spec.kind(), spec.filter(),
                spec.columns().stream().mapToInt(ExportSheet.Column::width).toArray());
        layout = spec;
        headerIndex = spec.title() == null || spec.title().isBlank() ? 0 : 1;
        row(spec.columns().stream().map(ExportSheet.Column::label).toArray());
        long opened = sheetNumber;
        return value -> {
            if (opened != sheetNumber || header == null)
                throw new IllegalStateException("分表已结束，不能继续写入 " + spec.name());
            row(spec.values(value));
        };
    }

    // 合并总表的六张表交错写入，一次读取即可同时输出合表与分表。
    MergedRunWorkbook mergedWorkbook() {
        if (!alwaysXlsx || workbook.getNumberOfSheets() != 0)
            throw new IllegalStateException("合并总表需要独立的 Excel 工作簿");
        return new MergedRunWorkbook(workbook, sheets, fields -> {
            checkLimits();
            if (++count > MAX_ROWS) throw limit("单任务最多导出100万行，请缩小日期范围");
            bytes += csvLine(fields).length;
            if (bytes > MAX_BYTES) throw limit("导出内容超过200MiB，请缩小日期范围");
        });
    }

    @FunctionalInterface
    interface Rows<T> {
        void write(T value) throws IOException;
    }
    void row(Object... fields) throws IOException {
        checkLimits();
        if (widths.length > 0 && fields.length != widths.length)
            throw new IllegalArgumentException(tableName + " 的数据列数与表头不一致");
        byte[] line = csvLine(fields);
        if (header == null) {
            header = line;
            headerColumns=fields.length;
            if (workbook != null) {
                sheet = workbook.createSheet(tableName);
                if (widths.length > 0) {
                    sheet.createFreezePane(0, headerIndex + 1);
                    for (int i=0;i<widths.length;i++) sheet.setColumnWidth(i,widths[i]*256);
                    if (heading==null) {
                        heading=centeredStyle();
                        var font=workbook.createFont();
                        font.setBold(true);
                        font.setColor(org.apache.poi.ss.usermodel.IndexedColors.WHITE.getIndex());
                        heading.setFont(font);
                        heading.setFillForegroundColor(org.apache.poi.ss.usermodel.IndexedColors.DARK_TEAL.getIndex());
                        heading.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
                    }
                }
                if (headerIndex == 1) {
                    var title = sheet.createRow(0);
                    title.setHeightInPoints(26);
                    var cell = title.createCell(0);
                    cell.setCellValue(layout.title());
                    cell.setCellStyle(heading);
                    if (fields.length > 1) sheet.addMergedRegion(
                            new org.apache.poi.ss.util.CellRangeAddress(0, 0, 0, fields.length - 1));
                }
                excelRow(0, fields);
            }
            openPart();
            return;
        }
        if (++count > MAX_ROWS) throw limit("单任务最多导出100万行");
        if (partCount == CSV_ROWS) {
            closePart();
            openPart();
        }
        writeCsv(line);
        partCount++;
        tableCount++;
        if (alwaysXlsx || count <= XLSX_LIMIT) excelRow(tableCount, fields);
        else if (workbook != null) closeWorkbook();
    }

    private void excelRow(int index, Object[] fields) {
        var row = sheet.createRow(headerIndex + index);
        boolean isHeading = widths.length > 0 && index == 0;
        if (isHeading) row.setHeightInPoints(24);
        for (int i = 0; i < fields.length; i++) {
            Object value = fields[i];
            if (value == null) continue;
            // 业务编号、含前导零的值和时间字符串以文本保存。
            var cell = row.createCell(i);
            if (body == null) body = centeredStyle();
            cell.setCellStyle(isHeading ? heading : body);
            if (value instanceof Number number) {
                cell.setCellValue(number.doubleValue());
                Integer precision = layout == null || index == 0 ? null : layout.columns().get(i).decimals();
                if (precision == null && formatDecimals && number instanceof BigDecimal decimal
                        && decimal.scale() > 0 && decimal.scale() <= 2) precision = decimal.scale();
                if (precision != null) {
                    cell.setCellStyle(decimalStyles.computeIfAbsent(precision, digits -> {
                        var style = centeredStyle();
                        String pattern = digits == 0 ? "0" : "0." + "0".repeat(digits);
                        style.setDataFormat(workbook.createDataFormat().getFormat(pattern));
                        return style;
                    }));
                }
            } else if (value instanceof java.time.LocalDateTime time) {
                if (dateTime == null) {
                    dateTime = centeredStyle();
                    dateTime.setDataFormat(workbook.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss.000"));
                }
                cell.setCellValue(time);
                cell.setCellStyle(dateTime);
            } else cell.setCellValue(text(value));
        }
    }

    // 流式工作簿只能在已完成的首表末尾追加，不能回写已刷盘的行。
    void appendSummary(String label, String value) {
        if (!alwaysXlsx || sheets.isEmpty()) throw new IllegalStateException("缺少概况表");
        var summary = sheets.get(0);
        int index = Math.toIntExact(summary.rows()+1);
        Sheet first = workbook.getSheetAt(0);
        var row = first.createRow(first.getLastRowNum() + 1);
        row.createCell(0).setCellValue(label);
        row.createCell(1).setCellValue(value);
        row.getCell(0).setCellStyle(body);
        row.getCell(1).setCellStyle(body);
        sheets.set(0,new ExportTaskBo.TableCount(summary.tableName(),summary.rowKind(),index));
    }

    private void openPart() throws IOException {
        partCount = 0;
        partName = String.format(Locale.ROOT, "%s-%03d.csv", formatDecimals ? tableName : "data", ++partNumber);
        zip.putNextEntry(new ZipEntry(partName));
        writeCsv(UTF8_BOM);
        writeCsv(header);
    }

    private void closePart() throws IOException {
        zip.closeEntry();
        tables.add(new ExportTaskBo.TableCount(partName, rowKind, partCount));
    }

    private void finishTable() throws IOException {
        closePart();
        if (workbook != null && filter && tableCount > 0)
            sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(
                    headerIndex, headerIndex + tableCount, 0, headerColumns - 1));
        sheets.add(new ExportTaskBo.TableCount(tableName, rowKind, tableCount));
        header = null;
        tableCount = 0;
        partNumber = 0;
    }

    private void writeCsv(byte[] content) throws IOException {
        bytes += content.length;
        if (bytes > MAX_BYTES) throw limit("导出内容超过200MiB");
        zip.write(content);
    }

    private static byte[] csvLine(Object[] fields) {
        var line = new StringJoiner(",");
        for (Object field : fields) {
            String value = text(field);
            if (field instanceof String && value.matches("(?s)^[\\s\\uFEFF]*[=+\\-@\\t\\r\\n].*"))
                value = "'" + value;
            line.add("\"" + value.replace("\"", "\"\"") + "\"");
        }
        return (line + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String text(Object value) {
        return value == null ? "" : value instanceof Instant at ? TIME.format(at) : value.toString();
    }

    Result finish() throws IOException {
        checkLimits();
        if (header != null) finishTable();
        closeZip();
        if (workbook == null) return new Result(archive, ".zip", "application/zip", List.copyOf(tables));
        Path xlsx = directory.resolve("output.xlsx");
        if (workbook.getNumberOfSheets() == 0) {
            workbook.createSheet(tableName);
            sheets.add(new ExportTaskBo.TableCount(tableName, rowKind, 0));
        }
        try (OutputStream output = Files.newOutputStream(xlsx)) {
            workbook.write(output);
        }
        checkLimits();
        return new Result(xlsx, ".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                List.copyOf(sheets));
    }

    private void checkLimits() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("导出线程已停止");
        if (System.nanoTime() - deadline > 0)
            throw new PageApiException(422, "EXPORT_TIMEOUT", "导出超时，请缩小范围");
    }

    private static PageApiException limit(String message) {
        return new PageApiException(422, "EXPORT_LIMIT_EXCEEDED", message);
    }

    private void closeZip() throws IOException {
        if (!zipClosed) {
            zipClosed = true;
            zip.close();
        }
    }

    private void closeWorkbook() throws IOException {
        if (workbook != null) {
            var closing = workbook;
            workbook = null;
            sheet = null;
            // 转为 CSV 时仍有未刷盘的行，先让 POI 处置临时分表，再关闭其底层流。
            try (closing) {
                if (!closing.dispose())
                    org.slf4j.LoggerFactory.getLogger(ExportRows.class).warn("导出临时分表未能全部清理");
            }
        }
    }

    @Override public void close() throws IOException {
        try {
            closeZip();
        } finally {
            try {
                closeWorkbook();
            } finally {
                Files.deleteIfExists(archive);
                Files.deleteIfExists(directory.resolve("output.xlsx"));
                Files.delete(directory);
            }
        }
    }

    record Result(Path path, String extension, String mediaType, List<ExportTaskBo.TableCount> tables) { }
}
