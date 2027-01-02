// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.LlmErrorClassifier;
import com.checkba.service.ai.own.plan.ClaudeProcess;
import com.checkba.service.ai.own.plan.CodexAppServer;
import com.checkba.service.ai.own.plan.PlanChatModel;
import com.checkba.service.ai.own.plan.PlanConversationManager;
import com.checkba.service.ai.own.plan.PlanErrorException;
import com.checkba.service.ai.own.plan.PlanErrorReason;
import com.checkba.service.ai.own.plan.PlanMcpEndpoint;
import com.checkba.service.ai.own.plan.PlanMcpRegistry;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class OwnAiPlanRoutingAndSelectionTest {

    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private Path testDir;
    private Path codexHome;
    private Path claudeHome;
    private OwnAiAccounts accounts;
    private PlanPrograms planPrograms;
    private CodexAppServer codexAppServer;
    private ClaudeProcess claudeProcess;
    private PlanMcpRegistry mcpRegistry;
    private PlanMcpEndpoint mcpEndpoint;
    private PlanConversationManager conversationManager;
    private Map<String, String> db;
    private OwnAiSelection selection;
    private OwnAiRouting routing;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("plan-routing-" + UUID.randomUUID());
        codexHome = testDir.resolve("codex-home");
        claudeHome = testDir.resolve("claude-home");
        Files.createDirectories(codexHome);
        Files.createDirectories(claudeHome);

        accounts = new OwnAiAccounts();
        planPrograms = new PlanPrograms();
        codexAppServer = new CodexAppServer(planPrograms);
        claudeProcess = new ClaudeProcess(planPrograms);
        mcpRegistry = new PlanMcpRegistry();
        mcpEndpoint = new PlanMcpEndpoint(mcpRegistry, new ObjectMapper(), Duration.ofSeconds(10));
        conversationManager = new PlanConversationManager(
                planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint);

        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(settings).set(anyString(), anyString());

        selection = new OwnAiSelection(accounts, settings, true, planPrograms, codexAppServer);
        routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(10),
                planPrograms, conversationManager);
    }

    @AfterEach
    void tearDown() {
        if (conversationManager != null) conversationManager.releaseAll();
        if (codexAppServer != null) codexAppServer.shutdown();
        if (claudeProcess != null) claudeProcess.stopAll();
        deleteRecursively(testDir);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var s = Files.walk(dir)) {
            s.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
        }
    }

    @Test
    void planSelectionReturnsAllFourNewReasonsAndNeverAutoSwitches() {
        // Before desktop hand-over -> not_ready
        assertEquals(OwnAiSelection.REASON_NOT_READY,
                assertThrows(OwnAiSelection.SelectionException.class,
                        () -> selection.setActive("chatgpt-plan")).reason());

        for (Map.Entry<PlanPrograms.PlanState, String> tc : Map.of(
                PlanPrograms.PlanState.NOT_INSTALLED, OwnAiSelection.REASON_NOT_INSTALLED,
                PlanPrograms.PlanState.OUTDATED, OwnAiSelection.REASON_OUTDATED,
                PlanPrograms.PlanState.BROKEN, OwnAiSelection.REASON_BROKEN,
                PlanPrograms.PlanState.SIGNED_OUT, OwnAiSelection.REASON_SIGNED_OUT
        ).entrySet()) {
            planPrograms.replaceAll(Map.of(
                    PlanProvider.CLAUDE_PLAN,
                    new PlanPrograms.ProgramInfo(List.of("/bin/claude"), claudeHome.toString(), "2.1.355", tc.getKey())
            ));
            // Hand-over never auto-activates
            assertNull(selection.snapshot().active());
            assertEquals(tc.getValue(),
                    assertThrows(OwnAiSelection.SelectionException.class,
                            () -> selection.setActive("claude-plan")).reason());
        }

        // Ready state allows explicit activation; snapshot exposes all 7 providers and default plan autocomplete off
        planPrograms.replaceAll(Map.of(
                PlanProvider.CLAUDE_PLAN,
                new PlanPrograms.ProgramInfo(List.of("/bin/claude"), claudeHome.toString(), "2.1.355", PlanPrograms.PlanState.OK)
        ));
        assertNull(selection.snapshot().active());
        OwnAiSelection.Snapshot activated = selection.setActive("claude-plan");
        assertEquals("claude-plan", activated.active());
        assertEquals(7, activated.accounts().size());
        assertFalse(activated.planAutocompleteEnabled());
        assertTrue(routing.active());
        assertTrue(routing.isActivePlan());
        assertTrue(routing.isPlanAutocompleteBlocked());
        assertTrue(routing.automaticReviewModels().isEmpty());

        // Enabling plan autocomplete unlocks dual review on Claude plan
        OwnAiSelection.Snapshot enabledAuto = selection.setPlanAutocompleteEnabled(true);
        assertTrue(enabledAuto.planAutocompleteEnabled());
        assertFalse(routing.isPlanAutocompleteBlocked());
        assertEquals(List.of("claude-opus-5-6", "claude-haiku-5-5"), routing.automaticReviewModels());
    }

    @Test
    void planFailuresAlwaysThrowOwnAiExceptionAndNeverFallBackToOfficial() {
        db.put(OwnAiSelection.KEY_ACTIVE, "chatgpt-plan");
        assertTrue(routing.active());

        // Not ready before hand-over
        OwnAiException notReady = assertThrows(OwnAiException.class, () -> routing.streaming(null));
        assertEquals(OwnAiProvider.CHATGPT_PLAN, notReady.provider());
        assertEquals(OwnAiException.Reason.NOT_READY, notReady.reason());
        assertThrows(OwnAiException.class, () -> routing.blocking(null));

        // Signed out / outdated / broken / not_installed all throw explicit OwnAiException
        for (Map.Entry<PlanPrograms.PlanState, OwnAiException.Reason> tc : Map.of(
                PlanPrograms.PlanState.SIGNED_OUT, OwnAiException.Reason.SIGNED_OUT,
                PlanPrograms.PlanState.OUTDATED, OwnAiException.Reason.OUTDATED,
                PlanPrograms.PlanState.BROKEN, OwnAiException.Reason.BROKEN,
                PlanPrograms.PlanState.NOT_INSTALLED, OwnAiException.Reason.NOT_INSTALLED
        ).entrySet()) {
            planPrograms.replaceAll(Map.of(
                    PlanProvider.CHATGPT_PLAN,
                    new PlanPrograms.ProgramInfo(List.of("/bin/codex"), codexHome.toString(), "0.177.4", tc.getKey())
            ));
            OwnAiException ex = assertThrows(OwnAiException.class, () -> routing.streaming("gpt-6.2-sol"));
            assertEquals(OwnAiProvider.CHATGPT_PLAN, ex.provider());
            assertEquals(tc.getValue(), ex.reason());
            assertTrue(ex.taggedMessage().startsWith("AI_OWN_ACCOUNT:chatgpt-plan:" + tc.getValue().code() + ": "));
        }
    }

    @Test
    void routesChatGptAndClaudePlansForStreamingAndSmallBlockingRequestsWithDynamicCodexModels() throws Exception {
        Path codexScript = testDir.resolve("fake_codex_routing.py");
        Files.writeString(codexScript, """
                import json, sys
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "model/list":
                        emit({"id": mid, "result": {"data": [
                            {"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True},
                            {"model": "gpt-6-luna", "displayName": "GPT-6 Luna"}
                        ], "nextCursor": None}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_r1"}}})
                    elif m == "turn/start":
                        chosen = msg["params"].get("model", "")
                        emit({"id": mid, "result": {"turn": {"id": "t_r1", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_r1", "delta": "CODEX:" + chosen}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_r1", "turn": {"id": "t_r1", "status": "completed"}}})
                """, StandardCharsets.UTF_8);

        Path claudeScript = testDir.resolve("fake_claude_routing.py");
        Files.writeString(claudeScript, """
                import json, sys
                args = sys.argv[1:]
                chosen = args[args.index("--model") + 1]
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "CLAUDE:" + chosen}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """, StandardCharsets.UTF_8);

        planPrograms.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN,
                new PlanPrograms.ProgramInfo(List.of(PYTHON3, "-u", codexScript.toString()), codexHome.toString(), "0.177.4", PlanPrograms.PlanState.OK),
                PlanProvider.CLAUDE_PLAN,
                new PlanPrograms.ProgramInfo(List.of(PYTHON3, "-u", claudeScript.toString()), claudeHome.toString(), "2.1.355", PlanPrograms.PlanState.OK)
        ));

        // 1. ChatGPT plan: model/list populates default + gpt-6-luna aux; foreign model falls back to default; blocking aux uses gpt-6-luna
        selection.setActive("chatgpt-plan");
        OwnAiSelection.Snapshot snap = selection.snapshot();
        assertEquals("gpt-6.2-sol", snap.accounts().get("chatgpt-plan").model());
        assertEquals("gpt-6-luna", snap.accounts().get("chatgpt-plan").auxModel());
        assertEquals(2, snap.accounts().get("chatgpt-plan").models().size());
        assertEquals("gpt-6.2-sol", routing.modelFor("deepseek-v4-pro"));
        assertEquals("gpt-6-luna", routing.auxModel());
        assertInstanceOf(PlanChatModel.class, ((AccountBoundChatModel) routing.streaming(null)).delegate());

        Response<AiMessage> smallCodex = routing.blocking(routing.auxModel(), Duration.ofSeconds(10), 256)
                .generate(List.of(UserMessage.from("Title this chat")));
        assertEquals("CODEX:gpt-6-luna", smallCodex.content().text());

        // 2. Claude plan: blocking aux uses claude-haiku-5-5; foreign model falls back to claude-opus-5-6
        selection.setActive("claude-plan");
        assertEquals("claude-opus-5-6", routing.modelFor("gpt-6.2-sol"));
        assertEquals("claude-haiku-5-5", routing.auxModel());
        assertInstanceOf(PlanChatModel.class, ((AccountBoundChatModel) routing.streaming(null)).delegate());

        Response<AiMessage> smallClaude = routing.blocking(routing.auxModel(), Duration.ofSeconds(10), 256)
                .generate(List.of(UserMessage.from("Summarize")));
        assertEquals("CLAUDE:claude-haiku-5-5", smallClaude.content().text());
    }

    @Test
    void llmErrorClassifierRecognizesPlanErrorsWithoutStackingOfficialTags() {
        PlanErrorException quota = new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.USAGE_LIMIT, 1798732800L);
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(quota));
        String tagged = LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, quota);
        assertTrue(tagged.startsWith("AI_OWN_ACCOUNT:claude-plan:usage_limit@1798732800: "));
        assertFalse(tagged.contains("AI_QUOTA_EXHAUSTED"));

        PlanErrorException signedOut = new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.SIGNED_OUT);
        assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(signedOut));
        assertTrue(LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.Kind.FATAL, signedOut)
                .startsWith("AI_OWN_ACCOUNT:chatgpt-plan:signed_out: "));
    }
}
