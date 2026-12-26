// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.PlatformTurnCharge;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.PlatformTurnChargeRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Recent Usage in Settings (dev-board#2632): one line per turn, so that it can show what the website charged for it.
 *
 * <p>The website prices whole turns, not single calls, and some helper calls of a turn are billed without a row here.
 * A platform line is therefore, in this order: {@code charged} (the website's settled amount for the turn),
 * {@code estimate} (this machine's own calls × rate × margin), {@code settling} (no figure yet, shortly after the call)
 * or {@code unavailable}. The state follows from the age of the call, so nothing stays settling for good.
 *
 * <p>{@link TokenUsage#getCost()} is not used for platform lines: it can come from the key's running total, which also
 * moves when the person uses another device.
 */
@Service
@Slf4j
public class RecentUsageService {

    public static final String CHARGED = "charged";
    public static final String ESTIMATE = "estimate";
    public static final String SETTLING = "settling";
    public static final String UNAVAILABLE = "unavailable";

    /** The website gives up on a reported call after 15 minutes. */
    static final Duration SETTLING_FOR = Duration.ofMinutes(20);
    /** A turn's last helper calls can come after its answer: read the amount once more after this. */
    static final Duration LATE_CALLS = Duration.ofMinutes(1);
    /** Older turns are not asked for again; they keep their estimate. */
    static final Duration ASK_FOR = Duration.ofHours(48);
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    /** {@code micros} is null when there is no figure; {@code ownKeyCost} is only for own-key lines (US dollars). */
    public record Line(String model, LocalDateTime createdAt, long totalTokens, String costSource, BigDecimal ownKeyCost,
                       String state, Long micros, long nonWalletMicros, String currency, String paidBy, boolean partial) {}

    private final PlatformTurnChargeRepository charges;
    private final TurnCostService turnCost;
    private final ModelPriceDisplayService prices;
    private final PlatformModelCatalog catalog;
    private final com.checkba.service.account.AccountService accountService;
    private final Set<String> asking = ConcurrentHashMap.newKeySet();
    private final ExecutorService asker = pool(4);
    private final ExecutorService pricer = pool(1);
    private final ExecutorService lister = pool(1);
    private final ExecutorService reader = pool(2);
    private CompletableFuture<PlatformModelCatalog.Catalog> listRead;

    private static ExecutorService pool(int threads) {
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "recent-usage");
            t.setDaemon(true);
            return t;
        });
    }

    @Autowired
    public RecentUsageService(PlatformTurnChargeRepository charges, TurnCostService turnCost,
                              ModelPriceDisplayService prices, PlatformModelCatalog catalog,
                              com.checkba.service.account.AccountService accountService) {
        this.charges = charges;
        this.turnCost = turnCost;
        this.prices = prices;
        this.catalog = catalog;
        this.accountService = accountService;
    }

    /**
     * All lines of the account that is connected now, newest first. Asks the website for the newest {@code shown} turns
     * that are not final. Waits at most {@code wait} for all network answers together; later ones are there next time.
     */
    public List<Line> lines(Long userId, List<TokenUsage> rows, int shown, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        String account = accountService.billingAccountOrNull();
        Map<Object, List<TokenUsage>> groups = new LinkedHashMap<>();
        rows.stream()
                .filter(r -> !isPlatform(r) || r.getBilledTo() == null || r.getBilledTo().equals(account))
                .sorted(Comparator.comparing(TokenUsage::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .forEach(r -> groups.computeIfAbsent(isPlatform(r) && r.getTurnTag() != null ? r.getTurnTag() : new Object(),
                        k -> new ArrayList<>()).add(r));
        LocalDateTime now = LocalDateTime.now();
        Map<String, PlatformTurnCharge> known = charges(tags(groups.keySet()));
        boolean estimates = groups.entrySet().stream().anyMatch(e -> isPlatform(e.getValue().get(0))
                && !(e.getKey() instanceof String tag && covers(known.get(tag), e.getValue())
                        && !needsAsking(known.get(tag), e.getValue(), now)));
        CompletableFuture<ModelPriceDisplayService.ChargedRate> rate = estimates ? rate() : null;
        CompletableFuture<PlatformModelCatalog.Catalog> list = estimates ? priceList() : null;

        Map<String, CompletableFuture<Void>> asked = new LinkedHashMap<>();
        groups.entrySet().stream().limit(shown).forEach(e -> {
            if (e.getKey() instanceof String tag && needsAsking(known.get(tag), e.getValue(), now) && asking.add(tag)) {
                asked.put(tag, ask(userId, tag));
            }
        });
        List<PlatformTurnCharge> withoutUsage = account == null ? List.of() : fresh(() -> charges.findWithoutUsage(account));
        // The longest not asked about first, so that ones that never get an amount do not block the others
        withoutUsage.stream().filter(c -> !complete(c) && !TurnGenerations.incomplete(c.getTurnTag()) && startedAt(c).isAfter(now.minus(ASK_FOR)))
                .sorted(Comparator.comparing((PlatformTurnCharge c) -> lastAsked.getOrDefault(c.getTurnTag(), 0L))
                        .thenComparing(PlatformTurnCharge::getCheckedAt)).limit(shown)
                .map(PlatformTurnCharge::getTurnTag).filter(asking::add).forEach(tag -> asked.put(tag, ask(userId, tag)));
        if (!asked.isEmpty()) {
            await(CompletableFuture.allOf(asked.values().toArray(CompletableFuture[]::new)), deadline);
            asked.keySet().forEach(known::remove);
            known.putAll(charges(List.copyOf(asked.keySet())));
            if (account != null) withoutUsage = fresh(() -> charges.findWithoutUsage(account));
        }
        Pricing pricing = estimates ? pricing(await(rate, deadline), await(list, deadline), catalog.international()) : null;
        List<Line> out = new ArrayList<>(groups.size());
        groups.forEach((key, group) -> out.add(line(group, key instanceof String tag ? known.get(tag) : null, pricing, now)));
        if (account != null) {
            for (PlatformTurnCharge c : withoutUsage) {
                if (!complete(c) || c.getMicros() == 0) continue;
                out.add(new Line(null, startedAt(c), 0,
                        PlatformUsageAccountant.SOURCE_PLATFORM, null, CHARGED, c.getMicros(), c.getNonWalletMicros(),
                        c.getCurrency(), c.getPaidBy(), c.getPartial()));
            }
            out.sort(Comparator.comparing(Line::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        }
        return out;
    }

    /** Answers of the website for this page are still on their way: worth one more look in a moment. */
    public boolean stillAsking() {
        return !asking.isEmpty();
    }

    /** When a turn was last asked about, whatever the answer was. */
    private final Map<String, Long> lastAsked = java.util.Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 5000; }
    });

    private CompletableFuture<Void> ask(Long userId, String tag) {
        lastAsked.put(tag, System.currentTimeMillis());
        return CompletableFuture.runAsync(() -> {
            try {
                turnCost.readTurnCharge(userId, tag);
            } finally {
                asking.remove(tag);
            }
        }, asker);
    }

    /** Off the request's thread: its persistence context would hand back rows as they were at the first read. */
    private <T> T fresh(java.util.function.Supplier<T> read) {
        return CompletableFuture.supplyAsync(read, reader).join();
    }

    /** The answer if it comes in time, else null. */
    private static <T> T await(CompletableFuture<T> answer, long deadline) {
        try {
            return answer.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("usage: no answer yet: {}", e.toString());
        }
        return null;
    }

    private CompletableFuture<ModelPriceDisplayService.ChargedRate> rate() {
        return CompletableFuture.supplyAsync(prices::currentRate, pricer);
    }

    /** One read at a time: a dead website must not pile up a queue of them. */
    private synchronized CompletableFuture<PlatformModelCatalog.Catalog> priceList() {
        if (listRead == null || listRead.isDone()) {
            Long scope = PlatformAiUserScope.current();
            listRead = CompletableFuture.supplyAsync(() -> PlatformAiUserScope.call(scope, catalog::current), lister);
        }
        return listRead;
    }

    private static List<String> tags(Set<Object> keys) {
        return keys.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    }

    private Map<String, PlatformTurnCharge> charges(List<String> tags) {
        Map<String, PlatformTurnCharge> out = new HashMap<>();
        for (int i = 0; i < tags.size(); i += 500) {
            List<String> some = tags.subList(i, Math.min(tags.size(), i + 500));
            for (PlatformTurnCharge c : fresh(() -> charges.findAllById(some))) {
                out.put(c.getTurnTag(), c);
            }
        }
        return out;
    }

    /**
     * Is this the amount of the whole turn? Not when it was read before the last call, has fewer calls than there are
     * rows or known ids, when a call is still running or has no id, or when it is not known to be the same payer's.
     */
    private static boolean covers(PlatformTurnCharge charge, List<TokenUsage> group) {
        if (charge == null || !charge.getSettled() || charge.getBilledTo() == null) return false;
        LocalDateTime last = group.get(0).getCreatedAt();
        return last != null && !charge.getCheckedAt().isBefore(last)
                && charge.getCalls() >= group.size() && complete(charge)
                && group.stream().allMatch(r -> charge.getBilledTo().equals(r.getBilledTo()));
    }

    private static LocalDateTime startedAt(PlatformTurnCharge c) {
        return c.getStartedAt() != null ? c.getStartedAt() : c.getCheckedAt();
    }

    /** Everything this app knows of the turn is in the amount. */
    private static boolean complete(PlatformTurnCharge charge) {
        String tag = charge.getTurnTag();
        return charge.getSettled() && charge.getCalls() >= Math.max(charge.getKnownCalls(), TurnGenerations.idsFor(tag).size())
                && PlatformTurnScope.openWork(tag) == 0 && !TurnGenerations.incomplete(tag);
    }

    private static boolean needsAsking(PlatformTurnCharge charge, List<TokenUsage> group, LocalDateTime now) {
        LocalDateTime last = group.get(0).getCreatedAt();
        if (last == null || last.isBefore(now.minus(ASK_FOR))) return false;
        return !covers(charge, group) || charge.getCheckedAt().isBefore(last.plus(LATE_CALLS));
    }

    private static Line line(List<TokenUsage> group, PlatformTurnCharge charge, Pricing pricing, LocalDateTime now) {
        TokenUsage last = group.get(0);
        TokenUsage main = group.stream().max(Comparator.comparingLong(RecentUsageService::tokens)).orElse(last);
        long tokens = group.stream().mapToLong(RecentUsageService::tokens).sum();
        if (!isPlatform(last)) {
            return new Line(last.getModel(), last.getCreatedAt(), tokens, last.getCostSource(), last.getCost(),
                    ESTIMATE, null, 0, null, null, false);
        }
        String source = PlatformUsageAccountant.SOURCE_PLATFORM;
        boolean partial = PlatformTurnScope.hadUntaggedSpend(last.getTurnTag()) || charge != null && charge.getPartial()
                || group.stream().anyMatch(r -> Boolean.TRUE.equals(r.getPresentationSpend()));
        if (covers(charge, group)) {
            return new Line(main.getModel(), last.getCreatedAt(), tokens, source, null, CHARGED, charge.getMicros(),
                    charge.getNonWalletMicros(), charge.getCurrency(), charge.getPaidBy(), partial);
        }
        BigDecimal micros = pricing == null ? null : BigDecimal.ZERO;
        for (TokenUsage row : group) {
            BigDecimal one = micros == null ? null : pricing.micros(row);
            micros = one == null ? null : micros.add(one);
        }
        if (micros != null) {
            return new Line(main.getModel(), last.getCreatedAt(), tokens, source, null, ESTIMATE, micros.longValue(), 0,
                    pricing.currency, null, partial);
        }
        boolean fresh = last.getCreatedAt() != null && last.getCreatedAt().isAfter(now.minus(SETTLING_FOR));
        return new Line(main.getModel(), last.getCreatedAt(), tokens, source, null, fresh ? SETTLING : UNAVAILABLE,
                null, 0, null, null, partial);
    }

    private static boolean isPlatform(TokenUsage row) {
        return PlatformUsageAccountant.SOURCE_PLATFORM.equals(row.getCostSource());
    }

    private static long tokens(TokenUsage row) {
        return row.getTotalTokens() == null ? 0 : row.getTotalTokens();
    }

    /** Null when the rate is unknown: no amount is invented. Without a price list only the built-in one is used. */
    private static Pricing pricing(ModelPriceDisplayService.ChargedRate rate, PlatformModelCatalog.Catalog list, boolean intl) {
        if (rate == null || !(rate.exchangeRate() > 0) || !(rate.marginMultiplier() > 0)) return null;
        BigDecimal margin = BigDecimal.valueOf(rate.marginMultiplier());
        BigDecimal perUsd = BigDecimal.valueOf(rate.exchangeRate()).multiply(margin);
        Map<String, PlatformModelCatalog.Model> models = new HashMap<>();
        if (list != null) list.models().forEach(m -> models.put(m.id(), m));
        return new Pricing(rate.currency(), perUsd, list != null && "CNY".equals(list.currency()) ? margin : perUsd, models, intl);
    }

    private record Pricing(String currency, BigDecimal perUsd, BigDecimal perListUnit,
                           Map<String, PlatformModelCatalog.Model> models, boolean intl) {

        /** One call, rounded up to a millionth like the website; null when its price is unknown. */
        BigDecimal micros(TokenUsage row) {
            // 0 for a call with tokens means that the provider did not say
            if (row.getProviderCost() != null && row.getProviderCost().signum() > 0) {
                return row.getProviderCost().multiply(perUsd).multiply(MILLION).setScale(0, RoundingMode.CEILING);
            }
            int prompt = row.getPromptTokens() == null ? 0 : row.getPromptTokens();
            int completion = row.getCompletionTokens() == null ? 0 : row.getCompletionTokens();
            if (prompt == 0 && completion == 0) return BigDecimal.ZERO;
            double input, output;
            BigDecimal factor;
            PlatformModelCatalog.Model listed = models.get(row.getModel());
            AllowedModels known = AllowedModels.fromId(row.getModel());
            // the numbers the international list shows, with the price step for long inputs; also without the list
            AllowedModels.PriceTier approved = intl ? IntlPlatformPrices.tier(row.getModel(), prompt) : null;
            if (approved != null) {
                input = approved.inputPricePerM();
                output = approved.outputPricePerM();
                factor = perUsd;
            } else if (listed != null) {
                input = listed.inputPricePerMillion();
                output = listed.outputPricePerMillion();
                factor = perListUnit;
            } else if (known != null) {
                AllowedModels.PriceTier tier = known.priceTierFor(prompt);
                input = tier.inputPricePerM();
                output = tier.outputPricePerM();
                factor = perUsd;
            } else {
                return null;
            }
            // price per million tokens × tokens = millionths
            return BigDecimal.valueOf(input).multiply(BigDecimal.valueOf(prompt))
                    .add(BigDecimal.valueOf(output).multiply(BigDecimal.valueOf(completion)))
                    .multiply(factor).setScale(0, RoundingMode.CEILING);
        }
    }

    @PreDestroy
    void shutdown() {
        asker.shutdownNow();
        pricer.shutdownNow();
        lister.shutdownNow();
        reader.shutdownNow();
    }
}
