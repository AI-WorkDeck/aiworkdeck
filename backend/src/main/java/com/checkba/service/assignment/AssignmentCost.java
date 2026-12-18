// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.PlatformUsageAccountant;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.TurnCostService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 交办的花费（dev-board#2509）。每次运行独占一个对话，所以按对话归集：
 * 平台通道取网站结算后的实扣（{@link TurnCostService}，或对账后的 token_usage × 汇率 × 加价），结算前是 PENDING，
 * 绝不显示成 0；自带密钥按 token_usage 的估算值，标 ESTIMATE。月上限按账户币种，默认 5 美元或 30 元。
 */
@Component
public class AssignmentCost {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssignmentCost.class);
    static final Duration SETTLE_WINDOW = Duration.ofHours(48);
    static final Duration NO_USAGE_GRACE = Duration.ofMinutes(10);

    public record Money(long cents, String currency, boolean pending, boolean estimate) {}

    private final AssistantAssignmentRunRepository runs;
    private final TokenUsageRepository usage;
    private final TurnCostService turnCost;
    private final ModelPriceDisplayService prices;
    private final TokenUsageService tokenUsage;
    private final Clock clock;
    private final ExecutorService refresher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "assignment-cost");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean refreshing = new AtomicBoolean();

    @Autowired
    public AssignmentCost(AssistantAssignmentRunRepository runs, TokenUsageRepository usage,
                          TurnCostService turnCost, ModelPriceDisplayService prices, TokenUsageService tokenUsage) {
        this(runs, usage, turnCost, prices, tokenUsage, Clock.systemDefaultZone());
    }

    AssignmentCost(AssistantAssignmentRunRepository runs, TokenUsageRepository usage, TurnCostService turnCost,
                   ModelPriceDisplayService prices, TokenUsageService tokenUsage, Clock clock) {
        this.runs = runs;
        this.usage = usage;
        this.turnCost = turnCost;
        this.prices = prices;
        this.tokenUsage = tokenUsage;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- cap

    /** 账户币种：网站报 CNY 就是人民币，其余（含取不到）按美元。 */
    public String accountCurrency() {
        ModelPriceDisplayService.ChargedRate rate = rate();
        return rate != null && "CNY".equals(rate.currency()) ? "CNY" : "USD";
    }

    public long defaultCapCents(String currency) {
        return "CNY".equals(currency) ? 3000L : 500L;
    }

    /** 确认卡上的「$5.00」/「¥30.00」。 */
    public String defaultCapLabel() {
        String currency = accountCurrency();
        return AssignmentConfirmation.capLabel(defaultCapCents(currency), currency);
    }

    // ---------------------------------------------------------------- month to date

    /** 本月已花 = 已结算金额 + 未结算运行按 token 估算的金额，折成上限的币种。 */
    public Money monthSpent(AssistantAssignment a, LocalDateTime now) {
        LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        String currency = a.getCapCurrency() == null ? "USD" : a.getCapCurrency();
        ModelPriceDisplayService.ChargedRate rate = rate();
        BigDecimal micros = BigDecimal.ZERO;
        boolean pending = false;
        boolean estimate = false;
        for (AssistantAssignmentRun r : runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(a.getId(), since)) {
            String state = r.getCostState();
            if (AssistantAssignmentRun.COST_SETTLED.equals(state) || AssistantAssignmentRun.COST_ESTIMATE.equals(state)) {
                if (r.getCostMicros() != null) micros = micros.add(convert(BigDecimal.valueOf(r.getCostMicros()),
                        r.getCostCurrency(), currency, rate));
                estimate |= AssistantAssignmentRun.COST_ESTIMATE.equals(state);
            } else if (AssistantAssignmentRun.COST_PENDING.equals(state)) {
                pending = true;
                Estimated e = estimate(rows(r), rate);
                micros = micros.add(convert(e.micros(), e.currency(), currency, rate));
            }
        }
        return new Money(centsOf(micros), currency, pending, estimate || pending);
    }

    // ---------------------------------------------------------------- per run

    /** 结算一条已结束的运行；只动 PENDING 的。 */
    public void settle(AssistantAssignmentRun r) {
        if (!AssistantAssignmentRun.COST_PENDING.equals(r.getCostState()) || r.getFinishedAt() == null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        List<TokenUsage> rows = rows(r);
        if (rows.isEmpty()) {
            if (r.getConversationId() == null || r.getFinishedAt().plus(NO_USAGE_GRACE).isBefore(now)) {
                runs.updateCost(r.getId(), AssistantAssignmentRun.COST_NONE, null, null);
            }
            return;
        }
        boolean platform = rows.stream().anyMatch(t -> PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource()));
        ModelPriceDisplayService.ChargedRate rate = rate();
        if (!platform) {
            Estimated e = estimate(rows, null);
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_ESTIMATE, e.micros().longValue(), e.currency());
            return;
        }
        Map<String, Object> charged = turnCost == null || r.getAgentRunId() == null ? Map.of()
                : safeTurnCost(r);
        if (Boolean.TRUE.equals(charged.get("available")) && number(charged.get("pending")) == 0
                && number(charged.get("calls")) > 0) {
            String currency = "CNY".equals(charged.get("currency")) ? "CNY" : "USD";
            long micros = charged.get("micros") != null ? number(charged.get("micros")) : number(charged.get("cents")) * 10_000L;
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, micros, currency);
            return;
        }
        boolean reconciled = rows.stream().allMatch(t -> !PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource())
                || t.getCost() != null);
        if (reconciled && rate != null) {
            BigDecimal total = BigDecimal.ZERO;
            for (TokenUsage t : rows) {
                if (t.getCost() == null) continue;
                total = total.add(t.getCost().multiply(BigDecimal.valueOf(rate.factor())).setScale(2, RoundingMode.CEILING));
            }
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED,
                    total.multiply(BigDecimal.valueOf(1_000_000)).longValue(), rate.currency());
            return;
        }
        if (r.getFinishedAt().plus(SETTLE_WINDOW).isBefore(now)) {
            Estimated e = estimate(rows, rate);
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_ESTIMATE, e.micros().longValue(), e.currency());
        }
    }

    /** 轻量刷新：把还在 PENDING 的运行逐条结算一次。 */
    public void refreshRecent() {
        LocalDateTime since = LocalDateTime.now(clock).minusDays(31);
        for (AssistantAssignmentRun r : runs.findByCostStateAndFinishedAtGreaterThanEqual(AssistantAssignmentRun.COST_PENDING, since)) {
            try {
                settle(r);
            } catch (RuntimeException e) {
                log.debug("[Assignment] cost refresh failed for run {}: {}", r.getId(), e.toString());
            }
        }
    }

    /** 不占调用线程：结算要问网站，可能要几秒。 */
    public void refreshRecentAsync() {
        if (!refreshing.compareAndSet(false, true)) return;
        try {
            refresher.execute(() -> {
                try { refreshRecent(); } finally { refreshing.set(false); }
            });
        } catch (RuntimeException e) {
            refreshing.set(false);
        }
    }

    /** 回报里的 cost：{state, cents, currency}；未结算与无花费时 cents 为 null。 */
    public static Map<String, Object> view(AssistantAssignmentRun r) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        String state = r.getCostState() == null ? AssistantAssignmentRun.COST_NONE : r.getCostState();
        m.put("state", state);
        boolean known = AssistantAssignmentRun.COST_SETTLED.equals(state) || AssistantAssignmentRun.COST_ESTIMATE.equals(state);
        m.put("cents", known && r.getCostMicros() != null ? centsOf(BigDecimal.valueOf(r.getCostMicros())) : null);
        m.put("currency", known ? r.getCostCurrency() : null);
        return m;
    }

    // ---------------------------------------------------------------- helpers

    private record Estimated(BigDecimal micros, String currency) {}

    /** 按 token 估算。平台通道折成账户币种并乘加价；自带密钥是厂商美元价。 */
    private Estimated estimate(List<TokenUsage> rows, ModelPriceDisplayService.ChargedRate rate) {
        BigDecimal usd = BigDecimal.ZERO;
        boolean platform = false;
        for (TokenUsage t : rows) {
            platform |= PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource());
            BigDecimal cost = t.getCost();
            if (cost == null && tokenUsage != null) {
                cost = tokenUsage.calculateCost(t.getModel(), t.getPromptTokens() == null ? 0 : t.getPromptTokens(),
                        t.getCompletionTokens() == null ? 0 : t.getCompletionTokens());
            }
            if (cost != null) usd = usd.add(cost);
        }
        BigDecimal micros = usd.multiply(BigDecimal.valueOf(1_000_000));
        if (platform && rate != null) {
            return new Estimated(micros.multiply(BigDecimal.valueOf(rate.factor())).setScale(0, RoundingMode.CEILING),
                    rate.currency());
        }
        return new Estimated(micros.setScale(0, RoundingMode.CEILING), "USD");
    }

    private List<TokenUsage> rows(AssistantAssignmentRun r) {
        return r.getConversationId() == null ? List.of() : usage.findByConversationId(r.getConversationId());
    }

    private static BigDecimal convert(BigDecimal micros, String from, String to, ModelPriceDisplayService.ChargedRate rate) {
        if (from == null || to == null || from.equals(to) || rate == null || !"CNY".equals(rate.currency())) return micros;
        if ("USD".equals(from) && "CNY".equals(to)) return micros.multiply(BigDecimal.valueOf(rate.exchangeRate()));
        if ("CNY".equals(from) && "USD".equals(to)) {
            return micros.divide(BigDecimal.valueOf(rate.exchangeRate()), 0, RoundingMode.CEILING);
        }
        return micros;
    }

    static long centsOf(BigDecimal micros) {
        return micros.divide(BigDecimal.valueOf(10_000), 0, RoundingMode.CEILING).longValue();
    }

    private Map<String, Object> safeTurnCost(AssistantAssignmentRun r) {
        try {
            Map<String, Object> m = turnCost.turnCost(r.getUserId(), r.getConversationId(), r.getAgentRunId());
            return m == null ? Map.of() : m;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private ModelPriceDisplayService.ChargedRate rate() {
        if (prices == null) return null;
        try {
            return prices.currentRate();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long number(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
