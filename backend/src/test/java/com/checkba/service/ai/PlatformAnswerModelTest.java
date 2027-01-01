// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.telemetry.TelemetryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Chat-app replies, the client assistant and the mobile assistant on our international server (dev-board#2990): Opus where the
 * person's region allows it, otherwise the same request as before. A local server stands in for the model host.
 */
class PlatformAnswerModelTest {
    private static final String OPUS = "anthropic/claude-opus-5.5", V4 = "deepseek/deepseek-v4-pro", KIMI = "moonshotai/kimi-k3";
    /** The shipped default of these answers when no administrator chose one (application.yml). */
    private static final String USUAL = "deepseek/deepseek-v4-flash";
    private static final long USER = 7;
    private static final Duration LIMIT = Duration.ofSeconds(45);

    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    /** What the host does with a model: an HTTP status, or the text it answers. */
    private final Map<String, Object> host = new ConcurrentHashMap<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final PlatformAiChannel channel = mock(PlatformAiChannel.class);
    private final Map<String, Integer> unanswered = new ConcurrentHashMap<>();
    private HttpServer server;
    private PlatformModelCatalog catalog;
    private ChatModelFactory models;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody());
            received.add(request);
            Object does = host.getOrDefault(request.path("model").asText(), "answer of " + request.path("model").asText());
            boolean stream = request.path("stream").asBoolean() && !(does instanceof Integer);
            byte[] reply = json.writeValueAsBytes(does instanceof Integer
                    ? Map.of("error", Map.of("message", "refused"))
                    : Map.of("id", "x", "object", stream ? "chat.completion.chunk" : "chat.completion", "created", 1, "model", request.path("model").asText(),
                            "choices", List.of(Map.of("index", 0, "finish_reason", "stop", stream ? "delta" : "message", Map.of("role", "assistant", "content", does))),
                            "usage", Map.of("prompt_tokens", 10, "completion_tokens", 2, "total_tokens", 12)));
            if (stream) reply = ("data: " + new String(reply, StandardCharsets.UTF_8) + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(does instanceof Integer status ? status : 200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        when(settings.get(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(channel.availableFor(any())).thenReturn(true);
        when(channel.keyFingerprint()).thenReturn("fp");
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-person", "fp", null));
        catalog = new PlatformModelCatalog(channel, (method, url, key, body) -> new AccountTransport.Reply(200, "{\"data\":["
                + List.of(OPUS, V4, KIMI, USUAL).stream().map(id -> "{\"id\":\"" + id + "\",\"architecture\":{\"input_modalities\":[\"text\"],"
                + "\"output_modalities\":[\"text\"]},\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000001\",\"completion\":\"0.000002\"}}")
                .collect(Collectors.joining(",")) + "]}"), base);
        AiModelProperties properties = new AiModelProperties();
        properties.setProvider(AiModelProperties.Provider.AWD_CLOUD); // as on our server (application-cloud.yml)
        properties.getOpenRouter().setApiKey("sk-or-machine");
        properties.getOpenRouter().setBaseUrl(base);
        models = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        models.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        models.treatAsOpenRouterEndpointForTest(base);
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", false);
        region("US");
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private void region(String country) {
        ServerAiRegion region = mock(ServerAiRegion.class);
        when(region.verdict(any(), any())).thenReturn("US".equals(country) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.REGION);
        AiRegionPolicy policy = AiRegionPolicy.withDefaults();
        policy.setLocalModeForTest(false);
        policy.setServerRegionForTest(region);
        catalog.setRegionPolicyForTest(policy);
        models.setAiRegionPolicyForTest(policy);
    }

    private ChatModelFactory.PlatformChatModel answerModel() {
        return PlatformAiUserScope.call(USER, () -> models.getPlatformAnswerModel(LIMIT, 1800, (model, spent) -> unanswered.merge(model, spent.outputTokenCount(), Integer::sum)));
    }

    private List<String> asked() { return received.stream().map(r -> r.path("model").asText()).toList(); }

    @Test
    @DisplayName("allowed region: Opus answers, with room to think, only on the two hosts that keep nothing")
    void opusAnswers() {
        var model = answerModel();
        assertEquals("answer of " + OPUS, model.model().generate("x"));
        assertEquals(OPUS, model.modelId());
        assertEquals(List.of(OPUS), asked());
        JsonNode sent = received.get(0);
        assertEquals(1800 + ChatModelFactory.ANSWER_THINKING_TOKENS, sent.path("max_tokens").asInt());
        assertTrue(sent.path("provider").path("zdr").asBoolean());
        assertEquals("deny", sent.path("provider").path("data_collection").asText());
        assertEquals("[\"Amazon Bedrock\",\"Google\"]", sent.path("provider").path("only").toString());
    }

    @Test
    @DisplayName("blocked region: the same request as before this change")
    void blocked() {
        region("CN");
        var model = answerModel();
        model.model().generate("x");
        PlatformAiUserScope.call(USER, () -> models.getPlatformChatModel(LIMIT, 1800)).model().generate("x");
        assertEquals(USUAL, model.modelId());
        assertEquals(List.of(USUAL, USUAL), asked());
        assertEquals(received.get(1), received.get(0));
    }

    @Test
    @DisplayName("Opus fails or answers nothing: the old default answers once, and is the model that is named and recorded")
    void fallsBack() {
        for (Object broken : new Object[]{503, 404, 429, ""}) {
            received.clear();
            host.put(OPUS, broken);
            var model = answerModel();
            assertEquals("answer of " + USUAL, model.model().generate("x"), "[" + broken + "]");
            assertEquals(USUAL, model.modelId(), "[" + broken + "]");
            assertEquals(USUAL, asked().get(asked().size() - 1));
            assertEquals(1, asked().stream().filter(USUAL::equals).count());
            assertEquals(1800, received.get(received.size() - 1).path("max_tokens").asInt());
            assertEquals("".equals(broken) ? Map.of(OPUS, 2) : Map.of(), unanswered, "tokens of the empty answer, under its own model [" + broken + "]");
        }
    }

    @Test
    @DisplayName("Opus answers 502: it may have been answered and charged, so nothing else is asked (dev-board#3198)")
    void maybeProcessedIsNotAskedAgain() {
        host.put(OPUS, 502);
        var model = answerModel();
        var failure = assertThrows(RuntimeException.class, () -> model.model().generate("x"));
        assertEquals(List.of(OPUS), asked());
        assertTrue(LlmErrorClassifier.isMaybeProcessed(failure));
    }

    @Test
    @DisplayName("an empty answer is counted even when the second model fails too")
    void bothFail() {
        host.put(OPUS, "");
        host.put(USUAL, 404);
        var model = answerModel();
        assertThrows(RuntimeException.class, () -> model.model().generate("x"));
        assertEquals(Map.of(OPUS, 2), unanswered);
    }

    @Test
    @DisplayName("an administrator chose Opus as the default: the second answer still comes from another model")
    void chosenDefault() {
        when(settings.get(eq("ai.defaultModel"), any())).thenReturn(OPUS);
        when(settings.get(eq(ChatModelFactory.KEY_DEFAULT_MODEL_CHOSEN), any())).thenReturn(OPUS);
        host.put(OPUS, 404);
        var model = answerModel();
        assertEquals("answer of " + V4, model.model().generate("x"));
        assertEquals(V4, model.modelId());
    }

    @Test
    @DisplayName("time spent on choosing the model is taken off the first request")
    void slowChoice() {
        when(settings.get(anyString(), any())).thenAnswer(i -> { Thread.sleep(300); return i.getArgument(1); });
        assertThrows(IllegalStateException.class, () -> PlatformAiUserScope.call(USER,
                () -> models.getPlatformAnswerModel(Duration.ofMillis(200), 1800, (m, u) -> { })));
        assertTrue(received.isEmpty());
    }

    @Test
    @DisplayName("no balance left or a refused key: no second model is tried")
    void errorsAnotherModelCannotCure() {
        for (int status : new int[]{402, 401}) {
            received.clear();
            host.put(OPUS, status);
            var model = answerModel();
            assertThrows(RuntimeException.class, () -> model.model().generate("x"), "" + status);
            assertFalse(asked().contains(USUAL), "" + status);
        }
    }

    @Test
    @DisplayName("the region is lost between choosing and sending: nothing goes to Claude, the old default answers")
    void regionLostBeforeSending() {
        var model = answerModel();
        assertEquals(OPUS, model.modelId());
        region("CN");
        assertEquals("answer of " + USUAL, model.model().generate("x"));
        assertEquals(USUAL, model.modelId());
        assertEquals(List.of(USUAL), asked());
    }

    @Test
    @DisplayName("too little time left for a second answer: the error, or the empty answer, as it came")
    void noTimeLeft() {
        ChatLanguageModel fails = messages -> { throw new RuntimeException("status code: 503"); };
        ChatLanguageModel empty = messages -> Response.from(AiMessage.from(" "));
        ChatLanguageModel fine = messages -> Response.from(AiMessage.from("fine"));
        var usual = new ChatModelFactory.PlatformChatModel(fine, V4);
        var late = new AnswerWithFallback(new ChatModelFactory.PlatformChatModel(fails, OPUS), () -> usual, () -> Duration.ofSeconds(9), (m, u) -> { });
        assertThrows(RuntimeException.class, () -> late.generate("x"));
        var lateEmpty = new AnswerWithFallback(new ChatModelFactory.PlatformChatModel(empty, OPUS), () -> usual, () -> Duration.ofSeconds(9), (m, u) -> { });
        assertEquals(" ", lateEmpty.generate("x"));
        assertEquals(OPUS, lateEmpty.answeredBy());
        var inTime = new AnswerWithFallback(new ChatModelFactory.PlatformChatModel(fails, OPUS), () -> usual, () -> Duration.ofSeconds(11), (m, u) -> { });
        assertEquals("fine", inTime.generate("x"));
        assertEquals(V4, inTime.answeredBy());
        var noOther = new AnswerWithFallback(new ChatModelFactory.PlatformChatModel(fails, OPUS), () -> null, () -> Duration.ofSeconds(11), (m, u) -> { });
        assertThrows(RuntimeException.class, () -> noOther.generate("x"));
        assertEquals(OPUS, noOther.answeredBy());
    }

    @Test
    @DisplayName("the second model is known beforehand, stays the same, and is not asked when the caller objects (dev-board#3010)")
    void secondIsFixedAndMayBeRefused() {
        host.put(OPUS, 503);
        var model = answerModel();
        assertEquals(USUAL, models.secondAnswerModel(model));
        when(settings.get(eq("ai.defaultModel"), any())).thenReturn(V4);
        when(settings.get(eq(ChatModelFactory.KEY_DEFAULT_MODEL_CHOSEN), any())).thenReturn(V4);
        List<String> told = new CopyOnWriteArrayList<>();
        ChatModelFactory.beforeSecond(model, told::add);
        assertEquals("answer of " + USUAL, model.model().generate("x"), "a default changed meanwhile does not count for this question");
        assertEquals(List.of(USUAL), told);

        when(settings.get(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        received.clear();
        var refused = answerModel();
        ChatModelFactory.beforeSecond(refused, m -> { throw new IllegalStateException("no"); });
        assertThrows(IllegalStateException.class, () -> refused.model().generate("x"));
        assertEquals(List.of(OPUS), asked());
        assertEquals(OPUS, refused.modelId());
    }

    @Test
    @DisplayName("dev-board#3172: international firm gateway account does not fall back to a second paid model on 503")
    void firmGatewayDoesNotFallBackToSecondPaidModelOn503() {
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        when(channel.isBailian()).thenReturn(false);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_firm_synthetic", "fp", null, "bailian", base, USUAL));
        PlatformModelCatalog firmCatalog = new PlatformModelCatalog(channel, (method, url, key, body) -> new AccountTransport.Reply(200,
                "{\"defaultModel\":\"" + USUAL + "\",\"mainModel\":\"" + OPUS + "\",\"currency\":\"USD\",\"models\":["
                        + List.of(OPUS, V4, KIMI, USUAL).stream().map(id ->
                                "{\"id\":\"" + id + "\",\"name\":\"" + id + "\",\"supportsTools\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}")
                                .collect(Collectors.joining(",")) + "]}"), base);
        ServerAiRegion allowedRegion = mock(ServerAiRegion.class);
        when(allowedRegion.verdict(any(), any())).thenReturn(AiRegionPolicy.Verdict.ALLOWED);
        AiRegionPolicy policy = AiRegionPolicy.withDefaults();
        policy.setLocalModeForTest(false);
        policy.setServerRegionForTest(allowedRegion);
        firmCatalog.setRegionPolicyForTest(policy);
        ReflectionTestUtils.setField(models, "platformModelCatalog", firmCatalog);
        host.put(OPUS, 503);

        var model = answerModel();
        assertNull(models.secondAnswerModel(model), "firm gateway must not wrap AnswerWithFallback");
        assertThrows(RuntimeException.class, () -> model.model().generate("x"));
        assertEquals(List.of(OPUS), asked(), "must send only one request without falling back to a second paid model");
        assertEquals(OPUS, model.modelId());
    }
}
