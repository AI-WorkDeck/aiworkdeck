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
 * enforcement, and fail-closed persisted profile auth state verification.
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

        PlanPrograms programs = new PlanPrograms();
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

        PlanPrograms programs = new PlanPrograms();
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
    void outOfOrderOrStaleGenerationOkNeverReopensAuthorization(@TempDir Path dir) throws Exception {
        Path home = dir.resolve("claude");
        Files.createDirectories(home);
        writeProfileIndex(
                home,
                "default",
                List.of("default"),
                Map.of("default", FAKE_SHA256),
                Map.of("default", 1L),
                Map.of("default", Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = new PlanPrograms();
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

        // 3. Delayed out-of-order OK for gen=1, rev=1 arrives -> MUST stay SIGNED_OUT even if disk were stale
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

        // 6. Delayed OK from older generation gen=1, rev=99 arrives -> MUST NOT overwrite gen=2 with gen=1
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/claude"), Map.of(), false, home.toString(), "2.1.355",
                PlanPrograms.PlanState.OK, "default", 1L, 99L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CLAUDE_PLAN));
    }

    @Test
    void multiProfileSelectionMismatchOnDiskRejectsStaleSelectedProfile(@TempDir Path dir) throws Exception {
        Path base = dir.resolve("codex");
        String slot2 = UUID.randomUUID().toString();
        Path slot2Home = Path.of(base.toString() + "-" + slot2);
        Files.createDirectories(base);
        Files.createDirectories(slot2Home);

        writeProfileIndex(
                base,
                slot2,
                List.of("default", slot2),
                Map.of("default", FAKE_SHA256, slot2, FAKE_SHA256),
                Map.of("default", 1L, slot2, 1L),
                Map.of(
                        "default", Map.of("value", 1L, "state", "ok"),
                        slot2, Map.of("value", 1L, "state", "ok")));

        PlanPrograms programs = new PlanPrograms();
        // Backend still thinks "default" is active, while disk switched selected -> slot2
        programs.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, base.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, "default", 1L, 1L)));
        assertEquals(Optional.of(PlanErrorReason.SIGNED_OUT), programs.unusableReason(PlanProvider.CHATGPT_PLAN));

        // Once backend receives slot2, it is authorized
        programs.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                List.of("/opt/homebrew/bin/codex"), Map.of(), false, slot2Home.toString(), "0.177.4",
                PlanPrograms.PlanState.OK, slot2, 1L, 1L)));
        assertEquals(Optional.empty(), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
    }
}
