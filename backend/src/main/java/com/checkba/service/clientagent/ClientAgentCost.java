// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.PlatformAiKey;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.PlatformModelCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * What a client assistant's model call costs the paying lawyer, estimated from list prices (dev-board#3010). Whatever is not
 * known counts at the dearest value we have: the estimate decides whether the next question is answered, so it may only be
 * too high, and it is never zero.
 */
@Component
public class ClientAgentCost {

    private static final Logger log = LoggerFactory.getLogger(ClientAgentCost.class);

    /** Used when the website's own figures are missing. */
    static final double UNKNOWN_MARGIN = 2, UNKNOWN_CNY_PER_USD = 8;
    /** A model with long-input prices lists only the first of them: the steepest step in our tables above this length. */
    static final int FIRST_TIER_TOKENS = 32_000;
    static final double LONG_INPUT_FACTOR = 4;
    static final double HIGHEST_INPUT = tiers().mapToDouble(AllowedModels.PriceTier::inputPricePerM).max().orElseThrow();
    static final double HIGHEST_OUTPUT = tiers().mapToDouble(AllowedModels.PriceTier::outputPricePerM).max().orElseThrow();

    private static Stream<AllowedModels.PriceTier> tiers() {
        return Arrays.stream(AllowedModels.values()).flatMap(m -> m.getPriceTiers().stream());
    }

    /** Per million tokens = millionths of a unit per token, in the site's currency and with the platform's margin. */
    public record Price(double input, double output, boolean tiered) {
        public long micros(long promptTokens, long answerTokens) {
            double factor = tiered && promptTokens > FIRST_TIER_TOKENS ? LONG_INPUT_FACTOR : 1;
            // The small deduction keeps a double's rounding error from adding a millionth to an exact amount.
            return Math.max(1, (long) Math.ceil((promptTokens * input + answerTokens * output) * factor - 1e-6));
        }
    }

    private final PlatformModelCatalog catalog;
    private final PlatformAiKeyRepository keys;
    private final AccountService account;

    public ClientAgentCost(PlatformModelCatalog catalog, PlatformAiKeyRepository keys, AccountService account) {
        this.catalog = catalog; this.keys = keys; this.account = account;
    }

    public String currency() { return account.domesticAiPlatform() ? "CNY" : "USD"; }

    /** The calendar month of the site: Beijing time in China, UTC elsewhere. */
    public String month(Instant at) {
        return YearMonth.from(at.atZone(account.domesticAiPlatform() ? ZoneId.of("Asia/Shanghai") : ZoneOffset.UTC)).toString();
    }

    /** Must run in the paying lawyer's {@code PlatformAiUserScope}: the catalogue is read with their key. */
    public Price price(Long payer, String model) {
        PlatformModelCatalog.Catalog current = null;
        PlatformModelCatalog.Model found = null;
        try {
            current = catalog.current();
            found = Stream.concat(current.models().stream(), current.helperModels().stream()).filter(m -> m.id().equals(model)).findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            log.warn("model prices unavailable, counting the highest: {}", unavailable.getClass().getSimpleName());
        }
        PlatformAiKey key = keys.findByUserId(payer).orElse(null);
        boolean cny = "CNY".equals(currency());
        double rate = key != null && key.getExchangeRate() != null && key.getExchangeRate() > 3 ? key.getExchangeRate() : UNKNOWN_CNY_PER_USD;
        double toSite = cny && !(current != null && "CNY".equals(current.currency())) ? rate : 1;
        double margin = Math.max(current == null ? 0 : current.marginMultiplier(),
                key == null || key.getMarginMultiplier() == null ? 0 : key.getMarginMultiplier());
        if (margin <= 1 && (key == null || key.getMarginMultiplier() == null)) margin = UNKNOWN_MARGIN;
        margin = Math.max(margin, 1);
        double input = 0, output = 0;
        if (found != null) { input = found.inputPricePerMillion() * toSite; output = found.outputPricePerMillion() * toSite; }
        if (found == null || !found.priceKnown() || !(input > 0) || !(output > 0)) {
            input = Math.max(input, HIGHEST_INPUT * (cny ? rate : 1));
            output = Math.max(output, HIGHEST_OUTPUT * (cny ? rate : 1));
        }
        return new Price(input * margin, output * margin, found != null && found.tiered());
    }
}
