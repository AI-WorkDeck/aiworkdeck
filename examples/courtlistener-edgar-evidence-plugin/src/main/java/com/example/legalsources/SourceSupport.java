// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import com.checkba.plugin.api.HostAware;
import com.checkba.plugin.api.PluginHost;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.UnaryOperator;

/**
 * Shared plumbing for both providers: configuration lookup and the content hash.
 *
 * <p>Configuration order: plugin setting (entered by the user in the host's plugin form)
 * then environment variable then default. Nothing secret is ever hardcoded.
 */
abstract class SourceSupport implements HostAware {

    protected final Transport transport;
    private final UnaryOperator<String> env;
    private volatile PluginHost host;

    SourceSupport(Transport transport, UnaryOperator<String> env) {
        this.transport = transport;
        this.env = env;
    }

    @Override
    public void setHost(PluginHost host) {
        this.host = host;
    }

    /** Setting value, else environment variable, else {@code fallback}. */
    protected String config(String settingKey, String envName, String fallback) {
        PluginHost h = host;
        if (h != null) {
            try {
                String v = h.settings().get(settingKey);
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
            } catch (RuntimeException ignored) {
                // Settings unavailable on this host: fall through to the environment.
            }
        }
        String v = env.apply(envName);
        return v == null || v.isBlank() ? fallback : v.trim();
    }

    /**
     * sha256 over a canonical, field-ordered rendering of the source record. Same record, same
     * hash (idempotent replay); any change to a hashed field changes the hash (drift).
     */
    static String sha256(String canonical) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
