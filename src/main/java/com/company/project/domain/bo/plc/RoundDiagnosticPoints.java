package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties.DataType;
import com.company.project.config.PlcAccessProperties.Point;
import java.util.ArrayList;
import java.util.List;

/** 四台驱动器只读镜像。D 区逐字读取，同时保留组成 DINT 的原字。 */
public final class RoundDiagnosticPoints {
    private RoundDiagnosticPoints() {}
    // 从 M610 起，每轴占 14 位，按 PLC 地址排列。
    public static final List<String> AXIS = List.of("状态反馈有效", "正在处理状态读取", "轴未使能", "轴处于故障停止状态",
            "轴正在停止", "轴已静止", "离散运动（定位运动）", "连续运动", "同步运动", "回零运动",
            "匀速", "加速", "减速", "状态读取报错");
    public record DriveField(String name, int offset, int words) {}
    public static final List<DriveField> DRIVE = List.of(
            new DriveField("控制字", 0, 1),
            new DriveField("目标位置", 1, 2),
            new DriveField("探针功能", 3, 1),
            new DriveField("物理输出", 4, 2),
            new DriveField("驱动器错误码", 6, 1),
            new DriveField("状态字", 7, 1),
            new DriveField("实际位置", 8, 2),
            new DriveField("实际转矩反馈", 10, 1),
            new DriveField("实际跟随误差", 11, 2),
            new DriveField("探针状态", 13, 1),
            new DriveField("探针 1 正向锁存位置", 14, 2),
            new DriveField("探针 2 正向锁存位置", 16, 2),
            new DriveField("数字输入", 18, 2));
    public static List<Point> readPoints() {
        var points = new ArrayList<Point>();
        for (var signal:SIGNALS) points.add(point(signal.address(),true));
        for (int address = 610; address <= 665; address++) points.add(point(address,true));
        for (int address = 120; address <= 199; address++) points.add(point(address,false));
        for (int address = 500; address <= 503; address++) points.add(point(address,false));
        return List.copyOf(points);
    }
    public record Signal(int address,String label) {
        public String symbol() { return "M"+address; }
    }
    public static final List<Signal> SIGNALS=List.of(
            new Signal(4,"自动运行许可"),new Signal(300,"最大拉力超过阈值"),new Signal(301,"最小拉力低于阈值"),
            new Signal(302,"拉力过大停止"),new Signal(303,"拉力过小停止"),new Signal(100,"同步受控"));

    private static Point point(int address, boolean bit) {
        var p = new Point();
        String symbol = (bit ? "M" : "D") + address;
        p.setEnabled(true);
        p.setAddress(address);
        p.setSymbol(symbol);
        p.setField("roundDiagnostic");
        p.setId(symbol);
        p.setFunctionCode(bit ? 1 : 3);
        p.setDataType(bit ? DataType.BOOLEAN : DataType.UINT16);
        return p;
    }
}
