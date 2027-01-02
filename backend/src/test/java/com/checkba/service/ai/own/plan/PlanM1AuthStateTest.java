// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the M1 per-operation suspension receipt contract, monotonic (loginGeneration, stateRevision)
 * enforcement, multi-profile A/B isolation, persisted watermarks across restarts, dual-write-failure
 * watermark locking, and strict fail-closed persisted profile auth state verification.
 */
class PlanM1AuthStateTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAKE_SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static Path writeProfileIndex(Path base,
                                          String selected,
                                          List<String> ids,
                                          Map<String, String> identities,
                                          Map<String, Long> generations,
                                          Map<String, Map<String, Object>> revisions) throws Exception {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("selected", selected);
        doc.put("ids", ids);
        doc.put("salt", UUID.randomUUID().toString());
        doc.put("identities", identities);
        doc.put("generations", generations);
        doc.put("revisions", revisions);
        Path index = Path.of(base.toString() + ".profiles.json");
        Files.writeString(index, JSON.writeValueAsString(doc), StandardCharsets.UTF_8);
        return index;
    }

    private static PlanDesktopController.PlanEntry entry(Path home,
                                                         String state,
                                                         String profileId,
                                                         Long gen,
                                                         Long rev) {
        return new PlanDesktopController.PlanEntry(
                List.of("/opt/homebrew/bin/codex"),
                Map.of(),
                Boolean.FALSE,
                home.toString(),
                "0.177.4",
                state,
                profileId,
                gen,
                rev);
    }

    private static PlanPrograms strictPrograms(Path dir) {
        return new PlanPrograms(dir.resolve("own-ai-plan-watermarks.json"), true);
    }

    @Test
    void suspensionReceiptConfirmedOnlyAfterListenersRunAndRejectsMalformedOrStale(@TempDir Path dir) throws Exception {
        Path home = dir.resolve("codex");
        Files.createDirectories(home);
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = strictPrograms(dir);
        List<String> events = new ArrayList<>();
        programs.addProviderInvalidationListener(p -> events.add("invalidate:" + p.id()));
        programs.addChangeListener(p -> events.add("stop-process:" + p.id()));
        PlanDesktopController controller = new PlanDesktopController(programs, "tok");

        // 1. Deliver active gen=1, rev=1
        ResponseEntity<?> okResp = controller.replacePlans("tok", new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(home, "ok", "default", 1L, 1L))));
        assertEquals(204, okResp.getStatusCode().value());
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        assertNotNull(programs.requireReady(PlanProvider.CHATGPT_PLAN));
        events.clear();

        // 2. Deliver explicit suspension gen=1, rev=2 -> returns 200 with structured receipt AFTER stop-process
        String attempt = UUID.randomUUID().toString();
        PlanDesktopController.SuspensionRequest susp = new PlanDesktopController.SuspensionRequest(
                "chatgpt-plan", "default", 1L, 2L, "signed_out", attempt);
        ResponseEntity<?> suspResp = controller.replacePlans("tok", new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(home, "signed_out", "default", 1L, 2L)),
                List.of(),
                List.of(),
                susp));
        assertEquals(200, suspResp.getStatusCode().value());
        assertTrue(events.contains("invalidate:chatgpt-plan"));
        assertTrue(events.contains("stop-process:chatgpt-plan"));

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) suspResp.getBody();
        assertNotNull(body);
        PlanPrograms.SuspensionReceipt receipt = (PlanPrograms.SuspensionReceipt) body.get("suspensionReceipt");
        assertNotNull(receipt);
        assertEquals("chatgpt-plan", receipt.provider());
        assertEquals("default", receipt.id());
        assertEquals("default", receipt.profileId());
        assertEquals(1L, receipt.loginGeneration());
        assertEquals(2L, receipt.stateRevision());
        assertEquals("signed_out", receipt.state());
        assertEquals(attempt, receipt.attempt());
        assertEquals("confirmed", receipt.ackStatus());
        assertTrue(receipt.confirmed());

        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));

        // 3. Stale suspension for older revision (rev=1 < rev=2) returns ackStatus="stale", confirmed=false
        PlanDesktopController.SuspensionRequest staleSusp = new PlanDesktopController.SuspensionRequest(
                "chatgpt-plan", "default", 1L, 1L, "signed_out", UUID.randomUUID().toString());
        ResponseEntity<?> staleResp = controller.replacePlans("tok", new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(home, "signed_out", "default", 1L, 1L)),
                List.of(), List.of(), staleSusp));
        assertEquals(200, staleResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        PlanPrograms.SuspensionReceipt staleReceipt =
                (PlanPrograms.SuspensionReceipt) ((Map<String, Object>) staleResp.getBody()).get("suspensionReceipt");
        assertEquals("stale", staleReceipt.ackStatus());
        assertFalse(staleReceipt.confirmed());

        // 4. Malformed suspension (state="ok") returns ackStatus="rejected", confirmed=false
        PlanDesktopController.SuspensionRequest badSusp = new PlanDesktopController.SuspensionRequest(
                "chatgpt-plan", "default", 1L, 3L, "ok", UUID.randomUUID().toString());
        ResponseEntity<?> badResp = controller.replacePlans("tok", new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(home, "ok", "default", 1L, 3L)),
                List.of(), List.of(), badSusp));
        @SuppressWarnings("unchecked")
        PlanPrograms.SuspensionReceipt badReceipt =
                (PlanPrograms.SuspensionReceipt) ((Map<String, Object>) badResp.getBody()).get("suspensionReceipt");
        assertEquals("rejected", badReceipt.ackStatus());
        assertFalse(badReceipt.confirmed());
    }

    @Test
    void undeliveredPauseOrDiskWriteFailureCausesImmediateBackendRejection(@TempDir Path dir) throws Exception {
        Path home = dir.resolve("codex");
        Files.createDirectories(home);
        Path index = writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = strictPrograms(dir);
        programs.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));

        // Initially authorized
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        assertNotNull(programs.requireReady(PlanProvider.CHATGPT_PLAN));

        // Scenario A: Pause written as awaitingPause on disk, HTTP notification NEVER delivered to backend
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 2L, "state", "signed_out", "awaitingPause", UUID.randomUUID().toString())));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        assertEquals(PlanErrorReason.SIGNED_OUT,
                assertThrows(PlanErrorException.class, () -> programs.requireReady(PlanProvider.CHATGPT_PLAN)).reason());

        // Scenario B: Atomic index write failed (index still says ok/1), ONLY .pausing intent file exists (M3)
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));
        Path pausing = Path.of(home.toString() + ".profiles.json.default.1.pausing");
        Files.writeString(pausing, "", StandardCharsets.UTF_8);
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        Files.delete(pausing);
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));

        // Scenario C: Missing or corrupted index -> fail closed (never treat unknown as valid)
        Files.writeString(index, "{not-valid-json", StandardCharsets.UTF_8);
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        Files.delete(index);
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
    }

    @Test
    void outOfOrderOrStaleGenerationRejectedWithoutKillingActiveSessionAndNeverReopensPaused(@TempDir Path dir) throws Exception {
        Path home = dir.resolve("claude");
        Files.createDirectories(home);
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = strictPrograms(dir);
        List<PlanProvider> killed = new ArrayList<>();
        programs.addChangeListener(killed::add);

        // 1. Active gen=1, rev=1
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CLAUDE_PLAN));

        // 2. Paused gen=1, rev=2
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.SIGNED_OUT, "default", 1L, 2L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CLAUDE_PLAN));

        // 3. Delayed out-of-order OK for gen=1, rev=1 arrives -> MUST stay SIGNED_OUT
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CLAUDE_PLAN));

        // 4. Unstamped OK (no loginGeneration/stateRevision) arrives -> MUST stay SIGNED_OUT
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CLAUDE_PLAN));

        // 5. Re-login advances to gen=2, rev=1 -> authorized!
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 2L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 2L, 1L)));
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CLAUDE_PLAN));
        long activeVersion = programs.providerVersion(PlanProvider.CLAUDE_PLAN);
        killed.clear();

        // 6. Delayed OK AND delayed SIGNED_OUT from older generation gen=1 arrive while gen=2 is active ->
        // MUST be strictly rejected without overwriting gen=2 or firing changeListeners!
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 1L, 99L)));
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.SIGNED_OUT, "default", 1L, 2L)));
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CLAUDE_PLAN));
        assertEquals(2L, programs.find(PlanProvider.CLAUDE_PLAN).orElseThrow().loginGeneration());
        assertEquals(activeVersion, programs.providerVersion(PlanProvider.CLAUDE_PLAN));
        assertTrue(killed.isEmpty(), "Stale gen=1 messages must NEVER kill active gen=2 session");

        // 7. After gen=2 is paused (gen=2, rev=2), delayed gen=2 rev=1 OK and gen=1 rev=99 OK MUST stay SIGNED_OUT
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.SIGNED_OUT, "default", 2L, 2L)));
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 2L, 1L)));
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 1L, 99L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CLAUDE_PLAN));
    }

    @Test
    void otherProfilesWatermarksIngestedAndLateProfileANeverOverwritesActiveProfileB(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("codex");
        String slotB = UUID.randomUUID().toString();
        Path slotBHome = Path.of(base.toString() + "-" + slotB);
        Files.createDirectories(base);
        Files.createDirectories(slotBHome);

        writeProfileIndex(
                base,
                slotB,
                List.of("default", slotB),
                Map.of("default", FAKE_SHA256, slotB, FAKE_SHA256),
                Map.of("default", 1L, slotB, 1L),
                Map.of(
                        "default", Map.of("value", 2L, "state", "signed_out"),
                        slotB, Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = strictPrograms(dir);
        List<PlanProvider> killed = new ArrayList<>();
        programs.addChangeListener(killed::add);
        PlanDesktopController controller = new PlanDesktopController(programs, "tok");

        // 1. Deliver Profile B as active, with Profile A (rev=2, signed_out) in otherProfiles
        PlanDesktopController.PlansRequest req = new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(slotBHome, "ok", slotB, 1L, 1L)),
                List.of(),
                List.of(),
                null,
                Map.of("chatgpt-plan", List.of(entry(base, "signed_out", "default", 1L, 2L))));
        assertEquals(204, controller.replacePlans("tok", req).getStatusCode().value());
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        long versionB = programs.providerVersion(PlanProvider.CHATGPT_PLAN);
        killed.clear();

        // 2. Late out-of-order Profile A (default, gen=1, rev=1, ok) arrives while disk selected == slotB ->
        // MUST be rejected without overwriting or killing active Profile B!
        PlanDesktopController.PlansRequest lateProfileA = new PlanDesktopController.PlansRequest(
                Map.of("chatgpt-plan", entry(base, "ok", "default", 1L, 1L)));
        assertEquals(204, controller.replacePlans("tok", lateProfileA).getStatusCode().value());
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        assertEquals(slotB, programs.find(PlanProvider.CHATGPT_PLAN).orElseThrow().effectiveProfileId());
        assertEquals(versionB, programs.providerVersion(PlanProvider.CHATGPT_PLAN));
        assertTrue(killed.isEmpty(), "Late Profile A packet must NEVER kill active Profile B");

        // 3. Even if user later switches disk back to Profile A, Profile A's watermark was already advanced
        // to (gen=1, rev=2, signed_out) via otherProfiles, so stale (gen=1, rev=1, ok) still cannot authorize it!
        writeProfileIndex(
                base,
                "default",
                List.of("default", slotB),
                Map.of("default", FAKE_SHA256, slotB, FAKE_SHA256),
                Map.of("default", 1L, slotB, 1L),
                Map.of(
                        "default", Map.of("value", 1L, "state", "ok"),
                        slotB, Map.of("value", 1L, "state", "ok")));
        controller.replacePlans("tok", lateProfileA);
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
    }

    @Test
    void watermarksPersistAcrossRestartDualWriteFailureLocksWatermarkAndProductionIsStrictlyFailClosed(@TempDir Path dir) throws Exception {
        Path home = dir.resolve("codex");
        Files.createDirectories(home);
        Path watermarkFile = dir.resolve("own-ai-plan-watermarks.json");

        // 1. Production strict mode: no watermark and no .profiles.json MUST fail closed (never fail-open!)
        PlanPrograms strict0 = new PlanPrograms(watermarkFile, true);
        strict0.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), home.toString(), "0.177.4", PlanPrograms.PlanState.OK)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), strict0.unusableReason(PlanProvider.CHATGPT_PLAN));

        // Even in-memory test mode MUST fail closed if a .pausing file exists without .profiles.json
        Path orphanPausing = Path.of(home.toString() + ".profiles.json.default.1.pausing");
        Files.writeString(orphanPausing, "", StandardCharsets.UTF_8);
        PlanPrograms inMem = PlanPrograms.inMemoryForTest();
        inMem.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), home.toString(), "0.177.4", PlanPrograms.PlanState.OK)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), inMem.unusableReason(PlanProvider.CHATGPT_PLAN));
        Files.delete(orphanPausing);

        // 2. Active gen=1, rev=1 -> dual-write failure sends unstamped signed_out (gen=1, rev=null) -> locks watermark!
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));
        PlanPrograms run1 = new PlanPrograms(watermarkFile, true);
        run1.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.empty(), run1.unusableReason(PlanProvider.CHATGPT_PLAN));

        // Dual-write failure on desktop: unstamped signed_out with loginGeneration=1, stateRevision=null
        run1.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.SIGNED_OUT, "default", 1L, null)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), run1.unusableReason(PlanProvider.CHATGPT_PLAN));
        assertTrue(Files.exists(watermarkFile), "Watermarks must be persisted to disk");

        // Delayed OK (gen=1, rev=1) arrives while disk index still had old ok/1 -> MUST stay SIGNED_OUT!
        run1.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), run1.unusableReason(PlanProvider.CHATGPT_PLAN));

        // 3. Restart backend (new PlanPrograms loading same watermarkFile):
        //    - Delayed OK (gen=1, rev=1) STILL cannot reopen!
        //    - Advance to gen=2, rev=1 -> restart again -> stale suspension for gen=1, rev=2 returns "stale"!
        PlanPrograms run2 = new PlanPrograms(watermarkFile, true);
        run2.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), run2.unusableReason(PlanProvider.CHATGPT_PLAN));

        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 2L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));
        run2.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 2L, 1L)));
        assertEquals(Optional.empty(), run2.unusableReason(PlanProvider.CHATGPT_PLAN));

        PlanPrograms run3 = new PlanPrograms(watermarkFile, true);
        PlanPrograms.SuspensionReceipt staleAfterRestart = run3.replaceAll(
                Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                        List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                        PlanPrograms.PlanState.SIGNED_OUT, "default", 1L, 2L)),
                java.util.Set.of(),
                java.util.Set.of(),
                new PlanPrograms.SuspensionSpec(
                        PlanProvider.CHATGPT_PLAN, "default", 1L, 2L, PlanPrograms.PlanState.SIGNED_OUT,
                        UUID.randomUUID().toString()));
        assertEquals("stale", staleAfterRestart.ackStatus());
        assertFalse(staleAfterRestart.confirmed());

        // 4. Corrupted watermark file fails closed
        Files.writeString(watermarkFile, "{corrupted", StandardCharsets.UTF_8);
        PlanPrograms runCorrupted = new PlanPrograms(watermarkFile, true);
        runCorrupted.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 2L, 1L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), runCorrupted.unusableReason(PlanProvider.CHATGPT_PLAN));
    }
}
