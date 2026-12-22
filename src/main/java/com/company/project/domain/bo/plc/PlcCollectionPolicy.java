package com.company.project.domain.bo.plc;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.config.PlcAccessProperties.Point;
import com.company.project.domain.bo.plc.PlcAcquisition.Group;
import java.util.*;

/** 来源共用请求超时；旧策略只在反序列化时展开成具体组。 */
public record PlcCollectionPolicy(long runtimeIntervalMs, long alarmIntervalMs,
        long controlIdleIntervalMs, long controlVerifyIntervalMs, int requestTimeoutMs,
        List<GroupConfig> groups) {
    public record GroupConfig(PlcReadGroup groupKey, Group category, boolean enabled, long intervalMs, List<String> pointIds) {
        public GroupConfig {
            if (groupKey == null || category != groupKey.category())
                throw new IllegalArgumentException("读取组类别不匹配");
            checkInterval(intervalMs);
            pointIds = pointIds == null ? null : List.copyOf(pointIds);
            if (pointIds != null && new HashSet<>(pointIds).size() != pointIds.size())
                throw new IllegalArgumentException("读取组点位重复");
        }
    }

    public PlcCollectionPolicy(long runtime, long alarm, long idle, long verify, int timeout) {
        this(runtime, alarm, idle, verify, timeout, null);
    }

    public PlcCollectionPolicy {
        if (controlVerifyIntervalMs < 50 || controlVerifyIntervalMs > 3600000
                || requestTimeoutMs < 50 || requestTimeoutMs > 10000)
            throw new IllegalArgumentException("控制验证周期或单次请求超时无效");
        if (groups == null || groups.isEmpty()) {
            var defaults = new ArrayList<GroupConfig>();
            for (PlcReadGroup key : PlcReadGroup.values()) {
                long period = switch (key) {
                    case SENSOR_FORCE, MOTOR_FORCE, HEIGHT_SPEED -> runtimeIntervalMs;
                    case RUN_PARAMETERS, POSITION_LIMITS -> controlIdleIntervalMs;
                    case EMERGENCY_FEEDBACK -> controlVerifyIntervalMs;
                    default -> alarmIntervalMs;
                };
                defaults.add(new GroupConfig(key, key.category(), true, period, null));
            }
            groups = defaults;
        }
        groups = groups.stream().sorted(Comparator.comparing(GroupConfig::groupKey)).toList();
        if (groups.size() != PlcReadGroup.values().length
                || groups.stream().map(GroupConfig::groupKey).distinct().count() != groups.size())
            throw new IllegalArgumentException("必须提供每个读取组的唯一配置");
        // 未展开的旧组在绑定点表后才知道是否有测量点。
        if (groups.stream().filter(g -> g.enabled() && g.groupKey().measurement()
                        && g.pointIds() != null && !g.pointIds().isEmpty())
                .map(GroupConfig::intervalMs).distinct().count() > 1)
            throw new IllegalArgumentException("同一测量窗口中的传感器力、电机力和高度周期应一致");
        // 兼容响应中的旧字段由组计算，组配置保存后不再读取旧字段覆盖它。
        runtimeIntervalMs = groups.get(PlcReadGroup.SENSOR_FORCE.ordinal()).intervalMs();
        alarmIntervalMs = groups.get(PlcReadGroup.FAULT_STATUS.ordinal()).intervalMs();
        controlIdleIntervalMs = groups.get(PlcReadGroup.RUN_PARAMETERS.ordinal()).intervalMs();
    }

    private static void checkInterval(long interval) {
        if (interval < 50 || interval > 3600000) throw new IllegalArgumentException("读取组周期须为 50 至 3600000 ms");
    }

    public GroupConfig group(PlcReadGroup key) { return groups.get(key.ordinal()); }

    public PlcCollectionPolicy bind(Device device) {
        var bound = bind(device.getPoints());
        var state = bound.group(PlcReadGroup.RUN_STATE);
        boolean measuresForce = bound.groups().stream()
                .anyMatch(group -> group.enabled() && group.groupKey().measurement() && !group.pointIds().isEmpty());
        if (device.isOperationModeCoversForceBatch() && measuresForce && (!state.enabled() || device.getPoints().stream()
                .noneMatch(point -> point.isEnabled() && state.pointIds().contains(point.getId())
                        && "operationMode".equals(point.getField()))))
            throw new IllegalArgumentException("测量分组需要运行状态组中的模式点");
        return bound;
    }

    public PlcCollectionPolicy bind(List<Point> points) {
        var mapped = new EnumMap<PlcReadGroup, List<String>>(PlcReadGroup.class);
        for (var point : points) {
            if (!point.isEnabled() || "settingsChangeVersion".equals(point.getField())) continue;
            PlcReadGroup key = point.getReadGroupKey() == null
                    ? PlcReadGroup.legacy(point.getField(), point.getReadGroup()) : point.getReadGroupKey();
            mapped.computeIfAbsent(key, unused -> new ArrayList<>()).add(point.getId());
        }
        var resolved = groups.stream().map(group -> {
            var ids = mapped.getOrDefault(group.groupKey(), List.of());
            if (group.pointIds() != null && !ids.containsAll(group.pointIds()))
                throw new IllegalArgumentException("读取组包含未配置点位：" + group.groupKey());
            return new GroupConfig(group.groupKey(), group.category(), group.enabled(), group.intervalMs(),
                    group.pointIds() == null ? ids : group.pointIds());
        }).toList();
        return new PlcCollectionPolicy(runtimeIntervalMs, alarmIntervalMs, controlIdleIntervalMs, controlVerifyIntervalMs,
                requestTimeoutMs, resolved);
    }
}
