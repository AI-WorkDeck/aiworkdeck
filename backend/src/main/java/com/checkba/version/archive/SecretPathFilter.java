// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Security boundary for matter archive export &amp; verification:
 * <ul>
 *   <li>Strict relative path validation (blocks traversal {@code ..}, absolute paths, NUL bytes, Windows drive prefixes).</li>
 *   <li>Symlink escape guard (ensures real path remains inside the project root).</li>
 *   <li>Exclusion of internal metadata directories, private keys, credential files, and OS/Office lock files.</li>
 *   <li>Best-effort secret redaction (including standard PKCS#8, encrypted, and algorithm-prefixed PEM
 *       private keys) applied before UTF-16 surrogate-safe truncation.</li>
 * </ul>
 */
public final class SecretPathFilter {

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            ".git",
            ".awd",
            ".awd-backend",
            ".mobile-moves",
            "__macosx"
    );

    private static final Set<String> EXCLUDED_EXACT_NAMES = Set.of(
            ".env",
            ".npmrc",
            ".netrc",
            ".pypirc",
            ".htpasswd",
            ".ds_store",
            "thumbs.db",
            "id_rsa",
            "id_dsa",
            "id_ecdsa",
            "id_ed25519",
            "credentials.json",
            "secrets.json",
            "client_secret.json",
            "matter-archive-ed25519.pkcs8.pem"
    );

    private static final Set<String> EXCLUDED_SECRET_EXTENSIONS = Set.of(
            ".pem",
            ".key",
            ".p12",
            ".pfx",
            ".jks",
            ".keystore",
            ".kdbx",
            ".p8"
    );

    private static final Set<String> ALLOWED_ENV_EXAMPLES = Set.of(
            ".env.example",
            ".env.sample",
            ".env.template"
    );

    private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:.*");

    /**
     * Patterns for redacting accidental secrets/tokens in activity metadata or commit notes.
     * Matches:
     * <ul>
     *   <li>Complete PEM private-key blocks: standard PKCS#8 ({@code BEGIN PRIVATE KEY}),
     *       {@code BEGIN ENCRYPTED PRIVATE KEY}, and algorithm-prefixed ({@code RSA/EC/DSA/OPENSSH PRIVATE KEY}).</li>
     *   <li>Truncated/unterminated PEM private-key blocks starting with {@code BEGIN ... PRIVATE KEY}.</li>
     *   <li>Common API/account/bearer tokens and JSON secret fields.</li>
     * </ul>
     */
    private static final Pattern SECRET_TOKEN_PATTERN = Pattern.compile(
            "(?i)(?:-----BEGIN (?:[A-Z0-9 -]+ )?PRIVATE KEY-----[\\s\\S]*?-----END (?:[A-Z0-9 -]+ )?PRIVATE KEY-----"
                    + "|-----BEGIN (?:[A-Z0-9 -]+ )?PRIVATE KEY-----[\\s\\S]*"
                    + "|\\b(?:sk-[A-Za-z0-9_-]{16,}|awdk_[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{20,}|gho_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})"
                    + "|Bearer\\s+[A-Za-z0-9._~+/=-]{12,}"
                    + "|(\"(?:password|passwd|secret|apiKey|api_key|accessToken|access_token|refreshToken|refresh_token|privateKey|private_key|authorization|token)\"\\s*:\\s*\")([^\"]+)(\"))"
    );

    private SecretPathFilter() {}

    public enum ExclusionReason {
        NONE,
        INTERNAL_METADATA,
        SECRET_OR_CREDENTIAL,
        TEMP_OR_LOCK_FILE
    }

    /**
     * Normalizes a slash-separated relative archive path and rejects any unsafe traversal,
     * leading slash, control character, NUL byte, or drive prefix.
     *
     * @return safe normalized relative path, or {@code null} if invalid
     */
    public static String normalizeSafeRelativePath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (raw.indexOf('\0') >= 0) return null;
        String slash = raw.replace('\\', '/').trim();
        if (slash.startsWith("/") || WINDOWS_DRIVE_PREFIX.matcher(slash).matches()) {
            return null;
        }
        String[] parts = slash.split("/");
        StringBuilder out = new StringBuilder(slash.length());
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return null;
            }
            for (int i = 0; i < part.length(); i++) {
                if (part.charAt(i) < 0x20) {
                    return null;
                }
            }
            if (!out.isEmpty()) out.append('/');
            out.append(part);
        }
        return out.isEmpty() ? null : out.toString();
    }

    /** Classifies whether a normalized relative path must be excluded from matter archives. */
    public static ExclusionReason classifyExclusion(String safeRelPath) {
        if (safeRelPath == null || safeRelPath.isBlank()) {
            return ExclusionReason.INTERNAL_METADATA;
        }
        String[] segments = safeRelPath.split("/");
        for (int i = 0; i < segments.length; i++) {
            String seg = segments[i];
            String lower = seg.toLowerCase(Locale.ROOT);
            if (EXCLUDED_DIRS.contains(lower)) {
                return ExclusionReason.INTERNAL_METADATA;
            }
            if (i == segments.length - 1) {
                if (lower.startsWith("~$") || lower.startsWith(".~lock.") || ".ds_store".equals(lower) || "thumbs.db".equals(lower)) {
                    return ExclusionReason.TEMP_OR_LOCK_FILE;
                }
                if (EXCLUDED_EXACT_NAMES.contains(lower)) {
                    return ExclusionReason.SECRET_OR_CREDENTIAL;
                }
                if (lower.startsWith(".env.") && !ALLOWED_ENV_EXAMPLES.contains(lower)) {
                    return ExclusionReason.SECRET_OR_CREDENTIAL;
                }
                if (lower.startsWith("service-account") && lower.endsWith(".json")) {
                    return ExclusionReason.SECRET_OR_CREDENTIAL;
                }
                for (String ext : EXCLUDED_SECRET_EXTENSIONS) {
                    if (lower.endsWith(ext)) {
                        return ExclusionReason.SECRET_OR_CREDENTIAL;
                    }
                }
            }
        }
        return ExclusionReason.NONE;
    }

    /** Verifies a physical file is a regular non-escaping file within {@code projectRootReal}. */
    public static boolean isSafeFileInsideRoot(Path projectRootReal, Path candidate) {
        if (projectRootReal == null || candidate == null) return false;
        try {
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return false;
            if (Files.isSymbolicLink(candidate)) return false;
            if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) return false;
            Path real = candidate.toRealPath();
            return real.startsWith(projectRootReal);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Redacts secrets/tokens (including PKCS#8 and algorithm-prefixed PEM private keys) from
     * free-form metadata text BEFORE applying UTF-16 surrogate-safe truncation.
     */
    public static String redactText(String raw, int maxLen) {
        if (raw == null) return null;
        String replaced = SECRET_TOKEN_PATTERN.matcher(raw).replaceAll(mr -> {
            if (mr.group(1) != null && mr.group(3) != null) {
                return mr.group(1) + "[REDACTED]" + mr.group(3);
            }
            return "[REDACTED]";
        });
        String cleaned = replaced.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim();
        if (cleaned.length() > maxLen) {
            int cut = maxLen;
            if (cut > 0 && Character.isHighSurrogate(cleaned.charAt(cut - 1))) {
                cut--;
            }
            return cleaned.substring(0, cut) + "...";
        }
        return cleaned;
    }
}
