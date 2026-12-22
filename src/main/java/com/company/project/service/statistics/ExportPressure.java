package com.company.project.service.statistics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.LongSupplier;

/** 仅导出线程读取磁盘计数。入库线程只记录批次耗时，不读文件、不等待导出。 */
final class ExportPressure {
    private static final long SLOW = Duration.ofSeconds(2).toNanos();
    private static final long QUIET = Duration.ofSeconds(10).toNanos();
    private final LongSupplier nanos;
    private final Disk disk;
    private volatile long writingSince = Long.MIN_VALUE;
    private volatile long slowAt = Long.MIN_VALUE;
    private long sampledAt, busyMillis;
    private boolean sampled, blocked = true, warned;

    interface Disk { long busyMillis() throws IOException; }

    ExportPressure() {
        this(System::nanoTime, fieldDisk());
    }

    ExportPressure(LongSupplier nanos, Disk disk) {
        this.nanos = nanos;
        this.disk = disk;
    }

    void startWrite() { writingSince = nanos.getAsLong(); }

    void finishWrite() {
        long now = nanos.getAsLong();
        if (now - writingSince >= SLOW) slowAt = now;
        writingSince = Long.MIN_VALUE;
    }

    boolean writesHealthy() {
        long start = writingSince, last = slowAt, now = nanos.getAsLong();
        return (start == Long.MIN_VALUE || now - start < SLOW)
                && (last == Long.MIN_VALUE || now - last >= QUIET);
    }

    // 后台周期调用。观察完整窗口再领单，检查时不占用数据库连接。
    boolean canClaim() {
        if (disk == null) return writesHealthy();
        long now = nanos.getAsLong();
        try {
            long busy = disk.busyMillis();
            long elapsed = now - sampledAt;
            if (!sampled || elapsed < 0 || elapsed > 3 * QUIET || busy < busyMillis) {
                blocked = true;
            } else if (elapsed < QUIET) {
                return !blocked && writesHealthy();
            } else {
                blocked = (busy - busyMillis) * 1_000_000d >= elapsed * 0.85;
            }
            sampled = true;
            sampledAt = now;
            busyMillis = busy;
            warned = false;
            return !blocked && writesHealthy();
        } catch (IOException | RuntimeException failure) {
            sampled = false;
            if (!warned) org.slf4j.LoggerFactory.getLogger(ExportPressure.class)
                    .warn("无法读取数据盘忙碌时间，暂缓领取导出任务，将自动重试", failure);
            warned = true;
            return false;
        }
    }

    private static Disk fieldDisk() {
        // 现场数据卷为 /srv/smartwash-data。按实际挂载设备定位整盘，不写死 sda。
        if (!Files.isDirectory(Path.of("/srv/smartwash-data"))) return null;
        return new Disk() {
            private Path stat;
            public long busyMillis() throws IOException {
                try {
                    if (stat == null) stat = diskStat();
                    String[] fields = Files.readString(stat).strip().split("\\s+");
                    return Long.parseLong(fields[9]);
                } catch (IOException | RuntimeException failure) {
                    stat = null;
                    throw failure;
                }
            }
        };
    }

    private static Path diskStat() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/self/mountinfo"))) {
            var fields = line.split(" ");
            if (fields.length < 6 || !"/srv/smartwash-data".equals(fields[4])) continue;
            var device = Path.of("/sys/dev/block", fields[2]).toRealPath();
            if (Files.exists(device.resolve("partition"))) device = device.getParent();
            return device.resolve("stat");
        }
        throw new IOException("找不到现场数据卷挂载点");
    }
}
