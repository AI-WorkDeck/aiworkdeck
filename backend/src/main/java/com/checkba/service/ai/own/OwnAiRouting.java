// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.StreamBackedChatModel;
import com.checkba.service.ai.own.plan.PlanConversationManager;
import com.checkba.service.ai.own.plan.PlanErrorException;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import dev.langchain4j.model.chat.ChatLanguageModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Single entry point for routing AI calls to the user's active own AI account.
 *
 * <p>When active, never returns {@code null} and never falls back to the official platform channel:
 * missing readiness or credentials always raise {@link OwnAiException}.
 */
@Service
public class OwnAiRouting {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(600);

    private final OwnAiAccounts accounts;
    private final OwnAiSelection selection;
    private final Map<OwnAiProvider, String> baseUrlOverrides;
    private final Duration defaultChatTimeout;
    private final PlanPrograms planPrograms;
    private final PlanConversationManager planConversationManager;

    @Autowired
    public OwnAiRouting(OwnAiAccounts accounts,
                        OwnAiSelection selection,
                        @Value("${ai.model.open-router.timeout:600s}") Duration defaultChatTimeout,
                        @Autowired(required = false) PlanPrograms planPrograms,
                        @Autowired(required = false) PlanConversationManager planConversationManager) {
        this(accounts, selection, Map.of(), defaultChatTimeout, planPrograms, planConversationManager);
    }

    /** Convenience constructor using the default 600s chat timeout. */
    public OwnAiRouting(OwnAiAccounts accounts, OwnAiSelection selection) {
        this(accounts, selection, Map.of(), DEFAULT_TIMEOUT, null, null);
    }

    /** Test-only constructor allowing local fake server URLs for named providers. */
    OwnAiRouting(OwnAiAccounts accounts, OwnAiSelection selection, Map<OwnAiProvider, String> baseUrlOverrides) {
        this(accounts, selection, baseUrlOverrides, DEFAULT_TIMEOUT, null, null);
    }

    OwnAiRouting(OwnAiAccounts accounts, OwnAiSelection selection,
                 Map<OwnAiProvider, String> baseUrlOverrides, Duration defaultChatTimeout) {
        this(accounts, selection, baseUrlOverrides, defaultChatTimeout, null, null);
    }

    public OwnAiRouting(OwnAiAccounts accounts, OwnAiSelection selection,
                        Map<OwnAiProvider, String> baseUrlOverrides, Duration defaultChatTimeout,
                        PlanPrograms planPrograms, PlanConversationManager planConversationManager) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.selection = Objects.requireNonNull(selection, "selection");
        this.baseUrlOverrides = baseUrlOverrides == null ? Map.of() : Map.copyOf(baseUrlOverrides);
        this.defaultChatTimeout = (defaultChatTimeout == null || defaultChatTimeout.isZero() || defaultChatTimeout.isNegative())
                ? DEFAULT_TIMEOUT : defaultChatTimeout;
        this.planPrograms = planPrograms;
        this.planConversationManager = planConversationManager;
    }

    public boolean active() {
        return selection.isActive();
    }

    public Optional<OwnAiProvider> activeProvider() {
        return selection.activeProvider();
    }

    public String activeProviderId() {
        return selection.rawActive();
    }

    public boolean isActivePlan() {
        return selection.activeProvider().map(OwnAiProvider::isPlan).orElse(false);
    }

    /**
     * True when a subscription plan is active and automatic writing completion has not been explicitly
     * enabled by the user (PLANS-DECISIONS.md §1 / INTERFACE-PLANS.md §6).
     */
    public boolean isPlanAutocompleteBlocked() {
        return isActivePlan() && !selection.isPlanAutocompleteEnabled();
    }

    /** Releases any live CLI session and MCP token for {@code (userId, conversationId)}. */
    public void releasePlanConversation(Long userId, String conversationId) {
        if (planConversationManager != null) {
            planConversationManager.release(userId, conversationId);
        }
    }

    /**
     * Resolves a requested model ID against the active own account.
     * If an older conversation carries a model from another provider, falls back to the active
     * provider's configured default model — never to official AI.
     */
    public String modelFor(String requested) {
        OwnAiProvider provider = requireActiveProvider();
        String trimmed = requested == null ? "" : requested.trim();
        if (!trimmed.isEmpty()) {
            if (provider == OwnAiProvider.CUSTOM) {
                String configuredMain = selection.modelOf(OwnAiProvider.CUSTOM);
                String configuredAux = selection.auxModelOf(OwnAiProvider.CUSTOM);
                if (trimmed.equals(configuredMain) || trimmed.equals(configuredAux)) {
                    return trimmed;
                }
            } else if (provider == OwnAiProvider.CHATGPT_PLAN) {
                List<OwnAiProvider.ModelOption> listed = selection.modelsFor(OwnAiProvider.CHATGPT_PLAN);
                if (!listed.isEmpty()) {
                    if (listed.stream().anyMatch(m -> m.id().equals(trimmed))) {
                        return trimmed;
                    }
                } else {
                    String configuredMain = selection.modelOf(OwnAiProvider.CHATGPT_PLAN);
                    String configuredAux = selection.auxModelOf(OwnAiProvider.CHATGPT_PLAN);
                    if (trimmed.equals(configuredMain) || trimmed.equals(configuredAux)) {
                        return trimmed;
                    }
                }
            } else if (provider.supportsModel(trimmed)) {
                return provider.canonicalModelId(trimmed);
            }
        }
        String fallback = selection.modelOf(provider);
        if (fallback == null || fallback.isBlank()) {
            if (provider == OwnAiProvider.CHATGPT_PLAN) {
                return "";
            }
            throw new OwnAiException(provider, OwnAiException.Reason.MODEL_UNAVAILABLE);
        }
        return fallback;
    }

    /** Models the user can pick on the active account; a custom service has only the ones the user typed in. */
    public List<OwnAiProvider.ModelOption> selectableModels() {
        OwnAiProvider provider = selection.activeProvider().orElse(null);
        if (provider == null) return List.of();
        if (provider != OwnAiProvider.CUSTOM) return provider.models();
        return java.util.stream.Stream.of(selection.modelOf(provider), selection.auxModelOf(provider))
                .filter(m -> m != null && !m.isBlank()).distinct()
                .map(m -> new OwnAiProvider.ModelOption(m, m, false)).toList();
    }

    /** Key and address of the active account, for the PPT component, which calls the provider itself. */
    public Connection connection() {
        OwnAiProvider provider = requireActiveProvider();
        OwnAiAccounts.Account account = requireAccount(provider);
        return new Connection(account.apiKey(), resolveBaseUrl(provider, account));
    }

    public record Connection(String apiKey, String baseUrl) {
        @Override
        public String toString() {
            return "Connection[apiKey=***, baseUrl=" + baseUrl + "]";
        }
    }

    public String auxModel() {
        OwnAiProvider provider = requireActiveProvider();
        String aux = selection.auxModelOf(provider);
        if (aux == null || aux.isBlank()) {
            if (provider == OwnAiProvider.CHATGPT_PLAN) {
                return "";
            }
            throw new OwnAiException(provider, OwnAiException.Reason.MODEL_UNAVAILABLE);
        }
        return aux;
    }

    public boolean askOnly() {
        return selection.activeProvider().map(selection::askOnly).orElse(false);
    }

    /**
     * Two distinct models on the active own provider for dual-reviewer automatic writing completion,
     * or empty when only a single model is configured (e.g. {@code custom} with one model).
     */
    public List<String> automaticReviewModels() {
        OwnAiProvider provider = requireActiveProvider();
        if (provider.isPlan() && !selection.isPlanAutocompleteEnabled()) {
            return List.of();
        }
        String primary = selection.modelOf(provider);
        String aux = selection.auxModelOf(provider);
        if (primary != null && !primary.isBlank() && aux != null && !aux.isBlank() && !primary.equals(aux)) {
            return List.of(primary, aux);
        }
        if (provider == OwnAiProvider.CUSTOM) {
            return List.of();
        }
        List<String> distinct = selection.modelsFor(provider).stream()
                .map(OwnAiProvider.ModelOption::id)
                .distinct()
                .limit(2)
                .toList();
        return distinct.size() >= 2 ? distinct : List.of();
    }

    public CancellableStreamingChatModel streaming(String model) {
        return streaming(model, defaultChatTimeout);
    }

    public CancellableStreamingChatModel streaming(String model, Duration timeout) {
        return streaming(model, timeout, null);
    }

    /** Reasoning levels the user may pick for this model on the active account; empty = no choice. */
    public List<String> reasoningEfforts(String model) {
        return selection.activeProvider().map(p -> p.reasoningEfforts(model)).orElse(List.of());
    }

    /** @param effort the level the user picked for this turn, or null for the provider's default. */
    public CancellableStreamingChatModel streaming(String model, Duration timeout, String effort) {
        OwnAiProvider provider = requireActiveProvider();
        if (provider.isPlan()) {
            return streamingPlan(provider, model);
        }
        String resolvedModel = modelFor(model);
        OwnAiAccounts.Account account = requireAccount(provider);
        Duration effectiveTimeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                ? defaultChatTimeout : timeout;
        String baseUrl = resolveBaseUrl(provider, account);
        String apiKey = account.apiKey() == null ? "" : account.apiKey();
        String picked = effort != null && provider.reasoningEfforts(resolvedModel).contains(effort) ? effort : null;

        CancellableStreamingChatModel direct = switch (provider) {
            case DEEPSEEK, OPENROUTER, CUSTOM ->
                    new OpenAiFormatChatModel(provider, apiKey, baseUrl, resolvedModel, effectiveTimeout);
            case OPENAI ->
                    new OpenAiResponsesChatModel(apiKey, baseUrl, resolvedModel, effectiveTimeout).effort(picked);
            case CLAUDE ->
                    new ClaudeStreamingChatModel(apiKey, baseUrl, resolvedModel, effectiveTimeout).effort(picked);
            case CHATGPT_PLAN, CLAUDE_PLAN ->
                    throw new IllegalStateException("Plan provider routed unexpectedly");
        };
        return new AccountBoundChatModel(direct, provider, account, accounts);
    }

    /**
     * Which account AI calls use right now, only for comparing two moments: equal means the same provider with the
     * same key/address (for API-key accounts), the same signed-in plan program/version (for subscription plans),
     * or official AI both times. Usage-limit-only rechecks leave plan version/info unchanged.
     */
    public Object accountState() {
        String active = selection.rawActive();
        String normalized = active == null ? "" : active;
        OwnAiProvider provider = OwnAiProvider.fromId(normalized).orElse(null);
        if (provider != null && provider.isPlan()) {
            PlanProvider pp = provider.toPlanProvider().orElseThrow();
            PlanPrograms.ProgramInfo info = planPrograms == null ? null : planPrograms.find(pp).orElse(null);
            long version = planPrograms == null ? -1L : planPrograms.providerVersion(pp);
            return new AccountState(normalized, null, info, version);
        }
        return new AccountState(normalized, normalized.isEmpty() ? null : accounts.find(normalized).orElse(null),
                null, 0L);
    }

    private record AccountState(String provider, OwnAiAccounts.Account account,
                                PlanPrograms.ProgramInfo planInfo, long planVersion) {
        @Override
        public boolean equals(Object o) {
            return o instanceof AccountState other
                    && provider.equals(other.provider)
                    && OwnAiAccounts.sameAccount(account, other.account)
                    && planVersion == other.planVersion
                    && Objects.equals(planInfo, other.planInfo);
        }

        @Override
        public int hashCode() {
            return Objects.hash(provider, planVersion);
        }

        @Override
        public String toString() {
            return "AccountState[provider=" + provider + "]";
        }
    }

    private CancellableStreamingChatModel streamingPlan(OwnAiProvider provider, String requestedModel) {
        PlanProvider planProvider = provider.toPlanProvider().orElseThrow();
        if (planPrograms == null || planConversationManager == null) {
            throw new OwnAiException(provider, OwnAiException.Reason.NOT_READY);
        }
        long boundVersion = planPrograms.providerVersion(planProvider);
        try {
            planPrograms.requireReady(planProvider);
        } catch (PlanErrorException planErr) {
            throw OwnAiException.fromPlanError(planErr);
        }
        String resolvedModel = modelFor(requestedModel);
        CancellableStreamingChatModel direct = planConversationManager.modelFor(planProvider, resolvedModel);
        return new AccountBoundChatModel(direct, provider, planPrograms, planProvider, boundVersion);
    }

    public ChatLanguageModel blocking(String model) {
        return blocking(model, defaultChatTimeout, null);
    }

    public ChatLanguageModel blocking(String model, Duration timeout, Integer maxOutputTokens) {
        Duration effectiveTimeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                ? defaultChatTimeout : timeout;
        CancellableStreamingChatModel delegate = streaming(model, effectiveTimeout);
        return new StreamBackedChatModel(delegate, effectiveTimeout, maxOutputTokens, 1);
    }

    private OwnAiProvider requireActiveProvider() {
        if (selection.hasUnknownActive()) {
            throw OwnAiException.unknownAccount(selection.rawActive());
        }
        return selection.activeProvider().orElseThrow(() ->
                new IllegalStateException("Own AI account is not active"));
    }

    private OwnAiAccounts.Account requireAccount(OwnAiProvider provider) {
        if (!accounts.received()) {
            throw new OwnAiException(provider, OwnAiException.Reason.NOT_READY);
        }
        OwnAiAccounts.Account acc = accounts.find(provider.id()).orElseThrow(() ->
                new OwnAiException(provider, OwnAiException.Reason.NO_KEY));
        if (provider == OwnAiProvider.CUSTOM) {
            if (acc.baseUrl() == null || acc.baseUrl().isBlank()) {
                throw new OwnAiException(provider, OwnAiException.Reason.NO_KEY);
            }
            if (!OwnAiProvider.isLocalAddress(acc.baseUrl())
                    && (acc.apiKey() == null || acc.apiKey().isBlank())) {
                throw new OwnAiException(provider, OwnAiException.Reason.NO_KEY);
            }
        } else if (acc.apiKey() == null || acc.apiKey().isBlank()) {
            throw new OwnAiException(provider, OwnAiException.Reason.NO_KEY);
        }
        return acc;
    }

    private String resolveBaseUrl(OwnAiProvider provider, OwnAiAccounts.Account account) {
        if (baseUrlOverrides.containsKey(provider)) {
            return baseUrlOverrides.get(provider);
        }
        if (provider == OwnAiProvider.CUSTOM) {
            return OwnAiProvider.completeOllamaBaseUrl(account.baseUrl());
        }
        return provider.defaultBaseUrl();
    }
}
