// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BailianPlatformConnectionTest {
    @TempDir Path state;
    private static final String BASE = "https://www.aiworkdeck.com/api/account/ai/v1";
    private AccountService domestic() {
        AccountService account = mock(AccountService.class);
        when(account.domesticAiPlatform()).thenReturn(true);
        when(account.platformAiBaseUrl()).thenReturn(BASE);
        when(account.isConnected()).thenReturn(true);
        when(account.accountFingerprintOrNull()).thenReturn("account-a");
        return account;
    }
    private Map<String, Object> connection(String token) {
        return Map.of("provider", "bailian", "apiKey", token, "baseUrl", BASE, "defaultModel", "qwen3.8-flash");
    }
    @Test void domesticAcceptsOnlyRestrictedTokenAndTrustedOrigin() {
        AccountService account = domestic();
        assertTrue(PlatformAiKeyService.parseConnection(connection("awdai_test-a"), account).bailian());
        for (String key : List.of("awdk_full-account", "sk-shared-upstream", "sk-or-runtime")) {
            assertThrows(AccountException.class, () -> PlatformAiKeyService.parseConnection(connection(key), account));
        }
        Map<String,Object> malicious = new HashMap<>(connection("awdai_test-a"));
        malicious.put("baseUrl", "https://attacker.example/api/account/ai/v1");
        assertThrows(AccountException.class, () -> PlatformAiKeyService.parseConnection(malicious, account));
        assertThrows(AccountException.class, () -> PlatformAiKeyService.parseConnection(Map.of("openrouterKey", "sk-or-legacy"), account));
        assertFalse(PlatformAiKeyService.parseConnection(connection("awdai_test-a"), account).toString().contains("awdai_test-a"));
    }
    @Test void domesticDiscardsLegacyCacheAndReprovisionsAfterAccountSwitch() throws Exception {
        Files.writeString(state.resolve("platform-ai-key.json"), "{\"owner\":\"account-a\",\"openrouterKey\":\"sk-or-old\"}");
        AccountService account = domestic();
        when(account.fetchAiKey()).thenReturn(connection("awdai_a"), connection("awdai_b"));
        PlatformAiChannel channel = new PlatformAiChannel(account, mock(PlatformAiKeyService.class), true, state.toString());
        assertEquals("awdai_a", channel.apiKey());
        assertEquals(BASE, channel.baseUrl("https://openrouter.ai/api/v1"));
        when(account.accountFingerprintOrNull()).thenReturn("account-b");
        assertEquals("awdai_b", channel.apiKey());
        verify(account, times(2)).fetchAiKey();
    }
    @Test void catalogueNoteIsOptional() throws Exception {
        PlatformModelCatalog catalog = new PlatformModelCatalog(mock(PlatformAiChannel.class), mock(AccountTransport.class), "https://openrouter.ai/api/v1");
        var models = catalog.parse("{\"models\":[{\"id\":\"qwen4-max\",\"supportsTools\":true,\"inputPricePerMillion\":10,\"outputPricePerMillion\":30,\"note\":\"long_files\"},"
                + "{\"id\":\"qwen3.8-max\",\"supportsTools\":true,\"inputPricePerMillion\":12,\"outputPricePerMillion\":36,\"note\":7}]}", true, "qwen3.8-max");
        assertEquals("qwen3.8-max", models.defaultModel());
        assertEquals("long_files", models.models().get(0).note());
        assertNull(models.models().get(1).note());
    }
    @Test void providerCatalogueIsScopedByCredentialAndDoesNotFallBackToOpenRouter() {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_a", "a", null, "bailian", BASE, "qwen3.8-flash"));
        List<String> calls = new ArrayList<>();
        AccountTransport transport = (method, url, key, body) -> {
            calls.add(url + ":" + key);
            return new AccountTransport.Reply(200, "{\"currency\":\"CNY\",\"marginMultiplier\":1.2,\"models\":[{\"id\":\"qwen3.8-flash\",\"name\":\"Flash\",\"supportsTools\":true,\"supportsVision\":true,\"contextLength\":100000,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2,\"tiered\":true}]}");
        };
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, transport, "https://openrouter.ai/api/v1");
        assertEquals("qwen3.8-flash", catalog.resolve("qwen/qwen3.7-flash"));
        assertTrue(catalog.model("qwen3.8-flash").tiered());
        assertTrue(catalog.model("qwen3.8-flash").priceKnown());
        assertEquals(1.0, catalog.model("qwen3.8-flash").inputPricePerMillion(), "China site: the gateway's price, untouched");
        assertEquals(2.0, catalog.model("qwen3.8-flash").outputPricePerMillion());
        assertThrows(AccountException.class, () -> catalog.resolve("unknown-model"));
        assertEquals(1, calls.size());
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_b", "b", null, "bailian", BASE, "qwen3.8-flash"));
        catalog.current();
        assertEquals(List.of(BASE + "/models:awdai_a", BASE + "/models:awdai_b"), calls);
    }
    @Test void internationalFailoverUsesActualCatalogueWithoutNationalityFiltering() {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-test", "intl", null));
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, (method,url,key,body) ->
                new AccountTransport.Reply(200, "{\"data\":[{\"id\":\"moonshotai/kimi-k3\",\"architecture\":{\"input_modalities\":[\"text\",\"image\"],\"output_modalities\":[\"text\"]},\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000003\",\"completion\":\"0.000015\"}}]}"),
                "https://openrouter.ai/api/v1");
        assertEquals("moonshotai/kimi-k3", catalog.failover(
                List.of("retired/model", "moonshotai/kimi-k3"), "qwen/old", Set.of(), true));
        assertNull(catalog.failover(List.of("moonshotai/kimi-k3"), "qwen/old", Set.of("moonshotai/kimi-k3"), true));
    }

    @Test void internationalCatalogueRecognizesPromptLengthOverrides() throws Exception {
        PlatformModelCatalog service = new PlatformModelCatalog(mock(PlatformAiChannel.class),
                mock(AccountTransport.class), "https://openrouter.ai/api/v1");
        for (String overrides : List.of("", ",\"overrides\":[]",
                ",\"overrides\":[{\"min_prompt_tokens\":272000,\"prompt\":\"0.000004\",\"completion\":\"0.000018\"}]")) {
            var catalog = service.parse("""
                    {"data":[{"id":"moonshotai/kimi-k3","context_length":1050000,
                    "architecture":{"input_modalities":["text","image"],"output_modalities":["text"]},
                    "supported_parameters":["tools"],
                    "pricing":{"prompt":"0.000002","completion":"0.000012"%s}}]}
                    """.formatted(overrides), false, "moonshotai/kimi-k3");
            var model = catalog.models().get(0);
            assertEquals(overrides.contains("min_prompt_tokens"), model.tiered());
            assertEquals("USD", catalog.currency());
            assertEquals(3.3, model.inputPricePerMillion(), "the approved hosts' price, not the list price above");
            assertEquals(16.5, model.outputPricePerMillion());
            assertTrue(model.supportsVision());
            assertTrue(model.supportsTools());
        }
    }

    @Test void unavailableCatalogueCannotBecomeEmptyFreeOrOpenRouterFallback() {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_a", "a", null, "bailian", BASE, "qwen3.8-flash"));
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel,
                (method,url,key,body) -> new AccountTransport.Reply(503, "{}"), "https://openrouter.ai/api/v1");
        assertThrows(AccountException.class, catalog::current);
    }

    @Test void internationalCircleGatewayAcceptsRestrictedGatewayTokenAndUsdCatalog() {
        String intlBase = "https://www.workdeck.ai/api/account/ai/v1";
        AccountService intlAccount = mock(AccountService.class);
        when(intlAccount.domesticAiPlatform()).thenReturn(false);
        when(intlAccount.platformAiBaseUrl()).thenReturn(intlBase);
        Map<String, Object> circleGatewayBody = Map.of(
                "provider", "bailian",
                "apiKey", "awdai_circle_partner",
                "baseUrl", intlBase,
                "defaultModel", "deepseek/deepseek-chat");
        PlatformAiKeyService.Resolved resolved = PlatformAiKeyService.parseConnection(circleGatewayBody, intlAccount);
        assertTrue(resolved.bailian());
        assertEquals(intlBase, resolved.baseUrl());

        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(resolved);
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, (method, url, key, body) ->
                new AccountTransport.Reply(200, "{\"currency\":\"USD\",\"marginMultiplier\":1.0,\"defaultModel\":\"deepseek/deepseek-chat\",\"models\":[{\"id\":\"deepseek/deepseek-chat\",\"name\":\"DeepSeek V3\",\"vendor\":\"DeepSeek\",\"supportsTools\":true,\"supportsVision\":false,\"contextLength\":64000,\"inputPricePerMillion\":0.27,\"outputPricePerMillion\":1.10,\"tiered\":false}]}"),
                "https://openrouter.ai/api/v1");
        PlatformModelCatalog.Catalog current = catalog.current();
        assertEquals("USD", current.currency());
        assertEquals(1.0, current.marginMultiplier());
        assertEquals("deepseek/deepseek-chat", current.defaultModel());
    }
}
