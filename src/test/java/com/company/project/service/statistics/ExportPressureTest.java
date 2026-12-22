package com.company.project.service.statistics;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class ExportPressureTest {
    private static final long SECOND = Duration.ofSeconds(1).toNanos();

    @Test void busyDiskDefersUntilAFullQuietWindowAndCounterResetRequiresANewBaseline() {
        AtomicLong time = new AtomicLong(), ms = new AtomicLong();
        var gate = new ExportPressure(time::get, ms::get);
        assertFalse(gate.canClaim());
        time.set(10 * SECOND);
        ms.set(8500);
        assertFalse(gate.canClaim());
        time.set(19 * SECOND);
        assertFalse(gate.canClaim());
        time.set(20 * SECOND);
        ms.set(16999);
        assertTrue(gate.canClaim());
        ms.set(0);
        assertFalse(gate.canClaim());
        time.set(30 * SECOND);
        assertTrue(gate.canClaim());
        time.set(65 * SECOND);
        assertFalse(gate.canClaim());
    }

    @Test void slowPersistenceStopsInFlightReadsAndDefersClaimsThroughRecovery() {
        AtomicLong time = new AtomicLong();
        var gate = new ExportPressure(time::get, null);
        gate.startWrite();
        time.set(SECOND);
        gate.finishWrite();
        assertTrue(gate.canClaim());
        gate.startWrite();
        time.set(3 * SECOND);
        assertFalse(gate.writesHealthy());
        gate.finishWrite();
        gate.startWrite();
        time.set(4 * SECOND);
        gate.finishWrite();
        assertFalse(gate.canClaim());
        time.set(13 * SECOND);
        assertTrue(gate.canClaim());
    }

    @Test void lostDiskTelemetryDoesNotBlockPersistenceAndRetriesAfterRecovery() {
        AtomicLong time = new AtomicLong();
        var gate = new ExportPressure(time::get, () -> {
            if (time.get() == 0) throw new java.io.IOException("counter temporarily unavailable");
            return 100;
        });
        assertFalse(gate.canClaim());
        assertTrue(gate.writesHealthy());
        time.set(SECOND);
        assertFalse(gate.canClaim());
        time.set(11 * SECOND);
        assertTrue(gate.canClaim());
    }
}
