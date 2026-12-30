// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.ai.AllowedModels.PriceTier;

import java.util.List;
import java.util.Map;

/**
 * Prices of the international platform channel for the models we send to approved hosts only (dev-board#2835), USD per
 * million tokens. Input and output are each the dearest standard-tier price among those hosts (the two may come from
 * different hosts), so neither is below what a request can be charged; the one exception is input that Claude writes to its
 * prompt cache, which costs a quarter more once and a twentieth of the input price when read again. The channel's model list and every cost estimate
 * use these numbers. They do not decide what a user is charged.
 *
 * <p>Exactly the models of {@code platform.intl.only-providers} that answer in a chat. For any other model the host is not fixed, so no price is
 * verified: the public list price is shown, marked as a reference price. Source: {@code ai/openrouter-standard-prices.json};
 * a test fails when an approved host there is dearer. Kimi K3 is the price limit set for its requests (dev-board#2831):
 * hosts that ask more are not to be used at their price.
 *
 * <p>Not {@link AllowedModels}: that table is for a user's own key, whose requests do not follow {@code platform.intl} and
 * mostly reach cheaper hosts.
 */
public final class IntlPlatformPrices {

    private static final Map<String, List<PriceTier>> PRICES = Map.ofEntries(
            one("anthropic/claude-opus-5.5", 4.0, 20.0),
            one("deepseek/deepseek-v4-pro", 1.91, 3.83),
            one("deepseek/deepseek-v4-flash", 0.21, 0.56),
            one("moonshotai/kimi-k3", 3.3, 16.5),
            Map.entry("x-ai/grok-4.3", List.of(new PriceTier(0, 1.25, 2.5), new PriceTier(200_000, 2.5, 5.0))));

    private IntlPlatformPrices() {}

    private static Map.Entry<String, List<PriceTier>> one(String id, double prompt, double completion) {
        return Map.entry(id, List.of(new PriceTier(0, prompt, completion)));
    }

    static java.util.Set<String> models() { return PRICES.keySet(); }

    /** The tier for an input of this length, or null for a model without approved hosts. */
    public static PriceTier tier(String modelId, int promptTokens) {
        PriceTier found = null;
        for (PriceTier t : PRICES.getOrDefault(modelId == null ? "" : modelId.trim().toLowerCase(java.util.Locale.ROOT), List.of())) {
            if (found == null || promptTokens >= t.minPromptTokens()) found = t;
        }
        return found;
    }
}
