// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * winpc QA 0.95.1: international platform chats failed at once with OpenRouter 402 "You requested up to 131072
 * tokens, but can only afford 16226". The agent turn sent no max_tokens, so OpenRouter reserved its fixed
 * per-request cap against the balance before the request reached a provider.
 */
class PlatformIntlOutputCapTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OK_STREAM = "data: {\"id\":\"g\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"role\":\"assistant\",\"content\":\"好的\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private SystemSettingService settings;
    private PlatformAiChannel channel;
    private ChatModelFactory factory;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("sk-or-static-key");
        properties.getOpenRouter().setBaseUrl(base);
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        channel = mock(PlatformAiChannel.class);
        when(channel.apiKey()).thenReturn("sk-or-v1-platform");
        when(channel.connection()).thenAnswer(inv -> new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp-p", null,
                channel.isBailian() ? "bailian" : "openrouter", channel.isBailian() ? base : "https://openrouter.ai/api/v1", null));
        factory = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(
                        mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(System.getProperty("java.io.tmpdir")),
                        "test"));
        factory.setProviderRoutingForTest(new com.checkba.config.AiProviderRoutingProperties(), 0);
        factory.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Each request gets the next canned reply (status, body); the last one repeats. */
    private void serve(List<Object[]> replies) {
        server.createContext("/api/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Object[] reply = replies.get(Math.min(bodies.size(), replies.size()) - 1);
            byte[] out = ((String) reply[1]).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", (int) reply[0] == 200 ? "text/event-stream" : "application/json");
            ex.sendResponseHeaders((int) reply[0], out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
    }

    private static String afford(int requested, int affordable, String limitSource) {
        return "{\"error\":{\"message\":\"This request requires more credits, or fewer max_tokens. You requested up to "
                + requested + " tokens, but can only afford " + affordable + ". To increase, visit https://openrouter.ai/settings/credits"
                + " and add more credits\",\"code\":402,\"metadata\":{\"limit_source\":\"" + limitSource + "\"}}}";
    }

    private record Outcome(Response<AiMessage> done, Throwable error) { }

    private Outcome run(StreamingChatLanguageModel model) throws Exception {
        AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        model.generate(List.of(UserMessage.from("你好")), new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> r) { done.set(r); settled.countDown(); }
            @Override public void onError(Throwable t) { error.set(t); settled.countDown(); }
        });
        assertTrue(settled.await(15, TimeUnit.SECONDS));
        return new Outcome(done.get(), error.get());
    }

    private StreamingChatLanguageModel intlStream() throws Exception {
        return PlatformAiUserScope.call(7L, () -> factory.getStreamingChatModel("deepseek/deepseek-v4-pro"));
    }

    private JsonNode body(int i) throws Exception {
        return MAPPER.readTree(bodies.get(i));
    }

    @Test
    @DisplayName("intl platform chat sends an explicit output cap (32768), not the OpenRouter worst case")
    void intlPlatformChatSendsAnOutputCap() throws Exception {
        serve(List.<Object[]>of(new Object[]{200, OK_STREAM}));
        Outcome o = run(intlStream());
        assertNull(o.error());
        assertEquals(32768, body(0).path("max_tokens").asInt(), bodies.get(0));
    }

    @Test
    @DisplayName("402 'can only afford N': retried once with max_tokens a little under N/2, and the turn completes")
    void affordableRefusalIsRetriedOnceWithASmallerCap() throws Exception {
        serve(List.of(new Object[]{402, afford(32768, 16226, "openrouter_credits")}, new Object[]{200, OK_STREAM}));
        Outcome o = run(intlStream());
        assertNull(o.error(), String.valueOf(o.error()));
        assertEquals("好的", o.done().content().text());
        assertEquals(2, bodies.size());
        int retried = body(1).path("max_tokens").asInt();
        // N is priced at the listed rate; the allowed providers reserve about twice that (live 2026-12-17: 8113 passed, 9000 did not)
        assertTrue(retried >= 7000 && retried <= 8113, "retry cap " + retried);
        assertEquals(body(0).path("provider"), body(1).path("provider"), "the retry keeps the intl provider policy");
    }

    @Test
    @DisplayName("402 'can only afford N' too small for a useful retry (N/2 under 2048): no retry, the 402 surfaces")
    void tinyAffordableIsNotRetried() throws Exception {
        serve(List.<Object[]>of(new Object[]{402, afford(32768, 3000, "openrouter_key_limit")}));
        Outcome o = run(intlStream());
        assertNotNull(o.error());
        assertEquals(1, bodies.size());
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(o.error()));
    }

    @Test
    @DisplayName("402 retried once only: a second refusal surfaces")
    void affordableRefusalIsRetriedOnlyOnce() throws Exception {
        serve(List.<Object[]>of(new Object[]{402, afford(32768, 16226, "openrouter_credits")}));
        Outcome o = run(intlStream());
        assertNotNull(o.error());
        assertEquals(2, bodies.size());
    }

    @Test
    @DisplayName("cn (Bailian) platform: no output cap added")
    void domesticPlatformSendsNoCap() throws Exception {
        when(channel.isBailian()).thenReturn(true);
        serve(List.<Object[]>of(new Object[]{200, OK_STREAM}));
        assertNull(run(intlStream()).error());
        assertFalse(body(0).has("max_tokens"), bodies.get(0));
    }

    @Test
    @DisplayName("Own key (BYOK OpenRouter): no output cap added")
    void byokSendsNoCap() throws Exception {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        serve(List.<Object[]>of(new Object[]{200, OK_STREAM}));
        assertNull(run(factory.getStreamingChatModel("deepseek/deepseek-v4-pro")).error());
        assertFalse(body(0).has("max_tokens"), bodies.get(0));
    }

    @Test
    @DisplayName("Classifier reads limit_source and the affordable token count from the 402 body")
    void classifierReadsTheAffordBody() {
        var err = new dev.ai4j.openai4j.OpenAiHttpException(402, afford(131072, 16226, "openrouter_credits"));
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(err));
        assertEquals("openrouter_credits", invoke("limitSource", err));
        assertEquals(16226, invoke("affordableTokens", err));
    }

    private static Object invoke(String name, Throwable err) {
        try {
            var m = LlmErrorClassifier.class.getDeclaredMethod(name, Throwable.class);
            m.setAccessible(true);
            return m.invoke(null, err);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("LlmErrorClassifier." + name + "(Throwable) is missing", e);
        }
    }
}
