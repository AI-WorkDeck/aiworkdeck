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
import com.checkba.service.ai.own.OwnAiRoutingFixture;
import com.checkba.service.ai.skill.SkillRouter;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A chat turn on the user's own AI account (dev-board#2863): the real factory and transports against two fake servers,
 * one standing for the user's provider and one for official AI. Whatever goes wrong, official AI gets no request.
 */
class AgentOrchestratorOwnAccountTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REPLY = """
            data: {"id":"1","choices":[{"index":0,"delta":{"role":"assistant","content":"fine"},"finish_reason":"stop"}]}

            data: [DONE]

            """;

    private HttpServer own, official;
    private final List<JsonNode> ownRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger officialRequests = new AtomicInteger();
    private volatile int status = 200;
    private volatile String body = REPLY;
    private volatile CountDownLatch cut;

    private OwnAiRoutingFixture account;
    private ChatModelFactory factory;
    private PlatformCreditsGate creditsGate;
    private AgentOrchestrator orchestrator;
    private ToolRegistry toolRegistry;
    private final List<String> events = new CopyOnWriteArrayList<>(), data = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        own = server(exchange -> {
            ownRequests.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", status == 200 ? "text/event-stream" : "application/json");
            if (cut == null) {
                exchange.sendResponseHeaders(status, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            // Keeps writing until the other side hangs up
            exchange.sendResponseHeaders(200, 0);
            try {
                byte[] chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}\n\n".getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 400; i++) {
                    exchange.getResponseBody().write(chunk);
                    exchange.getResponseBody().flush();
                    Thread.sleep(25);
                }
            } catch (IOException gone) {
                cut.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        official = server(exchange -> {
            officialRequests.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        account = new OwnAiRoutingFixture(address(own));
        account.selection.setActive("deepseek");

        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("fake-official");
        properties.getOpenRouter().setBaseUrl(address(official));
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        PlatformAiChannel platform = mock(PlatformAiChannel.class);
        when(platform.apiKey()).thenReturn("fake-official");
        when(platform.baseUrl(anyString())).thenReturn(address(official));
        when(platform.connection()).thenReturn(new PlatformAiKeyService.Resolved("fake-official", "f", null, "openrouter", address(official), null));
        creditsGate = mock(PlatformCreditsGate.class);
        factory = new ChatModelFactory(properties, settings, platform, creditsGate, mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        factory.setOwnAiRoutingForTest(account.routing);
        factory = spy(factory);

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
        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of(
                ToolSpecification.builder().name("read_document").description("read a file").build()));
        when(toolRegistry.declaredReadToolNames()).thenReturn(java.util.Set.of("read_document"));
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(java.util.Optional.empty());
        AiFailoverProperties failover = new AiFailoverProperties();
        failover.setEnabled(true);
        failover.setModels(List.of("qwen/qwen3.7-flash", "moonshotai/kimi-k3"));
        AiContextProperties context = new AiContextProperties();
        orchestrator = new AgentOrchestrator(factory, messages, sse, mock(TokenUsageService.class), assembler,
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
    }

    @AfterEach
    void tearDown() {
        own.stop(0);
        official.stop(0);
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "fake-ai"); t.setDaemon(true); return t; }));
        s.createContext("/", handler);
        s.start();
        return s;
    }

    private static String address(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    private void send(String conversation, String model) {
        orchestrator.handleUserMessage(request(conversation, model), 7L);
    }

    private static AiAgentController.AgentChatRequest request(String conversation, String model) {
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversation);
        request.setMessage("hello");
        request.setModel(model);
        request.setMode("AGENT");
        return request;
    }

    /** Waits for the run to end. A run waiting to retry has not ended, so a hidden retry shows up here or in the counts. */
    private void settle(String conversation) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (orchestrator.activeRunId(conversation) != null && System.nanoTime() < until) Thread.sleep(20);
        assertEquals(null, orchestrator.activeRunId(conversation), "the run ended: " + events);
    }

    private String error() {
        int i = events.indexOf("error");
        assertTrue(i >= 0, "the user is told: " + events);
        return data.get(i);
    }

    @ParameterizedTest
    @CsvSource({"401,invalid_key", "402,no_balance", "429,rate_limited", "503,busy"})
    void aFailureIsReportedOnceAndNothingElseIsTried(int code, String reason) throws Exception {
        status = code;
        body = "{\"error\":{\"message\":\"no\"}}";
        send("own-fail", "auto");
        settle("own-fail");

        assertTrue(error().startsWith("Stream Error: AI_OWN_ACCOUNT:deepseek:" + reason + ": "), error());
        assertEquals(1, events.stream().filter("error"::equals).count());
        assertEquals(1, ownRequests.size(), "no automatic retry on the user's account");
        assertEquals(0, officialRequests.get(), "never moved to official AI");
    }

    /** The picked reasoning level goes out with the turn, and only on a model that takes one. */
    @ParameterizedTest
    @CsvSource(value = {"openai,high,high", "openai,none,none", "openai,extreme,none", "deepseek,high,none"})
    void thePickedReasoningLevelIsSentWhenTheModelTakesIt(String provider, String picked, String sent) throws Exception {
        if (provider.equals("openai")) account.useOpenAi();
        status = 401;
        body = "{\"error\":{\"message\":\"no\"}}";
        AiAgentController.AgentChatRequest request = request("own-effort-" + provider + picked, null);
        request.setReasoningEffort(picked.equals("none") ? null : picked);
        orchestrator.handleUserMessage(request, 7L);
        settle(request.getConversationId());

        assertEquals(1, ownRequests.size());
        JsonNode asked = ownRequests.get(0);
        assertEquals(sent, asked.path("reasoning").path("effort").asText("none"), asked.toString());
        assertTrue(asked.path("reasoning_effort").isMissingNode(), asked.toString());
    }

    @Test
    void aMissingKeyIsReportedWithoutAnyRequest() throws Exception {
        account.accounts.replaceAll(java.util.Map.of());
        send("own-nokey", null);
        settle("own-nokey");

        assertTrue(error().startsWith("Stream Error: AI_OWN_ACCOUNT:deepseek:no_key: "), error());
        assertEquals(0, ownRequests.size() + officialRequests.get());
    }

    /** Refused by the transport, and the same if a transport ever hands an empty reply through: never asked again. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEmptyReplyIsNotAskedAgain(boolean handedThrough) throws Exception {
        body = "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        AtomicInteger asked = new AtomicInteger();
        if (handedThrough) {
            CancellableStreamingChatModel empty = mock(CancellableStreamingChatModel.class, inv -> {
                for (Object a : inv.getArguments()) {
                    if (a instanceof StreamingResponseHandler<?> h) {
                        asked.incrementAndGet();
                        @SuppressWarnings("unchecked")
                        StreamingResponseHandler<AiMessage> reply = (StreamingResponseHandler<AiMessage>) h;
                        reply.onComplete(Response.from(AiMessage.from("")));
                    }
                }
                return RETURNS_DEFAULTS.answer(inv);
            });
            doReturn(empty).when(factory).getStreamingChatModel(any());
        }
        send("own-empty", null);
        settle("own-empty");

        assertEquals(1, ownRequests.size() + asked.get());
        assertEquals(0, officialRequests.get());
        assertTrue(events.contains("error"), events.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "anthropic/claude-sonnet-5", "qwen/qwen3.7-flash"})
    void officialModelNamesFromOldChatsRunOnTheAccountsOwnModel(String requested) throws Exception {
        send("own-model", requested);
        settle("own-model");

        assertFalse(events.contains("error"), data.toString());
        assertFalse(events.contains("model_routed"), "smart mode has no tiers here");
        assertEquals(List.of("deepseek-v4-pro"), ownRequests.stream().map(r -> r.path("model").asText()).toList());
        assertEquals("read_document", ownRequests.get(0).at("/tools/0/function/name").asText());
        assertEquals("hello", ownRequests.get(0).at("/messages/1/content").asText(), ownRequests.get(0).toString());
        assertEquals(0, officialRequests.get());
        verify(creditsGate, never()).ensureCredits(any());
    }

    @Test
    void aModelServiceOnThisComputerGetsNoTools() throws Exception {
        account.selection.setModels("custom", "local-llama", "");
        account.selection.setActive("custom");
        send("own-local", "auto");
        settle("own-local");

        assertFalse(events.contains("error"), data.toString());
        assertEquals("local-llama", ownRequests.get(0).path("model").asText());
        assertTrue(ownRequests.get(0).path("tools").isMissingNode(), ownRequests.get(0).toString());
        assertEquals(0, officialRequests.get());
    }

    @Test
    void stopCutsTheConnectionToTheUsersProvider() throws Exception {
        cut = new CountDownLatch(1);
        Thread turn = new Thread(() -> send("own-stop", null), "own-stop");
        turn.setDaemon(true);
        turn.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!events.contains("text_delta") && System.nanoTime() < until) Thread.sleep(20);
        assertTrue(events.contains("text_delta"), events.toString());

        assertTrue(orchestrator.setCancelled("own-stop"));
        assertTrue(cut.await(5, TimeUnit.SECONDS), "the provider sees the connection close, so it stops billing");
        assertEquals(1, ownRequests.size());
        assertEquals(0, officialRequests.get());
    }

    /** The one official job the user just approved: its balance check must be the real one. */
    @Test
    void onlyAnApprovedOfficialJobChecksTheOfficialBalance() {
        factory.ensurePaidAccess(7L);
        verify(creditsGate, never()).ensureCredits(any());

        com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(() -> factory.ensurePaidAccess(7L));
        verify(creditsGate).ensureCredits(7L);
        assertTrue(factory.usesOwnAccount(), "the account itself is unchanged");
    }

    /** Titles, summaries, memory, plugins naming an official model: all of it stays on the account, on its small model. */
    @Test
    void backgroundWorkRunsOnTheAccountsSmallModel() {
        factory.getAuxChatModel().generate("title");
        factory.getChatModel(factory.namedHelperModelId("qwen/qwen3.7-flash", factory.helperKeyModel())).generate("classify");
        factory.getChatModel(factory.auxModelIdInEffect(), Duration.ofSeconds(5)).generate("extract");

        assertEquals(List.of("deepseek-flash", "deepseek-flash", "deepseek-flash"),
                ownRequests.stream().map(r -> r.path("model").asText()).toList());
        assertEquals(0, officialRequests.get());
    }
}
