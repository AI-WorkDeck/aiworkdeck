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
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Whole chat turns on a monthly plan: the real orchestrator, routing and sessions, with a scripted stand-in for the
 * official program that fetches its tools back from this process. Official AI is a server that must stay silent.
 */
class AgentOrchestratorPlanTurnTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PYTHON3 = Files.isExecutable(Path.of("/opt/homebrew/bin/python3"))
            ? "/opt/homebrew/bin/python3" : "/usr/bin/python3";
    private static final String CHILD = "CHILD_TASK";

    /** What the stand-in does is one line in {@code mode}: answer | tool NAME ARGS | hang | fail. It writes down what happened in {@code calls}. */
    private static final String COMMON = """
            import json, os, sys, threading, time, urllib.request
            base = os.path.dirname(os.path.abspath(__file__))
            def log(line):
                with open(os.path.join(base, "calls"), "a") as f: f.write(line + "\\n")
            def emit(o):
                sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
            def mode_for(text):
                if "CHILD_TASK" in text: return ["answer"]
                with open(os.path.join(base, "mode")) as f: return f.read().strip().split(" ", 2)
            def call(url, auth, name, args, meta=None):
                params = {"name": name, "arguments": args}
                if meta: params["_meta"] = {"claudecode/toolUseId": meta}
                req = urllib.request.Request(url, method="POST",
                    data=json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": params}).encode(),
                    headers={"Content-Type": "application/json", "Authorization": auth})
                try:
                    with urllib.request.urlopen(req, timeout=20) as r:
                        return json.loads(r.read().decode())["result"]["content"][0]["text"]
                except Exception as e:
                    return "refused " + type(e).__name__
            """;

    private static final String CODEX = COMMON + """
            threads = {}
            def run(tid, text):
                def say(t): emit({"method": "item/agentMessage/delta", "params": {"threadId": tid, "delta": t}})
                def end(turn): emit({"method": "turn/completed", "params": {"threadId": tid, "turn": dict(turn, id="t")}})
                mode = mode_for(text)
                if mode[0] == "hang":
                    say("PARTIAL"); return
                if mode[0] == "fail":
                    end({"status": "failed", "error": {"message": "no", "codexErrorInfo": "serverOverloaded"}}); return
                if mode[0] == "tool":
                    got = call(threads[tid]["url"], threads[tid]["http_headers"]["Authorization"], mode[1], json.loads(mode[2]))
                    log("got " + got); say("ANSWER after " + got)
                else:
                    say("CHILD_ANSWER" if "CHILD_TASK" in text else "ANSWER")
                end({"status": "completed"})
            for raw in sys.stdin:
                msg = json.loads(raw)
                m, mid, p = msg.get("method"), msg.get("id"), msg.get("params") or {}
                if m == "initialize": emit({"id": mid, "result": {}})
                elif m == "model/list":
                    emit({"id": mid, "result": {"data": [{"model": "gpt-6.2-sol", "displayName": "GPT-6.2 Sol", "isDefault": True}], "nextCursor": None}})
                elif m == "thread/start":
                    tid = "thr_%d" % (len(threads) + 1)
                    threads[tid] = p["config"]["mcp_servers"].get("awd") if p.get("config", {}).get("mcp_servers") else None
                    emit({"id": mid, "result": {"thread": {"id": tid}}})
                elif m == "turn/start":
                    text = "".join(i.get("text", "") for i in p["input"])
                    log("start " + json.dumps(text))
                    emit({"id": mid, "result": {"turn": {"id": "t", "status": "inProgress"}}})
                    threading.Thread(target=run, args=(p["threadId"], text), daemon=True).start()
                elif m == "turn/interrupt":
                    log("stopped"); emit({"id": mid, "result": {}})
                elif mid is not None: emit({"id": mid, "result": {}})
            """;

    private static final String CLAUDE = COMMON + """
            def say(t): emit({"type": "stream_event", "event": {"type": "content_block_delta", "delta": {"type": "text_delta", "text": t}}})
            emit({"type": "system", "subtype": "init"})
            text = sys.stdin.readline()
            log("start " + text.strip())
            mode = mode_for(text)
            if mode[0] == "hang":
                with open(os.path.join(base, "pid"), "w") as f: f.write(str(os.getpid()))
                say("PARTIAL"); time.sleep(120)
            if mode[0] == "fail":
                emit({"type": "result", "is_error": True, "api_error_status": 529, "result": "overloaded_error"}); sys.exit(0)
            if mode[0] == "tool":
                args = json.loads(mode[2])
                emit({"type": "assistant", "message": {"stop_reason": "tool_use", "content": [
                    {"type": "tool_use", "id": "tu_1", "name": "mcp__awd__" + mode[1], "input": args}]}})
                cfg = json.load(open(sys.argv[sys.argv.index("--mcp-config") + 1]))
                got = call(cfg["mcpServers"]["awd"]["url"], "Bearer " + os.environ["AWD_MCP_TOKEN"], mode[1], args, "tu_1")
                log("got " + got); say("ANSWER after " + got)
            else:
                say("CHILD_ANSWER" if "CHILD_TASK" in text else "ANSWER")
            emit({"type": "result", "subtype": "success", "is_error": False})
            """;

    @TempDir Path dir;
    private HttpServer official, mcp;
    private final AtomicInteger officialRequests = new AtomicInteger();
    private PlanPrograms programs;
    private CodexAppServer codex;
    private ClaudeProcess claude;
    private PlanMcpRegistry registry;
    private PlanConversationManager sessions;
    private OwnAiSelection selection;
    private ChatModelFactory factory;
    private ToolRegistry tools;
    private AgentOrchestrator orchestrator;
    private final List<String> events = new CopyOnWriteArrayList<>(), data = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        official = server("/", exchange -> {
            officialRequests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        programs = new PlanPrograms();
        codex = new CodexAppServer(programs);
        claude = new ClaudeProcess(programs);
        registry = new PlanMcpRegistry();
        PlanMcpEndpoint endpoint = new PlanMcpEndpoint(registry, JSON, Duration.ofSeconds(20));
        mcp = server(PlanMcpEndpoint.PATH, exchange -> {
            PlanMcpEndpoint.HttpReply reply = endpoint.handlePost(
                    exchange.getRemoteAddress().getAddress().getHostAddress(),
                    exchange.getRequestHeaders().getFirst("Origin"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Mcp-Session-Id"),
                    exchange.getRequestBody().readAllBytes());
            reply.headers().forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
            byte[] out = reply.body() == null ? new byte[0] : JSON.writeValueAsBytes(reply.body());
            exchange.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) exchange.getResponseBody().write(out);
            exchange.close();
        });
        endpoint.setLocalPort(mcp.getAddress().getPort());
        sessions = new PlanConversationManager(programs, codex, claude, registry, endpoint);

        Files.writeString(dir.resolve("codex.py"), CODEX, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("claude.py"), CLAUDE, StandardCharsets.UTF_8);
        programs.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN, program("codex", "0.177.4"),
                PlanProvider.CLAUDE_PLAN, program("claude", "2.1.355")));

        Map<String, String> db = new HashMap<>();
        SystemSettingService saved = mock(SystemSettingService.class);
        when(saved.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(saved).set(anyString(), anyString());
        OwnAiAccounts accounts = new OwnAiAccounts();
        selection = new OwnAiSelection(accounts, saved, true, programs, codex);
        OwnAiRouting routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(20), programs, sessions);

        String officialUrl = "http://127.0.0.1:" + official.getAddress().getPort();
        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("fake-official");
        properties.getOpenRouter().setBaseUrl(officialUrl);
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        PlatformAiChannel platform = mock(PlatformAiChannel.class);
        when(platform.apiKey()).thenReturn("fake-official");
        when(platform.baseUrl(anyString())).thenReturn(officialUrl);
        when(platform.connection()).thenReturn(new PlatformAiKeyService.Resolved("fake-official", "f", null, "openrouter", officialUrl, null));
        factory = new ChatModelFactory(properties, settings, platform, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class), new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        factory.setOwnAiRoutingForTest(routing);

        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            data.add(String.valueOf((Object) inv.getArgument(2)));
            events.add(inv.getArgument(1));
            return null;
        }).when(sse).send(any(), any(), any());
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        when(messages.countByConversationId(any())).thenReturn(2L);
        when(messages.listByConversationId(any())).thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messages.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("hello"))));
        tools = mock(ToolRegistry.class);
        when(tools.getAllSpecifications(any(), any())).thenReturn(List.of(spec("read_document"), spec("move_to_trash")));
        when(tools.declaredReadToolNames()).thenReturn(Set.of("read_document"));
        when(tools.resolve(anyString())).thenReturn(Optional.empty());
        when(tools.requiresConfirmation("move_to_trash")).thenReturn(true);
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(Optional.empty());
        AiFailoverProperties failover = new AiFailoverProperties();
        failover.setEnabled(true);
        failover.setModels(List.of("qwen/qwen3.7-flash", "moonshotai/kimi-k3"));
        AiContextProperties context = new AiContextProperties();
        orchestrator = new AgentOrchestrator(factory, messages, sse, mock(TokenUsageService.class), assembler,
                tools, skills, mock(XmlToolCallParser.class), mock(MemoryPipelineService.class),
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
        orchestrator.setOfficialImageForTest(routing, new OfficialImagePermits(java.time.Clock.systemUTC(), programs));
    }

    @AfterEach
    void tearDown() {
        sessions.releaseAll();
        codex.shutdown();
        claude.stopAll();
        mcp.stop(0);
        official.stop(0);
    }

    private PlanPrograms.ProgramInfo program(String name, String version) throws IOException {
        Path home = Files.createDirectories(dir.resolve(name + "-home"));
        return new PlanPrograms.ProgramInfo(List.of(PYTHON3, "-u", dir.resolve(name + ".py").toString()),
                home.toString(), version, PlanPrograms.PlanState.OK);
    }

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name).build();
    }

    private static HttpServer server(String path, com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "fake-server"); t.setDaemon(true); return t; }));
        s.createContext(path, handler);
        s.start();
        return s;
    }

    private void program(String mode) throws IOException {
        Files.writeString(dir.resolve("mode"), mode, StandardCharsets.UTF_8);
    }

    private List<String> calls(String kind) throws IOException {
        Path log = dir.resolve("calls");
        if (!Files.exists(log)) return List.of();
        return Files.readAllLines(log, StandardCharsets.UTF_8).stream().filter(l -> l.startsWith(kind)).toList();
    }

    private void send(String conversation, String message) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversation);
        request.setMessage(message);
        request.setModel("auto");
        request.setMode("AGENT");
        orchestrator.handleUserMessage(request, 7L);
    }

    /** The turn is over, and with it the program's session and its key to the tools. */
    private void settle(String conversation) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (orchestrator.activeRunId(conversation) != null && System.nanoTime() < until) Thread.sleep(20);
        assertNull(orchestrator.activeRunId(conversation), "the run ended: " + events);
        assertEquals(0, sessions.activeSessionCount(), "no session outlives its turn");
        assertEquals(0, registry.activeCount(), "no tool key outlives its turn");
        assertEquals(0, officialRequests.get(), "official AI was never asked");
    }

    private String shown() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < events.size(); i++) if ("text_delta".equals(events.get(i))) text.append(data.get(i));
        return text.toString();
    }

    private String card() {
        int i = events.indexOf("ask_user");
        assertTrue(i >= 0, "a confirmation card is shown: " + events + data);
        return cn.hutool.json.JSONUtil.parseObj(data.get(i)).getStr("id");
    }

    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void anAnswerComesFromTheProgram(String plan) throws Exception {
        selection.setActive(plan);
        program("answer");
        send("plan-answer", "hello");
        settle("plan-answer");

        assertFalse(events.contains("error"), data.toString());
        assertTrue(shown().contains("ANSWER"), shown());
        assertEquals(1, calls("start").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void aToolRunsOnceHereAndTheSameSessionGoesOn(String plan) throws Exception {
        selection.setActive(plan);
        when(tools.execute(eq("read_document"), any(), any())).thenReturn(new ToolRegistry.ToolResult("CLAUSE_7", null, true));
        program("tool read_document {\"fileId\":\"12\"}");
        send("plan-tool", "hello");
        settle("plan-tool");

        assertFalse(events.contains("error"), data.toString());
        verify(tools, times(1)).execute(eq("read_document"), any(), any());
        assertTrue(shown().contains("ANSWER after") && shown().contains("CLAUSE_7"), shown());
        assertEquals(1, calls("start").size(), "the second round resumed the waiting session");
        assertTrue(calls("got").get(0).contains("CLAUSE_7"), calls("got").toString());
    }

    /** A tool that itself asks the AI (a helper working on part of the job) must not take over the chat's session. */
    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void aHelperInsideAToolLeavesTheChatsSessionAlone(String plan) throws Exception {
        selection.setActive(plan);
        when(tools.execute(eq("read_document"), any(), any())).thenAnswer(inv -> {
            CompletableFuture<Response<AiMessage>> helper = new CompletableFuture<>();
            factory.getStreamingChatModel("auto").generate(List.of(UserMessage.from(CHILD)), new StreamingResponseHandler<>() {
                @Override public void onNext(String token) { }
                @Override public void onComplete(Response<AiMessage> response) { helper.complete(response); }
                @Override public void onError(Throwable error) { helper.completeExceptionally(error); }
            });
            return new ToolRegistry.ToolResult("helper says " + helper.get(20, TimeUnit.SECONDS).content().text(), null, true);
        });
        program("tool read_document {\"fileId\":\"12\"}");
        send("plan-helper", "hello");
        settle("plan-helper");

        assertFalse(events.contains("error"), data.toString());
        verify(tools, times(1)).execute(eq("read_document"), any(), any());
        assertEquals(2, calls("start").size(), "one for the chat, one for the helper: " + calls("start"));
        assertTrue(calls("got").get(0).contains("CHILD_ANSWER"), calls("got").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void aConfirmationEndsTheTurnAndOnlyApprovalRunsTheTool(String plan) throws Exception {
        selection.setActive(plan);
        when(tools.execute(eq("move_to_trash"), any(), any())).thenReturn(new ToolRegistry.ToolResult("trashed: 1", null, true));
        for (boolean approve : new boolean[]{false, true}) {
            String conversation = "plan-confirm-" + approve;
            events.clear();
            data.clear();
            Files.deleteIfExists(dir.resolve("calls"));
            program("tool move_to_trash {\"targetsJson\":\"[1]\"}");
            send(conversation, "hello");
            settle(conversation);
            verify(tools, never()).execute(eq("move_to_trash"), any(), any());
            String id = card();

            program("answer");
            send(conversation, "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- "
                    + (approve ? "执行" : "取消") + "\n</ask_user_answer>");
            settle(conversation);

            verify(tools, times(approve ? 1 : 0)).execute(eq("move_to_trash"), any(), any());
            assertFalse(events.contains("error"), data.toString());
            List<String> starts = calls("start");
            assertEquals(2, starts.size(), "the reply opens a new session: " + starts);
            assertEquals(approve, starts.get(1).contains("trashed: 1"), starts.get(1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void stopReachesTheProgram(String plan) throws Exception {
        selection.setActive(plan);
        program("hang");
        Thread turn = new Thread(() -> send("plan-stop", "hello"), "plan-stop");
        turn.setDaemon(true);
        turn.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!shown().contains("PARTIAL") && System.nanoTime() < until) Thread.sleep(20);
        assertTrue(shown().contains("PARTIAL"), events.toString() + data);

        assertTrue(orchestrator.setCancelled("plan-stop"));
        settle("plan-stop");

        until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!stopped(plan) && System.nanoTime() < until) Thread.sleep(50);
        assertTrue(stopped(plan), "the program stops working on it");
        assertFalse(events.contains("error"), "stopping is not a failure: " + data);
        assertEquals(1, calls("start").size());
        verify(tools, never()).execute(any(), any(), any());
    }

    private boolean stopped(String plan) throws IOException {
        if ("chatgpt-plan".equals(plan)) return !calls("stopped").isEmpty();
        long pid = Long.parseLong(Files.readString(dir.resolve("pid")).trim());
        return ProcessHandle.of(pid).map(p -> !p.isAlive()).orElse(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chatgpt-plan", "claude-plan"})
    void aFailureIsReportedOnceAndNothingElseIsTried(String plan) throws Exception {
        selection.setActive(plan);
        program("fail");
        send("plan-fail", "hello");
        settle("plan-fail");

        assertEquals(1, events.stream().filter("error"::equals).count(), events.toString());
        assertTrue(data.get(events.indexOf("error")).startsWith("Stream Error: AI_OWN_ACCOUNT:" + plan + ":busy: "), data.toString());
        assertEquals(1, calls("start").size(), "asked once");
    }
}
