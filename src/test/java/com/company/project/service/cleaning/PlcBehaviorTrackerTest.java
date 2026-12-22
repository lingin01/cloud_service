package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Write;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlcBehaviorTrackerTest {
    @Test void suppressesStandbyAndNoiseAndRecordsOneLongStop() {
        var tracker = new RunHistoryTracker();
        var converter = new CleaningDeviceConverter();
        var writes = new ArrayList<Write>();
        var legacy = new PlcBehaviorTracker();
        var events = new ArrayList<com.company.project.domain.bo.telemetry.RunHistoryBo.Event>();
        TelemetrySample previous = null;
        var now = Instant.now().minusSeconds(100);
        String[] heights = {"1.2", "1.2", "1.21", "1.22", "1.22", "1.22", "1.22", "1.22", "1.2"};
        long[] times = {0, 1, 2, 6, 7, 66, 67, 68, 69};
        for (int i = 0; i < heights.length; i++) {
            boolean active = i > 0;
            var base = RunHistoryTrackerTest.raw(i + 1, true, active ? 1 : 0, 0, 0, heights[i], active ? 1 : 2, 0);
            var points = base.points().stream().map(point -> {
                if (base.sequence() <= 4) return point;
                if ("winchUp".equals(point.field())) return withValue(point, BigDecimal.ZERO);
                if (base.sequence() == 9 && "winchDown".equals(point.field())) return withValue(point, BigDecimal.ONE);
                return point;
            }).toList();
            var raw = new PlcDeviceSnapshotBo(base.deviceId(), true, base.sequence(), now.plusSeconds(times[i]), points);
            var sample = converter.toRealtime(raw, previous);
            tracker.accept(raw, sample, null, Map.of(), true, writes::add);
            // 单独验证旧动作摘要的五秒采样和持续停留规则。
            var action = legacy.observe(sample, i>0 && i<=3, null);
            if (action!=null) events.add(action);
            previous = sample;
        }
        // 正常历史链路由点位变化服务记录，不能再重复写旧动作快照。
        assertTrue(writes.stream().flatMap(write -> write.events().stream()).noneMatch(e -> e.plcBehavior()));
        assertEquals(List.of("上行", "上行", "停留", "持续停留已满 1 分钟", "下行"),
                events.stream().map(e -> e.content()).toList());
        assertEquals(new BigDecimal("1.22"), events.get(1).trigger().ringHeightMeters());
        assertTrue(events.stream().noneMatch(e -> e.alarm()));
    }

    private static PlcDeviceSnapshotBo.Point withValue(PlcDeviceSnapshotBo.Point point, BigDecimal value) {
        return new PlcDeviceSnapshotBo.Point(point.pointId(), point.field(), point.index(), point.ropeId(),
                point.sensorId(), point.winchId(), point.unit(), point.activeValue(), value, true);
    }
}
