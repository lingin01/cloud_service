package com.company.project.tools.manual;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.company.project.tools.manual.BackfillDisplayAverages.*;
import static org.junit.jupiter.api.Assertions.*;

class BackfillDisplayAveragesTest {
    @TempDir Path evidence;
    private final PrintStream output = new PrintStream(new ByteArrayOutputStream());

    private Options options(boolean apiOnly) {
        return new Options(evidence, evidence, 1, "python", "http://localhost:8080", "", apiOnly,
                Duration.ofMillis(100), Duration.ofMillis(10), Duration.ofMillis(2));
    }

    private ObjectNode inspection(boolean pending) throws Exception {
        var node = (ObjectNode) JSON.readTree("""
                {"ready":true,"system":{"database_name":"cloud_service","server_uuid":"server-1",
                  "id":"1","system_code":"ZQJ-01","trend_history_importing":"0",
                  "trend_backfill_verified_at":"2026-11-24 00:00:00"},
                  "repair":[],"parents_to_refresh":[],"pending":[],"actual_height_pending":[],"registered_periods":[]}
                """);
        if (pending) node.withArray("pending").addArray().add("DAY").add("2026-11-10").add("VERSION_PENDING");
        return node;
    }

    private Tool successful(List<String> actions) {
        return (action, flags) -> {
            actions.add(action);
            if (action.equals("snapshot-display")) Files.writeString(Path.of(flags[1]), "original-baseline");
            if (action.equals("inspect")) return inspection(false);
            if (action.equals("verify")) return JSON.createObjectNode().put("verified", true);
            return JSON.createObjectNode();
        };
    }

    private JsonNode page(String view) { return JSON.createObjectNode().put("view", view).put("success", true); }

    @Test void completesOrderedWorkflowAndReadsCommittedStateBeforePages() throws Exception {
        var actions = new ArrayList<String>();
        var state = run(options(false), successful(actions), view -> { actions.add("page-" + view); return page(view); }, output);
        assertEquals(List.of("inspect", "snapshot-display", "audit-nov10", "queue", "inspect", "audit-nov10", "verify", "inspect",
                "page-DAY", "page-MONTH", "page-YEAR"), actions);
        assertTrue(state.path("databaseVerified").asBoolean());
        assertTrue(state.path("apiVerified").asBoolean());
        assertEquals("original-baseline", Files.readString(evidence.resolve("display-before.json")));
    }

    @Test void rejectsWrongInstanceOrSystemBeforeSnapshotOrQueue() throws Exception {
        var actions = new ArrayList<String>();
        Tool wrongSite = (action, flags) -> {
            actions.add(action);
            var inspected = inspection(false);
            ((ObjectNode) inspected.path("system")).put("system_code", "OTHER");
            return inspected;
        };
        assertThrows(IllegalStateException.class, () -> run(options(false), wrongSite, this::page, output));
        assertEquals(List.of("inspect"), actions);
        assertFalse(Files.exists(evidence.resolve("display-before.json")));
    }

    @Test void stallsKeepBaselineAndResumeDoesNotQueueAgain() throws Exception {
        var actions = new ArrayList<String>();
        Tool pending = (action, flags) -> {
            actions.add(action);
            if (action.equals("inspect")) return inspection(true);
            if (action.equals("snapshot-display")) Files.writeString(Path.of(flags[1]), "keep-this-baseline");
            return JSON.createObjectNode();
        };
        assertThrows(IllegalStateException.class, () -> run(options(false), pending, this::page, output));
        var interrupted = JSON.readTree(evidence.resolve("run-status.json").toFile());
        assertEquals("WAIT_BACKGROUND", interrupted.path("stage").asText());
        assertFalse(interrupted.path("lastInspection").path("pending").isEmpty());
        actions.clear();
        run(options(false), successful(actions), this::page, output);
        assertFalse(actions.contains("queue"));
        assertFalse(actions.contains("snapshot-display"));
        assertEquals("keep-this-baseline", Files.readString(evidence.resolve("display-before.json")));
    }

    @Test void failedVerificationNeverCallsPagesOrClaimsDatabaseSuccess() throws Exception {
        var actions = new ArrayList<String>();
        Tool delegate = successful(actions);
        Tool rejected = (action, flags) -> action.equals("verify") ? JSON.createObjectNode().put("verified", false) : delegate.call(action, flags);
        var requests = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> run(options(false), rejected, view -> { requests.incrementAndGet(); return page(view); }, output));
        assertEquals(0, requests.get());
        assertFalse(JSON.readTree(evidence.resolve("run-status.json").toFile()).path("databaseVerified").asBoolean());
    }

    @Test void pageFailurePreservesDatabaseSuccessAndApiOnlyMakesNoDatabaseCalls() throws Exception {
        var state = run(options(false), successful(new ArrayList<>()), view -> { throw new java.io.IOException("offline"); }, output);
        assertTrue(state.path("databaseVerified").asBoolean());
        assertFalse(state.path("apiVerified").asBoolean());
        assertEquals("DATABASE_VERIFIED_API_PENDING", state.path("stage").asText());
        state = run(options(true), (action, flags) -> { fail("API-only must not call " + action); return null; }, this::page, output);
        assertTrue(state.path("apiVerified").asBoolean());
    }

    @Test void apiOnlyCannotSkipDatabaseVerification() {
        assertThrows(IllegalStateException.class, () -> run(options(true), successful(new ArrayList<>()), this::page, output));
    }

    @Test void missingPageTokenDoesNotInitializeNetworkOrPreventDatabaseVerification() throws Exception {
        var state = run(options(false), successful(new ArrayList<>()), pages(options(false)), output);
        assertTrue(state.path("databaseVerified").asBoolean());
        assertFalse(state.path("apiVerified").asBoolean());
        assertEquals("DATABASE_VERIFIED_API_PENDING", state.path("stage").asText());
    }

    @Test void reportsPeriodPointCountsAndDistinguishesConfirmedEmptyFromFailure() throws Exception {
        var body = JSON.readTree("""
                {"code":200,"data":{"periods":[{"id":"MONTH","periodType":"MONTH","startDate":"2026-11-01",
                "series":[{"source":"ROPE1","points":[{"heightM":0.5},{"heightM":1.0}]}]}]}}
                """);
        var result = summarizePage("DAY", 200, "request-1", body);
        assertTrue(result.path("success").asBoolean());
        assertEquals(2, result.path("periods").get(0).path("series").get(0).path("points").asInt());
        assertEquals("request-1", result.path("requestId").asText());
        assertTrue(summarizePage("YEAR", 200, "request-2", JSON.readTree("{\"code\":200,\"data\":{\"periods\":[]}}")).path("success").asBoolean());
        assertFalse(summarizePage("YEAR", 503, "request-3", body).path("success").asBoolean());
        assertFalse(summarizePage("YEAR", 200, "", body).path("success").asBoolean());
    }
}
