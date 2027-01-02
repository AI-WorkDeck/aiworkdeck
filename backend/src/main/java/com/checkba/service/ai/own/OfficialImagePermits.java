// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.own.plan.PlanPrograms;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * In-memory, one-shot, scope-bound permits authorizing a single Official AI image/PPT task
 * while the user's own AI account (which cannot generate images here) stays active.
 *
 * <p>Never persisted to database and never logs permit IDs or content digests.
 * {@link #consume(String, Scope)} atomically removes the entry before comparing expiry and scope,
 * so replays, concurrent races, expirations, and mismatched requests all fail closed and invalidate
 * the permit.
 *
 * <p>The cards waiting for the user's answer are kept here too. Stopping the conversation, any account
 * change and an app restart end a card; {@link #approveCard} takes it and stages its permit under the same
 * lock, so whichever comes first wins. A new message ends only permits: the answer itself is a new message.
 */
@Service
public class OfficialImagePermits {

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(30);
    private static final int PERMIT_BYTES = 32;
    private static final int MAX_ENTRIES = 4096;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ThreadLocal<Boolean> OFFICIAL_AUTHORIZED = new ThreadLocal<>();

    public enum Action {
        DECK("deck"),
        IMAGE("image"),
        RETRY("retry");

        private final String code;

        Action(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * Exact scope to which a one-shot permit is bound.
     * {@link #toString()} omits {@code contentDigest} so digests never leak into logs or diagnostics.
     */
    public record Scope(Long userId, Long projectId, String conversationId,
                        Action action, String providerId, String contentDigest) {
        public Scope {
            conversationId = conversationId == null ? "" : conversationId.trim();
            providerId = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
            contentDigest = contentDigest == null ? "" : contentDigest.trim();
        }

        public static Scope forDeck(Long userId, Long projectId, String conversationId, String providerId,
                                    String topic, Long parentId, String fileName, String style, String language) {
            Long canonicalParentId = normalizeRootFolderId(parentId);
            String digest = sha256Fields(
                    nonNull(topic),
                    canonicalParentId == null ? "" : String.valueOf(canonicalParentId),
                    nonNull(fileName),
                    nonNull(style),
                    nonNull(language));
            return new Scope(userId, projectId, conversationId, Action.DECK, providerId, digest);
        }

        public static Scope forImage(Long userId, Long projectId, String conversationId, String providerId,
                                     String requestKey, String prompt, String aspectRatio, Long parentFolderId) {
            Long canonicalParentFolderId = normalizeRootFolderId(parentFolderId);
            String digest = sha256Fields(
                    nonNull(requestKey),
                    nonNull(prompt),
                    nonNull(aspectRatio),
                    canonicalParentFolderId == null ? "" : String.valueOf(canonicalParentFolderId));
            return new Scope(userId, projectId, conversationId, Action.IMAGE, providerId, digest);
        }

        public static Scope forRetry(Long userId, Long projectId, String conversationId, String providerId,
                                     Long fileId, boolean exportEditable, String language) {
            String digest = sha256Fields(
                    fileId == null ? "" : String.valueOf(fileId),
                    String.valueOf(exportEditable),
                    nonNull(language));
            return new Scope(userId, projectId, conversationId, Action.RETRY, providerId, digest);
        }

        @Override
        public String toString() {
            return "Scope[action=" + action + ", provider=" + providerId + "]";
        }
    }

    private record Entry(Scope scope, Instant expiresAt) {
    }

    private final Clock clock;
    private final Duration ttl;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    /**
     * A card the user has not answered yet; providerId is the account named on it. {@code deadline} is set once
     * the user has pressed "official AI, this once" and still has to give the cross-border consent.
     */
    private record Card(Long userId, String conversationId, String providerId, Instant deadline) {
        Card {
            conversationId = conversationId == null ? "" : conversationId.trim();
            providerId = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        }

        boolean belongsTo(Long user, String conversation, String provider) {
            Card other = new Card(user, conversation, provider, null);
            return Objects.equals(userId, other.userId) && conversationId.equals(other.conversationId)
                    && providerId.equals(other.providerId);
        }
    }

    /** Guards {@link #cards} and every issue / revoke. Nothing called under it may call back into the account classes. */
    private final Object lock = new Object();
    private final Map<String, Card> cards = new LinkedHashMap<>();

    @Autowired
    public OfficialImagePermits(@Autowired(required = false) OwnAiAccounts ownAiAccounts,
                                @Autowired(required = false) OwnAiSelection ownAiSelection,
                                @Autowired(required = false) PlanPrograms planPrograms) {
        this(Clock.systemUTC(), DEFAULT_TTL, ownAiAccounts, ownAiSelection, planPrograms);
    }

    public OfficialImagePermits() {
        this(Clock.systemUTC(), DEFAULT_TTL, null, null, null);
    }

    public OfficialImagePermits(Clock clock) {
        this(clock, DEFAULT_TTL, null, null, null);
    }

    public OfficialImagePermits(Clock clock, PlanPrograms planPrograms) {
        this(clock, DEFAULT_TTL, null, null, planPrograms);
    }

    public OfficialImagePermits(Clock clock, OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection) {
        this(clock, DEFAULT_TTL, ownAiAccounts, ownAiSelection, null);
    }

    public OfficialImagePermits(Clock clock, OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection,
                                PlanPrograms planPrograms) {
        this(clock, DEFAULT_TTL, ownAiAccounts, ownAiSelection, planPrograms);
    }

    OfficialImagePermits(Clock clock, Duration ttl) {
        this(clock, ttl, null, null, null);
    }

    OfficialImagePermits(Clock clock, Duration ttl, OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection) {
        this(clock, ttl, ownAiAccounts, ownAiSelection, null);
    }

    OfficialImagePermits(Clock clock, Duration ttl, OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection,
                         PlanPrograms planPrograms) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ttl = (ttl == null || ttl.isZero() || ttl.isNegative()) ? DEFAULT_TTL : ttl;
        bindAccountChangeSources(ownAiAccounts, ownAiSelection, planPrograms);
    }

    /**
     * Subscribes to real account / active-provider changes without storing any credentials or secrets in
     * permit state: per-provider credential/URL edits or removals revoke only that provider via
     * {@link #invalidateProvider(String)}, while switching the active provider revokes all permits.
     */
    public void bindAccountChangeSources(OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection) {
        bindAccountChangeSources(ownAiAccounts, ownAiSelection, null);
    }

    /**
     * Subscribes to API-key account changes, active-provider switches, and subscription plan state
     * changes using the single {@link #invalidateProvider(String)} / {@link #revokeAll()} path.
     */
    public void bindAccountChangeSources(OwnAiAccounts ownAiAccounts, OwnAiSelection ownAiSelection,
                                         PlanPrograms planPrograms) {
        if (ownAiAccounts != null) {
            ownAiAccounts.addProviderChangeListener(this::invalidateProvider);
        }
        if (ownAiSelection != null) {
            ownAiSelection.addActiveChangeListener(this::revokeAll);
        }
        if (planPrograms != null) {
            planPrograms.addProviderInvalidationListener(provider -> invalidateProvider(provider.id()));
        }
    }

    /** Invalidates every waiting card, outstanding permit and staged replay bound to {@code providerId}. */
    public void invalidateProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) return;
        String needle = providerId.trim().toLowerCase(Locale.ROOT);
        synchronized (lock) {
            cards.values().removeIf(c -> needle.equals(c.providerId()));
            revokePermits(s -> needle.equals(s.providerId()));
        }
    }

    /** Remembers a card shown to the user; without this record its answer runs nothing. */
    public void registerCard(String cardId, Long userId, String conversationId, String providerId) {
        synchronized (lock) {
            cards.put(cardId, new Card(userId, conversationId, providerId, null));
            if (cards.size() > MAX_ENTRIES) {
                var oldest = cards.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
        }
    }

    /** Whether pressing "official AI, this once" on this card would still run it. Takes nothing. */
    public boolean cardWaiting(String cardId, Long userId, String conversationId, String providerId) {
        synchronized (lock) {
            Card card = cardId == null ? null : cards.get(cardId);
            return card != null && card.belongsTo(userId, conversationId, providerId) && !expired(card);
        }
    }

    /**
     * The user pressed "official AI, this once" but the cross-border consent is missing: the card waits for that
     * consent as long as a permit would live, counted from the first press. Pressing again does not add time.
     */
    public void holdCardForConsent(String cardId) {
        synchronized (lock) {
            cards.computeIfPresent(cardId, (id, c) -> c.deadline() != null ? c
                    : new Card(c.userId(), c.conversationId(), c.providerId(), clock.instant().plus(ttl)));
        }
    }

    /** True (and the card is gone) when the wait for the consent ran out. */
    public boolean takeExpiredCard(String cardId) {
        synchronized (lock) {
            Card card = cardId == null ? null : cards.get(cardId);
            return card != null && expired(card) && cards.remove(cardId, card);
        }
    }

    private boolean expired(Card card) {
        return card.deadline() != null && !clock.instant().isBefore(card.deadline());
    }

    /**
     * The user answered "official AI, this once": takes the card, then issues its permit and stages the replay.
     * A permit issued after waiting for the consent ends no later than that wait.
     *
     * @return false when the card has already ended; then {@code issue} is not called
     */
    public boolean approveCard(String cardId, Long userId, String conversationId, String providerId,
                               Action action, Supplier<String> issue) {
        synchronized (lock) {
            if (!cardWaiting(cardId, userId, conversationId, providerId)) return false;
            Instant deadline = cards.remove(cardId).deadline();
            String permitId = issue.get();
            if (deadline != null) {
                entries.computeIfPresent(permitId, (id, e) -> deadline.isBefore(e.expiresAt())
                        ? new Entry(e.scope(), deadline) : e);
            }
            OfficialImageConfirmation.approveReplay(conversationId, action, permitId);
            return true;
        }
    }

    /** The user stopped this conversation (callers have checked access): its cards and permits are over. */
    public void stopConversation(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return;
        String conv = conversationId.trim();
        synchronized (lock) {
            cards.values().removeIf(c -> conv.equals(c.conversationId()));
            revokePermits(s -> conv.equals(s.conversationId()));
        }
    }

    private int revokePermits(Predicate<Scope> which) {
        Set<String> revokedIds = new HashSet<>();
        entries.entrySet().removeIf(e -> which.test(e.getValue().scope()) && revokedIds.add(e.getKey()));
        OfficialImageConfirmation.withdrawReplaysByPermitIds(revokedIds);
        return revokedIds.size();
    }

    /**
     * Canonicalizes project root folder IDs: {@code 0L} and {@code null} both mean project root and
     * normalize to {@code null}. Non-zero folder IDs are preserved untouched so root never matches a
     * specific subfolder.
     */
    public static Long normalizeRootFolderId(Long folderId) {
        return (folderId == null || folderId == 0L) ? null : folderId;
    }

    /** Ends all waiting cards, unconsumed permits and staged replay approvals (the active account changed). */
    public void revokeAll() {
        synchronized (lock) {
            cards.clear();
            entries.clear();
            OfficialImageConfirmation.clearAllReplays();
        }
    }

    /**
     * Revokes all unconsumed permits bound to {@code (userId, conversationId)} on a new user message, without
     * affecting other users or conversations. Waiting cards stay: the answer to a card is itself a new message.
     */
    public int revokeForConversation(Long userId, String conversationId) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return 0;
        }
        String normalizedConv = conversationId.trim();
        synchronized (lock) {
            return revokePermits(s -> Objects.equals(s.userId(), userId) && normalizedConv.equals(s.conversationId()));
        }
    }

    /** Issues a random 32-byte URL-safe token bound to {@code scope}. Never logged. */
    public String issue(Scope scope) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(scope.action(), "scope.action");
        if (scope.contentDigest().isBlank()) {
            throw new IllegalArgumentException("scope.contentDigest is required");
        }
        byte[] bytes = new byte[PERMIT_BYTES];
        RANDOM.nextBytes(bytes);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        synchronized (lock) {
            evictExpiredIfNeeded();
            entries.put(id, new Entry(scope, clock.instant().plus(ttl)));
        }
        return id;
    }

    /** Whether {@link #consume} would accept this permit right now. Takes nothing. */
    public boolean holds(String permitId, Scope expected) {
        Entry entry = permitId == null || permitId.isBlank() ? null : entries.get(permitId);
        return entry != null && clock.instant().isBefore(entry.expiresAt()) && entry.scope().equals(expected);
    }

    /**
     * Atomically removes and validates {@code permitId} against {@code expected}.
     * Removes BEFORE comparing so mismatches, expirations, and concurrent attempts invalidate it.
     */
    public boolean consume(String permitId, Scope expected) {
        if (permitId == null || permitId.isBlank() || expected == null) {
            return false;
        }
        Entry entry = entries.remove(permitId);
        if (entry == null) {
            return false;
        }
        if (!clock.instant().isBefore(entry.expiresAt())) {
            return false;
        }
        return entry.scope().equals(expected);
    }

    /** True only inside a task/call whose one-shot official permit was just atomically consumed. */
    public static boolean isOfficialAuthorizedOnThread() {
        return Boolean.TRUE.equals(OFFICIAL_AUTHORIZED.get());
    }

    public static <T> T callAuthorizedOfficial(Supplier<T> action) {
        Boolean previous = OFFICIAL_AUTHORIZED.get();
        OFFICIAL_AUTHORIZED.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                OFFICIAL_AUTHORIZED.remove();
            } else {
                OFFICIAL_AUTHORIZED.set(previous);
            }
        }
    }

    public static void runAuthorizedOfficial(Runnable action) {
        callAuthorizedOfficial(() -> {
            action.run();
            return null;
        });
    }

    private void evictExpiredIfNeeded() {
        if (entries.size() < 256) return;
        Instant now = clock.instant();
        entries.entrySet().removeIf(e -> !now.isBefore(e.getValue().expiresAt()));
        if (entries.size() >= MAX_ENTRIES) {
            // Drop oldest entries if flooded
            int toDrop = entries.size() - MAX_ENTRIES + 1;
            var it = entries.keySet().iterator();
            while (toDrop-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String sha256Fields(String... fields) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String f : fields) {
                String v = f == null ? "" : f;
                byte[] utf8 = v.getBytes(StandardCharsets.UTF_8);
                md.update((utf8.length + ":").getBytes(StandardCharsets.UTF_8));
                md.update(utf8);
                md.update((byte) 0);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
