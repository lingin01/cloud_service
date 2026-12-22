package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.OperationMode;
import com.company.project.domain.bo.plc.ParameterWriteInterlock;
import com.company.project.domain.bo.plc.PlcCollectionPolicy;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcParameterMapping;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;

import static com.company.project.domain.bo.plc.PlcReadGroup.FAULT_STATUS;
import static com.company.project.domain.bo.plc.PlcReadGroup.RUN_STATE;

/** 使用当前生效的采集方案验证现场保存窗口。设备的四组方向点须来自同一状态批次。 */
final class ParameterWriteWindow {
    String blockedReason(Device definition, PlcCollectionPolicy policy, PlcDeviceSnapshotBo status,
                         PlcDeviceSnapshotBo faults, Instant now, boolean activeRun) {
        if (definition == null || !definition.isWritesEnabled()) return "现场参数写入通道未启用";
        var stateCutoff = now.minusMillis(policy.group(RUN_STATE).intervalMs() + policy.requestTimeoutMs());
        var faultCutoff = now.minusMillis(policy.group(FAULT_STATUS).intervalMs() + policy.requestTimeoutMs());
        if (!freshSnapshot(status, definition, stateCutoff, now)
                || !freshSnapshot(faults, definition, faultCutoff, now)
                || !Objects.equals(status.acquisition().sessionId(),faults.acquisition().sessionId())
                || !Objects.equals(status.acquisition().policyVersion(),faults.acquisition().policyVersion()))
            return "现场状态反馈尚未就绪或已过期";
        BigDecimal systemState = point(status,"systemState",1,stateCutoff,now);
        boolean modeMapped = definition.getPoints().stream().anyMatch(p -> p.isEnabled() && "operationMode".equals(p.getField()));
        if (modeMapped && OperationMode.fromFeedback(point(status,"operationMode",1,stateCutoff,now)) == null)
            return "现场模式待确认，请稍后提交";
        java.util.function.BiFunction<String,Integer,BigDecimal> values = (field, slot) -> "fault".equals(field)
                ? point(faults,field,slot,faultCutoff,now) : point(status,field,slot,stateCutoff,now);
        if (PlcParameterMapping.requiresIntegerLayout(definition) || definition.getParameterCommit()!=null) {
            var hourAt = observedAt(status, "nextStartHour");
            var minuteAt = observedAt(status, "nextStartMinute");
            return ParameterWriteInterlock.blockedReason(values, activeRun,
                    Objects.equals(hourAt,minuteAt) ? hourAt : null, now);
        }
        if (activeRun || !ParameterWriteInterlock.is(systemState,2) || !ParameterWriteInterlock.standby(values))
            return "请等待系统结束自动轮次并确认四台动力设备全部待机";
        return null;
    }

    private static Instant observedAt(PlcDeviceSnapshotBo snapshot, String field) {
        return snapshot.points().stream().filter(p -> p.index()==1 && field.equals(p.field()) && p.valid())
                .map(PlcDeviceSnapshotBo.Point::observedAt).filter(Objects::nonNull).findFirst().orElse(null);
    }

    static com.company.project.domain.bo.plc.NextStartReading nextStartTime(Device definition, PlcCollectionPolicy policy,
                                             PlcDeviceSnapshotBo status, Instant now) {
        var group = policy.group(RUN_STATE);
        var cutoff = now.minusMillis(group.intervalMs() + policy.requestTimeoutMs());
        if (!group.enabled() || !PlcParameterMapping.scheduleReadable(definition)
                || !freshSnapshot(status, definition, cutoff, now)) return null;
        var at = observedAt(status, "nextStartHour");
        if (!Objects.equals(at, observedAt(status, "nextStartMinute"))) return null;
        if (at==null) return null;
        var hour=point(status,"nextStartHour",1,cutoff,now);
        var minute=point(status,"nextStartMinute",1,cutoff,now);
        if (hour==null || minute==null) return null;
        // PLC 在运行中可能仍保留刚启动的时分。只展示读数，不推算明天，也不放宽参数写入窗口。
        try {
            var clock=java.time.LocalTime.of(hour.intValueExact(),minute.intValueExact());
            var local=at.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().atTime(clock);
            return new com.company.project.domain.bo.plc.NextStartReading(local,false,
                    ParameterWriteInterlock.nextStart(hour,minute,at,now)!=null);
        } catch (ArithmeticException | java.time.DateTimeException invalid) {
            return null;
        }
    }

    static boolean freshSnapshot(PlcDeviceSnapshotBo snapshot, Device definition, Instant cutoff, Instant now) {
        return snapshot != null && snapshot.online() && fresh(snapshot.sampledAt(),cutoff,now)
                && (definition.getConfigurationVersion() == null
                || Objects.equals(definition.getConfigurationVersion(),snapshot.acquisition().mappingVersion()));
    }

    static BigDecimal point(PlcDeviceSnapshotBo snapshot,String field,int slot,Instant cutoff,Instant now) {
        var matches=snapshot.points().stream().filter(p -> field.equals(p.field()) && p.index()==slot).toList();
        if (matches.size()!=1) return null;
        var value=matches.get(0);
        var at=value.observedAt()==null?snapshot.sampledAt():value.observedAt();
        return value.valid() && fresh(at,cutoff,now)?value.value():null;
    }

    private static boolean fresh(Instant at, Instant cutoff, Instant now) {
        return at!=null && !at.isBefore(cutoff) && !at.isAfter(now);
    }
}
