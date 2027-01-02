// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Thread-scoped own-AI account binding for a single conversation or HTTP request.
 *
 * <p>When absent ({@code null}), {@link OwnAiSelection#rawActive()} falls back to the global
 * desktop setting ({@code ai.own.active}). When set, it overrides the global setting for the
 * current thread and any child tasks wrapped via {@link #wrap(Runnable)} /
 * {@link com.checkba.service.ai.PlatformAiUserScope#wrap(Runnable)}:
 * <ul>
 *   <li>{@link Binding#OFFICIAL} forces Official AI even if the global default is an own account.</li>
 *   <li>{@link Binding#ofProvider(String)} forces that specific own-AI provider (including
 *       unrecognized or currently unusable IDs, preserving fail-closed semantics).</li>
 * </ul>
 */
public final class OwnAiConversationScope {

    public static final String OFFICIAL_MARKER = "official";

    public static final class Binding {
        public static final Binding OFFICIAL = new Binding(null);

        private final String providerId;

        private Binding(String providerId) {
            this.providerId = providerId;
        }

        public static Binding ofProvider(String providerId) {
            String trimmed = providerId == null ? "" : providerId.trim();
            if (trimmed.isEmpty() || OFFICIAL_MARKER.equalsIgnoreCase(trimmed)) {
                return OFFICIAL;
            }
            return new Binding(trimmed);
        }

        /** Parses a persisted or request-supplied value; blank/null returns {@code null} (inherit global). */
        public static Binding fromStored(String raw) {
            if (raw == null) return null;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) return null;
            return ofProvider(trimmed);
        }

        public boolean isOfficial() {
            return providerId == null;
        }

        /** Non-empty provider ID when bound to own AI, or empty string when bound to Official AI. */
        public String providerId() {
            return providerId == null ? "" : providerId;
        }

        /** Stored representation: {@code "official"} or the provider ID. */
        public String storedValue() {
            return providerId == null ? OFFICIAL_MARKER : providerId;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Binding other && Objects.equals(providerId, other.providerId);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(providerId);
        }

        @Override
        public String toString() {
            return "OwnAiBinding[" + storedValue() + "]";
        }
    }

    private static final ThreadLocal<Binding> CURRENT = new ThreadLocal<>();

    private OwnAiConversationScope() {}

    public static Binding current() {
        return CURRENT.get();
    }

    /** Runs {@code body} with {@code binding} active; {@code null} clears any outer override to inherit global. */
    public static void run(Binding binding, Runnable body) {
        Binding previous = CURRENT.get();
        set(binding);
        try {
            body.run();
        } finally {
            set(previous);
        }
    }

    public static <T> T call(Binding binding, Supplier<T> body) {
        Binding previous = CURRENT.get();
        set(binding);
        try {
            return body.get();
        } finally {
            set(previous);
        }
    }

    /** Captures the current binding for cross-thread execution. */
    public static Runnable wrap(Runnable task) {
        Binding captured = CURRENT.get();
        return () -> run(captured, task);
    }

    public static <T> Callable<T> wrap(Callable<T> task) {
        Binding captured = CURRENT.get();
        return () -> {
            Binding previous = CURRENT.get();
            set(captured);
            try {
                return task.call();
            } finally {
                set(previous);
            }
        };
    }

    private static void set(Binding binding) {
        if (binding == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(binding);
        }
    }
}
