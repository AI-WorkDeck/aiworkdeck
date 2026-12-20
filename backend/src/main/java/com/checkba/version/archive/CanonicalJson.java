// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import java.math.BigDecimal;
import java.math.BigInteger;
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
 * ({@code scripts/verify-matter-export.mjs}) over a strictly enforced cross-language domain:
 * <ul>
 *   <li>Object keys are sorted lexicographically by UTF-16 code unit order ({@link String#compareTo},
 *       matching JavaScript {@code Array.prototype.sort()}).</li>
 *   <li>No extraneous whitespace outside string literals.</li>
 *   <li>Standard JSON string escaping ({@code \"}, {@code \\}, {@code \b}, {@code \f}, {@code \n},
 *       {@code \r}, {@code \t}, and lowercase hex Unicode escapes for control chars &lt; 0x20).</li>
 *   <li>Unpaired/lone UTF-16 surrogates are normalized to Unicode replacement character
 *       {@code U+FFFD} before UTF-8 encoding so Java and Node produce identical UTF-8 bytes
 *       ({@code EF BF BD}) even on malformed UTF-16 strings.</li>
 *   <li>Numbers are restricted to exact IEEE-754 safe integers in
 *       {@code [-9007199254740991, 9007199254740991]} ({@code ±(2^53 - 1)}). Fractional/floating-point
 *       values and integers outside JavaScript's lossless safe integer range are rejected so Java
 *       and Node can never disagree on numeric formatting or silently lose precision.</li>
 * </ul>
 */
public final class CanonicalJson {

    public static final String CANONICALIZATION_ID = "awd-canonical-json-v1";
    public static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    public static final long MIN_SAFE_INTEGER = -9_007_199_254_740_991L;

    private static final BigInteger MAX_SAFE_BIG = BigInteger.valueOf(MAX_SAFE_INTEGER);
    private static final BigInteger MIN_SAFE_BIG = BigInteger.valueOf(MIN_SAFE_INTEGER);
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
     * Replaces unpaired/lone UTF-16 surrogates with {@code U+FFFD} while preserving valid
     * surrogate pairs, matching {@link #writeString(String, StringBuilder)} and Node.js
     * {@code escapeJsonString}.
     */
    public static String normalizeUnicodeString(String s) {
        if (s == null || s.isEmpty()) return s;
        int len = s.length();
        boolean needsCopy = false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    i++;
                } else {
                    needsCopy = true;
                    break;
                }
            } else if (Character.isLowSurrogate(c)) {
                needsCopy = true;
                break;
            }
        }
        if (!needsCopy) return s;
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(++i));
                } else {
                    sb.append('\uFFFD');
                }
            } else if (Character.isLowSurrogate(c)) {
                sb.append('\uFFFD');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Returns a deep copy of a JSON-compatible map with every string key and string value
     * normalized via {@link #normalizeUnicodeString(String)} so Jackson UTF-8 serialization and
     * {@link #manifestDigest(Map)} operate on the exact same Unicode string domain.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeManifestMap(Map<String, Object> map) {
        return (Map<String, Object>) normalizeValue(map);
    }

    private static Object normalizeValue(Object value) {
        if (value == null) return null;
        if (value instanceof String s) return normalizeUnicodeString(s);
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>(m.size());
            for (Map.Entry<?, ?> entry : m.entrySet()) {
                String key = entry.getKey() == null ? "null" : normalizeUnicodeString(String.valueOf(entry.getKey()));
                out.put(key, normalizeValue(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                out.add(normalizeValue(item));
            }
            return out;
        }
        return value;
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
            long v = n.longValue();
            if (v < MIN_SAFE_INTEGER || v > MAX_SAFE_INTEGER) {
                throw new IllegalArgumentException(
                        "Integer outside IEEE-754 safe range in canonical JSON: " + v);
            }
            sb.append(v);
            return;
        }
        if (n instanceof BigInteger bi) {
            if (bi.compareTo(MIN_SAFE_BIG) < 0 || bi.compareTo(MAX_SAFE_BIG) > 0) {
                throw new IllegalArgumentException(
                        "BigInteger outside IEEE-754 safe range in canonical JSON: " + bi);
            }
            sb.append(bi);
            return;
        }
        if (n instanceof BigDecimal bd) {
            BigInteger exact;
            try {
                exact = bd.toBigIntegerExact();
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException(
                        "Non-integer decimal not allowed in awd-canonical-json-v1: " + bd, ex);
            }
            if (exact.compareTo(MIN_SAFE_BIG) < 0 || exact.compareTo(MAX_SAFE_BIG) > 0) {
                throw new IllegalArgumentException(
                        "Decimal integer outside IEEE-754 safe range in canonical JSON: " + exact);
            }
            sb.append(exact);
            return;
        }
        if (n instanceof Float || n instanceof Double) {
            throw new IllegalArgumentException(
                    "Floating-point number not allowed in awd-canonical-json-v1: " + n);
        }
        throw new IllegalArgumentException("Unsupported Number type in canonical JSON: " + n.getClass().getName());
    }

    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(++i));
                } else {
                    sb.append('\uFFFD');
                }
                continue;
            }
            if (Character.isLowSurrogate(c)) {
                sb.append('\uFFFD');
                continue;
            }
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
