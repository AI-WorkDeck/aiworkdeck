// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.PlatformTurnCharge;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.PlatformTurnChargeRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.*;

/** Recent Usage, one line per turn (dev-board#2632): the website's charge, else a marked estimate, never pending for good. */
class RecentUsageServiceTest {

    /** Turn state is kept per tag for the whole process, so a tag must not be shared with another test class. */
    private static final String TAG = newTag();
    private static final Duration WAIT = Duration.ofSeconds(5);

    private final Map<String, PlatformTurnCharge> stored = new HashMap<>();
    private final TurnCostService turnCost = mock(TurnCostService.class);
    private final ModelPriceDisplayService prices = mock(ModelPriceDisplayService.class);
    private final PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
    private final com.checkba.service.account.AccountService account = mock(com.checkba.service.account.AccountService.class);
    private final LocalDateTime now = LocalDateTime.now();
    private RecentUsageService service;
    private PlatformTurnChargeRepository charges;

    private static String newTag() { return java.util.UUID.randomUUID().toString().replace("-", ""); }

    @BeforeEach
    void setUp() {
        charges = mock(PlatformTurnChargeRepository.class);
        when(charges.findAllById(anyIterable())).thenAnswer(inv -> {
            List<PlatformTurnCharge> out = new ArrayList<>();
            for (Object tag : (Iterable<?>) inv.getArgument(0)) if (stored.containsKey(tag)) out.add(stored.get(tag));
            return out;
        });
        when(account.billingAccountOrNull()).thenReturn("intl:a");
        rate("USD", 1);
        when(catalog.current()).thenReturn(list("USD"));
        service = new RecentUsageService(charges, turnCost, prices, catalog, account);
    }

    @AfterEach
    void stop() {
        service.shutdown();
    }

    /** Lets a background pool finish everything it was given, so that a count of its calls is final however late its threads ran. */
    private void finish(String pool) throws InterruptedException {
        ExecutorService threads = (ExecutorService) ReflectionTestUtils.getField(service, pool);
        threads.shutdown();
        assertTrue(threads.awaitTermination(10, TimeUnit.SECONDS));
    }

    private void rate(String currency, double exchange) {
        when(prices.currentRate()).thenReturn(
                new ModelPriceDisplayService.ChargedRate(currency, exchange, 1.2, "reported", "default", null));
    }

    private static PlatformModelCatalog.Catalog list(String currency) {
        return new PlatformModelCatalog.Catalog("p", currency, "m", 1.2,
                List.of(new PlatformModelCatalog.Model("m", "M", "v", 1000, 1000, true, false, 2, 10, false)));
    }

    private TokenUsage row(String tag, String model, String providerCost, Duration age) {
        TokenUsage u = new TokenUsage();
        u.setModel(model);
        u.setPromptTokens(1000);
        u.setCompletionTokens(100);
        u.setTotalTokens(1100);
        u.setCostSource("platform");
        u.setProviderCost(providerCost == null ? null : new BigDecimal(providerCost));
        u.setTurnTag(tag);
        u.setBilledTo("intl:a");
        u.setCreatedAt(now.minus(age));
        return u;
    }

    private PlatformTurnCharge charge(long micros, int calls, LocalDateTime checkedAt) {
        PlatformTurnCharge c = new PlatformTurnCharge();
        c.setTurnTag(TAG);
        c.setMicros(micros);
        c.setNonWalletMicros(0L);
        c.setCurrency("USD");
        c.setCalls(calls);
        c.setPartial(false);
        c.setSettled(true);
        c.setBilledTo("intl:a");
        c.setCheckedAt(checkedAt);
        return c;
    }

    @Test
    @DisplayName("Three calls of one turn are one line with the amount the website charged, helper calls included")
    void oneLinePerTurnWithTheWebsitesCharge() {
        stored.put(TAG, charge(3300, 5, now));
        var lines = service.lines(1L, List.of(row(TAG, "m", "0.0007", Duration.ofMinutes(9)),
                row(TAG, "m", "0.0007", Duration.ofMinutes(8)), row(TAG, "m", "0.0007", Duration.ofMinutes(7))), 50, WAIT);
        assertEquals(1, lines.size());
        assertEquals("charged", lines.get(0).state());
        assertEquals(3300, lines.get(0).micros());
        assertEquals(3300, lines.get(0).totalTokens());
        verifyNoInteractions(turnCost);
    }

    @Test
    @DisplayName("A turn the website cannot price is the sum of its own calls with margin, marked as an estimate")
    void estimateFromOwnCalls() {
        TokenUsage contaminated = row(TAG, "m", "0.0029", Duration.ofMinutes(9));
        contaminated.setCost(new BigDecimal("0.0329"));   // the key's total also moved for another device
        var line = service.lines(1L, List.of(contaminated, row(TAG, "m", "0.0010", Duration.ofMinutes(8))), 50, WAIT).get(0);
        assertEquals("estimate", line.state());
        assertEquals(3480 + 1200, line.micros());
        verify(turnCost).readTurnCharge(1L, TAG);
    }

    @Test
    @DisplayName("An unsettled turn is asked for when the page opens and shows the answer at once")
    void asksAndShowsTheAnswer() {
        doAnswer(inv -> stored.put(TAG, charge(4000, 1, LocalDateTime.now()))).when(turnCost).readTurnCharge(1L, TAG);
        var line = service.lines(1L, List.of(row(TAG, "m", "0.0029", Duration.ofMinutes(9))), 50, WAIT).get(0);
        assertEquals("charged", line.state());
        assertEquals(4000, line.micros());
    }

    @Test
    @DisplayName("An amount read before the turn was over is not shown as the charge")
    void amountReadTooEarly() {
        stored.put(TAG, charge(840, 1, now.minusMinutes(9)));
        var line = service.lines(1L, List.of(row(TAG, "m", "0.0007", Duration.ofMinutes(9)),
                row(TAG, "m", "0.0007", Duration.ofMinutes(5))), 50, WAIT).get(0);
        assertEquals("estimate", line.state());
        verify(turnCost).readTurnCharge(1L, TAG);
    }

    @Test
    @DisplayName("An amount read right after the answer is shown, and read once more for late helper calls")
    void readOnceMoreForLateCalls() {
        stored.put(TAG, charge(840, 1, now.minusMinutes(5).plusSeconds(2)));
        assertEquals("charged", service.lines(1L, List.of(row(TAG, "m", "0.0007", Duration.ofMinutes(5))), 50, WAIT).get(0).state());
        verify(turnCost).readTurnCharge(1L, TAG);
    }

    @Test
    @DisplayName("Without any figure: settling for 20 minutes, then no amount; never pending for good")
    void neverPendingForGood() {
        assertEquals("settling", service.lines(1L, List.of(row(null, "x", null, Duration.ofMinutes(1))), 50, WAIT).get(0).state());
        var old = service.lines(1L, List.of(row(null, "x", null, Duration.ofMinutes(27))), 50, WAIT).get(0);
        assertEquals("unavailable", old.state());
        assertNull(old.micros());
    }

    @Test
    @DisplayName("A call without a reported cost is estimated from the price list, in the list's own currency")
    void priceListEstimate() {
        // (1000 × 2 + 100 × 10) per million × 1.2
        assertEquals(3600, service.lines(1L, List.of(row(null, "m", null, Duration.ofMinutes(1))), 50, WAIT).get(0).micros());
        rate("CNY", 7.3);
        when(catalog.current()).thenReturn(list("CNY"));
        var yuan = service.lines(1L, List.of(row(null, "m", null, Duration.ofMinutes(1))), 50, WAIT).get(0);
        assertEquals(3600, yuan.micros(), "a yuan price list is not converted again");
        assertEquals("CNY", yuan.currency());
    }

    @Test
    @DisplayName("International site: the platform prices are used without the list too, with the step for long inputs")
    void internationalPlatformPrices() {
        when(catalog.international()).thenReturn(true);
        when(catalog.current()).thenThrow(new IllegalStateException("list not available"));
        // (1000 × 1.91 + 100 × 3.83) × 1.2; the own-key table has a lower price for this model
        assertEquals(2752, service.lines(1L, List.of(row(null, "deepseek/deepseek-v4-pro", null, Duration.ofMinutes(1))), 50, WAIT).get(0).micros());

        org.mockito.Mockito.doReturn(new PlatformModelCatalog.Catalog("p", "USD", "x-ai/grok-4.3", 1.2, List.of(
                new PlatformModelCatalog.Model("x-ai/grok-4.3", "G", "v", 1000, 1000, true, false, 1.25, 2.5, true)))).when(catalog).current();
        TokenUsage grok = row(null, "x-ai/grok-4.3", null, Duration.ofMinutes(1));
        grok.setPromptTokens(200_000);
        // (200,000 × 2.5 + 100 × 5) × 1.2
        assertEquals(600_600, service.lines(1L, List.of(grok), 50, WAIT).get(0).micros());
        grok.setPromptTokens(199_999);
        assertEquals(300_299, service.lines(1L, List.of(grok), 50, WAIT).get(0).micros());
    }

    @Test
    @DisplayName("The yuan site never uses the dollar prices of the international site")
    void yuanSiteKeepsItsList() {
        rate("CNY", 7.3);
        when(catalog.current()).thenReturn(new PlatformModelCatalog.Catalog("p", "CNY", "deepseek/deepseek-v4-pro", 1.2, List.of(
                new PlatformModelCatalog.Model("deepseek/deepseek-v4-pro", "D", "v", 1000, 1000, true, false, 2, 10, false))));
        assertEquals(3600, service.lines(1L, List.of(row(null, "deepseek/deepseek-v4-pro", null, Duration.ofMinutes(1))), 50, WAIT).get(0).micros());
    }

    @Test
    @DisplayName("Calls outside a turn stay separate; own-key rows are never grouped")
    void rowsWithoutTurnStaySeparate() {
        TokenUsage own = row(null, "m", null, Duration.ofMinutes(3));
        own.setCostSource("estimate");
        own.setCost(new BigDecimal("0.01"));
        var lines = service.lines(1L, List.of(row(null, "m", "0.001", Duration.ofMinutes(1)),
                row(null, "m", "0.001", Duration.ofMinutes(2)), own), 50, WAIT);
        assertEquals(3, lines.size());
        assertEquals(new BigDecimal("0.01"), lines.get(2).ownKeyCost());
        assertNull(lines.get(2).micros());
    }

    @Test
    @DisplayName("Turns older than two days are not asked for, and a slow website does not hold the page")
    void boundedAsking() throws Exception {
        service.lines(1L, List.of(row(TAG, "m", "0.001", Duration.ofDays(3))), 50, WAIT);
        verify(turnCost, never()).readTurnCharge(any(), any());

        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> release.await(20, java.util.concurrent.TimeUnit.SECONDS)).when(turnCost).readTurnCharge(any(), any());
        List<TokenUsage> rows = List.of(row(TAG, "m", "0.001", Duration.ofMinutes(9)));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertEquals("estimate", service.lines(1L, rows, 50, Duration.ofSeconds(1)).get(0).state());
            service.lines(1L, rows, 50, Duration.ofMillis(50));
        });
        release.countDown();
        finish("asker");
        verify(turnCost, times(1)).readTurnCharge(1L, TAG);   // the running question is not asked twice
    }

    @Test
    @DisplayName("Enough billed calls, but read before the last one: an estimate, not the charge")
    void helperCallsDoNotHideAnUnfinishedTurn() {
        stored.put(TAG, charge(200000, 2, now.minusMinutes(9)));   // main call + a helper without a row
        var line = service.lines(1L, List.of(row(TAG, "m", "0.0007", Duration.ofMinutes(9)),
                row(TAG, "m", "0.0007", Duration.ofMinutes(8))), 50, WAIT).get(0);
        assertEquals("estimate", line.state());
    }

    @Test
    @DisplayName("Platform use paid by another account is not shown to this one; older rows without an owner stay")
    void onlyTheConnectedAccountsPlatformUse() {
        when(account.billingAccountOrNull()).thenReturn("intl:b");
        TokenUsage a = row(TAG, "m", "0.001", Duration.ofMinutes(9));
        a.setBilledTo("intl:a");
        stored.put(TAG, charge(1200, 1, now));
        TokenUsage b = row(null, "m", "0.002", Duration.ofMinutes(8));
        b.setBilledTo("intl:b");
        TokenUsage old = row(null, "m", "0.003", Duration.ofMinutes(7));
        old.setBilledTo(null);
        var lines = service.lines(1L, List.of(a, b, old), 50, WAIT);
        assertEquals(List.of(3600L, 2400L), lines.stream().map(RecentUsageService.Line::micros).toList());
        verifyNoInteractions(turnCost);
        when(account.billingAccountOrNull()).thenReturn(null);   // connected, but the site did not say who
        assertEquals(List.of(3600L), service.lines(1L, List.of(a, b, old), 50, WAIT).stream()
                .map(RecentUsageService.Line::micros).toList());
    }

    @Test
    @DisplayName("The presentation note is kept from the rows, for charges and estimates")
    void presentationNoteFromTheRows() {
        TokenUsage r = row(TAG, "m", "0.001", Duration.ofMinutes(9));
        r.setPresentationSpend(true);
        assertTrue(service.lines(1L, List.of(r), 50, WAIT).get(0).partial());
        stored.put(TAG, charge(1200, 1, now));
        assertTrue(service.lines(1L, List.of(r), 50, WAIT).get(0).partial());
    }

    @Test
    @DisplayName("A price list that does not answer neither holds the page nor hides amounts that do not need it")
    void slowPriceList() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        when(catalog.current()).thenAnswer(inv -> { release.await(20, java.util.concurrent.TimeUnit.SECONDS); return list("USD"); });
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 3; i++) {
                assertEquals(1200, service.lines(1L, List.of(row(null, "m", "0.001", Duration.ofMinutes(1))), 50,
                        Duration.ofMillis(500)).get(0).micros());
            }
        });
        release.countDown();
        finish("lister");
        verify(catalog, times(1)).current();
    }

    @Test
    @DisplayName("Final charges need no price list and no rate")
    void finalChargesNeedNoPricing() {
        stored.put(TAG, charge(1200, 1, now));
        assertEquals("charged", service.lines(1L, List.of(row(TAG, "m", null, Duration.ofMinutes(9))), 50, WAIT).get(0).state());
        verifyNoInteractions(catalog, prices);
    }

    @Test
    @DisplayName("A turn whose payer is unknown, or is not the payer of the stored amount, is only an estimate")
    void unknownPayerIsNeverCharged() {
        stored.put(TAG, charge(1200, 1, now));
        TokenUsage r = row(TAG, "m", "0.001", Duration.ofMinutes(9));
        for (String payer : new String[]{null, "intl:b"}) {
            r.setBilledTo(payer);
            when(account.billingAccountOrNull()).thenReturn(payer);
            assertEquals("estimate", service.lines(1L, List.of(r), 50, WAIT).get(0).state());
        }
    }

    @Test
    @DisplayName("Known unfinished work makes the stored amount an estimate at once, even if the website does not answer")
    void unfinishedWorkIsNotFinal() {
        String open = newTag(), noId = newTag(), moreIds = newTag(), dropped = newTag();
        PlatformTurnScope.beginWork(open);
        TurnGenerations.markIncomplete(noId);
        TurnGenerations.record(moreIds, "gen-1");
        TurnGenerations.record(moreIds, "gen-2");
        try {
            for (String tag : List.of(open, noId, moreIds, dropped)) {
                PlatformTurnCharge c = charge(1200, 1, now);
                c.setTurnTag(tag);
                c.setSettled(!tag.equals(dropped));
                stored.put(tag, c);
                assertEquals("estimate", service.lines(1L, List.of(row(tag, "m", "0.001", Duration.ofMinutes(9))), 50, WAIT).get(0).state());
                verify(turnCost).readTurnCharge(1L, tag);
            }
        } finally {
            PlatformTurnScope.endWork(open);
        }
    }

    @Test
    @DisplayName("Unfinished charges without a row take turns, even when some never get an answer")
    void unfinishedChargesTakeTurns() {
        when(account.billingAccountOrNull()).thenReturn("intl:a");
        List<PlatformTurnCharge> open = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PlatformTurnCharge c = charge(0, 0, now.minusMinutes(30 - i));
            c.setTurnTag(newTag());
            c.setSettled(false);
            open.add(c);
        }
        when(charges.findWithoutUsage("intl:a")).thenReturn(open);
        for (int i = 0; i < 3; i++) {
            assertEquals(List.of(), service.lines(1L, List.of(), 1, WAIT), "no amount, no line");
            try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        for (PlatformTurnCharge c : open) verify(turnCost, times(1)).readTurnCharge(1L, c.getTurnTag());
    }
}
