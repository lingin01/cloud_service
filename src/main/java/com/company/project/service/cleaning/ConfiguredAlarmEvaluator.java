package com.company.project.service.cleaning;

import com.company.project.config.PlcAccessProperties;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.plc.AlarmRules;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AlarmPointBinding;
import com.company.project.domain.bo.telemetry.RunHistoryBo.AlarmRuleSnapshot;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 只对同一来源的新采集批次判定。活动事件以触发时的规则为依据。 */
final class ConfiguredAlarmEvaluator {
    private ConfiguredAlarmEvaluator() {}

    record Observation(PlcDeviceSnapshotBo raw, TelemetrySample sample,
                       PlcAccessProperties.Device mapping, Instant roundEndedAt,
                       boolean roundEnded, boolean resetBatch) {
        Map<String, PlcDeviceSnapshotBo.Point> validPoints() {
            return raw.points().stream()
                    .filter(point -> point.pointId() != null && point.valid() && point.value() != null
                            && (point.observedAt() == null || !point.observedAt().isAfter(raw.sampledAt())))
                    .collect(Collectors.toMap(PlcDeviceSnapshotBo.Point::pointId, Function.identity(),
                            (first, last) -> first.observedAt() != null && last.observedAt() != null
                                    && first.observedAt().isAfter(last.observedAt()) ? first : last));
        }

        boolean runningRound() {
            if (roundEnded) return false;
            var code = RunHistoryTracker.number(raw, "systemState", 1);
            if (code == null && sample != null && sample.status() != null && sample.status().online()
                    && !sample.sampledAt().isAfter(raw.sampledAt())
                    && Duration.between(sample.sampledAt(), raw.sampledAt()).compareTo(Duration.ofSeconds(2)) <= 0)
                code = sample.status().plcValues().get("systemState");
            return equalsValue(code, 1);
        }
    }

    static boolean advance(Map<String, Event> events, AlarmRules.Effective effective, Observation observation,
                           String recordCode) {
        var raw = observation.raw();
        if (!raw.online() || effective == null
                || !Objects.equals(effective.mappingVersion(), raw.acquisition().mappingVersion())) return false;
        var points = observation.validPoints();
        boolean changed = false;
        // 活动事件沿用首次命中的场景。明细变化不会重新提示。
        for (var entry : events.entrySet()) {
            Event event = entry.getValue();
            var snapshot = event.ruleSnapshot();
            if (event.endedAt() != null || snapshot == null || raw.sampledAt().isBefore(event.updatedAt())) continue;
            if (!Objects.equals(snapshot.mappingVersion(), effective.mappingVersion())
                    && (snapshot.bindings().isEmpty() || !snapshot.bindings().equals(bindings(snapshot.rule(), observation.mapping()))))
                continue;
            var oldScenario = snapshot.rule().scenarios().stream()
                    .filter(scenario -> snapshot.scenarioId().equals(scenario.id())).findFirst().orElse(null);
            if (oldScenario == null) continue;
            boolean sameCode = !observation.resetBatch() && matchingCode(snapshot.rule(), points);
            if (cleared(event, oldScenario.clearWhen(), observation, points)) {
                entry.setValue(event.endAt(raw.sampledAt(), observation.sample()));
                changed = true;
            } else if (sameCode) {
                var details = detail(snapshot.rule(), event.faultDetails(), points);
                if (!details.equals(event.faultDetails())) {
                    var revised = snapshot(snapshot.rule(), oldScenario, snapshot.ruleVersion(), snapshot.mappingVersion(),
                            snapshot.objectCode(), snapshot.objectName(), snapshot.deviceCode(), snapshot.deviceName(),
                            snapshot.sensorCode(), snapshot.initialScenarioId(), snapshot.bindings(), details);
                    entry.setValue(new Event(event.eventCode(), event.deviceId(), event.recordCode(), event.sourceKey(),
                            event.sourceKind(), event.faultCode(), event.winchSlot(), event.part(), event.content(), true,
                            event.severity(), event.firstObservedAt(), null, event.revision() + 1, event.trigger(), null,
                              details, raw.sampledAt(), null, null, revised).withOpeningFaultDetails(event.openingFaultDetails()));
                    changed = true;
                }
            }
        }
        if (!effective.switched() || effective.version() == null || observation.resetBatch()) return changed;
        for (var rule : effective.rules()) {
            if (!Boolean.TRUE.equals(rule.enabled()) || !matchingCode(rule, points)) continue;
            String key = "RULE/" + rule.sourceId() + "/" + rule.codePointId() + "/" + rule.faultCode();
            // 当批解除的同键事件仍在暂存结果中，本批不得重新开启。
            if (events.containsKey(key)) continue;
            var scenario = rule.scenarios().stream().filter(value -> matches(value, observation, points)).findFirst().orElse(null);
            var target = effective.targets().get(rule.key());
            if (scenario == null || target == null) continue;
            var details = new LinkedHashMap<>(detail(rule, Map.of(), points));
            var tension = triggerTension(rule, observation, points);
            if (tension != null) details.put("triggerTensionKg", tension);
            var snapshot = snapshot(rule, scenario, effective.version(), effective.mappingVersion(), target.objectCode(),
                    target.objectName(), target.deviceCode(), target.deviceName(), target.sensorCode(), scenario.id(),
                    bindings(rule, observation.mapping()), details);
            events.put(key, new Event("EVT-" + UUID.randomUUID(), raw.deviceId(), recordCode, key,
                    "PLC", rule.faultCode(), target.winchSlot(), rule.objectType(), rule.title(), true, level(scenario),
                    raw.sampledAt(), null, 1, observation.sample(), null, details, raw.sampledAt(), null, null, snapshot));
            changed = true;
        }
        return changed;
    }

    private static boolean matchingCode(AlarmRules.Rule rule, Map<String, PlcDeviceSnapshotBo.Point> points) {
        return equalsValue(rawValue(points.get(rule.codePointId())), rule.faultCode());
    }

    private static boolean matches(AlarmRules.Scenario scenario, Observation observation,
                                   Map<String, PlcDeviceSnapshotBo.Point> points) {
        var trigger = scenario.trigger();
        var point = points.get(trigger.pointId());
        return equalsValue(rawValue(point), trigger.equalsValue())
                && (!Boolean.TRUE.equals(trigger.requireRunningRound()) || observation.runningRound());
    }

    private static boolean cleared(Event event, AlarmRules.ClearWhen clear, Observation observation,
                                   Map<String, PlcDeviceSnapshotBo.Point> points) {
        var point = points.get(clear.pointId());
        if (point != null && point.observedAt() != null && point.observedAt().isBefore(event.firstObservedAt())) return false;
        return switch (clear.kind()) {
            case "POINT_EQUALS" -> equalsValue(rawValue(point), clear.equalsValue());
            case "ROUND_END" -> (equalsValue(rawValue(point), 0) || equalsValue(rawValue(point), 1))
                    && observation.roundEnded() && (observation.roundEndedAt() == null
                    || !event.firstObservedAt().isAfter(observation.roundEndedAt()));
            default -> false;
        };
    }

    private static BigDecimal rawValue(PlcDeviceSnapshotBo.Point point) {
        return point == null ? null : point.rawValue() == null ? point.value() : point.rawValue();
    }

    private static boolean equalsValue(BigDecimal value, Integer expected) {
        return value != null && expected != null && value.compareTo(BigDecimal.valueOf(expected)) == 0;
    }

    private static Map<String, BigDecimal> detail(AlarmRules.Rule rule, Map<String, BigDecimal> previous,
                                                  Map<String, PlcDeviceSnapshotBo.Point> points) {
        var code = rule.detailPointId() == null ? null : rawValue(points.get(rule.detailPointId()));
        if (code == null) return previous;
        var details = new LinkedHashMap<>(previous);
        details.put("driverErrorId", code);
        if (code.signum() != 0) {
            details.putIfAbsent("firstNonZeroDriverErrorId", code);
            details.put("lastNonZeroDriverErrorId", code);
        }
        return details;
    }

    private static BigDecimal triggerTension(AlarmRules.Rule rule, Observation observation,
                                              Map<String, PlcDeviceSnapshotBo.Point> points) {
        if (rule.measurementPointId() == null) return null;
        var point = points.get(rule.measurementPointId());
        if (point != null && "kg".equals(point.unit()) && point.value().signum() >= 0) return point.value();
        var mapping = observation.mapping();
        var sample = observation.sample();
        if (mapping == null || sample == null || sample.status() == null || !sample.status().online()
                || sample.sampledAt().isAfter(observation.raw().sampledAt())
                || Duration.between(sample.sampledAt(), observation.raw().sampledAt()).compareTo(Duration.ofSeconds(2)) > 0)
            return null;
        return mapping.getPoints().stream().filter(p -> p.isEnabled() && rule.measurementPointId().equals(p.getId()))
                .findFirst().flatMap(p -> sample.ropes().stream().filter(rope -> rope.valid() && rope.tension() != null
                        && rope.tension().signum() >= 0 && Objects.equals(p.getSensorId(), rope.sensorId())
                        && Objects.equals(p.getWinchId(), rope.winchId())).findFirst())
                .map(TelemetrySample.RopeSample::tension).orElse(null);
    }

    private static AlarmRuleSnapshot snapshot(AlarmRules.Rule rule, AlarmRules.Scenario scenario, long version,
            Long mappingVersion, String code, String name, String deviceCode, String deviceName,
            String sensorCode, String initialScenario, Map<String, AlarmPointBinding> bindings, Map<String, BigDecimal> details) {
        var detailId = details.get("driverErrorId");
        var label = detailId == null || rule.detailLabels() == null ? null
                : rule.detailLabels().get(detailId.stripTrailingZeros().toPlainString());
        return new AlarmRuleSnapshot(rule.sourceId(), rule.codePointId(), version, mappingVersion, scenario.id(),
                scenario.id(), rule.objectType(), rule.targetId(), code, name, deviceCode, deviceName,
                rule.detailPointId(), label, scenario.displayMode(), scenario.dismissAfterMs(), rule.steps(),
                rule.contactName(), rule.contactPhone(), rule, scenario.trigger().pointId(), scenario.trigger().equalsValue(),
                sensorCode, initialScenario, bindings);
    }

    private static Map<String, AlarmPointBinding> bindings(AlarmRules.Rule rule, PlcAccessProperties.Device mapping) {
        if (mapping == null) return Map.of();
        Set<String> refs = new HashSet<>(Arrays.asList(rule.codePointId(), rule.detailPointId(), rule.measurementPointId()));
        for (var scenario : rule.scenarios()) {
            refs.add(scenario.trigger().pointId());
            refs.add(scenario.clearWhen().pointId());
        }
        refs.remove(null);
        var resolved = new LinkedHashMap<String, AlarmPointBinding>();
        for (var point : mapping.getPoints()) {
            if (!point.isEnabled() || !refs.contains(point.getId())) continue;
            resolved.put(point.getId(), new AlarmPointBinding(point.getFunctionCode(), point.getAddress(),
                    Objects.toString(point.getDataType(), ""), Objects.toString(point.getByteOrder(), ""),
                    (point.getReadGroupKey() == null ? PlcReadGroup.legacy(point.getField(), point.getReadGroup())
                            : point.getReadGroupKey()).name(),
                    point.getScale(), point.getOffset(), point.getActiveValue(),
                    point.getField(), point.getIndex(), point.getWinchId(), point.getSensorId(), point.getRopeId(),
                    point.getInvalidValue()));
        }
        return resolved.size() == refs.size() ? resolved : Map.of();
    }

    private static String level(AlarmRules.Scenario scenario) {
        return "SERIOUS".equals(scenario.severity()) ? "SERIOUS" : "NORMAL";
    }
}
