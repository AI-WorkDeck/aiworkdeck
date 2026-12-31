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
    void ownAccountNeverShowsToolCallsWrittenAsTextNorRunsThemBesideAStructuredCall() throws Exception {
        action.set((exchange, body) -> sendSse(exchange, """
                data: {"id":"q-1","choices":[{"index":0,"delta":{"role":"assistant","content":"List first.\\n<todo_write>\\n<parameter=to"}}]}

                data: {"id":"q-1","choices":[{"index":0,"delta":{"content":"dos>\\n[]\\n</parameter>\\n</function>"}}]}

                data: {"id":"q-1","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"read","arguments":"{}"}}]}}]}

                data: {"id":"q-1","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """));
        OpenAiFormatChatModel model = new OpenAiFormatChatModel(OwnAiProvider.CUSTOM, "", baseUrl, "qwen3-coder", Duration.ofSeconds(5));
        StringBuilder streamed = new StringBuilder();
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        model.generate(List.of(UserMessage.from("hi")),
                List.of(ToolSpecification.builder().name("read").description("read").build(),
                        ToolSpecification.builder().name("todo_write").description("todo").build()),
                new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { streamed.append(token); }
            @Override public void onComplete(Response<AiMessage> r) { done.complete(r); }
            @Override public void onError(Throwable e) { done.completeExceptionally(e); }
        });
        AiMessage message = done.get(5, TimeUnit.SECONDS).content();
        String clean = "List first.\n<tool_code>todo_write({\"todos\":\"[]\"})</tool_code>";
        assertEquals(clean, streamed.toString());
        assertEquals(clean, message.text());
        assertEquals(List.of("read"), message.toolExecutionRequests().stream().map(ToolExecutionRequest::name).toList());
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
    void unreachableLocalServiceSaysTheAddressMustEndWithV1() throws Exception {
        // Ollama answers a path outside /v1 with a plain 404.
        action.set((exchange, body) -> {
            byte[] page = "404 page not found".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(404, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) { closedPort = socket.getLocalPort(); }

        for (String local : List.of(baseUrl, "http://127.0.0.1:" + closedPort)) {
            OwnAiException own = failure(local);
            assertEquals(OwnAiProvider.CUSTOM, own.provider());
            assertEquals(OwnAiException.Reason.UNREACHABLE, own.reason());
            assertTrue(own.taggedMessage().startsWith("AI_OWN_ACCOUNT:ollama:unreachable: "), own.taggedMessage());
            assertTrue(own.userMessage().contains("/v1"), own.userMessage());
        }
        // Any other address keeps its own message.
        IOException refused = new java.net.ConnectException("refused");
        assertEquals(new OwnAiException(OwnAiProvider.CUSTOM, OwnAiException.Reason.UNREACHABLE).getMessage(),
                OwnAiException.translate(OwnAiProvider.CUSTOM, "https://api.example.com", refused).getMessage());
        assertEquals(new OwnAiException(OwnAiProvider.DEEPSEEK, OwnAiException.Reason.UNREACHABLE).getMessage(),
                OwnAiException.translate(OwnAiProvider.DEEPSEEK, baseUrl, refused).getMessage());
    }

    private OwnAiException failure(String url) throws Exception {
        CompletableFuture<Throwable> failed = new CompletableFuture<>();
        new OpenAiFormatChatModel(OwnAiProvider.CUSTOM, "", url, "qwen3:8b", Duration.ofSeconds(5))
                .generateWithCanceller(List.of(UserMessage.from("hi")), null, new StreamingResponseHandler<>() {
                    @Override public void onNext(String token) { }
                    @Override public void onComplete(Response<AiMessage> r) { failed.completeExceptionally(new AssertionError("answered")); }
                    @Override public void onError(Throwable e) { failed.complete(e); }
                });
        return assertInstanceOf(OwnAiException.class, failed.get(20, TimeUnit.SECONDS));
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

    @Test
    void customOwnAccountToleratesNonEssentialQuirkFieldsInTextTurn() throws Exception {
        // Every chunk carries quirky non-essential fields commonly sent by custom/relay OpenAI-compatible services:
        // 13-digit ms created, decimal created, non-string system_fingerprint, empty/unknown delta.role, weird usage details.
        String sse = "data: {\"id\":\"q-1\",\"created\":1766750000123,\"system_fingerprint\":{\"v\":1},"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"你好\"}}]}\n\n"
                + "data: {\"id\":\"q-1\",\"created\":1766750000.5,\"system_fingerprint\":12345,"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"\",\"content\":\"，\"}}]}\n\n"
                + "data: {\"id\":\"q-1\",\"created\":1766750000999,\"system_fingerprint\":[\"fp\"],"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"model\",\"content\":\"世界\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"id\":\"q-1\",\"created\":1766750001000,\"choices\":[],"
                + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8,\"total_tokens\":\"20-weird\",\"completion_tokens_details\":\"n/a\",\"prompt_tokens_details\":123}}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sse));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-quirk-text", baseUrl, "relay-model", Duration.ofSeconds(5));
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("你好，世界", res.content().text());
        assertEquals(FinishReason.STOP, res.finishReason());
        assertNotNull(res.tokenUsage());
        assertEquals(12, res.tokenUsage().inputTokenCount());
        assertEquals(8, res.tokenUsage().outputTokenCount());

        // Unreadable usage (string/bad token types) must NOT fail the turn and must NOT report bogus usage.
        String sseBadUsage = "data: {\"id\":\"q-2\",\"created\":1766750000123,\"choices\":[{\"index\":0,\"delta\":{\"role\":\"\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":\"bad\",\"completion_tokens\":5}}\n\n"
                + "data: {\"id\":\"q-2\",\"choices\":[],\"usage\":\"not-an-object\"}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sseBadUsage));
        Response<AiMessage> resBadUsage = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
        assertEquals("ok", resBadUsage.content().text());
        assertEquals(FinishReason.STOP, resBadUsage.finishReason());
        assertNull(resBadUsage.tokenUsage(), "unreadable usage must be dropped, never reported as bogus numbers");
    }

    @Test
    void customOwnAccountToleratesNonEssentialQuirkFieldsInToolCallTurn() throws Exception {
        // Every tool-call chunk carries quirky role, tool_calls[].type ("" / unknown), 13-digit/decimal created,
        // non-string system_fingerprint, and weird usage details.
        String sse = "data: {\"id\":\"qt-1\",\"created\":1766750000123,\"system_fingerprint\":{\"build\":9},"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_q1\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\"}}]}}]}\n\n"
                + "data: {\"id\":\"qt-1\",\"created\":1766750000.25,\"system_fingerprint\":999,"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"\",\"tool_calls\":[{\"index\":0,\"type\":\"\",\"function\":{\"arguments\":\"\\\"a.docx\\\",\"}}]}}]}\n\n"
                + "data: {\"id\":\"qt-1\",\"created\":1766750000456,\"system_fingerprint\":true,"
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"custom_role\",\"tool_calls\":[{\"index\":0,\"type\":\"custom_tool\",\"function\":{\"arguments\":\"\\\"mode\\\":\\\"read\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: {\"id\":\"qt-1\",\"created\":1766750000789,\"choices\":[],"
                + "\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":10,\"completion_tokens_details\":{\"reasoning_tokens\":\"bad\"}}}\n\n"
                + "data: [DONE]\n\n";
        action.set((exchange, body) -> sendSse(exchange, sse));

        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-quirk-tool", baseUrl, "relay-model", Duration.ofSeconds(5));
        ToolSpecification readFile = ToolSpecification.builder().name("read_file").description("read").build();
        Response<AiMessage> res = awaitComplete(h -> model.generateWithCanceller(
                List.of(UserMessage.from("read a.docx")), List.of(readFile), h));
        assertEquals(FinishReason.TOOL_EXECUTION, res.finishReason());
        assertEquals(1, res.content().toolExecutionRequests().size());
        assertEquals("call_q1", res.content().toolExecutionRequests().get(0).id());
        assertEquals("read_file", res.content().toolExecutionRequests().get(0).name());
        assertEquals("{\"path\":\"a.docx\",\"mode\":\"read\"}", res.content().toolExecutionRequests().get(0).arguments());
    }

    @Test
    void customOwnAccountQuirkMatrixEachQuirkIndividually() throws Exception {
        // Exercises each individual quirk independently so regressions identify the exact offending field.
        List<String[]> cases = List.of(
                new String[]{"delta.role empty string",
                        "data: {\"id\":\"m1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"delta.role unknown value",
                        "data: {\"id\":\"m2\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"model\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"tool_calls[].type empty string",
                        "data: {\"id\":\"m3\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"type\":\"\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"tool_calls[].type unknown value",
                        "data: {\"id\":\"m4\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c2\",\"type\":\"custom_tool\",\"function\":{\"name\":\"ping\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"created 13-digit ms timestamp",
                        "data: {\"id\":\"m5\",\"created\":1766750000123,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"created decimal float",
                        "data: {\"id\":\"m6\",\"created\":1766750000.5,\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"system_fingerprint object",
                        "data: {\"id\":\"m7\",\"system_fingerprint\":{\"v\":1},\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"},
                new String[]{"usage completion_tokens_details string",
                        "data: {\"id\":\"m8\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"completion_tokens_details\":\"n/a\"}}\n\ndata: [DONE]\n\n"},
                new String[]{"usage prompt_tokens string",
                        "data: {\"id\":\"m9\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":\"bad\",\"completion_tokens\":3}}\n\ndata: [DONE]\n\n"}
        );
        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-matrix", baseUrl, "relay-model", Duration.ofSeconds(5));
        List<String> failedCases = new ArrayList<>();
        for (String[] c : cases) {
            action.set((exchange, body) -> sendSse(exchange, c[1]));
            try {
                Response<AiMessage> r = awaitComplete(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
                assertNotNull(r);
            } catch (Throwable t) {
                failedCases.add(c[0] + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        assertTrue(failedCases.isEmpty(), "Failed quirk cases: " + String.join(" | ", failedCases));
    }

    @Test
    void ownAccountStillRejectsCorruptedOrWrongTypeCriticalFields() throws Exception {
        List<String[]> badPayloads = List.of(
                new String[]{"invalid json", "data: {\"id\":\"b0\",\"choices\":[{\n\n"},
                new String[]{"non-object json array", "data: [1,2,3]\n\n"},
                new String[]{"choices wrong type", "data: {\"id\":\"b1\",\"choices\":\"not-array\"}\n\n"},
                new String[]{"delta wrong type", "data: {\"id\":\"b2\",\"choices\":[{\"index\":0,\"delta\":\"not-object\"}]}\n\n"},
                new String[]{"content wrong type number", "data: {\"id\":\"b3\",\"choices\":[{\"index\":0,\"delta\":{\"content\":123}}]}\n\n"},
                new String[]{"content wrong type object", "data: {\"id\":\"b4\",\"choices\":[{\"index\":0,\"delta\":{\"content\":{\"a\":1}}}]}\n\n"},
                new String[]{"tool_calls wrong type", "data: {\"id\":\"b5\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":\"bad\"}}]}\n\n"},
                new String[]{"tool_calls.index wrong type string", "data: {\"id\":\"b6\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":\"0\",\"function\":{\"name\":\"f\",\"arguments\":\"{}\"}}]}}]}\n\n"},
                new String[]{"function.name wrong type number", "data: {\"id\":\"b7\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":123,\"arguments\":\"{}\"}}]}}]}\n\n"},
                new String[]{"function.arguments wrong type object", "data: {\"id\":\"b8\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"f\",\"arguments\":{\"k\":1}}}]}}]}\n\n"},
                new String[]{"function.arguments wrong type number", "data: {\"id\":\"b9\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"f\",\"arguments\":123}}]}}]}\n\n"}
        );
        OpenAiFormatChatModel model = new OpenAiFormatChatModel(
                OwnAiProvider.CUSTOM, "sk-custom-strict", baseUrl, "relay-model", Duration.ofSeconds(5));
        for (String[] bad : badPayloads) {
            String sse = bad[1]
                    + "data: {\"id\":\"after\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c_bad\",\"type\":\"function\",\"function\":{\"name\":\"probe_noop\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                    + "data: [DONE]\n\n";
            action.set((exchange, body) -> sendSse(exchange, sse));
            Throwable err = awaitError(h -> model.generateWithCanceller(List.of(UserMessage.from("hi")), null, h));
            OwnAiException own = assertInstanceOf(OwnAiException.class, err, "case " + bad[0] + " must fail with OwnAiException");
            assertEquals(OwnAiException.Reason.UNREACHABLE, own.reason(), "case " + bad[0] + " must be UNREACHABLE");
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
