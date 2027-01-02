// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * In-memory registry of locally detected subscription CLI programs handed over by the desktop shell
 * via {@code PUT /api/desktop/own-ai/plans}.
 *
 * <p>Never stores emails or credentials, and never persists to the database. Whenever a provider's
 * state, command, home directory, or version changes (or disappears), registered listeners are
 * notified so old subprocesses for that provider are terminated immediately.
 */
@Component
public class PlanPrograms {

    public enum PlanState {
        OK("ok"),
        NOT_INSTALLED("not_installed"),
        OUTDATED("outdated"),
        BROKEN("broken"),
        SIGNED_OUT("signed_out");

        private final String wire;

        PlanState(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static PlanState fromWire(String raw) {
            if (raw == null || raw.isBlank()) return BROKEN;
            String needle = raw.trim().toLowerCase(Locale.ROOT);
            for (PlanState s : values()) {
                if (s.wire.equals(needle)) return s;
            }
            return BROKEN;
        }
    }

    public record ProgramInfo(
            List<String> command,
            Map<String, String> env,
            boolean batch,
            String home,
            String version,
            PlanState state,
            String profileId,
            Long loginGeneration,
            Long stateRevision) {

        public ProgramInfo(List<String> command, String home, String version, PlanState state) {
            this(command, Map.of(), false, home, version, state, null, null, null);
        }

        public ProgramInfo(List<String> command,
                           Map<String, String> env,
                           boolean batch,
                           String home,
                           String version,
                           PlanState state) {
            this(command, env, batch, home, version, state, null, null, null);
        }

        public ProgramInfo {
            command = command == null
                    ? List.of()
                    : command.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toList();
            if (env == null || env.isEmpty()) {
                env = Map.of();
            } else {
                Map<String, String> copy = new java.util.LinkedHashMap<>();
                for (Map.Entry<String, String> e : env.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                        copy.put(e.getKey().trim(), e.getValue());
                    }
                }
                env = copy.isEmpty() ? Map.of() : Map.copyOf(copy);
            }
            home = home == null ? "" : home.trim();
            version = version == null ? "" : version.trim();
            state = state == null ? PlanState.BROKEN : state;
            profileId = (profileId == null || profileId.isBlank()) ? null : profileId.trim();
            loginGeneration = (loginGeneration != null && loginGeneration > 0L) ? loginGeneration : null;
            stateRevision = (stateRevision != null && stateRevision > 0L) ? stateRevision : null;
        }

        public String effectiveProfileId() {
            return profileId != null ? profileId : "default";
        }

        public boolean hasAuthWatermark() {
            return loginGeneration != null && loginGeneration > 0L
                    && stateRevision != null && stateRevision > 0L;
        }

        public ProgramInfo withState(PlanState nextState) {
            return new ProgramInfo(command, env, batch, home, version, nextState,
                    profileId, loginGeneration, stateRevision);
        }

        public boolean isUsable() {
            return state == PlanState.OK
                    && !command.isEmpty()
                    && PlanProcessSupport.isAbsoluteExecutablePath(command.get(0))
                    && !home.isEmpty();
        }

        @Override
        public String toString() {
            return "ProgramInfo[state=" + state.wire() + ", version=" + version
                    + ", batch=" + batch + ", commandCount=" + command.size()
                    + ", gen=" + loginGeneration + ", rev=" + stateRevision + "]";
        }
    }

    public record SuspensionSpec(
            PlanProvider provider,
            String profileId,
            Long loginGeneration,
            Long stateRevision,
            PlanState state,
            String attempt) {
    }

    public record SuspensionReceipt(
            String provider,
            String id,
            String profileId,
            Long loginGeneration,
            Long stateRevision,
            String state,
            String attempt,
            String ackStatus,
            boolean confirmed) {

        static SuspensionReceipt of(SuspensionSpec spec, String ackStatus, boolean confirmed) {
            String p = spec != null && spec.provider() != null ? spec.provider().id() : null;
            String pid = spec != null ? spec.profileId() : null;
            String st = spec != null && spec.state() != null ? spec.state().wire() : null;
            return new SuspensionReceipt(
                    p,
                    pid,
                    pid,
                    spec != null ? spec.loginGeneration() : null,
                    spec != null ? spec.stateRevision() : null,
                    st,
                    spec != null ? spec.attempt() : null,
                    ackStatus,
                    confirmed);
        }
    }

    private record ProfileKey(PlanProvider provider, String profileId) {
    }

    private record AuthWatermark(long loginGeneration, long stateRevision, PlanState state) {
    }

    public record UsageLimitStatus(boolean limited, Long resetAtEpochSeconds) {
        public static final UsageLimitStatus NONE = new UsageLimitStatus(false, null);
    }

    private final Object updateLock = new Object();
    private volatile Map<PlanProvider, ProgramInfo> programs = Map.of();
    private volatile boolean received;
    private final CopyOnWriteArrayList<Consumer<PlanProvider>> changeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<PlanProvider>> providerInvalidationListeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<PlanProvider, UsageLimitStatus> usageLimits = new ConcurrentHashMap<>();
    private final Map<PlanProvider, AtomicLong> providerVersions = initProviderVersions();
    private final ConcurrentHashMap<ProfileKey, AuthWatermark> authWatermarks = new ConcurrentHashMap<>();

    private static Map<PlanProvider, AtomicLong> initProviderVersions() {
        Map<PlanProvider, AtomicLong> map = new EnumMap<>(PlanProvider.class);
        for (PlanProvider p : PlanProvider.values()) {
            map.put(p, new AtomicLong(0L));
        }
        return map;
    }

    /**
     * Monotonic per-provider account/state version: increments on any real state/config change,
     * removal, sign-out, or explicit {@code restart}, and stays unchanged when {@code rechecked}
     * only clears a usage-limit record.
     */
    public long providerVersion(PlanProvider provider) {
        if (provider == null) return 0L;
        AtomicLong counter = providerVersions.get(provider);
        return counter == null ? 0L : counter.get();
    }

    public boolean received() {
        return received;
    }

    public Optional<ProgramInfo> find(PlanProvider provider) {
        if (provider == null) return Optional.empty();
        return Optional.ofNullable(programs.get(provider));
    }

    public Map<PlanProvider, ProgramInfo> snapshot() {
        return programs;
    }

    /**
     * Registers a listener invoked whenever a provider's reported program info changes or is removed.
     */
    public Runnable addChangeListener(Consumer<PlanProvider> listener) {
        Objects.requireNonNull(listener, "listener");
        changeListeners.add(listener);
        return () -> changeListeners.remove(listener);
    }

    /**
     * Registers an idempotent invalidation listener invoked BEFORE and AFTER publishing a real
     * provider state/account change (added, modified, removed, or explicitly in {@code restart}),
     * matching {@code OwnAiAccounts}'s revoke → publish → revoke ordering. Never invoked when only
     * a usage-limit record is cleared via {@code rechecked} without state change.
     */
    public Runnable addProviderInvalidationListener(Consumer<PlanProvider> listener) {
        Objects.requireNonNull(listener, "listener");
        providerInvalidationListeners.add(listener);
        return () -> providerInvalidationListeners.remove(listener);
    }

    /**
     * Replaces the entire plan program snapshot, notifying listeners only for providers whose
     * configuration changed (added, updated, or removed).
     */
    public void replaceAll(Map<PlanProvider, ProgramInfo> next) {
        replaceAll(next, Set.of(), Set.of());
    }

    /**
     * Replaces the entire plan program snapshot and notifies listeners ONLY for providers whose
     * reported {@link ProgramInfo} changed (added, updated, or removed) OR that are explicitly
     * listed in {@code restart} (e.g. re-login / account switch with identical path/state).
     */
    public void replaceAll(Map<PlanProvider, ProgramInfo> next, Set<PlanProvider> restart) {
        replaceAll(next, restart, Set.of());
    }

    /**
     * Replaces the entire plan program snapshot:
     * <ul>
     *   <li>Notifies change listeners (terminating subprocesses) and clears usage-limit state for
     *       every provider whose {@link ProgramInfo} changed OR that is listed in {@code restart}.</li>
     *   <li>Clears usage-limit state ONLY (without firing change listeners or terminating any
     *       running process/conversation) for every provider listed in {@code rechecked}.</li>
     *   <li>Leaves unchanged providers not in {@code restart} or {@code rechecked} completely untouched.</li>
     * </ul>
     */
    public void replaceAll(Map<PlanProvider, ProgramInfo> next,
                           Set<PlanProvider> restart,
                           Set<PlanProvider> rechecked) {
        replaceAllInternal(next, restart, rechecked, null);
    }

    /**
     * Replaces the plan snapshot while processing an explicit per-operation suspension ticket.
     * All state updates, monotonic watermarks, permit invalidations, and change listeners
     * (subprocess termination) complete BEFORE returning the structured {@link SuspensionReceipt}.
     */
    public SuspensionReceipt replaceAll(Map<PlanProvider, ProgramInfo> next,
                                        Set<PlanProvider> restart,
                                        Set<PlanProvider> rechecked,
                                        SuspensionSpec suspension) {
        return replaceAllInternal(next, restart, rechecked, suspension);
    }

    private SuspensionReceipt replaceAllInternal(Map<PlanProvider, ProgramInfo> next,
                                                 Set<PlanProvider> restart,
                                                 Set<PlanProvider> rechecked,
                                                 SuspensionSpec suspension) {
        Set<PlanProvider> affected = EnumSet.noneOf(PlanProvider.class);
        SuspensionReceipt receipt = null;
        synchronized (updateLock) {
            Map<PlanProvider, ProgramInfo> previous = this.programs;
            Map<PlanProvider, ProgramInfo> normalized = new EnumMap<>(PlanProvider.class);
            if (next != null) {
                for (Map.Entry<PlanProvider, ProgramInfo> entry : next.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        normalized.put(entry.getKey(), enforceWatermark(entry.getKey(), entry.getValue()));
                    }
                }
            }
            if (suspension != null) {
                receipt = evaluateSuspension(suspension, normalized, affected);
            }
            for (PlanProvider provider : PlanProvider.values()) {
                ProgramInfo before = previous.get(provider);
                ProgramInfo after = normalized.get(provider);
                boolean changed = !Objects.equals(before, after);
                boolean requestedRestart = restart != null && restart.contains(provider);
                boolean requestedRecheck = rechecked != null && rechecked.contains(provider);
                if (changed || requestedRestart) {
                    affected.add(provider);
                    usageLimits.remove(provider);
                } else if (requestedRecheck) {
                    usageLimits.remove(provider);
                }
            }
            // Revoke BEFORE publishing new plan state so an old permit can never be consumed after the
            // new state becomes visible, then publish, then revoke again to catch permits issued during
            // the transition. Providers with only usage-limit cleared via `rechecked` are NOT in affected.
            fireProviderInvalidation(affected);
            this.programs = normalized.isEmpty() ? Map.of() : Map.copyOf(normalized);
            this.received = true;
            for (PlanProvider provider : affected) {
                providerVersions.get(provider).incrementAndGet();
            }
            fireProviderInvalidation(affected);
        }
        for (PlanProvider provider : affected) {
            for (Consumer<PlanProvider> listener : changeListeners) {
                try {
                    listener.accept(provider);
                } catch (RuntimeException ignored) {
                    // Cleanup listeners must not block other provider cleanups
                }
            }
        }
        return receipt;
    }

    /**
     * Enforces monotonic {@code (loginGeneration, stateRevision)} progression per
     * {@code (provider, profileId)} so that an older generation or out-of-order stale {@code ok}
     * delivery can never reopen authorization after a pause, sign-out, or re-login.
     */
    private ProgramInfo enforceWatermark(PlanProvider provider, ProgramInfo incoming) {
        ProfileKey key = new ProfileKey(provider, incoming.effectiveProfileId());
        AuthWatermark seen = authWatermarks.get(key);
        if (!incoming.hasAuthWatermark()) {
            // Once a profile has been tracked with a watermark, an unstamped OK cannot bypass it.
            if (seen != null && incoming.state() == PlanState.OK) {
                return incoming.withState(PlanState.SIGNED_OUT);
            }
            return incoming;
        }
        long gen = incoming.loginGeneration();
        long rev = incoming.stateRevision();
        if (seen != null) {
            if (gen < seen.loginGeneration()) {
                return incoming.state() == PlanState.OK ? incoming.withState(PlanState.SIGNED_OUT) : incoming;
            }
            if (gen == seen.loginGeneration()) {
                if (rev < seen.stateRevision()) {
                    return incoming.state() == PlanState.OK ? incoming.withState(PlanState.SIGNED_OUT) : incoming;
                }
                if (rev == seen.stateRevision()) {
                    if (seen.state() != PlanState.OK && incoming.state() == PlanState.OK) {
                        return incoming.withState(PlanState.SIGNED_OUT);
                    }
                    if (incoming.state() != PlanState.OK) {
                        authWatermarks.put(key, new AuthWatermark(gen, rev, incoming.state()));
                    }
                    return incoming;
                }
            }
        }
        authWatermarks.put(key, new AuthWatermark(gen, rev, incoming.state()));
        return incoming;
    }

    private SuspensionReceipt evaluateSuspension(SuspensionSpec spec,
                                                 Map<PlanProvider, ProgramInfo> normalized,
                                                 Set<PlanProvider> affected) {
        if (spec.provider() == null
                || !PlanProfileAuthStore.isValidProfileId(spec.profileId())
                || spec.loginGeneration() == null || spec.loginGeneration() <= 0L
                || spec.stateRevision() == null || spec.stateRevision() <= 0L
                || spec.state() == null || spec.state() == PlanState.OK
                || spec.attempt() == null || spec.attempt().isBlank()) {
            return SuspensionReceipt.of(spec, "rejected", false);
        }
        ProfileKey key = new ProfileKey(spec.provider(), spec.profileId());
        AuthWatermark seen = authWatermarks.get(key);
        if (seen != null && (spec.loginGeneration() < seen.loginGeneration()
                || (spec.loginGeneration() == seen.loginGeneration()
                && spec.stateRevision() < seen.stateRevision()))) {
            return SuspensionReceipt.of(spec, "stale", false);
        }
        ProgramInfo active = normalized.get(spec.provider());
        if (active == null
                || active.state() != spec.state()
                || !spec.profileId().equals(active.effectiveProfileId())
                || !Objects.equals(active.loginGeneration(), spec.loginGeneration())
                || !Objects.equals(active.stateRevision(), spec.stateRevision())) {
            return SuspensionReceipt.of(spec, "rejected", false);
        }
        authWatermarks.put(key, new AuthWatermark(spec.loginGeneration(), spec.stateRevision(), spec.state()));
        affected.add(spec.provider());
        usageLimits.remove(spec.provider());
        return SuspensionReceipt.of(spec, "confirmed", true);
    }

    private void fireProviderInvalidation(Set<PlanProvider> affected) {
        if (affected.isEmpty() || providerInvalidationListeners.isEmpty()) return;
        for (PlanProvider provider : affected) {
            for (Consumer<PlanProvider> listener : providerInvalidationListeners) {
                try {
                    listener.accept(provider);
                } catch (RuntimeException ignored) {
                    // Invalidation listeners must not block state publication or other cleanups
                }
            }
        }
    }

    /** Records that {@code provider} hit its subscription usage limit (with optional unix-second reset). */
    public void recordUsageLimit(PlanProvider provider, Long resetAtEpochSeconds) {
        if (provider == null) return;
        Long validReset = (resetAtEpochSeconds != null && resetAtEpochSeconds > 0L)
                ? resetAtEpochSeconds : null;
        usageLimits.put(provider, new UsageLimitStatus(true, validReset));
    }

    /** Clears any recorded usage-limit state for {@code provider}. */
    public void clearUsageLimit(PlanProvider provider) {
        if (provider == null) return;
        usageLimits.remove(provider);
    }

    /** Returns the current usage-limit status for {@code provider}, auto-clearing expired resets. */
    public UsageLimitStatus usageLimitOf(PlanProvider provider) {
        return usageLimitOf(provider, Instant.now().getEpochSecond());
    }

    public UsageLimitStatus usageLimitOf(PlanProvider provider, long nowEpochSeconds) {
        if (provider == null) return UsageLimitStatus.NONE;
        UsageLimitStatus status = usageLimits.get(provider);
        if (status == null || !status.limited()) {
            return UsageLimitStatus.NONE;
        }
        Long reset = status.resetAtEpochSeconds();
        if (reset != null && reset <= nowEpochSeconds) {
            usageLimits.remove(provider, status);
            return UsageLimitStatus.NONE;
        }
        return status;
    }

    /**
     * Returns the ready {@link ProgramInfo} for {@code provider}, or throws {@link PlanErrorException}
     * with the exact reason code ({@code not_ready}, {@code not_installed}, {@code outdated},
     * {@code broken}, or {@code signed_out}).
     */
    public ProgramInfo requireReady(PlanProvider provider) {
        Objects.requireNonNull(provider, "provider");
        if (!received) {
            throw new PlanErrorException(provider, PlanErrorReason.NOT_READY);
        }
        ProgramInfo info = programs.get(provider);
        if (info == null) {
            throw new PlanErrorException(provider, PlanErrorReason.NOT_INSTALLED);
        }
        return switch (info.state()) {
            case OK -> {
                if (!info.isUsable()) {
                    throw new PlanErrorException(provider, PlanErrorReason.BROKEN);
                }
                Optional<PlanErrorReason> authProblem = PlanProfileAuthStore.verifyAuthorized(info);
                if (authProblem.isPresent()) {
                    throw new PlanErrorException(provider, authProblem.get());
                }
                yield info;
            }
            case NOT_INSTALLED -> throw new PlanErrorException(provider, PlanErrorReason.NOT_INSTALLED);
            case OUTDATED -> throw new PlanErrorException(provider, PlanErrorReason.OUTDATED);
            case BROKEN -> throw new PlanErrorException(provider, PlanErrorReason.BROKEN);
            case SIGNED_OUT -> throw new PlanErrorException(provider, PlanErrorReason.SIGNED_OUT);
        };
    }

    /**
     * Returns the selection-check reason code if the provider cannot be activated right now,
     * or empty when usable.
     */
    public Optional<PlanErrorReason> unusableReason(PlanProvider provider) {
        Objects.requireNonNull(provider, "provider");
        if (!received) return Optional.of(PlanErrorReason.NOT_READY);
        ProgramInfo info = programs.get(provider);
        if (info == null) return Optional.of(PlanErrorReason.NOT_INSTALLED);
        return switch (info.state()) {
            case OK -> !info.isUsable()
                    ? Optional.of(PlanErrorReason.BROKEN)
                    : PlanProfileAuthStore.verifyAuthorized(info);
            case NOT_INSTALLED -> Optional.of(PlanErrorReason.NOT_INSTALLED);
            case OUTDATED -> Optional.of(PlanErrorReason.OUTDATED);
            case BROKEN -> Optional.of(PlanErrorReason.BROKEN);
            case SIGNED_OUT -> Optional.of(PlanErrorReason.SIGNED_OUT);
        };
    }
}
