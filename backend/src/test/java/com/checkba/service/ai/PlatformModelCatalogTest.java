// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountTransport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 问题记录 8：登录后首问报「模型目录暂时不可用」——首拉失败要重试、换 key、兜底旧快照。 */
class PlatformModelCatalogTest {
    private static final String BASE = "https://openrouter.ai/api/v1";
    private static final String OK = "{\"data\":[{\"id\":\"deepseek/deepseek-v4-pro\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000003\",\"completion\":\"0.000015\"}}]}";

    private PlatformAiChannel channel;
    private final Deque<AccountTransport.Reply> replies = new ArrayDeque<>();
    private final List<String> calls = new ArrayList<>();
    private PlatformModelCatalog catalog;
    private long now = 1_000_000L;

    @BeforeEach
    void setUp() {
        channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null));
        AccountTransport transport = (method, url, key, body) -> {
            calls.add(key);
            return replies.isEmpty() ? new AccountTransport.Reply(200, OK) : replies.poll();
        };
        catalog = new PlatformModelCatalog(channel, transport, BASE);
        catalog.retryDelayMs = 0;
        catalog.clock = () -> now;
    }

    private static String listed(String id, String prompt, String completion) {
        return "{\"id\":\"" + id + "\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},"
                + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"" + prompt + "\",\"completion\":\"" + completion + "\"}}";
    }

    @Test
    void noPriceInThePlatformTableIsAboveTheCapItsRequestsCarry() {
        OpenRouterStandardPrices caps = new OpenRouterStandardPrices(
                (method, url, key, body) -> { throw new AssertionError("no request for prices"); }, BASE,
                com.checkba.config.PlatformIntlProperties.defaults());
        for (String id : IntlPlatformPrices.models()) {
            OpenRouterStandardPrices.Price cap = caps.of(id);
            assertNotNull(cap, id);
            assertTrue(IntlPlatformPrices.tier(id, 0).inputPricePerM() <= cap.prompt(), id);
            assertTrue(IntlPlatformPrices.tier(id, 0).outputPricePerM() <= cap.completion(), id);
        }
        assertEquals(1.25, IntlPlatformPrices.tier("x-ai/grok-4.3", 199_999).inputPricePerM());
        assertEquals(2.5, IntlPlatformPrices.tier("x-ai/grok-4.3", 200_000).inputPricePerM());
        assertNull(IntlPlatformPrices.tier("qwen/qwen3.7-flash", 0));
        assertNull(IntlPlatformPrices.tier(null, 0));
    }

    @Test
    void internationalPricesAreThoseOfTheApprovedHostsNotTheListPrice() {
        // OpenRouter's own prices on 2026-12-26; grok and the last two are made up
        replies.add(new AccountTransport.Reply(200, "{\"data\":[" + String.join(",",
                listed("moonshotai/kimi-k3", "0.000000192", "0.0000159"),
                listed("deepseek/deepseek-v4-pro", "0.00000089", "0.0000015069"),
                listed("x-ai/grok-4.3", "0.0000001", "0.0000002"),
                listed("deepseek/deepseek-v4-flash", "0.00000007", "0.00000014"),
                listed("z-ai/glm-5.2", "0.00000062", "0.00000242"),
                listed("moonshotai/kimi-k3.1-pro", "0.0000003", "0.000008"),
                listed("maker/unverified", "0.0000005", "0.000001"),
                listed("maker/unverified:free", "0", "0")) + "]}"));
        java.util.Map<String, List<Double>> known = new java.util.LinkedHashMap<>();
        java.util.Map<String, List<Double>> listPrice = new java.util.LinkedHashMap<>();
        for (PlatformModelCatalog.Model m : catalog.current().models()) {
            (m.priceKnown() ? known : listPrice).put(m.id(), List.of(m.inputPricePerMillion(), m.outputPricePerMillion()));
        }
        assertEquals(java.util.Map.of(
                "moonshotai/kimi-k3", List.of(3.3, 16.5), "deepseek/deepseek-v4-pro", List.of(1.91, 3.83),
                "x-ai/grok-4.3", List.of(1.25, 2.5), "deepseek/deepseek-v4-flash", List.of(0.21, 0.56)), known);
        assertEquals(java.util.Map.of(
                "z-ai/glm-5.2", List.of(0.62, 2.42), "moonshotai/kimi-k3.1-pro", List.of(0.3, 8.0),
                "maker/unverified", List.of(0.5, 1.0), "maker/unverified:free", List.of(0.0, 0.0)), listPrice,
                "no approved hosts: the list price, never presented as verified");
    }

    @Test
    void onlyAModelWithApprovedHostsHasAVerifiedPrice() {
        var approved = answering(com.checkba.config.PlatformIntlProperties.defaults());
        assertEquals(approved, IntlPlatformPrices.models());
        List<String> ids = new ArrayList<>(approved);
        for (AllowedModels m : AllowedModels.values()) if (!ids.contains(m.getModelId())) ids.add(m.getModelId());
        replies.add(new AccountTransport.Reply(200, "{\"data\":[" + String.join(",",
                ids.stream().map(id -> listed(id, "0.0000001", "0.0000002")).toList()) + "]}"));
        List<PlatformModelCatalog.Model> models = catalog.current().models();
        assertTrue(models.size() > approved.size());
        for (PlatformModelCatalog.Model m : models) assertEquals(approved.contains(m.id()), m.priceKnown(), m.id());
    }

    /**
     * The shown price is what the dearest approved host asks, for input and output each: a charge is never above it.
     * A dearer endpoint is left out only while the limit our requests carry shuts it out for good: without that limit
     * (dev-board#2831) this fails, because Kimi K3 would be shown below what it can cost. The hosts are those of
     * application.yml, and each must have a price in the shipped list: one without cannot be compared.
     */
    @Test
    void noApprovedHostIsDearerThanTheShownPrice() throws Exception {
        var intl = OpenRouterStandardPriceTest.bind(java.util.Map.of());
        com.fasterxml.jackson.databind.JsonNode list;
        try (var in = getClass().getClassLoader().getResourceAsStream(OpenRouterStandardPrices.BUNDLED)) {
            list = new com.fasterxml.jackson.databind.ObjectMapper().readTree(in).path("data");
        }
        OpenRouterStandardPrices limits = new OpenRouterStandardPrices(
                (method, url, key, body) -> { throw new AssertionError("no request for prices"); }, BASE, intl);
        String overPrice = "{\"error\":{\"metadata\":{\"failed_routing_step\":\"Filter by max price\"}}}";
        List<String> aboveTheLimit = new ArrayList<>();
        for (String model : answering(intl)) {
            OpenRouterStandardPrices.Price limit = limits.of(model);
            boolean kept = !OpenRouterStandardPrices.mayResend(model, limit, 404, overPrice);   // else it is dropped after a refusal
            double input = 0, output = 0;
            var unpriced = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            unpriced.addAll(intl.only(model));
            for (var row : list) {
                String host = row.path("provider_name").asText(), tier = row.path("service_tier").asText("");
                if (!model.equals(row.path("model_id").asText()) || tier.equals("priority") || tier.equals("ultrafast")
                        || intl.only(model).stream().noneMatch(host::equalsIgnoreCase)
                        || intl.ignore().stream().anyMatch(host::equalsIgnoreCase)) continue;
                unpriced.remove(host);
                double in = perMillion(row.path("pricing").path("prompt")), out = perMillion(row.path("pricing").path("completion"));
                if (kept && (in > limit.prompt() || out > limit.completion())) {
                    aboveTheLimit.add(host + " " + in + " / " + out);
                    continue;
                }
                input = Math.max(input, in);
                output = Math.max(output, out);
            }
            assertEquals(java.util.Set.of(), unpriced, model + ": approved hosts without a price in the shipped list");
            AllowedModels.PriceTier shown = IntlPlatformPrices.tier(model, 0);
            assertNotNull(shown, model);
            assertEquals(input, shown.inputPricePerM(), 1e-9, model + " input");
            assertEquals(output, shown.outputPricePerM(), 1e-9, model + " output");
        }
        assertEquals(List.of("Fireworks 4.5 / 22.5", "Together 3.75 / 18.75"), aboveTheLimit);
    }

    /** The models with approved hosts that answer in a chat; the picture and the decision model are never offered there. */
    private static java.util.Set<String> answering(com.checkba.config.PlatformIntlProperties intl) {
        var models = new java.util.HashSet<>(intl.getOnlyProviders().keySet());
        models.removeAll(java.util.Set.of(intl.getPptImageModel(), DecisionAssistService.MODEL));
        return models;
    }

    private static double perMillion(com.fasterxml.jackson.databind.JsonNode perToken) {
        return new java.math.BigDecimal(perToken.asText()).movePointRight(6).doubleValue();
    }

    @Test
    void anUnusableListPriceDropsOnlyAModelWithoutApprovedHosts() {
        replies.add(new AccountTransport.Reply(200, "{\"data\":[" + String.join(",",
                listed("deepseek/deepseek-v4-pro", "-1", "-1"), listed("openrouter/auto", "-1", "-1"),
                listed("maker/broken", "", "0.000001")) + "]}"));
        List<PlatformModelCatalog.Model> models = catalog.current().models();
        assertEquals(List.of("deepseek/deepseek-v4-pro"), models.stream().map(PlatformModelCatalog.Model::id).toList());
        assertEquals(1.91, models.get(0).inputPricePerMillion());
    }

    @Test
    void transientFailureIsRetriedOnce() {
        replies.add(new AccountTransport.Reply(AccountTransport.Reply.NETWORK_FAILURE, null));
        assertEquals("deepseek/deepseek-v4-pro", catalog.current().defaultModel());
        assertEquals(2, calls.size());
    }

    @Test
    void persistentFailureGivesUpAfterOneRetry() {
        replies.add(new AccountTransport.Reply(502, "bad gateway"));
        replies.add(new AccountTransport.Reply(503, "unavailable"));
        assertThrows(AccountException.class, catalog::current);
        assertEquals(2, calls.size());
    }

    @Test
    void rejectedKeyIsReportedAndCatalogueRefetchedWithFreshKey() {
        replies.add(new AccountTransport.Reply(401, "{\"error\":\"invalid key\"}"));
        when(channel.connection()).thenReturn(
                new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null),
                new PlatformAiKeyService.Resolved("sk-or-b", "fp-b", null));
        assertEquals("deepseek/deepseek-v4-pro", catalog.current().defaultModel());
        verify(channel).onKeyRejected(any(), eq("fp-a"));
        assertEquals(List.of("sk-or-a", "sk-or-b"), calls);
    }

    @Test
    void expiredSnapshotIsServedWhenRefreshFails() {
        PlatformModelCatalog.Catalog first = catalog.current();
        now += 120_000;
        replies.add(new AccountTransport.Reply(500, "boom"));
        replies.add(new AccountTransport.Reply(500, "boom"));
        assertSame(first, catalog.current());
        assertEquals(3, calls.size());
    }
    @Test
    void failedRefreshHasCooldownAcrossTheRemainingBatchThenRecovers() {
        PlatformModelCatalog.Catalog first = catalog.current();
        now += 60_001;
        replies.add(new AccountTransport.Reply(503, "unavailable"));
        replies.add(new AccountTransport.Reply(503, "unavailable"));
        for (int file = 0; file < 500; file++) assertSame(first, catalog.current());
        assertEquals(3, calls.size());
        now += 30_001;
        assertNotSame(first, catalog.current());
        assertEquals(4, calls.size());
    }

    @Test
    void malformedRefreshAlsoUsesCooldown() {
        PlatformModelCatalog.Catalog first = catalog.current();
        now += 60_001;
        replies.add(new AccountTransport.Reply(200, "{}"));
        assertSame(first, catalog.current());
        assertSame(first, catalog.current());
        assertEquals(2, calls.size());
    }

    @Test
    void refreshedCredentialDoesNotReuseThePreviousCredentialsSnapshot() {
        catalog.current(); now += 60_001;
        when(channel.connection()).thenReturn(
                new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null),
                new PlatformAiKeyService.Resolved("sk-or-b", "fp-b", null));
        replies.add(new AccountTransport.Reply(401, "rejected"));
        replies.add(new AccountTransport.Reply(503, "unavailable"));
        replies.add(new AccountTransport.Reply(503, "unavailable"));
        assertThrows(AccountException.class, catalog::current);
    }

    /** dev-board#1951：国际站官网不下发默认模型时，不能落到 OpenRouter 排在最前的随便哪个模型。 */
    @Test
    void internationalCatalogueWithoutServerDefaultPrefersDeepSeekV4Pro() {
        String row = "{\"id\":\"%s\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},"
                + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.00001\"}}";
        String listing = "{\"data\":[" + String.format(row, "stealth/tinsel-alpha") + "," + String.format(row, "deepseek/deepseek-v4-flash")
                + "," + String.format(row, "anthropic/claude-sonnet-5.5") + "," + String.format(row, "deepseek/deepseek-v4-pro") + "]}";
        replies.add(new AccountTransport.Reply(200, listing));
        // the intl account is restricted to open-weight models; the intl default is DeepSeek V4 Pro
        assertEquals("deepseek/deepseek-v4-pro", catalog.current().defaultModel());
        assertEquals("deepseek/deepseek-v4-pro", catalog.resolve("default"));
    }

    @Test
    void serverDefaultStillWinsOverTheInternationalFallback() {
        String row = "{\"id\":\"%s\",\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},"
                + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.00001\"}}";
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null, "openrouter", null, "deepseek/deepseek-v4-flash"));
        replies.add(new AccountTransport.Reply(200, "{\"data\":[" + String.format(row, "anthropic/claude-sonnet-5.5") + ","
                + String.format(row, "deepseek/deepseek-v4-flash") + "]}"));
        assertEquals("deepseek/deepseek-v4-flash", catalog.current().defaultModel());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedConcurrentRefreshCannotReplaceANewerSuccessfulSnapshot(boolean malformed) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        AccountTransport transport = (method, url, key, body) -> {
            int n = calls.incrementAndGet();
            if (n == 1) return new AccountTransport.Reply(200, OK);
            if (Thread.currentThread().getName().equals("catalog-old-refresh")) {
                entered.countDown();
                try { assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                return new AccountTransport.Reply(malformed ? 200 : 503, malformed ? "{}" : "unavailable");
            }
            return new AccountTransport.Reply(200, OK.replace("deepseek-v4-pro", "deepseek-v4-flash"));
        };
        var concurrent = new PlatformModelCatalog(channel, transport, BASE);
        concurrent.clock = () -> now; concurrent.retryDelayMs = 0;
        var old = concurrent.current(); now += 60_001;
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "catalog-old-refresh"));
        try {
            var failure = worker.submit(concurrent::current);
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var fresh = concurrent.current();
            assertNotSame(old, fresh);
            release.countDown();
            assertSame(old, failure.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertSame(fresh, concurrent.current());
            assertEquals(malformed ? 3 : 4, calls.get());
        } finally { release.countDown(); worker.shutdownNow(); }
    }

}
