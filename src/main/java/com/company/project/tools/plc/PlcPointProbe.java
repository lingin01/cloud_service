package com.company.project.tools.plc;

import com.company.project.infrastructure.plc.ModbusTcpClient;
import com.company.project.infrastructure.plc.ModbusTcpCodec;

import java.time.Duration;
import java.util.List;

/**
 * 独立 PLC 点位读取探针（不依赖 Spring 容器，直接复用生产环境的 Modbus 编解码）。
 *
 * 用途：排查「某个点位读不到 / 读出来不对」，判断是地址错了、功能码错了还是根本没值。
 *
 * 用法：
 *   1. 改下面 HOST / PORT / UNIT 三项连接参数；
 *   2. 在 POINTS 列表里填你要测的精确点位；在 SCAN_RANGES 里填要扫描的地址区间；
 *   3. 直接运行本类的 main()（IntelliJ 里右键 Run）。
 *
 * 功能码说明：
 *   01 = 读线圈（M 区，按位）      02 = 读离散输入（按位）
 *   03 = 读保持寄存器（D 区）      04 = 读输入寄存器
 *
 * 地址说明：填 Modbus 零基地址。点表里的 D100 就填 100、M15 就填 15，
 *           不要加 40001 或 +1 这类协议偏移（生产代码也是零基地址）。
 */
public final class PlcPointProbe {

    // ===== 现场连接参数（按实际改） =====
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 502;
    private static final int UNIT = 1;

    // ===== 待测精确点位（按实际改） =====
    record Point(String name, int function, int address, int quantity) {}

    private static final List<Point> POINTS = List.of(
            new Point("示例-单个保持寄存器", 3, 100, 1),
            new Point("示例-连续4个保持寄存器", 3, 200, 4),
            new Point("示例-单个线圈", 1, 15, 1)
    );

    // ===== 待扫描地址区间（按实际改；只打印非零值，用于找点位） =====
    record Range(int function, int startAddress, int count) {}

    private static final List<Range> SCAN_RANGES = List.of(
            // new Range(3, 0, 200),   // 扫描 D0~D199 保持寄存器
            // new Range(4, 0, 200)    // 扫描输入寄存器
    );

    public static void main(String[] args) {
        System.out.println("========== PLC 点位读取探针 ==========");
        System.out.println("连接 " + HOST + ":" + PORT + "  站号(unit)=" + UNIT);
        try (ModbusTcpClient client = new ModbusTcpClient(HOST, PORT)) {
            int tx = 1;
            System.out.println();
            System.out.println("---- 精确点位读取 (" + POINTS.size() + " 个) ----");
            for (Point p : POINTS) {
                probe(client, tx++, p);
            }
            if (!SCAN_RANGES.isEmpty()) {
                System.out.println();
                System.out.println("---- 区间扫描 ----");
                for (Range r : SCAN_RANGES) {
                    scan(client, tx, r);
                }
            }
        } catch (Exception e) {
            System.err.println("连接失败: " + e);
        }
        System.out.println();
        System.out.println("========== 探针结束 ==========");
    }

    private static void probe(ModbusTcpClient client, int tx, Point p) {
        System.out.println();
        System.out.println("【" + p.name() + "】 功能码=" + p.function()
                + " 地址=" + p.address() + " 数量=" + p.quantity());
        try {
            byte[] request = ModbusTcpCodec.read(tx & 0xffff, UNIT, p.function(), p.address(), p.quantity());
            byte[] response = client.exchange(request, Duration.ofSeconds(3));
            byte[] data = ModbusTcpCodec.readData(request, response);
            if (p.function() <= 2) {
                printBits(p, data);
            } else {
                printRegisters(p, data);
            }
        } catch (ModbusTcpCodec.DeviceException e) {
            // PLC 返回协议异常，通常是功能码不对（例如把 D 区当线圈读）。
            System.out.println("  ✗ PLC 返回异常码 " + e.code()
                    + " —— 大概率是【功能码不对】或该地址不允许此功能码");
        } catch (IllegalArgumentException e) {
            System.out.println("  ✗ 参数无效: " + e.getMessage());
        } catch (Exception e) {
            System.out.println("  ✗ 读取失败: " + e.getMessage()
                    + " —— 检查地址是否越界、超时、或 PLC 未连接");
        }
    }

    /** 按区间连续读取，只列出非零的地址，便于在没有精确地址时找点位。 */
    private static void scan(ModbusTcpClient client, int tx, Range r) {
        System.out.println();
        System.out.println("扫描 功能码=" + r.function() + " 地址区间 " + r.startAddress()
                + " ~ " + (r.startAddress() + r.count() - 1));
        int addr = r.startAddress();
        int left = r.count();
        while (left > 0) {
            int batch = Math.min(left, r.function() <= 2 ? 2000 : 125);
            try {
                byte[] request = ModbusTcpCodec.read(tx & 0xffff, UNIT, r.function(), addr, batch);
                byte[] response = client.exchange(request, Duration.ofSeconds(3));
                byte[] data = ModbusTcpCodec.readData(request, response);
                if (r.function() <= 2) {
                    for (int i = 0; i < batch; i++) {
                        int bit = (data[i / 8] >> (i % 8)) & 1;
                        if (bit != 0) System.out.printf("  地址 %-6d = %d%n", addr + i, bit);
                    }
                } else {
                    for (int i = 0; i < batch; i++) {
                        int v = ModbusTcpCodec.u16(data, i * 2);
                        if (v != 0) System.out.printf("  地址 %-6d = 0x%04X (%d)%n", addr + i, v, v);
                    }
                }
            } catch (Exception e) {
                System.out.println("  ✗ 区间 " + addr + " 起读取失败: " + e.getMessage());
                break;
            }
            addr += batch;
            left -= batch;
        }
    }

    /** 线圈/离散输入：按位展开，1 字节对应 8 个点位。 */
    private static void printBits(Point p, byte[] data) {
        System.out.println("  原始字节: " + hex(data));
        for (int i = 0; i < p.quantity(); i++) {
            int bit = (data[i / 8] >> (i % 8)) & 1;
            System.out.printf("  地址 %-6d = %d%n", p.address() + i, bit);
        }
    }

    /** 寄存器：每 2 字节一个 16 位字；相邻两个寄存器再按四种字节序解释成 32 位整数/浮点。 */
    private static void printRegisters(Point p, byte[] data) {
        System.out.println("  原始字节: " + hex(data));
        int words = data.length / 2;
        for (int i = 0; i < words; i++) {
            int v = ModbusTcpCodec.u16(data, i * 2);
            System.out.printf("  地址 %-6d = 0x%04X = %6d  (有符号 %d)%n",
                    p.address() + i, v, v, (short) v);
        }
        for (int i = 0; i + 1 < words; i++) {
            byte[] b = { data[i * 2], data[i * 2 + 1], data[i * 2 + 2], data[i * 2 + 3] }; // [A,B,C,D]
            int abcd = int32(b[0], b[1], b[2], b[3]);
            int badc = int32(b[1], b[0], b[3], b[2]);
            int cdab = int32(b[2], b[3], b[0], b[1]);
            int dcba = int32(b[3], b[2], b[1], b[0]);
            System.out.printf("  [地址 %d+%d 双字]%n", p.address() + i, p.address() + i + 1);
            System.out.printf("      ABCD: INT32=%d  FLOAT32=%f%n", abcd, Float.intBitsToFloat(abcd));
            System.out.printf("      BADC: INT32=%d  FLOAT32=%f%n", badc, Float.intBitsToFloat(badc));
            System.out.printf("      CDAB: INT32=%d  FLOAT32=%f%n", cdab, Float.intBitsToFloat(cdab));
            System.out.printf("      DCBA: INT32=%d  FLOAT32=%f%n", dcba, Float.intBitsToFloat(dcba));
        }
    }

    private static int int32(byte a, byte b, byte c, byte d) {
        return ((a & 0xff) << 24) | ((b & 0xff) << 16) | ((c & 0xff) << 8) | (d & 0xff);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) sb.append(String.format("%02X ", b & 0xff));
        return sb.toString().trim();
    }
}
