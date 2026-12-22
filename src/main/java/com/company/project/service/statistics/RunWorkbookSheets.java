package com.company.project.service.statistics;

import com.company.project.domain.bo.telemetry.RunHistoryBo.DetailMotion;
import com.company.project.repository.cleaning.ForceManagementData;
import com.company.project.repository.cleaning.ForceManagementData.SheetValue;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

import static com.company.project.service.statistics.ExportSheet.column;

/** 单轮报表按采集身份合并三路。只保留当前一批，缺少的通道保持空白。 */
final class RunWorkbookSheets {
    private static final BigDecimal STEP = new BigDecimal("0.5");
    private RunWorkbookSheets() {}
    record Item(String label, Object value) {}
    record Line(BigDecimal height, BigDecimal first, BigDecimal second, BigDecimal motor, BigDecimal speed, LocalDateTime time) {}

    static ExportSheet<Item> overview() {
        return new ExportSheet<>("单次运行记录", "RUN_OVERVIEW", false, "单次运行记录", List.of(
                column("项目", 42, Item::label), column("内容", 32, 2, Item::value)));
    }

    static long simple(ForceManagementData data, String scope, String run, int slot, ExportRows writer) throws IOException {
        var sheet = new ExportSheet<>(title(slot), "POWER_REPRESENTATIVE", false, title(slot), columns(slot));
        var out = writer.open(sheet);
        var points = representatives(data, scope, run, slot);
        for (var point : points) out.write(point);
        return points.size();
    }

    // 旧轮次可能重复经过同一高度。优先保留拉力通道较全、速度已知的原批次，同分取先采到的。
    static List<Line> representatives(ForceManagementData data, String scope, String run, int slot) throws IOException {
        var heights = new TreeMap<BigDecimal, Line>();
        new Batches(line -> {
            if (line.height() == null || line.height().remainder(STEP).signum() != 0 || quality(line) < 2) return;
            heights.merge(line.height(), line, (a, b) -> quality(a) >= quality(b) ? a : b);
        }, true).collect(data, scope, run, slot);
        return List.copyOf(heights.values());
    }

    private static int quality(Line line) {
        return (line.first() == null ? 0 : 2) + (line.second() == null ? 0 : 2)
                + (line.motor() == null ? 0 : 2) + (line.speed() == null ? 0 : 1);
    }

    static long full(ForceManagementData data, String scope, String run, int slot, ExportRows writer) throws IOException {
        var sheet = new ExportSheet<>(title(slot), "POWER_DETAIL", false, title(slot), columns(slot));
        return new Batches(writer.open(sheet), false).collect(data, scope, run, slot);
    }

    private static List<ExportSheet.Column<Line>> columns(int slot) {
        return List.of(column("高度（米）", 16, 2, Line::height),
                column("拉力传感器" + slot + "-1（吨）", 24, 2, Line::first),
                column("拉力传感器" + slot + "-2（吨）", 24, 2, Line::second),
                column("伺服电机拉力（吨）", 24, 2, Line::motor),
                column("速度（米/分）", 18, 2, Line::speed),
                column("时间（北京时间）", 34, Line::time));
    }

    static String title(int slot) {
        return slot >= 1 && slot <= 4 ? "动力" + "一二三四".charAt(slot - 1) + "号" : "动力" + slot;
    }

    private static boolean sameBatch(SheetValue a, SheetValue b) {
        return a.motion() == b.motion() && Objects.equals(a.height(), b.height()) && a.sameBatch(b);
    }

    private static final class Batches {
        private final ExportRows.Rows<Line> out;
        private final boolean simple;
        private long count;
        private SheetValue current;
        private final BigDecimal[] forces = new BigDecimal[3];
        private int present;
        private BigDecimal speed;

        Batches(ExportRows.Rows<Line> out, boolean simple) {
            this.out = out;
            this.simple = simple;
        }

        long collect(ForceManagementData data, String scope, String run, int slot) throws IOException {
            try {
                data.streamRunSheet(scope, run, slot, simple, value -> {
                    try { accept(value); } catch (IOException ex) { throw new UncheckedIOException(ex); }
                });
            } catch (UncheckedIOException ex) {
                throw ex.getCause();
            }
            flush();
            return count;
        }

        private void accept(SheetValue v) throws IOException {
            if (simple && v.motion() != DetailMotion.UP) return;
            int channel = v.channel() - 1;
            if (channel < 0 || channel >= forces.length) throw new IOException("未知拉力通道");
            if (current != null && (!sameBatch(current, v) || (present & (1 << channel)) != 0
                    || (speed != null && v.speed() != null && speed.compareTo(v.speed()) != 0))) flush();
            current = v;
            present |= 1 << channel;
            forces[channel] = v.tonnes();
            if (v.speed() != null) speed = v.speed();
        }

        private void flush() throws IOException {
            if (current == null) return;
            out.write(new Line(current.height(), forces[0], forces[1], forces[2], speed, current.time()));
            count++;
            java.util.Arrays.fill(forces, null);
            present = 0;
            speed = null;
            current = null;
        }

    }
}
