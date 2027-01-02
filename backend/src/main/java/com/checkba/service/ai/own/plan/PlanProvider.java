// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.own.OwnAiProvider;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Subscription plan providers backed by locally installed official CLIs (dev-board#2863).
 */
public enum PlanProvider {

    CHATGPT_PLAN(
            "chatgpt-plan",
            "ChatGPT",
            "0.177.4",
            "",
            "gpt-6-luna",
            List.of()
    ),

    CLAUDE_PLAN(
            "claude-plan",
            "Claude",
            "2.1.355",
            "claude-opus-5-6",
            "claude-haiku-5-5",
            List.of(
                    new OwnAiProvider.ModelOption("claude-opus-5-6", "Claude Opus 5.6", true),
                    new OwnAiProvider.ModelOption("claude-sonnet-5-6", "Claude Sonnet 5.6", true),
                    new OwnAiProvider.ModelOption("claude-haiku-5-5", "Claude Haiku 5.5", true)
            )
    );

    private final String id;
    private final String displayName;
    private final String minVersion;
    private final String defaultModel;
    private final String defaultAuxModel;
    private final List<OwnAiProvider.ModelOption> staticModels;

    PlanProvider(String id, String displayName, String minVersion,
                 String defaultModel, String defaultAuxModel,
                 List<OwnAiProvider.ModelOption> staticModels) {
        this.id = id;
        this.displayName = displayName;
        this.minVersion = minVersion;
        this.defaultModel = defaultModel;
        this.defaultAuxModel = defaultAuxModel;
        this.staticModels = staticModels;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    public String minVersion() {
        return minVersion;
    }

    public String defaultModel() {
        return defaultModel;
    }

    public String defaultAuxModel() {
        return defaultAuxModel;
    }

    public List<OwnAiProvider.ModelOption> staticModels() {
        return staticModels;
    }

    public static Optional<PlanProvider> fromId(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String needle = raw.trim().toLowerCase(Locale.ROOT);
        for (PlanProvider p : values()) {
            if (p.id.equals(needle)) return Optional.of(p);
        }
        return Optional.empty();
    }
}
