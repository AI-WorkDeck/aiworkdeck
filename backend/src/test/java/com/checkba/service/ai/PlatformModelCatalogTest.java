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
        List<String> unknown = new ArrayList<>();
        for (PlatformModelCatalog.Model m : catalog.current().models()) {
            if (m.priceKnown()) known.put(m.id(), List.of(m.inputPricePerMillion(), m.outputPricePerMillion()));
            else unknown.add(m.id());
        }
        assertEquals(java.util.Map.of(
                "moonshotai/kimi-k3", List.of(3.0, 15.0), "deepseek/deepseek-v4-pro", List.of(1.3, 2.6),
                "x-ai/grok-4.3", List.of(1.25, 2.5), "deepseek/deepseek-v4-flash", List.of(0.09, 0.18),
                "z-ai/glm-5.2", List.of(1.4, 4.4), "moonshotai/kimi-k3.1-pro", List.of(2.0, 10.0)), known);
        assertEquals(List.of("maker/unverified", "maker/unverified:free"), unknown, "still offered, without a price");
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
