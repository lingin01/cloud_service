package com.company.project.domain.bo;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** 单台动力上一次有效的实测高度，仅供首页缺测时回显。 */
public record LastMeasuredHeight(BigDecimal meters, Instant observedAt) {
    public LastMeasuredHeight {
        Objects.requireNonNull(meters);
        Objects.requireNonNull(observedAt);
    }

    public static Map<String,LastMeasuredHeight> from(TelemetrySample sample) {
        if (sample == null || sample.sampledAt() == null || sample.status() == null || !sample.status().online())
            return Map.of();
        return fromStoredSnapshot(sample);
    }

    /** 已保存整帧的状态可能更新为离线，逐轴 heightValid 仍指向原测量时刻。 */
    public static Map<String,LastMeasuredHeight> fromStoredSnapshot(TelemetrySample sample) {
        if (sample == null || sample.sampledAt() == null) return Map.of();
        var result = new HashMap<String,LastMeasuredHeight>();
        for (var axis : sample.winches()) {
            var id = axis.winchId();
            var height = axis.heightMeters();
            if (id != null && !id.isBlank() && axis.online() && axis.heightValid() && height != null
                    && height.signum() >= 0 && !sample.retainedRealtimeValues().contains(id + "/HEIGHT"))
                result.put(id,new LastMeasuredHeight(height,sample.sampledAt()));
        }
        return Map.copyOf(result);
    }

    /** 实时入口按各轴原始点位的时刻留值，后到的状态组不会刷新旧高度的时刻。 */
    public static Map<String,LastMeasuredHeight> fromRaw(
            com.company.project.domain.bo.plc.PlcDeviceSnapshotBo raw, TelemetrySample sample,
            com.company.project.config.PlcAccessProperties.Device configuration) {
        if (!raw.online() || !raw.deviceId().equals(sample.deviceId())
                || raw.acquisition().mappingVersion()!=null && !raw.acquisition().readGroups().contains(
                    com.company.project.domain.bo.plc.PlcReadGroup.HEIGHT_SPEED)) return Map.of();
        var measured = from(sample);
        if (measured.isEmpty()) return Map.of();
        var result = new HashMap<String,LastMeasuredHeight>();
        int slot = 0;
        for (var axis : sample.winches()) {
            ++slot;
            if (axis.winchId()==null || axis.winchId().isBlank()) continue;
            var seen=measured.get(axis.winchId());
            if (seen==null) continue;
            com.company.project.domain.bo.plc.PlcDeviceSnapshotBo.Point count=null,direct=null;
            boolean ambiguous=false;
            for (var point : raw.points()) {
                if (point.index()!=slot || !axis.winchId().equals(point.winchId())) continue;
                if ("encoderCount".equals(point.field())) { if (count!=null) ambiguous=true; count=point; }
                if ("winchHeight".equals(point.field())) { if (direct!=null) ambiguous=true; direct=point; }
            }
            if (ambiguous) continue;
            var point = count!=null && count.valid() && count.value()!=null
                    && com.company.project.domain.bo.plc.PlcEngineering.hasHeightCalibration(configuration,slot) ? count : direct;
            if (point==null || !point.valid() || point.value()==null
                    || count!=null && count.valid() && count.value()!=null && count.value().signum()==0) continue;
            var at=point.observedAt();
            if (at==null && raw.acquisition().mappingVersion()==null) at=sample.sampledAt();
            if (at!=null && !at.isAfter(sample.sampledAt()))
                result.put(axis.winchId(),new LastMeasuredHeight(seen.meters(),at));
        }
        return Map.copyOf(result);
    }

    /** 只给显示缓存补同期参考。输入仅含已通过质量检查的本机观测，保留参考点原时间。 */
    public static Map<String,LastMeasuredHeight> forDisplay(TelemetrySample sample,Map<String,LastMeasuredHeight> own) {
        if (own.isEmpty()) return Map.of();
        var donor=sample.winches().stream().map(w->w.winchId()==null?null:own.get(w.winchId()))
                .filter(Objects::nonNull).findFirst().orElse(null);
        if (donor==null) return Map.of();
        var result=new HashMap<>(own);
        for (var w:sample.winches()) if(w.winchId()!=null && !w.winchId().isBlank() && !w.heightValid())
            result.put(w.winchId(),donor);
        return Map.copyOf(result);
    }

    /** 时间相同时沿用第一项，防止旧快照或同批重复投递替换实时值。 */
    public static LastMeasuredHeight newest(LastMeasuredHeight first, LastMeasuredHeight second) {
        return second.observedAt().isAfter(first.observedAt()) ? second : first;
    }
}
