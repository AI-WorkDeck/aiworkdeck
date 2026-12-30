// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.IntlPlatformPrices;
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
 * 平台通道取网站结算后的实扣（{@link TurnCostService}，记 SETTLED）；网站答不上时用对账后的 token_usage × 汇率 × 加价，
 * 记 ESTIMATE。结算前是 PENDING，绝不显示成 0；自带密钥按 token_usage 的估算值，标 ESTIMATE。
 * 月上限按账户币种，默认 5 美元或 30 元；花费算不出时上限闸按「算不出」暂停（{@link #capBlock}）。
 */
@Component
public class AssignmentCost {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssignmentCost.class);
    static final Duration SETTLE_WINDOW = Duration.ofHours(48);
    static final Duration NO_USAGE_GRACE = Duration.ofMinutes(10);
    /** 网站完全不答时，一次运行的未知费用最多挡住交办这么久（协调方规则 a）。 */
    static final Duration NO_ANSWER_HOLD = Duration.ofHours(1);
    /** 只在回报的 cost.state 里出现：可能计费了、但还算不出（见 {@link #view(AssistantAssignmentRun, LocalDateTime)}）。 */
    public static final String COST_UNKNOWN_VIEW = AssistantAssignmentRun.COST_UNKNOWN;

    /** unknown：本月花费有一部分算不出（见 {@link #monthSpent}），cents 只是算得出的那部分，不能当全额。 */
    public record Money(long cents, String currency, boolean pending, boolean estimate, boolean unknown, int unconfirmedRuns) {
        public Money(long cents, String currency, boolean pending, boolean estimate, boolean unknown) {
            this(cents, currency, pending, estimate, unknown, 0);
        }
        public Money(long cents, String currency, boolean pending, boolean estimate) {
            this(cents, currency, pending, estimate, false);
        }
    }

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

    /** 平台模型目录（带每个可选模型的价钱）：待对账的平台用量先按它估（复审 B）。可空：测试与非桌面。 */
    private volatile com.checkba.service.ai.PlatformModelCatalog catalog;

    @Autowired(required = false)
    void setCatalog(com.checkba.service.ai.PlatformModelCatalog catalog) {
        this.catalog = catalog;
    }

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

    /**
     * 本月已花 = 已结算 / 估算金额 + 未结算运行按 token 估算的金额，折成上限的币种。
     * <b>算不出就说算不出</b>（dev-board#2509 复审 4）：币种不同而取不到汇率、模型不在价目表、
     * 平台通道的估算取不到加价系数——这几种都把 {@code unknown} 置真，绝不按 1:1 折算或按 0 计。
     * {@code cents} 此时只是能算出来的那部分。
     */
    public Money monthSpent(AssistantAssignment a, LocalDateTime now) {
        LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        return monthSpent(a, runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(a.getId(), since), rate());
    }

    /**
     * 几件交办（同一用户）本月已花之和（dev-board#2588，助理页的汇总）：每件的口径就是 {@link #monthSpent}，运行一次查出、不逐件查。
     * 各件按分相加，与列表里一行行的数对得上；上限币种不一时折成账户币种，折不了的那件不计入 cents 并把 unknown 置真。
     */
    public Map<Long, Money> monthSpentByAssistant(Long userId, List<AssistantAssignment> list, LocalDateTime now) {
        LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        ModelPriceDisplayService.ChargedRate rate = rate();
        Map<Long, List<AssistantAssignmentRun>> byAssignment = runs.findByUserIdAndQueuedAtGreaterThanEqual(userId, since).stream()
                .collect(java.util.stream.Collectors.groupingBy(AssistantAssignmentRun::getAssignmentId));
        Map<Long, List<Money>> parts = new java.util.HashMap<>();
        for (AssistantAssignment a : list) {
            if (a.getAssistantId() == null) continue;
            parts.computeIfAbsent(a.getAssistantId(), k -> new java.util.ArrayList<>())
                    .add(monthSpent(a, byAssignment.getOrDefault(a.getId(), List.of()), rate));
        }
        Map<Long, Money> out = new java.util.HashMap<>();
        parts.forEach((assistantId, monies) -> out.put(assistantId, sum(monies, rate)));
        return out;
    }

    private Money sum(List<Money> monies, ModelPriceDisplayService.ChargedRate rate) {
        String first = monies.get(0).currency();
        String currency = monies.stream().allMatch(m -> first.equals(m.currency())) ? first : accountCurrency();
        BigDecimal micros = BigDecimal.ZERO;
        boolean pending = false;
        boolean estimate = false;
        boolean unknown = false;
        int unconfirmed = 0;
        for (Money m : monies) {
            BigDecimal part = m.cents() == 0 ? BigDecimal.ZERO
                    : convert(BigDecimal.valueOf(m.cents()).multiply(BigDecimal.valueOf(10_000)), m.currency(), currency, rate);
            if (part == null) unknown = true;
            else micros = micros.add(part);
            pending |= m.pending();
            estimate |= m.estimate();
            unknown |= m.unknown();
            unconfirmed += m.unconfirmedRuns();
        }
        return new Money(centsOf(micros), currency, pending, estimate, unknown, unconfirmed);
    }

    private Money monthSpent(AssistantAssignment a, List<AssistantAssignmentRun> monthRuns, ModelPriceDisplayService.ChargedRate rate) {
        String currency = a.getCapCurrency() == null ? "USD" : a.getCapCurrency();
        BigDecimal micros = BigDecimal.ZERO;
        boolean pending = false;
        boolean estimate = false;
        boolean unknown = false;
        int unconfirmed = 0;
        BigDecimal standIn = standInMicros(a);
        for (AssistantAssignmentRun r : monthRuns) {
            Part part = classify(r, currency, rate);
            pending |= AssistantAssignmentRun.COST_PENDING.equals(r.getCostState());
            estimate |= AssistantAssignmentRun.COST_ESTIMATE.equals(r.getCostState());
            switch (part.kind()) {
                case KNOWN -> micros = micros.add(part.micros());
                case UNKNOWN -> {
                    // 费用不明、已接受的（1 小时没答 / 律师亲手恢复 / 48 小时窗口过了）：按上限的五分之一暂记（协调方规则 1），
                    // 实数到了就换成实数；没接受的让上限闸按「算不出」挡着
                    if (accepted(r) || AssistantAssignmentRun.COST_UNKNOWN.equals(r.getCostState())) {
                        micros = micros.add(frozenStandIn(r, standIn, currency, rate));
                        unconfirmed++;
                    } else {
                        unknown = true;
                    }
                }
                case NONE -> { }
            }
        }
        return new Money(centsOf(micros), currency, pending, estimate || pending || unconfirmed > 0, unknown, unconfirmed);
    }

    // ---------------------------------------------------------------- during a run (spend guard)

    /**
     * 单次运行的花费上限的下限（dev-board#2509 花费闸第一级）：上限的五分之一太小时（月上限可以低到 1.00），用这个数。
     * 一次读三份文件的正常运行实测含加价约 $0.04–0.08；USD 取 $0.20（月上限 $1.00 时恰好等于五分之一），
     * 人民币取 ¥1.50（月上限可低到 ¥1，五分之一 ¥0.20 连一次正常运行都不够）。
     */
    static final long RUN_CEILING_FLOOR_USD_CENTS = 20;
    static final long RUN_CEILING_FLOOR_CNY_CENTS = 150;
    /** 本机此刻没有汇率与加价时的保守系数（按美元算，往高里估）。 */
    static final BigDecimal FALLBACK_FACTOR = new BigDecimal("1.5");

    /** 这次运行最多花多少（上限币种的微单位）：max(月上限的五分之一, 下限)，不超过月上限。 */
    /** 单次下限（按上限币种的分）：本月剩下的不到它就不开跑。 */
    static long runFloorCents(AssistantAssignment a) {
        return "CNY".equals(a.getCapCurrency()) ? RUN_CEILING_FLOOR_CNY_CENTS : RUN_CEILING_FLOOR_USD_CENTS;
    }

    static BigDecimal runCeilingMicros(AssistantAssignment a) {
        long cap = a.getCapCents() == null ? 0 : a.getCapCents();
        long floor = "CNY".equals(a.getCapCurrency()) ? RUN_CEILING_FLOOR_CNY_CENTS : RUN_CEILING_FLOOR_USD_CENTS;
        long cents = Math.min(cap, Math.max((cap + 4) / 5, floor));
        return BigDecimal.valueOf(cents).multiply(BigDecimal.valueOf(10_000));
    }

    /**
     * 本月除这次运行以外已花（上限币种的微单位），与 {@link #monthSpent} 同一口径；算不出、还没接受的那几次按 0
     * （它们若在开跑前就在，上限闸已经按「算不出」挡住了这次运行）。
     */
    BigDecimal monthOthersMicros(AssistantAssignment a, LocalDateTime now, Long excludeRunId) {
        LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        String currency = a.getCapCurrency() == null ? "USD" : a.getCapCurrency();
        ModelPriceDisplayService.ChargedRate rate = rate();
        BigDecimal micros = BigDecimal.ZERO;
        BigDecimal standIn = standInMicros(a);
        for (AssistantAssignmentRun r : runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(a.getId(), since)) {
            if (r.getId() != null && r.getId().equals(excludeRunId)) continue;
            Part part = classify(r, currency, rate);
            if (part.kind() == PartKind.KNOWN) micros = micros.add(part.micros());
            else if (part.kind() == PartKind.UNKNOWN && (accepted(r) || AssistantAssignmentRun.COST_UNKNOWN.equals(r.getCostState()))) {
                micros = micros.add(frozenStandIn(r, standIn, currency, rate));
            }
        }
        return micros;
    }

    /**
     * 这次运行到现在花了多少（上限币种的微单位，往高里估）：平台用量行有厂商实扣就按实扣 × 汇率 × 加价，没有的按 token 全价；
     * 本机没有汇率与加价时按美元 × {@link #FALLBACK_FACTOR}。算不出（模型哪个价目表里都没有，或折不成上限币种）返回 null。
     */
    BigDecimal runSpentMicros(AssistantAssignmentRun r, String currency) {
        List<TokenUsage> billed = platformRows(rows(r));
        if (billed.isEmpty()) return BigDecimal.ZERO;
        ModelPriceDisplayService.ChargedRate rate = rate();
        Estimated e = estimate(billed, rate);
        if (e != null) return convert(e.micros(), e.currency(), currency, rate);
        BigDecimal usd = BigDecimal.ZERO;
        for (TokenUsage t : billed) {
            BigDecimal one = reportedCharge(t) ? t.getProviderCost() : rowUsd(t);
            if (one == null) return null;
            usd = usd.add(one);
        }
        return convert(usd.multiply(BigDecimal.valueOf(1_000_000)).multiply(FALLBACK_FACTOR).setScale(0, RoundingMode.CEILING),
                "USD", currency, rate);
    }

    /** 即将发出的一次请求光输入就要花多少（上限币种的微单位，不打缓存折扣）；算不出返回 null。 */
    BigDecimal nextRequestMicros(long promptTokens, String modelId, String currency) {
        return nextRequestMicros(promptTokens, 0, modelId, currency);
    }

    /**
     * 即将发出的一次请求最多花多少（上限币种的微单位），往高里估（复审 17 R17-2 C）：输入按写入缓存的价（输入价 ×
     * {@link #CACHE_WRITE_SHARE}），再加 outputTokens 的输出价。算不出返回 null。
     */
    BigDecimal nextRequestMicros(long promptTokens, long outputTokens, String modelId, String currency) {
        if (promptTokens <= 0 && outputTokens <= 0) return BigDecimal.ZERO;
        int tokens = (int) Math.min(Integer.MAX_VALUE, Math.max(0, promptTokens));
        int out = (int) Math.min(Integer.MAX_VALUE, Math.max(0, outputTokens));
        BigDecimal input = catalogUsd(modelId, tokens, 0);
        BigDecimal output = catalogUsd(modelId, 0, out);
        if (input == null || output == null) {
            input = platformTableUsd(modelId, tokens, tokens, 0);
            output = platformTableUsd(modelId, tokens, 0, out);
        }
        if ((input == null || output == null) && tokenUsage != null && modelId != null && AllowedModels.fromId(modelId) != null) {
            input = tokenUsage.calculateCost(modelId, tokens, 0);
            output = tokenUsage.calculateCost(modelId, tokens, out).subtract(input);   // 分档按这次的输入取
        }
        if (input == null || output == null) return null;
        BigDecimal usd = input.multiply(CACHE_WRITE_SHARE).add(output);
        ModelPriceDisplayService.ChargedRate rate = rate();
        BigDecimal factor = factor(rate);
        BigDecimal micros = usd.multiply(BigDecimal.valueOf(1_000_000));
        if (factor != null) {
            return convert(micros.multiply(factor).setScale(0, RoundingMode.CEILING), "CNY".equals(rate.currency()) ? "CNY" : "USD", currency, rate);
        }
        return convert(micros.multiply(FALLBACK_FACTOR).setScale(0, RoundingMode.CEILING), "USD", currency, rate);
    }

    /**
     * 这次运行的暂记额：第一次计入时按当时上限的五分之一定下来并存在运行行上（复审 F1），之后不随上限变。
     * 存的币种与上限不同（极少：改了账户币种）时按汇率折；折不了就按现在的五分之一。
     */
    private BigDecimal frozenStandIn(AssistantAssignmentRun r, BigDecimal current, String currency,
                                     ModelPriceDisplayService.ChargedRate rate) {
        if (r.getStandInMicros() == null) {
            runs.freezeStandIn(r.getId(), current.longValue(), currency);
            r.setStandInMicros(current.longValue());
            r.setStandInCurrency(currency);
            return current;
        }
        BigDecimal frozen = convert(BigDecimal.valueOf(r.getStandInMicros()), r.getStandInCurrency(), currency, rate);
        return frozen == null ? current : frozen;
    }

    /** 一次费用不明的运行暂记多少：上限的五分之一（向上取整，上限币种）——一个月最多放过五次没确认的运行。 */
    static BigDecimal standInMicros(AssistantAssignment a) {
        long cap = a.getCapCents() == null ? 0 : a.getCapCents();
        return BigDecimal.valueOf((cap + 4) / 5).multiply(BigDecimal.valueOf(10_000));
    }

    enum PartKind { KNOWN, UNKNOWN, NONE }

    record Part(PartKind kind, BigDecimal micros) {
        static final Part NONE = new Part(PartKind.NONE, BigDecimal.ZERO);
        static final Part UNKNOWN = new Part(PartKind.UNKNOWN, null);
    }

    /**
     * 这次运行在上限里算多少——唯一的判定（复审 R4-3：monthSpent 与 acceptUnknown 都用它）：
     * KNOWN = 有数；UNKNOWN = 花了但不知道多少；NONE = 不计（没花、不经 AWD 账户、还在跑的本机调用）。
     */
    Part classify(AssistantAssignmentRun r, String currency, ModelPriceDisplayService.ChargedRate rate) {
        String state = r.getCostState();
        if (AssistantAssignmentRun.COST_SETTLED.equals(state) || AssistantAssignmentRun.COST_ESTIMATE.equals(state)) {
            BigDecimal part = r.getCostMicros() == null ? null
                    : convert(BigDecimal.valueOf(r.getCostMicros()), r.getCostCurrency(), currency, rate);
            return part == null ? Part.UNKNOWN : new Part(PartKind.KNOWN, part);
        }
        if (AssistantAssignmentRun.COST_UNKNOWN.equals(state)) return Part.UNKNOWN;
        if (!AssistantAssignmentRun.COST_PENDING.equals(state)) return Part.NONE;
        List<TokenUsage> all = rows(r);
        // 交出去了、却一行用量都没记下（被取消 / 被打断）：算不出，绝不按 0（复审 N1）
        if (all.isEmpty()) return r.getConversationId() != null ? Part.UNKNOWN : Part.NONE;
        // 不经 AWD 账户的用量不算进上限（协调方规则 A）：只估平台那部分。一行平台用量都没有时：
        // 开跑时走的是平台通道的，按算不出（复审 R4 / 规则 5，用量行的来源是收尾时才读的设置，可能记错）；
        // 否则还在跑的按 0，已经结束、还没下「不计费」结论的按算不出（复审 R3-1）
        List<TokenUsage> billed = platformRows(all);
        if (billed.isEmpty()) return r.getFinishedAt() != null ? Part.UNKNOWN : Part.NONE;
        Estimated e = estimate(billed, rate);
        BigDecimal part = e == null ? null : convert(e.micros(), e.currency(), currency, rate);
        return part == null ? Part.UNKNOWN : new Part(PartKind.KNOWN, part);
    }

    static boolean platformDispatch(AssistantAssignmentRun r) {
        return Boolean.TRUE.equals(r.getPlatformDispatch());
    }

    /**
     * 开跑前的上限闸：null = 可以跑；{@link AssignmentTexts#CAP} = 已知花费到了上限；
     * {@link AssignmentTexts#COST_UNKNOWN} = 本月花费算不出，按「不能确认没超」处理（fail closed）。
     * 算不出时先就地结算一遍已结束的运行再判，免得刚跑完、网站还没回话的那次把交办白白停掉。
     */
    public String capBlock(AssistantAssignment a, LocalDateTime now) {
        Money m = monthSpent(a, now);
        if (m.unknown()) {
            LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
            for (AssistantAssignmentRun r : runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(a.getId(), since)) {
                if (AssistantAssignmentRun.COST_PENDING.equals(r.getCostState()) && r.getFinishedAt() != null) {
                    try {
                        settle(r);
                    } catch (RuntimeException e) {
                        log.debug("[Assignment] cost settle before cap check failed for run {}: {}", r.getId(), e.toString());
                    }
                }
            }
            m = monthSpent(a, now);
        }
        if (a.getCapCents() != null && m.cents() >= a.getCapCents()) return AssignmentTexts.CAP;
        if (m.unknown()) return AssignmentTexts.COST_UNKNOWN;
        // 本月剩下的不到单次下限（$0.20 / ¥1.50）：不开跑（复审 17 跟进 G2），不调模型、不计费
        // 上限本身低于下限（¥1 的上限）时按上限算，否则一次都跑不了
        if (a.getCapCents() != null && a.getCapCents() - m.cents() < Math.min(runFloorCents(a), a.getCapCents())) {
            return AssignmentTexts.CAP_LOW;
        }
        return null;
    }

    // ---------------------------------------------------------------- per run

    /**
     * 结算一条已结束的运行；只动 PENDING 的。
     * <ul>
     *   <li>先问网站（{@link TurnCostService}，按本轮标记逐次结算，不会串到别的对话）：结清且有调用 → SETTLED；
     *       结清且零调用、本机也没有 token 记录 → NONE；网站说还有未结的 → 等。</li>
     *   <li>本机没有 token 记录、网站也答不上：过了 {@link #NO_USAGE_GRACE} 才记 NONE（这一轮没有一次模型调用落账）。</li>
     *   <li>平台通道、网站答不上：用对账后的 token_usage（账户累计消费的差分）先求和、乘汇率与加价、只取整一次，
     *       记 ESTIMATE——差分在两轮同时跑时可能互相串账，所以它不是实扣。</li>
     *   <li>自带密钥：按价目表估算，记 ESTIMATE。模型不在价目表里就一直 PENDING（界面「结算中」，上限闸按算不出处理）。</li>
     * </ul>
     */
    public void settle(AssistantAssignmentRun r) {
        if (!AssistantAssignmentRun.COST_PENDING.equals(r.getCostState()) || r.getFinishedAt() == null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        List<TokenUsage> rows = rows(r);
        Map<String, Object> charged = turnCost == null || r.getAgentRunId() == null || r.getConversationId() == null
                ? Map.of() : safeTurnCost(r);
        boolean gatewayKnows = Boolean.TRUE.equals(charged.get("available"));
        boolean gatewaySettled = gatewayKnows && number(charged.get("pending")) == 0;
        if (gatewaySettled && number(charged.get("calls")) > 0) {
            String currency = "CNY".equals(charged.get("currency")) ? "CNY" : "USD";
            long micros = charged.get("micros") != null ? number(charged.get("micros")) : number(charged.get("cents")) * 10_000L;
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, micros, currency);
            return;
        }
        if (rows.isEmpty()) {
            // 没有用量记录（复审 N1 / 2）：没交出去，或网站确认零调用 → NONE；
            // 网站答不上就一直算「不知道」（上限按算不出处理），过了 SETTLE_WINDOW 仍答不上，收成 UNKNOWN 终态：
            // 回报照样写「费用未知」，但不再计入上限、不再挡住交办（否则网站永远不答，交办就永远停着）
            if (r.getConversationId() == null || gatewaySettled) {
                runs.updateCost(r.getId(), AssistantAssignmentRun.COST_NONE, null, null);
            } else if (passed(r.getFinishedAt(), SETTLE_WINDOW)) {
                runs.updateCost(r.getId(), AssistantAssignmentRun.COST_UNKNOWN, null, null);
            } else if (!gatewayKnows && !accepted(r) && passed(r.getFinishedAt(), NO_ANSWER_HOLD)) {
                // 网站一个小时都没答（协调方规则 a）：不再挡住交办，结算照常在后台试到 SETTLE_WINDOW；
                // 网站答了、只是说还在结（规则 b），照旧挡着
                runs.markCostAccepted(r.getId());
            }
            return;
        }
        boolean pastWindow = passed(r.getFinishedAt(), SETTLE_WINDOW);
        // 用量全部不经 AWD 账户（本机 Ollama 等）：不计费、不进上限；混合时只算平台那部分（协调方规则 A）。
        // 但网站还说这一轮有没结的扣费，就不能下「不计费」的结论（复审 R3-1：用量行的来源是收尾时才读的设置，
        // 中途换了通道或读设置失败会记错）：等它结清；过了窗口还没结，收成费用未知
        List<TokenUsage> billedRows = platformRows(rows);
        if (billedRows.isEmpty()) {
            // 开跑时走的是平台通道（规则 5）：不管用量行怎么写，都不下「不计费」的结论——网站确认零调用才是 NONE，
            // 否则按费用不明：一小时没答就不再挡（暂记五分之一上限），过了窗口收成 UNKNOWN
            if (platformDispatch(r)) {
                if (gatewaySettled) {
                    runs.updateCost(r.getId(), AssistantAssignmentRun.COST_NONE, null, null);
                } else if (pastWindow) {
                    runs.updateCost(r.getId(), AssistantAssignmentRun.COST_UNKNOWN, null, null);
                } else if (!gatewayKnows && !accepted(r) && passed(r.getFinishedAt(), NO_ANSWER_HOLD)) {
                    runs.markCostAccepted(r.getId());
                }
                return;
            }
            if (gatewayKnows && !gatewaySettled) {
                if (pastWindow) runs.updateCost(r.getId(), AssistantAssignmentRun.COST_UNKNOWN, null, null);
                return;
            }
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_NOT_BILLED, null, null);
            return;
        }
        rows = billedRows;
        ModelPriceDisplayService.ChargedRate rate = rate();
        // 网站答得上、只是还有未结的：等它结清，不拿差分顶替（存成 ESTIMATE 之后就不会再问网站了）
        if (gatewayKnows && !pastWindow) return;
        boolean reconciled = rows.stream().allMatch(t -> !PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource())
                || t.getCost() != null);
        Estimated e = rate == null ? null : estimate(rows, rate);
        if ((reconciled || pastWindow) && e != null) {
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_ESTIMATE, e.micros().longValue(), e.currency());
            return;
        }
        if (e != null) return;   // 估得出、只是还没对完账：照旧等
        // 估不出（没有汇率 / 模型哪个价目表里都没有，复审 R3-2）：过了窗口收成费用未知，不再挂成「结算中」；
        // 网站完全不答时，一小时后就不再挡住交办（协调方规则 a），结算照常在后台试
        if (pastWindow) {
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_UNKNOWN, null, null);
        } else if (!gatewayKnows && !accepted(r) && passed(r.getFinishedAt(), NO_ANSWER_HOLD)) {
            runs.markCostAccepted(r.getId());
        }
    }

    /** 从一个本地时间起真实过了多久超过 d（经时区换成瞬时，夏令时拨钟不误判，review 10）。 */
    private boolean passed(LocalDateTime from, Duration d) {
        return Duration.between(from.atZone(clock.getZone()).toInstant(), clock.instant()).compareTo(d) > 0;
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

    /**
     * 退出（复审 S1-B）：结算线程不再接新活、正在跑的那次打断，不在关库途中写运行行。
     * 只认根上下文的关闭（子上下文关闭不算退出）。
     */
    @org.springframework.context.event.EventListener(org.springframework.context.event.ContextClosedEvent.class)
    public void onContextClosed(org.springframework.context.event.ContextClosedEvent event) {
        if (event.getApplicationContext().getParent() != null) return;
        closing = true;
        refresher.shutdownNow();
    }

    private volatile boolean closing;

    /** 不占调用线程：结算要问网站，可能要几秒。 */
    public void refreshRecentAsync() {
        if (closing) return;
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
        return view(r, LocalDateTime.now());
    }

    /**
     * 显示用的成本状态。被打断 / 没开始就停的运行（FAILED）过了 {@link #NO_USAGE_GRACE} 还没结清，显示 UNKNOWN
     * （「费用未知」），不再一直显示「结算中」（走查 j）；库里仍是 PENDING，结算照常重试，结清后显示实数。
     * 没开过对话的失败在落库时就记为 NONE。
     */
    public static Map<String, Object> view(AssistantAssignmentRun r, LocalDateTime now) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        String state = r.getCostState() == null ? AssistantAssignmentRun.COST_NONE : r.getCostState();
        if (AssistantAssignmentRun.COST_PENDING.equals(state) && AssistantAssignmentRun.FAILED.equals(r.getStatus())
                && r.getFinishedAt() != null && elapsed(r.getFinishedAt(), now).compareTo(NO_USAGE_GRACE) > 0) {
            state = COST_UNKNOWN_VIEW;
        }
        m.put("state", state);
        boolean known = AssistantAssignmentRun.COST_SETTLED.equals(state) || AssistantAssignmentRun.COST_ESTIMATE.equals(state);
        m.put("cents", known && r.getCostMicros() != null ? centsOf(BigDecimal.valueOf(r.getCostMicros())) : null);
        m.put("currency", known ? r.getCostCurrency() : null);
        return m;
    }

    // ---------------------------------------------------------------- helpers

    static boolean accepted(AssistantAssignmentRun r) {
        return Boolean.TRUE.equals(r.getCostAccepted());
    }

    /**
     * 律师在「花费算不出」暂停时亲手恢复（协调方规则 c）：本月挡着上限闸的那几次（费用未知的）记为已接受，
     * 立刻不再挡，同一次运行不会再让交办停下。返回记下的条数。
     */
    public int acceptUnknown(AssistantAssignment a, LocalDateTime now) {
        LocalDateTime since = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        ModelPriceDisplayService.ChargedRate rate = rate();
        String currency = a.getCapCurrency() == null ? "USD" : a.getCapCurrency();
        int n = 0;
        for (AssistantAssignmentRun r : runs.findByAssignmentIdAndQueuedAtGreaterThanEqual(a.getId(), since)) {
            // 与 monthSpent 同一个判定（复审 R4-3）；网站说还在结的也接受（协调方规则 2），实数到了照样替换暂记
            if (!accepted(r) && classify(r, currency, rate).kind() == PartKind.UNKNOWN) {
                runs.markCostAccepted(r.getId());
                n++;
            }
        }
        return n;
    }

    /** 两个本地时间之间真实过了多久：经本机时区换成瞬时（夏令时拨钟不误判，复审 10）。 */
    static Duration elapsed(LocalDateTime from, LocalDateTime to) {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        return Duration.between(from.atZone(zone).toInstant(), to.atZone(zone).toInstant());
    }

    private record Estimated(BigDecimal micros, String currency) {}

    /**
     * 估算一次运行。平台通道的行：OpenRouter 在流末尾回报了本次实扣（{@code providerCost}，dev-board#2512）就用它 ×
     * 汇率 × 加价，逐行向上取整到微单位（与官网按次结算同一算法）；没回报的行照旧按 token 估（缓存输入按全价），先求和、只取整一次。
     * 平台通道折成账户币种并乘加价；本机此刻没有汇率与加价就整体算不出（返回 null），不往低里猜。
     * 自带密钥是厂商美元价。任何一行的价钱算不出（模型不在价目表）就整体算不出：返回 null，绝不按 0 计。
     */
    /**
     * 这一行能按厂商回报的实扣估：有值，且有 token 的行实扣必须大于 0（复审 12 R12-1：有 token 却是 0，按没收到处理，
     * 退回对账差分或 token 全价）。
     */
    static boolean reportedCharge(TokenUsage t) {
        BigDecimal c = t.getProviderCost();
        if (c == null) return false;
        if (c.signum() > 0) return true;
        int prompt = t.getPromptTokens() == null ? 0 : t.getPromptTokens();
        int completion = t.getCompletionTokens() == null ? 0 : t.getCompletionTokens();
        return c.signum() == 0 && prompt == 0 && completion == 0;
    }

    private Estimated estimate(List<TokenUsage> rows, ModelPriceDisplayService.ChargedRate rate) {
        BigDecimal usd = BigDecimal.ZERO;
        BigDecimal reportedMicros = BigDecimal.ZERO;   // 已乘汇率与加价
        boolean platform = false;
        BigDecimal factor = factor(rate);
        for (TokenUsage t : rows) {
            boolean platformRow = PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource());
            platform |= platformRow;
            if (platformRow && reportedCharge(t) && factor != null) {
                reportedMicros = reportedMicros.add(t.getProviderCost().multiply(BigDecimal.valueOf(1_000_000))
                        .multiply(factor).setScale(0, RoundingMode.CEILING));
                continue;
            }
            BigDecimal cost = rowUsd(t);
            if (cost == null) return null;
            usd = usd.add(cost);
        }
        BigDecimal micros = usd.multiply(BigDecimal.valueOf(1_000_000));
        if (platform) {
            if (factor == null) return null;
            return new Estimated(micros.multiply(factor).setScale(0, RoundingMode.CEILING).add(reportedMicros),
                    "CNY".equals(rate.currency()) ? "CNY" : "USD");
        }
        return new Estimated(micros.setScale(0, RoundingMode.CEILING), "USD");
    }

    /**
     * 命中提示缓存的输入按全价估（复审 9 R9-4）：估算只能偏高、不能偏低（上限闸靠它）。各家缓存读价从 1/10 到不打折都有，
     * 价目表里也没有按模型核实过的缓存读价，所以不打折。结清后一律换成实数。
     */
    static final BigDecimal CACHE_READ_SHARE = BigDecimal.ONE;
    /** 写入缓存按输入价的 1.25 倍（Anthropic / Qwen 显式缓存）。 */
    static final BigDecimal CACHE_WRITE_SHARE = new BigDecimal("1.25");

    /** 一行用量的美元金额；算不出返回 null。 */
    private BigDecimal rowUsd(TokenUsage t) {
        boolean platform = PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource());
        BigDecimal stored = t.getCost();
        // 平台行的 cost 是对账写进来的实扣差分；自带密钥行带正数的是厂商回执（决策辅助）
        if (stored != null && (platform || stored.signum() > 0)) return stored;
        int prompt = t.getPromptTokens() == null ? 0 : t.getPromptTokens();
        int completion = t.getCompletionTokens() == null ? 0 : t.getCompletionTokens();
        if (prompt == 0 && completion == 0) return BigDecimal.ZERO;
        BigDecimal share = inputShare(t, prompt);
        // 待对账的平台行先按平台目录的价钱估（桌面上能选的模型目录里都有价；复审 B），其次平台通道的价目表、静态价目表，都没有才算不出
        if (platform) {
            BigDecimal input = catalogUsd(t.getModel(), prompt, 0);
            BigDecimal output = catalogUsd(t.getModel(), 0, completion);
            if (input == null || output == null) {
                input = platformTableUsd(t.getModel(), prompt, prompt, 0);
                output = platformTableUsd(t.getModel(), prompt, 0, completion);
            }
            if (input != null && output != null) return input.multiply(share).add(output);
        }
        // 价目表里没有的模型：TokenUsageService 会回 0，这里不能信
        if (tokenUsage == null || AllowedModels.fromId(t.getModel()) == null) return null;
        // 分档按整段输入取（与 calculateCost 一致），再把输入那部分按缓存折扣缩小
        BigDecimal all = tokenUsage.calculateCost(t.getModel(), prompt, completion);
        BigDecimal input = tokenUsage.calculateCost(t.getModel(), prompt, 0);
        return input.multiply(share).add(all.subtract(input));
    }

    /**
     * 输入部分占全价的比例：(未命中 + 命中 × 1 + 写入 × 1.25) / 输入总数，不会小于 1。
     * 没回缓存字段的行（null）按全价——宁可估高，不当成命中。
     */
    static BigDecimal inputShare(TokenUsage t, int prompt) {
        if (prompt <= 0) return BigDecimal.ONE;
        long cached = Math.max(0, t.getCachedTokens() == null ? 0 : t.getCachedTokens());
        long written = Math.max(0, t.getCacheWriteTokens() == null ? 0 : t.getCacheWriteTokens());
        cached = Math.min(cached, prompt);
        written = Math.min(written, prompt - cached);
        long plain = prompt - cached - written;
        BigDecimal weighted = BigDecimal.valueOf(plain)
                .add(BigDecimal.valueOf(cached).multiply(CACHE_READ_SHARE))
                .add(BigDecimal.valueOf(written).multiply(CACHE_WRITE_SHARE));
        return weighted.divide(BigDecimal.valueOf(prompt), 12, RoundingMode.HALF_UP);
    }

    /** 内置价目表里最贵的单价（含长上下文档）：平台目录里没有核实过价钱的模型按它估。 */
    private static final double HIGHEST_INPUT = java.util.Arrays.stream(AllowedModels.values())
            .flatMap(m -> m.getPriceTiers().stream()).mapToDouble(AllowedModels.PriceTier::inputPricePerM).max().orElseThrow();
    private static final double HIGHEST_OUTPUT = java.util.Arrays.stream(AllowedModels.values())
            .flatMap(m -> m.getPriceTiers().stream()).mapToDouble(AllowedModels.PriceTier::outputPricePerM).max().orElseThrow();

    /**
     * 平台目录里这个模型的价钱折成美元（目录按人民币标价时用账户汇率换算）；目录里没有、或换算不了返回 null。
     * 价钱没核实过的（priceKnown=false）按最贵的内置单价与公开标价中较高的估：上限闸只能偏严，不能放行也不能当免费（dev-board#2835）。
     */
    private BigDecimal catalogUsd(String modelId, int prompt, int completion) {
        com.checkba.service.ai.PlatformModelCatalog c = catalog;
        if (c == null || modelId == null) return null;
        try {
            com.checkba.service.ai.PlatformModelCatalog.Catalog current = c.current();
            com.checkba.service.ai.PlatformModelCatalog.Model m = current.models().stream()
                    .filter(x -> modelId.equals(x.id())).findFirst().orElse(null);
            if (m == null) return null;
            double in = m.priceKnown() ? m.inputPricePerMillion() : Math.max(m.inputPricePerMillion(), HIGHEST_INPUT);
            double out = m.priceKnown() ? m.outputPricePerMillion() : Math.max(m.outputPricePerMillion(), HIGHEST_OUTPUT);
            BigDecimal amount = BigDecimal.valueOf(in).multiply(BigDecimal.valueOf(prompt))
                    .add(BigDecimal.valueOf(out).multiply(BigDecimal.valueOf(completion)))
                    .divide(BigDecimal.valueOf(1_000_000), 12, RoundingMode.HALF_UP);
            if (!"CNY".equals(current.currency())) return amount;
            ModelPriceDisplayService.ChargedRate rate = rate();
            if (rate == null || !(rate.exchangeRate() > 0)) return null;
            return amount.divide(BigDecimal.valueOf(rate.exchangeRate()), 12, RoundingMode.HALF_UP);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * 平台目录取不到时，国际站平台通道的价目表（{@link IntlPlatformPrices}）；档位按整段输入取。国际站表里没有、内置表里有的模型
     * 按最贵的内置单价（内置表是自备 Key 的价，会偏低）；其余返回 null。
     */
    private BigDecimal platformTableUsd(String modelId, int tierTokens, int prompt, int completion) {
        AllowedModels.PriceTier tier = IntlPlatformPrices.tier(modelId, tierTokens);
        if (tier == null && catalog != null && catalog.international() && AllowedModels.fromId(modelId) != null) {
            tier = new AllowedModels.PriceTier(0, HIGHEST_INPUT, HIGHEST_OUTPUT);
        }
        return tier == null ? null : BigDecimal.valueOf(tier.inputPricePerM()).multiply(BigDecimal.valueOf(prompt))
                .add(BigDecimal.valueOf(tier.outputPricePerM()).multiply(BigDecimal.valueOf(completion)))
                .divide(BigDecimal.valueOf(1_000_000), 12, RoundingMode.HALF_UP);
    }

    private static List<TokenUsage> platformRows(List<TokenUsage> rows) {
        return rows.stream().filter(t -> PlatformUsageAccountant.SOURCE_PLATFORM.equals(t.getCostSource())).toList();
    }

    /** 汇率 × 加价，按十进制相乘（7.2 × 1.1 用 double 乘出来是 7.920000000000001，会把取整推高一位）。 */
    private static BigDecimal factor(ModelPriceDisplayService.ChargedRate rate) {
        if (rate == null || !(rate.exchangeRate() > 0) || !(rate.marginMultiplier() > 0)) return null;
        return BigDecimal.valueOf(rate.exchangeRate()).multiply(BigDecimal.valueOf(rate.marginMultiplier()));
    }

    private List<TokenUsage> rows(AssistantAssignmentRun r) {
        return r.getConversationId() == null ? List.of() : usage.findByConversationId(r.getConversationId());
    }

    /** 币种不同时用账户汇率折算；取不到可用汇率返回 null（算不出），绝不 1:1。 */
    static BigDecimal convert(BigDecimal micros, String from, String to, ModelPriceDisplayService.ChargedRate rate) {
        if (from == null || to == null) return null;
        if (from.equals(to)) return micros;
        if (rate == null || !"CNY".equals(rate.currency()) || !(rate.exchangeRate() > 0)) return null;
        if ("USD".equals(from) && "CNY".equals(to)) {
            return micros.multiply(BigDecimal.valueOf(rate.exchangeRate())).setScale(0, RoundingMode.CEILING);
        }
        if ("CNY".equals(from) && "USD".equals(to)) {
            return micros.divide(BigDecimal.valueOf(rate.exchangeRate()), 0, RoundingMode.CEILING);
        }
        return null;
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
