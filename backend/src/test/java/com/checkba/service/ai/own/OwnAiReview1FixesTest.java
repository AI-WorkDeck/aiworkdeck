// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.checkba.service.ai.StreamBackedChatModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Formal regression tests for Round 1 backend review findings (REVIEW-BACKEND-1.md):
 * Must-Fix #1-#9 and Optional #1, #2, #4, #5, #6, #7, #8.
 */
class OwnAiReview1FixesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ToolSpecification PING = ToolSpecification.builder()
            .name("ping")
            .description("ping tool")
            .parameters(JsonObjectSchema.builder().addStringProperty("msg").build())
            .build();

    private HttpServer server;
    private String baseUrl;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicReference<HandlerAction> action = new AtomicReference<>();

    @FunctionalInterface
    interface HandlerAction {
        void handle(HttpExchange exchange, String body) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "r1-fake-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            action.get().handle(exchange, body);
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private static void sendSse(HttpExchange exchange, String sse) throws IOException {
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String ev(String event, String json) {
        return "event: " + event + "\ndata: " + json + "\n\n";
    }

    private static String claudeMsg(String inner, String stopReason) {
        return ev("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}")
                + inner
                + ev("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason + "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}")
                + ev("message_stop", "{\"type\":\"message_stop\"}");
    }

    private static String claudeBlock(int index, String startBlockJson, String... deltas) {
        StringBuilder sb = new StringBuilder();
        sb.append(ev("content_block_start", "{\"type\":\"content_block_start\",\"index\":" + index + ",\"content_block\":" + startBlockJson + "}"));
        for (String d : deltas) {
            sb.append(ev("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":" + index + ",\"delta\":" + d + "}"));
        }
        sb.append(ev("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}"));
        return sb.toString();
    }

    private static String claudeText(int index, String text) {
        return claudeBlock(index, "{\"type\":\"text\",\"text\":\"\"}",
                "{\"type\":\"text_delta\",\"text\":\"" + text + "\"}");
    }

    private static String claudeThinking(int index, String text, String sig) {
        return claudeBlock(index, "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}",
                "{\"type\":\"thinking_delta\",\"thinking\":\"" + text + "\"}",
                "{\"type\":\"signature_delta\",\"signature\":\"" + sig + "\"}");
    }

    private Response<AiMessage> awaitComplete(java.util.function.Consumer<StreamingResponseHandler<AiMessage>> call) throws Exception {
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        call.accept(new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
        });
        return done.get(5, TimeUnit.SECONDS);
    }

    private Throwable awaitError(java.util.function.Consumer<StreamingResponseHandler<AiMessage>> call) throws Exception {
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        call.accept(new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
        });
        ExecutionException ex = assertThrows(ExecutionException.class, () -> done.get(5, TimeUnit.SECONDS));
        return ex.getCause();
    }

    // --- MF-1: Claude Opus/Sonnet small requests use adaptive + effort=low + headroom; Haiku stays disabled ---

    @Test
    void mf1_claudeSmallRequestsUseAdaptiveLowEffortForOpusAndSonnetAndDisabledForHaiku() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, claudeMsg(claudeText(0, "ok"), "end_turn")));

        for (String modelName : List.of("claude-opus-5-6", "claude-sonnet-5-6")) {
            bodies.clear();
            ClaudeStreamingChatModel capped = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, modelName, Duration.ofSeconds(5));
            awaitComplete(h -> capped.generateForBlocking(List.of(UserMessage.from("hi")), null, 256, h));
            JsonNode cappedReq = JSON.readTree(bodies.get(0));
            assertEquals("adaptive", cappedReq.path("thinking").path("type").asText(), modelName + " capped must use adaptive");
            assertEquals("low", cappedReq.path("output_config").path("effort").asText(), modelName + " capped must set effort=low");
            assertTrue(cappedReq.path("max_tokens").asLong() > 256, modelName + " capped must include thinking headroom");

            bodies.clear();
            ClaudeStreamingChatModel oneShot = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, modelName, Duration.ofSeconds(5)).oneShot();
            awaitComplete(h -> oneShot.generateWithCanceller(List.of(UserMessage.from("title?")), null, h));
            JsonNode oneShotReq = JSON.readTree(bodies.get(0));
            assertEquals("adaptive", oneShotReq.path("thinking").path("type").asText(), modelName + " oneShot must use adaptive");
            assertEquals("low", oneShotReq.path("output_config").path("effort").asText(), modelName + " oneShot must set effort=low");
        }

        // Haiku 5.5 stays disabled
        bodies.clear();
        ClaudeStreamingChatModel haiku = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-haiku-5-5", Duration.ofSeconds(5));
        awaitComplete(h -> haiku.generateForBlocking(List.of(UserMessage.from("hi")), null, 256, h));
        JsonNode haikuReq = JSON.readTree(bodies.get(0));
        assertEquals("disabled", haikuReq.path("thinking").path("type").asText());
        assertEquals(256, haikuReq.path("max_tokens").asLong());
    }

    // --- MF-2: OpenAI small requests send reasoning.effort=low + 25,000 headroom, and incomplete empty throws ---

    @Test
    void mf2_openAiSmallRequestSetsLowEffortHeadroomAndThrowsOnEmptyIncomplete() throws Exception {
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}")
                        + ev("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":5,\"output_tokens\":2}}}")));

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-r1", baseUrl + "/v1", "gpt-6-luna", Duration.ofSeconds(5));
        awaitComplete(h -> model.generateForBlocking(List.of(UserMessage.from("suggest")), null, 256, h));
        JsonNode req = JSON.readTree(bodies.get(0));
        assertEquals("low", req.path("reasoning").path("effort").asText(), "small request must set reasoning.effort=low");
        assertTrue(req.path("max_output_tokens").asInt() >= 25_256,
                "max_output_tokens must include >=25000 reasoning headroom, got " + req.path("max_output_tokens"));

        // When server still replies incomplete with empty text, StreamBackedChatModel MUST throw (not return blank "")
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.incomplete", "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"},\"usage\":{\"input_tokens\":5,\"output_tokens\":256}}}")));
        StreamBackedChatModel blocking = new StreamBackedChatModel(
                new OpenAiResponsesChatModel("sk-oai-r1", baseUrl + "/v1", "gpt-6-luna", Duration.ofSeconds(5)),
                Duration.ofSeconds(5), 256, 1);
        OwnAiException ex = assertThrows(OwnAiException.class,
                () -> blocking.generate(List.of(UserMessage.from("suggest"))));
        assertEquals(OwnAiProvider.OPENAI, ex.provider());
    }

    // --- MF-3: OwnAiRouting default chat timeout matches ai.model.open-router.timeout (600s), explicit preserved ---

    @Test
    void mf3_ownAiRoutingUses600sDefaultChatTimeoutAndPreservesCallerTimeout() throws Exception {
        OwnAiAccounts accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of("openai", new OwnAiAccounts.Account("sk-oai-r1", null)));
        Map<String, String> db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        selection.setActive("openai");

        OwnAiRouting routing = new OwnAiRouting(accounts, selection, Map.of(OwnAiProvider.OPENAI, baseUrl + "/v1"));
        assertEquals(Duration.ofSeconds(600), readTimeoutOf(routing.streaming(null)),
                "default chat streaming timeout must be 600s matching ai.model.open-router.timeout");
        assertEquals(Duration.ofSeconds(15), readTimeoutOf(routing.streaming(null, Duration.ofSeconds(15))),
                "explicit caller timeout must be preserved");
    }

    private static Duration readTimeoutOf(Object bound) throws Exception {
        Object model = ((AccountBoundChatModel) bound).delegate();
        var clientField = model.getClass().getDeclaredField("client");
        clientField.setAccessible(true);
        okhttp3.OkHttpClient ok = (okhttp3.OkHttpClient) clientField.get(model);
        return Duration.ofMillis(ok.callTimeoutMillis());
    }

    // --- MF-4: OpenAI timeout is NOT misclassified as user Cancel (IOException("Canceled")) ---

    @Test
    void mf4_openAiTimeoutReportsOwnAiBusyNotCanceled() throws Exception {
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try { Thread.sleep(1_500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            exchange.close();
        });

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-r1", baseUrl + "/v1", "gpt-6.2-sol", Duration.ofMillis(250));
        Throwable err = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("slow")), null, h));
        OwnAiException own = assertInstanceOf(OwnAiException.class, err,
                "timeout must produce OwnAiException, not " + err);
        assertEquals(OwnAiProvider.OPENAI, own.provider());
        assertEquals(OwnAiException.Reason.BUSY, own.reason());
    }

    // --- MF-5: Claude ping triggers onKeepAlive, display=summarized, eager_input_streaming; OpenAI lifecycle keepalive ---

    @Test
    void mf5_claudePingKeepAliveDisplaySummarizedEagerToolsAndOpenAiLifecycleKeepAlive() throws Exception {
        // Claude: 4 pings before text must trigger onKeepAlive; request must carry display=summarized & eager_input_streaming=true
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            String full = claudeMsg(claudeText(0, "ok"), "end_turn");
            int split = full.indexOf("event: content_block_start");
            OutputStream out = exchange.getResponseBody();
            out.write(full.substring(0, split).getBytes(StandardCharsets.UTF_8));
            out.flush();
            for (int i = 0; i < 4; i++) {
                out.write(ev("ping", "{\"type\":\"ping\"}").getBytes(StandardCharsets.UTF_8));
                out.flush();
                try { Thread.sleep(80); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            out.write(full.substring(split).getBytes(StandardCharsets.UTF_8));
            out.flush();
            exchange.close();
        });

        ClaudeStreamingChatModel claude = new ClaudeStreamingChatModel(
                "sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        AtomicInteger claudeKeepAlives = new AtomicInteger();
        CompletableFuture<Response<AiMessage>> claudeDone = new CompletableFuture<>();
        claude.generateWithCanceller(List.of(UserMessage.from("think")), List.of(PING), new ReasoningStreamingHandler() {
            @Override public void onNext(String token) {}
            @Override public void onKeepAlive() { claudeKeepAlives.incrementAndGet(); }
            @Override public void onComplete(Response<AiMessage> response) { claudeDone.complete(response); }
            @Override public void onError(Throwable error) { claudeDone.completeExceptionally(error); }
        });
        assertEquals("ok", claudeDone.get(5, TimeUnit.SECONDS).content().text());
        assertTrue(claudeKeepAlives.get() >= 4,
                "Claude pings/events must invoke onKeepAlive(), got " + claudeKeepAlives.get());

        JsonNode claudeReq = JSON.readTree(bodies.get(0));
        assertEquals("summarized", claudeReq.path("thinking").path("display").asText());
        assertTrue(claudeReq.path("tools").get(0).path("eager_input_streaming").asBoolean(false),
                "streaming Claude tool must set eager_input_streaming=true");

        // OpenAI: unknown/lifecycle events must also call onKeepAlive()
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.created", "{\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}")
                        + ev("response.in_progress", "{\"type\":\"response.in_progress\",\"response\":{\"id\":\"r1\"}}")
                        + ev("response.custom_future_event", "{\"type\":\"response.custom_future_event\"}")
                        + ev("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"done\"}")
                        + ev("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}")));
        OpenAiResponsesChatModel openai = new OpenAiResponsesChatModel(
                "sk-oai-r1", baseUrl + "/v1", "gpt-6.2-sol", Duration.ofSeconds(5));
        AtomicInteger oaiKeepAlives = new AtomicInteger();
        CompletableFuture<Response<AiMessage>> oaiDone = new CompletableFuture<>();
        openai.generateWithCanceller(List.of(UserMessage.from("hi")), null, new ReasoningStreamingHandler() {
            @Override public void onNext(String token) {}
            @Override public void onKeepAlive() { oaiKeepAlives.incrementAndGet(); }
            @Override public void onComplete(Response<AiMessage> response) { oaiDone.complete(response); }
            @Override public void onError(Throwable error) { oaiDone.completeExceptionally(error); }
        });
        assertEquals("done", oaiDone.get(5, TimeUnit.SECONDS).content().text());
        assertTrue(oaiKeepAlives.get() >= 3,
                "OpenAI lifecycle/unknown events must invoke onKeepAlive(), got " + oaiKeepAlives.get());
    }

    // --- MF-6: Claude default max_tokens ~64,000, oneShot ~16,000, capped by model max ---

    @Test
    void mf6_claudeOutputCapsRaisedAndCappedByModelMax() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, claudeMsg(claudeText(0, "ok"), "end_turn")));

        ClaudeStreamingChatModel opus = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        awaitComplete(h -> opus.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals(64_000L, JSON.readTree(bodies.get(0)).path("max_tokens").asLong());

        bodies.clear();
        ClaudeStreamingChatModel opusOneShot = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5)).oneShot();
        awaitComplete(h -> opusOneShot.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals(16_000L, JSON.readTree(bodies.get(0)).path("max_tokens").asLong());

        bodies.clear();
        ClaudeStreamingChatModel sonnet = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-sonnet-5-6", Duration.ofSeconds(5));
        awaitComplete(h -> sonnet.generateForBlocking(List.of(UserMessage.from("hi")), null, 100_000, h));
        assertEquals(64_000L, JSON.readTree(bodies.get(0)).path("max_tokens").asLong(),
                "Sonnet max_tokens must be capped at model max 64,000");
    }

    // --- MF-7: Unknown stored ai.own.active stays active, throws OwnAiException, GET does NOT show official ---

    @Test
    void mf7_unknownStoredActiveNeverFallsBackToOfficialAndThrowsOwnAiException() throws Exception {
        OwnAiAccounts accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of());
        Map<String, String> db = new HashMap<>();
        db.put(OwnAiSelection.KEY_ACTIVE, "claude-plan");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        OwnAiRouting routing = new OwnAiRouting(accounts, selection);

        assertTrue(routing.active(), "unknown non-blank ai.own.active must still count as active (never official)");
        OwnAiException ex = assertThrows(OwnAiException.class, () -> routing.streaming(null));
        assertTrue(ex.getMessage().startsWith("AI_OWN_ACCOUNT:"), "must follow INTERFACE.md error shape: " + ex.getMessage());
        assertFalse(ex.getMessage().contains("登录"));
        assertFalse(ex.getMessage().contains("未授权"));
        assertFalse(ex.getMessage().contains("请先"));
        assertThrows(OwnAiException.class, () -> routing.blocking(null));
        assertThrows(OwnAiException.class, () -> routing.modelFor(null));
        assertThrows(OwnAiException.class, routing::auxModel);

        // Snapshot returned by GET /api/ai/own-account must NOT return active: null
        JsonNode data = JSON.valueToTree(selection.snapshot());
        assertEquals("claude-plan", data.path("active").asText(), "GET must not report active=null for unknown stored provider");
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER, data.path("activeProblem").asText(),
                "GET must expose activeProblem=unknown_provider so UI shows unavailable");
    }

    // --- MF-8: Claude replays [thinking_1, text, thinking_2, tool_use] in exact order; drops thinking on ID mismatch ---

    @Test
    void mf8_claudePreservesExactInterleavedBlockOrderAndChecksToolIdSet() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, claudeMsg(
                claudeThinking(0, "T1", "S1")
                        + claudeText(1, "say")
                        + claudeThinking(2, "T2", "S2")
                        + claudeBlock(3, "{\"type\":\"tool_use\",\"id\":\"tu_ord_1\",\"name\":\"ping\",\"input\":{}}",
                                "{\"type\":\"input_json_delta\",\"partial_json\":\"{}\"}"),
                "tool_use")));

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        UserMessage u = UserMessage.from("q");
        AiMessage ai = awaitComplete(h -> model.generateWithCanceller(List.of(u), List.of(PING), h)).content();

        action.set((exchange, body) -> sendSse(exchange, claudeMsg(claudeText(0, "done"), "end_turn")));
        awaitComplete(h -> model.generateWithCanceller(
                List.of(u, ai, ToolExecutionResultMessage.from(ai.toolExecutionRequests().get(0), "pong")),
                List.of(PING), h));

        JsonNode replayed = JSON.readTree(bodies.get(1)).path("messages").get(1).path("content");
        assertEquals(4, replayed.size(), "must replay all 4 blocks in order: " + replayed);
        assertEquals("thinking", replayed.get(0).path("type").asText());
        assertEquals("S1", replayed.get(0).path("signature").asText());
        assertEquals("text", replayed.get(1).path("type").asText());
        assertEquals("say", replayed.get(1).path("text").asText());
        assertEquals("thinking", replayed.get(2).path("type").asText());
        assertEquals("S2", replayed.get(2).path("signature").asText());
        assertEquals("tool_use", replayed.get(3).path("type").asText());
        assertEquals("tu_ord_1", replayed.get(3).path("id").asText());

        // If tool ID set does NOT match (e.g. an extra/missing tool call), must replay WITHOUT thinking blocks
        ToolExecutionRequest extra = ToolExecutionRequest.builder().id("tu_other").name("ping").arguments("{}").build();
        AiMessage mismatched = AiMessage.from("say", List.of(ai.toolExecutionRequests().get(0), extra));
        awaitComplete(h -> model.generateWithCanceller(
                List.of(u, mismatched,
                        ToolExecutionResultMessage.from(ai.toolExecutionRequests().get(0), "p1"),
                        ToolExecutionResultMessage.from(extra, "p2")),
                List.of(PING), h));
        JsonNode fallback = JSON.readTree(bodies.get(2)).path("messages").get(1).path("content");
        for (JsonNode block : fallback) {
            assertNotEquals("thinking", block.path("type").asText(),
                    "mismatched tool_use ID set must not replay cached thinking blocks");
        }
    }

    // --- MF-9: DeepSeek replays reasoning_content for ALL assistant turns (including final text) across multi-turn + reminders ---

    @Test
    void mf9_deepSeekReplaysReasoningAcrossAllAssistantTurnsIncludingFinalTextAndReminders() throws Exception {
        AtomicInteger step = new AtomicInteger();
        action.set((exchange, body) -> {
            int i = step.incrementAndGet();
            if (i == 1) {
                sendSse(exchange,
                        "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"R1\"}}]}\n\n"
                                + "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_ds_r1\",\"type\":\"function\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                                + "data: [DONE]\n\n");
            } else {
                sendSse(exchange,
                        "data: {\"id\":\"2\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"R2\"}}]}\n\n"
                                + "data: {\"id\":\"2\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"final answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                                + "data: [DONE]\n\n");
            }
        });

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-ds-r1", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5));
        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from("q1"));
        AiMessage toolTurn = awaitComplete(h -> model.generateWithCanceller(history, List.of(PING), h)).content();
        history.add(toolTurn);
        history.add(ToolExecutionResultMessage.from(toolTurn.toolExecutionRequests().get(0), "pong"));

        // Case A: Mid-turn reminder (user message inserted after tool result)
        List<ChatMessage> nudged = new ArrayList<>(history);
        nudged.add(UserMessage.from("[system reminder]"));

        // Turn 2: final text answer with reasoning R2
        AiMessage finalTurn = awaitComplete(h -> model.generateWithCanceller(history, List.of(PING), h)).content();
        history.add(finalTurn);
        history.add(UserMessage.from("q2"));

        // Turn 3 (second user question with tools): BOTH assistant turns must carry reasoning_content, thinking stays ON
        awaitComplete(h -> model.generateWithCanceller(history, List.of(PING), h));
        JsonNode reqQ2 = JSON.readTree(bodies.get(2));
        assertTrue(reqQ2.path("thinking").isMissingNode(),
                "thinking must stay enabled when all assistant turns have cached reasoning: " + reqQ2);
        assertEquals("R1", reqQ2.path("messages").get(1).path("reasoning_content").asText());
        assertEquals("R2", reqQ2.path("messages").get(3).path("reasoning_content").asText());

        // Turn with mid-turn reminder: assistant tool turn before reminder still carries R1
        awaitComplete(h -> model.generateWithCanceller(nudged, List.of(PING), h));
        JsonNode reqNudged = JSON.readTree(bodies.get(3));
        assertTrue(reqNudged.path("thinking").isMissingNode());
        assertEquals("R1", reqNudged.path("messages").get(1).path("reasoning_content").asText());

        // If an earlier text assistant message lacks cached reasoning, thinking MUST be disabled when tools present
        List<ChatMessage> missingTextReasoning = List.of(
                UserMessage.from("old q"),
                AiMessage.from("uncached old answer"),
                UserMessage.from("new q"));
        awaitComplete(h -> model.generateWithCanceller(missingTextReasoning, List.of(PING), h));
        JsonNode reqDisabled = JSON.readTree(bodies.get(4));
        assertEquals("disabled", reqDisabled.path("thinking").path("type").asText(),
                "missing reasoning on any assistant message with tools must disable thinking");
    }

    // --- Opt-1: HTTP 200 returning application/json error body classifies as OwnAiException across all 4 transports ---

    @Test
    void opt1_http200JsonErrorBodyClassifiesAsOwnAiExceptionAcrossAllTransports() throws Exception {
        String secret = "QzWeird.200json/key=99";
        action.set((exchange, body) -> sendJson(exchange, 200,
                "{\"error\":{\"type\":\"authentication_error\",\"message\":\"bad key " + secret + "\"}}"));

        List<com.checkba.service.ai.CancellableStreamingChatModel> models = List.of(
                new ClaudeStreamingChatModel(secret, baseUrl, "claude-opus-5-6", Duration.ofSeconds(5)),
                new OpenAiResponsesChatModel(secret, baseUrl + "/v1", "gpt-6.2-sol", Duration.ofSeconds(5)),
                new OpenAiFormatChatModel(OwnAiProvider.DEEPSEEK, secret, baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5)),
                new OpenAiFormatChatModel(OwnAiProvider.OPENROUTER, secret, baseUrl, "deepseek/deepseek-v4-pro", Duration.ofSeconds(5)),
                new OpenAiFormatChatModel(OwnAiProvider.CUSTOM, secret, baseUrl, "local-m", Duration.ofSeconds(5))
        );

        for (var m : models) {
            Throwable err = awaitError(h -> m.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
            OwnAiException own = assertInstanceOf(OwnAiException.class, err,
                    m.getClass().getSimpleName() + " must classify HTTP 200 JSON error as OwnAiException, got " + err);
            assertEquals(OwnAiException.Reason.INVALID_KEY, own.reason());
            assertFalse(own.getMessage().contains(secret));
        }
    }

    // --- Opt-2: OpenAI multi-tool replay checks full call_id set ---

    @Test
    void opt2_openAiMultiToolReplayRequiresExactCallIdSetMatch() throws Exception {
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.output_item.done", "{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"rs_1\",\"type\":\"reasoning\",\"summary\":[],\"encrypted_content\":\"E1\"}}")
                        + ev("response.output_item.done", "{\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"id\":\"fc_1\",\"type\":\"function_call\",\"call_id\":\"c_set_1\",\"name\":\"ping\",\"arguments\":\"{\\\"msg\\\":\\\"1\\\"}\"}}")
                        + ev("response.output_item.done", "{\"type\":\"response.output_item.done\",\"output_index\":2,\"item\":{\"id\":\"fc_2\",\"type\":\"function_call\",\"call_id\":\"c_set_2\",\"name\":\"ping\",\"arguments\":\"{\\\"msg\\\":\\\"2\\\"}\"}}")
                        + ev("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}")));

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-r1", baseUrl + "/v1", "gpt-6.2-sol", Duration.ofSeconds(5));
        AiMessage turn1 = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("go")), List.of(PING), h)).content();
        assertEquals(2, turn1.toolExecutionRequests().size());

        // Trimmed history keeps ONLY call_1 (call_2 removed): must NOT replay orphaned call_2!
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}")
                        + ev("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"r2\",\"status\":\"completed\"}}")));
        ToolExecutionRequest onlyFirst = turn1.toolExecutionRequests().get(0);
        awaitComplete(h -> model.generateWithCanceller(
                List.of(UserMessage.from("go"), AiMessage.from(onlyFirst),
                        ToolExecutionResultMessage.from(onlyFirst, "res1")),
                List.of(PING), h));

        JsonNode input = JSON.readTree(bodies.get(1)).path("input");
        List<String> callIds = new ArrayList<>();
        for (JsonNode item : input) {
            if ("function_call".equals(item.path("type").asText())) {
                callIds.add(item.path("call_id").asText());
            }
        }
        assertEquals(List.of("c_set_1"), callIds, "trimmed history must not replay orphaned call_2");
    }

    // --- Opt-5: Claude & OpenAI encodeTool preserve $defs and additionalProperties ---

    @Test
    void opt5_encodeToolPreservesDefsAndAdditionalProperties() throws Exception {
        ToolSpecification complexTool = ToolSpecification.builder()
                .name("complex_op")
                .description("op")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name")
                        .additionalProperties(false)
                        .definitions(Map.of("Item", JsonStringSchema.builder().description("item").build()))
                        .build())
                .build();

        action.set((exchange, body) -> sendSse(exchange, claudeMsg(claudeText(0, "ok"), "end_turn")));
        ClaudeStreamingChatModel claude = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        awaitComplete(h -> claude.generateWithCanceller(List.of(UserMessage.from("hi")), List.of(complexTool), h));
        JsonNode claudeSchema = JSON.readTree(bodies.get(0)).path("tools").get(0).path("input_schema");
        assertTrue(claudeSchema.has("additionalProperties") && !claudeSchema.path("additionalProperties").asBoolean(true),
                "Claude encodeTool must preserve additionalProperties: " + claudeSchema);
        assertTrue(claudeSchema.has("$defs") && claudeSchema.path("$defs").has("Item"),
                "Claude encodeTool must preserve $defs: " + claudeSchema);

        bodies.clear();
        action.set((exchange, body) -> sendSse(exchange,
                ev("response.output_text.delta", "{\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}")
                        + ev("response.completed", "{\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}")));
        OpenAiResponsesChatModel openai = new OpenAiResponsesChatModel("sk-oai-r1", baseUrl + "/v1", "gpt-6.2-sol", Duration.ofSeconds(5));
        awaitComplete(h -> openai.generateWithCanceller(List.of(UserMessage.from("hi")), List.of(complexTool), h));
        JsonNode oaiSchema = JSON.readTree(bodies.get(0)).path("tools").get(0).path("parameters");
        assertTrue(oaiSchema.has("additionalProperties") && !oaiSchema.path("additionalProperties").asBoolean(true));
        assertTrue(oaiSchema.has("$defs") && oaiSchema.path("$defs").has("Item"));
    }

    // --- Opt-6: Claude never sends empty or whitespace-only text blocks ---

    @Test
    void opt6_claudeNeverSendsBlankTextBlocks() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, claudeMsg(claudeText(0, "ok"), "end_turn")));
        ClaudeStreamingChatModel claude = new ClaudeStreamingChatModel("sk-ant-r1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));

        UserMessage emptyUser = mock(UserMessage.class);
        when(emptyUser.contents()).thenReturn(List.of());
        awaitComplete(h -> claude.generateWithCanceller(
                List.of(emptyUser, UserMessage.from("a"), AiMessage.from("\n"), UserMessage.from("x")),
                null, h));
        JsonNode msgs = JSON.readTree(bodies.get(0)).path("messages");
        assertFalse(msgs.isEmpty());
        for (JsonNode m : msgs) {
            for (JsonNode block : m.path("content")) {
                if ("text".equals(block.path("type").asText())) {
                    assertFalse(block.path("text").asText().isBlank(),
                            "Claude request must never contain empty/whitespace text block: " + msgs);
                }
            }
        }
    }

    // --- Opt-7: Region / Anthropic location / Custom 404 / Timeout classification ---

    @Test
    void opt7_errorClassificationTightenedForRegionAnthropicCustom404AndTimeout() {
        // Bare word "region" in 403 must NOT classify as REGION
        assertEquals(OwnAiException.Reason.NO_ACCESS,
                OwnAiException.fromHttp(OwnAiProvider.OPENAI, 403,
                        "{\"error\":{\"type\":\"permission_error\",\"message\":\"Key lacks access to region_config resource\"}}").reason());

        // Anthropic location/country restriction classifies as REGION
        assertEquals(OwnAiException.Reason.REGION,
                OwnAiException.fromHttp(OwnAiProvider.CLAUDE, 403,
                        "{\"type\":\"error\",\"error\":{\"type\":\"forbidden\",\"message\":\"This service is not available in your location\"}}").reason());

        // Custom wrong URL 404 (HTML / non-model body) -> UNREACHABLE; explicit model_not_found -> MODEL_UNAVAILABLE
        assertEquals(OwnAiException.Reason.UNREACHABLE,
                OwnAiException.fromHttp(OwnAiProvider.CUSTOM, 404, "<html>404 Not Found</html>").reason());
        assertEquals(OwnAiException.Reason.MODEL_UNAVAILABLE,
                OwnAiException.fromHttp(OwnAiProvider.CUSTOM, 404,
                        "{\"error\":{\"code\":\"model_not_found\",\"message\":\"The model foo does not exist\"}}").reason());

        // Timeout -> BUSY (not UNREACHABLE)
        Throwable timeoutTranslated = OwnAiException.translate(OwnAiProvider.DEEPSEEK, new SocketTimeoutException("Read timed out"));
        assertEquals(OwnAiException.Reason.BUSY, assertInstanceOf(OwnAiException.class, timeoutTranslated).reason());
        assertEquals(OwnAiException.Reason.BUSY, OwnAiException.fromHttp(OwnAiProvider.OPENAI, 408, "Request Timeout").reason());
    }

    // --- Opt-8: Custom omits temperature; retries ONCE without stream_options ONLY when stream_options rejected ---

    @Test
    void opt8_customOmitsTemperatureAndRetriesOnceOnlyOnStreamOptionsRejection() throws Exception {
        // Case A: server rejects stream_options with 400 -> retries ONCE without stream_options and succeeds
        AtomicInteger attempts = new AtomicInteger();
        action.set((exchange, body) -> {
            if (attempts.incrementAndGet() == 1) {
                sendJson(exchange, 400, "{\"error\":{\"message\":\"Unknown parameter: stream_options\"}}");
            } else {
                sendSse(exchange,
                        "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"custom ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
            }
        });

        OpenAiFormatChatModel custom = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-r1", baseUrl, "my-model", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> custom.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("custom ok", res.content().text());
        assertEquals(2, attempts.get());
        JsonNode req1 = JSON.readTree(bodies.get(0));
        assertTrue(req1.path("temperature").isMissingNode(), "custom must omit temperature");
        JsonNode req2 = JSON.readTree(bodies.get(1));
        assertTrue(req2.path("temperature").isMissingNode(), "custom retry must omit temperature");
        assertTrue(req2.path("stream_options").isMissingNode(), "custom retry must strip stream_options");

        // Case B: any other 400 error (not mentioning stream_options) must NOT retry
        bodies.clear();
        AtomicInteger otherAttempts = new AtomicInteger();
        action.set((exchange, body) -> {
            otherAttempts.incrementAndGet();
            sendJson(exchange, 400, "{\"error\":{\"message\":\"bad prompt format\"}}");
        });
        OpenAiFormatChatModel custom2 = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-r1", baseUrl, "my-model", Duration.ofSeconds(5));
        Throwable err = awaitError(h -> custom2.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertInstanceOf(OwnAiException.class, err);
        assertEquals(1, otherAttempts.get(), "non-stream_options 400 must not retry");
    }
}
