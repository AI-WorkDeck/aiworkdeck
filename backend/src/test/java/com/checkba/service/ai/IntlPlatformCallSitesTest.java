// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.model.entity.UserFeedback;
import com.checkba.service.SystemSettingService;
import com.checkba.service.dd.DdAiGateway;
import com.checkba.service.dd.DdProcessingException;
import com.checkba.service.optimizer.FeedbackTriageService;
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
import org.junit.jupiter.api.function.Executable;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Every request on the international platform channel carries zdr, data_collection=deny, the model's host list and the
 * never-use list (dev-board#2820). Two halves: {@link #sites()} sends each kind of request to a local server and reads
 * what arrived; {@link #newCallSitesMustBeRegistered()} scans the source, so a new place that takes the platform key or
 * builds a model request fails here until it is added to both.
 *
 * <p>Not caught: a new caller of the factory's existing methods (it inherits their settings), a key handed on through a
 * differently named method, and requests made outside backend/src/main/java (pptx-service forwards the object checked
 * here as "AI PPT"; the web gateway is another repository).
 */
class IntlPlatformCallSitesTest {
    private static final String V4_PRO = "deepseek/deepseek-v4-pro";
    private static final String KIMI = "moonshotai/kimi-k3";
    private static final String GROK = "x-ai/grok-4.3";
    private static final String UNLISTED = "z-ai/glm-5.2";
    private static final String OWN_KEY_IMAGE = "bytedance-seed/seedream-4.5";
    private static final Duration LIMIT = Duration.ofSeconds(20);

    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final PlatformAiChannel channel = mock(PlatformAiChannel.class);
    private final PlatformIntlProperties intl = PlatformIntlProperties.defaults();
    private HttpServer server;
    private String base;
    private ChatModelFactory factory;
    private DecisionAssistService decisions;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (!"POST".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
            JsonNode request = json.readTree(exchange.getRequestBody());
            received.add(request);
            String answer = path.endsWith("/decisions")
                    ? "{\"answers\":{\"decision\":{\"type\":\"choice\",\"choice\":\"keep\",\"confidence\":0.9}}}"
                    : path.endsWith("/images") ? "{\"data\":[{\"b64_json\":\"AQID\"}]}"
                    : request.path("stream").asBoolean()
                    ? "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    : "{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"choices\":[{\"index\":0,"
                            + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type",
                    request.path("stream").asBoolean() ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";

        AiModelProperties properties = new AiModelProperties();
        properties.getOpenRouter().setApiKey("sk-or-own-key");
        properties.getOpenRouter().setBaseUrl(base);
        when(settings.get(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("AWD_CLOUD");
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-platform", "fp", null));
        factory = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class), new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        factory.setPlatformIntlPropertiesForTest(intl);
        factory.treatAsOpenRouterEndpointForTest(base);
        decisions = new DecisionAssistService(factory, mock(TokenUsageService.class), json, LIMIT);
    }

    @AfterEach
    void tearDown() {
        decisions.close();
        server.stop(0);
    }

    // ---------------- the call sites ----------------

    private record Site(String model, Executable send) {}

    /**
     * One entry per way this app builds a model request on the platform channel. The due-diligence reference image is
     * not offered there: {@link #referenceImagesAreNotOffered()}.
     */
    private Map<String, Site> sites() {
        Map<String, Site> all = new LinkedHashMap<>();
        all.put("chat (streaming)", new Site(V4_PRO, () -> stream(factory.getStreamingChatModel(V4_PRO))));
        all.put("background", new Site(V4_PRO, () -> factory.getChatModel(V4_PRO).generate("x")));
        all.put("background with a deadline", new Site(V4_PRO, () -> factory.getChatModel(V4_PRO, LIMIT).generate("x")));
        all.put("helper", new Site(intl.getHelperModel(), () -> factory.getAuxChatModel().generate("x")));
        all.put("account-billed", new Site(null, () -> factory.getPlatformChatModel(LIMIT, 500).model().generate("x")));
        all.put("account-billed answer", new Site(null, () -> factory.getPlatformAnswerModel(LIMIT, 500, (m, u) -> { }).model().generate("x")));
        all.put("capture, text", new Site(intl.getHelperModel(), () -> factory.getPlatformAuxChatModel(LIMIT, 500, false).model().generate("x")));
        all.put("capture, photos", new Site(KIMI, () -> factory.getPlatformAuxChatModel(LIMIT, 500, true).model().generate("x")));
        all.put("writing", new Site(null, () -> stream(factory.getWritingModel(LIMIT))));
        all.put("autocomplete", new Site(null, () -> stream(factory.getAutomaticWritingModel(LIMIT))));
        all.put("autocomplete review 1", new Site(KIMI, () -> stream(factory.getAutomaticWritingReviewModel(LIMIT, 0))));
        all.put("autocomplete review 2", new Site(GROK, () -> stream(withCatalogue(() -> factory.getAutomaticWritingReviewModel(LIMIT, 1)))));
        all.put("AI PPT text", new Site(V4_PRO, () -> ppt(V4_PRO)));
        all.put("AI PPT images", new Site(intl.getPptImageModel(), () -> ppt(intl.getPptImageModel())));
        all.put("feedback triage", new Site(V4_PRO, () -> triage(V4_PRO)));
        all.put("tool preselection", new Site(DecisionAssistService.MODEL, this::preselect));
        return all;
    }

    /** The app always has the platform's model list; Grok 4.3 is only on that one, not in {@link AllowedModels}. */
    private <T> T withCatalogue(java.util.function.Supplier<T> build) {
        PlatformModelCatalog catalogue = mock(PlatformModelCatalog.class);
        when(catalogue.resolve(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(catalogue.contains(anyString())).thenReturn(true);
        when(channel.availableFor(any())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", catalogue);
        try { return build.get(); }
        finally {
            org.springframework.test.util.ReflectionTestUtils.setField(factory, "platformModelCatalog", null);
            when(channel.availableFor(any())).thenReturn(false);
        }
    }

    @Test
    @DisplayName("国际站平台通道的每个调用点：zdr、data_collection=deny、only、ignore 都在请求里")
    void everyCallSiteCarriesTheSettings() {
        assertAll(sites().entrySet().stream().map(e -> () -> {
            Site site = e.getValue();
            JsonNode body = only(sentBy(site.send()), e.getKey());
            if (site.model() != null) assertEquals(site.model(), body.path("model").asText(), e.getKey());
            JsonNode p = body.path("provider");
            String model = body.path("model").asText();
            String what = e.getKey() + " sent provider=" + p;
            assertTrue(p.path("zdr").asBoolean(), what);
            assertEquals("deny", p.path("data_collection").asText(), what);
            assertEquals(intl.ignore(), strings(p.path("ignore")), what);
            assertEquals(intl.only(model), strings(p.path("only")), what);
            assertFalse(intl.only(model).isEmpty(), what);
        }));
    }

    @Test
    @DisplayName("没有主机名单的模型：分诊、工具预选都不发，按各自原来的失败方式退回")
    void withoutAHostListTheTwoAreNotSent() {
        intl.getOnlyProviders().clear();
        theTwoSendNothing();
    }

    @Test
    @DisplayName("平台地址不认 provider 设置（加不进去）：同样不发")
    void whenTheSettingsCannotBeAddedTheTwoAreNotSent() {
        intl.getOnlyProviders().put(UNLISTED, List.of("Host C"));
        factory.treatAsOpenRouterEndpointForTest(null);
        theTwoSendNothing();
    }

    private void theTwoSendNothing() {
        assertAll(
                () -> assertEquals(List.of(), sentBy(() ->
                        assertThrows(IllegalStateException.class, () -> triage(UNLISTED))), "feedback triage"),
                () -> assertEquals(List.of(), sentBy(() -> assertTrue(choose().isEmpty())), "tool preselection"));
    }

    @Test
    @DisplayName("尽调参考图在国际站平台通道不提供：即使模型在主机名单里也不发")
    void referenceImagesAreNotOffered() {
        intl.getOnlyProviders().put(OWN_KEY_IMAGE, List.of("Host B"));
        assertEquals(List.of(), sentBy(() -> assertThrows(DdProcessingException.class, this::referenceImage)));
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.never()).connection();
        assertFalse(factory.referenceImagesAvailable());
        when(channel.isBailian()).thenReturn(true);
        assertTrue(factory.referenceImagesAvailable(), "cn unchanged");
        when(channel.isBailian()).thenReturn(false);
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        assertTrue(factory.referenceImagesAvailable(), "own key unchanged");
    }

    // ---------------- other channels stay as they were ----------------

    @Test
    @DisplayName("自备 Key：工具预选、参考图、普通后台调用照发，模型不变，请求里没有平台设置")
    void ownKeyIsUnchanged() {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        assertAll(Map.<String, Executable>of(DecisionAssistService.MODEL, this::preselect, OWN_KEY_IMAGE, this::referenceImage,
                UNLISTED, () -> factory.getChatModel(UNLISTED).generate("x")).entrySet().stream().map(e -> () -> {
            JsonNode body = only(sentBy(e.getValue()), "own key");
            assertEquals(e.getKey(), body.path("model").asText());
            assertFalse(body.has("provider"), body.toString());
        }));
    }

    @Test
    @DisplayName("自备 Key 的反馈分诊（我们自己的进程）：总带 data_collection=deny，有零留存主机的模型加 zdr；加不进去就不发")
    void ownKeyTriageForbidsTraining() {
        when(settings.get(eq("ai.activeProvider"), any())).thenReturn("OPENROUTER");
        JsonNode plain = only(sentBy(() -> triage(UNLISTED)), "own key").path("provider");
        assertEquals("deny", plain.path("data_collection").asText(), plain.toString());
        assertFalse(plain.has("zdr") || plain.has("only") || plain.has("ignore"), plain.toString());
        JsonNode zdr = only(sentBy(() -> triage("deepseek/deepseek-v4-flash")), "own key").path("provider");
        assertEquals("deny", zdr.path("data_collection").asText(), zdr.toString());
        assertTrue(zdr.path("zdr").asBoolean(), zdr.toString());
        // its zero-retention host is known only from preferred-providers
        var routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setPreferredProviders(Map.of("moonshotai/kimi-k3.1-pro", List.of("wafer")));
        factory.setProviderRoutingForTest(routing, 30);
        JsonNode preferred = only(sentBy(() -> triage("moonshotai/kimi-k3.1-pro")), "own key").path("provider");
        assertTrue(preferred.path("zdr").asBoolean(), preferred.toString());
        assertEquals("deny", preferred.path("data_collection").asText(), preferred.toString());
        assertEquals(List.of("wafer"), strings(preferred.path("order")), preferred.toString());
        factory.treatAsOpenRouterEndpointForTest(null);
        assertEquals(List.of(), sentBy(() -> assertThrows(IllegalStateException.class, () -> triage(UNLISTED))));
    }

    @Test
    @DisplayName("随包 yml 的主机名单与代码默认值一致，工具预选与出图模型都在里面")
    void shippedHostListsCoverPreselectionAndTheImageModel() throws Exception {
        var yml = new org.springframework.boot.env.YamlPropertySourceLoader()
                .load("application", new org.springframework.core.io.ClassPathResource("application.yml")).get(0);
        Map<String, List<String>> shipped = new org.springframework.boot.context.properties.bind.Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(yml))
                .bindOrCreate("platform.intl.only-providers", HostLists.class);
        assertEquals(PlatformIntlProperties.defaults().getOnlyProviders(), shipped);
        List<String> shippedIgnore = new org.springframework.boot.context.properties.bind.Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(yml))
                .bind("platform.intl.ignore-providers", org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                .get();
        assertEquals(shippedIgnore, PlatformIntlProperties.defaults().ignore());
        assertEquals(List.of("TypeSafe"), shipped.get(DecisionAssistService.MODEL));
        assertEquals(List.of("Azure"), shipped.get(String.valueOf(yml.getProperty("platform.intl.ppt-image-model"))));
    }

    @Test
    @DisplayName("国内站（百炼、合作律所网关）：分诊照发且不带 provider，工具预选与参考图照旧不发")
    void domesticAndGatewayAreUnchanged() {
        when(channel.isBailian()).thenReturn(true);
        for (String key : List.of("sk-cn", "awdai_firm")) {
            when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved(key, "fp", null, "bailian", base, null));
            factory.clearCache();
            assertFalse(only(sentBy(() -> triage(UNLISTED)), key).has("provider"));
            assertEquals(List.of(), sentBy(() -> assertTrue(choose().isEmpty())), key);
            assertEquals(List.of(), sentBy(() -> assertThrows(DdProcessingException.class, this::referenceImage)), key);
        }
    }

    @Test
    @DisplayName("国际站合作律所账户（awdai_ 网关密钥）：分诊照旧交给网关、不带 provider；工具预选照旧不发；参考图不提供")
    void partnerFirmOnTheIntlSiteIsUnchanged() {
        assertTrue(factory.intlPlatform());
        // the only shape PlatformAiKeyService.parseConnection accepts for an awdai_ key
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_firm", "fp", null, "bailian", base, null));
        assertAll(
                () -> {
                    JsonNode body = only(sentBy(() -> triage(UNLISTED)), "feedback triage");
                    assertEquals(UNLISTED, body.path("model").asText());
                    assertFalse(body.has("provider"), body.toString());
                },
                () -> assertEquals(List.of(), sentBy(() -> assertTrue(choose().isEmpty())), "tool preselection"),
                () -> assertFalse(factory.referenceImagesAvailable()),
                () -> assertEquals(List.of(), sentBy(() -> assertThrows(DdProcessingException.class, this::referenceImage))));
    }

    private static class HostLists extends LinkedHashMap<String, List<String>> { }

    // ---------------- source scan ----------------

    /** What marks a place that takes the platform key or builds a request to a model. */
    private static final Map<String, Pattern> MARKS = new TreeMap<>(Map.of(
            "platform key", Pattern.compile("\\w*[cC]hannel\\.(connection|apiKey|resolveFor)\\(|\\bplatformConnection\\("
                    + "|[kK]eyService\\.resolve\\(|\\.decisionCredentials\\("),
            "model client", Pattern.compile("OpenAi\\w*Model\\.builder\\(|new (?:[\\w.]+\\.)?(?:OpenAi\\w*Model|OpenRouterStreamingChatModel)\\("),
            "model endpoint", Pattern.compile("\"[^\"]*/(completions|images|decisions|embeddings|responses|rerank)\""),
            "settings on a direct request", Pattern.compile("\\.withPlatformRouting\\(")));

    /**
     * file -> count per mark. A difference means a call site was added or moved: on the platform channel it must go
     * through {@link ChatModelFactory} (a model from the factory, or {@code withPlatformRouting} on the body), be added
     * to {@link #sites()} if it is a new kind of request, and only then be counted here.
     */
    private static final Map<String, Map<String, Integer>> REGISTERED = new TreeMap<>(Map.of(
            // builds every chat / background / writing / capture model
            "service/ai/ChatModelFactory.java", Map.of("platform key", 15, "model client", 8),
            // the /chat/completions transports (streaming and website-gateway blocking)
            "service/ai/OpenRouterStreamingChatModel.java", Map.of("model endpoint", 1),
            "service/ai/GatewayBlockingChatModel.java", Map.of("model endpoint", 1),
            "service/ai/DecisionAssistService.java", Map.of("platform key", 1, "model endpoint", 1, "settings on a direct request", 1),
            "service/dd/DdAiGateway.java", Map.of("platform key", 1, "model endpoint", 1, "settings on a direct request", 1),
            // dictation: zdr, deny and two named hosts, no ignore list (VoiceDictationServiceTest)
            "service/ai/VoiceDictationService.java", Map.of("platform key", 1, "model endpoint", 1),
            // hands the key to pptx-service together with privacyProviderJson ("AI PPT" above)
            "service/ai/tools/PptxTools.java", Map.of("platform key", 1),
            // pptx-service's own local endpoint
            "service/ai/PptxServiceClient.java", Map.of("model endpoint", 1),
            // static own-key bean, never the platform key
            "config/AiConfiguration.java", Map.of("model client", 1)));

    /** Take the platform key for account data (model list, usage, turn cost); they send no user content. */
    private static final Map<String, Map<String, Integer>> NO_CONTENT = Map.of(
            "service/ai/PlatformModelCatalog.java", Map.of("platform key", 3),
            "service/ai/PlatformUsageAccountant.java", Map.of("platform key", 3),
            "service/ai/TurnCostService.java", Map.of("platform key", 2));

    /**
     * The user's own AI account (dev-board#2863): requests go from this computer straight to the provider the user
     * registered, with the user's own key. None of them takes the platform key, so platform.intl does not apply; a
     * "platform key" count appearing here means official credentials reached the own-account path.
     */
    private static final Map<String, Map<String, Integer>> OWN_ACCOUNT = Map.of(
            "service/ai/own/OpenAiFormatChatModel.java", Map.of("model client", 1),
            "service/ai/own/OpenAiResponsesChatModel.java", Map.of("model endpoint", 1),
            "service/ai/own/OwnAiRouting.java", Map.of("model client", 2));

    @Test
    @DisplayName("源码里取平台密钥、建模型请求的地方必须都登记过；新增一处即红")
    void newCallSitesMustBeRegistered() throws Exception {
        Path root = Path.of("src/main/java/com/checkba");
        Map<String, Map<String, Integer>> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String code = Files.readAllLines(file).stream().filter(l -> !l.strip().startsWith("*")
                        && !l.strip().startsWith("//") && !l.strip().startsWith("/*")).collect(Collectors.joining("\n"));
                MARKS.forEach((mark, pattern) -> {
                    int n = (int) pattern.matcher(code).results().count();
                    if (n > 0) found.computeIfAbsent(root.relativize(file).toString().replace('\\', '/'), k -> new TreeMap<>()).put(mark, n);
                });
            }
        }
        Map<String, Map<String, Integer>> expected = new TreeMap<>(REGISTERED);
        expected.putAll(NO_CONTENT);
        expected.putAll(OWN_ACCOUNT);
        List<String> differences = new ArrayList<>();
        Stream.concat(expected.keySet().stream(), found.keySet().stream()).distinct().sorted().forEach(file -> {
            Map<String, Integer> want = new TreeMap<>(expected.getOrDefault(file, Map.of()));
            Map<String, Integer> got = found.getOrDefault(file, Map.of());
            if (!want.equals(got)) differences.add(file + ": registered " + want + ", found " + got);
        });
        assertEquals(List.of(), differences, "A model call site was added or changed. Requests on the international platform "
                + "channel must carry the platform.intl settings: see REGISTERED in this test");
    }

    // ---------------- helpers ----------------

    private List<JsonNode> sentBy(Executable send) {
        received.clear();
        PlatformAiUserScope.run(7L, () -> {
            try { send.execute(); }
            catch (RuntimeException | Error e) { throw e; }
            catch (Throwable e) { throw new AssertionError(e); }
        });
        return List.copyOf(received);
    }

    private static JsonNode only(List<JsonNode> sent, String what) {
        assertEquals(1, sent.size(), what + " must send exactly one request");
        return sent.get(0);
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static void stream(StreamingChatLanguageModel model) throws Exception {
        var done = new CompletableFuture<Void>();
        model.generate(List.of(UserMessage.from("x")), new StreamingResponseHandler<AiMessage>() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> response) { done.complete(null); }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
        });
        done.get(20, TimeUnit.SECONDS);
    }

    /** pptx-service sends this object as {@code provider} in its own process. */
    private void ppt(String model) throws Exception {
        String provider = factory.privacyProviderJson(model, "sk-or-v1-platform", base, false);
        received.add(json.createObjectNode().put("model", model).set("provider", json.readTree(provider)));
    }

    private void triage(String model) {
        UserFeedback feedback = new UserFeedback();
        feedback.setId(1L);
        feedback.setText("synthetic");
        new FeedbackTriageService(factory).triage(feedback, List.of(), model);
    }

    private java.util.Optional<DecisionAssistService.Decision> choose() {
        return decisions.choose(new DecisionAssistContext(true, 1L, 7L, "c", V4_PRO, factory.resolveProvider()),
                Map.of("request", "synthetic"), "x", Map.of("keep", "k", "omit", "o"));
    }

    private void preselect() {
        assertEquals("keep", choose().orElseThrow().choice());
    }

    private void referenceImage() {
        assertArrayEquals(new byte[]{1, 2, 3},
                new DdAiGateway(factory, mock(TokenUsageService.class), json).example(1L, 7L, "synthetic", "synthetic"));
    }
}
