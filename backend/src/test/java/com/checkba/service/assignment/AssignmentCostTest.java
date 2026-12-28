// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.TurnCostService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 交办的花费（dev-board#2509 复审 4 / 9）：月上限算不出就不跑（不 1:1 折币、不把没标价的模型算 0），
 * 结算先问网站、对账重建的金额先求和再取整且只记 ESTIMATE。
 */
class AssignmentCostTest {

    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 18, 10, 0);
    static final ModelPriceDisplayService.ChargedRate CNY = new ModelPriceDisplayService.ChargedRate(
            "CNY", 7.2, 1.1, "reported", "live", null);

    AssistantAssignmentRunRepository runs;
    TokenUsageRepository usage;
    TurnCostService turnCost;
    ModelPriceDisplayService prices;
    TokenUsageService tokenUsage;
    AssignmentCost cost;
    List<AssistantAssignmentRun> monthRuns;

    @BeforeEach
    void setUp() {
        runs = mock(AssistantAssignmentRunRepository.class);
        usage = mock(TokenUsageRepository.class);
        turnCost = mock(TurnCostService.class);
        prices = mock(ModelPriceDisplayService.class);
        tokenUsage = mock(TokenUsageService.class, CALLS_REAL_METHODS);   // calculateCost is pure (AllowedModels)
        when(turnCost.turnCost(any(), any(), any())).thenReturn(Map.of("available", false));
        monthRuns = new ArrayList<>();
        when(runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(eq(1L), any())).thenReturn(monthRuns);
        cost = new AssignmentCost(runs, usage, turnCost, prices, tokenUsage,
                Clock.fixed(NOW.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault()));
    }

    private static AssistantAssignment assignment(String currency, long capCents) {
        AssistantAssignment a = new AssistantAssignment();
        a.setId(1L);
        a.setCapCurrency(currency);
        a.setCapCents(capCents);
        return a;
    }

    private AssistantAssignmentRun run(long id, String state, Long micros, String currency) {
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setId(id);
        r.setAssignmentId(1L);
        r.setUserId(3L);
        r.setConversationId("conv-" + id);
        r.setAgentRunId("run-" + id + "-abcdefgh");
        r.setCostState(state);
        r.setCostMicros(micros);
        r.setCostCurrency(currency);
        r.setQueuedAt(NOW.minusDays(1));
        r.setFinishedAt(NOW.minusHours(1));
        monthRuns.add(r);
        return r;
    }

    private static TokenUsage row(String model, String source, BigDecimal cost, int prompt, int completion) {
        TokenUsage t = new TokenUsage();
        t.setModel(model);
        t.setCostSource(source);
        t.setCost(cost);
        t.setPromptTokens(prompt);
        t.setCompletionTokens(completion);
        return t;
    }

    // ---------------------------------------------------------------- cap: fail closed (复审 4)

    @Test
    void usdSpendAgainstAYuanCapWithoutARateIsUnknownNotOneToOne() {
        AssistantAssignment a = assignment("CNY", 3000);   // ¥30
        run(10, AssistantAssignmentRun.COST_ESTIMATE, 29_000_000L, "USD");   // $29 ≈ ¥209
        when(prices.currentRate()).thenReturn(null);

        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertTrue(m.unknown(), "$29 must never be read as ¥29");
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));

        when(prices.currentRate()).thenReturn(CNY);
        AssignmentCost.Money converted = cost.monthSpent(a, NOW);
        assertFalse(converted.unknown());
        assertEquals(20880, converted.cents());   // 29 × 7.2 = ¥208.80
        assertEquals(AssignmentTexts.CAP, cost.capBlock(a, NOW));
    }

    @Test
    void yuanSpendAgainstADollarCapOnAnInternationalRateIsUnknown() {
        AssistantAssignment a = assignment("USD", 500);
        run(11, AssistantAssignmentRun.COST_SETTLED, 10_000_000L, "CNY");
        when(prices.currentRate()).thenReturn(new ModelPriceDisplayService.ChargedRate("USD", 1, 1.1, "reported", "live", null));
        assertTrue(cost.monthSpent(a, NOW).unknown());
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
    }

    @Test
    void anUnpricedModelIsUnknownNotZero() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(12, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);   // still running: nothing to settle first
        // a platform row on a model priced neither in the platform catalogue nor in AllowedModels
        when(prices.currentRate()).thenReturn(CNY);
        when(usage.findByConversationId("conv-12")).thenReturn(List.of(
                row("my-org/custom-model", "platform", null, 200_000, 50_000)));
        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertTrue(m.unknown());
        assertTrue(m.pending());
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
    }

    @Test
    void pricedPendingSpendCountsAndKnownSpendUnderTheCapRuns() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(13, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);
        when(prices.currentRate()).thenReturn(CNY);
        when(usage.findByConversationId("conv-13")).thenReturn(List.of(
                row("deepseek/deepseek-v4-flash", "platform", null, 100_000, 10_000)));
        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertFalse(m.unknown());
        assertTrue(m.pending() && m.estimate());
        assertTrue(m.cents() > 0);
        assertNull(cost.capBlock(a, NOW));
    }

    @Test
    void capBlockSettlesFinishedRunsBeforeGivingUp() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(14, AssistantAssignmentRun.COST_PENDING, null, null);
        when(usage.findByConversationId("conv-14")).thenReturn(List.of(
                row("qwen3.8-flash", "platform", null, 1000, 100)));   // domestic id, not in AllowedModels
        when(turnCost.turnCost(3L, "conv-14", "run-14-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 0, "calls", 1, "currency", "USD", "micros", 20_000L));
        doAnswer(inv -> {
            r.setCostState(inv.getArgument(1));
            r.setCostMicros(inv.getArgument(2));
            r.setCostCurrency(inv.getArgument(3));
            return 1;
        }).when(runs).updateCost(eq(14L), any(), any(), any());

        assertNull(cost.capBlock(a, NOW), "the gateway's figure makes the month known again");
        assertEquals(AssistantAssignmentRun.COST_SETTLED, r.getCostState());
    }

    // ---------------------------------------------------------------- settle (复审 9)

    @Test
    void emptyTokenUsageAsksTheGatewayBeforeConcludingNone() {
        AssistantAssignmentRun r = run(20, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(NOW.minusHours(2));   // well past NO_USAGE_GRACE
        when(usage.findByConversationId("conv-20")).thenReturn(List.of());
        when(turnCost.turnCost(3L, "conv-20", "run-20-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 0, "calls", 2, "currency", "USD", "micros", 123_456L));

        cost.settle(r);

        verify(runs).updateCost(20L, AssistantAssignmentRun.COST_SETTLED, 123_456L, "USD");
        verify(runs, never()).updateCost(eq(20L), eq(AssistantAssignmentRun.COST_NONE), any(), any());
    }

    @Test
    void emptyTokenUsageWithTheGatewayStillSettlingStaysPending() {
        AssistantAssignmentRun r = run(21, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(NOW.minusHours(2));
        when(usage.findByConversationId("conv-21")).thenReturn(List.of());
        when(turnCost.turnCost(any(), any(), any()))
                .thenReturn(Map.of("available", true, "pending", 1, "calls", 0, "currency", "USD", "micros", 0L));
        cost.settle(r);
        verify(runs, never()).updateCost(anyLong(), any(), any(), any());
    }

    @Test
    void emptyTokenUsageWithoutAGatewayStaysUnknownUntilTheSettleWindowThenStopsCounting() {
        AssistantAssignmentRun r = run(22, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(NOW.minusMinutes(30));
        when(usage.findByConversationId("conv-22")).thenReturn(List.of());
        cost.settle(r);
        verify(runs, never()).updateCost(anyLong(), any(), any(), any());   // no answer: still unknown, not NONE

        r.setFinishedAt(NOW.minusHours(49));
        cost.settle(r);
        verify(runs).updateCost(22L, AssistantAssignmentRun.COST_UNKNOWN, null, null);
        r.setCostState(AssistantAssignmentRun.COST_UNKNOWN);
        assertEquals("UNKNOWN", AssignmentCost.view(r, NOW).get("state"));
        AssistantAssignment a = assignment("USD", 500);
        assertFalse(cost.monthSpent(a, NOW).unknown(), "the closed unknown state no longer blocks the instruction");
        assertNull(cost.capBlock(a, NOW));
    }

    @Test
    void aSubmittedRunWithNothingRecordedBlocksTheNextRunUntilTheGatewayAnswers() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun cut = run(40, AssistantAssignmentRun.COST_PENDING, null, null);
        cut.setStatus(AssistantAssignmentRun.FAILED);   // cancelled / interrupted after submitting
        cut.setFinishedAt(NOW.minusMinutes(1));
        when(usage.findByConversationId("conv-40")).thenReturn(List.of());

        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertTrue(m.unknown(), "nothing recorded is unknown, not zero");
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW), "the next trigger is held");
        verify(turnCost).turnCost(3L, "conv-40", "run-40-abcdefgh");   // settled on demand first

        // the gateway confirms the turn made no calls: none, and the next run may start
        when(turnCost.turnCost(3L, "conv-40", "run-40-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 0, "calls", 0, "currency", "USD", "micros", 0L));
        doAnswer(inv -> {
            cut.setCostState(inv.getArgument(1));
            return 1;
        }).when(runs).updateCost(eq(40L), any(), any(), any());
        assertNull(cost.capBlock(a, NOW));
        assertEquals(AssistantAssignmentRun.COST_NONE, cut.getCostState());
    }

    @Test
    void aSubmittedRunWhoseGatewayChargeIsOverTheCapBlocksAsCap() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun cut = run(41, AssistantAssignmentRun.COST_PENDING, null, null);
        cut.setStatus(AssistantAssignmentRun.FAILED);
        when(usage.findByConversationId("conv-41")).thenReturn(List.of());
        when(turnCost.turnCost(3L, "conv-41", "run-41-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 0, "calls", 3, "currency", "USD", "micros", 6_000_000L));
        doAnswer(inv -> {
            cut.setCostState(inv.getArgument(1));
            cut.setCostMicros(inv.getArgument(2));
            cut.setCostCurrency(inv.getArgument(3));
            return 1;
        }).when(runs).updateCost(eq(41L), any(), any(), any());
        assertEquals(AssignmentTexts.CAP, cost.capBlock(a, NOW));
    }

    @Test
    void theUnknownLabelCountsRealMinutesAcrossADaylightSavingJump() {
        java.util.TimeZone before = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"));
            AssistantAssignmentRun r = run(42, AssistantAssignmentRun.COST_PENDING, null, null);
            r.setStatus(AssistantAssignmentRun.FAILED);
            r.setFinishedAt(LocalDateTime.of(2027, 3, 14, 1, 58));   // spring-forward: 03:00 is two real minutes later
            assertEquals(AssistantAssignmentRun.COST_PENDING,
                    AssignmentCost.view(r, LocalDateTime.of(2027, 3, 14, 3, 0)).get("state"));
        } finally {
            java.util.TimeZone.setDefault(before);
        }
    }

    @Test
    void billingIsDecidedByWhereTheCallWentNotByTheModelName() {
        AssistantAssignment a = assignment("USD", 500);
        // a platform call whose model id looks like a local one still counts (here: unpriced, so unknown — never excluded)
        AssistantAssignmentRun platform = run(43, AssistantAssignmentRun.COST_PENDING, null, null);
        platform.setFinishedAt(null);
        when(prices.currentRate()).thenReturn(CNY);
        when(usage.findByConversationId("conv-43")).thenReturn(List.of(row("qwen3:32b", "platform", null, 1000, 100)));
        assertTrue(cost.monthSpent(a, NOW).unknown());
        monthRuns.clear();
        // a call outside the account on a platform model name is not billed
        AssistantAssignmentRun local = run(44, AssistantAssignmentRun.COST_PENDING, null, null);
        when(usage.findByConversationId("conv-44")).thenReturn(List.of(
                row("deepseek/deepseek-v4-pro", "estimate", new BigDecimal("0.40"), 1_000_000, 100_000)));
        cost.settle(local);
        verify(runs).updateCost(44L, AssistantAssignmentRun.COST_NOT_BILLED, null, null);
    }

    @Test
    void reconciledPlatformRowsAreSummedThenRoundedOnceAndStoredAsAnEstimate() {
        AssistantAssignmentRun r = run(23, AssistantAssignmentRun.COST_PENDING, null, null);
        List<TokenUsage> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) ten.add(row("deepseek/deepseek-v4-flash", "platform", new BigDecimal("0.0005"), 1000, 100));
        when(usage.findByConversationId("conv-23")).thenReturn(ten);
        when(prices.currentRate()).thenReturn(CNY);

        cost.settle(r);

        // $0.005 × 7.2 × 1.1 = ¥0.0396 → 39 600 micros. Per-call rounding up to ¥0.01 would have made it ¥0.10.
        verify(runs).updateCost(23L, AssistantAssignmentRun.COST_ESTIMATE, 39_600L, "CNY");
    }

    @Test
    void usageOutsideTheAwdAccountIsNotBilledAndNeverPauses() {
        AssignmentCost.Money before;
        AssistantAssignment a = assignment("CNY", 3000);
        AssistantAssignmentRun local = run(24, AssistantAssignmentRun.COST_PENDING, null, null);
        local.setFinishedAt(null);   // still running: counts as pending spend while it runs
        when(usage.findByConversationId("conv-24")).thenReturn(List.of(
                row("qwen3:32b", "ollama", BigDecimal.ZERO, 1_000_000, 200_000),
                row("my-org/custom-model", "estimate", BigDecimal.ZERO, 1000, 1000)));
        before = cost.monthSpent(a, NOW);
        assertFalse(before.unknown(), "local / own-key usage never makes the month unknown");
        assertEquals(0, before.cents());
        assertNull(cost.capBlock(a, NOW));

        local.setFinishedAt(NOW.minusMinutes(1));
        cost.settle(local);
        verify(runs).updateCost(24L, AssistantAssignmentRun.COST_NOT_BILLED, null, null);
        local.setCostState(AssistantAssignmentRun.COST_NOT_BILLED);
        assertEquals("NOT_BILLED", AssignmentCost.view(local, NOW).get("state"));
        assertNull(AssignmentCost.view(local, NOW).get("cents"));
        assertNull(cost.capBlock(a, NOW));
    }

    @Test
    void mixedUsageCountsOnlyThePlatformPart() {
        AssistantAssignment a = assignment("CNY", 3000);
        AssistantAssignmentRun r = run(25, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);
        when(prices.currentRate()).thenReturn(CNY);
        when(usage.findByConversationId("conv-25")).thenReturn(List.of(
                row("deepseek/deepseek-v4-flash", "platform", null, 100_000, 10_000),
                row("my-org/custom-model", "estimate", BigDecimal.ZERO, 5_000_000, 5_000_000)));
        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertFalse(m.unknown(), "the unpriced own-key row is not billed, so it cannot make the month unknown");
        assertTrue(m.cents() > 0);
    }

    @Test
    void aPendingPlatformRunOnACatalogPricedModelCountsItsEstimateAndDoesNotPause() {
        com.checkba.service.ai.PlatformModelCatalog catalog = mock(com.checkba.service.ai.PlatformModelCatalog.class);
        when(catalog.current()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog("bailian", "CNY", "qwen3.8-max",
                1.0, List.of(new com.checkba.service.ai.PlatformModelCatalog.Model("qwen3.8-max", "Qwen 3.8 Max", "Alibaba Cloud",
                        128_000, 8_000, true, false, 2.4, 9.6, false))));
        cost.setCatalog(catalog);
        when(prices.currentRate()).thenReturn(CNY);
        AssistantAssignment a = assignment("CNY", 3000);
        AssistantAssignmentRun first = run(26, AssistantAssignmentRun.COST_PENDING, null, null);
        first.setFinishedAt(null);   // the first run is still settling when the second trigger arrives
        when(usage.findByConversationId("conv-26")).thenReturn(List.of(
                row("qwen3.8-max", "platform", null, 1_000_000, 100_000)));   // not in AllowedModels

        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertFalse(m.unknown());
        // 2.4 + 0.96 = ¥3.36 at catalogue price, × margin 1.1 = ¥3.70 (rounded up once)
        assertEquals(370, m.cents());
        assertNull(cost.capBlock(a, NOW), "a normal catalogue model does not pause the instruction");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("平台目录取不到时，平台通道按批准主机的价目表估，不按自备 Key 的内置表（dev-board#2835）")
    void withoutTheCatalogueThePlatformFallsBackToTheApprovedHostPrices() {
        com.checkba.service.ai.PlatformModelCatalog catalog = mock(com.checkba.service.ai.PlatformModelCatalog.class);
        when(catalog.current()).thenThrow(new IllegalStateException("unavailable"));
        when(catalog.international()).thenReturn(true);
        cost.setCatalog(catalog);
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        // kimi-k3 3.3 / 16.5: (0.1M x 3.3 x 1.25 + 0.01M x 16.5) x 1.1 = $0.63525
        assertEquals(635_250L, cost.nextRequestMicros(100_000, 10_000, "moonshotai/kimi-k3", "USD").longValue());
        // grok 4.3 from 200k input on: 2.5 / 5
        assertEquals(742_500L, cost.nextRequestMicros(200_000, 10_000, "x-ai/grok-4.3", "USD").longValue());
        // no approved hosts: the highest built-in prices, 4 / 20 (Opus 5.5)
        assertEquals(1_320_000L, cost.nextRequestMicros(200_000, 10_000, "x-ai/grok-4.5", "USD").longValue());
        AssistantAssignmentRun pending = run(303, AssistantAssignmentRun.COST_PENDING, null, null);
        pending.setFinishedAt(null);
        when(usage.findByConversationId("conv-303")).thenReturn(List.of(row("moonshotai/kimi-k3", "platform", null, 100_000, 10_000)));
        assertEquals(55, cost.monthSpent(assignment("USD", 500), NOW).cents(), "(0.33 + 0.165) x 1.1, rounded up");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("平台目录里没有核实过价钱的模型：上限按最贵的单价估，不当免费、不放行，也不因算不出而停掉交办（dev-board#2835）")
    void aModelWithoutAKnownPriceIsHeldToTheCapAtTheHighestPrice() {
        com.checkba.service.ai.PlatformModelCatalog catalog = mock(com.checkba.service.ai.PlatformModelCatalog.class);
        when(catalog.current()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog("openrouter", "USD", "x/free", 1.0, List.of(
                new com.checkba.service.ai.PlatformModelCatalog.Model("x/free", "F", "x", 1000, 100, true, false, 0, 0, false, false),
                new com.checkba.service.ai.PlatformModelCatalog.Model("x/dear", "D", "x", 1000, 100, true, false, 30, 60, false, false))));
        cost.setCatalog(catalog);
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        // highest built-in prices 4 / 20 (Opus 5.5): (1M x 4 x 1.25 + 0.1M x 20) x 1.1 = $7.70
        assertEquals(7_700_000L, cost.nextRequestMicros(1_000_000, 100_000, "x/free", "USD").longValue());
        // its own list price is higher: (1M x 30 x 1.25 + 0.1M x 60) x 1.1 = $47.85
        assertEquals(47_850_000L, cost.nextRequestMicros(1_000_000, 100_000, "x/dear", "USD").longValue());

        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun fresh = running(301, List.of());
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP, spendGuard(a, fresh).check("conv-301", 1_000_000, "x/free"));
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO, spendGuard(a, fresh).check("conv-301", 10_000, "x/free"));

        monthRuns.clear();
        AssistantAssignmentRun pending = run(302, AssistantAssignmentRun.COST_PENDING, null, null);
        pending.setFinishedAt(null);
        when(usage.findByConversationId("conv-302")).thenReturn(List.of(row("x/free", "platform", null, 100_000, 10_000)));
        AssignmentCost.Money m = cost.monthSpent(a, NOW);
        assertFalse(m.unknown());
        assertEquals(64, m.cents(), "(0.4 + 0.18) x 1.1, rounded up; not 0");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 9 R9-4：命中缓存的输入按全价估——缓存读价是输入价 0.5 倍、1.0 倍的模型，估算都不低于实扣")
    void cachedInputIsEstimatedAtTheFullInputPriceSoTheEstimateIsNeverLow() {
        com.checkba.service.ai.PlatformModelCatalog catalog = mock(com.checkba.service.ai.PlatformModelCatalog.class);
        when(catalog.current()).thenReturn(new com.checkba.service.ai.PlatformModelCatalog.Catalog("bailian", "CNY", "qwen3.8-max",
                1.0, List.of(new com.checkba.service.ai.PlatformModelCatalog.Model("qwen3.8-max", "Qwen 3.8 Max", "Alibaba Cloud",
                        128_000, 8_000, true, false, 2.4, 9.6, false))));
        cost.setCatalog(catalog);
        when(prices.currentRate()).thenReturn(CNY);
        AssistantAssignment a = assignment("CNY", 3000);
        AssistantAssignmentRun r = run(27, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);
        TokenUsage cached = row("qwen3.8-max", "platform", null, 1_000_000, 100_000);
        cached.setCachedTokens(800_000);
        when(usage.findByConversationId("conv-27")).thenReturn(List.of(cached));

        // estimate: input 1,000k × ¥2.4/M = ¥2.40; output 100k × ¥9.6/M = ¥0.96; × margin 1.1 = ¥3.696 → 370
        long estimate = cost.monthSpent(a, NOW).cents();
        assertEquals(370, estimate);
        // real charge if cache reads cost 0.5× input: (200k + 800k × 0.5) × 2.4/M + 0.96 = ¥2.40 × 1.1 = ¥2.64
        long halfPrice = 264;
        // real charge if the provider does not discount cache reads at all (1.0×): the same as full price
        long noDiscount = 370;
        assertTrue(estimate >= halfPrice && estimate >= noDiscount, "the pending estimate is never below the real charge");
    }

    @Test
    void theInputShareWeighsCacheReadsWritesAndMissingFields() {
        TokenUsage t = row("m", "platform", null, 1000, 0);
        assertEquals(0, BigDecimal.ONE.compareTo(AssignmentCost.inputShare(t, 1000)), "no cache fields: full price");
        t.setCachedTokens(500);
        t.setCacheWriteTokens(100);
        // (400 + 500 × 1 + 100 × 1.25) / 1000: cache reads at full price, writes at 1.25×
        assertEquals(0, new BigDecimal("1.025").compareTo(AssignmentCost.inputShare(t, 1000)));
        t.setCachedTokens(5000);   // a bogus count larger than the prompt is clamped
        t.setCacheWriteTokens(0);
        assertEquals(0, BigDecimal.ONE.compareTo(AssignmentCost.inputShare(t, 1000)));
    }

    @Test
    void platformWithoutAGatewayAnswerWaitsForReconciliation() {
        AssistantAssignmentRun r = run(26, AssistantAssignmentRun.COST_PENDING, null, null);
        when(usage.findByConversationId("conv-26")).thenReturn(List.of(
                row("deepseek/deepseek-v4-flash", "platform", null, 1000, 100)));
        when(prices.currentRate()).thenReturn(CNY);
        cost.settle(r);
        verify(runs, never()).updateCost(anyLong(), any(), any(), any());

        r.setFinishedAt(NOW.minusDays(3));   // past SETTLE_WINDOW: a token estimate in the account currency
        cost.settle(r);
        verify(runs).updateCost(eq(26L), eq(AssistantAssignmentRun.COST_ESTIMATE), longThat(m -> m > 0), eq("CNY"));
    }

    @Test
    void viewNeverShowsAnUnsettledRunAsZero() {
        AssistantAssignmentRun r = run(27, AssistantAssignmentRun.COST_PENDING, null, null);
        Map<String, Object> v = AssignmentCost.view(r);
        assertEquals("PENDING", v.get("state"));
        assertNull(v.get("cents"));
    }

    @Test
    void anInterruptedRunThatMayHaveBeenBilledShowsUnknownAfterTheGraceNotSettlingForever() {
        AssistantAssignmentRun r = run(31, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setStatus(AssistantAssignmentRun.FAILED);
        r.setFinishedAt(NOW.minusMinutes(2));
        assertEquals(AssistantAssignmentRun.COST_PENDING, AssignmentCost.view(r, NOW).get("state"), "still settling at first");
        r.setFinishedAt(NOW.minusMinutes(30));
        assertEquals("UNKNOWN", AssignmentCost.view(r, NOW).get("state"));
        assertNull(AssignmentCost.view(r, NOW).get("cents"), "never shown as zero");
        r.setStatus(AssistantAssignmentRun.SUCCEEDED);
        assertEquals(AssistantAssignmentRun.COST_PENDING, AssignmentCost.view(r, NOW).get("state"), "a finished run keeps settling");
    }

    @Test
    void withNoGatewayAnswerAnUnknownRunStopsBlockingAfterAnHourButKeepsSettling() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun cut = run(50, AssistantAssignmentRun.COST_PENDING, null, null);
        cut.setStatus(AssistantAssignmentRun.FAILED);
        when(usage.findByConversationId("conv-50")).thenReturn(List.of());
        doAnswer(inv -> {
            cut.setCostAccepted(true);
            return 1;
        }).when(runs).markCostAccepted(50L);

        cut.setFinishedAt(NOW.minusMinutes(30));
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW), "within the hour it still holds");

        cut.setFinishedAt(NOW.minusMinutes(61));
        assertNull(cost.capBlock(a, NOW), "after an hour without any answer it no longer blocks");
        verify(runs).markCostAccepted(50L);
        verify(runs, never()).updateCost(eq(50L), any(), any(), any());   // still PENDING: settling goes on

        // the real figure arriving later is still recorded
        when(turnCost.turnCost(3L, "conv-50", "run-50-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 0, "calls", 2, "currency", "USD", "micros", 80_000L));
        cost.settle(cut);
        verify(runs).updateCost(50L, AssistantAssignmentRun.COST_SETTLED, 80_000L, "USD");
    }

    @Test
    void whenTheGatewaySaysStillPendingTheRunKeepsBlocking() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun cut = run(51, AssistantAssignmentRun.COST_PENDING, null, null);
        cut.setStatus(AssistantAssignmentRun.FAILED);
        cut.setFinishedAt(NOW.minusHours(3));
        when(usage.findByConversationId("conv-51")).thenReturn(List.of());
        when(turnCost.turnCost(3L, "conv-51", "run-51-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 1, "calls", 0, "currency", "USD", "micros", 0L));
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
        verify(runs, never()).markCostAccepted(anyLong());
    }

    @Test
    void nonPlatformRowsAreNotConcludedNotBilledWhileTheGatewayStillReportsAPendingCharge() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(60, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(NOW.minusMinutes(20));
        // the row says "estimate" (settings read at completion), but the account has a charge still settling
        when(usage.findByConversationId("conv-60")).thenReturn(List.of(
                row("deepseek/deepseek-v4-pro", "estimate", BigDecimal.ZERO, 1000, 100)));
        when(turnCost.turnCost(3L, "conv-60", "run-60-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 1, "calls", 0, "currency", "USD", "micros", 0L));

        cost.settle(r);
        verify(runs, never()).updateCost(eq(60L), eq(AssistantAssignmentRun.COST_NOT_BILLED), any(), any());
        assertTrue(cost.monthSpent(a, NOW).unknown());
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));

        r.setFinishedAt(NOW.minusHours(49));   // still pending past the window: unknown, never "not billed"
        cost.settle(r);
        verify(runs).updateCost(60L, AssistantAssignmentRun.COST_UNKNOWN, null, null);
        verify(runs, never()).updateCost(eq(60L), eq(AssistantAssignmentRun.COST_NOT_BILLED), any(), any());
    }

    @Test
    void unpriceablePlatformRowsStopBlockingAfterAnHourWithoutAnswerAndCloseAsUnknownAfterTheWindow() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(61, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setStatus(AssistantAssignmentRun.SUCCEEDED);
        when(prices.currentRate()).thenReturn(CNY);
        when(usage.findByConversationId("conv-61")).thenReturn(List.of(row("gone/old-model", "platform", null, 1000, 100)));
        doAnswer(inv -> {
            r.setCostAccepted(true);
            return 1;
        }).when(runs).markCostAccepted(61L);

        r.setFinishedAt(NOW.minusMinutes(30));
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW), "inside the hour it still holds");
        r.setFinishedAt(NOW.minusMinutes(61));
        assertNull(cost.capBlock(a, NOW), "no figure and no answer for an hour: no longer blocks");
        verify(runs).markCostAccepted(61L);

        r.setFinishedAt(NOW.minusHours(49));
        cost.settle(r);
        verify(runs).updateCost(61L, AssistantAssignmentRun.COST_UNKNOWN, null, null);   // not 结算中 forever
    }

    @Test
    void aRunDispatchedOnThePlatformIsNeverNotBilledWhateverItsRowsSay() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(70, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setPlatformDispatch(true);
        r.setFinishedAt(NOW.minusMinutes(20));
        when(usage.findByConversationId("conv-70")).thenReturn(List.of(
                row("deepseek/deepseek-v4-pro", "estimate", BigDecimal.ZERO, 1000, 100)));   // no gateway answer (default)
        cost.settle(r);
        verify(runs, never()).updateCost(eq(70L), eq(AssistantAssignmentRun.COST_NOT_BILLED), any(), any());
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
        r.setFinishedAt(NOW.minusHours(49));
        cost.settle(r);
        verify(runs).updateCost(70L, AssistantAssignmentRun.COST_UNKNOWN, null, null);
        verify(runs, never()).updateCost(eq(70L), eq(AssistantAssignmentRun.COST_NOT_BILLED), any(), any());
    }

    @Test
    void handResumeOnACurrencyMismatchIsAcceptedAtTheStandInOrRefusedNeverResumedToPauseAgain() {
        AssistantAssignment a = assignment("CNY", 3000);
        AssistantAssignmentRun r = run(71, AssistantAssignmentRun.COST_SETTLED, 290_000L, "USD");   // no rate: can't convert
        when(prices.currentRate()).thenReturn(null);
        doAnswer(inv -> {
            r.setCostAccepted(true);
            return 1;
        }).when(runs).markCostAccepted(71L);
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
        assertEquals(1, cost.acceptUnknown(a, NOW), "counted the same way it is accepted");
        assertNull(cost.capBlock(a, NOW));
        assertEquals(600, cost.monthSpent(a, NOW).cents(), "¥6.00 = a fifth of the ¥30 cap");
    }

    @Test
    void handResumeOnAFinishedNonPlatformRunTheGatewayStillReportsIsAcceptedTheSameWayItIsCounted() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = run(72, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setPlatformDispatch(false);
        r.setFinishedAt(NOW.minusMinutes(5));
        when(usage.findByConversationId("conv-72")).thenReturn(List.of(row("qwen3:32b", "estimate", BigDecimal.ZERO, 100, 10)));
        when(turnCost.turnCost(3L, "conv-72", "run-72-abcdefgh"))
                .thenReturn(Map.of("available", true, "pending", 1, "calls", 0, "currency", "USD", "micros", 0L));
        doAnswer(inv -> {
            r.setCostAccepted(true);
            return 1;
        }).when(runs).markCostAccepted(72L);
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(a, NOW));
        assertEquals(1, cost.acceptUnknown(a, NOW));
        assertNull(cost.capBlock(a, NOW), "after acceptance the next trigger is not held again");
        assertEquals(100, cost.monthSpent(a, NOW).cents());
    }

    // ---------------------------------------------------------------- dev-board#2512: provider cost on usage rows

    static final ModelPriceDisplayService.ChargedRate USD_MARGIN = new ModelPriceDisplayService.ChargedRate("USD", 1, 1.1, "reported", "live", null);

    private static TokenUsage reported(int prompt, int cached, int completion, String providerCost) {
        TokenUsage t = row("deepseek/deepseek-v4-flash", "platform", null, prompt, completion);
        t.setCachedTokens(cached);
        t.setProviderCost(providerCost == null ? null : new BigDecimal(providerCost));
        return t;
    }

    /** deepseek-v4-flash at the shown price: the dearest approved host, $0.21 in / $0.56 out per M (dev-board#2835). */
    private static BigDecimal flashUsd(int prompt, int completion) {
        return new BigDecimal("0.21").multiply(BigDecimal.valueOf(prompt)).add(new BigDecimal("0.56").multiply(BigDecimal.valueOf(completion)))
                .movePointLeft(6);
    }

    /** Token estimate for one deepseek-v4-flash row, in micro-units after the factor. */
    private long tokenMicros(TokenUsage t, ModelPriceDisplayService.ChargedRate rate) {
        BigDecimal usd = flashUsd(t.getPromptTokens(), t.getCompletionTokens());
        return usd.multiply(BigDecimal.valueOf(1_000_000)).multiply(BigDecimal.valueOf(rate.exchangeRate()))
                .multiply(BigDecimal.valueOf(rate.marginMultiplier())).setScale(0, java.math.RoundingMode.CEILING).longValue();
    }

    private AssignmentCost.Money pending(long id, List<TokenUsage> rows) {
        AssistantAssignmentRun r = run(id, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);
        when(usage.findByConversationId("conv-" + id)).thenReturn(rows);
        return cost.monthSpent(assignment("USD", 100_000), NOW);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2512：有 OpenRouter 回报的实扣 → 估算 = 实扣 × 汇率 × 加价，逐行向上取整（与官网按次结算同算法）")
    void rowsWithAProviderCostEstimateAtCostTimesTheFactor() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        AssignmentCost.Money m = pending(60, List.of(reported(1_000_000, 900_000, 20_000, "0.04"),
                reported(1_000_000, 900_000, 20_000, "0.06")));
        // 0.04 × 1.1 + 0.06 × 1.1 = $0.11 → 11 cents (the tokens alone would price far higher)
        assertFalse(m.unknown());
        assertEquals(11, m.cents());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2512：没收到实扣的行照旧按 token 全价估；同一次运行两种行相加")
    void rowsWithoutAProviderCostKeepTheFullTokenEstimateAndAMixedRunSumsBoth() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        TokenUsage none = reported(1_000_000, 900_000, 20_000, null);
        long tokens = tokenMicros(none, USD_MARGIN);
        assertEquals(AssignmentCost.centsOf(BigDecimal.valueOf(tokens)), pending(61, List.of(none)).cents(), "full-price token estimate");
        monthRuns.clear();
        AssignmentCost.Money mixed = pending(62, List.of(none, reported(1_000_000, 900_000, 20_000, "0.04")));
        assertEquals(AssignmentCost.centsOf(BigDecimal.valueOf(tokens + 44_000)), mixed.cents());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2512：本机此刻没有汇率与加价 → 算不出（挡住上限闸），不往低里猜")
    void withoutTheFactorTheEstimateIsUnknownNotLow() {
        when(prices.currentRate()).thenReturn(null);
        AssignmentCost.Money m = pending(63, List.of(reported(1_000_000, 900_000, 20_000, "0.04")));
        assertTrue(m.unknown());
        assertEquals(AssignmentTexts.COST_UNKNOWN, cost.capBlock(assignment("USD", 100_000), NOW));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2512：走查 kill-matrix 形态（九成输入命中缓存）→ 估算贴近厂商实扣，不再是好几倍")
    void heavyCachedInputEstimatesNearTheProviderFigure() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        // one run of the kill-matrix tenant: ~134k prompt tokens, ~124k of them cached, ~2.7k out. With cache reads at
        // about a tenth of the input price the provider charges roughly a fifth of the full-price token figure.
        List<TokenUsage> rows = new ArrayList<>();
        long tokens = 0;
        for (int i = 0; i < 9; i++) {
            TokenUsage t = reported(14_900, 13_760, 296, "0.00025");
            rows.add(t);
            tokens += tokenMicros(t, USD_MARGIN);
        }
        AssignmentCost.Money m = pending(64, rows);
        long provider = 9 * 275;   // 0.00025 × 1.1 = 0.000275 per call
        assertEquals(AssignmentCost.centsOf(BigDecimal.valueOf(provider)), m.cents());
        assertTrue(tokens >= 3 * provider, "the full-price token estimate was several times higher: " + tokens + " vs " + provider);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2512：已结清（SETTLED）的运行照旧用官网的实数，行上的实扣不参与")
    void aSettledRunIsUntouched() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        run(65, AssistantAssignmentRun.COST_SETTLED, 30_000L, "USD");
        when(usage.findByConversationId("conv-65")).thenReturn(List.of(reported(1_000_000, 0, 20_000, "9.99")));
        assertEquals(3, cost.monthSpent(assignment("USD", 100_000), NOW).cents());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 12 R12-1：有 token 的行实扣记成 0（或更少）→ 当没收到，退回 token 全价估")
    void aZeroProviderCostOnARowWithTokensFallsBackToTheTokenEstimate() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        TokenUsage zero = reported(1_000_000, 900_000, 20_000, "0");
        TokenUsage none = reported(1_000_000, 900_000, 20_000, null);
        assertEquals(AssignmentCost.centsOf(BigDecimal.valueOf(tokenMicros(none, USD_MARGIN))), pending(66, List.of(zero)).cents());
        assertFalse(AssignmentCost.reportedCharge(zero));
        assertTrue(AssignmentCost.reportedCharge(reported(0, 0, 0, "0")), "no tokens and 0: a real zero");
    }

    // ---------------------------------------------------------------- spend guard during a run (dev-board#2509)

    private AssignmentRunSpendGuard spendGuard(AssistantAssignment a, AssistantAssignmentRun r) {
        com.checkba.repository.AssistantAssignmentRepository assignments = mock(com.checkba.repository.AssistantAssignmentRepository.class);
        when(assignments.findById(1L)).thenReturn(java.util.Optional.of(a));
        when(runs.findFirstByConversationIdOrderByIdDesc(r.getConversationId())).thenReturn(java.util.Optional.of(r));
        return new AssignmentRunSpendGuard(runs, assignments, cost,
                Clock.fixed(NOW.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault()));
    }

    private AssistantAssignmentRun running(long id, List<TokenUsage> rows) {
        AssistantAssignmentRun r = run(id, AssistantAssignmentRun.COST_PENDING, null, null);
        r.setFinishedAt(null);
        r.setPlatformDispatch(true);   // billed through the account: the spend guard applies
        when(usage.findByConversationId("conv-" + id)).thenReturn(rows);
        return r;
    }

    @Test
    @org.junit.jupiter.api.DisplayName("单次上限 = max(月上限的五分之一, 下限)，不超过月上限")
    void theRunCeilingIsAFifthOfTheCapWithAFloor() {
        assertEquals(1_000_000L, AssignmentCost.runCeilingMicros(assignment("USD", 500)).longValue(), "$5.00 → $1.00");
        assertEquals(200_000L, AssignmentCost.runCeilingMicros(assignment("USD", 100)).longValue(), "$1.00 → $0.20 (the floor)");
        assertEquals(1_500_000L, AssignmentCost.runCeilingMicros(assignment("CNY", 300)).longValue(), "¥3 → floor ¥1.50");
        assertEquals(1_000_000L, AssignmentCost.runCeilingMicros(assignment("CNY", 100)).longValue(), "never above the cap itself");
        assertEquals(6_000_000L, AssignmentCost.runCeilingMicros(assignment("CNY", 3000)).longValue(), "¥30 → ¥6");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("第一级：这次已花（厂商实扣 × 系数）到了单次上限 → STOP_READING；远在以下 → GO")
    void reachingTheRunCeilingStopsReading() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        AssistantAssignment a = assignment("USD", 500);   // ceiling $1.00
        AssistantAssignmentRun r = running(80, List.of(reported(1000, 0, 100, "0.95")));   // 0.95 × 1.1 = $1.045
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP_READING, spendGuard(a, r).check("conv-80", 1000, "deepseek/deepseek-v4-flash"));
        AssistantAssignmentRun small = running(81, List.of(reported(1000, 0, 100, "0.02")));
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO, spendGuard(a, small).check("conv-81", 1000, "deepseek/deepseek-v4-flash"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("第二级：本月其他运行 + 这次已花到了月上限 → STOP；这次请求光输入就会越过 → STOP")
    void theMonthlyCapStopsTheNextRequest() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        AssistantAssignment a = assignment("USD", 500);
        run(90, AssistantAssignmentRun.COST_SETTLED, 4_800_000L, "USD");   // $4.80 already this month
        AssistantAssignmentRun r = running(91, List.of(reported(1000, 0, 100, "0.20")));   // $0.22 → $5.02
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP, spendGuard(a, r).check("conv-91", 1000, "deepseek/deepseek-v4-flash"));

        monthRuns.clear();
        run(92, AssistantAssignmentRun.COST_SETTLED, 4_900_000L, "USD");   // $4.90
        AssistantAssignmentRun quiet = running(93, List.of());
        // deepseek-v4-flash input $0.21/M × 1.1: 1,200,000 tokens ≈ $0.277 → $5.177 > $5.00
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP, spendGuard(a, quiet).check("conv-93", 1_200_000, "deepseek/deepseek-v4-flash"),
                "one request that alone would pass the cap is not sent");
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO, spendGuard(a, quiet).check("conv-93", 100_000, "deepseek/deepseek-v4-flash"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("花费闸：没有厂商实扣的行按 token 全价；本机没有汇率加价时按美元 × 1.5，绝不往低算")
    void withoutProviderCostTheTokenEstimateIsUsedAndWithoutARateTheFallbackFactor() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        TokenUsage tokens = reported(1_000_000, 900_000, 20_000, null);
        AssistantAssignmentRun r = running(95, List.of(tokens));
        long expected = tokenMicros(tokens, USD_MARGIN);
        assertEquals(expected, cost.runSpentMicros(r, "USD").longValue(), "full-price token estimate × factor");
        when(prices.currentRate()).thenReturn(null);
        BigDecimal usd = flashUsd(1_000_000, 20_000);
        assertEquals(usd.multiply(BigDecimal.valueOf(1_000_000)).multiply(new BigDecimal("1.5")).setScale(0, java.math.RoundingMode.CEILING).longValue(),
                cost.runSpentMicros(r, "USD").longValue(), "no rate: × 1.5, higher than the 1.1 margin");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 R17-1：不经 AWD 账户的运行（本机、自带密钥）不判花费，模型在不在价目表里都照常跑")
    void aRunNotDispatchedOnThePlatformSkipsTheSpendGuard() {
        AssistantAssignment a = assignment("USD", 500);
        AssistantAssignmentRun r = running(96, List.of());
        r.setPlatformDispatch(false);
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO, spendGuard(a, r).check("conv-96", 5_000_000, "llama3.2:3b"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 R17-2 C：下一次请求往高里估——中文每字 1.5 个 token、输入按写缓存 1.25 倍、加 8000 个输出 token")
    void theNextRequestIsEstimatedHigh() {
        assertEquals(150, com.checkba.service.ai.AssignmentSpendGuard.estimateTokens("合".repeat(100)));
        assertEquals(25, com.checkba.service.ai.AssignmentSpendGuard.estimateTokens("a".repeat(100)));
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        // deepseek-v4-flash: $0.21 in / $0.56 out per M; 1,000,000 in × 1.25 + 8,000 out, × 1.1
        BigDecimal in = flashUsd(1_000_000, 0);
        BigDecimal out = flashUsd(0, 8_000);
        long expected = in.multiply(new BigDecimal("1.25")).add(out).multiply(BigDecimal.valueOf(1_000_000))
                .multiply(new BigDecimal("1.1")).setScale(0, java.math.RoundingMode.CEILING).longValue();
        assertEquals(expected, cost.nextRequestMicros(1_000_000, 8_000, "deepseek/deepseek-v4-flash", "USD").longValue());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 R17-2 B + F17-2：已花 + 下一次请求会到单次上限就收起读取；本月剩得少时上限是剩下的一半；第一轮不收")
    void levelOneFiresBeforeTheCeilingAndHonoursTheMonthsHeadroom() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        AssistantAssignment a = assignment("USD", 500);
        // $0.80 spent, next ≈ $0.58 (2M tokens × 1.25 × $0.21/M + 8k output, × 1.1): $1.38 ≥ $1.00 → draft now
        AssistantAssignmentRun near = running(97, List.of(reported(1000, 0, 100, "0.7273")));   // × 1.1 = $0.80
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP_READING,
                spendGuard(a, near).check("conv-97", 2_000_000, "deepseek/deepseek-v4-flash"));
        // $4.40 already this month: headroom $0.60, ceiling $0.30; $0.25 spent + next pushes past it, the cap is not reached
        monthRuns.clear();
        run(98, AssistantAssignmentRun.COST_SETTLED, 4_400_000L, "USD");
        AssistantAssignmentRun tight = running(99, List.of(reported(1000, 0, 100, "0.2273")));   // × 1.1 = $0.25
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP_READING,
                spendGuard(a, tight).check("conv-99", 500_000, "deepseek/deepseek-v4-flash"));
        // round 1 (nothing spent): no drafting from nothing; only level 2 applies
        AssistantAssignmentRun fresh = running(100, List.of());
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO,
                spendGuard(a, fresh).check("conv-100", 400_000, "deepseek/deepseek-v4-flash"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G3：每一轮之前留出一轮写稿——已花 + 这一轮 + 同样大的写稿轮到了单次上限，这一轮就写稿")
    void theRoundCheckReservesADraftingRound() {
        when(prices.currentRate()).thenReturn(USD_MARGIN);
        AssistantAssignment a = assignment("USD", 500);
        // $0.80 spent; next ≈ $0.12 (400k tokens × 1.25 × $0.21/M + 8k output, × 1.1): $0.92 alone fits the $1.00 ceiling,
        // but this round plus a drafting round of the same size ($1.04) does not
        AssistantAssignmentRun near = running(101, List.of(reported(1000, 0, 100, "0.7273")));
        com.checkba.service.ai.AssignmentSpendGuard g = spendGuard(a, near);
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.GO,
                g.check("conv-101", 400_000, com.checkba.service.ai.AssignmentSpendGuard.OUTPUT_ALLOWANCE_TOKENS, "deepseek/deepseek-v4-flash", false));
        assertEquals(com.checkba.service.ai.AssignmentSpendGuard.Verdict.STOP_READING,
                g.check("conv-101", 400_000, com.checkba.service.ai.AssignmentSpendGuard.OUTPUT_ALLOWANCE_TOKENS, "deepseek/deepseek-v4-flash", true));
    }
}
