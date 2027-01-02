// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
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

    private static final ObjectMapper WATERMARK_JSON = new ObjectMapper();
    private static final String WATERMARK_FILENAME = "own-ai-plan-watermarks.json";

    private final Object updateLock = new Object();
    private final Path watermarkFile;
    private final boolean strictAuthVerification;
    private volatile boolean watermarkCorrupted;
    private volatile Map<PlanProvider, ProgramInfo> programs = Map.of();
    private volatile boolean received;
    private final CopyOnWriteArrayList<Consumer<PlanProvider>> changeListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<PlanProvider>> providerInvalidationListeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<PlanProvider, UsageLimitStatus> usageLimits = new ConcurrentHashMap<>();
    private final Map<PlanProvider, AtomicLong> providerVersions = initProviderVersions();
    private final ConcurrentHashMap<ProfileKey, AuthWatermark> authWatermarks = new ConcurrentHashMap<>();

    /**
     * Production Spring constructor: persists monotonic {@code (loginGeneration, stateRevision)}
     * watermarks under {@code <awd.data-dir>/own-ai-plan-watermarks.json} and enforces strict
     * fail-closed persisted profile verification.
     */
    @Autowired
    public PlanPrograms(@Value("${awd.data-dir:}") String dataDir) {
        this(resolveWatermarkPath(dataDir), true);
    }

    /**
     * Explicit in-memory constructor for legacy unit tests that do not create persisted
     * {@code .profiles.json} files on disk.
     */
    public PlanPrograms() {
        this((Path) null, false);
    }

    /**
     * Package-private constructor for tests exercising persisted watermarks and strict fail-closed
     * auth verification against a temporary directory.
     */
    PlanPrograms(Path watermarkFile, boolean strictAuthVerification) {
        this.watermarkFile = watermarkFile;
        this.strictAuthVerification = strictAuthVerification;
        loadWatermarks();
    }

    static PlanPrograms inMemoryForTest() {
        return new PlanPrograms((Path) null, false);
    }

    private static Path resolveWatermarkPath(String dataDir) {
        if (dataDir == null || dataDir.isBlank()) return null;
        return Path.of(dataDir.trim(), WATERMARK_FILENAME);
    }

    private void loadWatermarks() {
        if (watermarkFile == null) return;
        if (!Files.exists(watermarkFile, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(watermarkFile) || !Files.isRegularFile(watermarkFile, LinkOption.NOFOLLOW_LINKS)) {
            watermarkCorrupted = true;
            return;
        }
        try {
            String raw = Files.readString(watermarkFile, StandardCharsets.UTF_8);
            JsonNode root = WATERMARK_JSON.readTree(raw);
            if (root == null || !root.isObject()) {
                watermarkCorrupted = true;
                return;
            }
            var fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String compositeKey = entry.getKey();
                int sep = compositeKey.indexOf('|');
                if (sep <= 0 || sep >= compositeKey.length() - 1) {
                    watermarkCorrupted = true;
                    return;
                }
                Optional<PlanProvider> providerOpt = PlanProvider.fromId(compositeKey.substring(0, sep));
                String profileId = compositeKey.substring(sep + 1);
                JsonNode node = entry.getValue();
                if (providerOpt.isEmpty() || !PlanProfileAuthStore.isValidProfileId(profileId)
                        || node == null || !node.isObject()
                        || !node.path("loginGeneration").isIntegralNumber()
                        || !node.path("stateRevision").isIntegralNumber()
                        || !node.path("state").isTextual()) {
                    watermarkCorrupted = true;
                    return;
                }
                long gen = node.get("loginGeneration").asLong();
                long rev = node.get("stateRevision").asLong();
                if (gen < 1L || rev < 0L) {
                    watermarkCorrupted = true;
                    return;
                }
                PlanState state = PlanState.fromWire(node.get("state").asText());
                authWatermarks.put(new ProfileKey(providerOpt.get(), profileId), new AuthWatermark(gen, rev, state));
            }
        } catch (Exception e) {
            watermarkCorrupted = true;
        }
    }

    private void persistWatermarksLocked() {
        if (watermarkFile == null) return;
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<ProfileKey, AuthWatermark> entry : authWatermarks.entrySet()) {
            String key = entry.getKey().provider().id() + "|" + entry.getKey().profileId();
            AuthWatermark w = entry.getValue();
            Map<String, Object> val = new LinkedHashMap<>();
            val.put("loginGeneration", w.loginGeneration());
            val.put("stateRevision", w.stateRevision());
            val.put("state", w.state().wire());
            out.put(key, val);
        }
        try {
            PlanProcessSupport.writePrivateFileAtomic(watermarkFile, WATERMARK_JSON.writeValueAsString(out));
        } catch (IOException ignored) {
            // Keep in-memory watermarks authoritative; persisted index/.pausing remains fail-closed.
        }
    }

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
        replaceAllInternal(next, restart, rechecked, null, Map.of());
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
        return replaceAllInternal(next, restart, rechecked, suspension, Map.of());
    }

    /**
     * Replaces the plan snapshot while also ingesting {@code otherProfiles} monotonic watermarks
     * and guarding an active selected profile against out-of-order deliveries from another profile.
     */
    public SuspensionReceipt replaceAll(Map<PlanProvider, ProgramInfo> next,
                                        Set<PlanProvider> restart,
                                        Set<PlanProvider> rechecked,
                                        SuspensionSpec suspension,
                                        Map<PlanProvider, List<ProgramInfo>> otherProfiles) {
        return replaceAllInternal(next, restart, rechecked, suspension,
                otherProfiles == null ? Map.of() : otherProfiles);
    }

    private SuspensionReceipt replaceAllInternal(Map<PlanProvider, ProgramInfo> next,
                                                 Set<PlanProvider> restart,
                                                 Set<PlanProvider> rechecked,
                                                 SuspensionSpec suspension,
                                                 Map<PlanProvider, List<ProgramInfo>> otherProfiles) {
        Set<PlanProvider> affected = EnumSet.noneOf(PlanProvider.class);
        SuspensionReceipt receipt = null;
        synchronized (updateLock) {
            boolean watermarkDirty = false;
            // 1. Ingest non-selected profile watermarks first so inactive profiles never lose revocations.
            if (otherProfiles != null && !otherProfiles.isEmpty()) {
                for (Map.Entry<PlanProvider, List<ProgramInfo>> entry : otherProfiles.entrySet()) {
                    PlanProvider provider = entry.getKey();
                    List<ProgramInfo> list = entry.getValue();
                    if (provider == null || list == null) continue;
                    for (ProgramInfo other : list) {
                        if (other != null && advanceWatermarkOnly(provider, other)) {
                            watermarkDirty = true;
                        }
                    }
                }
            }

            Map<PlanProvider, ProgramInfo> previous = this.programs;
            Map<PlanProvider, ProgramInfo> normalized = new EnumMap<>(PlanProvider.class);
            Set<PlanProvider> rejectedAsStale = EnumSet.noneOf(PlanProvider.class);

            if (next != null) {
                for (Map.Entry<PlanProvider, ProgramInfo> entry : next.entrySet()) {
                    PlanProvider provider = entry.getKey();
                    ProgramInfo incoming = entry.getValue();
                    if (provider == null || incoming == null) continue;
                    ProgramInfo prev = previous.get(provider);

                    // Guard active selected profile against out-of-order delivery from another profile (Profile A vs B).
                    if (prev != null && !prev.effectiveProfileId().equals(incoming.effectiveProfileId())) {
                        Optional<String> diskSelected = PlanProfileAuthStore.readSelectedProfileId(prev);
                        if (diskSelected.isPresent() && diskSelected.get().equals(prev.effectiveProfileId())) {
                            // Disk confirms prev is still the selected profile; record incoming's watermark
                            // under its own profileId and reject overwriting the active profile.
                            if (advanceWatermarkOnly(provider, incoming)) {
                                watermarkDirty = true;
                            }
                            normalized.put(provider, prev);
                            rejectedAsStale.add(provider);
                            continue;
                        }
                    }

                    WatermarkDecision decision = evaluateIncoming(provider, prev, incoming);
                    if (decision.watermarkChanged) {
                        watermarkDirty = true;
                    }
                    if (decision.rejectedStale) {
                        rejectedAsStale.add(provider);
                    }
                    normalized.put(provider, decision.resolved);
                }
            }
            if (suspension != null) {
                SuspensionEval eval = evaluateSuspension(suspension, normalized, affected);
                receipt = eval.receipt;
                if (eval.watermarkChanged) {
                    watermarkDirty = true;
                }
            }
            if (watermarkDirty) {
                persistWatermarksLocked();
            }
            for (PlanProvider provider : PlanProvider.values()) {
                ProgramInfo before = previous.get(provider);
                ProgramInfo after = normalized.get(provider);
                boolean changed = !Objects.equals(before, after);
                boolean requestedRestart = restart != null && restart.contains(provider)
                        && !rejectedAsStale.contains(provider);
                boolean requestedRecheck = rechecked != null && rechecked.contains(provider)
                        && !rejectedAsStale.contains(provider);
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

    private record WatermarkDecision(ProgramInfo resolved, boolean watermarkChanged, boolean rejectedStale) {
    }

    private record SuspensionEval(SuspensionReceipt receipt, boolean watermarkChanged) {
    }

    /**
     * Advances the monotonic watermark for {@code (provider, info.effectiveProfileId())} without
     * mutating {@code this.programs}. Used for {@code otherProfiles} and rejected non-selected profiles.
     */
    private boolean advanceWatermarkOnly(PlanProvider provider, ProgramInfo info) {
        ProfileKey key = new ProfileKey(provider, info.effectiveProfileId());
        AuthWatermark seen = authWatermarks.get(key);
        if (!info.hasAuthWatermark()) {
            if (info.state() != PlanState.OK) {
                if (seen != null) {
                    if (seen.state() != info.state()) {
                        authWatermarks.put(key, new AuthWatermark(seen.loginGeneration(), seen.stateRevision(), info.state()));
                        return true;
                    }
                } else if (info.loginGeneration() != null && info.loginGeneration() > 0L) {
                    authWatermarks.put(key, new AuthWatermark(info.loginGeneration(), 0L, info.state()));
                    return true;
                }
            }
            return false;
        }
        long gen = info.loginGeneration();
        long rev = info.stateRevision();
        if (seen != null) {
            if (gen < seen.loginGeneration()) return false;
            if (gen == seen.loginGeneration()) {
                if (rev < seen.stateRevision()) return false;
                if (rev == seen.stateRevision()) {
                    if (info.state() != PlanState.OK && seen.state() != info.state()) {
                        authWatermarks.put(key, new AuthWatermark(gen, rev, info.state()));
                        return true;
                    }
                    return false;
                }
            }
        }
        authWatermarks.put(key, new AuthWatermark(gen, rev, info.state()));
        return true;
    }

    private static boolean isAtCurrentWatermark(ProgramInfo prev, String profileId, AuthWatermark seen) {
        if (prev == null || seen == null) return false;
        if (!profileId.equals(prev.effectiveProfileId())) return false;
        if (!prev.hasAuthWatermark()) return false;
        return prev.loginGeneration() == seen.loginGeneration()
                && prev.stateRevision() == seen.stateRevision();
    }

    /**
     * Enforces monotonic {@code (loginGeneration, stateRevision)} progression per
     * {@code (provider, profileId)}:
     * <ul>
     *   <li>Out-of-order older generation/revision messages are strictly rejected without overwriting
     *       or killing an active session already at the latest watermark.</li>
     *   <li>Unstamped non-OK revocations (e.g. dual disk write failure) lock the watermark to non-OK
     *       so an in-flight older OK at the same generation/revision cannot reopen authorization.</li>
     *   <li>Unstamped OK messages cannot bypass a tracked watermark.</li>
     * </ul>
     */
    private WatermarkDecision evaluateIncoming(PlanProvider provider, ProgramInfo prev, ProgramInfo incoming) {
        String profileId = incoming.effectiveProfileId();
        ProfileKey key = new ProfileKey(provider, profileId);
        AuthWatermark seen = authWatermarks.get(key);
        if (!incoming.hasAuthWatermark()) {
            if (incoming.state() != PlanState.OK) {
                // Dual-write-failure unstamped revocation: lock/advance watermark to non-OK!
                boolean changed = false;
                if (seen != null) {
                    if (incoming.loginGeneration() != null && incoming.loginGeneration() < seen.loginGeneration()) {
                        // Older generation's unstamped revocation must not kill a newer active generation.
                        if (isAtCurrentWatermark(prev, profileId, seen)) {
                            return new WatermarkDecision(prev, false, true);
                        }
                        return new WatermarkDecision(incoming, false, true);
                    }
                    if (seen.state() != incoming.state()) {
                        authWatermarks.put(key, new AuthWatermark(seen.loginGeneration(), seen.stateRevision(), incoming.state()));
                        changed = true;
                    }
                } else if (incoming.loginGeneration() != null && incoming.loginGeneration() > 0L) {
                    authWatermarks.put(key, new AuthWatermark(incoming.loginGeneration(), 0L, incoming.state()));
                    changed = true;
                }
                return new WatermarkDecision(incoming, changed, false);
            }
            // Unstamped OK cannot bypass a tracked watermark.
            if (seen != null) {
                if (isAtCurrentWatermark(prev, profileId, seen)) {
                    return new WatermarkDecision(prev, false, true);
                }
                return new WatermarkDecision(incoming.withState(PlanState.SIGNED_OUT), false, true);
            }
            return new WatermarkDecision(incoming, false, false);
        }

        long gen = incoming.loginGeneration();
        long rev = incoming.stateRevision();
        if (seen != null) {
            boolean strictlyBehind = gen < seen.loginGeneration()
                    || (gen == seen.loginGeneration() && rev < seen.stateRevision());
            boolean conflictingSameRevOk = gen == seen.loginGeneration()
                    && rev == seen.stateRevision()
                    && seen.state() != PlanState.OK
                    && incoming.state() == PlanState.OK;
            if (strictlyBehind || conflictingSameRevOk) {
                if (isAtCurrentWatermark(prev, profileId, seen)) {
                    // Reject stale message cleanly: preserve the active current-watermark session!
                    return new WatermarkDecision(prev, false, true);
                }
                return new WatermarkDecision(
                        incoming.state() == PlanState.OK ? incoming.withState(PlanState.SIGNED_OUT) : incoming,
                        false,
                        true);
            }
            if (gen == seen.loginGeneration() && rev == seen.stateRevision()) {
                if (incoming.state() != PlanState.OK && seen.state() != incoming.state()) {
                    authWatermarks.put(key, new AuthWatermark(gen, rev, incoming.state()));
                    return new WatermarkDecision(incoming, true, false);
                }
                return new WatermarkDecision(incoming, false, false);
            }
        }
        authWatermarks.put(key, new AuthWatermark(gen, rev, incoming.state()));
        return new WatermarkDecision(incoming, true, false);
    }

    private SuspensionEval evaluateSuspension(SuspensionSpec spec,
                                              Map<PlanProvider, ProgramInfo> normalized,
                                              Set<PlanProvider> affected) {
        if (watermarkCorrupted
                || spec.provider() == null
                || !PlanProfileAuthStore.isValidProfileId(spec.profileId())
                || spec.loginGeneration() == null || spec.loginGeneration() <= 0L
                || spec.stateRevision() == null || spec.stateRevision() <= 0L
                || spec.state() == null || spec.state() == PlanState.OK
                || spec.attempt() == null || spec.attempt().isBlank()) {
            return new SuspensionEval(SuspensionReceipt.of(spec, "rejected", false), false);
        }
        ProfileKey key = new ProfileKey(spec.provider(), spec.profileId());
        AuthWatermark seen = authWatermarks.get(key);
        if (seen != null && (spec.loginGeneration() < seen.loginGeneration()
                || (spec.loginGeneration() == seen.loginGeneration()
                && spec.stateRevision() < seen.stateRevision()))) {
            return new SuspensionEval(SuspensionReceipt.of(spec, "stale", false), false);
        }
        ProgramInfo active = normalized.get(spec.provider());
        if (active == null
                || active.state() != spec.state()
                || !spec.profileId().equals(active.effectiveProfileId())
                || !Objects.equals(active.loginGeneration(), spec.loginGeneration())
                || !Objects.equals(active.stateRevision(), spec.stateRevision())) {
            return new SuspensionEval(SuspensionReceipt.of(spec, "rejected", false), false);
        }
        authWatermarks.put(key, new AuthWatermark(spec.loginGeneration(), spec.stateRevision(), spec.state()));
        affected.add(spec.provider());
        usageLimits.remove(spec.provider());
        return new SuspensionEval(SuspensionReceipt.of(spec, "confirmed", true), true);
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
                if (watermarkCorrupted) {
                    throw new PlanErrorException(provider, PlanErrorReason.SIGNED_OUT);
                }
                Optional<PlanErrorReason> authProblem = PlanProfileAuthStore.verifyAuthorized(info, strictAuthVerification);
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
            case OK -> {
                if (!info.isUsable()) yield Optional.of(PlanErrorReason.BROKEN);
                if (watermarkCorrupted) yield Optional.of(PlanErrorReason.SIGNED_OUT);
                yield PlanProfileAuthStore.verifyAuthorized(info, strictAuthVerification);
            }
            case NOT_INSTALLED -> Optional.of(PlanErrorReason.NOT_INSTALLED);
            case OUTDATED -> Optional.of(PlanErrorReason.OUTDATED);
            case BROKEN -> Optional.of(PlanErrorReason.BROKEN);
            case SIGNED_OUT -> Optional.of(PlanErrorReason.SIGNED_OUT);
        };
    }
}
