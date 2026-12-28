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

class OpenAiResponsesChatModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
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
            Thread t = new Thread(r, "oai-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/v1/responses", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            action.get().handle(exchange, body);
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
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
    void reasoningAndToolCallsAreReplayedInOriginalOrderWithEncryptedContent() throws Exception {
        AtomicInteger round = new AtomicInteger();
        action.set((exchange, body) -> {
            if (round.getAndIncrement() == 0) {
                sendSse(exchange, """
                        event: response.reasoning_summary_text.delta
                        data: {"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"Thinking A"}

                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":0,"item":{"id":"rs_1","type":"reasoning","summary":[{"type":"summary_text","text":"Thinking A"}],"encrypted_content":"ENC_BLOB_1"}}

                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":1,"item":{"id":"fc_item_1","type":"function_call","call_id":"call_oai_1","name":"read_doc","arguments":"{\\"id\\":1}"}}

                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":2,"item":{"id":"rs_2","type":"reasoning","summary":[{"type":"summary_text","text":"Thinking B"}],"encrypted_content":"ENC_BLOB_2"}}

                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":3,"item":{"id":"fc_item_2","type":"function_call","call_id":"call_oai_2","name":"read_doc","arguments":"{\\"id\\":2}"}}

                        event: response.completed
                        data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","usage":{"input_tokens":100,"output_tokens":30,"input_tokens_details":{"cached_tokens":40}}}}

                        """);
            } else {
                sendSse(exchange, """
                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","delta":"All done."}

                        event: response.completed
                        data: {"type":"response.completed","response":{"id":"resp_2","status":"completed","usage":{"input_tokens":150,"output_tokens":10}}}

                        """);
            }
        });

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-fake-1", baseUrl, "gpt-6.2-sol", Duration.ofSeconds(5));
        ToolSpecification readDoc = ToolSpecification.builder()
                .name("read_doc")
                .description("Read document")
                .parameters(JsonObjectSchema.builder().addIntegerProperty("id").required("id").build())
                .build();

        StringBuilder reasoning = new StringBuilder();
        AtomicInteger cachedTokens = new AtomicInteger(-1);
        CompletableFuture<Response<AiMessage>> turn1 = new CompletableFuture<>();
        model.generateWithCanceller(
                List.of(SystemMessage.from("stable" + ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR + "volatile"),
                        UserMessage.from("check docs")),
                List.of(readDoc),
                new ReasoningStreamingHandler() {
                    @Override public void onNext(String token) {}
                    @Override public void onReasoning(String r) { reasoning.append(r); }
                    @Override public void onCacheUsage(int p, int c, int w) { cachedTokens.set(c); }
                    @Override public void onComplete(Response<AiMessage> r) { turn1.complete(r); }
                    @Override public void onError(Throwable e) { turn1.completeExceptionally(e); }
                });

        Response<AiMessage> r1 = turn1.get(5, TimeUnit.SECONDS);
        assertEquals("Thinking A", reasoning.toString());
        assertEquals(40, cachedTokens.get());
        assertEquals(2, r1.content().toolExecutionRequests().size());
        assertEquals(FinishReason.TOOL_EXECUTION, r1.finishReason());

        // Inspect request 1 format: store=false, no temperature, flat tool with strict=false, separator stripped
        JsonNode req1 = JSON.readTree(bodies.get(0));
        assertFalse(req1.path("store").asBoolean(true));
        assertTrue(req1.path("temperature").isMissingNode(), "Responses API must not send temperature");
        assertEquals("reasoning.encrypted_content", req1.path("include").get(0).asText());
        assertEquals("auto", req1.path("reasoning").path("summary").asText());
        JsonNode tool0 = req1.path("tools").get(0);
        assertEquals("function", tool0.path("type").asText());
        assertEquals("read_doc", tool0.path("name").asText());
        assertFalse(tool0.path("strict").asBoolean(true));
        assertFalse(bodies.get(0).contains(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR));

        // Turn 2: verify exact original order [rs_1, fc_1, rs_2, fc_2] + encrypted_content
        List<ChatMessage> turn2Msgs = List.of(
                UserMessage.from("check docs"),
                r1.content(),
                ToolExecutionResultMessage.from(r1.content().toolExecutionRequests().get(0), "doc 1"),
                ToolExecutionResultMessage.from(r1.content().toolExecutionRequests().get(1), "doc 2"));
        Response<AiMessage> r2 = awaitComplete(h -> model.generateWithCanceller(turn2Msgs, List.of(readDoc), h));
        assertEquals("All done.", r2.content().text());

        JsonNode input2 = JSON.readTree(bodies.get(1)).path("input");
        assertEquals(7, input2.size()); // user + rs_1 + fc_1 + rs_2 + fc_2 + out_1 + out_2
        assertEquals("reasoning", input2.get(1).path("type").asText());
        assertEquals("ENC_BLOB_1", input2.get(1).path("encrypted_content").asText());
        assertEquals("function_call", input2.get(2).path("type").asText());
        assertEquals("call_oai_1", input2.get(2).path("call_id").asText());
        assertEquals("reasoning", input2.get(3).path("type").asText());
        assertEquals("ENC_BLOB_2", input2.get(3).path("encrypted_content").asText());
        assertEquals("function_call", input2.get(4).path("type").asText());
        assertEquals("call_oai_2", input2.get(4).path("call_id").asText());
        assertEquals("function_call_output", input2.get(5).path("type").asText());
        assertEquals("call_oai_1", input2.get(5).path("call_id").asText());
        assertEquals("function_call_output", input2.get(6).path("type").asText());
        assertEquals("call_oai_2", input2.get(6).path("call_id").asText());
    }

    @Test
    void incompleteResponseNeverExecutesTools() throws Exception {
        // Case A: incomplete with partial text + a tool call item -> text only, no tools
        action.set((exchange, body) -> sendSse(exchange, """
                event: response.output_text.delta
                data: {"type":"response.output_text.delta","delta":"Half answer"}

                event: response.output_item.done
                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","call_id":"c1","name":"write_file","arguments":"{\\"x\\":1}"}}

                event: response.incomplete
                data: {"type":"response.incomplete","response":{"id":"r_inc","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":50,"output_tokens":500}}}

                """));
        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-fake-2", baseUrl, "gpt-6.2-sol", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateForBlocking(
                List.of(UserMessage.from("go")), null, 500, h));
        assertFalse(res.content().hasToolExecutionRequests(), "incomplete must never emit tool calls");
        assertEquals("Half answer", res.content().text());
        assertEquals(FinishReason.LENGTH, res.finishReason());
        assertEquals(25_500, JSON.readTree(bodies.get(0)).path("max_output_tokens").asInt());
        assertEquals("low", JSON.readTree(bodies.get(0)).path("reasoning").path("effort").asText());

        // Case B: incomplete with tool call only (no text) -> OwnAiException (no tool execution, never silent empty)
        action.set((exchange, body) -> sendSse(exchange, """
                event: response.output_item.done
                data: {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","call_id":"c2","name":"write_file","arguments":"{\\"x\\":1}"}}

                event: response.incomplete
                data: {"type":"response.incomplete","response":{"id":"r_inc2","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}

                """));
        Throwable err = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("go")), null, h));
        assertInstanceOf(OwnAiException.class, err);
    }

    @Test
    void summaryRejectionRetriesOnceWithoutSummary() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        action.set((exchange, body) -> {
            if (attempts.getAndIncrement() == 0) {
                sendJson(exchange, 400,
                        "{\"error\":{\"message\":\"Your organization must be verified to generate reasoning summaries (reasoning.summary).\",\"param\":\"reasoning.summary\"}}");
            } else {
                sendSse(exchange, """
                        event: response.output_text.delta
                        data: {"type":"response.output_text.delta","delta":"Retry succeeded"}

                        event: response.completed
                        data: {"type":"response.completed","response":{"id":"resp_ok","status":"completed","usage":{"input_tokens":10,"output_tokens":5}}}

                        """);
            }
        });

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-fake-3", baseUrl, "gpt-6.2-sol", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("Retry succeeded", res.content().text());
        assertEquals(2, attempts.get());
        assertEquals("auto", JSON.readTree(bodies.get(0)).path("reasoning").path("summary").asText());
        assertTrue(JSON.readTree(bodies.get(1)).path("reasoning").path("summary").isMissingNode(),
                "retry must strip reasoning.summary");
    }

    @Test
    void refusalAndAuthErrorsTranslateWithoutLeakingKey() throws Exception {
        String secret = "sk-proj-SECRET-987654321";
        action.set((exchange, body) -> sendJson(exchange, 401,
                "{\"error\":{\"message\":\"Incorrect API key provided: " + secret + "\"}}"));
        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                secret, baseUrl, "gpt-6.2-sol", Duration.ofSeconds(5));
        OwnAiException authErr = assertInstanceOf(OwnAiException.class,
                awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h)));
        assertEquals(OwnAiException.Reason.INVALID_KEY, authErr.reason());
        assertFalse(authErr.getMessage().contains(secret));
        assertFalse(authErr.toString().contains(secret));

        action.set((exchange, body) -> sendSse(exchange, """
                event: response.refusal.done
                data: {"type":"response.refusal.done","refusal":"I cannot help with that."}

                event: response.completed
                data: {"type":"response.completed","response":{"id":"r_ref","status":"completed"}}

                """));
        OwnAiException refErr = assertInstanceOf(OwnAiException.class,
                awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("bad")), null, h)));
        assertEquals(OwnAiException.Reason.REFUSED, refErr.reason());
    }

    @Test
    void cancellationClosesConnectionAndDeliversSingleCanceledIoException() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            started.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        });

        OpenAiResponsesChatModel model = new OpenAiResponsesChatModel(
                "sk-oai-cancel", baseUrl, "gpt-6.2-sol", Duration.ofSeconds(10));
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
