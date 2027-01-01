// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.account.AccountService;
import com.checkba.service.telemetry.InstallIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Q24：本轮费用查询只走国内站平台通道，凭据与标记不出后端；失败一律 available:false。 */
class TurnCostServiceTest {

    private HttpServer server;
    private final List<String> seen = new CopyOnWriteArrayList<>();

    /** Turn state is kept per tag for the whole process, so a tag must not be shared with another test. */
    private static String newTag() { return java.util.UUID.randomUUID().toString().replace("-", ""); }

    private final TurnGenerations.Listener listenerBefore = TurnGenerations.listener;   // of a cached Spring context

    @AfterEach
    void stop() { if (server != null) server.stop(0); }

    @AfterEach
    void restoreListener() { TurnGenerations.listener = listenerBefore; }

    private String start(int status, String body) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/account/ai/turn-cost", ex -> {
            seen.add(ex.getRequestURI().getQuery() + " " + ex.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai/v1";
    }

    private TurnCostService service(String base, PlatformAiKeyService.Resolved resolved, Path dir) {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.resolveFor(7L)).thenReturn(resolved);
        AccountService account = mock(AccountService.class);
        when(account.platformAiBaseUrl()).thenReturn(base);
        return new TurnCostService(channel, account, new InstallIdentityService(dir.toString()), new ObjectMapper());
    }

    private static PlatformAiKeyService.Resolved bailian() {
        return new PlatformAiKeyService.Resolved("awdai_synthetic", "fp", null, "bailian", "x", "m");
    }

    @Test
    void returnsTheSiteAmountForThisTurn(@TempDir Path dir) throws Exception {
        String base = start(200, "{\"code\":0,\"data\":{\"cents\":170,\"currency\":\"CNY\",\"calls\":3,\"pending\":0,"
                + "\"subscriptionCents\":0,\"walletCents\":170,\"bqtCents\":0}}");
        Map<String, Object> out = service(base, bailian(), dir).turnCost(7L, "conv-1", "0b6c2f1e-1111-4222-8333-944455556666");
        assertEquals(true, out.get("available"));
        assertEquals(170L, out.get("cents"));
        assertEquals("CNY", out.get("currency"));
        assertEquals(0, out.get("pending"));
        String expectedTag = new InstallIdentityService(dir.toString()).turnTag("conv-1", "0b6c2f1e-1111-4222-8333-944455556666");
        assertEquals(List.of("tag=" + expectedTag + " Bearer awdai_synthetic"), seen);
        assertFalse(out.toString().contains(expectedTag), "the tag never reaches the renderer");
        assertEquals(false, out.get("excludesPresentation"));
        PlatformTurnScope.beginWork(expectedTag);      // the turn's memory summary is still running
        assertEquals(1, service(base, bailian(), dir).turnCost(7L, "conv-1", "0b6c2f1e-1111-4222-8333-944455556666").get("pending"));
        PlatformTurnScope.endWork(expectedTag);
        PlatformTurnScope.run(expectedTag, PlatformTurnScope::markUntaggedSpend);
        assertEquals(true, service(base, bailian(), dir).turnCost(7L, "conv-1", "0b6c2f1e-1111-4222-8333-944455556666").get("excludesPresentation"));
    }

    @Test
    void unavailableOffThePlatformChannelOrOnFailure(@TempDir Path dir) throws Exception {
        String base = start(404, "{\"code\":1}");
        String run = "0b6c2f1e-1111-4222-8333-944455556666";
        assertEquals(false, service(base, bailian(), dir).turnCost(7L, "conv-1", run).get("available"));
        PlatformAiKeyService.Resolved intl = new PlatformAiKeyService.Resolved("sk-or-synthetic", "fp", null);
        assertEquals(false, service(base, intl, dir).turnCost(7L, "conv-1", run).get("available"), "intl turn with no generations recorded");
        assertEquals(false, service(base, null, dir).turnCost(7L, "conv-1", run).get("available"));
        assertEquals(false, service(base, bailian(), dir).turnCost(7L, "conv-1", "../etc").get("available"));
        assertEquals(1, seen.size(), "only the platform-channel lookup reached the site");
    }

    /** Q24 rev 3: the intl footer never shows OpenRouter's total_cost (provider price, no margin); D36 wires the site's charge. */
    @Test
    void internationalTurnNeverShowsTheProviderPrice(@TempDir Path dir) throws Exception {
        String run = "1b6c2f1e-1111-4222-8333-944455556666";
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-intl", run);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/v1/generation", ex -> {
            seen.add(ex.getRequestURI().getQuery());
            byte[] bytes = "{\"data\":{\"id\":\"gen-a\",\"total_cost\":0.0012}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        PlatformAiKeyService.Resolved intl = new PlatformAiKeyService.Resolved("sk-or-synthetic", "fp", null);
        TurnGenerations.record(tag, "gen-a");
        Map<String, Object> out = service("http://unused/api/account/ai/v1", intl, dir).turnCost(7L, "conv-intl", run);
        assertEquals(false, out.get("available"), "every generation readable, still no provider price");
        assertTrue(seen.isEmpty(), "the provider is not asked for prices");
    }

    // ==================== D36: intl charged amount via the site (W21-post) ====================

    /** Fake site: POST /api/account/ai/v1/generations (status per call) + GET /api/account/ai/turn-cost (fixed body). */
    private String site(java.util.function.IntSupplier postStatus, String turnCostBody, List<String> posts) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/account/ai/v1/generations", ex -> {
            posts.add(ex.getRequestHeaders().getFirst("Authorization") + " " + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(postStatus.getAsInt(), -1);
            ex.close();
        });
        server.createContext("/api/account/ai/turn-cost", ex -> {
            seen.add(ex.getRequestURI().getQuery() + " " + ex.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = turnCostBody.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private TurnCostService intlService(String siteBase, Path dir) {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.resolveFor(7L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-synthetic", "fp", null));
        AccountService account = mock(AccountService.class);
        when(account.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(siteBase, "awdk_synthetic", "fp", 1));
        return new TurnCostService(channel, account, new InstallIdentityService(dir.toString()), new ObjectMapper());
    }

    private static final String RUN = "2c7d3f2a-2222-4333-8444-a55566667777";

    @Test
    void intlReportsIdsInBatchesWithTheAccountKeyThenShowsTheSiteCharge(@TempDir Path dir) throws Exception {
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-d36", RUN);
        for (int i = 0; i < 60; i++) TurnGenerations.record(tag, "gen-d36-" + i);
        List<String> posts = new CopyOnWriteArrayList<>();
        String base = site(() -> 202, "{\"code\":0,\"data\":{\"micros\":4250,\"cents\":0,\"currency\":\"USD\",\"calls\":60,\"pending\":0,\"rejected\":0}}", posts);
        TurnCostService svc = intlService(base, dir);
        Map<String, Object> out = svc.turnCost(7L, "conv-d36", RUN);
        assertEquals(true, out.get("available"));
        assertEquals(4250L, out.get("micros"), "the site's charged micros, not a provider price");
        assertEquals(0, out.get("pending"));
        assertEquals(2, posts.size(), "60 ids → batches of 50 + 10");
        assertTrue(posts.stream().allMatch(p -> p.startsWith("Bearer awdk_synthetic ") && p.contains("\"turnTag\":\"" + tag + "\"")));
        assertTrue(seen.stream().allMatch(x -> x.equals("tag=" + tag + " Bearer awdk_synthetic")));
        svc.turnCost(7L, "conv-d36", RUN);
        assertEquals(2, posts.size(), "accepted ids are not re-posted on the next poll");
    }

    @Test
    void intlFlagOffRejectedOrMismatchedCountsNeverShowAFigure(@TempDir Path dir) throws Exception {
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-d36b", RUN);
        TurnGenerations.record(tag, "gen-b1");
        TurnGenerations.record(tag, "gen-b2");
        List<String> posts = new CopyOnWriteArrayList<>();
        assertEquals(false, intlService(site(() -> 404, "{}", posts), dir).turnCost(7L, "conv-d36b", RUN).get("available"), "404 = settlement off");
        stop();
        assertEquals(false, intlService(site(() -> 202, "{\"code\":0,\"data\":{\"micros\":100,\"currency\":\"USD\",\"calls\":2,\"pending\":0,\"rejected\":1}}", posts), dir)
                .turnCost(7L, "conv-d36b", RUN).get("available"), "a rejected id → no figure");
        stop();
        Map<String, Object> fewer = intlService(site(() -> 202, "{\"code\":0,\"data\":{\"micros\":100,\"currency\":\"USD\",\"calls\":1,\"pending\":0,\"rejected\":0}}", posts), dir)
                .turnCost(7L, "conv-d36b", RUN);
        assertEquals(1, fewer.get("pending"), "the site has fewer calls than we hold → still settling");
    }

    @Test
    void intlBusySiteKeepsSettlingAndRetriesOnTheNextPoll(@TempDir Path dir) throws Exception {
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-d36c", RUN);
        TurnGenerations.record(tag, "gen-c1");
        List<String> posts = new CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        String base = site(() -> n.getAndIncrement() == 0 ? 429 : 202,
                "{\"code\":0,\"data\":{\"micros\":900,\"currency\":\"USD\",\"calls\":1,\"pending\":0,\"rejected\":0}}", posts);
        TurnCostService svc = intlService(base, dir);
        Map<String, Object> first = svc.turnCost(7L, "conv-d36c", RUN);
        assertEquals(true, first.get("available"));
        assertEquals(1, first.get("pending"));
        assertEquals(900L, svc.turnCost(7L, "conv-d36c", RUN).get("micros"));
        assertEquals(2, posts.size());
    }

    @Test
    void intlTurnWithAnIdlessCallIsNotReported(@TempDir Path dir) throws Exception {
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-d36d", RUN);
        TurnGenerations.record(tag, "gen-d1");
        PlatformTurnScope.run(tag, () -> TurnGenerations.nonStreamed("sk-or-synthetic").onResponse(
                new dev.langchain4j.model.chat.listener.ChatModelResponseContext(
                        new dev.langchain4j.model.chat.listener.ChatModelResponse(null, "m", null, null, null),
                        new dev.langchain4j.model.chat.listener.ChatModelRequest("m", null, null, null, java.util.List.of(), null),
                        Map.of())));
        List<String> posts = new CopyOnWriteArrayList<>();
        assertEquals(false, intlService(site(() -> 202, "{}", posts), dir).turnCost(7L, "conv-d36d", RUN).get("available"));
        assertTrue(posts.isEmpty(), "an incomplete turn reports nothing (no partial report)");
    }

    // ==================== dev-board#2632: Recent Usage ====================

    @Test
    void aCompleteAnswerIsKeptForRecentUsageAndAnUnfinishedOneIsNot(@TempDir Path dir) throws Exception {
        String tag = new InstallIdentityService(dir.toString()).turnTag("conv-1", RUN);
        var kept = org.mockito.ArgumentCaptor.forClass(com.checkba.model.entity.PlatformTurnCharge.class);
        var store = mock(com.checkba.repository.PlatformTurnChargeRepository.class);
        TurnCostService svc = service(start(200, "{\"code\":0,\"data\":{\"cents\":17,\"currency\":\"CNY\",\"calls\":3,\"pending\":0,"
                + "\"subscriptionCents\":17,\"walletCents\":0,\"bqtCents\":0}}"), bailian(), dir);
        svc.setCharges(store);
        svc.turnCost(7L, "conv-1", RUN);
        verify(store).save(kept.capture());
        assertEquals(tag, kept.getValue().getTurnTag());
        assertEquals(170_000L, kept.getValue().getMicros());
        assertEquals(170_000L, kept.getValue().getNonWalletMicros());
        assertEquals("subscription", kept.getValue().getPaidBy());
        assertEquals(3, kept.getValue().getCalls());
        stop();

        reset(store);
        svc = service(start(200, "{\"code\":0,\"data\":{\"cents\":0,\"currency\":\"CNY\",\"calls\":0,\"pending\":0}}"), bailian(), dir);
        svc.setCharges(store);
        svc.readTurnCharge(7L, tag);
        verify(store, never()).save(any());
    }

    private static com.checkba.model.entity.PlatformTurnCharge kept(String tag, java.time.LocalDateTime checkedAt, boolean partial) {
        var c = new com.checkba.model.entity.PlatformTurnCharge();
        c.setTurnTag(tag);
        c.setMicros(100L);
        c.setNonWalletMicros(0L);
        c.setCurrency("CNY");
        c.setCalls(2);
        c.setPartial(partial);
        c.setSettled(true);
        c.setCheckedAt(checkedAt);
        return c;
    }

    @Test
    void aKeptChargeIsNoLongerFinalWhenTheTurnHasUnfinishedCallsButStaysWithoutAnAnswer(@TempDir Path dir) throws Exception {
        String tag = newTag();
        var before = kept(tag, java.time.LocalDateTime.now().minusMinutes(5), true);
        var store = mock(com.checkba.repository.PlatformTurnChargeRepository.class);
        when(store.findById(tag)).thenReturn(java.util.Optional.of(before));
        TurnCostService svc = service(start(500, "{}"), bailian(), dir);
        svc.setCharges(store);
        svc.readTurnCharge(7L, tag);
        verify(store, never()).save(any());
        stop();
        svc = service(start(200, "{\"code\":0,\"data\":{\"cents\":20,\"currency\":\"CNY\",\"calls\":2,\"pending\":1}}"), bailian(), dir);
        svc.setCharges(store);
        svc.readTurnCharge(7L, tag);
        verify(store).save(argThat(c -> !c.getSettled() && c.getPartial() && c.getCheckedAt().isAfter(before.getCheckedAt())));
    }

    @Test
    void anOlderCompleteAnswerThatArrivesAfterAnUnfinishedOneIsIgnored(@TempDir Path dir) throws Exception {
        String tag = newTag();
        var kept = new java.util.concurrent.ConcurrentHashMap<String, com.checkba.model.entity.PlatformTurnCharge>();
        var store = mock(com.checkba.repository.PlatformTurnChargeRepository.class);
        when(store.findById(tag)).thenAnswer(inv -> java.util.Optional.ofNullable(kept.get(tag)));
        when(store.save(any())).thenAnswer(inv -> { kept.put(tag, inv.getArgument(0)); return inv.getArgument(0); });
        var firstIsIn = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var n = new java.util.concurrent.atomic.AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/api/account/ai/turn-cost", ex -> {
            boolean first = n.getAndIncrement() == 0;
            if (first) {
                firstIsIn.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            byte[] bytes = ("{\"code\":0,\"data\":{\"cents\":20,\"currency\":\"CNY\",\"calls\":2,\"pending\":" + (first ? 0 : 1) + "}}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        TurnCostService svc = service("http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai/v1", bailian(), dir);
        svc.setCharges(store);
        var older = java.util.concurrent.CompletableFuture.runAsync(() -> svc.readTurnCharge(7L, tag));
        assertTrue(firstIsIn.await(5, java.util.concurrent.TimeUnit.SECONDS));
        svc.readTurnCharge(7L, tag);
        release.countDown();
        older.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(kept.get(tag).getSettled());
    }

    @Test
    void anOlderAnswerDoesNotReplaceANewerOneAndTheNoPresentationNoteSurvivesARestart(@TempDir Path dir) throws Exception {
        String tag = newTag();
        var store = mock(com.checkba.repository.PlatformTurnChargeRepository.class);
        TurnCostService svc = service(start(200, "{\"code\":0,\"data\":{\"cents\":20,\"currency\":\"CNY\",\"calls\":2,\"pending\":0}}"), bailian(), dir);
        svc.setCharges(store);
        when(store.findById(tag)).thenReturn(java.util.Optional.of(kept(tag, java.time.LocalDateTime.now().plusMinutes(1), false)));
        svc.readTurnCharge(7L, tag);
        verify(store, never()).save(any());

        when(store.findById(tag)).thenReturn(java.util.Optional.of(kept(tag, java.time.LocalDateTime.now().minusMinutes(1), true)));
        svc.readTurnCharge(7L, tag);
        verify(store).save(argThat(c -> c.getPartial() && c.getMicros() == 200_000L));
    }

    /** A store that keeps what is saved, like the table. */
    private static com.checkba.repository.PlatformTurnChargeRepository table(Map<String, com.checkba.model.entity.PlatformTurnCharge> rows) {
        var store = mock(com.checkba.repository.PlatformTurnChargeRepository.class);
        when(store.findById(any())).thenAnswer(inv -> java.util.Optional.ofNullable(rows.get((String) inv.getArgument(0))));
        when(store.save(any())).thenAnswer(inv -> {
            com.checkba.model.entity.PlatformTurnCharge c = inv.getArgument(0);
            rows.put(c.getTurnTag(), c);
            return c;
        });
        return store;
    }

    private static void waitFor(java.util.function.BooleanSupplier done) throws Exception {
        for (int i = 0; i < 300 && !done.getAsBoolean(); i++) Thread.sleep(10);
        assertTrue(done.getAsBoolean());
    }

    private TurnCostService reportingService(String siteBase, Path dir, java.util.concurrent.atomic.AtomicBoolean sameAccount,
                                             Map<String, com.checkba.model.entity.PlatformTurnCharge> rows) {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.resolveFor(7L)).thenReturn(new PlatformAiKeyService.Resolved("sk-or-synthetic", "fp", null));
        AccountService account = mock(AccountService.class);
        var conn = new AccountService.ConnectionSnapshot(siteBase, "awdk_synthetic", "fp", 1);
        when(account.connectionSnapshot()).thenReturn(conn);
        when(account.isCurrentConnection(conn)).thenAnswer(inv -> sameAccount.get());
        when(account.billingAccountOrNull()).thenReturn("intl:a");
        TurnCostService svc = new TurnCostService(channel, account, new InstallIdentityService(dir.toString()), new ObjectMapper());
        svc.setCharges(table(rows));
        svc.setReportDelaysForTest(20, 20, 20);
        svc.setReadDelaysForTest(100, 100);
        svc.startReporting();
        TurnGenerations.keyObtained("sk-or-synthetic", "fp");
        return svc;
    }

    @Test
    void everyPlatformCallIsReportedWithoutAFooterAndIsStillPricedAfterARestart(@TempDir Path dir) throws Exception {
        String tag = newTag();
        List<String> posts = new CopyOnWriteArrayList<>();
        var rows = new java.util.concurrent.ConcurrentHashMap<String, com.checkba.model.entity.PlatformTurnCharge>();
        var busyOnce = new java.util.concurrent.atomic.AtomicInteger();
        String base = site(() -> busyOnce.getAndIncrement() == 0 ? 429 : 202,
                "{\"code\":0,\"data\":{\"micros\":900,\"currency\":\"USD\",\"calls\":2,\"pending\":0,\"rejected\":0}}", posts);
        var same = new java.util.concurrent.atomic.AtomicBoolean(true);
        TurnCostService svc = reportingService(base, dir, same, rows);
        try {
            TurnGenerations.platformCall(tag, "gen-r1", TurnGenerations.payerNow("sk-or-synthetic"));
            TurnGenerations.platformCall(tag, "gen-r2", TurnGenerations.payerNow("sk-or-synthetic"));
            TurnGenerations.platformCall(tag, "gen-r2", TurnGenerations.payerNow("sk-or-synthetic"));   // the same call again is not a third one
            waitFor(() -> posts.size() >= 2 && rows.containsKey(tag) && rows.get(tag).getKnownCalls() == 2);
            assertTrue(posts.get(posts.size() - 1).contains(tag));
            waitFor(() -> rows.get(tag).getSettled());     // read by itself, nobody opened Settings
            assertEquals(900L, rows.get(tag).getMicros());
            assertEquals(2, rows.get(tag).getKnownCalls());
        } finally {
            svc.stopReporting();
        }
        // restart: another tag stands for "no ids in memory", with the stored number of calls
        String restarted = newTag();
        var kept = rows.get(tag);
        kept.setTurnTag(restarted);
        kept.setSettled(false);
        rows.put(restarted, kept);
        TurnCostService after = reportingService(base, dir, same, rows);
        after.readTurnCharge(7L, restarted);
        assertTrue(rows.get(restarted).getSettled());
        assertEquals(900L, rows.get(restarted).getMicros());
        rows.get(restarted).setKnownCalls(3);              // one call never reached the website
        after.readTurnCharge(7L, restarted);
        assertFalse(rows.get(restarted).getSettled());
        assertEquals(3, rows.get(restarted).getKnownCalls());
        after.stopReporting();
    }

    @Test
    void callsOfOneAccountAreNeverReportedToAnother(@TempDir Path dir) throws Exception {
        String tag = newTag();
        List<String> posts = new CopyOnWriteArrayList<>();
        var rows = new java.util.concurrent.ConcurrentHashMap<String, com.checkba.model.entity.PlatformTurnCharge>();
        var same = new java.util.concurrent.atomic.AtomicBoolean(true);
        TurnCostService svc = reportingService(site(() -> 202, "{}", posts), dir, same, rows);
        try {
            svc.setReportDelaysForTest(150);
            TurnGenerations.platformCall(tag, "gen-x1", TurnGenerations.payerNow("sk-or-synthetic"));
            waitFor(() -> rows.containsKey(tag));
            same.set(false);                               // signed in to another account before the report went out
            Thread.sleep(300);
            svc.readTurnCharge(7L, tag);
            assertTrue(posts.isEmpty());
            assertTrue(seen.isEmpty());
        } finally {
            svc.stopReporting();
        }
    }

    @Test
    void aCallSentWithTheOldAccountsKeyAfterASwitchIsNotReported(@TempDir Path dir) throws Exception {
        String tag = newTag();
        List<String> posts = new CopyOnWriteArrayList<>();
        var rows = new java.util.concurrent.ConcurrentHashMap<String, com.checkba.model.entity.PlatformTurnCharge>();
        AccountService account = mock(AccountService.class);
        String base = site(() -> 202, "{}", posts);
        var a = new AccountService.ConnectionSnapshot(base, "awdk_a", "fa", 1);
        var b = new AccountService.ConnectionSnapshot(base, "awdk_b", "fb", 2);
        when(account.connectionSnapshot()).thenReturn(a);
        when(account.billingAccountOrNull()).thenReturn("intl:a");
        when(account.isCurrentConnection(b)).thenReturn(true);
        TurnCostService svc = new TurnCostService(mock(PlatformAiChannel.class), account, new InstallIdentityService(dir.toString()), new ObjectMapper());
        svc.setCharges(table(rows));
        svc.setReportDelaysForTest(10);
        svc.startReporting();
        try {
            assertNull(TurnGenerations.payerNow("sk-or-key-of-a"), "unknown owner");
            TurnGenerations.keyObtained("sk-or-key-of-a", "fa");
            when(account.connectionSnapshot()).thenReturn(b);
            when(account.billingAccountOrNull()).thenReturn("intl:b");
            assertNull(TurnGenerations.payerNow("sk-or-key-of-a"), "obtained for a, first used after the switch");
            TurnGenerations.platformCall(tag, "gen-old", null);
            waitFor(() -> rows.containsKey(tag));
            assertNull(rows.get(tag).getBilledTo());
            TurnGenerations.platformCall(newTag(), "gen-old2", a);   // sent before the switch
            Thread.sleep(200);
            assertTrue(posts.isEmpty());
            assertEquals(List.of(), TurnGenerations.idsFor(tag));
        } finally {
            svc.stopReporting();
        }
    }

    /** dev-board#3198: the website keeps one row per id, so the second report must carry exactly the same ids. */
    @Test
    void aReportWhoseAnswerWasLostIsSentAgainWithTheSameIds(@TempDir Path dir) throws Exception {
        String tag = newTag();
        List<String> posts = new CopyOnWriteArrayList<>();
        var rows = new java.util.concurrent.ConcurrentHashMap<String, com.checkba.model.entity.PlatformTurnCharge>();
        var n = new java.util.concurrent.atomic.AtomicInteger();
        String base = site(() -> n.getAndIncrement() == 0 ? 502 : 202,
                "{\"code\":0,\"data\":{\"micros\":900,\"currency\":\"USD\",\"calls\":1,\"pending\":0,\"rejected\":0}}", posts);
        TurnCostService svc = reportingService(base, dir, new java.util.concurrent.atomic.AtomicBoolean(true), rows);
        try {
            TurnGenerations.platformCall(tag, "gen-lost", TurnGenerations.payerNow("sk-or-synthetic"));
            waitFor(() -> posts.size() >= 2);
            Thread.sleep(200);
            assertEquals(2, posts.size());
            assertTrue(posts.get(0).contains("gen-lost"));
            assertEquals(posts.get(0), posts.get(1));
        } finally {
            svc.stopReporting();
        }
    }
}
