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
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The real model factory of our international server in front of a local model host that writes down every request. */
public final class AnswerHost {
    public static final String MAIN = "anthropic/claude-opus-5.5", SECOND = "deepseek/deepseek-v4-flash";

    public record RawReply(int status, String contentType, String body) {}

    /** The models that were asked, in order. */
    public final List<String> asked = new CopyOnWriteArrayList<>();
    /** The last request as the model got it. */
    public volatile String lastRequest = "";
    /** What a model does: an HTTP status, or the text it answers. */
    public final Map<String, Object> does = new ConcurrentHashMap<>();
    /** Tokens every answer reports; null leaves them out. */
    public volatile int[] tokens = {10, 2};
    /** Called with the model of a request before it is answered. */
    public volatile java.util.function.Consumer<String> onAsk = model -> { };
    public final PlatformModelCatalog catalog;
    public final ChatModelFactory models;
    private final HttpServer server;

    public AnswerHost() throws java.io.IOException {
        ObjectMapper json = new ObjectMapper();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            JsonNode request = json.readTree(x.getRequestBody());
            String model = request.path("model").asText();
            asked.add(model);
            lastRequest = request.toString();
            onAsk.accept(model);
            Object what = does.getOrDefault(model, "{\"status\":\"answer\",\"answer\":\"最长六个月。\"}");
            if (what instanceof RawReply raw) {
                byte[] reply = raw.body().getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", raw.contentType());
                x.sendResponseHeaders(raw.status(), reply.length);
                x.getResponseBody().write(reply);
                x.close();
                return;
            }
            boolean stream = request.path("stream").asBoolean() && !(what instanceof Integer);
            Map<String, Object> body = new HashMap<>();
            if (what instanceof Integer) body.put("error", Map.of("message", "refused"));
            else {
                body.putAll(Map.of("id", "x", "object", stream ? "chat.completion.chunk" : "chat.completion", "created", 1, "model", model,
                        "choices", List.of(Map.of("index", 0, "finish_reason", "stop", stream ? "delta" : "message", Map.of("role", "assistant", "content", what)))));
                int[] t = tokens;
                if (t != null) body.put("usage", Map.of("prompt_tokens", t[0], "completion_tokens", t[1], "total_tokens", t[0] + t[1]));
            }
            byte[] reply = json.writeValueAsBytes(body);
            if (stream) reply = ("data: " + new String(reply, StandardCharsets.UTF_8) + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            x.sendResponseHeaders(what instanceof Integer status ? status : 200, reply.length);
            x.getResponseBody().write(reply);
            x.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.availableFor(any())).thenReturn(true);
        when(channel.keyFingerprint()).thenReturn("fp");
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-person", "fp", null));
        catalog = new PlatformModelCatalog(channel, (method, url, key, body) -> new AccountTransport.Reply(200, "{\"data\":["
                + List.of(MAIN, SECOND).stream().map(id -> "{\"id\":\"" + id + "\",\"architecture\":{\"input_modalities\":[\"text\"],"
                + "\"output_modalities\":[\"text\"]},\"supported_parameters\":[\"tools\"],\"pricing\":" + (id.equals(MAIN)
                ? "{\"prompt\":\"0.000005\",\"completion\":\"0.000025\"}}" : "{\"prompt\":\"0.000001\",\"completion\":\"0.000002\"}}"))
                .collect(Collectors.joining(",")) + "]}"), base);
        AiModelProperties properties = new AiModelProperties();
        properties.setProvider(AiModelProperties.Provider.AWD_CLOUD);
        properties.getOpenRouter().setApiKey("sk-or-machine");
        properties.getOpenRouter().setBaseUrl(base);
        models = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        models.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        models.treatAsOpenRouterEndpointForTest(base);
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", false);
        ServerAiRegion region = mock(ServerAiRegion.class);
        when(region.verdict(any(), any())).thenReturn(AiRegionPolicy.Verdict.ALLOWED);
        AiRegionPolicy policy = AiRegionPolicy.withDefaults();
        policy.setLocalModeForTest(false);
        policy.setServerRegionForTest(region);
        catalog.setRegionPolicyForTest(policy);
        models.setAiRegionPolicyForTest(policy);
    }

    public void reset() { lastRequest = ""; asked.clear(); does.clear(); onAsk = model -> { }; tokens = new int[]{10, 2}; }

    public void close() { server.stop(0); }
}
