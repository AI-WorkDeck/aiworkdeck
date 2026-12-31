// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * International platform channel (OpenRouter with a provisioned key): models and data protection.
 *
 * <p>What a person asks is answered by {@link #mainModel} (Claude Opus, dev-board#2989) where
 * {@link com.checkba.service.ai.AiRegionPolicy} allows it. Everyone else, and all background work, runs on the open-weight
 * models below. Every request keeps to zero-retention endpoints outside mainland China (GM 2026-12-17).
 * All of it is driven from this one block. cn (Bailian) never reads it.
 */
@Component
@ConfigurationProperties(prefix = "platform.intl")
public class PlatformIntlProperties {

    /**
     * Answers what a person asks (Auto, no model named, standing tasks, knowledge base), only where the region rule allows it
     * and the catalogue lists it; otherwise the models below, as before. Never used for helper calls. Blank: switched off.
     */
    private String mainModel = "anthropic/claude-opus-5.5";
    /** Default and Auto (non-deep) model where {@link #mainModel} is not available. */
    private String defaultModel = "deepseek/deepseek-v4-pro";
    /** Auto's higher tier (deep reasoning, images) where {@link #mainModel} is not available. */
    private String deepModel = "moonshotai/kimi-k3";
    /**
     * The backup: used when the default model is not in the catalogue and when a model fails during a turn. Where it is the
     * one that failed or is missing, {@link #defaultModel} steps in.
     */
    private String fallbackModel = "moonshotai/kimi-k3";
    /** Helper calls (titles, memory, summaries, suggestions) on intl. */
    private String helperModel = "deepseek/deepseek-v4-flash";
    /**
     * AI PPT / image-asset model on intl. Closed-weight image models are refused on the intl workspace, and
     * google/gemini-3-pro-image-preview has no zero-retention endpoint (2026-12-25), so intl uses an open model
     * with a ZDR endpoint. cn (Bailian) and BYOK keep their own models.
     */
    private String pptImageModel = "microsoft/mai-image-2.7-flash";
    /**
     * Providers never used on intl (mainland-China hosts, including the model makers' own APIs, and an excluded provider).
     * This is a floor: outside config ({@code platform.intl.ignore-providers}) can add names to it, never drop one.
     */
    public static final List<String> SHIPPED_IGNORE_PROVIDERS = List.of(
            "DeepSeek", "Moonshot AI", "Alibaba", "Baidu", "SiliconFlow", "StreamLake", "GMICloud");
    /** Names from config; {@link #ignore()} puts them after {@link #SHIPPED_IGNORE_PROVIDERS}. */
    private List<String> ignoreProviders = new ArrayList<>(SHIPPED_IGNORE_PROVIDERS);
    /** Per-model {@code provider.only} allow-list (keys are model ids; yml keys need "[...]"). */
    private Map<String, List<String>> onlyProviders = new LinkedHashMap<>();
    /**
     * Models no host we may use serves (Alibaba and ByteDance only, no zero-retention endpoint; checked 2026-12-26): a request
     * for them is always refused, so they are not offered for choosing on intl (dev-board#2835). Variants ({@code :batch}) included.
     */
    private List<String> unservedModels = new ArrayList<>(List.of(
            "qwen/qwen3.8-max-0902", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite"));
    /**
     * Off by default: price caps come from the list shipped with the app and OpenRouter's list is never requested.
     * On: it is read once a day, see {@link com.checkba.service.ai.OpenRouterStandardPrices}.
     */
    private boolean priceListRefresh = false;

    public String getMainModel() { return mainModel; }
    public void setMainModel(String v) { this.mainModel = v; }
    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String v) { this.defaultModel = v; }
    public String getDeepModel() { return deepModel; }
    public void setDeepModel(String v) { this.deepModel = v; }
    public String getFallbackModel() { return fallbackModel; }
    public void setFallbackModel(String v) { this.fallbackModel = v; }
    public String getHelperModel() { return helperModel; }
    public void setHelperModel(String v) { this.helperModel = v; }
    public String getPptImageModel() { return pptImageModel; }
    public void setPptImageModel(String v) { this.pptImageModel = v; }
    public List<String> getIgnoreProviders() { return ignoreProviders; }
    public void setIgnoreProviders(List<String> v) { this.ignoreProviders = v; }
    public Map<String, List<String>> getOnlyProviders() { return onlyProviders; }
    public void setOnlyProviders(Map<String, List<String>> v) { this.onlyProviders = v; }

    public List<String> getUnservedModels() { return unservedModels; }
    public void setUnservedModels(List<String> v) { this.unservedModels = v; }

    public boolean isUnserved(String modelId) {
        if (modelId == null || unservedModels == null) return false;
        String id = com.checkba.service.ai.AllowedModels.canonicalModelId(modelId.trim().split(":", 2)[0]);
        return unservedModels.stream().anyMatch(m -> m != null && m.trim().equalsIgnoreCase(id));
    }

    public boolean isPriceListRefresh() { return priceListRefresh; }
    public void setPriceListRefresh(boolean v) { this.priceListRefresh = v; }

    /**
     * Closed-weight family (Anthropic, OpenAI, Google, {@code ~} aliases included). Whether such a model is offered is
     * decided by {@link com.checkba.service.ai.AiRegionPolicy} (item 302), which replaced the fixed prefix list.
     */
    public boolean isBlocked(String modelId) {
        return com.checkba.service.ai.AiRegionPolicy.isClosedWeight(modelId);
    }

    /** The approved hosts of the model; a variant ({@code moonshotai/kimi-k3:tee}) without its own entry has the model's. */
    public List<String> only(String modelId) {
        if (modelId == null || onlyProviders == null) return List.of();
        List<String> own = onlyOf(modelId);
        return own.isEmpty() ? onlyOf(modelId.split(":", 2)[0]) : own;
    }

    private List<String> onlyOf(String modelId) {
        return onlyProviders.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().trim().equalsIgnoreCase(modelId.trim()))
                .map(e -> e.getValue() == null ? List.<String>of() : List.copyOf(e.getValue()))
                .findFirst().orElse(List.of());
    }

    /** {@link #SHIPPED_IGNORE_PROVIDERS} first, then configured names not already in it (case-insensitive), order kept. */
    public List<String> ignore() {
        List<String> out = new ArrayList<>(SHIPPED_IGNORE_PROVIDERS);
        if (ignoreProviders != null) {
            for (String name : ignoreProviders) {
                if (name == null || name.isBlank()) continue;
                String n = name.trim();
                if (out.stream().noneMatch(n::equalsIgnoreCase)) out.add(n);
            }
        }
        return List.copyOf(out);
    }

    /** Defaults as approved by the GM (used by tests and when no Spring context binds the yml). */
    public static PlatformIntlProperties defaults() {
        PlatformIntlProperties p = new PlatformIntlProperties();
        p.onlyProviders.put("anthropic/claude-opus-5.5", List.of("Amazon Bedrock", "Google"));
        p.onlyProviders.put("deepseek/deepseek-v4-pro", List.of("DeepInfra", "Azure"));
        p.onlyProviders.put("moonshotai/kimi-k3", List.of("Together", "Fireworks", "Amazon Bedrock", "Nebius",
                "DeepInfra", "Parasail", "BaseTen"));
        p.onlyProviders.put("x-ai/grok-4.3", List.of("xAI"));
        p.onlyProviders.put("deepseek/deepseek-v4-flash", List.of("DeepInfra", "Azure"));
        p.onlyProviders.put("microsoft/mai-image-2.7-flash", List.of("Azure"));
        p.onlyProviders.put("typesafe/jev-1.13", List.of("TypeSafe"));
        return p;
    }
}
