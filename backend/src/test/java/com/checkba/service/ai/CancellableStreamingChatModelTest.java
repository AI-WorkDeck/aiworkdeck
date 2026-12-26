// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CancellableStreamingChatModelTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastTurnHeader = new AtomicReference<>();
    private final AtomicReference<String> lastReqIdHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastTurnHeader.set(exchange.getRequestHeaders().getFirst("X-AWD-Turn"));
            lastReqIdHeader.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            String sse = """
                    data: {"id":"gen-own-1","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"}}]}

                    data: {"id":"gen-own-1","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12,"cost":0.0012}}

                    data: [DONE]

                    """;
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void withOwnAccountRunsRewriterLastAndDropsOfficialBillingTags() throws Exception {
        String turnTag = "286300000000000000000000000000c1"; // TurnGenerations is static: a tag no other test uses
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "awdai_fake_should_not_tag", baseUrl, "deepseek/deepseek-v4-pro",
                Duration.ofSeconds(5), 4, "high", null)
                .withOwnAccount(body -> {
                    try {
                        ObjectNode root = (ObjectNode) JSON.readTree(body);
                        // Must run after built-in rewrites (e.g. parallel_tool_calls from consultRound)
                        root.put("saw_parallel_before_rewrite", root.path("parallel_tool_calls").asBoolean(false));
                        root.put("own_rewritten", true);
                        return JSON.writeValueAsString(root);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });
        model.providerCostChannel = true;

        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        AtomicReference<BigDecimal> providerCost = new AtomicReference<>();
        ReasoningStreamingHandler handler = new ReasoningStreamingHandler() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
            @Override public String turnTag() { return turnTag; }
            @Override public void onProviderCost(BigDecimal costUsd) { providerCost.set(costUsd); }
        };

        ToolSpecification tool = ToolSpecification.builder().name("ping").description("ping").build();
        Runnable cancel = ((CancellableStreamingChatModel) model).consultRound(
                List.of(UserMessage.from("hi")), List.of(tool), "ping", handler);
        assertNotNull(cancel);

        Response<AiMessage> res = done.get(5, TimeUnit.SECONDS);
        assertEquals("ok", res.content().text());
        assertNull(lastTurnHeader.get(), "own account must never send X-AWD-Turn");
        assertNull(lastReqIdHeader.get(), "own account must never send X-Request-Id");
        assertNull(providerCost.get(), "own account must not report official provider cost");
        assertTrue(TurnGenerations.idsFor(turnTag).isEmpty(), "own account must not record TurnGenerations");
        assertFalse(TurnGenerations.incomplete(turnTag), "own account must not mark TurnGenerations incomplete");

        JsonNode sent = JSON.readTree(lastBody.get());
        assertTrue(sent.path("saw_parallel_before_rewrite").asBoolean());
        assertTrue(sent.path("own_rewritten").asBoolean());
    }

    @Test
    void withOwnAccountOmitsAuthorizationWhenApiKeyIsBlank() throws Exception {
        CancellableStreamingChatModel model = new OpenRouterStreamingChatModel(
                "", baseUrl, "local-model", Duration.ofSeconds(5)).withOwnAccount(null);
        CompletableFuture<Response<AiMessage>> done = new CompletableFuture<>();
        model.generateWithCanceller(List.of(UserMessage.from("hello")), null, new StreamingResponseHandler<>() {
            @Override public void onNext(String token) {}
            @Override public void onComplete(Response<AiMessage> response) { done.complete(response); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
        });
        assertEquals("ok", done.get(5, TimeUnit.SECONDS).content().text());
        assertNull(lastAuth.get(), "blank key must not send Authorization header");
    }

    @Test
    void streamBackedChatModelAcceptsAnyCancellableStreamingChatModel() {
        AtomicBoolean oneShotCalled = new AtomicBoolean();
        AtomicReference<Integer> capturedMaxTokens = new AtomicReference<>();
        CancellableStreamingChatModel custom = new CancellableStreamingChatModel() {
            @Override public String modelName() { return "custom-test"; }
            @Override public Runnable generateWithCanceller(List<ChatMessage> m, List<ToolSpecification> t, StreamingResponseHandler<AiMessage> h) {
                return () -> {};
            }
            @Override public Runnable generateForBlocking(List<ChatMessage> m, List<ToolSpecification> t, Integer maxOutputTokens, StreamingResponseHandler<AiMessage> h) {
                capturedMaxTokens.set(maxOutputTokens);
                h.onComplete(Response.from(AiMessage.from("from-interface"), new TokenUsage(3, 4)));
                return () -> {};
            }
            @Override public Runnable consultRound(List<ChatMessage> m, List<ToolSpecification> t, String tc, StreamingResponseHandler<AiMessage> h) {
                return () -> {};
            }
            @Override public CancellableStreamingChatModel oneShot() {
                oneShotCalled.set(true);
                return this;
            }
            @Override public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) {}
        };

        StreamBackedChatModel blocking = new StreamBackedChatModel(custom, Duration.ofSeconds(5), 512);
        assertTrue(oneShotCalled.get());
        assertSame(custom, blocking.streamingDelegate());
        assertNull(blocking.delegate());
        Response<AiMessage> res = blocking.generate(List.of(UserMessage.from("hi")));
        assertEquals("from-interface", res.content().text());
        assertEquals(512, capturedMaxTokens.get());
    }
}
