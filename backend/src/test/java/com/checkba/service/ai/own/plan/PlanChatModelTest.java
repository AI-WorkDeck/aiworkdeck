// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PlanChatModelTest {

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
        // 同一 JVM 里前面的测试可能在这条线程上留下用户号，会改变会话归属
        ProjectContextHolder.clear();
        Files.createDirectories(SCRATCH_BASE);
        testDir = SCRATCH_BASE.resolve("chatmodel-" + UUID.randomUUID());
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
        // Use 120ms batch window in tests so batching is exercised deterministically and fast
        manager = new PlanConversationManager(
                planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint,
                Duration.ofMillis(120), () -> mcpUrl);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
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

    @Test
    void codexBatchesTwoToolsWithinWindowResumesLiveTurnMergesReminderAndExecutesEachOnce() throws Exception {
        Path logFile = testDir.resolve("codex-batch-log.json");
        Path codexScript = writeScript("fake_codex_batch.py", """
                import json, sys, threading, urllib.request

                state = {"thread_starts": 0, "mcp_results": []}
                threads = {}

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                def mcp_post(url, auth, payload):
                    req = urllib.request.Request(url, data=json.dumps(payload).encode(), method="POST")
                    req.add_header("Content-Type", "application/json")
                    req.add_header("Authorization", auth)
                    with urllib.request.urlopen(req, timeout=15) as resp:
                        return json.loads(resp.read().decode())

                def run_turn(tid, turn_id):
                    cfg = threads[tid]
                    results = [None, None]
                    def call_one(idx, name, arg_id):
                        r = mcp_post(cfg["url"], cfg["auth"], {
                            "jsonrpc": "2.0", "id": idx + 10, "method": "tools/call",
                            "params": {"name": name, "arguments": {"id": arg_id}}
                        })
                        results[idx] = r["result"]["content"][0]["text"]
                    t1 = threading.Thread(target=call_one, args=(0, "read_doc", 1))
                    t2 = threading.Thread(target=call_one, args=(1, "search_clause", 2))
                    t1.start(); t2.start()
                    t1.join(); t2.join()
                    state["mcp_results"] = results
                    with open(r"%s", "w") as f:
                        json.dump(state, f)
                    emit({"method": "item/agentMessage/delta", "params": {"threadId": tid, "delta": "DONE:" + results[0] + "|" + results[1]}})
                    emit({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": turn_id, "status": "completed"}}})

                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        state["thread_starts"] += 1
                        tid = f"thr_{state['thread_starts']}"
                        awd = msg["params"]["config"]["mcp_servers"]["awd"]
                        threads[tid] = {"url": awd["url"], "auth": awd["http_headers"]["Authorization"]}
                        emit({"id": mid, "result": {"thread": {"id": tid}}})
                    elif m == "turn/start":
                        tid = msg["params"]["threadId"]
                        emit({"id": mid, "result": {"turn": {"id": "turn_1", "status": "inProgress"}}})
                        threading.Thread(target=run_turn, args=(tid, "turn_1"), daemon=True).start()
                """.formatted(logFile.toString()));

        registerPrograms(codexScript, null);
        PlanChatModel model = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-codex-batch", 1L, 10L));

        List<ToolSpecification> tools = List.of(toolSpec("read_doc"), toolSpec("search_clause"));
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from("You are a legal assistant."));
        messages.add(UserMessage.from("Check both clauses"));

        // Round 1: expect BOTH tools batched into one AiMessage
        Response<AiMessage> r1 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.TOOL_EXECUTION, r1.finishReason());
        assertEquals(2, r1.content().toolExecutionRequests().size());

        // Simulate AgentOrchestrator executing each tool ONCE + inserting a trailing system reminder
        Map<String, AtomicInteger> execCounts = new ConcurrentHashMap<>();
        messages.add(r1.content());
        for (ToolExecutionRequest req : r1.content().toolExecutionRequests()) {
            execCounts.computeIfAbsent(req.name(), k -> new AtomicInteger()).incrementAndGet();
            messages.add(ToolExecutionResultMessage.from(req, "RES-" + req.name()));
        }
        messages.add(UserMessage.from("[系统提醒] 请引用具体条款"));

        // Round 2: resumes the SAME live Codex turn and finishes
        Response<AiMessage> r2 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, r2.finishReason());
        assertTrue(r2.content().text().contains("RES-read_doc"));
        assertTrue(r2.content().text().contains("RES-search_clause"));
        assertTrue(r2.content().text().contains("[系统提醒] 请引用具体条款"));

        // Each tool executed exactly once, and thread/start was called only once (true live resume)
        assertEquals(1, execCounts.get("read_doc").get());
        assertEquals(1, execCounts.get("search_clause").get());
        JsonNode log = JSON.readTree(Files.readString(logFile, StandardCharsets.UTF_8));
        assertEquals(1, log.path("thread_starts").asInt());
    }

    @Test
    void claudeHandlesSequentialMcpCallsForTwoToolBatchWithAndWithoutMetaToolUseId() throws Exception {
        for (boolean sendMeta : new boolean[]{true, false}) {
            Path claudeScript = writeScript("fake_claude_seq_" + sendMeta + ".py", """
                    import json, os, sys, urllib.request

                    args = sys.argv[1:]
                    mcp_cfg = json.load(open(args[args.index("--mcp-config") + 1]))
                    url = mcp_cfg["mcpServers"]["awd"]["url"]
                    token = os.environ["AWD_MCP_TOKEN"]
                    send_meta = %s

                    def emit(obj):
                        sys.stdout.write(json.dumps(obj) + "\\n")
                        sys.stdout.flush()

                    def call_mcp(req_id, name, arguments, tool_use_id):
                        params = {"name": name, "arguments": arguments}
                        if send_meta:
                            params["_meta"] = {"claudecode/toolUseId": tool_use_id}
                        body = json.dumps({"jsonrpc": "2.0", "id": req_id, "method": "tools/call", "params": params}).encode()
                        req = urllib.request.Request(url, data=body, method="POST")
                        req.add_header("Content-Type", "application/json")
                        req.add_header("Authorization", "Bearer " + token)
                        with urllib.request.urlopen(req, timeout=15) as resp:
                            return json.loads(resp.read().decode())["result"]["content"][0]["text"]

                    emit({"type": "system", "subtype": "init"})
                    _ = sys.stdin.readline()
                    # Emit assistant message with TWO tool uses in one batch
                    emit({"type": "assistant", "message": {
                        "stop_reason": "tool_use",
                        "content": [
                            {"type": "tool_use", "id": "tu_first", "name": "mcp__awd__read_doc", "input": {"id": 1}},
                            {"type": "tool_use", "id": "tu_second", "name": "mcp__awd__read_doc", "input": {"id": 2}}
                        ]
                    }})
                    # Claude calls tool #1 FIRST and ONLY calls tool #2 AFTER tool #1 returns!
                    r1 = call_mcp(1, "read_doc", {"id": 1}, "tu_first")
                    r2 = call_mcp(2, "read_doc", {"id": 2}, "tu_second")
                    emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "CLAUDE:" + r1 + "+" + r2}}})
                    emit({"type": "result", "subtype": "success", "is_error": False})
                    """.formatted(sendMeta ? "True" : "False"));

            registerPrograms(null, claudeScript);
            String convId = "conv-claude-seq-" + sendMeta;
            PlanChatModel model = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                    () -> new PlanConversationManager.ConversationScope(convId, 2L, 20L));

            List<ToolSpecification> tools = List.of(toolSpec("read_doc"));
            List<ChatMessage> messages = new ArrayList<>();
            messages.add(UserMessage.from("Read 1 and 2"));

            Response<AiMessage> r1 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
            assertEquals(FinishReason.TOOL_EXECUTION, r1.finishReason());
            assertEquals(2, r1.content().toolExecutionRequests().size());

            AtomicInteger execCount = new AtomicInteger();
            messages.add(r1.content());
            for (ToolExecutionRequest req : r1.content().toolExecutionRequests()) {
                int n = execCount.incrementAndGet();
                messages.add(ToolExecutionResultMessage.from(req, "DOC-" + n));
            }

            // Round 2 returns final text directly — tool #2 gets buffered result without a 3rd round!
            Response<AiMessage> r2 = callStreaming(model, messages, tools).get(10, TimeUnit.SECONDS);
            assertEquals(FinishReason.STOP, r2.finishReason());
            assertEquals("CLAUDE:DOC-1+DOC-2", r2.content().text());
            assertEquals(2, execCount.get());
        }
    }

    @Test
    void confirmationReleaseStartsFreshSessionWithFullHistoryForCodexAndClaude() throws Exception {
        // --- 1. Codex: release after tool call -> fresh thread with thread/inject_items ---
        Path codexLog = testDir.resolve("codex-fresh.json");
        Path codexScript = writeScript("fake_codex_confirm.py", """
                import json, sys, threading, urllib.request

                state = {"thread_starts": 0, "injected": [], "tokens": []}
                threads = {}

                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()

                def mcp_call(url, auth):
                    req = urllib.request.Request(url, data=json.dumps({
                        "jsonrpc": "2.0", "id": 1, "method": "tools/call",
                        "params": {"name": "delete_file", "arguments": {"id": 7}}
                    }).encode(), method="POST")
                    req.add_header("Content-Type", "application/json")
                    req.add_header("Authorization", auth)
                    try:
                        urllib.request.urlopen(req, timeout=15).read()
                    except Exception:
                        pass

                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        state["thread_starts"] += 1
                        tid = f"thr_{state['thread_starts']}"
                        awd = msg["params"]["config"]["mcp_servers"]["awd"]
                        state["tokens"].append(awd["http_headers"]["Authorization"])
                        threads[tid] = {"url": awd["url"], "auth": awd["http_headers"]["Authorization"]}
                        emit({"id": mid, "result": {"thread": {"id": tid}}})
                    elif m == "thread/inject_items":
                        state["injected"] = msg["params"]["items"]
                        emit({"id": mid, "result": {}})
                    elif m == "turn/start":
                        tid = msg["params"]["threadId"]
                        emit({"id": mid, "result": {"turn": {"id": "turn_" + tid, "status": "inProgress"}}})
                        with open(r"%s", "w") as f:
                            json.dump(state, f)
                        if tid == "thr_1":
                            threading.Thread(target=mcp_call, args=(threads[tid]["url"], threads[tid]["auth"]), daemon=True).start()
                        else:
                            emit({"method": "item/agentMessage/delta", "params": {"threadId": tid, "delta": "RECOVERED-CODEX"}})
                            emit({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": "turn_" + tid, "status": "completed"}}})
                    elif m == "turn/interrupt":
                        emit({"id": mid, "result": {}})
                """.formatted(codexLog.toString()));

        // --- 2. Claude: release after tool call -> fresh process with full history in user message ---
        Path claudeLog = testDir.resolve("claude-fresh.json");
        Path claudeScript = writeScript("fake_claude_confirm.py", """
                import json, os, sys
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                user_msg = json.loads(line)
                content_text = " ".join(b.get("text", "") for b in user_msg["message"]["content"] if b.get("type") == "text")
                if "<conversation_history>" not in content_text:
                    emit({"type": "assistant", "message": {
                        "stop_reason": "tool_use",
                        "content": [{"type": "tool_use", "id": "tu_del", "name": "mcp__awd__delete_file", "input": {"id": 7}}]
                    }})
                    sys.stdin.readline()
                else:
                    with open(r"%s", "w") as f:
                        json.dump({"content": content_text, "token": os.environ.get("AWD_MCP_TOKEN")}, f)
                    emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "RECOVERED-CLAUDE"}}})
                    emit({"type": "result", "subtype": "success", "is_error": False})
                """.formatted(claudeLog.toString()));

        registerPrograms(codexScript, claudeScript);
        List<ToolSpecification> tools = List.of(toolSpec("delete_file"));

        // Exercise Codex confirmation-card flow
        PlanChatModel codexModel = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-confirm-codex", 1L, 10L));
        List<ChatMessage> cMsgs = new ArrayList<>();
        cMsgs.add(UserMessage.from("Delete draft 7"));
        Response<AiMessage> cr1 = callStreaming(codexModel, cMsgs, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.TOOL_EXECUTION, cr1.finishReason());
        assertEquals(1, mcpRegistry.activeCount());

        // Confirmation card ends run -> release(userId, conversationId) revokes token immediately!
        codexModel.release(1L, "conv-confirm-codex");
        assertEquals(0, mcpRegistry.activeCount());

        // User confirms (or cancels) -> next round sends full history
        cMsgs.add(cr1.content());
        cMsgs.add(ToolExecutionResultMessage.from(cr1.content().toolExecutionRequests().get(0), "Deleted draft 7"));
        Response<AiMessage> cr2 = callStreaming(codexModel, cMsgs, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, cr2.finishReason());
        assertEquals("RECOVERED-CODEX", cr2.content().text());

        JsonNode cLog = JSON.readTree(Files.readString(codexLog, StandardCharsets.UTF_8));
        assertEquals(2, cLog.path("thread_starts").asInt());
        assertNotEquals(cLog.path("tokens").get(0).asText(), cLog.path("tokens").get(1).asText());
        String injectedStr = cLog.path("injected").toString();
        assertTrue(injectedStr.contains("Delete draft 7"));
        assertTrue(injectedStr.contains("Deleted draft 7"));

        // Exercise Claude confirmation-card flow
        PlanChatModel claudeModel = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-confirm-claude", 1L, 10L));
        List<ChatMessage> clMsgs = new ArrayList<>();
        clMsgs.add(UserMessage.from("Delete draft 7"));
        Response<AiMessage> clr1 = callStreaming(claudeModel, clMsgs, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.TOOL_EXECUTION, clr1.finishReason());
        claudeModel.release(1L, "conv-confirm-claude");
        assertEquals(0, mcpRegistry.activeCount());

        clMsgs.add(clr1.content());
        clMsgs.add(ToolExecutionResultMessage.from(clr1.content().toolExecutionRequests().get(0), "User confirmed deletion of draft 7"));
        Response<AiMessage> clr2 = callStreaming(claudeModel, clMsgs, tools).get(10, TimeUnit.SECONDS);
        assertEquals(FinishReason.STOP, clr2.finishReason());
        assertEquals("RECOVERED-CLAUDE", clr2.content().text());

        JsonNode clLog = JSON.readTree(Files.readString(claudeLog, StandardCharsets.UTF_8));
        assertTrue(clLog.path("content").asText().contains("Delete draft 7"));
        assertTrue(clLog.path("content").asText().contains("User confirmed deletion of draft 7"));
    }

    @Test
    void stopAndUserRejectionNeverExecuteTools() throws Exception {
        Path codexScript = writeScript("fake_codex_stop.py", """
                import json, sys, threading, urllib.request
                threads = {}
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                def call_mcp(url, auth):
                    req = urllib.request.Request(url, data=json.dumps({
                        "jsonrpc": "2.0", "id": 1, "method": "tools/call",
                        "params": {"name": "delete_file", "arguments": {"id": 9}}
                    }).encode(), method="POST")
                    req.add_header("Content-Type", "application/json")
                    req.add_header("Authorization", auth)
                    try:
                        urllib.request.urlopen(req, timeout=15).read()
                    except Exception:
                        pass
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        awd = msg["params"]["config"]["mcp_servers"]["awd"]
                        threads["thr_stop"] = {"url": awd["url"], "auth": awd["http_headers"]["Authorization"]}
                        emit({"id": mid, "result": {"thread": {"id": "thr_stop"}}})
                    elif m == "turn/start":
                        emit({"id": mid, "result": {"turn": {"id": "t_stop", "status": "inProgress"}}})
                        threading.Thread(target=call_mcp, args=(threads["thr_stop"]["url"], threads["thr_stop"]["auth"]), daemon=True).start()
                    elif m == "turn/interrupt":
                        emit({"id": mid, "result": {}})
                """);

        registerPrograms(codexScript, null);
        // Use longer 2s batch window so Stop cancels BEFORE batch flushes!
        PlanConversationManager slowBatchManager = new PlanConversationManager(
                planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint,
                Duration.ofSeconds(2), () -> mcpUrl);
        try {
            PlanChatModel model = slowBatchManager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                    () -> new PlanConversationManager.ConversationScope("conv-stop", 1L, 10L));

            AtomicInteger toolExecutions = new AtomicInteger();
            AtomicInteger errorCount = new AtomicInteger();
            AtomicReference<Throwable> errRef = new AtomicReference<>();

            Runnable cancel = model.generateWithCanceller(
                    List.of(UserMessage.from("Delete file 9")),
                    List.of(toolSpec("delete_file")),
                    new StreamingResponseHandler<>() {
                        @Override public void onNext(String token) { }
                        @Override public void onComplete(Response<AiMessage> response) {
                            if (response.content().hasToolExecutionRequests()) {
                                toolExecutions.incrementAndGet();
                            }
                        }
                        @Override public void onError(Throwable error) {
                            errorCount.incrementAndGet();
                            errRef.set(error);
                        }
                    });

            Thread.sleep(150); // MCP call arrives, batch timer is pending
            cancel.run();
            Thread.sleep(200);

            assertEquals(0, toolExecutions.get(), "Stopped run must NEVER deliver tools for execution");
            assertEquals(1, errorCount.get());
            assertInstanceOf(IOException.class, errRef.get());
            assertEquals("Canceled", errRef.get().getMessage());
            assertEquals(0, mcpRegistry.activeCount());
            assertEquals(0, slowBatchManager.activeSessionCount());

            // User rejection scenario: dedicated fresh counter starting at 0; orchestrator receives destructive
            // tool request, rejects it (0 executions), calls release(userId, conversationId), and token is revoked.
            AtomicInteger rejectedToolExecutions = new AtomicInteger(0);
            PlanChatModel fastModel = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                    () -> new PlanConversationManager.ConversationScope("conv-reject", 1L, 10L));
            List<ChatMessage> rejectMsgs = new ArrayList<>(List.of(UserMessage.from("Delete file 9")));
            Response<AiMessage> rr1 = callStreaming(fastModel, rejectMsgs, List.of(toolSpec("delete_file")))
                    .get(10, TimeUnit.SECONDS);
            assertEquals(FinishReason.TOOL_EXECUTION, rr1.finishReason());
            assertEquals("delete_file", rr1.content().toolExecutionRequests().get(0).name());
            // User rejects -> tool is NEVER executed; run ends via release(userId, conversationId)
            fastModel.release(1L, "conv-reject");
            assertEquals(0, mcpRegistry.activeCount());
            assertEquals(0, manager.activeSessionCount());
            assertEquals(0, rejectedToolExecutions.get());
        } finally {
            slowBatchManager.releaseAll();
        }
    }

    @Test
    void twoConcurrentConversationsAndUsersStayStrictlyIsolated() throws Exception {
        Path claudeScript = writeScript("fake_claude_concurrent.py", """
                import json, os, sys, urllib.request
                args = sys.argv[1:]
                mcp_cfg = json.load(open(args[args.index("--mcp-config") + 1]))
                url = mcp_cfg["mcpServers"]["awd"]["url"]
                token = os.environ["AWD_MCP_TOKEN"]
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                prompt = json.loads(line)["message"]["content"][0]["text"]
                tool_name = "tool_a" if "ALPHA" in prompt else "tool_b"
                emit({"type": "assistant", "message": {
                    "stop_reason": "tool_use",
                    "content": [{"type": "tool_use", "id": "tu_" + tool_name, "name": "mcp__awd__" + tool_name, "input": {"id": 1}}]
                }})
                req = urllib.request.Request(url, data=json.dumps({
                    "jsonrpc": "2.0", "id": 1, "method": "tools/call",
                    "params": {"name": tool_name, "arguments": {"id": 1}, "_meta": {"claudecode/toolUseId": "tu_" + tool_name}}
                }).encode(), method="POST")
                req.add_header("Content-Type", "application/json")
                req.add_header("Authorization", "Bearer " + token)
                res = json.loads(urllib.request.urlopen(req, timeout=15).read().decode())["result"]["content"][0]["text"]
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": prompt + "=>" + res}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """);

        registerPrograms(null, claudeScript);
        PlanChatModel modelA = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-shared-id", 101L, 1L));
        PlanChatModel modelB = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-opus-5-6",
                () -> new PlanConversationManager.ConversationScope("conv-shared-id", 202L, 2L));

        List<ChatMessage> msgsA = new ArrayList<>(List.of(UserMessage.from("ALPHA")));
        List<ChatMessage> msgsB = new ArrayList<>(List.of(UserMessage.from("BETA")));

        CompletableFuture<Response<AiMessage>> a1 = callStreaming(modelA, msgsA, List.of(toolSpec("tool_a")));
        CompletableFuture<Response<AiMessage>> b1 = callStreaming(modelB, msgsB, List.of(toolSpec("tool_b")));

        Response<AiMessage> ra1 = a1.get(10, TimeUnit.SECONDS);
        Response<AiMessage> rb1 = b1.get(10, TimeUnit.SECONDS);
        assertEquals("tool_a", ra1.content().toolExecutionRequests().get(0).name());
        assertEquals("tool_b", rb1.content().toolExecutionRequests().get(0).name());
        assertEquals(2, mcpRegistry.activeCount());

        msgsA.add(ra1.content());
        msgsA.add(ToolExecutionResultMessage.from(ra1.content().toolExecutionRequests().get(0), "SECRET-A"));
        msgsB.add(rb1.content());
        msgsB.add(ToolExecutionResultMessage.from(rb1.content().toolExecutionRequests().get(0), "SECRET-B"));

        // Start User B's Round 2 while releasing User A mid-flight: User B must still finish cleanly
        CompletableFuture<Response<AiMessage>> rb2Future = callStreaming(modelB, msgsB, List.of(toolSpec("tool_b")));
        modelA.release(101L, "conv-shared-id");
        Response<AiMessage> rb2 = rb2Future.get(10, TimeUnit.SECONDS);
        assertEquals("BETA=>SECRET-B", rb2.content().text());
        assertEquals(0, mcpRegistry.activeCount());
    }

    @Test
    void forwardsBase64ImagesAndOneShotRunsIsolated() throws Exception {
        Path codexImgFile = testDir.resolve("codex-img.json");
        Path codexScript = writeScript("fake_codex_img.py", """
                import json, sys
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                for raw in sys.stdin:
                    msg = json.loads(raw)
                    m, mid = msg.get("method"), msg.get("id")
                    if m == "initialize":
                        emit({"id": mid, "result": {}})
                    elif m == "thread/start":
                        emit({"id": mid, "result": {"thread": {"id": "thr_img"}}})
                    elif m == "turn/start":
                        with open(r"%s", "w") as f:
                            json.dump(msg["params"]["input"], f)
                        emit({"id": mid, "result": {"turn": {"id": "t_img", "status": "inProgress"}}})
                        emit({"method": "item/agentMessage/delta", "params": {"threadId": "thr_img", "delta": "SAW-CODEX-IMG"}})
                        emit({"method": "turn/completed", "params": {"threadId": "thr_img", "turn": {"id": "t_img", "status": "completed"}}})
                """.formatted(codexImgFile.toString()));

        Path claudeImgFile = testDir.resolve("claude-img.json");
        Path claudeScript = writeScript("fake_claude_img.py", """
                import json, sys
                def emit(obj):
                    sys.stdout.write(json.dumps(obj) + "\\n")
                    sys.stdout.flush()
                emit({"type": "system", "subtype": "init"})
                line = sys.stdin.readline()
                with open(r"%s", "w") as f:
                    f.write(line)
                emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": "SAW-CLAUDE-IMG"}}})
                emit({"type": "result", "subtype": "success", "is_error": False})
                """.formatted(claudeImgFile.toString()));

        registerPrograms(codexScript, claudeScript);
        Image png = Image.builder().base64Data("iVBORw0KGgo=").mimeType("image/png").build();
        UserMessage um = UserMessage.from(TextContent.from("Read scan"), ImageContent.from(png));

        PlanChatModel codexOneShot = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6-luna").oneShot();
        Response<AiMessage> rCodex = callStreaming(codexOneShot, List.of(um), List.of()).get(10, TimeUnit.SECONDS);
        assertEquals("SAW-CODEX-IMG", rCodex.content().text());
        JsonNode codexInput = JSON.readTree(Files.readString(codexImgFile, StandardCharsets.UTF_8));
        assertEquals("text", codexInput.get(0).path("type").asText());
        assertEquals("Read scan", codexInput.get(0).path("text").asText());
        assertEquals("image", codexInput.get(1).path("type").asText());
        assertEquals("data:image/png;base64,iVBORw0KGgo=", codexInput.get(1).path("url").asText());

        PlanChatModel claudeOneShot = manager.modelFor(PlanProvider.CLAUDE_PLAN, "claude-haiku-5-5").oneShot();
        Response<AiMessage> rClaude = callStreaming(claudeOneShot, List.of(um), List.of()).get(10, TimeUnit.SECONDS);
        assertEquals("SAW-CLAUDE-IMG", rClaude.content().text());
        JsonNode claudeInput = JSON.readTree(Files.readString(claudeImgFile, StandardCharsets.UTF_8));
        JsonNode claudeBlocks = claudeInput.path("message").path("content");
        assertEquals("text", claudeBlocks.get(0).path("type").asText());
        assertEquals("image", claudeBlocks.get(1).path("type").asText());
        assertEquals("image/png", claudeBlocks.get(1).path("source").path("media_type").asText());
        assertEquals("iVBORw0KGgo=", claudeBlocks.get(1).path("source").path("data").asText());
        assertEquals(0, manager.activeSessionCount());
    }

    private static final String CODEX_ONE_TOOL = """
            import json, sys, threading, urllib.request
            starts = 0
            def emit(o):
                sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
            def run(tid, awd):
                req = urllib.request.Request(awd["url"], method="POST", data=json.dumps({"jsonrpc": "2.0", "id": 1,
                    "method": "tools/call", "params": {"name": "read_doc", "arguments": {"id": 1}}}).encode(),
                    headers={"Content-Type": "application/json", "Authorization": awd["http_headers"]["Authorization"]})
                try:
                    with urllib.request.urlopen(req, timeout=15) as r: r.read()
                except Exception: pass
                emit({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": "t", "status": "completed"}}})
            for raw in sys.stdin:
                msg = json.loads(raw)
                m, mid = msg.get("method"), msg.get("id")
                if m == "thread/start":
                    starts += 1
                    open(r"%s", "w").write(str(starts))
                    awd = msg["params"]["config"]["mcp_servers"]["awd"]
                    emit({"id": mid, "result": {"thread": {"id": "thr_%%d" %% starts}}})
                elif m == "turn/start":
                    emit({"id": mid, "result": {"turn": {"id": "t", "status": "inProgress"}}})
                    threading.Thread(target=run, args=(msg["params"]["threadId"], awd), daemon=True).start()
                elif mid is not None: emit({"id": mid, "result": {}})
            """;

    @Test
    void aOneOffCallThatAsksForAToolLeavesNoSessionOrTokenBehind() throws Exception {
        registerPrograms(writeScript("codex_one_off.py", CODEX_ONE_TOOL.formatted(testDir.resolve("starts"))), null);
        PlanChatModel model = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol"); // no chat behind it

        Response<AiMessage> r = callStreaming(model, List.of(UserMessage.from("summarize")), List.of(toolSpec("read_doc")))
                .get(10, TimeUnit.SECONDS);

        assertEquals(1, r.content().toolExecutionRequests().size());
        assertEquals(0, manager.activeSessionCount());
        assertEquals(0, mcpRegistry.activeCount());
    }

    @Test
    void aCallMadeInsideAToolNeverTakesOverTheChatItsThreadBelongsTo() {
        ToolContextHolder.set(new ToolContext(7L, "parent-chat", 3L, "m", List.of(), java.util.Set.of(), "run", java.util.Set.of(), () -> false, null, null));
        try {
            PlanConversationManager.ConversationScope scope = PlanConversationManager.resolveScope(false, null);
            assertTrue(scope.conversationId().startsWith("ephemeral-"), scope.conversationId());
            assertEquals(3L, scope.userId());
            assertEquals(7L, scope.projectId());
        } finally {
            ToolContextHolder.clear();
        }
    }

    @Test
    void aChangedToolListOpensANewSessionInsteadOfResumingOneThatOffersTheOldTools() throws Exception {
        Path starts = testDir.resolve("starts");
        registerPrograms(writeScript("codex_tools_changed.py", CODEX_ONE_TOOL.formatted(starts)), null);
        PlanChatModel model = manager.modelFor(PlanProvider.CHATGPT_PLAN, "gpt-6.2-sol",
                () -> new PlanConversationManager.ConversationScope("conv-tools", 1L, 10L));
        List<ChatMessage> messages = new ArrayList<>(List.of(UserMessage.from("go")));
        Response<AiMessage> first = callStreaming(model, messages, List.of(toolSpec("read_doc"))).get(10, TimeUnit.SECONDS);
        messages.add(first.content());
        messages.add(ToolExecutionResultMessage.from(first.content().toolExecutionRequests().get(0), "text"));

        callStreaming(model, messages, List.of(toolSpec("read_doc"), toolSpec("search"))).get(10, TimeUnit.SECONDS);

        assertEquals("2", Files.readString(starts).trim());
        assertEquals(1, manager.activeSessionCount(), "the old session is closed");
        assertEquals(1, mcpRegistry.activeCount(), "and its token with it");
    }

    @Test
    void aProxyInTheEnvironmentNeverGetsTheToolRequests() {
        Map<String, String> env = new java.util.HashMap<>(Map.of("NO_PROXY", "corp.example", "HTTPS_PROXY", "http://proxy:1"));
        PlanProcessSupport.keepLoopbackOffProxy(env);
        assertEquals("corp.example,127.0.0.1,localhost", env.get("NO_PROXY"));
        assertEquals("127.0.0.1,localhost", env.get("no_proxy"));
        assertEquals("http://proxy:1", env.get("HTTPS_PROXY"));
    }
}
