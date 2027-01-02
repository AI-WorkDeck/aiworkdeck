// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.config.AiModelProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiException;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.ai.own.plan.ClaudeProcess;
import com.checkba.service.ai.own.plan.CodexAppServer;
import com.checkba.service.ai.own.plan.PlanConversationManager;
import com.checkba.service.ai.own.plan.PlanMcpEndpoint;
import com.checkba.service.ai.own.plan.PlanMcpRegistry;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.writing.ContractWritingProfile;
import com.checkba.service.writing.WritingContextService;
import com.checkba.service.writing.WritingSuggestionService;
import com.checkba.service.writing.WritingTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Verifies the 4 plan-integration contracts after merging #2723 (orchestrator wiring) into
 * {@code zeweihan/own-ai-plans}:
 * <ol>
 *   <li>Account-bound model gating for subscription plans (signed-in sends, sign-out/removal/re-login blocks old model, recheck keeps it alive);</li>
 *   <li>Unified {@link OfficialImagePermits} card + permit revocation via {@code invalidateProvider} without recheck churn;</li>
 *   <li>{@link OwnAiRouting#accountState()} recognition of plans + quiet autocomplete termination on mid-flight sign-in/sign-out/re-login/switch;</li>
 *   <li>{@link AgentOrchestrator} plan error reporting ({@code usage_limit}, {@code signed_out}, {@code rate_limited}, {@code busy}, {@code not_installed}) with 0 retries, 0 failover switches, and 0 official calls.</li>
 * </ol>
 */
class PlanOrchestratorMergeIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private Path testDir;
    private Path codexHome;
    private Path claudeHome;
    private HttpServer officialServer;
    private final AtomicInteger officialRequests = new AtomicInteger();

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
    void setUp() throws Exception {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("merge-2723-" + UUID.randomUUID());
        codexHome = testDir.resolve("codex-home");
        claudeHome = testDir.resolve("claude-home");
        Files.createDirectories(codexHome);
        Files.createDirectories(claudeHome);

        officialServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        officialServer.setExecutor(Executors.newCachedThreadPool());
        officialServer.createContext("/", exchange -> {
            officialRequests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        officialServer.start();

        accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("fake-ds-key", null)));
        planPrograms = new PlanPrograms();
        codexAppServer = new CodexAppServer(planPrograms);
        claudeProcess = new ClaudeProcess(planPrograms);
        mcpRegistry = new PlanMcpRegistry();
        mcpEndpoint = new PlanMcpEndpoint(mcpRegistry, JSON, Duration.ofSeconds(10));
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
        if (officialServer != null) officialServer.stop(0);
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

    private Path writeScript(String name, String code) throws IOException {
        Path p = testDir.resolve(name);
        Files.writeString(p, code, StandardCharsets.UTF_8);
        return p;
    }

    private Map<PlanProvider, PlanPrograms.ProgramInfo> readyPlans(Path codexScript, Path claudeScript) {
        Map<PlanProvider, PlanPrograms.ProgramInfo> map = new EnumMap<>(PlanProvider.class);
        if (codexScript != null) {
            map.put(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                    List.of(PYTHON3, "-u", codexScript.toString()), codexHome.toString(), "0.177.4", PlanPrograms.PlanState.OK));
        }
        if (claudeScript != null) {
            map.put(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                    List.of(PYTHON3, "-u", claudeScript.toString()), claudeHome.toString(), "2.1.355", PlanPrograms.PlanState.OK));
        }
        return map;
    }

    private static CompletableFuture<Object> callOnce(CancellableStreamingChatModel model, String prompt) {
        CompletableFuture<Object> result = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from(prompt)), List.of(), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { result.complete(response); }
            @Override public void onError(Throwable error) { result.complete(error); }
        });
        return result;
    }

    private static int readCount(Path counterFile) throws IOException {
        if (!Files.exists(counterFile)) return 0;
        return Integer.parseInt(Files.readString(counterFile, StandardCharsets.UTF_8).trim());
    }

    // --- Item 1: AccountBoundChatModel for subscription plans ---

    @Test
    void item1_accountBoundPlanModelSendsWhenSignedInBlocksAfterSignOutRemovalOrReloginAndAllowsRecheck() throws Exception {
        Path codexCount = testDir.resolve("codex-i1.count");
        Path claudeCount = testDir.resolve("claude-i1.count");

        Path codexScript = writeScript("codex_i1.py", """
                import json, sys, pathlib
                counter = pathlib.Path(r"%s")
                def bump():
                    n = int(counter.read_text().strip()) if counter.exists() else 0
                    counter.write_text(str(n + 1))
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "model/list":
                        emit({"id": mid, "result": {"data": [{"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True}], "nextCursor": None}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_i1"}}})
                    elif m == "turn/start":
                        bump()
                        emit({"id": mid, "result": {"turn": {"id": "t_i1", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_i1", "delta": "CODEX_OK"}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_i1", "turn": {"id": "t_i1", "status": "completed"}}})
                """.formatted(codexCount));

        Path claudeScript = writeScript("claude_i1.py", """
                import json, sys, pathlib
                counter = pathlib.Path(r"%s")
                n = int(counter.read_text().strip()) if counter.exists() else 0
                counter.write_text(str(n + 1))
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "CLAUDE_OK"}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """.formatted(claudeCount));

        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            Files.deleteIfExists(codexCount);
            Files.deleteIfExists(claudeCount);
            Path counterFile = (plan == OwnAiProvider.CHATGPT_PLAN) ? codexCount : claudeCount;
            PlanProvider pp = plan.toPlanProvider().orElseThrow();

            planPrograms.replaceAll(readyPlans(codexScript, claudeScript));
            selection.setActive(plan.id());

            CancellableStreamingChatModel boundStreaming = routing.streaming(null, Duration.ofSeconds(10));
            ChatLanguageModel boundBlocking = routing.blocking(null, Duration.ofSeconds(10), 256);

            // 1. Signed in -> sends normally (including oneShot!)
            Object r1 = callOnce(boundStreaming.oneShot(), "ping1").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Response.class, r1, plan.id() + " should succeed while signed in: " + r1);
            int afterFirst = readCount(counterFile);
            assertEquals(1, afterFirst, plan.id());

            // 2. rechecked (clearing usage limit only, unchanged ProgramInfo) -> NOT an account change -> still sends!
            planPrograms.recordUsageLimit(pp, null);
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(), Set.of(pp));
            assertFalse(planPrograms.usageLimitOf(pp).limited());
            Object r2 = callOnce(boundStreaming.oneShot(), "ping2").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Response.class, r2, plan.id() + " must still send after rechecked-only update: " + r2);
            assertEquals(2, readCount(counterFile));

            // 3. Switching active provider to deepseek leaves the already-built model usable for its bound plan
            selection.setActive("deepseek");
            Object r3 = callOnce(boundStreaming.oneShot(), "ping3").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Response.class, r3, plan.id() + " bound model must keep working after active switch: " + r3);
            assertEquals(3, readCount(counterFile));

            // 4. Sign out -> old model sends 0 new requests
            Map<PlanProvider, PlanPrograms.ProgramInfo> signedOut = new EnumMap<>(planPrograms.snapshot());
            PlanPrograms.ProgramInfo cur = signedOut.get(pp);
            signedOut.put(pp, new PlanPrograms.ProgramInfo(cur.command(), cur.home(), cur.version(), PlanPrograms.PlanState.SIGNED_OUT));
            planPrograms.replaceAll(signedOut);

            Object afterSignOut = callOnce(boundStreaming.oneShot(), "should-not-send").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Throwable.class, afterSignOut);
            assertTrue(String.valueOf(afterSignOut).contains("AI_OWN_ACCOUNT:" + plan.id() + ":signed_out"),
                    String.valueOf(afterSignOut));
            assertThrows(RuntimeException.class, () -> boundBlocking.generate(List.of(UserMessage.from("blocked"))));
            assertEquals(3, readCount(counterFile), "Signed-out old model must send 0 new CLI requests");

            // 5. Sign BACK in (new session/account!) -> the OLD model object from BEFORE sign-out must STILL send 0 requests!
            planPrograms.replaceAll(readyPlans(codexScript, claudeScript));
            Object afterSignBackIn = callOnce(boundStreaming.oneShot(), "stale-after-relogin").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Throwable.class, afterSignBackIn,
                    plan.id() + " stale model created before sign-out must NOT send after re-login, got: " + afterSignBackIn);
            assertTrue(String.valueOf(afterSignBackIn).contains("AI_OWN_ACCOUNT:" + plan.id() + ":"),
                    String.valueOf(afterSignBackIn));
            assertEquals(3, readCount(counterFile),
                    plan.id() + " stale model must send 0 requests after sign-out -> sign-back-in");

            // 6. Fresh model created after sign-back-in works; then removing the provider blocks it with 0 requests
            selection.setActive(plan.id());
            CancellableStreamingChatModel freshModel = routing.streaming(null, Duration.ofSeconds(10));
            Object rFresh = callOnce(freshModel.oneShot(), "fresh").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Response.class, rFresh);
            assertEquals(4, readCount(counterFile));

            Map<PlanProvider, PlanPrograms.ProgramInfo> removed = new EnumMap<>(planPrograms.snapshot());
            removed.remove(pp);
            planPrograms.replaceAll(removed);
            Object afterRemove = callOnce(freshModel.oneShot(), "after-remove").get(10, TimeUnit.SECONDS);
            assertInstanceOf(Throwable.class, afterRemove);
            assertTrue(String.valueOf(afterRemove).contains("AI_OWN_ACCOUNT:" + plan.id() + ":not_installed"),
                    String.valueOf(afterRemove));
            assertEquals(4, readCount(counterFile), "Removed plan model must send 0 new requests");
        }
    }

    // --- Item 2: OfficialImagePermits card + permit revocation unified ---

    @Test
    void item2_officialImagePermitsInvalidatesPlanCardsAndPermitsWithoutRecheckChurn() {
        OfficialImagePermits permits = new OfficialImagePermits(
                Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC),
                accounts, selection, planPrograms);

        planPrograms.replaceAll(readyPlans(Path.of("/opt/homebrew/bin/codex"), Path.of("/opt/homebrew/bin/claude")));

        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            PlanProvider pp = plan.toPlanProvider().orElseThrow();
            PlanProvider otherPp = (pp == PlanProvider.CHATGPT_PLAN) ? PlanProvider.CLAUDE_PLAN : PlanProvider.CHATGPT_PLAN;
            String conv = "conv-i2-" + plan.id();
            String otherConv = "conv-i2-other-" + otherPp.id();

            OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                    1L, 10L, conv, plan.id(), "报告", null, "deck", "简约", "zh");
            OfficialImagePermits.Scope otherScope = OfficialImagePermits.Scope.forDeck(
                    1L, 10L, otherConv, otherPp.id(), "另一份", null, "deck", "简约", "zh");

            // 1. Register waiting card + issue permit; rechecked-only MUST keep BOTH card and permit alive!
            String cardKeep = "card-keep-" + plan.id();
            permits.registerCard(cardKeep, 1L, conv, plan.id());
            String permitKeep = permits.issue(scope);
            planPrograms.recordUsageLimit(pp, null);
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(), Set.of(pp));

            AtomicBoolean issuedKeep = new AtomicBoolean(false);
            assertTrue(permits.approveCard(cardKeep, 1L, conv, plan.id(), OfficialImagePermits.Action.DECK, () -> {
                issuedKeep.set(true);
                return permits.issue(scope);
            }), "rechecked-only must NOT invalidate waiting card for " + plan.id());
            assertTrue(issuedKeep.get());
            assertTrue(permits.consume(permitKeep, scope), "rechecked-only must NOT invalidate permit for " + plan.id());
            OfficialImageConfirmation.withdrawReplay(conv);

            // 2. Plan re-login (restart:[pp]) MUST delete BOTH waiting card AND permit for pp ONLY, leaving otherPp intact!
            String cardRevoke = "card-revoke-" + plan.id();
            String otherCard = "card-other-" + otherPp.id();
            permits.registerCard(cardRevoke, 1L, conv, plan.id());
            permits.registerCard(otherCard, 1L, otherConv, otherPp.id());
            String permitRevoke = permits.issue(scope);
            String otherPermit = permits.issue(otherScope);

            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(pp));

            AtomicBoolean supplierCalled = new AtomicBoolean(false);
            assertFalse(permits.approveCard(cardRevoke, 1L, conv, plan.id(), OfficialImagePermits.Action.DECK, () -> {
                supplierCalled.set(true);
                return permits.issue(scope);
            }), "invalidateProvider must delete waiting card for " + plan.id());
            assertFalse(supplierCalled.get(), "Issue supplier must not be called for revoked card");
            assertFalse(permits.consume(permitRevoke, scope), "invalidateProvider must delete permit for " + plan.id());

            // Other plan's card and permit remain intact
            assertTrue(permits.approveCard(otherCard, 1L, otherConv, otherPp.id(), OfficialImagePermits.Action.DECK,
                    () -> permits.issue(otherScope)));
            assertTrue(permits.consume(otherPermit, otherScope));
            OfficialImageConfirmation.withdrawReplay(otherConv);
        }
    }

    // --- Item 3: OwnAiRouting.accountState() + quiet autocomplete abort on plan change ---

    @Test
    void item3_accountStateRecognizesPlansAndStopsAutocompleteQuietlyOnMidFlightChange() throws Exception {
        Path codexScript = writeScript("codex_i3.py", """
                import json, sys, time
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
                        emit({"id": mid, "result": {"thread": {"id": "thr_i3"}}})
                    elif m == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_i3", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_i3", "delta": "{}"}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_i3", "turn": {"id": "t_i3", "status": "completed"}}})
                """);

        // 1. Direct accountState() assertions across sign-in, sign-out, re-login, rechecked-only, and provider switch
        Map<PlanProvider, PlanPrograms.ProgramInfo> signedOutMap = Map.of(
                PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                        List.of(PYTHON3, "-u", codexScript.toString()), codexHome.toString(), "0.177.4", PlanPrograms.PlanState.SIGNED_OUT));
        planPrograms.replaceAll(signedOutMap);
        db.put(OwnAiSelection.KEY_ACTIVE, "chatgpt-plan");
        Object stateSignedOut = routing.accountState();

        // Sign in (SIGNED_OUT -> OK) MUST change accountState()
        planPrograms.replaceAll(readyPlans(codexScript, null));
        Object stateSignedIn = routing.accountState();
        assertNotEquals(stateSignedOut, stateSignedIn, "Plan sign-in (SIGNED_OUT -> OK) must change accountState()");

        // rechecked-only (clearing usage limit with unchanged config) MUST keep accountState() EQUAL
        planPrograms.recordUsageLimit(PlanProvider.CHATGPT_PLAN, null);
        planPrograms.replaceAll(planPrograms.snapshot(), Set.of(), Set.of(PlanProvider.CHATGPT_PLAN));
        assertEquals(stateSignedIn, routing.accountState(), "rechecked-only must NOT change accountState()");

        // Re-login / switch user (restart:["chatgpt-plan"]) MUST change accountState()
        planPrograms.replaceAll(planPrograms.snapshot(), Set.of(PlanProvider.CHATGPT_PLAN));
        Object stateAfterRelogin = routing.accountState();
        assertNotEquals(stateSignedIn, stateAfterRelogin, "Plan re-login (restart) must change accountState()");

        // Sign out (OK -> SIGNED_OUT) MUST change accountState()
        planPrograms.replaceAll(signedOutMap);
        assertNotEquals(stateAfterRelogin, routing.accountState(), "Plan sign-out (OK -> SIGNED_OUT) must change accountState()");

        // 2. Real WritingSuggestionService autocomplete ends quietly when plan signs out / re-logs in mid-request
        planPrograms.replaceAll(readyPlans(codexScript, null));
        selection.setActive("chatgpt-plan");
        selection.setPlanAutocompleteEnabled(true);

        String body = "甲方：北京澄屿设备有限公司\n乙方：杭州禾序商贸有限公司\n合同价款为人民币50万元，乙方应于2026年5月1日前交付全部设备。";
        String before = "乙方应于2026年5月1日前";
        ContractWritingProfile profile = new ContractWritingProfile();
        WritingTypes.Context ctx = new WritingTypes.Context(profile.id(), profile.label(), "正文", before, "", "甲方", "");
        WritingTypes.Source src = new WritingTypes.Source("active-document", 100L, "合同", "v1", "正文", body);
        WritingContextService.Request req = new WritingContextService.Request(100L, "rev-1", body, before, "", "", profile.label(), "正文", profile.id(), List.of());
        WritingContextService.Snapshot snap = new WritingContextService.Snapshot(
                10L, 1L, req, new WritingContextService.Settings("甲方", "", List.of()), ctx, profile, List.of(src),
                List.of(new WritingTypes.Fact("f1", "CLAUSE", "交付义务", "交付全部设备", "乙方", "CONTRACT_TERM",
                        "active-document", "乙方应于2026年5月1日前交付全部设备")),
                List.of());
        WritingContextService contexts = mock(WritingContextService.class);
        when(contexts.capture(eq(1L), eq(10L), any())).thenReturn(snap);

        ChatModelFactory factory = mock(ChatModelFactory.class);
        TokenUsageService usage = mock(TokenUsageService.class);

        // Spy routing so that right as generation finishes its candidate, the plan signs out mid-flight!
        OwnAiRouting routingSpy = spy(routing);
        AtomicInteger actualSendCalls = new AtomicInteger();
        String genJson = JSON.writeValueAsString(Map.of(
                "abstain", false,
                "usefulness", "completes_current_thought",
                "evidence", "direct_support",
                "suggestions", List.of(Map.of(
                        "text", "交付全部设备。",
                        "kind", "sentence",
                        "factIds", List.of("F1"),
                        "sourceIds", List.of("active-document"),
                        "explanation", "合同载明交付义务"))));
        doAnswer(inv -> new CancellableStreamingChatModel() {
            @Override public String modelName() { return inv.getArgument(0); }
            @Override public Runnable generateWithCanceller(List<ChatMessage> m, List<ToolSpecification> t, StreamingResponseHandler<AiMessage> h) { return () -> {}; }
            @Override public Runnable generateForBlocking(List<ChatMessage> m, List<ToolSpecification> t, Integer maxTokens, StreamingResponseHandler<AiMessage> h) {
                actualSendCalls.incrementAndGet();
                // Simulate plan signing out mid-autocomplete!
                planPrograms.replaceAll(signedOutMap);
                h.onComplete(Response.from(AiMessage.from(genJson)));
                return () -> {};
            }
            @Override public Runnable consultRound(List<ChatMessage> m, List<ToolSpecification> t, String tc, StreamingResponseHandler<AiMessage> h) { return () -> {}; }
            @Override public CancellableStreamingChatModel oneShot() { return this; }
            @Override public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) {}
        }).when(routingSpy).streaming(any(), any(Duration.class));

        WritingSuggestionService writingService = new WritingSuggestionService(contexts, factory, usage, JSON, routingSpy);
        try {
            WritingSuggestionService.View view = writingService.start(1L, 10L,
                    new WritingSuggestionService.Input("autocomplete", snap.request()));
            assertEquals("EMPTY", view.status(), "Mid-flight plan sign-out must end autocomplete quietly");
            assertTrue(view.advice().isEmpty());
            assertEquals("", view.error(), "Mid-flight plan sign-out must not surface an error banner");
            assertEquals(1, actualSendCalls.get(), "Must NOT proceed to reviewer calls after plan signed out mid-flight");
            verifyNoInteractions(factory, usage);
        } finally {
            writingService.close();
        }
    }

    // --- Item 4: AgentOrchestrator chat turn errors on ChatGPT and Claude plans ---

    @Test
    void item4_orchestratorReportsPlanErrorsWithoutRetryModelSwitchOrOfficialFallback() throws Exception {
        long futureReset = Instant.now().getEpochSecond() + 5 * 3600;
        Path codexCount = testDir.resolve("codex-i4.count");
        Path claudeCount = testDir.resolve("claude-i4.count");

        Path codexFailScript = writeScript("codex_i4.py", """
                import json, sys, pathlib
                counter = pathlib.Path(r"%s")
                def bump():
                    n = int(counter.read_text().strip()) if counter.exists() else 0
                    counter.write_text(str(n + 1))
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "model/list":
                        emit({"id": mid, "result": {"data": [{"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True}], "nextCursor": None}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_i4"}}})
                    elif m == "turn/start":
                        bump()
                        case = msg["params"]["input"][0]["text"].strip()
                        emit({"id": mid, "result": {"turn": {"id": "t_i4", "status": "inProgress"}}})
                        if case == "usage_limit":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 100, "resetsAt": %d},
                                "secondary": {"usedPercent": 10, "resetsAt": %d}
                            }}})
                            err_info = "usageLimitExceeded"
                        elif case == "signed_out":
                            err_info = "unauthorized"
                        elif case == "rate_limited":
                            err_info = "rateLimitExceeded"
                        else:
                            err_info = "serverOverloaded"
                        emit({"method": "turn/completed", "params": {
                            "threadId": "thr_i4",
                            "turn": {"id": "t_i4", "status": "failed",
                                     "error": {"message": "raw fail", "codexErrorInfo": err_info}}
                        }})
                """.formatted(codexCount, futureReset, futureReset + 86400));

        Path claudeFailScript = writeScript("claude_i4.py", """
                import json, sys, pathlib
                counter = pathlib.Path(r"%s")
                n = int(counter.read_text().strip()) if counter.exists() else 0
                counter.write_text(str(n + 1))
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                if "usage_limit" in line:
                    emit({"type": "rate_limit_event", "rate_limit_info": {"status": "rejected", "resetsAt": %d}})
                    emit({"type": "result", "is_error": True, "api_error_status": 429, "result": "API Error: 429 limit"})
                elif "signed_out" in line:
                    emit({"type": "assistant", "error": "authentication_failed", "message": {"content": []}})
                    emit({"type": "result", "is_error": True, "result": "Not logged in"})
                elif "rate_limited" in line:
                    emit({"type": "result", "is_error": True, "api_error_status": 429, "result": "API Error: 429 rate limit"})
                else:
                    emit({"type": "result", "is_error": True, "api_error_status": 529, "result": "overloaded_error"})
                """.formatted(claudeCount, futureReset));

        planPrograms.replaceAll(readyPlans(codexFailScript, claudeFailScript));

        String officialUrl = "http://127.0.0.1:" + officialServer.getAddress().getPort();
        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("fake-official");
        properties.getOpenRouter().setBaseUrl(officialUrl);
        SystemSettingService factorySettings = mock(SystemSettingService.class);
        when(factorySettings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(factorySettings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        PlatformAiChannel platform = mock(PlatformAiChannel.class);
        when(platform.apiKey()).thenReturn("fake-official");
        when(platform.baseUrl(anyString())).thenReturn(officialUrl);
        when(platform.connection()).thenReturn(new PlatformAiKeyService.Resolved("fake-official", "f", null, "openrouter", officialUrl, null));

        ChatModelFactory factory = new ChatModelFactory(
                properties, factorySettings, platform, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class),
                new AuxModelResolver(factorySettings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        factory.setOwnAiRoutingForTest(routing);

        List<String> events = new CopyOnWriteArrayList<>();
        List<String> payloads = new CopyOnWriteArrayList<>();
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            events.add(inv.getArgument(1));
            payloads.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        when(messages.countByConversationId(any())).thenReturn(2L);
        when(messages.listByConversationId(any())).thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messages.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"),
                        UserMessage.from((String) inv.getArgument(2)))));

        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.declaredReadToolNames()).thenReturn(Set.of());
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(java.util.Optional.empty());

        AiFailoverProperties failover = new AiFailoverProperties();
        failover.setEnabled(true);
        failover.setModels(List.of("qwen/qwen3.7-flash", "moonshotai/kimi-k3"));
        AiContextProperties context = new AiContextProperties();

        AgentOrchestrator orchestrator = new AgentOrchestrator(
                factory, messages, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skills, mock(XmlToolCallParser.class), mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), failover,
                new RunLoopCompactor(context, new ContextCompressor(null, null, context)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new OfficePassStateStore());

        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            selection.setActive(plan.id());
            Path counterFile = (plan == OwnAiProvider.CHATGPT_PLAN) ? codexCount : claudeCount;

            for (String scenario : List.of("usage_limit", "signed_out", "rate_limited", "busy")) {
                Files.deleteIfExists(counterFile);
                events.clear();
                payloads.clear();
                String convId = "conv-i4-" + plan.id() + "-" + scenario;

                AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
                req.setProjectId(1L);
                req.setConversationId(convId);
                req.setMessage(scenario);
                req.setModel("auto");
                req.setMode("AGENT");
                orchestrator.handleUserMessage(req, 7L);

                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (orchestrator.activeRunId(convId) != null && System.nanoTime() < until) {
                    Thread.sleep(20);
                }
                assertNull(orchestrator.activeRunId(convId), "Run must terminate on " + plan.id() + "/" + scenario);

                int errIdx = events.indexOf("error");
                assertTrue(errIdx >= 0, "Must emit error SSE for " + plan.id() + "/" + scenario + ": " + events);
                String errPayload = payloads.get(errIdx);
                String expectedPrefix = "usage_limit".equals(scenario)
                        ? "Stream Error: AI_OWN_ACCOUNT:" + plan.id() + ":usage_limit@" + futureReset + ": "
                        : "Stream Error: AI_OWN_ACCOUNT:" + plan.id() + ":" + scenario + ": ";
                assertTrue(errPayload.startsWith(expectedPrefix),
                        "Expected prefix [" + expectedPrefix + "] but got [" + errPayload + "]");
                assertFalse(errPayload.contains("no_credits"), "Plan quota must never emit official no_credits");
                assertEquals(1, events.stream().filter("error"::equals).count());
                assertEquals(1, readCount(counterFile),
                        "Plan " + plan.id() + "/" + scenario + " must NEVER retry or failover to another model");
                assertEquals(0, officialRequests.get(), "Official AI must receive 0 requests");
            }
        }
    }
}
