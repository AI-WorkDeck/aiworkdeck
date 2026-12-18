// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * International platform channel (OpenRouter with a provisioned key): models and data protection.
 *
 * <p>Our OpenRouter account is restricted to open-weight models: closed-weight families (Anthropic, Google, OpenAI)
 * are refused with 403 "violation of provider Terms Of Service". The international channel therefore runs on
 * open-weight models, and every request keeps to zero-retention endpoints outside mainland China (GM 2026-12-17).
 * All of it is driven from this one block. cn (Bailian) never reads it.
 */
@Component
@ConfigurationProperties(prefix = "platform.intl")
public class PlatformIntlProperties {

    /** Closed-weight prefixes hidden from the intl picker and Auto; an explicit pick of one falls back to the default. */
    private List<String> blockedModelPrefixes = new ArrayList<>(List.of("anthropic/", "openai/", "google/"));
    /** Default and Auto (non-deep) model. */
    private String defaultModel = "deepseek/deepseek-v4-pro";
    /** Auto's higher tier (deep reasoning, images). */
    private String deepModel = "moonshotai/kimi-k3";
    /** Used when the default/deep model is not in the catalogue, and as the last failover. */
    private String fallbackModel = "x-ai/grok-4.3";
    /** Helper calls (titles, memory, summaries, suggestions) on intl. */
    private String helperModel = "deepseek/deepseek-v4-flash";
    /** Providers never used on intl (mainland-China hosts, including the model makers' own APIs). */
    private List<String> ignoreProviders = new ArrayList<>(List.of(
            "DeepSeek", "Moonshot AI", "Alibaba", "Baidu", "SiliconFlow", "StreamLake"));
    /** Per-model {@code provider.only} allow-list (keys are model ids; yml keys need "[...]"). */
    private Map<String, List<String>> onlyProviders = new LinkedHashMap<>();

    public List<String> getBlockedModelPrefixes() { return blockedModelPrefixes; }
    public void setBlockedModelPrefixes(List<String> v) { this.blockedModelPrefixes = v; }
    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String v) { this.defaultModel = v; }
    public String getDeepModel() { return deepModel; }
    public void setDeepModel(String v) { this.deepModel = v; }
    public String getFallbackModel() { return fallbackModel; }
    public void setFallbackModel(String v) { this.fallbackModel = v; }
    public String getHelperModel() { return helperModel; }
    public void setHelperModel(String v) { this.helperModel = v; }
    public List<String> getIgnoreProviders() { return ignoreProviders; }
    public void setIgnoreProviders(List<String> v) { this.ignoreProviders = v; }
    public Map<String, List<String>> getOnlyProviders() { return onlyProviders; }
    public void setOnlyProviders(Map<String, List<String>> v) { this.onlyProviders = v; }

    public boolean isBlocked(String modelId) {
        if (modelId == null || blockedModelPrefixes == null) return false;
        // OpenRouter "latest" aliases carry a leading ~ (~anthropic/claude-sonnet-latest)
        String id = modelId.trim().toLowerCase(Locale.ROOT).replaceFirst("^~+", "");
        return blockedModelPrefixes.stream().anyMatch(p -> p != null && !p.isBlank()
                && id.startsWith(p.trim().toLowerCase(Locale.ROOT)));
    }

    public List<String> only(String modelId) {
        if (modelId == null || onlyProviders == null) return List.of();
        return onlyProviders.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().trim().equalsIgnoreCase(modelId.trim()))
                .map(e -> e.getValue() == null ? List.<String>of() : List.copyOf(e.getValue()))
                .findFirst().orElse(List.of());
    }

    public List<String> ignore() {
        return ignoreProviders == null ? List.of() : List.copyOf(ignoreProviders);
    }

    /** Defaults as approved by the GM (used by tests and when no Spring context binds the yml). */
    public static PlatformIntlProperties defaults() {
        PlatformIntlProperties p = new PlatformIntlProperties();
        p.onlyProviders.put("deepseek/deepseek-v4-pro", List.of("DeepInfra", "Azure"));
        p.onlyProviders.put("moonshotai/kimi-k3", List.of("Together", "Fireworks", "Amazon Bedrock", "Nebius",
                "DeepInfra", "Parasail", "BaseTen"));
        p.onlyProviders.put("x-ai/grok-4.3", List.of("xAI"));
        p.onlyProviders.put("deepseek/deepseek-v4-flash", List.of("DeepInfra", "Azure"));
        return p;
    }
}
