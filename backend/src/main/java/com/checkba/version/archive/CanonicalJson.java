// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic canonical JSON serializer ({@code awd-canonical-json-v1}) and SHA-256 helper.
 *
 * <p>Guarantees byte-for-byte identical UTF-8 output across Java and Node.js
 * ({@code scripts/verify-matter-export.mjs}):
 * <ul>
 *   <li>Object keys are sorted lexicographically by UTF-16 code unit order ({@link String#compareTo},
 *       matching JavaScript {@code Array.prototype.sort()}).</li>
 *   <li>No extraneous whitespace outside string literals.</li>
 *   <li>Standard JSON string escaping ({@code \"}, {@code \\}, {@code \b}, {@code \f}, {@code \n},
 *       {@code \r}, {@code \t}, and lowercase hex Unicode escapes for control chars &lt; 0x20).</li>
 *   <li>Finite numeric values only; {@code NaN} and {@code Infinity} are rejected.</li>
 * </ul>
 */
public final class CanonicalJson {

    public static final String CANONICALIZATION_ID = "awd-canonical-json-v1";

    private static final HexFormat LOWER_HEX = HexFormat.of();

    private CanonicalJson() {}

    /** Serializes an arbitrary JSON-compatible value into canonical compact UTF-8 JSON text. */
    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(256);
        writeValue(value, sb);
        return sb.toString();
    }

    /** Serializes into canonical UTF-8 bytes. */
    public static byte[] toUtf8Bytes(Object value) {
        return stringify(value).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Computes the lowercase 64-hex SHA-256 digest of a manifest body, excluding the top-level
     * {@code digest} and {@code signature} fields so the manifest can carry its own digest
     * and signature deterministically.
     */
    public static String manifestDigest(Map<String, Object> manifest) {
        if (manifest == null) {
            throw new IllegalArgumentException("manifest must not be null");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : manifest.entrySet()) {
            String key = entry.getKey();
            if ("digest".equals(key) || "signature".equals(key)) {
                continue;
            }
            body.put(key, entry.getValue());
        }
        return sha256Hex(toUtf8Bytes(body));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String hex(byte[] digestBytes) {
        return LOWER_HEX.formatHex(digestBytes);
    }

    private static void writeValue(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof String s) {
            writeString(s, sb);
        } else if (value instanceof Number n) {
            writeNumber(n, sb);
        } else if (value instanceof Map<?, ?> map) {
            writeObject(map, sb);
        } else if (value instanceof List<?> list) {
            writeArray(list, sb);
        } else if (value instanceof Collection<?> col) {
            writeArray(col, sb);
        } else {
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass().getName());
        }
    }

    private static void writeObject(Map<?, ?> map, StringBuilder sb) {
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("JSON object keys must be strings");
            }
            sorted.put(key, entry.getValue());
        }
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            writeString(entry.getKey(), sb);
            sb.append(':');
            writeValue(entry.getValue(), sb);
        }
        sb.append('}');
    }

    private static void writeArray(Iterable<?> items, StringBuilder sb) {
        sb.append('[');
        boolean first = true;
        for (Object item : items) {
            if (!first) sb.append(',');
            first = false;
            writeValue(item, sb);
        }
        sb.append(']');
    }

    private static void writeNumber(Number n, StringBuilder sb) {
        if (n instanceof Byte || n instanceof Short || n instanceof Integer || n instanceof Long) {
            sb.append(n.longValue());
            return;
        }
        if (n instanceof BigDecimal bd) {
            sb.append(bd.stripTrailingZeros().toPlainString());
            return;
        }
        double d = n.doubleValue();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Non-finite number not allowed in canonical JSON: " + d);
        }
        if (d == 0.0) {
            sb.append('0');
            return;
        }
        if (d == Math.rint(d) && Math.abs(d) < 9_007_199_254_740_992.0) {
            sb.append(BigDecimal.valueOf(d).toBigIntegerExact());
            return;
        }
        sb.append(Double.toString(d));
    }

    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append('\\').append('u').append(String.format("%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
