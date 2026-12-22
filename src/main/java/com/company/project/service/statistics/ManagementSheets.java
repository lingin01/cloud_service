package com.company.project.service.statistics;

import com.company.project.repository.cleaning.ForceManagementData.Row;
import java.util.List;
import static com.company.project.service.statistics.ExportSheet.column;

/** 管理页与旧单轮详情的工作表。代表高度与明细高度由各自查询提供。 */
final class ManagementSheets {
    private ManagementSheets() {}

    record Reading(long index, Row row) {}

    private static final ExportSheet.Column<Reading> INDEX = column("序号", 10, Reading::index);
    private static final ExportSheet.Column<Reading> DEVICE = column("动力设备", 20, r -> r.row().deviceName());
    private static final ExportSheet.Column<Reading> SOURCE = column("拉力来源", 30,
            r -> r.row().sourceName() + (r.row().reference() ? "（历史参考）" : ""));
    private static final ExportSheet.Column<Reading> HEIGHT = column("高度（米）", 18, r -> r.row().heightM());
    private static final ExportSheet.Column<Reading> FORCE = column("拉力（吨）", 18, r -> r.row().forceT());
    private static final ExportSheet.Column<Reading> SPEED = column("速度（米/分）", 18, r -> r.row().speedMPerMinute());
    private static final ExportSheet.Column<Reading> AT = column("采集时间", 26, r -> r.row().sampledAt().toInstant());

    static ExportSheet<Reading> readings() {
        return new ExportSheet<>("拉力明细", "FORCE_READING", true,
                List.of(INDEX, DEVICE, SOURCE, HEIGHT, FORCE, SPEED, AT));
    }

    static ExportSheet<Reading> deviceTotals() {
        return new ExportSheet<>("总拉力", "DEVICE_FORCE_TOTAL", true,
                List.of(INDEX, DEVICE, SOURCE, HEIGHT, FORCE, SPEED, AT));
    }

    record Total(long index, String device, String source, java.math.BigDecimal height, java.math.BigDecimal force,
                 java.math.BigDecimal speed, java.time.Instant at, String basis) {
        static Total device(long index, Row row) {
            return new Total(index, row.deviceName(), row.sourceName() + (row.reference() ? "（历史参考）" : ""),
                    row.heightM(), row.forceT(), row.speedMPerMinute(), row.sampledAt().toInstant(),
                    row.heightM() == null ? null : "归档高度");
        }
    }

    static ExportSheet<Total> runTotals() {
        return new ExportSheet<>("总拉力", "RUN_FORCE_TOTAL", true, List.of(
                column("序号", 10, Total::index), column("动力设备", 20, Total::device),
                column("拉力来源", 30, Total::source), column("高度（米）", 18, Total::height),
                column("拉力（吨）", 18, Total::force), column("速度（米/分）", 18, Total::speed),
                column("采集时间", 26, Total::at), column("高度口径", 30, Total::basis)));
    }

    static ExportSheet<Reading> runRepresentatives() {
        return new ExportSheet<>("拉力明细", "FORCE_READING", true, List.of(INDEX, DEVICE, SOURCE,
                column("代表高度（米）", 21, r -> r.row().heightM()), FORCE, SPEED, AT));
    }
}
