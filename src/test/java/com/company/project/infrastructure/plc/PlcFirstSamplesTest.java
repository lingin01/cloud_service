package com.company.project.infrastructure.plc;

import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.dto.plc.PlcReadSnapshotDto.PointValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlcFirstSamplesTest {
    private static final Instant FIRST = Instant.parse("2026-11-26T00:00:00Z");
    private final PlcFirstSamples samples = new PlcFirstSamples();

    @Test void keepsFirstEvidenceForTheSourceMappingAcrossPolicyChanges() {
        observe("plc-001", 9L, 9L, FIRST, true, true, PlcReadGroup.RUN_STATE);
        observe("plc-001", 9L, 11L, FIRST.plusSeconds(30), true, true, PlcReadGroup.RUN_STATE);
        observe("plc-002", 9L, 9L, FIRST.plusSeconds(60), true, true, PlcReadGroup.RUN_STATE);

        assertEquals(FIRST, samples.forMapping("plc-001", 9L).orElseThrow().observedAt());
        assertEquals(FIRST.plusSeconds(60), samples.forMapping("plc-002", 9L).orElseThrow().observedAt());
        assertEquals(FIRST.plusSeconds(30), samples.forVersion("plc-001", 11L).get(0).observedAt());
        assertTrue(samples.forMapping("plc-001", 12L).isEmpty());
    }

    @Test void requiresAnOnlineValidReadOfTheScheduledGroupAndKnownMapping() {
        observe("plc-001", null, 9L, FIRST, true, true, PlcReadGroup.RUN_STATE);
        observe("plc-001", 12L, 12L, FIRST, false, true, PlcReadGroup.RUN_STATE);
        observe("plc-001", 12L, 12L, FIRST, true, false, PlcReadGroup.RUN_STATE);
        observe("plc-001", 12L, 12L, FIRST, true, true, PlcReadGroup.SENSOR_FORCE);
        assertTrue(samples.forMapping("plc-001", 12L).isEmpty());

        observe("plc-001", 12L, 12L, FIRST.plusSeconds(5), true, true, PlcReadGroup.RUN_STATE);
        assertEquals(FIRST.plusSeconds(5), samples.forMapping("plc-001", 12L).orElseThrow().observedAt());
    }

    @ParameterizedTest @NullSource @ValueSource(longs = {8,10})
    void cannotAttributeTheBatchToAMappingThatTheWorkerHasNotAdopted(Long adoptedMapping) {
        observe("plc-001", 9L, 12L, FIRST, true, true, PlcReadGroup.RUN_STATE, adoptedMapping);
        assertTrue(samples.forMapping("plc-001", 9L).isEmpty());
        assertTrue(samples.forVersion("plc-001", 12L).isEmpty());
    }

    @Test void aStaleMappingBatchCannotEraseTheCurrentMappingsFirstRead() {
        observe("plc-001", 9L, 12L, FIRST, true, true, PlcReadGroup.RUN_STATE, 9L);
        observe("plc-001", 8L, 12L, FIRST.plusSeconds(5), true, true, PlcReadGroup.RUN_STATE, 9L);
        assertEquals(FIRST, samples.forMapping("plc-001", 9L).orElseThrow().observedAt());
        observe("plc-001", 9L, 12L, FIRST.plusSeconds(10), true, true, PlcReadGroup.RUN_STATE, 9L);
        assertEquals(FIRST, samples.forMapping("plc-001", 9L).orElseThrow().observedAt());
        assertTrue(samples.forMapping("plc-001", 8L).isEmpty());
    }

    private void observe(String source, Long mapping, Long policy, Instant at, boolean online, boolean valid,
                         PlcReadGroup group) {
        observe(source, mapping, policy, at, online, valid, group, mapping);
    }

    private void observe(String source, Long mapping, Long policy, Instant at, boolean online, boolean valid,
                         PlcReadGroup group, Long adoptedMapping) {
        var point = new PointValue("state", "systemState", 1, null, null, null, null, null,
                BigDecimal.ONE, valid, BigDecimal.ONE, at);
        var acquisition = new PlcAcquisition(PlcAcquisition.Group.RUNTIME, "session", policy, null,
                Set.of(group), null, mapping);
        samples.observe(new PlcReadSnapshotDto(source, online, 1, at, List.of(point), false, null, acquisition),
                new PlcDeviceService.AppliedPolicy(null, policy, FIRST), adoptedMapping);
    }
}
