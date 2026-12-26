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
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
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
            String digest = sha256Fields(
                    nonNull(topic),
                    parentId == null ? "" : String.valueOf(parentId),
                    nonNull(fileName),
                    nonNull(style),
                    nonNull(language));
            return new Scope(userId, projectId, conversationId, Action.DECK, providerId, digest);
        }

        public static Scope forImage(Long userId, Long projectId, String conversationId, String providerId,
                                     String requestKey, String prompt, String aspectRatio, Long parentFolderId) {
            String digest = sha256Fields(
                    nonNull(requestKey),
                    nonNull(prompt),
                    nonNull(aspectRatio),
                    parentFolderId == null ? "" : String.valueOf(parentFolderId));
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
    public OfficialImagePermits(@Autowired(required = false) PlanPrograms planPrograms) {
        this(Clock.systemUTC(), DEFAULT_TTL, planPrograms);
    }

    public OfficialImagePermits() {
        this(Clock.systemUTC(), DEFAULT_TTL, null);
    }

    public OfficialImagePermits(Clock clock) {
        this(clock, DEFAULT_TTL, null);
    }

    public OfficialImagePermits(Clock clock, PlanPrograms planPrograms) {
        this(clock, DEFAULT_TTL, planPrograms);
    }

    OfficialImagePermits(Clock clock, Duration ttl) {
        this(clock, ttl, null);
    }

    OfficialImagePermits(Clock clock, Duration ttl, PlanPrograms planPrograms) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ttl = (ttl == null || ttl.isZero() || ttl.isNegative()) ? DEFAULT_TTL : ttl;
        if (planPrograms != null) {
            planPrograms.addChangeListener(provider -> invalidateProvider(provider.id()));
        }
    }

    /** Invalidates every outstanding permit bound to {@code providerId} (e.g. plan sign-out or account switch). */
    public void invalidateProvider(String providerId) {
        if (providerId == null || providerId.isBlank()) return;
        String needle = providerId.trim().toLowerCase(Locale.ROOT);
        entries.entrySet().removeIf(e -> needle.equals(e.getValue().scope().providerId()));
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
