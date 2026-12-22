package com.company.project.domain.bo.plc;

import java.util.Map;
import java.util.Set;

/** 采集组及同一通信会话内的路由身份。 */
public record PlcAcquisition(Group group, String sessionId, Long policyVersion, String requestId,
        Set<PlcReadGroup> readGroups, String qualityReason, Long mappingVersion,
        Map<String, Set<String>> expectedRopeSensors) {
    public PlcAcquisition {
        readGroups = readGroups == null ? Set.of() : Set.copyOf(readGroups);
        expectedRopeSensors = expectedRopeSensors == null ? Map.of() : expectedRopeSensors.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Set.copyOf(entry.getValue())));
    }
    public PlcAcquisition(Group group, String sessionId, Long policyVersion, String requestId,
                          Set<PlcReadGroup> readGroups, String qualityReason, Long mappingVersion) {
        this(group, sessionId, policyVersion, requestId, readGroups, qualityReason, mappingVersion, null);
    }
    public PlcAcquisition(Group group, String sessionId, Long policyVersion, String requestId,
                          java.util.Set<PlcReadGroup> readGroups, String qualityReason) {
        this(group,sessionId,policyVersion,requestId,readGroups,qualityReason,null);
    }
    public PlcAcquisition(Group group, String sessionId, Long policyVersion, String requestId) {
        this(group, sessionId, policyVersion, requestId, java.util.Set.of(), null);
    }
    public boolean stateOnly() { return readGroups.equals(java.util.Set.of(PlcReadGroup.RUN_STATE)); }
    public enum Group { LEGACY, RUNTIME, ALARM, CONTROL }
    public static final PlcAcquisition LEGACY = new PlcAcquisition(Group.LEGACY, null, null, null);
}
