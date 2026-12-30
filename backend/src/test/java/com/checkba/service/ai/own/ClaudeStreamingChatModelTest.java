// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ClaudeStreamingChatModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private String baseUrl;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> betaHeaders = new CopyOnWriteArrayList<>();
    private final List<String> apiKeyHeaders = new CopyOnWriteArrayList<>();
    private final List<String> versionHeaders = new CopyOnWriteArrayList<>();
    private final AtomicReference<HandlerAction> action = new AtomicReference<>();

    @FunctionalInterface
    interface HandlerAction {
        void handle(HttpExchange exchange, String body) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "claude-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/v1/messages", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            betaHeaders.add(exchange.getRequestHeaders().getFirst("anthropic-beta"));
            versionHeaders.add(exchange.getRequestHeaders().getFirst("anthropic-version"));
            String xApiKey = exchange.getRequestHeaders().getFirst("x-api-key");
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            apiKeyHeaders.add(xApiKey != null ? xApiKey : auth);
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

    @Test
    void multiTurnToolsWithThinkingDropBlockAndSystemSplit() throws Exception {
        AtomicInteger round = new AtomicInteger();
        action.set((exchange, body) -> {
            if (round.getAndIncrement() == 0) {
                sendSse(exchange, """
                        event: message_start
                        data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":50,"output_tokens":1,"cache_read_input_tokens":20,"cache_creation_input_tokens":10}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Plan: inspect file."}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG_ABC"}}

                        event: content_block_stop
                        data: {"type":"content_block_stop","index":0}

                        event: content_block_start
                        data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"read_file","input":{}}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"path\\":"}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\\"a.docx\\"}"}}

                        event: content_block_stop
                        data: {"type":"content_block_stop","index":1}

                        event: message_delta
                        data: {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":25}}

                        event: message_stop
                        data: {"type":"message_stop"}

                        """);
            } else {
                sendSse(exchange, """
                        event: message_start
                        data: {"type":"message_start","message":{"id":"msg_2","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":80,"output_tokens":1}}}

                        event: content_block_start
                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                        event: content_block_delta
                        data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Verified."}}

                        event: content_block_stop
                        data: {"type":"content_block_stop","index":0}

                        event: message_delta
                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":10}}

                        event: message_stop
                        data: {"type":"message_stop"}

                        """);
            }
        });

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-fake-1", baseUrl, "claude-opus-5-6", Duration.ofSeconds(10));
        ToolSpecification readFile = ToolSpecification.builder()
                .name("read_file")
                .description("Read a file")
                .parameters(JsonObjectSchema.builder().addStringProperty("path").required("path").build())
                .build();

        StringBuilder thinking = new StringBuilder();
        AtomicInteger cachedRead = new AtomicInteger(-1);
        CompletableFuture<Response<AiMessage>> turn1 = new CompletableFuture<>();
        model.generateWithCanceller(
                List.of(SystemMessage.from("stable-sys" + ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR + "volatile-sys"),
                        UserMessage.from("open a.docx")),
                List.of(readFile),
                new ReasoningStreamingHandler() {
                    @Override public void onNext(String token) {}
                    @Override public void onReasoning(String r) { thinking.append(r); }
                    @Override public void onCacheUsage(int p, int r, int w) { cachedRead.set(r); }
                    @Override public void onComplete(Response<AiMessage> r) { turn1.complete(r); }
                    @Override public void onError(Throwable e) { turn1.completeExceptionally(e); }
                });

        Response<AiMessage> r1 = turn1.get(5, TimeUnit.SECONDS);
        assertEquals("Plan: inspect file.", thinking.toString());
        assertEquals(20, cachedRead.get());
        assertEquals(FinishReason.TOOL_EXECUTION, r1.finishReason());
        assertEquals(1, r1.content().toolExecutionRequests().size());
        assertEquals("toolu_1", r1.content().toolExecutionRequests().get(0).id());
        assertEquals("{\"path\":\"a.docx\"}", r1.content().toolExecutionRequests().get(0).arguments());

        // Inspect Request 1: beta header, drop_block, no temp/top_p/top_k/budget, split system, no separator
        assertTrue(betaHeaders.get(0) != null && betaHeaders.get(0).contains("thinking-binding-controls-2026-08-01"));
        assertTrue("sk-ant-fake-1".equals(apiKeyHeaders.get(0)) || "Bearer sk-ant-fake-1".equals(apiKeyHeaders.get(0)),
                "Expected API key auth header, got: " + apiKeyHeaders.get(0));
        JsonNode req1 = JSON.readTree(bodies.get(0));
        assertTrue(req1.path("temperature").isMissingNode());
        assertTrue(req1.path("top_p").isMissingNode());
        assertTrue(req1.path("top_k").isMissingNode());
        assertEquals("adaptive", req1.path("thinking").path("type").asText());
        assertEquals("drop_block", req1.path("thinking").path("block_binding").path("prefix_mismatch_behavior").asText());
        assertTrue(req1.path("thinking").path("budget_tokens").isMissingNode());
        assertFalse(bodies.get(0).contains(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR));
        assertEquals(2, req1.path("system").size());
        assertEquals("stable-sys", req1.path("system").get(0).path("text").asText());
        assertEquals("ephemeral", req1.path("system").get(0).path("cache_control").path("type").asText());
        assertEquals("volatile-sys", req1.path("system").get(1).path("text").asText());
        assertTrue(req1.path("system").get(1).path("cache_control").isMissingNode());

        // Turn 2: pass assistant tool call + tool result; verify thinking block + tool_use + tool_result
        List<ChatMessage> turn2Msgs = List.of(
                UserMessage.from("open a.docx"),
                r1.content(),
                ToolExecutionResultMessage.from(r1.content().toolExecutionRequests().get(0), "file body"));
        Response<AiMessage> r2 = awaitComplete(h -> model.generateWithCanceller(turn2Msgs, List.of(readFile), h));
        assertEquals("Verified.", r2.content().text());

        JsonNode req2 = JSON.readTree(bodies.get(1));
        JsonNode assistantContent = req2.path("messages").get(1).path("content");
        assertEquals("thinking", assistantContent.get(0).path("type").asText());
        assertEquals("SIG_ABC", assistantContent.get(0).path("signature").asText());
        assertEquals("tool_use", assistantContent.get(1).path("type").asText());
        assertEquals("toolu_1", assistantContent.get(1).path("id").asText());
        JsonNode userResultContent = req2.path("messages").get(2).path("content");
        assertEquals("tool_result", userResultContent.get(0).path("type").asText());
        assertEquals("toolu_1", userResultContent.get(0).path("tool_use_id").asText());
    }

    @Test
    void refusalStopReasonProducesRefusedOwnAiException() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_ref","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"I cannot comply."}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"refusal","stop_sequence":null},"usage":{"output_tokens":5}}

                event: message_stop
                data: {"type":"message_stop"}

                """));

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-fake-ref", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        OwnAiException err = assertInstanceOf(OwnAiException.class,
                awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("bad")), null, h)));
        assertEquals(OwnAiProvider.CLAUDE, err.provider());
        assertEquals(OwnAiException.Reason.REFUSED, err.reason());
    }

    @Test
    void truncatedToolArgumentsAndMaxTokensNeverExecuteTools() throws Exception {
        // Case A: stop_reason=max_tokens with a tool_use block -> NEVER execute tools
        action.set((exchange, body) -> sendSse(exchange, """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_t1","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"partial text"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_cut","name":"edit_doc","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"text\\":\\"cut"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"max_tokens","stop_sequence":null},"usage":{"output_tokens":100}}

                event: message_stop
                data: {"type":"message_stop"}

                """));

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-fake-cut", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        Response<AiMessage> rA = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("edit")), null, h));
        assertFalse(rA.content().hasToolExecutionRequests(), "max_tokens must not execute tools");
        assertEquals("partial text", rA.content().text());
        assertEquals(FinishReason.LENGTH, rA.finishReason());

        // Case B: stop_reason=tool_use but partial_json is incomplete JSON (no text) -> EmptyResponseException
        action.set((exchange, body) -> sendSse(exchange, """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_t2","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_bad","name":"edit_doc","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"broken\\":"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":10}}

                event: message_stop
                data: {"type":"message_stop"}

                """));
        Throwable errB = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("edit")), null, h));
        assertInstanceOf(OpenRouterStreamingChatModel.EmptyResponseException.class, errB);
    }

    @Test
    void http401DoesNotRetryAndDoesNotLeakSecretKey() throws Exception {
        String secret = "sk-ant-api03-SUPER-SECRET-9999";
        AtomicInteger attempts = new AtomicInteger();
        action.set((exchange, body) -> {
            attempts.incrementAndGet();
            sendJson(exchange, 401,
                    "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key: " + secret + "\"}}");
        });

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                secret, baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        OwnAiException err = assertInstanceOf(OwnAiException.class,
                awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h)));
        assertEquals(1, attempts.get(), "maxRetries must be 0");
        assertEquals(OwnAiException.Reason.INVALID_KEY, err.reason());
        assertFalse(err.getMessage().contains(secret));
        assertFalse(err.toString().contains(secret));
        assertNull(err.getCause());
    }

    @Test
    void consultRoundNeverForcesSpecificTool() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                event: message_start
                data: {"type":"message_start","message":{"id":"msg_c","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"ok"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":2}}

                event: message_stop
                data: {"type":"message_stop"}

                """));

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-fake-c", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        ToolSpecification search = ToolSpecification.builder().name("search").description("search").build();
        awaitComplete(h -> model.consultRound(List.of(UserMessage.from("hi")), List.of(search), "search", h));
        JsonNode req = JSON.readTree(bodies.get(0));
        assertTrue(req.path("tool_choice").isMissingNode(), "Claude must not force a specific tool");
    }

    @Test
    void cancellationClosesStreamAndDeliversSingleCanceledIoException() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write(("event: message_start\n"
                    + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_can\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                    + "event: content_block_start\n"
                    + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                    + "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hi\"}}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            started.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-cancel", baseUrl, "claude-opus-5-6", Duration.ofSeconds(10));
        AtomicInteger errorCount = new AtomicInteger();
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        Runnable cancel = model.generateWithCanceller(List.of(UserMessage.from("wait")), null, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> r) { error.completeExceptionally(new AssertionError("unexpected complete")); }
            @Override public void onError(Throwable e) { errorCount.incrementAndGet(); error.complete(e); }
        });

        assertTrue(started.await(5, TimeUnit.SECONDS));
        cancel.run();
        Throwable t = error.get(5, TimeUnit.SECONDS);
        release.countDown();
        assertInstanceOf(IOException.class, t);
        assertEquals("Canceled", t.getMessage());
        assertEquals(1, errorCount.get());
    }

    @Test
    void splitUtf8MultibyteCharacterAcrossChunksAndSplitTextDeltasReassembleCleanly() throws Exception {
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            // Split the 3-byte UTF-8 character '法' (E6 B3 95) across two flushed writes
            String prefix = "event: message_start\n"
                    + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_utf8\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                    + "event: content_block_start\n"
                    + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                    + "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"";
            byte[] faBytes = "法".getBytes(StandardCharsets.UTF_8);
            assertEquals(3, faBytes.length);
            out.write(prefix.getBytes(StandardCharsets.UTF_8));
            out.write(faBytes, 0, 2); // first 2 bytes of '法'
            out.flush();
            out.write(faBytes, 2, 1); // remaining 1 byte of '法'
            out.write("律\"}}\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            String tail = "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"文书\"}}\n\n"
                    + "event: content_block_stop\n"
                    + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                    + "event: message_delta\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":4}}\n\n"
                    + "event: message_stop\n"
                    + "data: {\"type\":\"message_stop\"}\n\n";
            out.write(tail.getBytes(StandardCharsets.UTF_8));
            out.flush();
            exchange.close();
        });

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-utf8", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("法律文书", res.content().text());
        assertFalse(res.content().text().contains("\uFFFD"));
        assertEquals(FinishReason.STOP, res.finishReason());
        assertEquals("2026-10-21", versionHeaders.get(0));
        assertEquals("sk-ant-utf8", apiKeyHeaders.get(0));
    }

    @Test
    void unknownEventsBlocksDeltasAndExtraFieldsAreIgnoredWithoutError() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                event: message_start
                data: {"type":"message_start","future_top_field":123,"message":{"id":"m_unk","type":"message","role":"assistant","model":"claude-opus-5-6","content":[],"stop_reason":null,"extra_meta":{"a":1},"usage":{"input_tokens":10,"output_tokens":1,"server_tool_use":{"web_search_requests":2}}}}

                event: future_telemetry_event
                data: {"type":"future_telemetry_event","metrics":{"latency_ms":42}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"future_block_type","payload":{"k":"v"}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"citations_delta","citation":{"title":"doc"}}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":"","unknown_field":true}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"clean answer","extra":99}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":1}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null,"new_delta_flag":true},"usage":{"output_tokens":5}}

                event: message_stop
                data: {"type":"message_stop"}

                """));

        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-unk", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        AtomicInteger keepAlives = new AtomicInteger();
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from("hi")), null, new ReasoningStreamingHandler() {
            @Override public void onNext(String token) {}
            @Override public void onKeepAlive() { keepAlives.incrementAndGet(); }
            @Override public void onComplete(Response<AiMessage> r) { done.complete(r); }
            @Override public void onError(Throwable e) { done.completeExceptionally(e); }
        });
        Response<AiMessage> res = done.get(5, TimeUnit.SECONDS);
        assertEquals("clean answer", res.content().text());
        assertEquals(FinishReason.STOP, res.finishReason());
        assertTrue(keepAlives.get() >= 5, "unknown/lifecycle events must still report keep-alive");
    }

    @Test
    void halfJsonBeforeDisconnectNeverExecutesToolsAndFailsOrMarksTruncated() throws Exception {
        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-half", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));

        // Case A: half-JSON before any usable text -> EmptyResponseException (never STOP)
        action.set((exchange, body) -> {
            byte[] cut = ("event: message_start\n"
                    + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_h1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                    + "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_de").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, cut.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(cut);
            }
        });
        Throwable errA = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertInstanceOf(OpenRouterStreamingChatModel.EmptyResponseException.class, errA);

        // Case B: partial text + open tool_use + half-JSON disconnect -> FinishReason.LENGTH, 0 tools executed
        action.set((exchange, body) -> {
            byte[] cut = ("event: message_start\n"
                    + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_h2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                    + "event: content_block_start\n"
                    + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                    + "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"开始\"}}\n\n"
                    + "event: content_block_stop\n"
                    + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                    + "event: content_block_start\n"
                    + "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_half\",\"name\":\"edit_doc\",\"input\":{}}}\n\n"
                    + "event: content_block_delta\n"
                    + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"p\\\":\\\"cut").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, cut.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(cut);
            }
        });
        Response<AiMessage> resB = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("edit")), null, h));
        assertEquals("开始", resB.content().text());
        assertFalse(resB.content().hasToolExecutionRequests(), "half-JSON disconnect must never execute tools");
        assertEquals(FinishReason.LENGTH, resB.finishReason());
    }

    @Test
    void redirect302DoesNotFollowAndNeverSendsKeyOrBodyToSecondServer() throws Exception {
        assertClaudeBlocksRedirect(302);
    }

    @Test
    void redirect307DoesNotFollowAndNeverSendsKeyOrBodyToSecondServer() throws Exception {
        assertClaudeBlocksRedirect(307);
    }

    @Test
    void redirect308DoesNotFollowAndNeverSendsKeyOrBodyToSecondServer() throws Exception {
        assertClaudeBlocksRedirect(308);
    }

    private void assertClaudeBlocksRedirect(int statusCode) throws Exception {
        String syntheticKey = "sk-ant-synthetic-redirect-" + statusCode;
        String syntheticPrompt = "SYNTHETIC_REDIRECT_PROMPT_" + statusCode;
        AtomicInteger secondHits = new AtomicInteger();
        HttpServer secondServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        secondServer.createContext("/", exchange -> {
            secondHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            sendSse(exchange, "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
        });
        secondServer.start();
        try {
            String location = "http://localhost:" + secondServer.getAddress().getPort() + "/v1/messages";
            action.set((exchange, body) -> {
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(statusCode, -1);
                exchange.close();
            });

            ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                    syntheticKey, baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
            Throwable err = awaitError(h -> model.generateWithCanceller(
                    List.of(UserMessage.from(syntheticPrompt)), null, h));

            assertEquals(0, secondHits.get(), "Second server must receive 0 requests on HTTP " + statusCode);
            OwnAiException own = assertInstanceOf(OwnAiException.class, err);
            assertEquals(OwnAiProvider.CLAUDE, own.provider());
            assertTrue(own.taggedMessage().startsWith(OwnAiException.MARKER + ":claude:"));
            assertNull(own.getCause());
            assertFalse(own.toString().contains(syntheticKey));
            assertFalse(own.toString().contains(syntheticPrompt));
        } finally {
            secondServer.stop(0);
        }
    }

    @Test
    void otherOwnAiProvidersAlsoBlockRedirectsWithoutForwardingKeyOrBody() throws Exception {
        String syntheticPrompt = "SYNTHETIC_MULTI_PROVIDER_REDIRECT_PROMPT";
        AtomicInteger secondHits = new AtomicInteger();
        HttpServer secondServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        secondServer.createContext("/", exchange -> {
            secondHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            sendJson(exchange, 200, "{}");
        });
        secondServer.start();

        HttpServer redirectServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectServer.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location",
                    "http://localhost:" + secondServer.getAddress().getPort() + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        redirectServer.start();
        String redirectBase = "http://127.0.0.1:" + redirectServer.getAddress().getPort() + "/v1";
        try {
            // OpenAI Responses API
            OpenAiResponsesChatModel openai = new OpenAiResponsesChatModel(
                    "sk-oai-synthetic-redirect", redirectBase, "gpt-5.4", Duration.ofSeconds(5));
            Throwable oaiErr = awaitError(h -> openai.generateWithCanceller(
                    List.of(UserMessage.from(syntheticPrompt)), null, h));
            assertInstanceOf(OwnAiException.class, oaiErr);
            assertEquals(0, secondHits.get(), "OpenAI Responses must not follow 307 redirects");

            // DeepSeek / OpenRouter / Custom via OpenAiFormatChatModel -> OpenRouterStreamingChatModel.withOwnAccount
            for (OwnAiProvider p : List.of(OwnAiProvider.DEEPSEEK, OwnAiProvider.OPENROUTER, OwnAiProvider.CUSTOM)) {
                OpenAiFormatChatModel m = new OpenAiFormatChatModel(
                        p, "sk-fmt-synthetic-" + p.id(), redirectBase, "test-model", Duration.ofSeconds(5));
                Throwable err = awaitError(h -> m.generateWithCanceller(
                        List.of(UserMessage.from(syntheticPrompt)), null, h));
                assertInstanceOf(OwnAiException.class, err, p.id() + " must return OwnAiException on 307");
                assertEquals(0, secondHits.get(), p.id() + " must not follow 307 redirects");
            }
        } finally {
            redirectServer.stop(0);
            secondServer.stop(0);
        }
    }

    @Test
    void malformedToolDeltaEventAbortsWithUnreachableAndNeverSynthesizesEmptyArgs() throws Exception {
        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-malformed-tool", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));
        ToolSpecification editDoc = ToolSpecification.builder()
                .name("edit_doc")
                .description("Edit")
                .parameters(JsonObjectSchema.builder().addStringProperty("text").required("text").build())
                .build();

        // 1. Delimited malformed input_json_delta followed by valid content_block_stop + tool_use + message_stop
        //    -> MUST abort immediately with OwnAiException(UNREACHABLE), NEVER execute tool with {}
        action.set((exchange, body) -> sendSse(exchange,
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_bad1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_0\",\"name\":\"edit_doc\",\"input\":{}}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"abc\"}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n"));

        Throwable err = awaitError(h -> model.generateWithCanceller(
                List.of(UserMessage.from("edit")), List.of(editDoc), h));
        OwnAiException own = assertInstanceOf(OwnAiException.class, err);
        assertEquals(OwnAiException.Reason.UNREACHABLE, own.reason());

        // 2. Valid JSON input_json_delta with blank partial_json -> MUST NOT fall back to {}
        action.set((exchange, body) -> sendSse(exchange,
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_empty_delta\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_1\",\"name\":\"edit_doc\",\"input\":{}}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"\"}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n"));
        Throwable blankDeltaErr = awaitError(h -> model.generateWithCanceller(
                List.of(UserMessage.from("edit")), List.of(editDoc), h));
        assertInstanceOf(OpenRouterStreamingChatModel.EmptyResponseException.class, blankDeltaErr);

        // 3. Legitimate zero-arg tool (explicit empty input:{} and zero input_json_delta events, cleanly stopped) -> valid "{}"
        action.set((exchange, body) -> sendSse(exchange,
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_zero_arg\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu_ok\",\"name\":\"check_service\",\"input\":{}}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: message_delta\n"
                        + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\n"
                        + "event: message_stop\n"
                        + "data: {\"type\":\"message_stop\"}\n\n"));
        Response<AiMessage> okZeroArg = awaitComplete(h -> model.generateWithCanceller(
                List.of(UserMessage.from("check")), null, h));
        assertEquals(FinishReason.TOOL_EXECUTION, okZeroArg.finishReason());
        assertEquals(1, okZeroArg.content().toolExecutionRequests().size());
        assertEquals("{}", okZeroArg.content().toolExecutionRequests().get(0).arguments());
    }

    @Test
    void delimitedMalformedJsonEventAbortsWithUnreachableAndPreservesStreamedText() throws Exception {
        ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                "sk-ant-delim-bad", baseUrl, "claude-opus-5-6", Duration.ofSeconds(5));

        // Case A: text already streamed + delimited malformed JSON -> onNext keeps text, terminal error is UNREACHABLE (not LENGTH)
        action.set((exchange, body) -> sendSse(exchange,
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_d1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_start\n"
                        + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"法律 abc\"}}\n\n"
                        + "event: content_block_stop\n"
                        + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\n\n"));

        StringBuilder streamedText = new StringBuilder();
        CompletableFuture<Response<AiMessage>> doneA = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from("hi")), null, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { streamedText.append(token); }
            @Override public void onComplete(Response<AiMessage> r) { doneA.complete(r); }
            @Override public void onError(Throwable e) { doneA.completeExceptionally(e); }
        });
        ExecutionException exA = assertThrows(ExecutionException.class, () -> doneA.get(5, TimeUnit.SECONDS));
        OwnAiException ownA = assertInstanceOf(OwnAiException.class, exA.getCause());
        assertEquals(OwnAiException.Reason.UNREACHABLE, ownA.reason());
        assertEquals("法律 abc", streamedText.toString(), "already streamed text must be preserved");

        // Case B: no text + delimited malformed JSON -> UNREACHABLE (not EmptyResponseException)
        action.set((exchange, body) -> sendSse(exchange,
                "event: message_start\n"
                        + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"m_d2\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                        + "event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\"\n\n"));
        Throwable errB = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        OwnAiException ownB = assertInstanceOf(OwnAiException.class, errB);
        assertEquals(OwnAiException.Reason.UNREACHABLE, ownB.reason());
    }

    @Test
    void invalidHeaderKeyWithNewlineOrUnicodeDeliversSanitizedCallbackWithoutLeakingKey() throws Exception {
        String keyBase = "SYNTHETIC_MALFORMED_KEY_77319";
        for (String badKey : List.of(keyBase + "\nxx", keyBase + "中文")) {
            ClaudeStreamingChatModel model = new ClaudeStreamingChatModel(
                    badKey, baseUrl, "claude-opus-5-6", Duration.ofSeconds(3));
            CompletableFuture<Throwable> callbackErr = new CompletableFuture<>();
            assertDoesNotThrow(() -> model.generateWithCanceller(
                    List.of(UserMessage.from("hello")), null, new StreamingResponseHandler<>() {
                        @Override public void onNext(String token) {}
                        @Override public void onComplete(Response<AiMessage> r) {
                            callbackErr.completeExceptionally(new AssertionError("expected error"));
                        }
                        @Override public void onError(Throwable e) { callbackErr.complete(e); }
                    }));
            Throwable err = callbackErr.get(5, TimeUnit.SECONDS);
            OwnAiException own = assertInstanceOf(OwnAiException.class, err);
            assertEquals(OwnAiProvider.CLAUDE, own.provider());
            assertNull(own.getCause(), "sanitized exception must have no cause chain");
            java.io.StringWriter sw = new java.io.StringWriter();
            own.printStackTrace(new java.io.PrintWriter(sw));
            assertFalse(sw.toString().contains(keyBase), "stack trace/message must never contain raw key");
        }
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
}
