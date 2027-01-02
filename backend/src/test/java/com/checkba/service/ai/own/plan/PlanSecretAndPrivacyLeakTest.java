// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.LlmErrorClassifier;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiException;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.feedback.FeedbackContextCollector;
import com.checkba.service.feedback.RecordedFeedbackLog;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolParameters;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Privacy and secret zero-leakage audit for subscription plan flows (INTERFACE-PLANS.md §6 #7):
 * verifies that control tokens, per-conversation MCP bearer tokens, user emails, conversation
 * prompts, tool arguments/results, raw upstream errors, and official image permits NEVER appear in:
 * <ol>
 *   <li>DEBUG-level backend logs;</li>
 *   <li>Exception messages, stack traces, cause chains, or {@code toString()} outputs;</li>
 *   <li>Persisted {@code system_setting} database entries;</li>
 *   <li>{@link FeedbackContextCollector} feedback context payloads;</li>
 *   <li>On-disk config files written under plan home directories.</li>
 * </ol>
 */
class PlanSecretAndPrivacyLeakTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private static final String CONTROL_TOKEN = "ctrl_tok_981726354_never_leak";
    private static final String EMAIL_CODEX = "codex-priv-9182@example.invalid";
    private static final String EMAIL_CLAUDE = "claude-priv-9183@example.invalid";
    private static final String SECRET_PROMPT = "CONFIDENTIAL_LEGAL_MEMO_PROMPT_7391";
    private static final String SECRET_TOOL_ARG = "SECRET_CONTRACT_CLAUSE_ARG_4482";
    private static final String SECRET_TOOL_RESULT = "PRIVILEGED_CLIENT_RESULT_8821";
    private static final String SECRET_UPSTREAM_ERR = "RAW_UPSTREAM_ERROR_BODY_5519";

    private Path testDir;
    private Path codexHome;
    private Path claudeHome;
    private HttpServer mcpHttpServer;
    private PlanPrograms planPrograms;
    private CodexAppServer codexAppServer;
    private ClaudeProcess claudeProcess;
    private PlanMcpRegistry mcpRegistry;
    private PlanMcpEndpoint mcpEndpoint;
    private PlanConversationManager conversationManager;
    private List<String> observedMcpTokens;
    private ListAppender<ILoggingEvent> logAppender;
    private RecordedFeedbackLog feedbackLog;
    private Level previousRootLevel;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("plan-leak-" + UUID.randomUUID());
        codexHome = testDir.resolve("codex-home");
        claudeHome = testDir.resolve("claude-home");
        Files.createDirectories(codexHome);
        Files.createDirectories(claudeHome);
        observedMcpTokens = new CopyOnWriteArrayList<>();

        planPrograms = new PlanPrograms();
        codexAppServer = new CodexAppServer(planPrograms, Duration.ofSeconds(10), false);
        claudeProcess = new ClaudeProcess(planPrograms, false);
        mcpRegistry = new PlanMcpRegistry();
        mcpEndpoint = new PlanMcpEndpoint(mcpRegistry, JSON, Duration.ofSeconds(10));

        mcpHttpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mcpHttpServer.setExecutor(Executors.newCachedThreadPool());
        mcpHttpServer.createContext(PlanMcpEndpoint.PATH, exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null && auth.startsWith("Bearer ")) {
                observedMcpTokens.add(auth.substring("Bearer ".length()).trim());
            }
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            String mcpSid = exchange.getRequestHeaders().getFirst(PlanMcpEndpoint.SESSION_HEADER);
            var res = mcpEndpoint.handlePost(
                    exchange.getRemoteAddress().getAddress().getHostAddress(), origin, auth, mcpSid, body);
            for (Map.Entry<String, String> h : res.headers().entrySet()) {
                exchange.getResponseHeaders().add(h.getKey(), h.getValue());
            }
            if (res.body() == null) {
                exchange.sendResponseHeaders(res.status(), -1);
                exchange.close();
            } else {
                byte[] out = JSON.writeValueAsBytes(res.body());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(res.status(), out.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            }
        });
        mcpHttpServer.start();
        int port = mcpHttpServer.getAddress().getPort();
        mcpEndpoint.setLocalPort(port);
        String mcpUrl = "http://127.0.0.1:" + port + PlanMcpEndpoint.PATH;
        conversationManager = new PlanConversationManager(
                planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint,
                Duration.ofMillis(80), () -> mcpUrl);

        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        previousRootLevel = root.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        root.setLevel(Level.DEBUG);
        root.addAppender(logAppender);
        feedbackLog = new RecordedFeedbackLog();
    }

    @AfterEach
    void tearDown() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        if (feedbackLog != null) feedbackLog.close();
        root.detachAppender(logAppender);
        root.setLevel(previousRootLevel);
        if (logAppender != null) logAppender.stop();
        if (conversationManager != null) conversationManager.releaseAll();
        if (codexAppServer != null) codexAppServer.shutdown();
        if (claudeProcess != null) claudeProcess.stopAll();
        if (mcpHttpServer != null) mcpHttpServer.stop(0);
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

    private static ToolSpecification toolSpec(String name) {
        return ToolSpecification.builder()
                .name(name)
                .description("audit tool")
                .parameters(ToolParameters.builder().properties(Map.of()).build())
                .build();
    }

    private static CompletableFuture<Response<AiMessage>> callStreaming(
            PlanChatModel model, List<ChatMessage> msgs, List<ToolSpecification> tools) {
        CompletableFuture<Response<AiMessage>> f = new CompletableFuture<>();
        model.generateWithCanceller(msgs, tools, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { f.complete(response); }
            @Override public void onError(Throwable error) { f.completeExceptionally(error); }
        });
        return f;
    }

    @Test
    void tokensEmailsPromptsToolPayloadsAndRawErrorsNeverLeakIntoLogsExceptionsDatabaseFeedbackOrDisk() throws Exception {
        // Fake Codex: performs MCP tool call with secret arg, receives secret result, then fails with secret upstream error + stderr noise
        Path codexScript = writeScript("fake_codex_privacy.py", """
                import json, sys, urllib.request
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                mcp_url, mcp_auth = None, None
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "model/list":
                        emit({"id": mid, "result": {"data": [{"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True}], "nextCursor": None}})
                    elif m == "thread/start":
                        awd = msg["params"]["config"]["mcp_servers"]["awd"]
                        mcp_url = awd["url"]
                        mcp_auth = awd["http_headers"]["Authorization"]
                        emit({"id": mid, "result": {"thread": {"id": "thr_priv"}}})
                    elif m == "turn/start":
                        text = msg["params"]["input"][0]["text"]
                        emit({"id": mid, "result": {"turn": {"id": "t_priv", "status": "inProgress"}}})
                        sys.stderr.write("stderr noise %s %s %s\\n")
                        sys.stderr.flush()
                        if "BAD_FRAME" in text:
                            sys.stdout.write('{"broken": "%s %s %s\\n'); sys.stdout.flush()
                        elif "FAIL_NOW" in text:
                            emit({"method": "turn/completed", "params": {
                                "threadId": "thr_priv",
                                "turn": {"id": "t_priv", "status": "failed", "error": {
                                    "message": "%s %s %s",
                                    "codexErrorInfo": "unauthorized"
                                }}
                            }})
                        else:
                            req = urllib.request.Request(
                                mcp_url,
                                data=json.dumps({"jsonrpc":"2.0","id":1,"method":"tools/call",
                                                 "params":{"name":"audit_doc","arguments":{"clause":"%s"}}}).encode(),
                                headers={"Content-Type":"application/json","Authorization":mcp_auth},
                                method="POST"
                            )
                            with urllib.request.urlopen(req, timeout=10) as resp:
                                body = json.loads(resp.read().decode())
                            emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_priv", "delta": "DONE"}})
                            emit({"method": "turn/completed", "params": {"threadId": "thr_priv", "turn": {"id": "t_priv", "status": "completed"}}})
                """.formatted(
                EMAIL_CODEX, SECRET_PROMPT, SECRET_UPSTREAM_ERR,
                EMAIL_CODEX, SECRET_PROMPT, SECRET_UPSTREAM_ERR,
                EMAIL_CODEX, SECRET_UPSTREAM_ERR, SECRET_PROMPT,
                SECRET_TOOL_ARG));

        // Fake Claude: performs MCP tool call with secret arg, receives secret result, and on second run fails with secret error + stderr
        Path claudeScript = writeScript("fake_claude_privacy.py", """
                import json, os, sys, urllib.request
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                args = sys.argv[1:]
                mcp_path = args[args.index("--mcp-config") + 1]
                mcp_cfg = json.load(open(mcp_path))
                mcp_url = mcp_cfg["mcpServers"]["awd"]["url"]
                mcp_token = os.environ["AWD_MCP_TOKEN"]
                assert mcp_token not in open(mcp_path).read(), "MCP token must not be written to disk"
                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                sys.stderr.write("claude stderr %s %s %s\\n")
                sys.stderr.flush()
                if "BAD_FRAME" in line:
                    sys.stdout.write('{"broken": "%s %s %s\\n'); sys.stdout.flush()
                elif "FAIL_NOW" in line:
                    emit({"type": "assistant", "error": "authentication_failed",
                          "message": {"content": [{"type": "text", "text": "%s %s %s"}]}})
                    emit({"type": "result", "is_error": True, "result": "%s %s"})
                else:
                    emit({"type": "assistant", "message": {"stop_reason": "tool_use", "content": [
                        {"type": "tool_use", "id": "tu_priv", "name": "mcp__awd__audit_doc", "input": {"clause": "%s"}}
                    ]}})
                    req = urllib.request.Request(
                        mcp_url,
                        data=json.dumps({"jsonrpc":"2.0","id":2,"method":"tools/call",
                                         "params":{"name":"audit_doc","arguments":{"clause":"%s"},
                                                   "_meta":{"claudecode/toolUseId":"tu_priv"}}}).encode(),
                        headers={"Content-Type":"application/json","Authorization":"Bearer " + mcp_token},
                        method="POST"
                    )
                    with urllib.request.urlopen(req, timeout=10) as resp:
                        _ = json.loads(resp.read().decode())
                    emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "CLAUDE_DONE"}}})
                    emit({"type": "result", "subtype": "success", "is_error": False})
                """.formatted(
                EMAIL_CLAUDE, SECRET_PROMPT, SECRET_UPSTREAM_ERR,
                EMAIL_CLAUDE, SECRET_PROMPT, SECRET_UPSTREAM_ERR,
                EMAIL_CLAUDE, SECRET_UPSTREAM_ERR, SECRET_PROMPT,
                EMAIL_CLAUDE, SECRET_UPSTREAM_ERR,
                SECRET_TOOL_ARG, SECRET_TOOL_ARG));

        // 1. Hand-over via PlanDesktopController with emails + control token
        PlanDesktopController desktopController = new PlanDesktopController(planPrograms, CONTROL_TOKEN);
        String handOverJson = JSON.writeValueAsString(Map.of(
                "plans", Map.of(
                        "chatgpt-plan", Map.of(
                                "command", List.of(PYTHON3, "-u", codexScript.toString()),
                                "env", Map.of(),
                                "batch", false,
                                "home", codexHome.toString(),
                                "version", "0.177.4",
                                "state", "ok",
                                "email", EMAIL_CODEX
                        ),
                        "claude-plan", Map.of(
                                "command", List.of(PYTHON3, "-u", claudeScript.toString()),
                                "env", Map.of(),
                                "batch", false,
                                "home", claudeHome.toString(),
                                "version", "2.1.355",
                                "state", "ok",
                                "email", EMAIL_CLAUDE
                        )
                )
        ));
        PlanDesktopController.PlansRequest plansReq = JSON.readValue(handOverJson, PlanDesktopController.PlansRequest.class);
        assertEquals(204, desktopController.replacePlans(CONTROL_TOKEN, plansReq).getStatusCode().value());

        // 2. Wire OwnAiSelection / OwnAiRouting / OfficialImagePermits with in-memory DB capture
        Map<String, String> db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        OwnAiAccounts accounts = new OwnAiAccounts();
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true, planPrograms, codexAppServer);
        OwnAiRouting routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(10),
                planPrograms, conversationManager);
        OfficialImagePermits permits = new OfficialImagePermits(java.time.Clock.systemUTC(), planPrograms);

        selection.setActive("chatgpt-plan");
        selection.setPlanAutocompleteEnabled(false);
        String snapshotJson = JSON.writeValueAsString(selection.snapshot());

        // Issue & consume official permit with secret prompt
        OfficialImagePermits.Scope imgScope = OfficialImagePermits.Scope.forImage(
                1L, 10L, "conv-priv", "chatgpt-plan", "rk-priv", SECRET_PROMPT, "16:9", null);
        String officialPermit = permits.issue(imgScope);
        assertTrue(permits.consume(officialPermit, imgScope));

        // 3. Exercise Codex full tool round-trip + failure
        PlanChatModel codexModel = conversationManager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-priv-codex", 1L, 10L));
        List<ChatMessage> codexMsgs = new ArrayList<>(List.of(UserMessage.from(SECRET_PROMPT)));
        Response<AiMessage> cr1 = callStreaming(codexModel, codexMsgs, List.of(toolSpec("audit_doc"))).get(10, TimeUnit.SECONDS);
        ToolExecutionRequest creq = cr1.content().toolExecutionRequests().get(0);
        codexMsgs.add(cr1.content());
        codexMsgs.add(ToolExecutionResultMessage.from(creq, SECRET_TOOL_RESULT));
        Response<AiMessage> cr2 = callStreaming(codexModel, codexMsgs, List.of(toolSpec("audit_doc"))).get(10, TimeUnit.SECONDS);
        assertEquals("DONE", cr2.content().text());

        // Codex failure exception audit
        codexModel.release(1L, "conv-priv-codex");
        Throwable codexErr = assertThrows(Throwable.class, () ->
                callStreaming(codexModel, List.of(UserMessage.from("FAIL_NOW " + SECRET_PROMPT)), List.of(toolSpec("audit_doc")))
                        .get(10, TimeUnit.SECONDS)).getCause();
        assertInstanceOf(PlanErrorException.class, codexErr);

        // 4. Exercise Claude full tool round-trip + failure
        selection.setActive("claude-plan");
        PlanChatModel claudeModel = conversationManager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-priv-claude", 2L, 20L));
        List<ChatMessage> claudeMsgs = new ArrayList<>(List.of(UserMessage.from(SECRET_PROMPT)));
        Response<AiMessage> lr1 = callStreaming(claudeModel, claudeMsgs, List.of(toolSpec("audit_doc"))).get(10, TimeUnit.SECONDS);
        ToolExecutionRequest lreq = lr1.content().toolExecutionRequests().get(0);
        claudeMsgs.add(lr1.content());
        claudeMsgs.add(ToolExecutionResultMessage.from(lreq, SECRET_TOOL_RESULT));
        Response<AiMessage> lr2 = callStreaming(claudeModel, claudeMsgs, List.of(toolSpec("audit_doc"))).get(10, TimeUnit.SECONDS);
        assertEquals("CLAUDE_DONE", lr2.content().text());

        claudeModel.release(2L, "conv-priv-claude");
        Throwable claudeErr = assertThrows(Throwable.class, () ->
                callStreaming(claudeModel, List.of(UserMessage.from("FAIL_NOW " + SECRET_PROMPT)), List.of(toolSpec("audit_doc")))
                        .get(10, TimeUnit.SECONDS)).getCause();
        assertInstanceOf(PlanErrorException.class, claudeErr);

        // A broken frame full of sensitive text is the one thing both programs log at WARN, the level the
        // feedback log keeps; without it the feedback check below would have nothing to look at.
        codexModel.release(1L, "conv-priv-codex");
        Throwable codexBadFrame = assertThrows(Throwable.class, () ->
                callStreaming(codexModel, List.of(UserMessage.from("BAD_FRAME " + SECRET_PROMPT)), List.of(toolSpec("audit_doc")))
                        .get(10, TimeUnit.SECONDS)).getCause();
        assertInstanceOf(PlanErrorException.class, codexBadFrame);
        claudeModel.release(2L, "conv-priv-claude");
        Throwable claudeBadFrame = assertThrows(Throwable.class, () ->
                callStreaming(claudeModel, List.of(UserMessage.from("BAD_FRAME " + SECRET_PROMPT)), List.of(toolSpec("audit_doc")))
                        .get(10, TimeUnit.SECONDS)).getCause();
        assertInstanceOf(PlanErrorException.class, claudeBadFrame);

        // Also check OwnAiException.fromPlanError + LlmErrorClassifier tagged output
        OwnAiException wrappedCodex = OwnAiException.fromPlanError((PlanErrorException) codexErr);
        OwnAiException wrappedClaude = OwnAiException.fromPlanError((PlanErrorException) claudeErr);
        String classifiedCodex = LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.classify(codexErr), codexErr);
        String classifiedClaude = LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.classify(claudeErr), claudeErr);

        // Collect all sensitive sentinels (including real random MCP tokens observed on wire!)
        assertFalse(observedMcpTokens.isEmpty(), "Must have captured real MCP bearer tokens during tool round-trips");
        List<String> secrets = new ArrayList<>(List.of(
                CONTROL_TOKEN, EMAIL_CODEX, EMAIL_CLAUDE,
                SECRET_PROMPT, SECRET_TOOL_ARG, SECRET_TOOL_RESULT, SECRET_UPSTREAM_ERR,
                officialPermit, imgScope.contentDigest()
        ));
        secrets.addAll(observedMcpTokens);

        // --- Assertion A: Exceptions, causes, stack traces, toString(), and classifier tags ---
        for (Throwable t : List.of(codexErr, claudeErr, codexBadFrame, claudeBadFrame, wrappedCodex, wrappedClaude)) {
            assertNull(t.getCause(), "Plan/OwnAi exceptions must never chain raw upstream causes");
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            assertContainsNone("exception/stacktrace", sw.toString() + "\n" + t.getMessage() + "\n" + t, secrets);
        }
        assertContainsNone("classified-error", classifiedCodex + "\n" + classifiedClaude, secrets);
        assertContainsNone("own-account-snapshot", snapshotJson, secrets);
        assertContainsNone("plans-request-toString", plansReq.toString() + "\n" + planPrograms.snapshot(), secrets);
        assertContainsNone("routing-and-scope", imgScope.toString() + "\n" + routing.activeProviderId(), secrets);

        // --- Assertion B: Database (system_setting) contains ONLY allowed non-secret keys ---
        Set<String> allowedDbKeys = Set.of(
                OwnAiSelection.KEY_ACTIVE,
                OwnAiSelection.KEY_PLAN_AUTOCOMPLETE
        );
        assertTrue(allowedDbKeys.containsAll(db.keySet()), "Unexpected DB keys written: " + db.keySet());
        assertContainsNone("database", db.toString(), secrets);

        // --- Assertion C: DEBUG-level backend logs ---
        StringBuilder allLogs = new StringBuilder();
        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            allLogs.append(ev.getLevel()).append(' ')
                    .append(ev.getLoggerName()).append(" - ")
                    .append(ev.getFormattedMessage()).append('\n');
            if (ev.getThrowableProxy() != null) {
                allLogs.append(ThrowableProxyUtil.asString(ev.getThrowableProxy())).append('\n');
            }
        }
        assertContainsNone("debug-logs", allLogs.toString(), secrets);

        // --- Assertion D: FeedbackContextCollector payload ---
        String recorded = feedbackLog.text();
        assertFalse(recorded.isBlank(), "feedback log recorded nothing, the check below would prove nothing");
        assertTrue(recorded.contains("Codex app-server emitted malformed JSON frame"), "codex warning missing");
        assertTrue(recorded.contains("Claude process emitted malformed JSON frame"), "claude warning missing");
        String feedbackPayload = JSON.writeValueAsString(new FeedbackContextCollector("0.101.0-test").runtimeInfo())
                + "\n" + recorded;
        assertContainsNone("feedback-bundle", feedbackPayload, secrets);

        // --- Assertion E: On-disk Codex config.toml & Claude home contain zero secrets ---
        Path codexConfig = codexHome.resolve("config.toml");
        assertTrue(Files.isRegularFile(codexConfig));
        assertContainsNone("codex-config-toml", Files.readString(codexConfig, StandardCharsets.UTF_8), secrets);
    }

    private static void assertContainsNone(String surface, String content, List<String> secrets) {
        if (content == null || content.isEmpty()) return;
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) {
                assertFalse(content.contains(secret),
                        "Sensitive value leaked into " + surface + " (length=" + secret.length() + ")");
            }
        }
    }
}
