// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.AppLanguageScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PlanProgramsAndControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rejectsMissingEmptyWrongAndUnconfiguredControlTokens() {
        PlanPrograms programs = new PlanPrograms();
        for (String configured : new String[]{null, "", "expected-control-token"}) {
            PlanDesktopController controller = new PlanDesktopController(programs, configured);
            for (String provided : new String[]{null, "", "wrong-token"}) {
                var resp = controller.replacePlans(provided, new PlanDesktopController.PlansRequest(Map.of()));
                assertEquals(403, resp.getStatusCode().value());
            }
        }
        assertFalse(programs.received());
        assertEquals(Optional.of(PlanErrorReason.NOT_READY), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        PlanErrorException notReady = assertThrows(PlanErrorException.class,
                () -> programs.requireReady(PlanProvider.CHATGPT_PLAN));
        assertEquals(PlanErrorReason.NOT_READY, notReady.reason());
        assertTrue(notReady.taggedMessage().startsWith("AI_OWN_ACCOUNT:chatgpt-plan:not_ready: "));
    }

    @Test
    void handOverMapsEveryStateAndIgnoresUnknownFieldsLikeEmail() throws Exception {
        PlanPrograms programs = new PlanPrograms();
        PlanDesktopController controller = new PlanDesktopController(programs, "valid-control");

        // Unknown fields (e.g. email) must be silently dropped and never retained.
        String payload = """
                {
                  "plans": {
                    "chatgpt-plan": {
                      "command": ["/opt/homebrew/bin/codex"],
                      "env": {"NODE_PATH": "/opt/node/lib"},
                      "batch": false,
                      "home": "/data/ai-plans/codex",
                      "version": "0.177.4",
                      "state": "ok",
                      "email": "secret-user@example.com"
                    },
                    "claude-plan": {
                      "command": ["/opt/homebrew/bin/claude"],
                      "env": {},
                      "batch": true,
                      "home": "/data/ai-plans/claude",
                      "version": "2.1.300",
                      "state": "outdated",
                      "email": "secret-claude@example.com"
                    },
                    "unknown-plan": {
                      "command": ["/bin/true"],
                      "home": "/data/other",
                      "version": "1.0.0",
                      "state": "ok"
                    }
                  }
                }
                """;
        PlanDesktopController.PlansRequest req = JSON.readValue(payload, PlanDesktopController.PlansRequest.class);
        assertFalse(req.toString().contains("secret-user@example.com"));
        assertFalse(req.toString().contains("/opt/homebrew/bin/codex"));

        assertEquals(204, controller.replacePlans("valid-control", req).getStatusCode().value());
        assertTrue(programs.received());

        PlanPrograms.ProgramInfo codex = programs.requireReady(PlanProvider.CHATGPT_PLAN);
        assertEquals(List.of("/opt/homebrew/bin/codex"), codex.command());
        assertEquals(Map.of("NODE_PATH", "/opt/node/lib"), codex.env());
        assertFalse(codex.batch());
        assertEquals("/data/ai-plans/codex", codex.home());
        assertEquals("0.177.4", codex.version());
        assertEquals(PlanPrograms.PlanState.OK, codex.state());
        assertFalse(codex.toString().contains("/data/ai-plans/codex"));
        assertTrue(programs.find(PlanProvider.CLAUDE_PLAN).orElseThrow().batch());

        PlanErrorException outdated = assertThrows(PlanErrorException.class,
                () -> programs.requireReady(PlanProvider.CLAUDE_PLAN));
        assertEquals(PlanErrorReason.OUTDATED, outdated.reason());
        assertTrue(outdated.taggedMessage().startsWith("AI_OWN_ACCOUNT:claude-plan:outdated: "));

        // Verify remaining states: not_installed, broken, signed_out, ok-without-command -> broken, missing -> not_installed
        for (Map.Entry<String, PlanErrorReason> tc : Map.of(
                "not_installed", PlanErrorReason.NOT_INSTALLED,
                "outdated", PlanErrorReason.OUTDATED,
                "broken", PlanErrorReason.BROKEN,
                "signed_out", PlanErrorReason.SIGNED_OUT
        ).entrySet()) {
            var r = new PlanDesktopController.PlansRequest(Map.of(
                    "chatgpt-plan", new PlanDesktopController.PlanEntry(List.of("/bin/codex"), "/h", "0.177.4", tc.getKey())
            ));
            assertEquals(204, controller.replacePlans("valid-control", r).getStatusCode().value());
            PlanErrorException ex = assertThrows(PlanErrorException.class,
                    () -> programs.requireReady(PlanProvider.CHATGPT_PLAN));
            assertEquals(tc.getValue(), ex.reason());
            assertEquals(Optional.of(tc.getValue()), programs.unusableReason(PlanProvider.CHATGPT_PLAN));
        }

        // State "ok" with empty command or relative path must fail closed as BROKEN
        assertEquals(204, controller.replacePlans("valid-control", new PlanDesktopController.PlansRequest(Map.of(
                "chatgpt-plan", new PlanDesktopController.PlanEntry(List.of(), "/h", "0.177.4", "ok")
        ))).getStatusCode().value());
        assertEquals(PlanErrorReason.BROKEN,
                assertThrows(PlanErrorException.class, () -> programs.requireReady(PlanProvider.CHATGPT_PLAN)).reason());

        assertEquals(204, controller.replacePlans("valid-control", new PlanDesktopController.PlansRequest(Map.of(
                "chatgpt-plan", new PlanDesktopController.PlanEntry(List.of("node_modules/.bin/codex"), "/h", "0.177.4", "ok")
        ))).getStatusCode().value());
        assertEquals(PlanErrorReason.BROKEN,
                assertThrows(PlanErrorException.class, () -> programs.requireReady(PlanProvider.CHATGPT_PLAN)).reason());

        // Missing provider after hand-over -> NOT_INSTALLED
        assertEquals(PlanErrorReason.NOT_INSTALLED,
                assertThrows(PlanErrorException.class, () -> programs.requireReady(PlanProvider.CLAUDE_PLAN)).reason());
    }

    @Test
    void changeListenersFireOnEveryDeliveredProviderEvenWhenIdenticalAndOnRemoval() {
        PlanPrograms programs = new PlanPrograms();
        List<PlanProvider> notified = new ArrayList<>();
        programs.addChangeListener(notified::add);

        PlanPrograms.ProgramInfo codexOk = new PlanPrograms.ProgramInfo(
                List.of("/bin/codex"), "/h/codex", "0.177.4", PlanPrograms.PlanState.OK);
        PlanPrograms.ProgramInfo claudeOk = new PlanPrograms.ProgramInfo(
                List.of("/bin/claude"), "/h/claude", "2.1.355", PlanPrograms.PlanState.OK);

        programs.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, codexOk, PlanProvider.CLAUDE_PLAN, claudeOk));
        assertEquals(List.of(PlanProvider.CHATGPT_PLAN, PlanProvider.CLAUDE_PLAN), notified);
        notified.clear();

        // Identical hand-over WITHOUT restart MUST NOT notify unchanged providers!
        programs.replaceAll(Map.of(PlanProvider.CHATGPT_PLAN, codexOk, PlanProvider.CLAUDE_PLAN, claudeOk));
        assertEquals(List.of(), notified);

        // Identical hand-over WITH restart notifies ONLY the restarted provider (re-login / account switch)
        programs.replaceAll(
                Map.of(PlanProvider.CHATGPT_PLAN, codexOk, PlanProvider.CLAUDE_PLAN, claudeOk),
                java.util.Set.of(PlanProvider.CHATGPT_PLAN));
        assertEquals(List.of(PlanProvider.CHATGPT_PLAN), notified);
        notified.clear();

        // Removing ChatGPT while changing Claude's state notifies both (removed ChatGPT + changed Claude)
        PlanPrograms.ProgramInfo claudeSignedOut = new PlanPrograms.ProgramInfo(
                List.of("/bin/claude"), "/h/claude", "2.1.355", PlanPrograms.PlanState.SIGNED_OUT);
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, claudeSignedOut));
        assertEquals(List.of(PlanProvider.CHATGPT_PLAN, PlanProvider.CLAUDE_PLAN), notified);
        notified.clear();

        // Sending identical Claude-only again without restart notifies nobody
        programs.replaceAll(Map.of(PlanProvider.CLAUDE_PLAN, claudeSignedOut));
        assertEquals(List.of(), notified);
    }

    @Test
    void everyPlanErrorReasonFormatsProperlyWithoutForbiddenLoginPhrases() {
        for (String lang : new String[]{"zh-CN", "en-US"}) {
            AppLanguageScope.run(lang, () -> {
                for (PlanProvider provider : PlanProvider.values()) {
                    for (PlanErrorReason reason : PlanErrorReason.values()) {
                        PlanErrorException ex = new PlanErrorException(provider, reason);
                        String tagged = ex.taggedMessage();
                        assertTrue(tagged.startsWith("AI_OWN_ACCOUNT:" + provider.id() + ":" + reason.code() + ": "),
                                "Bad prefix: " + tagged);
                        assertNull(ex.getCause());
                        String msg = ex.userMessage();
                        assertFalse(msg.contains("登录"), "Forbidden word in: " + msg);
                        assertFalse(msg.contains("请先"), "Forbidden word in: " + msg);
                        assertFalse(msg.contains("未授权"), "Forbidden word in: " + msg);
                    }
                }
            });
        }

        // Usage limit with reset unix epoch seconds
        PlanErrorException withReset = new PlanErrorException(
                PlanProvider.CLAUDE_PLAN, PlanErrorReason.USAGE_LIMIT, 1798732800L);
        assertTrue(withReset.taggedMessage().startsWith("AI_OWN_ACCOUNT:claude-plan:usage_limit@1798732800: "));
        assertEquals(1798732800L, withReset.resetAtEpochSeconds());

        // Non-positive or non-usage-limit reset is stripped
        PlanErrorException noReset = new PlanErrorException(
                PlanProvider.CHATGPT_PLAN, PlanErrorReason.USAGE_LIMIT, 0L);
        assertTrue(noReset.taggedMessage().startsWith("AI_OWN_ACCOUNT:chatgpt-plan:usage_limit: "));
        assertNull(noReset.resetAtEpochSeconds());
    }
}
