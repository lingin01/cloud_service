package com.company.project.service.cleaning;

import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.page.PageSystemBo;
import com.company.project.domain.bo.plc.PlcAcquisition;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.presentation.web.PageSnapshotConverter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HomeAcquisitionIdentityTest {
    private final CleaningDeviceConverter converter = new CleaningDeviceConverter();
    private final PageSnapshotConverter pages = new PageSnapshotConverter();
    private final PageSystemBo system = new PageSystemBo("SYS", "System", "PLC-1", List.of(), Set.of());
    private final Instant start = Instant.parse("2026-12-03T07:19:09.164Z");

    private PlcDeviceSnapshotBo raw(String session, long seq, Instant at, boolean online, PlcReadGroup group, boolean valid) {
        var point = new PlcDeviceSnapshotBo.Point("winchHeight1", "winchHeight", 1, "", "", "winch-1", "m", null,
                valid ? BigDecimal.TEN : null, valid, valid ? BigDecimal.TEN : null, at);
        return new PlcDeviceSnapshotBo("PLC-1", online, seq, at, List.of(point), false, null,
                new PlcAcquisition(PlcAcquisition.Group.RUNTIME,session,1L,null,Set.of(group),null));
    }

    @Test void sameCaptureAcrossAcquisitionSessionsAndAnOlderViewKeepsItsOwnIdentity() {
        var state = new CleaningSystemState();
        var first = raw("session-A", 900, start, true, PlcReadGroup.HEIGHT_SPEED, true);
        var next = raw("session-B", 1, start.plusSeconds(1), true, PlcReadGroup.HEIGHT_SPEED, true);
        assertTrue(state.update(converter.toRealtime(first,null).withCaptureId("process"), first));
        var old = state.realtime("PLC-1");
        assertTrue(state.update(converter.toRealtime(next,old.orElseThrow()).withCaptureId("process"), next));
        var a = pages.home(system,old);
        var b = pages.home(system,state.realtime("PLC-1"));
        assertEquals("PLC-1", a.sourceCode());
        assertEquals("PLC-1", b.sourceCode());
        assertEquals("process",a.captureId());
        assertEquals(a.captureId(),b.captureId());
        assertEquals("session-A",a.acquisitionSessionId());
        assertEquals("session-B",b.acquisitionSessionId());
        assertEquals("900",a.sequence());
        assertEquals("1",b.sequence());
        assertEquals(next.sampledAt(),b.updatedAt());
    }

    @Test void retainedOfflineValuesStateOnlyAndInvalidReadingsCannotClaimAMeasurement() {
        var first = raw("session-A",10,start,true,PlcReadGroup.HEIGHT_SPEED,true);
        var last = converter.toRealtime(first,null);
        for (var other: List.of(raw("session-B",11,start.plusSeconds(1),false,PlcReadGroup.HEIGHT_SPEED,true),
                raw("session-B",12,start.plusSeconds(2),true,PlcReadGroup.RUN_STATE,true),
                raw("session-B",13,start.plusSeconds(3),true,PlcReadGroup.HEIGHT_SPEED,false))) {
            var sample = converter.toRealtime(other,last).withCaptureId("process");
            var view = pages.home(system,Optional.of(sample));
            assertNull(view.acquisitionSessionId());
            assertEquals("process",view.captureId());
            assertEquals("PLC-1",view.sourceCode());
            assertEquals(Long.toString(other.sequence()),view.sequence());
            if (!other.online()) assertEquals(last.sampledAt(),sample.sampledAt());
        }
    }

    @Test void oldStoredJsonNeedsNoMigrationAndExplicitNullIsVisibleOnTheNewWireContract() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        var raw = raw("recorded-session", 5, start, true, PlcReadGroup.HEIGHT_SPEED,true);
        var value = converter.toRealtime(raw,null).withCaptureId("old-capture");
        ObjectNode tree = mapper.valueToTree(value);
        assertEquals("recorded-session", mapper.treeToValue(tree, TelemetrySample.class).acquisitionSessionId());
        tree.remove("acquisitionSessionId");
        var old = mapper.treeToValue(tree,TelemetrySample.class);
        var result = mapper.valueToTree(pages.home(system,Optional.of(old)));
        assertTrue(result.has("acquisitionSessionId"));
        assertTrue(result.path("acquisitionSessionId").isNull());
        assertEquals("old-capture",result.path("captureId").asText());
        assertEquals("PLC-1",result.path("sourceCode").asText());
        var restored = new CleaningSystemState();
        restored.restore(value);
        assertNull(pages.home(system,restored.realtime("PLC-1")).acquisitionSessionId());
    }
}
