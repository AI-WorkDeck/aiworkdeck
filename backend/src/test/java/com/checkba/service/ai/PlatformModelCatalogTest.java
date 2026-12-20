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
