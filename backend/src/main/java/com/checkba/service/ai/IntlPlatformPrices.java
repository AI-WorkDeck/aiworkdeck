// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.ai.AllowedModels.PriceTier;

import java.util.List;
import java.util.Map;

/**
 * Standard prices at the hosts our requests go to on the international platform channel (dev-board#2835), USD per million
 * tokens, checked 2026-12-26 against OpenRouter's public endpoint list. For that channel only: what its model list shows
 * and what the assistant's monthly cap falls back to. It does not decide what a user is charged.
 *
 * <p>Not {@link AllowedModels}: that table is for a user's own key, whose requests do not follow {@code platform.intl} and
 * mostly reach cheaper hosts. Not {@link OpenRouterStandardPrices} either: that is a cap, the dearest usable host.
 *
 * <p>Price taken: the approved host in use (DeepSeek: DeepInfra) or the price most approved hosts share (Kimi K3); without
 * an approved list, the price most zero-retention hosts share.
 */
public final class IntlPlatformPrices {

    private static final Map<String, List<PriceTier>> PRICES = Map.ofEntries(
            one("deepseek/deepseek-v4-pro", 1.3, 2.6),
            one("deepseek/deepseek-v4-flash", 0.09, 0.18),
            one("moonshotai/kimi-k3", 3.0, 15.0),
            one("moonshotai/kimi-k3.1-pro", 2.0, 10.0),
            one("moonshotai/kimi-k2.6", 0.95, 4.0),
            one("z-ai/glm-5.2", 1.4, 4.4),
            one("minimax/minimax-m3", 0.3, 1.2),
            Map.entry("x-ai/grok-4.3", List.of(new PriceTier(0, 1.25, 2.5), new PriceTier(200_000, 2.5, 5.0))),
            Map.entry("x-ai/grok-4.5", List.of(new PriceTier(0, 2.0, 6.0), new PriceTier(200_000, 4.0, 12.0))),
            // closed weight: offered only where the region rule allows them
            one("anthropic/claude-sonnet-5.5", 2.0, 10.0),
            one("anthropic/claude-sonnet-5", 2.0, 10.0),
            one("anthropic/claude-haiku-4.5", 1.0, 5.0),
            one("google/gemini-3.6-flash", 0.75, 3.75),
            Map.entry("openai/gpt-5.6-terra", List.of(new PriceTier(0, 2.0, 12.0), new PriceTier(272_000, 4.0, 18.0))));

    private IntlPlatformPrices() {}

    private static Map.Entry<String, List<PriceTier>> one(String id, double prompt, double completion) {
        return Map.entry(id, List.of(new PriceTier(0, prompt, completion)));
    }

    static java.util.Set<String> models() { return PRICES.keySet(); }

    /** The tier for an input of this length, or null when we have no price for the model. */
    public static PriceTier tier(String modelId, int promptTokens) {
        PriceTier found = null;
        for (PriceTier t : PRICES.getOrDefault(modelId == null ? "" : modelId.trim().toLowerCase(java.util.Locale.ROOT), List.of())) {
            if (found == null || promptTokens >= t.minPromptTokens()) found = t;
        }
        return found;
    }
}
