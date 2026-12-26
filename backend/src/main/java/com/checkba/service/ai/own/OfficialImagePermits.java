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
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * In-memory, one-shot, scope-bound permits authorizing a single Official AI image/PPT task
 * while the user's own AI account (which cannot generate images here) stays active.
 *
 * <p>Never persisted to database and never logs permit IDs or content digests.
 * {@link #consume(String, Scope)} atomically removes the entry before comparing expiry and scope,
 * so replays, concurrent races, expirations, and mismatched requests all fail closed and invalidate
 * the permit.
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

    /** Invalidates every outstanding permit and staged replay bound to {@code providerId}. */
    public void invalidateProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) return;
        String needle = providerId.trim().toLowerCase(Locale.ROOT);
        Set<String> revokedIds = new HashSet<>();
        entries.entrySet().removeIf(e -> {
            if (needle.equals(e.getValue().scope().providerId())) {
                revokedIds.add(e.getKey());
                return true;
            }
            return false;
        });
        if (!revokedIds.isEmpty()) {
            OfficialImageConfirmation.withdrawReplaysByPermitIds(revokedIds);
        }
    }

    /**
     * Canonicalizes project root folder IDs: {@code 0L} and {@code null} both mean project root and
     * normalize to {@code null}. Non-zero folder IDs are preserved untouched so root never matches a
     * specific subfolder.
     */
    public static Long normalizeRootFolderId(Long folderId) {
        return (folderId == null || folderId == 0L) ? null : folderId;
    }

    /** Revokes all unconsumed permits and staged replay approvals (e.g. when accounts or active provider change). */
    public void revokeAll() {
        entries.clear();
        OfficialImageConfirmation.clearAllReplays();
    }

    /**
     * Revokes all unconsumed permits bound to {@code (userId, conversationId)} (e.g. on stop, new user
     * message, or conversation switch) without affecting other users or conversations.
     */
    public int revokeForConversation(Long userId, String conversationId) {
        if (userId == null || conversationId == null || conversationId.isBlank()) {
            return 0;
        }
        String normalizedConv = conversationId.trim();
        Set<String> revokedIds = new HashSet<>();
        entries.entrySet().removeIf(e -> {
            Scope s = e.getValue().scope();
            if (Objects.equals(s.userId(), userId) && normalizedConv.equals(s.conversationId())) {
                revokedIds.add(e.getKey());
                return true;
            }
            return false;
        });
        if (!revokedIds.isEmpty()) {
            OfficialImageConfirmation.withdrawReplayIfPermit(normalizedConv, revokedIds);
        }
        return revokedIds.size();
    }

    /** Issues a random 32-byte URL-safe token bound to {@code scope}. Never logged. */
    public String issue(Scope scope) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(scope.action(), "scope.action");
        if (scope.contentDigest().isBlank()) {
            throw new IllegalArgumentException("scope.contentDigest is required");
        }
        evictExpiredIfNeeded();
        byte[] bytes = new byte[PERMIT_BYTES];
        RANDOM.nextBytes(bytes);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        entries.put(id, new Entry(scope, clock.instant().plus(ttl)));
        return id;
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
