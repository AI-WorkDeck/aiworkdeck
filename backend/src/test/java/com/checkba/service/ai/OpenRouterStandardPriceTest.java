// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.account.HttpAccountTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * International platform calls are made at the standard price: {@code provider.max_price} is the model's standard
 * price (USD per million tokens). A local server stands in for OpenRouter; nothing leaves the machine.
 */
class OpenRouterStandardPriceTest {
    /** Official channels always hand back the OpenRouter transport; the declared type is the shared interface (dev-board#2863). */
    private static OpenRouterStreamingChatModel openRouter(CancellableStreamingChatModel model) {
        return (OpenRouterStreamingChatModel) model;
    }


    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRO = "deepseek/deepseek-v4-pro";
    private static final String FLASH = "deepseek/deepseek-v4-flash";
    private static final String K3 = "moonshotai/kimi-k3";
    private static final String UNPRICED = "qwen/qwen3.7-flash";
    private static final String OK_STREAM = "data: {\"id\":\"g\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"role\":\"assistant\",\"content\":\"好的\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

    private static String host(String model, String provider, String prompt, String completion, String tier) {
        return "{\"model_id\":\"" + model + "\",\"provider_name\":\"" + provider + "\",\"service_tier\":"
                + (tier == null ? "null" : "\"" + tier + "\"") + ",\"pricing\":{\"prompt\":\"" + prompt
                + "\",\"completion\":\"" + completion + "\"}}";
    }

    private static final String LIST = "{\"data\":[" + String.join(",",
            host(PRO, "DeepInfra", "0.0000013", "0.0000026", null),
            host(PRO, "azure", "0.00000174", "0.00000348", "default"),
            host(PRO, "DeepInfra", "0.0000035", "0.000007", "priority"),
            host(PRO, "Azure", "0.000005", "0.000009", "ultrafast"),
            host(PRO, "Relace", "0.00001", "0.00002", null),
            host(FLASH, "DeepInfra", "0.00000014", "0.00000028", null),
            host("moonshotai/kimi-k3", "Moonshot AI", "0.000003", "0.000016", null),
            host("a/priority-only", "Parasail", "0.000001", "0.000002", "priority"),
            host("a/mixed", "Parasail", "0.000001", "0.000009", null),
            host("a/mixed", "Together", "0.000004", "0.000002", null),
            host("a/mixed", "Alibaba", "0.00009", "0.00009", null),
            host("a/broken", "Parasail", "-1", "0.000002", null),
            host("a/broken", "Parasail", "", "0.000002", null)) + "]}";

    /** Recorded answers of OpenRouter (HTTP 404), as received. */
    private static String recorded(String name) {
        try (var in = OpenRouterStandardPriceTest.class.getClassLoader().getResourceAsStream("ai/openrouter-refusals/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static final String OVER_PRICE = recorded("max-price");
    /** A 404 that does not say why. */
    private static final String NO_PROVIDER = "{\"error\":{\"code\":404,\"message\":\"No endpoints found\"}}";
    /** V4 Pro after a provider raised its price. */
    private static final String RAISED = LIST.replace("0.00000174", "0.0000022").replace("0.00000348", "0.0000044");
    private static final double[] SHIPPED = {1.91, 3.83};

    private HttpServer server;
    private String base;
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger listReads = new AtomicInteger();
    /** Every path asked for other than chat completions, the price list included. */
    private final List<String> otherPaths = new CopyOnWriteArrayList<>();
    private volatile int listStatus = 200, chatStatus = 200;
    /** The list is answered with headers and the start of the body, then nothing. */
    private volatile boolean listBodyStalls;
    private final CountDownLatch serverStops = new CountDownLatch(1);
    private volatile String chatReply = OK_STREAM, listReply = LIST;
    /** Requests refused with a 404, whatever {@link #chatStatus} says: a capped one because of the price. */
    private volatile java.util.function.Predicate<JsonNode> refuse = r -> false;
    /** Requests that get keep-alives until the caller hangs up. */
    private volatile java.util.function.Predicate<JsonNode> neverEnds = r -> false;
    private final CountDownLatch upstreamStarted = new CountDownLatch(1), upstreamCut = new CountDownLatch(1);
    private final AtomicReference<String> listAuthorization = new AtomicReference<>();
    private SystemSettingService settings;
    private PlatformAiChannel channel;
    private ChatModelFactory factory;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", ex -> {
            otherPaths.add(ex.getRequestURI().getPath());
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/api/v1/endpoints/zdr", ex -> {
            otherPaths.add(ex.getRequestURI().getPath());
            listReads.incrementAndGet();
            listAuthorization.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] out = listReply.getBytes(StandardCharsets.UTF_8);
            if (listBodyStalls) {
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out, 0, 20);
                ex.getResponseBody().flush();
                try { serverStops.await(60, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                ex.close();
                return;
            }
            ex.sendResponseHeaders(listStatus, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.createContext("/api/v1/chat/completions", ex -> {
            JsonNode request = JSON.readTree(ex.getRequestBody());
            requests.add(request);
            if (neverEnds.test(request)) { streamUntilCut(ex); return; }
            boolean no = refuse.test(request);
            byte[] out = (!no ? chatReply : request.path("provider").has("max_price") ? OVER_PRICE : NO_PROVIDER).getBytes(StandardCharsets.UTF_8);
            int status = no ? 404 : chatStatus;
            ex.getResponseHeaders().add("Content-Type", status == 200 ? "text/event-stream" : "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("sk-or-own-key");
        properties.getOpenRouter().setBaseUrl(base);
        properties.getOpenRouter().setDefaultModel(PRO);
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenAnswer(inv -> channel.isBailian()
                ? new PlatformAiKeyService.Resolved("awdai_x", "fp-cn", null, "bailian", base, null)
                : new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp-p", null));
        factory = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        com.checkba.config.AiProviderRoutingProperties routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setPreferredProviders(java.util.Map.of("z-ai/glm-5.2", List.of("wafer")));
        factory.setProviderRoutingForTest(routing, 0);
        factory.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        factory.treatAsOpenRouterEndpointForTest(base);
        factory.setStandardPricesForTest(prices());
    }

    @AfterEach
    void stop() {
        serverStops.countDown();
        server.stop(0);
    }

    private void streamUntilCut(com.sun.net.httpserver.HttpExchange ex) throws java.io.IOException {
        ex.getResponseHeaders().add("Content-Type", "text/event-stream");
        ex.getResponseHeaders().add("X-Provider-Name", "DeepInfra");
        ex.sendResponseHeaders(200, 0);
        OutputStream os = ex.getResponseBody();
        try {
            for (int i = 0; i < 1500; i++) {
                os.write(": OPENROUTER PROCESSING\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                upstreamStarted.countDown();
                Thread.sleep(20);
            }
        } catch (java.io.IOException hungUp) {
            upstreamCut.countDown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** With {@code platform.intl.price-list-refresh} on; the default (off) has its own tests below. */
    private OpenRouterStandardPrices prices() {
        PlatformIntlProperties intl = PlatformIntlProperties.defaults();
        intl.setPriceListRefresh(true);
        return new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl);
    }

    /** Desktop: local mode, the machine's limited key. Cloud: server mode, the key of the user it acts for. */
    private void runAs(boolean desktop) {
        ReflectionTestUtils.setField(factory, "localMode", desktop);
        if (!desktop) when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        when(channel.usesMachineKey(any())).thenReturn(desktop);
        assertTrue(factory.intlPlatform());
    }

    private Throwable stream(StreamingChatLanguageModel model) throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        model.generate(List.of(UserMessage.from("你好")), handler(error, settled));
        assertTrue(settled.await(15, TimeUnit.SECONDS));
        return error.get();
    }

    private static StreamingResponseHandler<AiMessage> handler(AtomicReference<Throwable> error, CountDownLatch settled) {
        return new StreamingResponseHandler<>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> r) { settled.countDown(); }
            @Override public void onError(Throwable t) { error.set(t); settled.countDown(); }
        };
    }

    private static void assertCap(double prompt, double completion, JsonNode provider) {
        JsonNode cap = provider.path("max_price");
        assertEquals(2, cap.size(), provider.toString());
        assertEquals(prompt, cap.path("prompt").asDouble(), 0.0, provider.toString());
        assertEquals(completion, cap.path("completion").asDouble(), 0.0, provider.toString());
    }

    /** The standard tier by name, and no endpoint order. */
    private static void assertStandardTierNoOrder(JsonNode request) {
        assertEquals("default", request.path("service_tier").asText(), request.toString());
        assertFalse(request.path("provider").has("order"), request.toString());
        assertFalse(request.path("provider").toString().contains("flex"), request.toString());
    }

    /** The provider object without the cap is exactly what the channel sent before. */
    private void assertOtherFieldsKept(String model, JsonNode provider) throws Exception {
        ObjectNode rest = provider.deepCopy();
        rest.remove("max_price");
        assertEquals(JSON.readTree(OpenRouterStreamingChatModel.withProviderRouting("{}",
                factory.zdrRoutingFor(model, true))).path("provider"), rest);
        assertTrue(rest.path("zdr").asBoolean());
        assertEquals("deny", rest.path("data_collection").asText());
        assertEquals("[\"DeepInfra\",\"Azure\"]", rest.path("only").toString());
        assertEquals(6, rest.path("ignore").size());
        assertTrue(rest.path("allow_fallbacks").asBoolean());
    }

    @ParameterizedTest(name = "desktop={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("streaming: the desktop's direct request and the cloud's request both carry the standard price")
    void streamingRequestsCarryTheStandardPrice(boolean desktop) throws Exception {
        runAs(desktop);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
        assertEquals(1, requests.size());
        assertStandardTierNoOrder(requests.get(0));
        assertCap(1.74, 3.48, requests.get(0).path("provider"));
        assertOtherFieldsKept(PRO, requests.get(0).path("provider"));
    }

    @ParameterizedTest(name = "desktop={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("non-streaming: chat, helper and bounded calls carry the standard price of the model they use")
    void nonStreamingRequestsCarryTheStandardPrice(boolean desktop) throws Exception {
        runAs(desktop);
        PlatformAiUserScope.call(8L, () -> factory.getChatModel(PRO).generate("hi"));
        PlatformAiUserScope.call(8L, () -> factory.getAuxChatModel().generate("hi"));
        PlatformAiUserScope.call(8L, () -> factory.getChatModel(PRO, Duration.ofSeconds(10), 300).generate("hi"));
        assertEquals(3, requests.size());
        for (JsonNode r : requests) assertStandardTierNoOrder(r);
        assertCap(1.74, 3.48, requests.get(0).path("provider"));
        assertOtherFieldsKept(PRO, requests.get(0).path("provider"));
        assertEquals(FLASH, requests.get(1).path("model").asText());
        assertCap(0.14, 0.28, requests.get(1).path("provider"));
        assertCap(1.74, 3.48, requests.get(2).path("provider"));
        assertEquals(1, listReads.get(), "the list is kept, not read for every request");
    }

    @Test
    @DisplayName("cloud-only entrances (assistant, captures), writing and AI PPT carry the standard price")
    void otherEntrancesCarryTheStandardPrice() throws Exception {
        runAs(false);
        PlatformAiUserScope.call(8L, () -> factory.getPlatformChatModel(Duration.ofSeconds(10), 300).model().generate("hi"));
        PlatformAiUserScope.call(8L, () -> factory.getPlatformAuxChatModel(Duration.ofSeconds(10), 300, false).model().generate("hi"));
        assertCap(1.74, 3.48, requests.get(0).path("provider"));
        assertCap(0.14, 0.28, requests.get(1).path("provider"));

        CountDownLatch settled = new CountDownLatch(1);
        OpenRouterStreamingChatModel writing = openRouter(PlatformAiUserScope.call(8L, () -> factory.getWritingModel(Duration.ofSeconds(10))));
        writing.generateCancellable(List.of(UserMessage.from("hi")), 512, handler(new AtomicReference<>(), settled));
        assertTrue(settled.await(15, TimeUnit.SECONDS));
        assertCap(0.14, 0.28, requests.get(2).path("provider"));
        for (JsonNode r : requests) assertStandardTierNoOrder(r);

        JsonNode ppt = JSON.readTree(factory.privacyProviderJson(PRO, "sk-or-v1-platform", base, false));
        assertCap(1.74, 3.48, ppt);
        assertOtherFieldsKept(PRO, ppt);
    }

    @Test
    @DisplayName("dictation: capped on the OpenRouter platform channel only, other provider fields kept")
    void dictationCarriesTheStandardPrice() throws Exception {
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, PRO));
        dictation.setStandardPricesForTest(prices());
        String or = "https://openrouter.ai/api/v1", body = "{\"model\":\"m\",\"provider\":{\"zdr\":true}}";
        var intl = new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null);
        JsonNode sent = JSON.readTree(dictation.atStandardPrice(body, intl, or, dictation.standardPriceFor(PRO, intl, or))), provider = sent.path("provider");
        assertStandardTierNoOrder(sent);
        assertCap(1.74, 3.48, provider);
        assertTrue(provider.path("zdr").asBoolean());
        JsonNode unpriced = JSON.readTree(dictation.atStandardPrice(body, intl, or, dictation.standardPriceFor("xiaomi/mimo-v2.5", intl, or)));
        assertStandardTierNoOrder(unpriced);
        assertFalse(unpriced.path("provider").has("max_price"));
        var cn = new PlatformAiKeyService.Resolved("awdai_x", "fp", null, "bailian", base, null);
        for (var c : List.of(java.util.Map.entry(cn, or), java.util.Map.entry(intl, "https://api.example.com/v1"))) {
            assertNull(dictation.standardPriceFor(PRO, c.getKey(), c.getValue()));
            assertEquals(body, dictation.atStandardPrice(body, c.getKey(), c.getValue(), null));
        }
    }

    @Test
    @DisplayName("China site: no provider object, and the price list is not even read")
    void domesticChannelIsUnchanged() throws Exception {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        when(channel.isBailian()).thenReturn(true);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
        PlatformAiUserScope.call(8L, () -> {
            try { return factory.getChatModel(PRO).generate("hi"); } catch (RuntimeException sseReplyToJsonClient) { return null; }
        });
        assertEquals(2, requests.size());
        for (JsonNode r : requests) assertFalse(r.has("provider") || r.has("service_tier"), r.toString());
        assertEquals(0, listReads.get());
    }

    @Test
    @DisplayName("own key: unchanged")
    void ownKeyIsUnchanged() throws Exception {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        assertNull(stream(factory.getStreamingChatModel("z-ai/glm-5.2")));
        factory.getChatModel("z-ai/glm-5.2").generate("hi");
        assertEquals(2, requests.size());
        for (JsonNode r : requests) {
            assertTrue(r.path("provider").has("order"), r.toString());
            assertFalse(r.path("provider").has("max_price") || r.has("service_tier"), r.toString());
        }
        assertEquals(0, listReads.get());
    }

    @ParameterizedTest(name = "desktop={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("no known price: no cap, the request goes out on the standard tier; its refusal is not resent")
    void withoutAPriceTheRequestGoesOutUncapped(boolean desktop) throws Exception {
        runAs(desktop);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(UNPRICED))));
        refuse = r -> true;
        assertNotNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(UNPRICED))));
        assertEquals(2, requests.size());
        assertEquals(1, listReads.get(), "no cap, so the list is not the reason");
        for (JsonNode r : requests) {
            assertStandardTierNoOrder(r);
            assertTrue(r.path("provider").path("zdr").asBoolean(), r.toString());
            assertFalse(r.path("provider").has("max_price"), r.toString());
        }
    }

    @ParameterizedTest(name = "desktop={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("list never read: the shipped copy gives the cap and the request goes out")
    void unreadableListFallsBackToTheShippedCopy(boolean desktop) throws Exception {
        listStatus = 503;
        runAs(desktop);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
        PlatformAiUserScope.call(8L, () -> factory.getChatModel(PRO).generate("hi"));
        assertEquals(2, requests.size());
        for (JsonNode r : requests) assertCap(SHIPPED[0], SHIPPED[1], r.path("provider"));
        assertFalse(JSON.readTree(factory.privacyProviderJson(PRO, "sk-or-v1-platform", base, false)).has("max_price"),
                "AI PPT cannot resend, so it only gets a cap from a list read within a day");
    }

    // ---------------- a refused cap may be out of date ----------------

    private void ask(boolean streaming) throws Exception {
        if (streaming) {
            Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO)));
            if (error != null) throw new IllegalStateException(error);
        } else {
            PlatformAiUserScope.call(8L, () -> factory.getChatModel(PRO).generate("hi"));
        }
    }

    private static boolean cappedBelow(JsonNode request, double prompt) {
        JsonNode cap = request.path("provider").path("max_price").path("prompt");
        return !cap.isMissingNode() && cap.asDouble() < prompt;
    }

    /** Everything but the cap is the same in both requests. */
    private static void assertOnlyTheCapDiffers(JsonNode first, JsonNode second) {
        ObjectNode a = first.deepCopy(), b = second.deepCopy();
        ((ObjectNode) a.path("provider")).remove("max_price");
        ((ObjectNode) b.path("provider")).remove("max_price");
        assertEquals(a, b);
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("price raised during the day: the list is read again and the request resent once with the new cap")
    void raisedPriceIsResentWithTheNewCap(boolean streaming) throws Exception {
        runAs(true);
        ask(streaming);
        listReply = RAISED;
        refuse = r -> cappedBelow(r, 2.2);
        ask(streaming);
        assertEquals(3, requests.size());
        assertCap(1.74, 3.48, requests.get(1).path("provider"));
        assertCap(2.2, 4.4, requests.get(2).path("provider"));
        assertOnlyTheCapDiffers(requests.get(1), requests.get(2));
        ask(streaming);
        assertEquals(4, requests.size(), "later requests use the new cap at once");
        assertEquals(2, listReads.get());
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("cap from the shipped copy, list unreadable: resent once without a cap, one log line with model and reason")
    void shippedCapIsDroppedWhenTheListCannotBeRead(boolean streaming) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OpenRouterStandardPrices.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            listStatus = 503;
            refuse = r -> r.path("provider").has("max_price");
            runAs(false);
            ask(streaming);
        } finally {
            logger.detachAppender(events);
        }
        assertEquals(2, requests.size());
        assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));
        assertFalse(requests.get(1).path("provider").has("max_price"));
        assertOnlyTheCapDiffers(requests.get(0), requests.get(1));
        assertStandardTierNoOrder(requests.get(1));
        assertEquals(List.of("No provider for model " + PRO + " at the cap sent, sending once more without a cap"),
                events.list.stream().map(e -> e.getFormattedMessage()).filter(m -> m.startsWith("No provider")).toList());
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("today's list has the same price: resent once without a cap all the same, instead of failing the request")
    void unchangedPriceIsResentWithoutTheCap(boolean streaming) throws Exception {
        runAs(true);
        refuse = r -> r.path("provider").has("max_price");
        ask(streaming);
        assertEquals(2, listReads.get());
        assertEquals(2, requests.size());
        assertCap(1.74, 3.48, requests.get(0).path("provider"));
        assertUncappedOtherwiseTheSame(requests.get(0), requests.get(1));
    }

    @Test
    @DisplayName("the resend is refused too: reported, no third request")
    void resendHappensOnce() throws Exception {
        listStatus = 503;
        refuse = r -> true;
        runAs(true);
        Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO)));
        assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, LlmErrorClassifier.classify(error));
        assertEquals("modelUnavailable", AiFailureNotices.keyFor(LlmErrorClassifier.classify(error), error));
        assertEquals(2, requests.size());
    }

    @Test
    @DisplayName("resent only when the answer says the price is why: not for the data policy, an overloaded provider or an empty 503")
    void onlyPriceRefusalsAreResent() throws Exception {
        listStatus = 503;
        runAs(true);
        record Answer(int status, String body, int sent) {}
        for (Answer a : List.of(
                new Answer(404, OVER_PRICE, 2),
                new Answer(404, NO_PROVIDER, 1),
                new Answer(404, "{\"error\":{\"code\":404,\"message\":\"No endpoints found matching your data policy (Zero data retention)\"}}", 1),
                new Answer(404, "{\"error\":{\"message\":\"No endpoints available matching your guardrail restrictions and data policy\"}}", 1),
                new Answer(503, "{\"error\":{\"code\":503,\"message\":\"There is no available model provider that meets your routing requirements\"}}", 2),
                new Answer(503, "{\"error\":{\"code\":503,\"message\":\"x\",\"metadata\":{\"error_type\":\"provider_overloaded\"}}}", 1),
                new Answer(503, "{\"error\":{\"code\":503,\"message\":\"The model is overloaded\"}}", 1),
                new Answer(503, "", 1))) {
            requests.clear();
            chatStatus = a.status();
            chatReply = a.body();
            assertNotNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
            assertEquals(a.sent(), requests.size(), a.toString());
        }
        for (int status : new int[]{404, 503}) assertFalse(OpenRouterStandardPrices.refusedForPrice(status, null));
        for (int status : new int[]{400, 401, 402, 403, 429, 500, 502, 504}) assertFalse(OpenRouterStandardPrices.refusedForPrice(status, OVER_PRICE));
    }

    private static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> refusals() {
        String funnel = "\"routing_funnel\":[{\"step\":\"Filter by Max Price\",\"endpoint_count\":2}],";
        String withStep = "{\"error\":{\"message\":\"m\",\"code\":404,\"metadata\":{" + funnel + "\"failed_routing_step\":\"%s\"}}}";
        return java.util.stream.Stream.of(
                refusal("recorded: cap below every provider", recorded("max-price"), "PRICE"),
                refusal("recorded: cap below the allowed providers only", recorded("allowed-providers-after-price"), "PRICE"),
                refusal("recorded: ignored providers", recorded("ignored-providers"), "PROVIDERS"),
                refusal("recorded: provisional providers", recorded("provisional-providers"), "UNKNOWN"),
                refusal("recorded: zero retention", recorded("data-policy"), "DATA_POLICY"),
                refusal("allowed providers, price removed none", recorded("allowed-providers-after-price")
                        .replace(",{\"step\":\"Filter by Max Price\",\"endpoint_count\":2}", ""), "PROVIDERS"),
                refusal("ignored providers after the price", withStep.formatted("Filter by Ignored Providers"), "PRICE"),
                refusal("other case and spaces", withStep.formatted("  FILTER by max price "), "PRICE"),
                refusal("zero retention after the price", withStep.formatted("Filter by Data Policy"), "DATA_POLICY"),
                refusal("provisional providers after the price", withStep.formatted("Filter by Provisional Providers"), "UNKNOWN"),
                refusal("a step not known here", withStep.formatted("Filter by Moon Phase"), "UNKNOWN"),
                refusal("no metadata", NO_PROVIDER, "UNKNOWN"),
                refusal("no metadata, data policy wording",
                        "{\"error\":{\"code\":404,\"message\":\"No endpoints found matching your data policy\"}}", "DATA_POLICY"),
                refusal("metadata without the failed step", "{\"error\":{\"code\":404,\"metadata\":{" + funnel + "\"x\":1}}}", "UNKNOWN"),
                refusal("cut off", recorded("max-price").substring(0, recorded("max-price").length() - 3), "UNKNOWN"),
                refusal("not JSON", "Not Found", "UNKNOWN"),
                refusal("empty", "", "UNKNOWN"));
    }

    private static org.junit.jupiter.params.provider.Arguments refusal(String name, String body, String kind) {
        return org.junit.jupiter.params.provider.Arguments.of(name, body, kind);
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("refusals")
    @DisplayName("a refusal is resent, once and without the cap only, when the price is why; anything else is reported at once")
    void refusalsByRoutingStep(String name, String body, String kind) throws Exception {
        assertEquals(kind, OpenRouterStandardPrices.refusal(body).name());
        boolean price = kind.equals("PRICE");
        listStatus = 503;
        chatStatus = 404;
        chatReply = body;
        runAs(true);
        for (boolean streaming : new boolean[]{true, false}) {
            requests.clear();
            Throwable error;
            if (streaming) error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO)));
            else error = assertThrows(Exception.class, () -> ask(false));
            assertEquals(price ? 2 : 1, requests.size());
            assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));   // the second round too: nothing remembered
            if (price) assertUncappedOtherwiseTheSame(requests.get(0), requests.get(1));
            if (streaming) {
                var expected = kind.equals("DATA_POLICY") ? LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE : LlmErrorClassifier.Kind.MODEL_UNAVAILABLE;
                assertEquals(expected, LlmErrorClassifier.classify(error));
                assertEquals(kind.equals("DATA_POLICY") ? "dataPolicyUnavailable" : "modelUnavailable", AiFailureNotices.keyFor(expected, error));
            }
        }

        requests.clear();
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, PRO));
        dictation.setStandardPricesForTest(prices());
        dictation.openRouterEndpointForTest = base;
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        assertThrows(IllegalStateException.class, () -> dictation.transcribe(1L, 5L, audio, "wav", 1000));
        assertEquals(price ? 2 : 1, requests.size(), "dictation");
    }

    @Test
    @DisplayName("what a user reads for these refusals: try later or pick another model; no price, no privacy, in every language")
    void refusalNoticesSayWhatToDo() throws Exception {
        JsonNode notices = JSON.readTree(getClass().getClassLoader().getResourceAsStream("i18n/ai-failure-notices.json"));
        for (String key : List.of("modelUnavailable", "dataPolicyUnavailable")) {
            assertEquals(20, notices.path(key).size());
            String zh = notices.path(key).path("zh-CN").asText(), en = notices.path(key).path("en-US").asText();
            assertTrue(zh.contains("稍后重试") && zh.contains("换一个模型"), zh);
            assertTrue(en.contains("another model"), en);
            assertFalse(zh.matches(".*(价格|隐私|数据|留存).*") || en.matches("(?i).*(price|privacy|data|retention).*"), zh + en);
        }
    }

    @Test
    @DisplayName("log: model, status, kind and the step as named, on one line and cut to 80; not the message, not the request")
    void theFailedStepIsLogged() throws Exception {
        var root = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.checkba");
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        root.addAppender(events);
        String secret = "SECRET-MESSAGE", asked = "你好";
        try {
            listStatus = 503;
            chatStatus = 404;
            runAs(true);
            for (String step : List.of("Filter by Max Price", "Filter by Moon\\nPhase " + "x".repeat(200))) {
                chatReply = "{\"error\":{\"message\":\"" + secret + "\",\"code\":404,\"metadata\":{\"available_providers\":[\"" + secret
                        + "\"],\"failed_routing_step\":\"" + step + "\"}}}";
                assertNotNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
            }
            chatReply = NO_PROVIDER;
            assertNotNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO))));
        } finally {
            root.detachAppender(events);
        }
        List<String> all = List.copyOf(events.list).stream().map(e -> e.getFormattedMessage()).toList();
        String line = "OpenRouter had no endpoint: model=" + PRO + " status=404 kind=";
        assertEquals(List.of(line + "PRICE step=Filter by Max Price", line + "PRICE step=Filter by Max Price",
                line + "UNKNOWN step=" + ("Filter by Moon Phase " + "x".repeat(200)).substring(0, 80),
                line + "UNKNOWN step=-"), all.stream().filter(m -> m.startsWith("OpenRouter had no endpoint")).toList());
        for (String m : all) assertFalse(m.contains(secret) || m.contains(asked), m);
    }

    @Test
    @DisplayName("consent withdrawn before the resend: nothing more is sent")
    void withdrawnConsentStopsTheResend() throws Exception {
        listStatus = 503;
        refuse = r -> true;
        var model = new OpenRouterStreamingChatModel("sk-or-x", base, PRO, Duration.ofSeconds(10))
                .withStandardPrices(prices())
                .withBeforeSend(() -> { if (!requests.isEmpty()) throw new IllegalStateException("withdrawn"); });
        assertEquals("withdrawn", stream(model).getMessage());
        assertEquals(1, requests.size());
    }

    @Test
    @DisplayName("dictation, as sent: capped, and resent once without a cap when the shipped cap finds no provider")
    void dictationIsResentToo() throws Exception {
        listStatus = 503;
        refuse = r -> r.path("provider").has("max_price");
        chatReply = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, PRO));
        dictation.setStandardPricesForTest(prices());
        dictation.openRouterEndpointForTest = base;
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        assertEquals("hello", dictation.transcribe(1L, 5L, audio, "wav", 1000).text());
        assertEquals(2, requests.size());
        assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));
        assertStandardTierNoOrder(requests.get(1));
        assertOnlyTheCapDiffers(requests.get(0), requests.get(1));
    }

    @Test
    @DisplayName("forced reads are at most one every ten minutes; between them, or when a read brings nothing new, the cap is dropped")
    void forcedReadsAreTenMinutesApart() {
        AtomicLong now = new AtomicLong(1_000);
        OpenRouterStandardPrices prices = prices();
        prices.clock = now::get;
        var used = prices.of(PRO);
        assertNull(prices.afterRefusal(PRO, used), "same price");
        listReply = RAISED;
        now.addAndGet(599_999);
        assertNull(prices.afterRefusal(PRO, used), "too soon to read again");
        assertEquals(2, listReads.get());
        now.addAndGet(1);
        var raised = new OpenRouterStandardPrices.Price(2.2, 4.4);
        assertEquals(raised, prices.afterRefusal(PRO, used));
        assertEquals(raised, prices.afterRefusal(PRO, used), "another request with the old cap");
        assertEquals(3, listReads.get());
        listReply = LIST.replace(PRO, "a/other");
        now.addAndGet(600_000);
        assertNull(prices.afterRefusal(PRO, raised), "gone from the list");
        listStatus = 503;
        now.addAndGet(600_000);
        var flash = prices.of(FLASH);
        assertNull(prices.afterRefusal(FLASH, flash), "unreadable");
    }

    @Test
    @DisplayName("AI PPT: no cap from a list older than a day")
    void pptGetsNoCapFromAnOldList() {
        AtomicLong now = new AtomicLong(1_000);
        OpenRouterStandardPrices prices = prices();
        prices.clock = now::get;
        assertNotNull(prices.ofToday(PRO));
        listStatus = 503;
        now.addAndGet(86_400_000);
        assertNotNull(prices.ofToday(PRO), "exactly a day");
        now.addAndGet(1);
        assertNull(prices.ofToday(PRO));
    }

    @ParameterizedTest(name = "refresh={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("AI PPT: a model with a ceiling is capped whether the list is read or not; others and other channels as before")
    void pptIsCappedForAModelWithACeiling(boolean refresh) throws Exception {
        PlatformIntlProperties intl = PlatformIntlProperties.defaults();
        intl.setPriceListRefresh(refresh);
        factory.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl));
        runAs(true);
        JsonNode ppt = JSON.readTree(factory.privacyProviderJson(K3, "sk-or-v1-platform", base, false));
        assertCap(3.3, 16.5, ppt);
        assertTrue(ppt.path("zdr").asBoolean());
        assertEquals(refresh, JSON.readTree(factory.privacyProviderJson(PRO, "sk-or-v1-platform", base, false)).has("max_price"));
        assertFalse(JSON.readTree(factory.privacyProviderJson("microsoft/mai-image-2.7-flash", "sk-or-v1-platform", base, false)).has("max_price"));
        assertNull(factory.privacyProviderJson(K3, "awdai_x", base, false));
        assertEquals(refresh ? 1 : 0, listReads.get());
        runAs(false);   // the desktop is always on the platform channel; the setting decides on a server
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");   // own key
        String own = factory.privacyProviderJson(K3, "sk-or-own-key", base, false);
        assertTrue(own == null || !JSON.readTree(own).has("max_price"), own);
    }

    @Test
    @DisplayName("four requests refused together: one read, all four sent again with the new cap")
    void refusedTogetherWaitForOneRead() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch answer = new CountDownLatch(1);
        AccountTransport transport = (method, url, key, b) -> {
            if (reads.incrementAndGet() == 1) return new AccountTransport.Reply(200, LIST);
            try { answer.await(20, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return new AccountTransport.Reply(200, RAISED);
        };
        PlatformIntlProperties intl = PlatformIntlProperties.defaults();
        intl.setPriceListRefresh(true);
        OpenRouterStandardPrices prices = new OpenRouterStandardPrices(transport, base, intl);
        prices.waitMs = 20_000;
        var used = prices.of(PRO);
        List<OpenRouterStandardPrices.Price> caps = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        List<Thread> threads = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread t = new Thread(() -> caps.add(prices.afterRefusal(PRO, used)));
            t.start();
            threads.add(t);
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (threads.stream().anyMatch(t -> t.getState() != Thread.State.TIMED_WAITING) && System.nanoTime() < until) Thread.onSpinWait();
        assertTrue(threads.stream().allMatch(t -> t.getState() == Thread.State.TIMED_WAITING), "all four wait for the read");
        answer.countDown();
        for (Thread t : threads) t.join(10_000);
        var raised = new OpenRouterStandardPrices.Price(2.2, 4.4);
        assertEquals(List.of(raised, raised, raised, raised), caps);
        assertEquals(2, reads.get());
    }

    @Test
    @DisplayName("four chats refused together: all four are answered")
    void refusedTogetherAreAllAnswered() throws Exception {
        runAs(false);
        ask(true);
        listReply = RAISED;
        refuse = r -> cappedBelow(r, 2.2);
        requests.clear();
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<?>> chats = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) chats.add(pool.submit(() -> { ask(true); return null; }));
            for (var chat : chats) chat.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, listReads.get());
        assertTrue(requests.size() <= 8, "each sent twice at most: " + requests.size());
    }

    // ---------------- what happens to a request that was sent again ----------------

    private static String afford(int affordable) {
        return "{\"error\":{\"message\":\"This request requires more credits, or fewer max_tokens. You requested up to 32768 tokens,"
                + " but can only afford " + affordable + "\",\"code\":402}}";
    }

    @ParameterizedTest(name = "status={0}")
    @ValueSource(ints = {404, 402})
    @DisplayName("writing: cancelling after the resend cuts the request under way, and nothing more is sent")
    void cancellingAfterTheResendCutsIt(int status) throws Exception {
        listStatus = 503;
        chatStatus = status;
        chatReply = status == 402 ? afford(16226) : OVER_PRICE;
        neverEnds = r -> requests.size() > 1;
        runAs(false);
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        var writing = openRouter(PlatformAiUserScope.call(8L, () -> factory.getWritingModel(Duration.ofSeconds(60))));
        okhttp3.Call call = writing.generateCancellable(List.of(UserMessage.from("hi")), 512, handler(error, settled));
        assertTrue(upstreamStarted.await(10, TimeUnit.SECONDS), "the resend is under way");
        assertFalse(call.isCanceled());
        call.cancel();
        assertTrue(call.isCanceled());
        assertTrue(settled.await(5, TimeUnit.SECONDS));
        assertNotNull(error.get());
        assertTrue(upstreamCut.await(5, TimeUnit.SECONDS), "the provider stops generating");
        assertEquals(2, requests.size());
    }

    @Test
    @DisplayName("no provider, then 402: sent without the cap, then with fewer max_tokens as well; each resend once")
    void bothResendsAtMostOnceEach() throws Exception {
        listStatus = 503;
        refuse = r -> r.path("provider").has("max_price");
        chatStatus = 402;
        chatReply = afford(16226);
        runAs(true);
        Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO)));
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(error));
        assertEquals(3, requests.size());
        assertFalse(requests.get(2).path("provider").has("max_price"));
        assertTrue(requests.get(2).path("max_tokens").asInt() < requests.get(1).path("max_tokens").asInt());
    }

    @ParameterizedTest(name = "stalled={0}, refused for the price={1}, {2}")
    @CsvSource({"true,true," + PRO, "true,false," + PRO, "false,true," + PRO, "false,false," + PRO, "true,true," + K3, "false,true," + K3})
    @DisplayName("moved to another provider and refused: for the price, sent once more without the cap, the first provider still ignored; else reported")
    void requeueRefusedAtTheCapIsResent(boolean stalled, boolean price, String modelId) throws Exception {
        listStatus = 503;
        neverEnds = r -> requests.size() == 1;
        refuse = r -> price && r.path("provider").has("max_price");
        if (!price) {
            chatStatus = 404;
            chatReply = recorded("ignored-providers");
        }
        var model = new OpenRouterStreamingChatModel("sk-or-v1-platform", base, modelId, Duration.ofSeconds(30), 32, null,
                new OpenRouterStreamingChatModel.ProviderRouting("latency", null, true, 30)).withStandardPrices(prices()).withStandardTier();
        AtomicReference<java.util.function.BooleanSupplier> requeue = new AtomicReference<>(), stall = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch provider = new CountDownLatch(1), settled = new CountDownLatch(1);
        model.generate(List.of(UserMessage.from("hi")), new ReasoningStreamingHandler() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> r) { settled.countDown(); }
            @Override public void onError(Throwable t) { error.set(t); settled.countDown(); }
            @Override public void onProvider(String name) { provider.countDown(); }
            @Override public void bindProviderRequeue(int afterSeconds, java.util.function.BooleanSupplier action) { requeue.set(action); }
            @Override public void bindStallRequeue(java.util.function.BooleanSupplier action) { stall.set(action); }
        });
        assertTrue(provider.await(10, TimeUnit.SECONDS));
        assertTrue((stalled ? stall : requeue).get().getAsBoolean());
        assertTrue(settled.await(10, TimeUnit.SECONDS));
        assertTrue(requests.get(1).path("provider").has("max_price"));
        if (!price || modelId.equals(K3)) {   // a ceiling is not dropped after the move either
            assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, LlmErrorClassifier.classify(error.get()));
            assertEquals(2, requests.size());
            return;
        }
        assertNull(error.get(), String.valueOf(error.get()));
        assertEquals(3, requests.size());
        assertFalse(requests.get(2).path("provider").has("max_price"));
        assertOnlyTheCapDiffers(requests.get(1), requests.get(2));
        assertEquals("[\"DeepInfra\"]", requests.get(2).path("provider").path("ignore").toString());
    }

    @Test
    @DisplayName("shipped copy: every model platform.intl names has a price under the rule")
    void shippedCopyCoversTheConfiguredModels() throws Exception {
        listStatus = 503;
        PlatformIntlProperties intl = bind(java.util.Map.of());
        OpenRouterStandardPrices shipped = new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl);
        for (String id : List.of(intl.getDefaultModel(), intl.getDeepModel(), intl.getFallbackModel(), intl.getHelperModel())) {
            assertNotNull(shipped.of(id), id);
        }
        assertEquals(new OpenRouterStandardPrices.Price(SHIPPED[0], SHIPPED[1]), shipped.of(PRO));
        // Pinned so that a change of the shipped list shows.
        assertEquals(PRO, intl.getDefaultModel());
        assertEquals("moonshotai/kimi-k3", intl.getDeepModel());
        assertEquals(new OpenRouterStandardPrices.Price(3.3, 16.5), shipped.of(intl.getDeepModel()));
        assertEquals("moonshotai/kimi-k3", intl.getFallbackModel());
        assertEquals(new OpenRouterStandardPrices.Price(1.25, 2.5), shipped.of("x-ai/grok-4.3"));
        assertEquals(FLASH, intl.getHelperModel());
        assertEquals(new OpenRouterStandardPrices.Price(0.21, 0.56), shipped.of(intl.getHelperModel()));
    }

    @ParameterizedTest(name = "refresh={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Kimi K3: the cap sent lets every approved provider's standard price through and none of the dearer ones")
    void kimiK3CapShutsOutTheDearerEndpoints(boolean refresh) throws Exception {
        try (var in = OpenRouterStandardPrices.class.getClassLoader().getResourceAsStream(OpenRouterStandardPrices.BUNDLED)) {
            listReply = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        PlatformIntlProperties intl = PlatformIntlProperties.defaults();
        intl.setPriceListRefresh(refresh);
        factory.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl));
        runAs(true);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel("moonshotai/kimi-k3"))));
        assertEquals(refresh ? 1 : 0, listReads.get());
        assertStandardTierNoOrder(requests.get(0));
        JsonNode cap = requests.get(0).path("provider").path("max_price");
        assertCap(3.3, 16.5, requests.get(0).path("provider"));

        java.util.Set<String> through = new java.util.TreeSet<>(), shutOut = new java.util.TreeSet<>();
        for (JsonNode row : JSON.readTree(listReply).path("data")) {
            if (!"moonshotai/kimi-k3".equals(row.path("model_id").asText())) continue;
            double prompt = row.path("pricing").path("prompt").asDouble() * 1e6;
            double completion = row.path("pricing").path("completion").asDouble() * 1e6;
            boolean fits = prompt <= cap.path("prompt").asDouble() + 1e-9 && completion <= cap.path("completion").asDouble() + 1e-9;
            (fits ? through : shutOut).add(row.path("provider_name").asText() + (fits ? "" : " " + Math.round(prompt * 100) / 100.0));
        }
        assertEquals(new java.util.TreeSet<>(intl.only("moonshotai/kimi-k3")), through);
        assertEquals(java.util.Set.of("Fireworks 4.5", "Together 3.75"), shutOut);
    }

    private static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> priceRefusals() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of("price step", 404, recorded("max-price")),
                org.junit.jupiter.params.provider.Arguments.of("allowed providers after the price", 404, recorded("allowed-providers-after-price")),
                org.junit.jupiter.params.provider.Arguments.of("503 no provider", 503,
                        "{\"error\":{\"code\":503,\"message\":\"There is no available model provider that meets your routing requirements\"}}"));
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.MethodSource("priceRefusals")
    @DisplayName("model with a ceiling, refused for the price: never sent without the cap; the error goes to the failover")
    void ceilingIsNeverDropped(String name, int status, String body) throws Exception {
        shippedCapIsTooLow();
        refuse = r -> false;
        chatStatus = status;
        chatReply = body;
        runAs(true);
        Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(K3)));
        assertEquals(1, requests.size());
        assertTrue(LlmErrorClassifier.classify(error).failoverable(), String.valueOf(error));
        assertThrows(Exception.class, () -> PlatformAiUserScope.call(8L, () -> factory.getChatModel(K3).generate("hi")));

        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, K3));
        dictation.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, PlatformIntlProperties.defaults()));
        dictation.openRouterEndpointForTest = base;
        assertThrows(IllegalStateException.class, () -> dictation.transcribe(1L, 5L,
                java.util.Base64.getEncoder().encodeToString(new byte[16]), "wav", 1000));
        assertTrue(requests.size() >= 3);
        for (JsonNode r : requests) assertCap(3.3, 16.5, r.path("provider"));
    }

    /** dev-board#2989: the region is asked again before a resend, for the user who asked, also on the 402 path. */
    @ParameterizedTest(name = "first reply {0}")
    @ValueSource(ints = {402, 404})
    void aRegionLostBeforeTheResendStopsClaude(int status) throws Exception {
        String opus = "anthropic/claude-opus-5.5";
        AiRegionPolicy moving = mock(AiRegionPolicy.class);
        List<Long> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(moving.allowsPlatform(opus)).thenAnswer(i -> {
            asked.add(PlatformAiUserScope.current());
            return requests.isEmpty();
        });
        factory.setAiRegionPolicyForTest(moving);
        refuse = r -> false;
        chatStatus = status;
        chatReply = status == 402 ? afford(16226) : OVER_PRICE;
        runAs(true);
        Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(opus)));
        assertEquals(1, requests.size(), "nothing goes out once the region is lost");
        assertTrue(LlmErrorClassifier.classify(error).failoverable(), "answered by the backup model: " + error);
        assertTrue(asked.stream().allMatch(u -> u != null && u == 8L), asked.toString());
    }

    @Test
    @DisplayName("dev-board#2989: the region is lost while the request waits for a free slot: it never goes out")
    void aRegionLostInTheQueueStopsClaude() throws Exception {
        String opus = "anthropic/claude-opus-5.5";
        AiRegionPolicy moving = mock(AiRegionPolicy.class);
        java.util.concurrent.atomic.AtomicBoolean allowed = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(moving.allowsPlatform(opus)).thenAnswer(i -> allowed.get() && Long.valueOf(8L).equals(PlatformAiUserScope.current()));
        factory.setAiRegionPolicyForTest(moving);
        refuse = r -> false;
        neverEnds = r -> PRO.equals(r.path("model").asText());
        runAs(true);
        StreamingChatLanguageModel busy = PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO));
        StreamingChatLanguageModel claude = PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(opus));
        var dispatcher = ((okhttp3.OkHttpClient) ReflectionTestUtils.getField(OpenRouterStreamingChatModel.class, "SHARED_CLIENT")).dispatcher();
        int slots = dispatcher.getMaxRequestsPerHost();
        dispatcher.setMaxRequestsPerHost(1);
        Runnable stopBusy = null;
        try {
            stopBusy = ((CancellableStreamingChatModel) busy).generateWithCanceller(List.of(UserMessage.from("你好")), List.of(),
                    handler(new AtomicReference<>(), new CountDownLatch(1)));
            assertTrue(upstreamStarted.await(10, TimeUnit.SECONDS));
            AtomicReference<Throwable> error = new AtomicReference<>();
            CountDownLatch settled = new CountDownLatch(1);
            claude.generate(List.of(UserMessage.from("你好")), handler(error, settled));
            assertEquals(1, dispatcher.queuedCallsCount(), "Claude waits: the check before the queue let it through");
            allowed.set(false);
            stopBusy.run();
            assertTrue(settled.await(15, TimeUnit.SECONDS));
            assertEquals(LlmErrorClassifier.Kind.REGION_BLOCKED, LlmErrorClassifier.classify(error.get()), String.valueOf(error.get()));
            assertEquals(List.of(PRO), requests.stream().map(r -> r.path("model").asText()).toList(), "nothing reached the host");
        } finally {
            if (stopBusy != null) stopBusy.run();
            dispatcher.setMaxRequestsPerHost(slots);
        }
    }

    @Test
    @DisplayName("Claude Opus refused for the price: never sent without the cap, the backup model answers")
    void opusIsNeverSentWithoutItsPriceCap() throws Exception {
        String opus = "anthropic/claude-opus-5.5";
        factory.setAiRegionPolicyForTest(AiRegionFixtures.observed("US", "anthropic"));
        refuse = r -> false;
        chatStatus = 404;
        chatReply = OVER_PRICE;
        runAs(true);
        Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(opus)));
        assertEquals(1, requests.size());
        assertCap(4, 20, requests.get(0).path("provider"));
        assertTrue(LlmErrorClassifier.classify(error).failoverable(), String.valueOf(error));
    }

    @Test
    @DisplayName("model with a ceiling: requests after a refused one still carry the cap")
    void ceilingStaysAfterARefusal() throws Exception {
        shippedCapIsTooLow();
        runAs(true);
        stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(K3)));
        refuse = r -> false;
        requests.clear();
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(K3))));
        assertEquals(1, requests.size());
        assertCap(3.3, 16.5, requests.get(0).path("provider"));
    }

    @Test
    @DisplayName("model with a ceiling, 402: still resent once with fewer max_tokens, and still capped")
    void ceilingLeavesTheAffordabilityResendAlone() throws Exception {
        shippedCapIsTooLow();
        refuse = r -> false;
        chatStatus = 402;
        chatReply = afford(16226);
        runAs(true);
        stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(K3)));
        assertEquals(2, requests.size());
        assertTrue(requests.get(1).path("max_tokens").asInt() < requests.get(0).path("max_tokens").asInt());
        for (JsonNode r : requests) assertCap(3.3, 16.5, r.path("provider"));
    }

    @Test
    @DisplayName("model without a ceiling: resent without the cap as before, and later requests go out without it")
    void withoutACeilingTheResendIsUnchanged() throws Exception {
        shippedCapIsTooLow();
        runAs(true);
        ask(true);
        ask(true);
        assertEquals(3, requests.size());
        assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));
        for (JsonNode r : requests.subList(1, 3)) assertUncappedOtherwiseTheSame(requests.get(0), r);
    }

    @Test
    @DisplayName("dictation with its real default model: not on the shipped list, so the standard tier without a cap; not resent")
    void defaultDictationModelHasNoCap() throws Exception {
        chatReply = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base,
                VoiceDictationService.MIMO_V2_6_FLASH));
        dictation.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, PlatformIntlProperties.defaults()));
        dictation.openRouterEndpointForTest = base;
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        assertEquals("hello", dictation.transcribe(1L, 5L, audio, "wav", 1000).text());
        refuse = r -> true;
        assertThrows(IllegalStateException.class, () -> dictation.transcribe(1L, 5L, audio, "wav", 1000));
        assertEquals(2, requests.size());
        for (JsonNode r : requests) {
            assertEquals("xiaomi/mimo-v2.6-flash", r.path("model").asText());
            assertStandardTierNoOrder(r);
            assertFalse(r.path("provider").has("max_price"), r.toString());
        }
        assertNull(new OpenRouterStandardPrices(new HttpAccountTransport(), base, PlatformIntlProperties.defaults())
                .of(AllowedModels.QWEN_3_8_MAX.getModelId()), "the autocomplete reviewer");
    }

    @Test
    @DisplayName("a resend to another provider keeps the cap")
    void requeueKeepsTheCap() throws Exception {
        String body = OpenRouterStreamingChatModel.withMaxPrice("{\"provider\":{\"ignore\":[\"A\"]}}",
                new OpenRouterStandardPrices.Price(1.3, 2.6));
        JsonNode p = JSON.readTree(OpenRouterStreamingChatModel.withProviderRequeue(body, "B", null)).path("provider");
        assertCap(1.3, 2.6, p);
        assertEquals("[\"A\",\"B\"]", p.path("ignore").toString());
    }

    @Test
    @DisplayName("a variant of a model with a ceiling (kimi-k3:tee) has the ceiling, the approved hosts and no resend without the cap")
    void aVariantHasTheCeilingAndTheHostsOfItsModel() throws Exception {
        OpenRouterStandardPrices.Price max = new OpenRouterStandardPrices.Price(3.3, 16.5);
        String tee = K3 + ":tee";
        PlatformIntlProperties intl = PlatformIntlProperties.defaults();
        OpenRouterStandardPrices shipped = new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl);
        for (String id : List.of(tee, " Moonshotai/Kimi-K3:TEE ")) {
            assertEquals(max, shipped.of(id), id);
            assertEquals(max, shipped.ofToday(id), id);
            assertFalse(OpenRouterStandardPrices.mayResend(id, max, 404, recorded("max-price")), id);
        }
        assertEquals(intl.only(K3), intl.only(tee));
        assertFalse(intl.only(tee).isEmpty());
        assertEquals(List.of(), intl.only("a/mixed:tee"));

        // the list has the variant itself: its approved hosts only, and never above the ceiling
        listReply = "{\"data\":[" + String.join(",", host(tee, "Nebius", "0.000003", "0.000015", null),
                host(tee, "Fireworks", "0.0000045", "0.0000225", null), host(K3 + ":free", "Elsewhere", "0.000001", "0.000001", null),
                host(K3 + ":nitro", "Nebius", "0.000003", "0.000015", null)) + "]}";
        intl.setPriceListRefresh(true);
        OpenRouterStandardPrices read = new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl);
        assertEquals(max, read.of(tee));
        assertEquals(new OpenRouterStandardPrices.Price(3, 15), read.of(K3 + ":nitro"));
        assertEquals(max, read.of(K3 + ":free"), "a host that is not approved does not count");

        runAs(true);
        PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);   // the picker offers the variant
        when(catalog.resolve(tee)).thenReturn(tee);
        when(channel.availableFor(any())).thenReturn(true);
        ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(tee))));
        assertEquals(tee, requests.get(0).path("model").asText());
        JsonNode provider = requests.get(0).path("provider");
        assertCap(3.3, 16.5, provider);
        assertEquals(JSON.valueToTree(intl.only(K3)), provider.path("only"));
    }

    /**
     * The picker shows Kimi K3 below its dearest approved host (Fireworks), which holds only while every request for it
     * says so (dev-board#2835, #2831). Shipped configuration and price list; the local server receives the requests.
     */
    @Test
    @DisplayName("kimi-k3 is shown below its dearest approved host, so its requests and those of its variants carry the shown price as limit")
    void theShownK3PriceIsTheLimitItsRequestsCarry() throws Exception {
        PlatformIntlProperties intl = bind(java.util.Map.of());
        double input = 0, output = 0;
        for (JsonNode row : JSON.readTree(getClass().getClassLoader().getResourceAsStream(OpenRouterStandardPrices.BUNDLED)).path("data")) {
            if (!K3.equals(row.path("model_id").asText())
                    || intl.only(K3).stream().noneMatch(row.path("provider_name").asText()::equalsIgnoreCase)) continue;
            input = Math.max(input, row.path("pricing").path("prompt").asDouble() * 1e6);
            output = Math.max(output, row.path("pricing").path("completion").asDouble() * 1e6);
        }
        assertTrue(input > 0 && output > 0, "the shipped list has approved hosts for " + K3);
        AllowedModels.PriceTier shown = IntlPlatformPrices.tier(K3, 0);
        if (shown.inputPricePerM() >= input - 1e-9 && shown.outputPricePerM() >= output - 1e-9) return;   // no limit needed

        runAs(true);
        factory.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl));
        PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
        when(catalog.resolve(any())).thenAnswer(inv -> inv.getArgument(0));
        when(channel.availableFor(any())).thenReturn(true);
        ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
        refuse = r -> true;   // refused for the price: still no request without the limit
        List<String> ids = List.of(K3, K3 + ":tee", K3 + ":nitro");
        for (String id : ids) {
            stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(id)));
            assertThrows(Exception.class, () -> PlatformAiUserScope.call(8L, () -> factory.getChatModel(id).generate("hi")));
            assertCap(shown.inputPricePerM(), shown.outputPricePerM(), JSON.readTree(factory.privacyProviderJson(id, "sk-or-v1-platform", base, false)));
        }
        assertEquals(java.util.Set.copyOf(ids), requests.stream().map(r -> r.path("model").asText()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(requests.size() >= 2 * ids.size());
        for (JsonNode r : requests) assertCap(shown.inputPricePerM(), shown.outputPricePerM(), r.path("provider"));
    }

    @Test
    @DisplayName("standard price = highest standard-tier price among usable providers, input and output separately")
    void standardPriceRule() {
        OpenRouterStandardPrices prices = prices();
        assertEquals(new OpenRouterStandardPrices.Price(1.74, 3.48), prices.of(PRO));
        assertEquals(new OpenRouterStandardPrices.Price(4, 9), prices.of("a/mixed"));
        assertEquals(new OpenRouterStandardPrices.Price(3.3, 16.5), prices.of(K3), "no usable row in the list: the ceiling itself");
        assertEquals(new OpenRouterStandardPrices.Price(3.3, 16.5), prices.of(" Moonshotai/Kimi-K3 "));
        for (String id : new String[]{UNPRICED, "a/priority-only", "a/broken", "a/unknown", null}) assertNull(prices.of(id), id);
        assertNull(listAuthorization.get(), "the public list is read without a key");
    }

    @Test
    @DisplayName("list: read once a day; when that fails the last one stays in use and is tried again after ten minutes")
    void listIsReadOnceADay() {
        AtomicLong now = new AtomicLong(1_000);
        OpenRouterStandardPrices prices = prices();
        prices.clock = now::get;
        var first = prices.of(PRO);
        now.addAndGet(86_399_999);
        assertEquals(first, prices.of(PRO));
        assertEquals(1, listReads.get());
        listStatus = 503;
        now.addAndGet(1);
        assertEquals(first, prices.of(PRO));
        now.addAndGet(599_999);
        assertEquals(first, prices.of(PRO));
        assertEquals(2, listReads.get());
        listStatus = 200;
        listReply = RAISED;
        now.addAndGet(1);
        assertEquals(new OpenRouterStandardPrices.Price(2.2, 4.4), prices.of(PRO));
        assertEquals(3, listReads.get());
    }

    @Test
    @DisplayName("a slow list does not hold the request up; the next request uses it")
    void slowListDoesNotBlock() throws Exception {
        CountDownLatch release = new CountDownLatch(1), answered = new CountDownLatch(1);
        AccountTransport slow = (method, url, key, b) -> {
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            answered.countDown();
            return new AccountTransport.Reply(200, LIST);
        };
        PlatformIntlProperties refreshing = PlatformIntlProperties.defaults();
        refreshing.setPriceListRefresh(true);
        OpenRouterStandardPrices prices = new OpenRouterStandardPrices(slow, base, refreshing);
        prices.waitMs = 50;
        assertEquals(new OpenRouterStandardPrices.Price(SHIPPED[0], SHIPPED[1]), prices.of(PRO), "the shipped copy meanwhile");
        release.countDown();
        assertTrue(answered.await(5, TimeUnit.SECONDS));
        var read = new OpenRouterStandardPrices.Price(1.74, 3.48);
        for (int i = 0; i < 200 && !read.equals(prices.of(PRO)); i++) Thread.sleep(10);
        assertEquals(read, prices.of(PRO));
    }

    @Test
    @DisplayName("a list whose body stops half way is given up: its thread ends, and the next read goes out when due")
    void aStalledListIsReadAgain() throws Exception {
        AtomicLong now = new AtomicLong(1_000);
        OpenRouterStandardPrices prices = prices();
        prices.clock = now::get;
        prices.waitMs = 2_000;
        prices.readLimitMs = 200;
        listBodyStalls = true;
        assertEquals(new OpenRouterStandardPrices.Price(SHIPPED[0], SHIPPED[1]), prices.of(PRO));
        assertEquals(1, listReads.get());
        listBodyStalls = false;
        now.addAndGet(600_000);
        assertEquals(new OpenRouterStandardPrices.Price(1.74, 3.48), prices.of(PRO));
        assertEquals(2, listReads.get());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (listThreads() > 0 && System.nanoTime() < until) Thread.sleep(20);
        assertEquals(0, listThreads(), "threads still waiting for the first list");
    }

    private static long listThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("openrouter-standard-prices")).count();
    }

    // ---------------- platform.intl.price-list-refresh off (the default) ----------------

    @ParameterizedTest(name = "application.yml={0}, desktop={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("default: neither a request nor its resend asks for the price list; a refused cap is dropped once")
    void byDefaultThePriceListIsNeverRequested(boolean shippedConfiguration, boolean desktop) throws Exception {
        PlatformIntlProperties intl = shippedConfiguration ? bind(java.util.Map.of()) : PlatformIntlProperties.defaults();
        AtomicLong now = new AtomicLong(1_000);
        factory.setPlatformIntlPropertiesForTest(intl);
        runAs(desktop);
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, PRO));
        dictation.openRouterEndpointForTest = base;
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        Runnable restart = () -> {   // forgets which models go out without a cap
            OpenRouterStandardPrices prices = new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl);
            prices.clock = now::get;
            factory.setStandardPricesForTest(prices);
            factory.clearCache();
            dictation.setStandardPricesForTest(prices);
        };
        restart.run();

        for (int day = 0; day < 3; day++) {
            refuse = r -> false;
            requests.clear();
            ask(true);
            ask(false);
            assertNoListRequest("normal requests");
            assertEquals(2, requests.size());
            for (JsonNode r : requests) {
                assertCap(SHIPPED[0], SHIPPED[1], r.path("provider"));
                assertStandardTierNoOrder(r);
            }
            assertFalse(JSON.readTree(factory.privacyProviderJson(PRO, "sk-or-v1-platform", base, false)).has("max_price"));

            refuse = r -> r.path("provider").has("max_price");
            for (boolean streaming : new boolean[]{true, false}) {
                requests.clear();
                try { ask(streaming); } finally { assertNoListRequest("a refused request and its resend"); }
                assertCapDroppedOnce();
                restart.run();
            }
            requests.clear();
            chatReply = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
            assertEquals("hello", dictation.transcribe(1L, 5L, audio, "wav", 1000).text());
            chatReply = OK_STREAM;
            assertCapDroppedOnce();
            restart.run();

            refuse = r -> true;
            for (boolean streaming : new boolean[]{true, false}) {
                requests.clear();
                assertThrows(Exception.class, () -> ask(streaming));
                assertCapDroppedOnce();
            }
            requests.clear();
            assertThrows(IllegalStateException.class, () -> dictation.transcribe(1L, 5L, audio, "wav", 1000));
            assertCapDroppedOnce();
            now.addAndGet(86_400_001);
        }
    }

    /** Counted by the server that stands in for OpenRouter. */
    private void assertNoListRequest(String after) {
        assertEquals(0, listReads.get(), "requests for the price list after " + after);
        assertEquals(List.of(), otherPaths, "requests for anything but chat completions after " + after);
    }

    /** Exactly two requests: capped, then the same without the cap (standard tier and zero retention kept). */
    private void assertCapDroppedOnce() {
        assertNoListRequest("a refused request and its resend");
        assertEquals(2, requests.size());
        assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));
        assertFalse(requests.get(1).path("provider").has("max_price"));
        assertOnlyTheCapDiffers(requests.get(0), requests.get(1));
        assertStandardTierNoOrder(requests.get(1));
    }

    // ---------------- a cap known to be too low is not sent again ----------------

    /** The list is not read; every capped request is refused. */
    private void shippedCapIsTooLow() {
        factory.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, PlatformIntlProperties.defaults()));
        refuse = r -> r.path("provider").has("max_price");
    }

    private static void assertUncappedOtherwiseTheSame(JsonNode capped, JsonNode request) {
        assertFalse(request.path("provider").has("max_price"), request.toString());
        assertOnlyTheCapDiffers(capped, request);
        assertStandardTierNoOrder(request);
        assertTrue(request.path("provider").path("zdr").asBoolean());
        assertEquals("deny", request.path("provider").path("data_collection").asText());
        assertEquals("[\"DeepInfra\",\"Azure\"]", request.path("provider").path("only").toString());
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("three requests: only the first is refused and resent, the others go out without a cap; other models keep theirs")
    void aCapFoundTooLowIsNotSentAgain(boolean streaming) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OpenRouterStandardPrices.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            shippedCapIsTooLow();
            runAs(true);
            for (int i = 0; i < 3; i++) ask(streaming);
        } finally {
            logger.detachAppender(events);
        }
        assertEquals(4, requests.size(), "refused + resent + 2, not 3 x 2");
        assertCap(SHIPPED[0], SHIPPED[1], requests.get(0).path("provider"));
        for (JsonNode r : requests.subList(1, 4)) assertUncappedOtherwiseTheSame(requests.get(0), r);
        assertEquals(1, events.list.stream().filter(e -> e.getFormattedMessage().startsWith("Model " + PRO + " is sent without")).count());
        assertEquals(3, events.list.size(), "refusal, resend, remembered: " + events.list);

        refuse = r -> false;
        assertNull(stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(FLASH))));
        assertTrue(requests.get(4).path("provider").has("max_price"), "another model");
        assertEquals(0, listReads.get());
    }

    @Test
    @DisplayName("dictation remembers too")
    void dictationDoesNotSendATooLowCapAgain() throws Exception {
        refuse = r -> r.path("provider").has("max_price");
        chatReply = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
        when(channel.resolveFor(1L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        VoiceDictationService dictation = VoiceDictationServiceTest.sendable(new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, PRO));
        dictation.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, PlatformIntlProperties.defaults()));
        dictation.openRouterEndpointForTest = base;
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[16]);
        for (int i = 0; i < 3; i++) assertEquals("hello", dictation.transcribe(1L, 5L, audio, "wav", 1000).text());
        assertEquals(4, requests.size());
        for (JsonNode r : requests.subList(1, 4)) {
            assertFalse(r.path("provider").has("max_price"));
            assertEquals(((ObjectNode) requests.get(0).deepCopy()).without("provider"), ((ObjectNode) r.deepCopy()).without("provider"));
            assertStandardTierNoOrder(r);
        }
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("resend refused, or answered with an error event: nothing is remembered, the next request is capped again")
    void aFailedResendIsNotRemembered(boolean streaming) throws Exception {
        shippedCapIsTooLow();
        refuse = r -> true;
        runAs(true);
        assertThrows(Exception.class, () -> ask(streaming));
        refuse = r -> r.path("provider").has("max_price");
        chatReply = "data: {\"error\":{\"code\":400,\"message\":\"x\"}}\n\n";
        assertThrows(Exception.class, () -> ask(streaming));
        chatReply = OK_STREAM;
        ask(streaming);
        assertEquals(6, requests.size());
        for (int i = 0; i < 6; i += 2) assertCap(SHIPPED[0], SHIPPED[1], requests.get(i).path("provider"));
    }

    @ParameterizedTest(name = "streaming={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("refresh on: what was remembered goes with the list; the next list's cap is sent")
    void aNewListBringsTheCapBack(boolean streaming) throws Exception {
        AtomicLong now = new AtomicLong(1_000);
        OpenRouterStandardPrices prices = prices();
        prices.clock = now::get;
        factory.setStandardPricesForTest(prices);
        listStatus = 503;
        refuse = r -> r.path("provider").has("max_price");
        runAs(false);
        ask(streaming);
        ask(streaming);
        assertEquals(3, requests.size());
        assertFalse(requests.get(2).path("provider").has("max_price"));

        listStatus = 200;
        listReply = RAISED;
        refuse = r -> cappedBelow(r, 2.2);
        now.addAndGet(86_400_000);
        ask(streaming);
        assertEquals(4, requests.size());
        assertCap(2.2, 4.4, requests.get(3).path("provider"));
    }

    @Test
    @DisplayName("remembered by normalised id, for the cap of the current list only; a request already under way is resent uncapped")
    void whatIsRemembered() {
        OpenRouterStandardPrices prices = prices();
        var used = prices.of(PRO);
        prices.resendWorked(PRO, new OpenRouterStandardPrices.Price(9, 9));
        assertEquals(used, prices.of(PRO), "a cap from another list");
        prices.resendWorked(PRO, used);
        assertNull(prices.of(PRO));
        assertNull(prices.of(" DeepSeek/DeepSeek-V4-Pro "));
        assertNull(prices.ofToday(PRO), "AI PPT");
        assertNotNull(prices.of(FLASH));
        assertNull(prices.afterRefusal(PRO, used));
        assertEquals(1, listReads.get(), "no forced read for it");
    }

    @Test
    @DisplayName("application.yml: off unless PLATFORM_INTL_PRICE_LIST_REFRESH is set; on, the list is read")
    void refreshBindsFromTheShippedConfiguration() throws Exception {
        assertFalse(bind(java.util.Map.of()).isPriceListRefresh());
        PlatformIntlProperties on = bind(java.util.Map.of("PLATFORM_INTL_PRICE_LIST_REFRESH", "true"));
        assertTrue(on.isPriceListRefresh());
        assertEquals(new OpenRouterStandardPrices.Price(1.74, 3.48),
                new OpenRouterStandardPrices(new HttpAccountTransport(), base, on).of(PRO));
        assertEquals(1, listReads.get());
    }

    @ParameterizedTest(name = "refresh={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("no request names endpoints or another tier, whatever is configured")
    void noConfigurationNamesEndpointsOrAnotherTier(boolean refresh) throws Exception {
        PlatformIntlProperties intl = bind(java.util.Map.of("PLATFORM_INTL_PRICE_LIST_REFRESH", String.valueOf(refresh),
                "PLATFORM_INTL_FLEX_FIRST", "true", "PLATFORM_INTL_FLEX_ORDER", "deepinfra/fp8/flex,azure",
                "platform.intl.flex-first", "true", "platform.intl.flex-order", "deepinfra/fp8/flex,azure"));
        factory.setPlatformIntlPropertiesForTest(intl);
        factory.setStandardPricesForTest(new OpenRouterStandardPrices(new HttpAccountTransport(), base, intl));
        runAs(false);
        ask(true);
        ask(false);
        PlatformAiUserScope.call(8L, () -> factory.getAuxChatModel().generate("hi"));
        assertEquals(3, requests.size());
        for (JsonNode r : requests) assertStandardTierNoOrder(r);
        JsonNode ppt = JSON.readTree(factory.privacyProviderJson(PRO, "sk-or-v1-platform", base, false));
        assertFalse(ppt.has("order") || ppt.toString().contains("flex"), ppt.toString());
    }

    @Test
    @DisplayName("a busy or timed-out answer is one request")
    void busyIsNotRetriedByTheTransport() throws Exception {
        runAs(true);
        for (int status : new int[]{429, 504}) {
            requests.clear();
            chatStatus = status;
            chatReply = "{\"error\":{\"code\":" + status + ",\"message\":\"busy\"}}";
            Throwable error = stream(PlatformAiUserScope.call(8L, () -> factory.getStreamingChatModel(PRO)));
            assertEquals(status == 429 ? LlmErrorClassifier.Kind.RATE_LIMITED : LlmErrorClassifier.Kind.TRANSIENT,
                    LlmErrorClassifier.classify(error));
            assertEquals(1, requests.size());
            assertStandardTierNoOrder(requests.get(0));
        }
    }

    /** platform.intl as shipped: application.yml as it is loaded, with the given environment values. */
    static PlatformIntlProperties bind(java.util.Map<String, Object> env) throws Exception {
        var environment = new org.springframework.core.env.StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("env", env));
        new org.springframework.boot.env.YamlPropertySourceLoader().load("app",
                new org.springframework.core.io.ClassPathResource("application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        return org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("platform.intl", PlatformIntlProperties.class).get();
    }
}
