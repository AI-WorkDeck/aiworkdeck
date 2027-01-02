// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.model.entity.ConversationAiAccount;
import com.checkba.repository.ConversationAiAccountRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Persists and resolves per-conversation AI account bindings (Official AI vs a specific own AI account).
 *
 * <p>Fail-closed contract: once a conversation is bound to an own-AI provider, it stays bound to that
 * provider even if credentials are later removed, paused, signed out, or unrecognized — callers receive
 * an explicit problem/error and never silently fall back to Official AI.
 */
@Service
public class ConversationAiAccountService {

    public record ConversationAccountView(
            String conversationId,
            boolean bound,
            String provider,
            String effectiveProvider,
            boolean inherited,
            @JsonInclude(JsonInclude.Include.NON_NULL) String problem) {
    }

    private final ConversationAiAccountRepository repository;
    private final OwnAiSelection selection;

    @Autowired
    public ConversationAiAccountService(ConversationAiAccountRepository repository,
                                        OwnAiSelection selection) {
        this.repository = repository;
        this.selection = selection;
    }

    public boolean isLocalMode() {
        return selection != null && selection.isLocalMode();
    }

    /** Raw stored value ({@code "official"} or provider ID), or empty if this conversation inherits the global setting. */
    public Optional<String> rawStoredProvider(String conversationId) {
        if (!isLocalMode() || conversationId == null || conversationId.isBlank()) {
            return Optional.empty();
        }
        return repository.findById(conversationId.trim())
                .map(ConversationAiAccount::getProvider)
                .map(String::trim)
                .filter(s -> !s.isEmpty());
    }

    /**
     * Resolves the {@link OwnAiConversationScope.Binding} for {@code conversationId}, or {@code null}
     * when the conversation has no explicit binding (inherits global {@code ai.own.active}).
     */
    public OwnAiConversationScope.Binding resolveBinding(String conversationId) {
        return rawStoredProvider(conversationId)
                .map(OwnAiConversationScope.Binding::fromStored)
                .orElse(null);
    }

    /**
     * Resolves the binding for a chat turn: if the request explicitly names an account (e.g. chosen on a
     * brand-new conversation before its first message), validates and persists it if not yet stored;
     * otherwise uses the persisted conversation binding (or {@code null} to inherit global).
     */
    public OwnAiConversationScope.Binding resolveOrBindForTurn(String conversationId, Long userId, String requestedProvider) {
        if (!isLocalMode()) return null;
        Optional<String> existing = rawStoredProvider(conversationId);
        if (existing.isPresent()) {
            return OwnAiConversationScope.Binding.fromStored(existing.get());
        }
        String trimmedReq = requestedProvider == null ? "" : requestedProvider.trim();
        if (!trimmedReq.isEmpty()) {
            OwnAiConversationScope.Binding binding = OwnAiConversationScope.Binding.fromStored(trimmedReq);
            if (binding != null && conversationId != null && !conversationId.isBlank() && userId != null) {
                String canonical = binding.isOfficial()
                        ? OwnAiConversationScope.OFFICIAL_MARKER
                        : OwnAiProvider.fromId(binding.providerId()).map(OwnAiProvider::id).orElse(binding.providerId());
                repository.save(new ConversationAiAccount(conversationId.trim(), userId, canonical, LocalDateTime.now()));
            }
            return binding;
        }
        return null;
    }

    public ConversationAccountView getForConversation(String conversationId) {
        String cid = conversationId == null ? "" : conversationId.trim();
        Optional<String> stored = rawStoredProvider(cid);
        if (stored.isPresent()) {
            String raw = stored.get();
            if (OwnAiConversationScope.OFFICIAL_MARKER.equalsIgnoreCase(raw)) {
                return new ConversationAccountView(cid, true, null, null, false, null);
            }
            String problem = selection.unusableReasonForProvider(raw);
            return new ConversationAccountView(cid, true, raw, raw, false, problem);
        }
        String globalRaw = selection.globalRawActive();
        if (globalRaw.isEmpty()) {
            return new ConversationAccountView(cid, false, null, null, true, null);
        }
        String problem = selection.unusableReasonForProvider(globalRaw);
        return new ConversationAccountView(cid, false, null, globalRaw, true, problem);
    }

    /**
     * Binds {@code conversationId} to Official AI ({@code rawProvider == null}) or to a specific own-AI provider.
     * Enforces the exact same #3216 M1 readiness and auth-state checks as global {@link OwnAiSelection#setActive}.
     */
    public ConversationAccountView setForConversation(String conversationId, Long userId, String rawProvider) {
        String cid = conversationId == null ? "" : conversationId.trim();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("conversationId is required");
        }
        String validated = selection.validateSelectable(rawProvider);
        String toStore = validated.isEmpty() ? OwnAiConversationScope.OFFICIAL_MARKER : validated;
        repository.save(new ConversationAiAccount(cid, userId == null ? 0L : userId, toStore, LocalDateTime.now()));
        return getForConversation(cid);
    }

    public void deleteForConversation(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return;
        repository.deleteById(conversationId.trim());
    }

    public void copyOnFork(String sourceConversationId, String targetConversationId, Long userId) {
        if (!isLocalMode() || sourceConversationId == null || targetConversationId == null) return;
        rawStoredProvider(sourceConversationId).ifPresent(provider ->
                repository.save(new ConversationAiAccount(targetConversationId.trim(),
                        userId == null ? 0L : userId, provider, LocalDateTime.now())));
    }
}
