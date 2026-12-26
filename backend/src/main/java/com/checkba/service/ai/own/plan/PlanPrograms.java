// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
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
            PlanState state) {

        public ProgramInfo(List<String> command, String home, String version, PlanState state) {
            this(command, Map.of(), false, home, version, state);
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
                    + ", batch=" + batch + ", commandCount=" + command.size() + "]";
        }
    }

    private final Object updateLock = new Object();
    private volatile Map<PlanProvider, ProgramInfo> programs = Map.of();
    private volatile boolean received;
    private final CopyOnWriteArrayList<Consumer<PlanProvider>> changeListeners = new CopyOnWriteArrayList<>();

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
     * Replaces the entire plan program snapshot and notifies listeners for every provider included
     * in {@code next} (even when fields are identical, because re-login / account switching keeps
     * the same path/state and still requires terminating old processes) as well as any provider
     * removed since the previous snapshot.
     */
    public void replaceAll(Map<PlanProvider, ProgramInfo> next) {
        Set<PlanProvider> affected = EnumSet.noneOf(PlanProvider.class);
        synchronized (updateLock) {
            Map<PlanProvider, ProgramInfo> previous = this.programs;
            Map<PlanProvider, ProgramInfo> normalized = new EnumMap<>(PlanProvider.class);
            if (next != null) {
                for (Map.Entry<PlanProvider, ProgramInfo> entry : next.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        normalized.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            for (PlanProvider provider : PlanProvider.values()) {
                if (normalized.containsKey(provider) || previous.containsKey(provider)) {
                    affected.add(provider);
                }
            }
            this.programs = normalized.isEmpty() ? Map.of() : Map.copyOf(normalized);
            this.received = true;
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
            case OK -> info.isUsable() ? Optional.empty() : Optional.of(PlanErrorReason.BROKEN);
            case NOT_INSTALLED -> Optional.of(PlanErrorReason.NOT_INSTALLED);
            case OUTDATED -> Optional.of(PlanErrorReason.OUTDATED);
            case BROKEN -> Optional.of(PlanErrorReason.BROKEN);
            case SIGNED_OUT -> Optional.of(PlanErrorReason.SIGNED_OUT);
        };
    }
}
