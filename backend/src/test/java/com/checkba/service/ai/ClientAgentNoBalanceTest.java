// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.clientagent.*;
import com.checkba.service.telemetry.TelemetryService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** What the client assistant's model call ends in when the paying lawyer has no balance (dev-board#3010). A local server stands in for the gateway. */
class ClientAgentNoBalanceTest {
    private final PlatformAiChannel channel = mock(PlatformAiChannel.class);
    private HttpServer server;
    private ClientAgentRunner runner;
    private int status = 402;
    private String reply = "{\"error\":{\"code\":\"no_credits\",\"message\":\"AI 余额不足，请充值后继续使用\"}}";

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            byte[] b = reply.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().set("Content-Type", "application/json");
            x.sendResponseHeaders(status, b.length); x.getResponseBody().write(b); x.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> i.getArgument(1));
        when(channel.availableFor(any())).thenReturn(true);
        when(channel.keyFingerprint()).thenReturn("fp");
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-v1-person", "fp", null));
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, (m, u, k, b) -> new AccountTransport.Reply(200,
                "{\"data\":[{\"id\":\"deepseek/deepseek-v4-flash\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},"
                        + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000001\",\"completion\":\"0.000002\"}}]}"), base);
        AiModelProperties properties = new AiModelProperties();
        properties.setProvider(AiModelProperties.Provider.AWD_CLOUD);
        properties.getOpenRouter().setApiKey("sk-or-machine");
        properties.getOpenRouter().setBaseUrl(base);
        ChatModelFactory models = new ChatModelFactory(properties, settings, channel, mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        models.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        models.treatAsOpenRouterEndpointForTest(base);
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", false);
        runner = new ClientAgentRunner(models, mock(TokenUsageService.class));
    }

    @AfterEach
    void tearDown() { server.stop(0); }

    private RuntimeException ask() {
        ClientAgentDefinition def = ClientAgentDefinition.from(Map.of("name", "合成助手", "folders", List.of("须知")));
        ClientAgentKnowledge notes = new ClientAgentKnowledge(List.of(new ClientAgentKnowledge.Doc("须知/试用期.md", "# 试用期\n最长六个月")));
        return assertThrows(RuntimeException.class, () -> runner.answer(7L, def, notes, List.of("试用期"), List.of(), "试用期最长多久？", "client-agent:1"));
    }

    @Test
    void aLowBalanceIsToldApartFromOtherFailuresAndCostsNothing() {
        RuntimeException e = ask();
        assertTrue(LlmErrorClassifier.isPayerBalance(e), "402 no_credits of the China gateway");
        assertTrue(LlmErrorClassifier.isSurelyUncharged(e));
        reply = "{\"error\":{\"message\":\"This request requires more credits, or fewer max_tokens. You requested up to 5596 tokens, but can only afford 12.\",\"code\":402}}";
        assertTrue(LlmErrorClassifier.isPayerBalance(ask()), "402 of OpenRouter");
        when(channel.connection()).thenThrow(new AccountException(AccountException.Kind.CONFLICT, "余额不足", "no_credits"));
        e = ask();
        assertTrue(LlmErrorClassifier.isPayerBalance(e), "409 when the key is fetched");
        assertTrue(LlmErrorClassifier.isSurelyUncharged(e));
    }

    @Test
    void otherFailuresAreNotTheLawyersBalance() {
        reply = "{\"error\":{\"message\":\"Insufficient credits\",\"code\":402,\"metadata\":{\"limit_source\":\"openrouter_credits\"}}}";
        assertFalse(LlmErrorClassifier.isPayerBalance(ask()), "our own OpenRouter account, not the lawyer's");
        reply = "{\"error\":{\"message\":\"refused\"}}";
        status = 401; assertFalse(LlmErrorClassifier.isPayerBalance(ask()));
        status = 503; assertFalse(LlmErrorClassifier.isPayerBalance(ask()));
        when(channel.connection()).thenThrow(new AccountException(AccountException.Kind.CONFLICT, "未连接账户"));
        assertFalse(LlmErrorClassifier.isPayerBalance(ask()));
    }

    @Test
    void aFailureThatMayHaveBeenChargedIsNotCalledFree() {
        reply = "{\"error\":{\"message\":\"bad gateway\"}}";
        status = 502; assertFalse(LlmErrorClassifier.isSurelyUncharged(ask()));
        assertFalse(LlmErrorClassifier.isSurelyUncharged(new RuntimeException(new java.net.SocketTimeoutException("timeout"))));
        status = 503; assertTrue(LlmErrorClassifier.isSurelyUncharged(ask()));
    }
}
