// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiConfiguration;
import com.checkba.config.AiModelProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.telemetry.TelemetryService;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Background calls on a person's own key (dev-board#3198), over real HTTP: a 502 is sent once, and a rate limit, an
 * unavailable server and a dropped connection are still tried again up to three times. Both places that build the model.
 */
class RetryingChatModelTest {
    private static final int DROP = -1;
    private final LinkedBlockingDeque<Integer> replies = new LinkedBlockingDeque<>();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private Map<String, ChatLanguageModel> models;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            Integer next = replies.poll();
            int status = next == null ? 200 : next;
            if (status != DROP) {
                byte[] body = (status == 200 ? "{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                        + "\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"fine\"}}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}" : "{\"error\":{\"message\":\"refused\"}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        AiModelProperties properties = new AiModelProperties();
        properties.setProvider(AiModelProperties.Provider.OPENROUTER);
        properties.getOpenRouter().setApiKey("sk-synthetic");
        properties.getOpenRouter().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        var factory = new ChatModelFactory(properties, settings, mock(PlatformAiChannel.class), mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class), new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        models = Map.of("factory", factory.getChatModel("qwen/qwen3.7-flash"), "configuration", new AiConfiguration(properties).projectChatLanguageModel());
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private void sent(Integer... statuses) {
        requests.set(0);
        replies.clear();
        replies.addAll(List.of(statuses));
    }

    @Test
    void aRequestThatMayHaveBeenProcessedIsSentOnce() {
        models.forEach((place, model) -> {
            sent(502, 502, 502);
            var failure = assertThrows(RuntimeException.class, () -> model.generate("x"), place);
            assertEquals(1, requests.get(), place);
            assertTrue(LlmErrorClassifier.isMaybeProcessed(failure), place);
        });
    }

    @Test
    void aRateLimitAnOutageAndADroppedConnectionAreStillTriedAgain() {
        models.forEach((place, model) -> {
            for (int status : new int[]{429, 503, DROP}) {
                sent(status);
                assertEquals("fine", model.generate("x"), place + " " + status);
                assertTrue(requests.get() >= 2, place + " " + status);
            }
            sent(503, 503, 503, 503);
            assertThrows(RuntimeException.class, () -> model.generate("x"), place);
            assertEquals(3, requests.get(), place);
        });
    }

    @Test
    void aRefusalIsReportedAtOnce() {
        models.forEach((place, model) -> {
            sent(401, 401);
            assertThrows(RuntimeException.class, () -> model.generate("x"), place);
            assertEquals(1, requests.get(), place);
        });
    }
}
