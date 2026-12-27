// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Q24 intl (D36): a non-streamed intl platform call records OpenRouter's generation id under the turn. */
class TurnGenerationsListenerTest {

    private HttpServer server;

    private TurnGenerations.Listener listenerBefore;

    /** A cached Spring context leaves its listener installed; these tests need to start without one. */
    @BeforeEach
    void withoutListener() {
        listenerBefore = TurnGenerations.listener;
        TurnGenerations.listener = null;
    }

    @AfterEach
    void stop() {
        TurnGenerations.listener = listenerBefore;
        if (server != null) server.stop(0);
    }

    /** A non-streamed chat completion; {@code id} is what OpenRouter returns as the generation id. */
    private String start(String id) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            String idField = id == null ? "" : "\"id\":\"" + id + "\",";
            byte[] body = ("{" + idField + "\"object\":\"chat.completion\",\"model\":\"m\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    private static ChatLanguageModel model(String baseUrl, String apiKey) {
        return OpenAiChatModel.builder().apiKey(apiKey).baseUrl(baseUrl).modelName("m").maxRetries(0)
                .timeout(Duration.ofSeconds(10)).listeners(ChatModelFactory.turnListeners(apiKey))
                .logRequests(false).logResponses(false).build();
    }

    private static TurnGenerations.Listener listener(List<String> told) {
        return new TurnGenerations.Listener() {
            @Override public void keyObtained(String apiKey, String owner) {}
            @Override public Object payerNow(String apiKey) { return "payer"; }
            @Override public boolean paidBy(String tag, Object payer) { return "payer".equals(payer); }
            @Override public void onPlatformCall(String tag) { told.add(tag); }
        };
    }

    /** Turn state is kept per tag for the whole process, so a tag must not be shared with another test. */
    private static String newTag() { return java.util.UUID.randomUUID().toString().replace("-", ""); }

    @Test
    void intlCallInsideTurnRecordsGenerationId() throws Exception {
        String base = start("gen-intl-1");
        String tag = newTag();
        PlatformTurnScope.run(tag, () -> model(base, "sk-or-synthetic").generate("hi"));
        assertEquals(List.of("gen-intl-1"), TurnGenerations.idsFor(tag));
        assertFalse(TurnGenerations.incomplete(tag));
    }

    @Test
    void intlCallWithoutIdMarksTurnIncomplete() throws Exception {
        String base = start(null);
        String tag = newTag();
        PlatformTurnScope.run(tag, () -> model(base, "sk-or-synthetic").generate("hi"));
        assertEquals(List.of(), TurnGenerations.idsFor(tag));
        assertTrue(TurnGenerations.incomplete(tag));
    }

    @Test
    void cnPlatformKeyGetsNoListener() throws Exception {
        assertEquals(List.of(), ChatModelFactory.turnListeners("awdai_x"));
        String base = start("gen-cn");
        String tag = newTag();
        PlatformTurnScope.run(tag, () -> model(base, "awdai_x").generate("hi"));
        assertEquals(List.of(), TurnGenerations.idsFor(tag));
        assertFalse(TurnGenerations.incomplete(tag));
    }

    @Test
    void callOutsideATurnGetsATagOfItsOwnAndItsUsageRowFindsIt() throws Exception {
        List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        TurnGenerations.Listener before = TurnGenerations.listener;
        TurnGenerations.listener = listener(told);
        try {
            String base = start("gen-x");
            model(base, "sk-or-synthetic").generate("hi");
            assertEquals(1, told.size());
            assertEquals(List.of("gen-x"), TurnGenerations.idsFor(told.get(0)));
            PlatformTurnScope.run("not-a-tag", () -> model(base, "sk-or-synthetic").generate("hi"));
            assertNotEquals(told.get(0), told.get(1));
            assertEquals(List.of(), TurnGenerations.idsFor("not-a-tag"));
            java.util.Set<String> claimed = new java.util.HashSet<>(List.of(TurnGenerations.claim(3, 1, null), TurnGenerations.claim(3, 1, null)));
            assertTrue(claimed.containsAll(told), "each row is linked to one call");
        } finally {
            TurnGenerations.listener = before;
        }
    }

    @Test
    void aUsageRowIsLinkedByItsTokensNotByTheThreadItIsRecordedOn() {
        var usage = new dev.langchain4j.model.output.TokenUsage(26321, 77);
        String d = newTag(), e = newTag(), f = newTag();
        TurnGenerations.finished(d, usage);
        TurnGenerations.finished(e, usage);
        assertEquals(d, TurnGenerations.claim(26321, 77, d), "the turn in scope wins among equal calls");
        assertEquals(e, TurnGenerations.claim(26321, 77, null), "recorded where no turn is in scope");
        assertNull(TurnGenerations.claim(26321, 77, null), "a call is claimed once");
        assertEquals(f, TurnGenerations.claim(26321, 78, f));
    }

    @Test
    void ownKeyStreamsAreNotAnnouncedAndPlatformStreamsAre() throws Exception {
        List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        TurnGenerations.Listener before = TurnGenerations.listener;
        TurnGenerations.listener = listener(told);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = ("data: {\"id\":\"gen-s1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"}}]}\n\n"
                    + "data: {\"id\":\"gen-s1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":26322,\"completion_tokens\":5,\"total_tokens\":26327}}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        try {
            String tag = newTag();
            var own = new OpenRouterStreamingChatModel("sk-or-own", base, "m", Duration.ofSeconds(10));
            PlatformTurnScope.run(tag, () -> new StreamBackedChatModel(own, Duration.ofSeconds(10), null)
                    .generate(dev.langchain4j.data.message.UserMessage.from("hi")));
            assertEquals(List.of(), TurnGenerations.idsFor(tag), "not even kept, so nothing can report it later");
            assertTrue(told.isEmpty(), "own-key calls are the user's own business");
            assertNull(TurnGenerations.claim(26322, 5, null));
            var platform = new OpenRouterStreamingChatModel("sk-or-platform", base, "m", Duration.ofSeconds(10)).withPlatformChannel();
            new StreamBackedChatModel(platform, Duration.ofSeconds(10), null).generate(dev.langchain4j.data.message.UserMessage.from("hi"));
            assertEquals(1, told.size());
            assertEquals(told.get(0), TurnGenerations.claim(26322, 5, null));
        } finally {
            TurnGenerations.listener = before;
        }
    }

    @Test
    void streamWithoutGenerationIdMarksTurnIncomplete() {
        String tag = newTag();
        assertFalse(TurnGenerations.incomplete(tag));
        TurnGenerations.markIncomplete(tag);
        assertTrue(TurnGenerations.incomplete(tag));
    }

    @Test
    void theNonStreamedPayerIsTakenWhenTheRequestIsSent() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> account = new java.util.concurrent.atomic.AtomicReference<>("a");
        List<Object> paid = new java.util.concurrent.CopyOnWriteArrayList<>();
        TurnGenerations.Listener before = TurnGenerations.listener;
        TurnGenerations.listener = new TurnGenerations.Listener() {
            @Override public void keyObtained(String apiKey, String owner) {}
            @Override public Object payerNow(String apiKey) { return account.getAndSet("b"); }   // switched while it runs
            @Override public boolean paidBy(String tag, Object payer) { paid.add(payer); return true; }
            @Override public void onPlatformCall(String tag) {}
        };
        try {
            model(start("gen-payer"), "sk-or-synthetic").generate("hi");
            assertEquals(List.of("a"), paid);
        } finally {
            TurnGenerations.listener = before;
        }
    }
}
