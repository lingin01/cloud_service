package com.company.project.infrastructure.plc;

import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.dto.plc.PlcReadSnapshotDto;

import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 记录调度器实际接收的首笔有效采样，与 TCP 连接及配置加载回执分开。 */
final class PlcFirstSamples {
    private static final int RETAINED_VERSIONS = 2;
    private record Observations(Long version, Map<PlcReadGroup, Instant> groups) {}

    private final Map<String, List<Observations>> sources = new ConcurrentHashMap<>();
    private final Map<String, PlcDeviceService.FirstRead> mappingReads = new ConcurrentHashMap<>();

    void observe(PlcReadSnapshotDto snapshot, PlcDeviceService.AppliedPolicy applied, Long adoptedMappingVersion) {
        var batch = snapshot.acquisition();
        // 策略版本相同也不能替代映射归属：旧映射批次不能生成或覆盖当前映射首读。
        if (applied == null || applied.version() == null || !snapshot.online() || batch.requestId() != null
                || !Objects.equals(applied.version(), batch.policyVersion()) || batch.readGroups().isEmpty()
                || !Objects.equals(adoptedMappingVersion, batch.mappingVersion())) return;
        var first = new EnumMap<PlcReadGroup, Instant>(PlcReadGroup.class);
        var invalid = EnumSet.noneOf(PlcReadGroup.class);
        for (var point : snapshot.points()) {
            var group = point.readGroup(batch.group());
            // 测量批次可附带其他组的缓存值；只有本批实际调度组能形成采样回执。
            if (!batch.readGroups().contains(group)) continue;
            if (!point.valid() || point.value() == null || point.observedAt() == null) invalid.add(group);
            else first.merge(group, point.observedAt(), PlcFirstSamples::later);
        }
        invalid.forEach(first::remove);
        // 跨模式或未对齐的测量批次不证明已取得可用测量。
        if (batch.qualityReason() != null && !"PARTIAL_READ".equals(batch.qualityReason()))
            first.keySet().removeIf(PlcReadGroup::measurement);
        if (first.isEmpty()) return;
        var mapping = batch.mappingVersion();
        if (mapping != null) {
            var observedAt = first.values().stream().min(Instant::compareTo).orElseThrow();
            // 来源编号全局唯一且不可变，策略更新不影响同一映射的首读。
            mappingReads.compute(snapshot.deviceId(), (source, prior) -> prior != null && prior.mappingVersion() == mapping
                    ? prior : new PlcDeviceService.FirstRead(mapping, observedAt));
        }
        sources.compute(snapshot.deviceId(), (source, versions) -> {
            var old = find(versions, applied.version());
            if (old != null && old.groups().keySet().containsAll(first.keySet())) return versions;
            var merged = new EnumMap<PlcReadGroup, Instant>(PlcReadGroup.class);
            if (old != null) merged.putAll(old.groups());
            first.forEach(merged::putIfAbsent);
            var updated = new Observations(applied.version(), Map.copyOf(merged));
            if (versions == null) return List.of(updated);
            return java.util.stream.Stream.concat(java.util.stream.Stream.of(updated),
                    versions.stream().filter(value -> !updated.version().equals(value.version())))
                    .limit(RETAINED_VERSIONS).toList();
        });
    }

    List<PlcDeviceService.FirstSample> forVersion(String source, Long policyVersion) {
        var found = find(sources.get(source), policyVersion);
        if (found == null) return List.of();
        return found.groups().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> new PlcDeviceService.FirstSample(policyVersion, entry.getKey(), entry.getValue())).toList();
    }

    Optional<PlcDeviceService.FirstRead> forMapping(String source, long mappingVersion) {
        return Optional.ofNullable(mappingReads.get(source)).filter(read -> read.mappingVersion() == mappingVersion);
    }

    private static Observations find(List<Observations> versions, Long version) {
        if (versions == null) return null;
        return versions.stream().filter(value -> value.version().equals(version)).findFirst().orElse(null);
    }

    private static Instant later(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }
}
