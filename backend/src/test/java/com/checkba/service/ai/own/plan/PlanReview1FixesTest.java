// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiSelection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression suite for every finding in REVIEW-PLANS-BE-1.md / FIX-PLANS-BE-1.md.
 */
class PlanReview1FixesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path SCRATCH_BASE = Path.of(System.getProperty("java.io.tmpdir"), "awd-own-ai-plans");
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";

    private Path testDir;
    private Path codexHome;
    private Path claudeHome;
    private HttpServer mcpHttpServer;
    private String mcpUrl;
    private PlanPrograms planPrograms;
    private PlanMcpRegistry mcpRegistry;
    private PlanMcpEndpoint mcpEndpoint;
    private CodexAppServer codexAppServer;
    private ClaudeProcess claudeProcess;
    private PlanConversationManager manager;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("review1-" + UUID.randomUUID());
        codexHome = testDir.resolve("codex-home");
        claudeHome = testDir.resolve("claude-home");
        Files.createDirectories(codexHome);
        Files.createDirectories(claudeHome);

        planPrograms = new PlanPrograms();
        mcpRegistry = new PlanMcpRegistry();
        mcpEndpoint = new PlanMcpEndpoint(mcpRegistry, JSON, Duration.ofSeconds(15));

        mcpHttpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mcpHttpServer.setExecutor(Executors.newCachedThreadPool());
        mcpHttpServer.createContext(PlanMcpEndpoint.PATH, exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            PlanMcpEndpoint.HttpReply reply = mcpEndpoint.handlePost(
                    exchange.getRemoteAddress().getAddress().getHostAddress(),
                    exchange.getRequestHeaders().getFirst("Origin"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst(PlanMcpEndpoint.SESSION_HEADER),
                    body);
            for (Map.Entry<String, String> h : reply.headers().entrySet()) {
                exchange.getResponseHeaders().add(h.getKey(), h.getValue());
            }
            if (reply.body() == null) {
                exchange.sendResponseHeaders(reply.status(), -1);
                exchange.close();
            } else {
                byte[] bytes = JSON.writeValueAsBytes(reply.body());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        });
        mcpHttpServer.start();
        int port = mcpHttpServer.getAddress().getPort();
        mcpEndpoint.setLocalPort(port);
        mcpUrl = "http://127.0.0.1:" + port + PlanMcpEndpoint.PATH;

        codexAppServer = new CodexAppServer(planPrograms, Duration.ofSeconds(15), false);
        claudeProcess = new ClaudeProcess(planPrograms, false);
        manager = new PlanConversationManager(
                planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint,
                Duration.ofMillis(80), () -> mcpUrl);
    }

    @AfterEach
    void tearDown() {
        if (manager != null) manager.releaseAll();
        if (codexAppServer != null) codexAppServer.shutdown();
        if (claudeProcess != null) claudeProcess.stopAll();
        if (mcpHttpServer != null) mcpHttpServer.stop(0);
        PlanProcessSupport.deleteQuietly(testDir);
    }

    private Path writeScript(String name, String body) throws IOException {
        Path p = testDir.resolve(name);
        Files.writeString(p, body, StandardCharsets.UTF_8);
        return p;
    }

    private void registerPrograms(Path codexScript, Path claudeScript) {
        Map<PlanProvider, PlanPrograms.ProgramInfo> map = new ConcurrentHashMap<>();
        if (codexScript != null) {
            map.put(PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                    List.of(PYTHON3, "-u", codexScript.toString()), codexHome.toString(),
                    "0.177.4", PlanPrograms.PlanState.OK));
        }
        if (claudeScript != null) {
            map.put(PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                    List.of(PYTHON3, "-u", claudeScript.toString()), claudeHome.toString(),
                    "2.1.355", PlanPrograms.PlanState.OK));
        }
        planPrograms.replaceAll(map);
    }

    private static ToolSpecification toolSpec(String name) {
        return ToolSpecification.builder()
                .name(name)
                .description("Tool " + name)
                .parameters(JsonObjectSchema.builder()
                        .addIntegerProperty("id", "Item id")
                        .required("id")
                        .build())
                .build();
    }

    private static CompletableFuture<Response<AiMessage>> callStreaming(
            PlanChatModel model, List<ChatMessage> messages, List<ToolSpecification> tools) {
        CompletableFuture<Response<AiMessage>> future = new CompletableFuture<>();
        model.generateWithCanceller(messages, tools, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { future.complete(response); }
            @Override public void onError(Throwable error) { future.completeExceptionally(error); }
        });
        return future;
    }

    /**
     * Finding 1 (P1): Two identical-name, identical-argument Claude tool calls with explicit IDs
     * arriving in reverse order (B before A) MUST NEVER swap results.
     */
    @Test
    void f1_claudeSameNameSameArgsOutOfOrderIdsNeverSwapResults() throws Exception {
        Path claudeScript = writeScript("fake_claude_reverse_ids.py", """
                import json, os, sys, urllib.request

                args = sys.argv[1:]
                mcp_cfg = json.load(open(args[args.index("--mcp-config") + 1]))
                url = mcp_cfg["mcpServers"]["awd"]["url"]
                token = os.environ["AWD_MCP_TOKEN"]

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                def call_mcp(req_id, tool_use_id):
                    body = json.dumps({
                        "jsonrpc": "2.0", "id": req_id, "method": "tools/call",
                        "params": {"name": "read_doc", "arguments": {"id": 1},
                                   "_meta": {"claudecode/toolUseId": tool_use_id}}
                    }).encode()
                    req = urllib.request.Request(url, data=body, method="POST")
                    req.add_header("Content-Type", "application/json")
                    req.add_header("Authorization", "Bearer " + token)
                    with urllib.request.urlopen(req, timeout=15) as resp:
                        return json.loads(resp.read().decode())["result"]["content"][0]["text"]

                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                # Batch declares A then B with identical name and arguments
                emit({"type": "assistant", "message": {
                    "stop_reason": "tool_use",
                    "content": [
                        {"type": "tool_use", "id": "tu_A", "name": "mcp__awd__read_doc", "input": {"id": 1}},
                        {"type": "tool_use", "id": "tu_B", "name": "mcp__awd__read_doc", "input": {"id": 1}}
                    ]
                }})
                # MCP sends B FIRST, then A!
                res_b = call_mcp(1, "tu_B")
                res_a = call_mcp(2, "tu_A")
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "B=" + res_b + ";A=" + res_a}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);
        registerPrograms(null, claudeScript);

        PlanChatModel model = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-f1", 1L, 10L));
        List<ToolSpecification> tools = List.of(toolSpec("read_doc"));
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("Check A and B")));

        Response<AiMessage> r1 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.TOOL_EXECUTION, r1.finishReason());
        assertEquals(2, r1.content().toolExecutionRequests().size());
        // Wait briefly so MCP call for tu_B has already arrived before Round 2 delivers results
        Thread.sleep(200);

        messages.add(r1.content());
        for (ToolExecutionRequest req : r1.content().toolExecutionRequests()) {
            String res = "tu_A".equals(req.id()) ? "RESULT-A" : "RESULT-B";
            messages.add(ToolExecutionResultMessage.from(req, res));
        }

        Response<AiMessage> r2 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, r2.finishReason());
        assertEquals("B=RESULT-B;A=RESULT-A", r2.content().text());

        // Direction 2: orchestrator delivers results BEFORE either MCP call arrives (bufferedClaudeResults path),
        // then MCP calls arrive out of order (B before A) with explicit IDs -> still NEVER swaps!
        Path claudeScriptDelayed = writeScript("fake_claude_reverse_ids_buffered.py", """
                import json, os, sys, time, urllib.request

                args = sys.argv[1:]
                mcp_cfg = json.load(open(args[args.index("--mcp-config") + 1]))
                url = mcp_cfg["mcpServers"]["awd"]["url"]
                token = os.environ["AWD_MCP_TOKEN"]

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                def call_mcp(req_id, tool_use_id):
                    body = json.dumps({
                        "jsonrpc": "2.0", "id": req_id, "method": "tools/call",
                        "params": {"name": "read_doc", "arguments": {"id": 1},
                                   "_meta": {"claudecode/toolUseId": tool_use_id}}
                    }).encode()
                    req = urllib.request.Request(url, data=body, method="POST")
                    req.add_header("Content-Type", "application/json")
                    req.add_header("Authorization", "Bearer " + token)
                    with urllib.request.urlopen(req, timeout=15) as resp:
                        return json.loads(resp.read().decode())["result"]["content"][0]["text"]

                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "assistant", "message": {
                    "stop_reason": "tool_use",
                    "content": [
                        {"type": "tool_use", "id": "tu_A2", "name": "mcp__awd__read_doc", "input": {"id": 1}},
                        {"type": "tool_use", "id": "tu_B2", "name": "mcp__awd__read_doc", "input": {"id": 1}}
                    ]
                }})
                # Wait so Round 2 buffers both results BEFORE MCP calls arrive
                time.sleep(0.35)
                res_b = call_mcp(1, "tu_B2")
                res_a = call_mcp(2, "tu_A2")
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "B2=" + res_b + ";A2=" + res_a}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);
        registerPrograms(null, claudeScriptDelayed);
        PlanChatModel model2 = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-f1-buffered", 1L, 10L));
        List<ChatMessage> messages2 = new ArrayList<>(List.of(UserMessage.from("Check A2 and B2")));
        Response<AiMessage> r21 = callStreaming(model2, messages2, tools).get(10, TimeUnit.SECONDS);
        assertEquals(2, r21.content().toolExecutionRequests().size());
        messages2.add(r21.content());
        for (ToolExecutionRequest req : r21.content().toolExecutionRequests()) {
            String res = "tu_A2".equals(req.id()) ? "RES-A2" : "RES-B2";
            messages2.add(ToolExecutionResultMessage.from(req, res));
        }
        Response<AiMessage> r22 = callStreaming(model2, messages2, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, r22.finishReason());
        assertEquals("B2=RES-B2;A2=RES-A2", r22.content().text());
    }

    /**
     * Finding 2 (P1): Releasing mid-generation, replacing with a new round, or calling releaseAll()
     * MUST notify the waiting round handler exactly once (outside lock) for BOTH Codex and Claude.
     */
    @Test
    void f2_releaseReplaceAndReleaseAllMidGenerationAlwaysNotifyWaitingRoundOnce() throws Exception {
        Path slowCodex = writeScript("fake_codex_slow_f2.py", """
                import json, sys
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                seq = 0
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        seq += 1
                        emit({"id": mid, "result": {"thread": {"id": f"thr_slow_{seq}"}}})
                    elif m == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": f"t_slow_{seq}", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": msg["params"]["threadId"], "delta": "working..."}})
                        # Deliberately stay in-flight until released/replaced/closed
                    elif m == "turn/interrupt":
                        emit({"id": mid, "result": {}})
                """);

        Path slowClaude = writeScript("fake_claude_slow_f2.py", """
                import json, sys, time
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "working..."}}})
                time.sleep(60)
                """);
        registerPrograms(slowCodex, slowClaude);

        for (PlanProvider provider : PlanProvider.values()) {
            String modelName = provider == PlanProvider.CHATGPT_PLAN ? "gpt-6.2-sol" : "claude-opus-5-6";

            // 2a. Mid-generation release()
            PlanChatModel m1 = manager.modelFor(provider, modelName,
                    () -> new PlanConversationManager.ConversationScope("conv-f2-rel-" + provider.id(), 1L, 10L));
            CountDownLatch started1 = new CountDownLatch(1);
            CountDownLatch ended1 = new CountDownLatch(1);
            AtomicInteger callbacks1 = new AtomicInteger();
            m1.generateWithCanceller(List.of(UserMessage.from("slow")), List.of(), new StreamingResponseHandler<>() {
                @Override public void onNext(String token) { started1.countDown(); }
                @Override public void onComplete(Response<AiMessage> response) { callbacks1.incrementAndGet(); ended1.countDown(); }
                @Override public void onError(Throwable error) { callbacks1.incrementAndGet(); ended1.countDown(); }
            });
            assertTrue(started1.await(5, TimeUnit.SECONDS), provider + " did not start streaming");
            m1.release(1L, "conv-f2-rel-" + provider.id());
            assertTrue(ended1.await(3, TimeUnit.SECONDS), provider + " mid-generation release() must terminate waiting handler");
            assertEquals(1, callbacks1.get(), provider + " handler must be notified exactly once");

            // 2b. Replaced by a fresh round on the same conversation while still generating
            PlanChatModel m2 = manager.modelFor(provider, modelName,
                    () -> new PlanConversationManager.ConversationScope("conv-f2-rep-" + provider.id(), 1L, 10L));
            CountDownLatch started2 = new CountDownLatch(1);
            CountDownLatch ended2 = new CountDownLatch(1);
            AtomicInteger callbacks2 = new AtomicInteger();
            m2.generateWithCanceller(List.of(UserMessage.from("first")), List.of(), new StreamingResponseHandler<>() {
                @Override public void onNext(String token) { started2.countDown(); }
                @Override public void onComplete(Response<AiMessage> response) { callbacks2.incrementAndGet(); ended2.countDown(); }
                @Override public void onError(Throwable error) { callbacks2.incrementAndGet(); ended2.countDown(); }
            });
            assertTrue(started2.await(5, TimeUnit.SECONDS));
            // Start a second round on the same conversation while the first is still running
            CountDownLatch started2b = new CountDownLatch(1);
            CountDownLatch ended2b = new CountDownLatch(1);
            AtomicInteger callbacks2b = new AtomicInteger();
            m2.generateWithCanceller(List.of(UserMessage.from("second")), List.of(), new StreamingResponseHandler<>() {
                @Override public void onNext(String token) { started2b.countDown(); }
                @Override public void onComplete(Response<AiMessage> response) { callbacks2b.incrementAndGet(); ended2b.countDown(); }
                @Override public void onError(Throwable error) { callbacks2b.incrementAndGet(); ended2b.countDown(); }
            });
            assertTrue(ended2.await(3, TimeUnit.SECONDS), provider + " replaced round must terminate waiting handler");
            assertEquals(1, callbacks2.get());
            assertTrue(started2b.await(5, TimeUnit.SECONDS));

            // 2c. releaseAll() while still generating
            manager.releaseAll();
            assertTrue(ended2b.await(3, TimeUnit.SECONDS), provider + " releaseAll() must terminate waiting handler");
            assertEquals(1, callbacks2b.get());
        }
    }

    /**
     * Finding 3 (P2): Two users sharing the same conversationId running concurrently: releasing
     * User A mid-generation MUST NOT revoke User B's token or stop User B's session.
     */
    @Test
    void f3_releasingUserASameConversationIdDoesNotAffectUserB() throws Exception {
        Path claudeScript = writeScript("fake_claude_f3.py", """
                import json, os, sys, urllib.request
                args = sys.argv[1:]
                mcp_cfg = json.load(open(args[args.index("--mcp-config") + 1]))
                url = mcp_cfg["mcpServers"]["awd"]["url"]
                token = os.environ["AWD_MCP_TOKEN"]
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                prompt = json.loads(sys.stdin.readline())["message"]["content"][0]["text"]
                tool = "tool_a" if "USER-A" in prompt else "tool_b"
                emit({"type": "assistant", "message": {
                    "stop_reason": "tool_use",
                    "content": [{"type": "tool_use", "id": "tu_" + tool, "name": "mcp__awd__" + tool, "input": {"id": 1}}]
                }})
                req = urllib.request.Request(url, data=json.dumps({
                    "jsonrpc": "2.0", "id": 1, "method": "tools/call",
                    "params": {"name": tool, "arguments": {"id": 1}, "_meta": {"claudecode/toolUseId": "tu_" + tool}}
                }).encode(), method="POST")
                req.add_header("Content-Type", "application/json")
                req.add_header("Authorization", "Bearer " + token)
                res = json.loads(urllib.request.urlopen(req, timeout=15).read().decode())["result"]["content"][0]["text"]
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": prompt + "=>" + res}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);
        registerPrograms(null, claudeScript);

        String sharedConvId = "conv-shared-42";
        PlanChatModel modelA = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope(sharedConvId, 101L, 1L));
        PlanChatModel modelB = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope(sharedConvId, 202L, 2L));

        List<ChatMessage> msgsA = new ArrayList<>(List.of(UserMessage.from("USER-A")));
        List<ChatMessage> msgsB = new ArrayList<>(List.of(UserMessage.from("USER-B")));

        Response<AiMessage> ra1 = callStreaming(modelA, msgsA, List.of(toolSpec("tool_a"))).get(10, TimeUnit.SECONDS);
        Response<AiMessage> rb1 = callStreaming(modelB, msgsB, List.of(toolSpec("tool_b"))).get(10, TimeUnit.SECONDS);
        assertEquals(2, mcpRegistry.activeCount());

        // Release User A while User B is STILL live and waiting for tool_b result!
        modelA.release(101L, sharedConvId);

        // User B's session and MCP token MUST remain active!
        assertEquals(1, mcpRegistry.activeCount(), "Releasing User A must not revoke User B's MCP token");
        assertEquals(1, manager.activeSessionCount(), "Releasing User A must not drop User B's session");

        msgsB.add(rb1.content());
        msgsB.add(ToolExecutionResultMessage.from(rb1.content().toolExecutionRequests().get(0), "OK-FOR-B"));
        Response<AiMessage> rb2 = callStreaming(modelB, msgsB, List.of(toolSpec("tool_b"))).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, rb2.finishReason());
        assertEquals("USER-B=>OK-FOR-B", rb2.content().text());
    }

    /**
     * Finding 4 (P2): Codex usage_limit reset time MUST come ONLY from exhausted window(s)
     * (usedPercent >= 100); when both exhausted take the later one; when uncertain omit reset time.
     */
    @Test
    void f4_codexUsageLimitResetComesOnlyFromExhaustedWindows() throws Exception {
        long nowSec = Instant.now().getEpochSecond();
        long fiveHourReset = nowSec + 5 * 3600;
        long weeklyReset = nowSec + 7 * 24 * 3600;

        Path codexScript = writeScript("fake_codex_rl_f4.py", """
                import json, sys
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_rl"}}})
                    elif m == "turn/start":
                        case = msg["params"]["input"][0]["text"]
                        emit({"id": mid, "result": {"turn": {"id": "t_" + case, "status": "inProgress"}}})
                        if case == "primary_only":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 100, "resetsAt": %d},
                                "secondary": {"usedPercent": 10, "resetsAt": %d}
                            }}})
                        elif case == "both_exhausted":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 100, "resetsAt": %d},
                                "secondary": {"usedPercent": 100, "resetsAt": %d}
                            }}})
                        elif case == "neither_exhausted":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 40, "resetsAt": %d},
                                "secondary": {"usedPercent": 10, "resetsAt": %d}
                            }}})
                        emit({"method": "turn/completed", "params": {
                            "threadId": "thr_rl",
                            "turn": {"id": "t_" + case, "status": "failed",
                                     "error": {"message": "Usage limit exceeded", "codexErrorInfo": "usageLimitExceeded"}}
                        }})
                """.formatted(fiveHourReset, weeklyReset, fiveHourReset, weeklyReset, fiveHourReset, weeklyReset));
        registerPrograms(codexScript, null);

        String tid = codexAppServer.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));

        // Case 1: primary 100%, secondary 10% -> MUST report fiveHourReset, NOT weeklyReset!
        CompletableFuture<PlanErrorException> c1 = new CompletableFuture<>();
        codexAppServer.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "primary_only")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { c1.complete(error); }
                });
        PlanErrorException e1 = c1.get(5, TimeUnit.SECONDS);
        assertEquals(PlanErrorReason.USAGE_LIMIT, e1.reason());
        assertEquals(fiveHourReset, e1.resetAtEpochSeconds(), "Must use exhausted 5h window, not 10%-used weekly window");

        // Case 2: both 100% -> MUST report the later one (weeklyReset)
        CompletableFuture<PlanErrorException> c2 = new CompletableFuture<>();
        codexAppServer.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "both_exhausted")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { c2.complete(error); }
                });
        PlanErrorException e2 = c2.get(5, TimeUnit.SECONDS);
        assertEquals(weeklyReset, e2.resetAtEpochSeconds(), "When both windows are exhausted, take the later reset");

        // Case 3: neither window is at 100% -> MUST omit reset time (null), never guess!
        CompletableFuture<PlanErrorException> c3 = new CompletableFuture<>();
        codexAppServer.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "neither_exhausted")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { c3.complete(error); }
                });
        PlanErrorException e3 = c3.get(5, TimeUnit.SECONDS);
        assertEquals(PlanErrorReason.USAGE_LIMIT, e3.reason());
        assertNull(e3.resetAtEpochSeconds(), "When no window is provably exhausted, omit reset time instead of guessing");
    }

    /**
     * Finding 5 (P2): PlanMcpEndpoint MUST reject ANY request carrying an Origin header, including
     * an empty Origin header value ("").
     */
    @Test
    void f5_planMcpEndpointRejectsEmptyOriginHeader() {
        PlanMcpRegistry.Session session = mcpRegistry.registerSession(
                "conv-origin", 1L, 1L, List.of(toolSpec("read_doc")),
                inv -> inv.future().complete(new PlanMcpRegistry.PlanToolResult("ok", false)));
        byte[] ping = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8);

        assertEquals(403, mcpEndpoint.handlePost("127.0.0.1", "", "Bearer " + session.token(), null, ping).status(),
                "Empty Origin header must be rejected with 403");
        assertEquals(403, mcpEndpoint.handlePost("127.0.0.1", "   ", "Bearer " + session.token(), null, ping).status());
        assertEquals(200, mcpEndpoint.handlePost("127.0.0.1", null, "Bearer " + session.token(), null, ping).status());
    }

    /**
     * Addition 6: Updating or restarting one plan provider via PUT /api/desktop/own-ai/plans
     * (with both providers present and restart:["chatgpt-plan"]) MUST NOT interrupt the other
     * provider's in-flight conversation.
     */
    @Test
    void f6_updatingOrRestartingOnePlanNeverInterruptsOtherPlanRunningConcurrently() throws Exception {
        Path slowCodex = writeScript("fake_codex_f6.py", """
                import json, sys
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_f6"}}})
                    elif m == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_f6", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_f6", "delta": "codex-running"}})
                """);

        Path claudeScript = writeScript("fake_claude_f6.py", """
                import json, sys, time
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "claude-start-"}}})
                time.sleep(0.5)
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "claude-done"}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);
        registerPrograms(slowCodex, claudeScript);

        PlanChatModel codexModel = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-f6-codex", 1L, 10L));
        PlanChatModel claudeModel = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-f6-claude", 1L, 10L));

        CountDownLatch codexStarted = new CountDownLatch(1);
        CountDownLatch codexEnded = new CountDownLatch(1);
        CountDownLatch claudeStarted = new CountDownLatch(1);
        CompletableFuture<Response<AiMessage>> claudeResult = new CompletableFuture<>();

        codexModel.generateWithCanceller(List.of(UserMessage.from("codex")), List.of(), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { codexStarted.countDown(); }
            @Override public void onComplete(Response<AiMessage> response) { codexEnded.countDown(); }
            @Override public void onError(Throwable error) { codexEnded.countDown(); }
        });
        claudeModel.generateWithCanceller(List.of(UserMessage.from("claude")), List.of(), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { claudeStarted.countDown(); }
            @Override public void onComplete(Response<AiMessage> response) { claudeResult.complete(response); }
            @Override public void onError(Throwable error) { claudeResult.completeExceptionally(error); }
        });

        assertTrue(codexStarted.await(5, TimeUnit.SECONDS));
        assertTrue(claudeStarted.await(5, TimeUnit.SECONDS));

        // Desktop re-delivers BOTH plans with restart:["chatgpt-plan"] (e.g. ChatGPT re-logged in; Claude untouched)
        PlanDesktopController desktopController = new PlanDesktopController(planPrograms, "ctrl-tok");
        String body = JSON.writeValueAsString(Map.of(
                "plans", Map.of(
                        "chatgpt-plan", Map.of(
                                "command", List.of(PYTHON3, "-u", slowCodex.toString()),
                                "env", Map.of(),
                                "batch", false,
                                "home", codexHome.toString(),
                                "version", "0.177.4",
                                "state", "ok"),
                        "claude-plan", Map.of(
                                "command", List.of(PYTHON3, "-u", claudeScript.toString()),
                                "env", Map.of(),
                                "batch", false,
                                "home", claudeHome.toString(),
                                "version", "2.1.355",
                                "state", "ok")
                ),
                "restart", List.of("chatgpt-plan")
        ));
        var req = JSON.readValue(body, PlanDesktopController.PlansRequest.class);
        assertEquals(204, desktopController.replacePlans("ctrl-tok", req).getStatusCode().value());

        // ChatGPT MUST be stopped, while Claude MUST continue and finish normally!
        assertTrue(codexEnded.await(3, TimeUnit.SECONDS), "Restarted chatgpt-plan turn must stop");
        Response<AiMessage> claudeDone = claudeResult.get(5, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, claudeDone.finishReason());
        assertEquals("claude-start-claude-done", claudeDone.content().text());
    }

    /**
     * Addition 7: GET /api/ai/own-account snapshot MUST expose usageLimited and usageLimitResetAt
     * for subscription plans (exhausted, expired reset clears, uncertain omits reset, isolated per plan).
     */
    @Test
    void f7_ownAccountSnapshotExposesUsageLimitedAndResetAtWithExpiryAndIsolation() throws Exception {
        long nowSec = Instant.now().getEpochSecond();
        long fiveHourReset = nowSec + 5 * 3600;
        long weeklyReset = nowSec + 7 * 24 * 3600;
        long pastReset = nowSec - 60;

        Path codexScript = writeScript("fake_codex_f7.py", """
                import json, sys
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
                        emit({"id": mid, "result": {"thread": {"id": "thr_f7"}}})
                    elif m == "turn/start":
                        case = msg["params"]["input"][0]["text"]
                        emit({"id": mid, "result": {"turn": {"id": "t_" + case, "status": "inProgress"}}})
                        if case == "exhausted_5h":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 100, "resetsAt": %d},
                                "secondary": {"usedPercent": 15, "resetsAt": %d}
                            }}})
                            emit({"method": "turn/completed", "params": {"threadId": "thr_f7", "turn": {
                                "id": "t_" + case, "status": "failed",
                                "error": {"message": "Usage limit", "codexErrorInfo": "usageLimitExceeded"}
                            }}})
                        elif case == "uncertain":
                            emit({"method": "account/rateLimits/updated", "params": {"rateLimits": {
                                "limitId": "codex",
                                "primary": {"usedPercent": 20, "resetsAt": %d},
                                "secondary": {"usedPercent": 15, "resetsAt": %d}
                            }}})
                            emit({"method": "turn/completed", "params": {"threadId": "thr_f7", "turn": {
                                "id": "t_" + case, "status": "failed",
                                "error": {"message": "Usage limit", "codexErrorInfo": "usageLimitExceeded"}
                            }}})
                """.formatted(fiveHourReset, weeklyReset, fiveHourReset, weeklyReset));
        registerPrograms(codexScript, null);

        OwnAiAccounts accounts = new OwnAiAccounts();
        Map<String, String> db = new java.util.HashMap<>();
        SystemSettingService settings = org.mockito.Mockito.mock(SystemSettingService.class);
        org.mockito.Mockito.when(settings.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true, planPrograms, codexAppServer);

        String tid = codexAppServer.startThread(new CodexAppServer.ThreadStartRequest("gpt-6.2-sol", "sys", null, null));

        // 1. Exhausted 5h window -> usageLimited=true, usageLimitResetAt=fiveHourReset; claude-plan unaffected!
        CompletableFuture<PlanErrorException> e1 = new CompletableFuture<>();
        codexAppServer.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "exhausted_5h")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { e1.complete(error); }
                });
        e1.get(5, TimeUnit.SECONDS);

        JsonNode snap1 = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertTrue(snap1.path("chatgpt-plan").path("usageLimited").asBoolean(false),
                "chatgpt-plan snapshot must report usageLimited=true");
        assertEquals(fiveHourReset, snap1.path("chatgpt-plan").path("usageLimitResetAt").asLong(0L),
                "chatgpt-plan snapshot must report exhausted 5h reset timestamp");
        assertFalse(snap1.path("claude-plan").path("usageLimited").asBoolean(true),
                "claude-plan must not be affected when chatgpt-plan hits usage limit");
        assertTrue(snap1.path("claude-plan").path("usageLimitResetAt").isMissingNode());

        // 2. Uncertain reset time -> usageLimited=true, usageLimitResetAt omitted!
        CompletableFuture<PlanErrorException> e2 = new CompletableFuture<>();
        codexAppServer.startTurn(tid, List.of(JSON.createObjectNode().put("type", "text").put("text", "uncertain")),
                "gpt-6.2-sol", null, new CodexAppServer.TurnListener() {
                    @Override public void onError(PlanErrorException error) { e2.complete(error); }
                });
        e2.get(5, TimeUnit.SECONDS);

        JsonNode snap2 = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertTrue(snap2.path("chatgpt-plan").path("usageLimited").asBoolean(false));
        assertTrue(snap2.path("chatgpt-plan").path("usageLimitResetAt").isMissingNode(),
                "Uncertain reset time must omit usageLimitResetAt");

        // 3. Past reset timestamp -> usageLimited clears back to false automatically!
        planPrograms.recordUsageLimit(PlanProvider.CHATGPT_PLAN, pastReset);
        JsonNode snap3 = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertFalse(snap3.path("chatgpt-plan").path("usageLimited").asBoolean(true),
                "Expired reset timestamp must clear usageLimited back to false");
        assertTrue(snap3.path("chatgpt-plan").path("usageLimitResetAt").isMissingNode(),
                "Expired reset timestamp must omit usageLimitResetAt");

        // 4. Claude usage limit sets claude-plan only without affecting chatgpt-plan, and clears after recovery!
        long claudeReset = nowSec + 3 * 3600;
        Path claudeLimited = writeScript("fake_claude_f7_rl.py", """
                import json, sys
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                emit({"type": "rate_limit_event", "rate_limit_info": {"status": "rejected", "resetsAt": %d}})
                emit({"type": "result", "is_error": True, "api_error_status": 429, "result": "API Error: 429"})
                """.formatted(claudeReset));
        registerPrograms(codexScript, claudeLimited);
        CompletableFuture<PlanErrorException> claudeErr = new CompletableFuture<>();
        claudeProcess.launch(new ClaudeProcess.LaunchRequest("claude-opus-5-6", "sys", null, null),
                new ClaudeProcess.EventListener() {
                    @Override public void onError(PlanErrorException error) { claudeErr.complete(error); }
                });
        assertEquals(PlanErrorReason.USAGE_LIMIT, claudeErr.get(5, TimeUnit.SECONDS).reason());

        JsonNode snap4 = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertTrue(snap4.path("claude-plan").path("usageLimited").asBoolean(false),
                "claude-plan snapshot must report usageLimited=true");
        assertEquals(claudeReset, snap4.path("claude-plan").path("usageLimitResetAt").asLong(0L));
        assertFalse(snap4.path("chatgpt-plan").path("usageLimited").asBoolean(true),
                "chatgpt-plan must not be affected when claude-plan hits usage limit");
        assertTrue(snap4.path("openai").path("usageLimited").isMissingNode(),
                "Non-plan providers must omit usageLimited");

        // Claude expiry clears claude-plan automatically
        assertFalse(planPrograms.usageLimitOf(PlanProvider.CLAUDE_PLAN, claudeReset + 1).limited());
    }

    /**
     * Round-2 addition (rechecked): PUT /api/desktop/own-ai/plans with rechecked:["<provider>"]
     * clears usageLimited (both unknown-reset and known-reset) for that provider WITHOUT interrupting
     * any running process or conversation and WITHOUT touching the other provider; identical payload
     * without rechecked changes nothing.
     */
    @Test
    void f8_recheckedClearsUsageLimitWithoutInterruptingProcessesOrOtherPlan() throws Exception {
        long futureReset = Instant.now().getEpochSecond() + 4 * 3600;

        Path codexScript = writeScript("fake_codex_f8.py", """
                import json, sys, time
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
                        emit({"id": mid, "result": {"thread": {"id": "thr_f8"}}})
                    elif m == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_f8", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_f8", "delta": "codex-a-"}})
                        time.sleep(0.6)
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_f8", "delta": "codex-b"}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_f8", "turn": {"id": "t_f8", "status": "completed"}}})
                """);

        Path claudeScript = writeScript("fake_claude_f8.py", """
                import json, sys, time
                def emit(o):
                    sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                _ = sys.stdin.readline()
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "claude-a-"}}})
                time.sleep(0.6)
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "claude-b"}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);
        registerPrograms(codexScript, claudeScript);

        Map<String, Object> plansPayload = Map.of(
                "chatgpt-plan", Map.of(
                        "command", List.of(PYTHON3, "-u", codexScript.toString()),
                        "env", Map.of(),
                        "batch", false,
                        "home", codexHome.toString(),
                        "version", "0.177.4",
                        "state", "ok"),
                "claude-plan", Map.of(
                        "command", List.of(PYTHON3, "-u", claudeScript.toString()),
                        "env", Map.of(),
                        "batch", false,
                        "home", claudeHome.toString(),
                        "version", "2.1.355",
                        "state", "ok")
        );

        PlanDesktopController desktopController = new PlanDesktopController(planPrograms, "ctrl-f8");
        OwnAiAccounts accounts = new OwnAiAccounts();
        Map<String, String> db = new java.util.HashMap<>();
        SystemSettingService settings = org.mockito.Mockito.mock(SystemSettingService.class);
        org.mockito.Mockito.when(settings.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true, planPrograms, codexAppServer);

        // Seed unknown-reset usage limit on chatgpt-plan and known-reset usage limit on claude-plan
        planPrograms.recordUsageLimit(PlanProvider.CHATGPT_PLAN, null);
        planPrograms.recordUsageLimit(PlanProvider.CLAUDE_PLAN, futureReset);

        // 1. Identical payload WITHOUT rechecked must change NOTHING
        var noRecheckReq = JSON.readValue(
                JSON.writeValueAsString(Map.of("plans", plansPayload)),
                PlanDesktopController.PlansRequest.class);
        assertEquals(204, desktopController.replacePlans("ctrl-f8", noRecheckReq).getStatusCode().value());
        JsonNode snapUnchanged = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertTrue(snapUnchanged.path("chatgpt-plan").path("usageLimited").asBoolean(false),
                "Identical payload without rechecked must keep chatgpt-plan usageLimited=true");
        assertTrue(snapUnchanged.path("claude-plan").path("usageLimited").asBoolean(false),
                "Identical payload without rechecked must keep claude-plan usageLimited=true");
        assertEquals(futureReset, snapUnchanged.path("claude-plan").path("usageLimitResetAt").asLong(0L));

        // 2. Start concurrent turns on BOTH plans so we verify rechecked kills ZERO processes/conversations
        PlanChatModel codexModel = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-f8-codex", 1L, 10L));
        PlanChatModel claudeModel = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-f8-claude", 1L, 10L));

        CountDownLatch codexStarted = new CountDownLatch(1);
        CountDownLatch claudeStarted = new CountDownLatch(1);
        CompletableFuture<Response<AiMessage>> codexDone = new CompletableFuture<>();
        CompletableFuture<Response<AiMessage>> claudeDone = new CompletableFuture<>();

        codexModel.generateWithCanceller(List.of(UserMessage.from("hi codex")), List.of(), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { codexStarted.countDown(); }
            @Override public void onComplete(Response<AiMessage> response) { codexDone.complete(response); }
            @Override public void onError(Throwable error) { codexDone.completeExceptionally(error); }
        });
        claudeModel.generateWithCanceller(List.of(UserMessage.from("hi claude")), List.of(), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { claudeStarted.countDown(); }
            @Override public void onComplete(Response<AiMessage> response) { claudeDone.complete(response); }
            @Override public void onError(Throwable error) { claudeDone.completeExceptionally(error); }
        });

        assertTrue(codexStarted.await(5, TimeUnit.SECONDS));
        assertTrue(claudeStarted.await(5, TimeUnit.SECONDS));

        // 3. Unknown-reset chatgpt-plan rechecked -> clears chatgpt-plan ONLY; claude-plan status & both turns stay alive!
        var recheckCodexReq = JSON.readValue(
                JSON.writeValueAsString(Map.of("plans", plansPayload, "rechecked", List.of("chatgpt-plan"))),
                PlanDesktopController.PlansRequest.class);
        assertEquals(204, desktopController.replacePlans("ctrl-f8", recheckCodexReq).getStatusCode().value());

        JsonNode snapAfterCodexRecheck = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertFalse(snapAfterCodexRecheck.path("chatgpt-plan").path("usageLimited").asBoolean(true),
                "rechecked:[chatgpt-plan] must clear unknown-reset usageLimited");
        assertTrue(snapAfterCodexRecheck.path("claude-plan").path("usageLimited").asBoolean(false),
                "rechecked:[chatgpt-plan] must not affect claude-plan usageLimited");
        assertEquals(futureReset, snapAfterCodexRecheck.path("claude-plan").path("usageLimitResetAt").asLong(0L),
                "rechecked:[chatgpt-plan] must not affect claude-plan usageLimitResetAt");

        // 4. Known-reset claude-plan rechecked -> clears claude-plan too; both running conversations STILL finish normally!
        var recheckClaudeReq = JSON.readValue(
                JSON.writeValueAsString(Map.of("plans", plansPayload, "rechecked", List.of("claude-plan"))),
                PlanDesktopController.PlansRequest.class);
        assertEquals(204, desktopController.replacePlans("ctrl-f8", recheckClaudeReq).getStatusCode().value());

        JsonNode snapAfterClaudeRecheck = JSON.valueToTree(selection.snapshot()).path("accounts");
        assertFalse(snapAfterClaudeRecheck.path("claude-plan").path("usageLimited").asBoolean(true),
                "rechecked:[claude-plan] must clear known-reset usageLimited");
        assertTrue(snapAfterClaudeRecheck.path("claude-plan").path("usageLimitResetAt").isMissingNode(),
                "rechecked:[claude-plan] must omit usageLimitResetAt");

        // Both concurrent conversations complete cleanly (ZERO processes killed!)
        Response<AiMessage> codexResp = codexDone.get(5, TimeUnit.SECONDS);
        Response<AiMessage> claudeResp = claudeDone.get(5, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, codexResp.finishReason());
        assertEquals("codex-a-codex-b", codexResp.content().text());
        assertEquals(FinishReason.STOP, claudeResp.finishReason());
        assertEquals("claude-a-claude-b", claudeResp.content().text());
    }
}
