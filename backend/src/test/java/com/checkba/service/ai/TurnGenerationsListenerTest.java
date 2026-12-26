// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.junit.jupiter.api.AfterEach;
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

    @AfterEach
    void stop() { if (server != null) server.stop(0); }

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

    private static String tag(char c) { return String.valueOf(c).repeat(32); }

    @Test
    void intlCallInsideTurnRecordsGenerationId() throws Exception {
        String base = start("gen-intl-1");
        String tag = tag('a');
        PlatformTurnScope.run(tag, () -> model(base, "sk-or-synthetic").generate("hi"));
        assertEquals(List.of("gen-intl-1"), TurnGenerations.idsFor(tag));
        assertFalse(TurnGenerations.incomplete(tag));
    }

    @Test
    void intlCallWithoutIdMarksTurnIncomplete() throws Exception {
        String base = start(null);
        String tag = tag('b');
        PlatformTurnScope.run(tag, () -> model(base, "sk-or-synthetic").generate("hi"));
        assertEquals(List.of(), TurnGenerations.idsFor(tag));
        assertTrue(TurnGenerations.incomplete(tag));
    }

    @Test
    void cnPlatformKeyGetsNoListener() throws Exception {
        assertEquals(List.of(), ChatModelFactory.turnListeners("awdai_x"));
        String base = start("gen-cn");
        String tag = tag('c');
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
        TurnGenerations.finished(tag('d'), usage);
        TurnGenerations.finished(tag('e'), usage);
        assertEquals(tag('d'), TurnGenerations.claim(26321, 77, tag('d')), "the turn in scope wins among equal calls");
        assertEquals(tag('e'), TurnGenerations.claim(26321, 77, null), "recorded where no turn is in scope");
        assertNull(TurnGenerations.claim(26321, 77, null), "a call is claimed once");
        assertEquals(tag('f'), TurnGenerations.claim(26321, 78, tag('f')));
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
            var own = new OpenRouterStreamingChatModel("sk-or-own", base, "m", Duration.ofSeconds(10));
            PlatformTurnScope.run(tag('7'), () -> new StreamBackedChatModel(own, Duration.ofSeconds(10), null)
                    .generate(dev.langchain4j.data.message.UserMessage.from("hi")));
            assertEquals(List.of(), TurnGenerations.idsFor(tag('7')), "not even kept, so nothing can report it later");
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
        String tag = "2632000000000000000000000000cccc"; // the marks are static: a tag no other test uses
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
