// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ReasoningStreamingHandler;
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
import java.util.ArrayList;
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

class OpenAiFormatChatModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private String baseUrl;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private final AtomicReference<HandlerAction> action = new AtomicReference<>();

    @FunctionalInterface
    interface HandlerAction {
        void handle(HttpExchange exchange, String body) throws IOException;
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "oai-fmt-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            HandlerAction fn = action.get();
            if (fn != null) {
                fn.handle(exchange, body);
            } else {
                sendSse(exchange, "data: [DONE]\n\n");
            }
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
    void streamingWithToolsAndDeepSeekReasoningReplayedVerbatim() throws Exception {
        AtomicInteger round = new AtomicInteger();
        action.set((exchange, body) -> {
            if (round.getAndIncrement() == 0) {
                sendSse(exchange, """
                        data: {"id":"ds-1","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Step 1: "}}]}

                        data: {"id":"ds-1","choices":[{"index":0,"delta":{"reasoning_content":"call read_file"}}]}

                        data: {"id":"ds-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_ds_1","type":"function","function":{"name":"read_file","arguments":"{\\"path\\":"}}]}}]}

                        data: {"id":"ds-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"a.docx\\"}"}}]},"finish_reason":"tool_calls"}]}

                        data: {"id":"ds-1","choices":[],"usage":{"prompt_tokens":20,"completion_tokens":15,"total_tokens":35}}

                        data: [DONE]

                        """);
            } else {
                sendSse(exchange, """
                        data: {"id":"ds-2","choices":[{"index":0,"delta":{"role":"assistant","content":"Done reading."},"finish_reason":"stop"}]}

                        data: {"id":"ds-2","choices":[],"usage":{"prompt_tokens":40,"completion_tokens":5,"total_tokens":45}}

                        data: [DONE]

                        """);
            }
        });

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-ds-fake-1", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5));
        ToolSpecification readFile = ToolSpecification.builder().name("read_file").description("read").build();

        StringBuilder streamedReasoning = new StringBuilder();
        CompletableFuture<Response<AiMessage>> turn1 = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from("check a.docx")), List.of(readFile), new ReasoningStreamingHandler() {
            @Override public void onNext(String token) {}
            @Override public void onReasoning(String r) { streamedReasoning.append(r); }
            @Override public void onComplete(Response<AiMessage> r) { turn1.complete(r); }
            @Override public void onError(Throwable e) { turn1.completeExceptionally(e); }
        });

        Response<AiMessage> r1 = turn1.get(5, TimeUnit.SECONDS);
        assertEquals("Step 1: call read_file", streamedReasoning.toString());
        assertTrue(r1.content().hasToolExecutionRequests());
        assertEquals("read_file", r1.content().toolExecutionRequests().get(0).name());
        assertEquals("{\"path\":\"a.docx\"}", r1.content().toolExecutionRequests().get(0).arguments());

        // Turn 2: pass assistant tool call + tool result back; verify reasoning_content is replayed verbatim.
        List<ChatMessage> turn2Msgs = new ArrayList<>();
        turn2Msgs.add(UserMessage.from("check a.docx"));
        turn2Msgs.add(r1.content());
        turn2Msgs.add(ToolExecutionResultMessage.from(r1.content().toolExecutionRequests().get(0), "file content"));

        CompletableFuture<Response<AiMessage>> turn2 = new CompletableFuture<>();
        model.generateWithCanceller(turn2Msgs, List.of(readFile), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> r) { turn2.complete(r); }
            @Override public void onError(Throwable e) { turn2.completeExceptionally(e); }
        });
        assertEquals("Done reading.", turn2.get(5, TimeUnit.SECONDS).content().text());

        JsonNode req2 = JSON.readTree(bodies.get(1));
        assertTrue(req2.path("thinking").isMissingNode(), "thinking stays enabled when reasoning history is complete");
        JsonNode assistantMsg = req2.path("messages").get(1);
        assertEquals("assistant", assistantMsg.path("role").asText());
        assertEquals("Step 1: call read_file", assistantMsg.path("reasoning_content").asText());
        assertEquals("Bearer sk-ds-fake-1", authHeaders.get(0));
    }

    @Test
    void deepSeekDisablesThinkingWhenHistoryMissingOrCappedOrForcedOrOneShot() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                data: {"id":"ds-x","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}

                data: [DONE]

                """));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-ds-fake-2", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5));
        ToolSpecification tool = ToolSpecification.builder().name("ping").description("ping").build();

        // 1. Missing reasoning_content in history (unknown tool call id)
        ToolExecutionRequest unknownCall = ToolExecutionRequest.builder()
                .id("call_missing_reasoning").name("ping").arguments("{}").build();
        awaitComplete(h -> model.generateWithCanceller(List.of(
                UserMessage.from("hi"), AiMessage.from(unknownCall),
                ToolExecutionResultMessage.from(unknownCall, "pong")), List.of(tool), h));
        assertEquals("disabled", JSON.readTree(bodies.get(0)).path("thinking").path("type").asText());

        // 2. Output cap (maxOutputTokens)
        awaitComplete(h -> model.generateForBlocking(List.of(UserMessage.from("hi")), null, 512, h));
        assertEquals("disabled", JSON.readTree(bodies.get(1)).path("thinking").path("type").asText());

        // 3. Forced tool choice
        awaitComplete(h -> model.consultRound(List.of(UserMessage.from("hi")), List.of(tool), "ping", h));
        assertEquals("disabled", JSON.readTree(bodies.get(2)).path("thinking").path("type").asText());

        // 4. One-shot small request
        OpenAiFormatChatModel oneShotModel = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-ds-fake-2", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5)).oneShot();
        awaitComplete(h -> oneShotModel.generateWithCanceller(List.of(UserMessage.from("title?")), null, h));
        assertEquals("disabled", JSON.readTree(bodies.get(3)).path("thinking").path("type").asText());
    }

    @Test
    void customWithBlankKeyOmitsAuthorizationHeader() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                data: {"id":"loc-1","choices":[{"index":0,"delta":{"role":"assistant","content":"local ok"},"finish_reason":"stop"}]}

                data: [DONE]

                """));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "", baseUrl, "qwen/local-7b", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("local ok", res.content().text());
        assertNull(authHeaders.get(0), "blank key must not send Authorization header");
    }

    @Test
    void truncatedOrMalformedToolArgumentsAreNeverExecuted() throws Exception {
        // Case A: finish_reason=length with a syntactically complete tool call
        action.set((exchange, body) -> sendSse(exchange, """
                data: {"id":"tr-1","choices":[{"index":0,"delta":{"role":"assistant","content":"partial","tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"edit","arguments":"{\\"a\\":1}"}}]},"finish_reason":"length"}]}

                data: [DONE]

                """));
        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.OPENROUTER, "sk-or-fake", baseUrl, "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        Response<AiMessage> rA = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("edit")), null, h));
        assertFalse(rA.content().hasToolExecutionRequests(), "truncated response must not emit tool calls");
        assertEquals("partial", rA.content().text());
        assertEquals(FinishReason.LENGTH, rA.finishReason());

        // Case B: incomplete JSON tool arguments with no text
        action.set((exchange, body) -> sendSse(exchange, """
                data: {"id":"tr-2","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"c2","type":"function","function":{"name":"edit","arguments":"{\\"a\\":\\"cut"}}]},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """));
        Throwable errB = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("edit")), null, h));
        assertInstanceOf(OpenRouterStreamingChatModel.EmptyResponseException.class, errB);
    }

    @Test
    void httpErrorsTranslateToOwnAiExceptionWithoutLeakingSecretKey() throws Exception {
        String secret = "sk-own-SECRET-DO-NOT-LEAK-777";
        action.set((exchange, body) -> sendJson(exchange, 401,
                "{\"error\":{\"message\":\"Invalid key " + secret + "\"}}"));
        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, secret, baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5));
        Throwable err = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        OwnAiException own = assertInstanceOf(OwnAiException.class, err);
        assertEquals(OwnAiProvider.DEEPSEEK, own.provider());
        assertEquals(OwnAiException.Reason.INVALID_KEY, own.reason());
        assertFalse(own.getMessage().contains(secret));
        assertFalse(own.toString().contains(secret));
        assertNull(own.getCause());
    }

    @Test
    void cancellationClosesConnectionAndDeliversSingleCanceledIoException() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        action.set((exchange, body) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            out.write("data: {\"id\":\"c\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-ds-cancel", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(10));
        AtomicInteger errorCount = new AtomicInteger();
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        Runnable cancel = model.generateWithCanceller(List.of(UserMessage.from("wait")), null, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { error.completeExceptionally(new AssertionError("should not complete")); }
            @Override public void onError(Throwable e) {
                errorCount.incrementAndGet();
                error.complete(e);
            }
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
    void corruptMiddleToolDeltaAbortsOwnAccountWithUnreachablePreservingTextAndZeroTools() throws Exception {
        String corruptChunk = "data: {\"id\":\"ds-c\",\"object\":\"chat.completion.chunk\",\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"first\\\":1,\"}}]},\"finish_reason\":null]\n\n";
        String sse = "data: {\"id\":\"ds-c\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"正在处理\"}}]}\n\n"
                + "data: {\"id\":\"ds-c\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"probe_1\",\"type\":\"function\",\"function\":{\"name\":\"probe_noop\",\"arguments\":\"{\"}}]}}]}\n\n"
                + corruptChunk
                + "data: {\"id\":\"ds-c\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"second\\\":2}\"}}]}}]}\n\n"
                + "data: {\"id\":\"ds-c\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";

        action.set((exchange, body) -> sendSse(exchange, sse));
        ToolSpecification probe = ToolSpecification.builder().name("probe_noop").description("noop").build();

        for (OwnAiProvider provider : List.of(OwnAiProvider.DEEPSEEK, OwnAiProvider.OPENROUTER, OwnAiProvider.CUSTOM)) {
            String key = "sk-synthetic-corrupt-" + provider.id();
            OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                    provider, key, baseUrl, "synthetic-model", Duration.ofSeconds(5));
            StringBuilder streamed = new StringBuilder();
            CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
            model.generateWithCanceller(List.of(UserMessage.from("run")), List.of(probe), new StreamingResponseHandler<>() {
                @Override public void onNext(String token) { streamed.append(token); }
                @Override public void onComplete(Response<AiMessage> r) { done.complete(r); }
                @Override public void onError(Throwable e) { done.completeExceptionally(e); }
            });

            ExecutionException ex = assertThrows(ExecutionException.class, () -> done.get(5, TimeUnit.SECONDS),
                    provider.id() + " must fail instead of emitting partial-argument tool call");
            OwnAiException own = assertInstanceOf(OwnAiException.class, ex.getCause());
            assertEquals(provider, own.provider());
            assertEquals(OwnAiException.Reason.UNREACHABLE, own.reason());
            assertNull(own.getCause());
            assertFalse(own.toString().contains(key));
            assertEquals("正在处理", streamed.toString(), "already streamed text must be preserved");
        }
    }

    @Test
    void corruptSchemaChunkAbortsOwnAccountWithUnreachableAndNeverEmitsTools() throws Exception {
        // Valid JSON, but violates ChatCompletionResponse schema (choices is not an array -> readValue throws IOException)
        String sse = "data: {\"id\":\"ds-s\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"probe_2\",\"type\":\"function\",\"function\":{\"name\":\"probe_noop\",\"arguments\":\"{\"}}]}}]}\n\n"
                + "data: {\"id\":\"ds-s\",\"choices\":\"corrupted-not-an-array\"}\n\n"
                + "data: {\"id\":\"ds-s\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"second\\\":2}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sse));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.OPENROUTER, "sk-synthetic-schema", baseUrl, "synthetic-model", Duration.ofSeconds(5));
        Throwable err = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("run")), null, h));
        OwnAiException own = assertInstanceOf(OwnAiException.class, err);
        assertEquals(OwnAiProvider.OPENROUTER, own.provider());
        assertEquals(OwnAiException.Reason.UNREACHABLE, own.reason());
        assertNull(own.getCause());
    }

    @Test
    void validJsonUnknownEventIsIgnoredCleanlyOnOwnAccount() throws Exception {
        String sse = "data: {\"type\":\"future_event\",\"extra\":1}\n\n"
                + "data: {\"id\":\"ds-u\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"clean ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sse));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.DEEPSEEK, "sk-synthetic-unknown", baseUrl, "deepseek-v4-pro", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("clean ok", res.content().text());
        assertEquals(FinishReason.STOP, res.finishReason());
    }

    @Test
    void officialChannelRetainsExistingIgnoreBehaviorOnCorruptChunk() throws Exception {
        String sse = "data: {\"id\":\"off-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello \"}}]}\n\n"
                + "data: {\"id\":\"off-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lost\"}\n\n"
                + "data: {\"id\":\"off-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sse));

        // Official channel (without withOwnAccount) keeps its existing behavior unchanged
        OpenRouterStreamingChatModel official = new OpenRouterStreamingChatModel(
                "sk-official-pin", baseUrl, "openai/gpt-5.4", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> official.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("hello world", res.content().text());
        assertEquals(FinishReason.STOP, res.finishReason());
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
