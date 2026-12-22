package com.company.project.info.buffer.cleaning;

import com.company.project.domain.bo.plc.FieldPointLog;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

@Component
public class OrdinaryWriteBuffer {
    private static final Logger log = LoggerFactory.getLogger(OrdinaryWriteBuffer.class);
    private static final int SEGMENT_CAPACITY = 256;
    private final int[] occupied = new int[3];
    private final Instant startedAt = Instant.now();
    private final Deque<Entry<Write>> measurements = new ArrayDeque<>();
    private final Deque<Entry<FieldPointLog>> logs = new ArrayDeque<>();
    private final Map<String, Drops> drops = new LinkedHashMap<>();

    private record Entry<T>(int segment, T task) {}
    public record Drops(long measurementBatches, long forceRows, long pointLogs, Instant lastDroppedAt) {
        public long totalRows() { return forceRows + pointLogs; }
    }
    public record Status(Instant startedAt, int first, int second, int third,
                         Map<String, Drops> bySource, long totalRows) {}

    public synchronized void offerMeasurement(Write task) {
        if (offer(measurements, task)) return;
        var sample = task.frame().sample();
        long ropes = sample.ropes().stream().filter(r -> r.valid() && r.tension() != null
                && identified(r.sensorId()) && sample.winches().stream().anyMatch(w -> identified(w.winchId())
                && Objects.equals(w.winchId(),r.winchId()))).count();
        long motors = sample.winches().stream().filter(w -> w.torqueValid() && w.torqueKg() != null
                && identified(w.winchId())).count();
        recordDrop(task.deviceId(), 1, ropes + motors, 0);
    }

    public synchronized boolean offerLog(FieldPointLog task) {
        if (offer(logs, task)) return true;
        recordDrop(task.sourceCode(), 0, 0, 1);
        return false;
    }

    private static boolean identified(String value) { return value != null && !value.isBlank(); }

    private <T> boolean offer(Deque<Entry<T>> queue, T task) {
        for (int segment = 0; segment < occupied.length; segment++) {
            if (occupied[segment] == SEGMENT_CAPACITY) continue;
            queue.addLast(new Entry<>(segment, task));
            occupied[segment]++;
            return true;
        }
        return false;
    }

    private void recordDrop(String source, long batches, long rows, long points) {
        var before = drops.getOrDefault(source, new Drops(0,0,0,null));
        var current = new Drops(before.measurementBatches()+batches, before.forceRows()+rows,
                before.pointLogs()+points, Instant.now());
        drops.put(source,current);
        long tasks = current.measurementBatches() + current.pointLogs();
        if (tasks == 1 || tasks % 100 == 0)
            log.warn("普通写库缓冲已满，来源 {}，统计起点 {}，拉力丢弃 {} 批/{} 条，普通日志 {} 条，共 {} 条，最近 {}",
                    source, startedAt, current.measurementBatches(), current.forceRows(), current.pointLogs(),
                    current.totalRows(), current.lastDroppedAt());
    }

    public synchronized Status status() {
        return new Status(startedAt, occupied[0], occupied[1], occupied[2], Map.copyOf(drops),
                drops.values().stream().mapToLong(Drops::totalRows).sum());
    }

    public synchronized int pendingMeasurements() { return measurements.size(); }
    public void writeMeasurements(int limit, Consumer<Write> save) { drain(measurements, limit, save); }
    public void writeLogs(int limit, Consumer<FieldPointLog> save) { drain(logs, limit, save); }

    private <T> void drain(Deque<Entry<T>> queue, int limit, Consumer<T> save) {
        synchronized (queue) {
            for (int i = 0; i < limit; i++) {
                Entry<T> next;
                synchronized (this) { next = queue.peekFirst(); }
                if (next == null) return;
                save.accept(next.task());
                synchronized (this) {
                    queue.removeFirst();
                    occupied[next.segment()]--;
                }
            }
        }
    }
}
