// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.LangText;
import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.own.plan.PlanProvider;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Supported providers for the user's own AI accounts (dev-board#2863) and their curated model lists.
 * Single source of truth for the backend API and model selector.
 */
public enum OwnAiProvider {

    DEEPSEEK(
            "deepseek",
            "DeepSeek",
            "https://api.deepseek.com",
            "deepseek-v4-pro",
            "deepseek-flash",
            List.of(
                    new ModelOption("deepseek-v4-pro", "DeepSeek V4 Pro", false),
                    new ModelOption("deepseek-flash", "DeepSeek Flash", true)
            )
    ),

    CLAUDE(
            "claude",
            "Claude",
            null,
            "claude-opus-5-6",
            "claude-haiku-5-5",
            List.of(
                    new ModelOption("claude-opus-5-6", "Claude Opus 5.6", true),
                    new ModelOption("claude-sonnet-5-6", "Claude Sonnet 5.6", true),
                    new ModelOption("claude-haiku-5-5", "Claude Haiku 5.5", true)
            )
    ),

    OPENAI(
            "openai",
            "OpenAI",
            "https://api.openai.com/v1",
            "gpt-6.2-sol",
            "gpt-6-luna",
            List.of(
                    new ModelOption("gpt-6.2-sol", "GPT-6.2 Sol", true),
                    new ModelOption("gpt-6.3-astra", "GPT-6.3 Astra", true),
                    new ModelOption("gpt-6.1-terra", "GPT-6.1 Terra", true),
                    new ModelOption("gpt-6-luna", "GPT-6 Luna", true)
            )
    ),

    OPENROUTER(
            "openrouter",
            "OpenRouter",
            "https://openrouter.ai/api/v1",
            "deepseek/deepseek-v4-pro",
            "qwen/qwen3.7-flash",
            List.of()
    ),

    CUSTOM(
            "custom",
            null,
            null,
            "",
            "",
            List.of()
    ),

    CHATGPT_PLAN(
            "chatgpt-plan",
            "ChatGPT",
            null,
            "",
            "gpt-6-luna",
            List.of()
    ),

    CLAUDE_PLAN(
            "claude-plan",
            "Claude",
            null,
            "claude-opus-5-6",
            "claude-haiku-5-5",
            List.of(
                    new ModelOption("claude-opus-5-6", "Claude Opus 5.6", true),
                    new ModelOption("claude-sonnet-5-6", "Claude Sonnet 5.6", true),
                    new ModelOption("claude-haiku-5-5", "Claude Haiku 5.5", true)
            )
    );

    private static final int OLLAMA_PORT = 11434;

    public record ModelOption(String id, String name, boolean vision) {
    }

    private final String id;
    private final String fixedDisplayName;
    private final String defaultBaseUrl;
    private final String defaultModel;
    private final String defaultAuxModel;
    private final List<ModelOption> fixedModels;

    OwnAiProvider(String id, String fixedDisplayName, String defaultBaseUrl,
                  String defaultModel, String defaultAuxModel, List<ModelOption> fixedModels) {
        this.id = id;
        this.fixedDisplayName = fixedDisplayName;
        this.defaultBaseUrl = defaultBaseUrl;
        this.defaultModel = defaultModel;
        this.defaultAuxModel = defaultAuxModel;
        this.fixedModels = fixedModels;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        if (fixedDisplayName != null) return fixedDisplayName;
        return LangText.of("自定义 AI 服务", "Custom AI Service");
    }

    /** Fixed API base URL, or null for Claude (SDK default) and custom (user-supplied). */
    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }

    public String defaultModel() {
        return defaultModel;
    }

    public String defaultAuxModel() {
        return defaultAuxModel;
    }

    /** Whether this provider can generate images directly in 0.100.0 (only OpenRouter). */
    public boolean hasImageModel() {
        return this == OPENROUTER;
    }

    /** Returns true only for known providers with image generation support; subscription plans and unknown IDs return false. */
    public static boolean hasImageModel(String providerId) {
        return fromId(providerId).map(OwnAiProvider::hasImageModel).orElse(false);
    }

    /**
     * Reasoning levels the user may pick for this model; empty = no choice. Only providers whose own documentation lists
     * the values: Haiku runs with thinking off here, and the other services take whatever model the user typed in.
     */
    public List<String> reasoningEfforts(String modelId) {
        boolean offered = this == OPENAI
                || this == CLAUDE && modelId != null && !modelId.toLowerCase(java.util.Locale.ROOT).contains("haiku");
        return offered ? List.of("low", "medium", "high") : List.of();
    }

    public List<ModelOption> models() {
        if (this == OPENROUTER) {
            return Arrays.stream(AllowedModels.values())
                    .map(m -> new ModelOption(m.getModelId(), m.getDisplayName(), m.isVision()))
                    .toList();
        }
        return fixedModels;
    }

    public boolean isPlan() {
        return this == CHATGPT_PLAN || this == CLAUDE_PLAN;
    }

    public Optional<PlanProvider> toPlanProvider() {
        return switch (this) {
            case CHATGPT_PLAN -> Optional.of(PlanProvider.CHATGPT_PLAN);
            case CLAUDE_PLAN -> Optional.of(PlanProvider.CLAUDE_PLAN);
            default -> Optional.empty();
        };
    }

    public static OwnAiProvider fromPlanProvider(PlanProvider planProvider) {
        if (planProvider == null) return null;
        return switch (planProvider) {
            case CHATGPT_PLAN -> CHATGPT_PLAN;
            case CLAUDE_PLAN -> CLAUDE_PLAN;
        };
    }

    public boolean supportsModel(String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        String trimmed = modelId.trim();
        if (this == CUSTOM || this == CHATGPT_PLAN) return true;
        if (this == OPENROUTER) return AllowedModels.isAllowed(trimmed);
        return fixedModels.stream().anyMatch(m -> m.id().equals(trimmed));
    }

    public String canonicalModelId(String modelId) {
        if (modelId == null) return "";
        String trimmed = modelId.trim();
        if (this == OPENROUTER) return AllowedModels.canonicalModelId(trimmed);
        return trimmed;
    }

    public boolean supportsVision(String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        String trimmed = canonicalModelId(modelId);
        if (this == OPENROUTER) return AllowedModels.supportsVision(trimmed);
        return fixedModels.stream()
                .filter(m -> m.id().equals(trimmed))
                .map(ModelOption::vision)
                .findFirst()
                .orElse(false);
    }

    public String modelDisplayName(String modelId) {
        if (modelId == null || modelId.isBlank()) return "";
        String trimmed = canonicalModelId(modelId);
        return models().stream()
                .filter(m -> m.id().equals(trimmed))
                .map(ModelOption::name)
                .findFirst()
                .orElse(trimmed);
    }

    public static Optional<OwnAiProvider> fromId(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String needle = raw.trim().toLowerCase(Locale.ROOT);
        for (OwnAiProvider p : values()) {
            if (p.id.equals(needle)) return Optional.of(p);
        }
        return Optional.empty();
    }

    /**
     * Ollama's OpenAI-compatible API is under /v1. An Ollama address on this computer that was saved without a path
     * gets it; every other address is returned exactly as given. An address does not say which service it belongs to,
     * so only Ollama's own port counts. Same rule: completeOllamaBaseUrl in frontend/src/utils/ownAiAccounts.js.
     */
    static String completeOllamaBaseUrl(String baseUrl) {
        if (!isLocalAddress(baseUrl)) return baseUrl;
        String trimmed = StringUtils.trimTrailingCharacter(baseUrl.trim(), '/');
        URI uri = URI.create(trimmed);
        boolean bareOllama = uri.getPort() == OLLAMA_PORT && uri.getRawPath().isEmpty()
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
        return bareOllama ? trimmed + "/v1" : baseUrl;
    }

    /** Loopback addresses (localhost, 127.0.0.1, [::1]) are ask-only when used with {@link #CUSTOM}. */
    public static boolean isLocalAddress(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            URI uri = URI.create(baseUrl.trim());
            String host = uri.getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
