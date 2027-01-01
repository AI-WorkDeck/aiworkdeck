// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.CancellableStreamingChatModel;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class OwnAiRoutingTest {

    private OwnAiAccounts accounts;
    private Map<String, String> db;
    private OwnAiSelection selection;
    private HttpServer server;
    private String serverBase;
    private volatile String sent;

    @BeforeEach
    void setUp() throws IOException {
        accounts = new OwnAiAccounts();
        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; })
                .when(settings).set(anyString(), anyString());
        selection = new OwnAiSelection(accounts, settings, true);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            byte[] sse = ("data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello-chat\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(sse); }
        });
        server.createContext("/v1/responses", exchange -> {
            sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] sse = ("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"hello-oai\"}\n\n"
                    + "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":5,\"output_tokens\":2}}}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(sse); }
        });
        server.createContext("/v1/messages", exchange -> {
            sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] sse = ("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-5-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n"
                    + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"hello-claude\"}}\n\n"
                    + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                    + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":2}}\n\n"
                    + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, sse.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(sse); }
        });
        server.start();
        serverBase = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void throwsExplicitOwnAiExceptionWhenNotReadyOrKeyMissingNeverReturnsNull() {
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        OwnAiRouting routing = new OwnAiRouting(accounts, selection);

        assertTrue(routing.active());
        OwnAiException notReadyStream = assertThrows(OwnAiException.class, () -> routing.streaming(null));
        assertEquals(OwnAiProvider.DEEPSEEK, notReadyStream.provider());
        assertEquals(OwnAiException.Reason.NOT_READY, notReadyStream.reason());

        OwnAiException notReadyBlock = assertThrows(OwnAiException.class, () -> routing.blocking(null));
        assertEquals(OwnAiException.Reason.NOT_READY, notReadyBlock.reason());

        // Hand over empty set -> ready=true, key missing -> NO_KEY (never falls back!)
        accounts.replaceAll(Map.of());
        OwnAiException noKeyStream = assertThrows(OwnAiException.class, () -> routing.streaming("deepseek-v4-pro"));
        assertEquals(OwnAiProvider.DEEPSEEK, noKeyStream.provider());
        assertEquals(OwnAiException.Reason.NO_KEY, noKeyStream.reason());

        OwnAiException noKeyBlock = assertThrows(OwnAiException.class, () -> routing.blocking("deepseek-flash"));
        assertEquals(OwnAiException.Reason.NO_KEY, noKeyBlock.reason());
    }

    @Test
    void foreignModelFromOldConversationFallsBackToActiveProvidersDefaultModel() {
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("sk-ds", null)));
        selection.setActive("deepseek");
        OwnAiRouting routing = new OwnAiRouting(accounts, selection);

        assertEquals("deepseek-v4-pro", routing.modelFor("anthropic/claude-sonnet-5"));
        assertEquals("deepseek-v4-pro", routing.modelFor(null));
        assertEquals("deepseek-flash", routing.modelFor("deepseek-flash"));
        assertEquals("deepseek-flash", routing.auxModel());
        assertFalse(routing.askOnly());
        assertEquals(List.of("deepseek-v4-pro", "deepseek-flash"), routing.automaticReviewModels());
    }

    /** What the two services with documented levels are sent; a level the model does not take never goes out. */
    @Test
    void thePickedReasoningLevelReachesTheProvider() throws Exception {
        accounts.replaceAll(Map.of("openai", new OwnAiAccounts.Account("sk-oai", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null), "deepseek", new OwnAiAccounts.Account("sk-ds", null)));
        OwnAiRouting routing = new OwnAiRouting(accounts, selection, Map.of(
                OwnAiProvider.OPENAI, serverBase + "/v1", OwnAiProvider.CLAUDE, serverBase, OwnAiProvider.DEEPSEEK, serverBase));

        selection.setActive("openai");
        assertEquals(List.of("low", "medium", "high"), routing.reasoningEfforts("gpt-6.2-sol"));
        assertEquals("{\"effort\":\"high\",\"summary\":\"auto\"}", ask(routing, "gpt-6.2-sol", "high").path("reasoning").toString());
        assertEquals("{\"summary\":\"auto\"}", ask(routing, "gpt-6.2-sol", null).path("reasoning").toString());
        assertEquals("{\"summary\":\"auto\"}", ask(routing, "gpt-6.2-sol", "extreme").path("reasoning").toString());

        selection.setActive("claude");
        assertEquals("{\"effort\":\"medium\"}", ask(routing, "claude-opus-5-6", "medium").path("output_config").toString());
        assertTrue(ask(routing, "claude-opus-5-6", null).path("output_config").isMissingNode());
        assertEquals(List.of(), routing.reasoningEfforts("claude-haiku-5-5"));
        assertTrue(ask(routing, "claude-haiku-5-5", "high").path("output_config").isMissingNode());

        selection.setActive("deepseek");
        assertEquals(List.of(), routing.reasoningEfforts("deepseek-v4-pro"));
        selection.setActive(null);
        assertEquals(List.of(), routing.reasoningEfforts("gpt-6.2-sol"));
    }

    private com.fasterxml.jackson.databind.JsonNode ask(OwnAiRouting routing, String model, String effort) throws Exception {
        var done = new java.util.concurrent.CompletableFuture<Void>();
        routing.streaming(model, Duration.ofSeconds(5), effort).generate(List.of(UserMessage.from("hi")),
                new dev.langchain4j.model.StreamingResponseHandler<AiMessage>() {
                    @Override public void onNext(String token) { }
                    @Override public void onComplete(Response<AiMessage> response) { done.complete(null); }
                    @Override public void onError(Throwable error) { done.completeExceptionally(error); }
                });
        done.get(10, java.util.concurrent.TimeUnit.SECONDS);
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(sent);
    }

    @Test
    void routesEachProviderToMatchingTransportAndSupportsBlockingCalls() {
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "openai", new OwnAiAccounts.Account("sk-oai", null),
                "claude", new OwnAiAccounts.Account("sk-ant", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null),
                "custom", new OwnAiAccounts.Account("", serverBase)
        ));
        OwnAiRouting routing = new OwnAiRouting(accounts, selection, Map.of(
                OwnAiProvider.DEEPSEEK, serverBase,
                OwnAiProvider.OPENAI, serverBase + "/v1",
                OwnAiProvider.CLAUDE, serverBase,
                OwnAiProvider.OPENROUTER, serverBase
        ));

        // DeepSeek
        selection.setActive("deepseek");
        CancellableStreamingChatModel ds = routing.streaming(null);
        assertInstanceOf(OpenAiFormatChatModel.class, ((AccountBoundChatModel) ds).delegate());
        assertEquals("hello-chat", routing.blocking(null, Duration.ofSeconds(5), null)
                .generate(List.of(UserMessage.from("hi"))).content().text());

        // OpenAI -> OpenAiResponsesChatModel
        selection.setActive("openai");
        CancellableStreamingChatModel oai = routing.streaming(null);
        assertInstanceOf(OpenAiResponsesChatModel.class, ((AccountBoundChatModel) oai).delegate());
        ChatLanguageModel oaiBlock = routing.blocking("gpt-6-luna", Duration.ofSeconds(5), null);
        Response<AiMessage> oaiResp = oaiBlock.generate(List.of(UserMessage.from("hi")));
        assertEquals("hello-oai", oaiResp.content().text());

        // Claude -> ClaudeStreamingChatModel
        selection.setActive("claude");
        CancellableStreamingChatModel claude = routing.streaming(null);
        assertInstanceOf(ClaudeStreamingChatModel.class, ((AccountBoundChatModel) claude).delegate());
        assertEquals("hello-claude", routing.blocking("claude-opus-5-6", Duration.ofSeconds(5), null)
                .generate(List.of(UserMessage.from("hi"))).content().text());

        // Custom local address -> askOnly=true, single model -> automaticReviewModels empty
        selection.setModels("custom", "local-llama", "");
        selection.setActive("custom");
        assertTrue(routing.askOnly());
        assertTrue(routing.automaticReviewModels().isEmpty());
        assertEquals("local-llama", routing.modelFor("gpt-6.2-sol"));
        assertEquals("hello-chat", routing.blocking(null, Duration.ofSeconds(5), null)
                .generate(List.of(UserMessage.from("hi"))).content().text());

        // Custom with two distinct models -> automaticReviewModels returns both
        selection.setModels("custom", "local-main", "local-aux");
        assertEquals(List.of("local-main", "local-aux"), routing.automaticReviewModels());
    }

    /** Newly filled in, saved by 0.100.0 candidates without /v1, and typed by hand with a trailing slash. */
    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:11434/v1", "http://127.0.0.1:11434", "http://127.0.0.1:11434/",
            "http://localhost:11434", "http://127.0.0.1:11434/v1/"})
    void localOllamaRequestsReachV1ChatCompletions(String savedAddress) throws IOException {
        List<String> paths = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer ollama;
        try {
            ollama = HttpServer.create(new InetSocketAddress("127.0.0.1", 11434), 0);
        } catch (java.net.BindException busy) {
            org.junit.jupiter.api.Assumptions.abort("Port 11434 is in use on this machine");
            return;
        }
        // Like Ollama: the OpenAI-compatible API exists under /v1 only.
        ollama.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            boolean found = "/v1/chat/completions".equals(exchange.getRequestURI().getPath());
            byte[] body = (found
                    ? "data: {\"id\":\"1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello-ollama\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    : "404 page not found").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", found ? "text/event-stream" : "text/plain");
            // The next case starts a new server on the same port; a kept-alive connection would be dead by then.
            exchange.getResponseHeaders().add("Connection", "close");
            exchange.sendResponseHeaders(found ? 200 : 404, body.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
        });
        ollama.start();
        try {
            accounts.replaceAll(Map.of("custom", new OwnAiAccounts.Account("", savedAddress)));
            selection.setModels("custom", "qwen3:8b", "");
            selection.setActive("custom");

            Response<AiMessage> answer = new OwnAiRouting(accounts, selection)
                    .blocking(null, Duration.ofSeconds(10), null).generate(List.of(UserMessage.from("hi")));

            assertEquals("hello-ollama", answer.content().text());
            assertEquals(List.of("/v1/chat/completions"), paths);
        } finally {
            ollama.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://api.example.com", "https://api.example.com:11434", "http://127.0.0.1:1234",
            "http://127.0.0.1:11434/openai", "https://gateway.example.com/api/"})
    void otherCustomAddressesStayExactlyAsSaved(String savedAddress) {
        accounts.replaceAll(Map.of("custom", new OwnAiAccounts.Account("fake-key", savedAddress)));
        selection.setModels("custom", "some-model", "");
        selection.setActive("custom");

        assertEquals(savedAddress, new OwnAiRouting(accounts, selection).connection().baseUrl());
    }
}
