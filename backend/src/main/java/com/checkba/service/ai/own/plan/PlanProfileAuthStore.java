// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies a subscription plan's authorization state against the persisted profile index
 * ({@code <base>.profiles.json}) and pause intent marker
 * ({@code <base>.profiles.json.<profileId>.<loginGeneration>.pausing}) maintained by the desktop
 * shell.
 *
 * <p>Fail-closed by design: in strict (production) mode, any missing/unreadable/corrupted index,
 * missing watermark, surviving {@code .pausing} intent file, pending {@code awaitingPause} attempt,
 * non-{@code ok} state, or generation/revision/profile mismatch is rejected as
 * {@link PlanErrorReason#SIGNED_OUT}. Never treats unknown or unconfirmed state as valid.
 */
final class PlanProfileAuthStore {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SLOT_UUID = Pattern.compile(
            "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$");
    private static final Pattern SHA256_HEX = Pattern.compile("^[a-f0-9]{64}$");

    private PlanProfileAuthStore() {
    }

    /**
     * Strict (production) verification: never allows fail-open when watermark or index is absent.
     */
    static Optional<PlanErrorReason> verifyAuthorized(PlanPrograms.ProgramInfo info) {
        return verifyAuthorized(info, true);
    }

    /**
     * Verifies whether {@code info} is currently authorized according to the persisted profile
     * state on disk.
     *
     * @param strict {@code true} in production (strict fail-closed whenever watermark or index is
     *               missing); {@code false} only for explicit in-memory unit-test instances.
     * @return {@link Optional#empty()} when authorized, or {@link Optional#of(Object)} with
     *         {@link PlanErrorReason#SIGNED_OUT} when revoked, paused, mismatched, or unverifiable.
     */
    static Optional<PlanErrorReason> verifyAuthorized(PlanPrograms.ProgramInfo info, boolean strict) {
        if (info == null || info.state() != PlanPrograms.PlanState.OK) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        String profileId = info.effectiveProfileId();
        if (!isValidProfileId(profileId)) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        String base = deriveBasePath(info.home(), profileId);
        if (base == null || base.isBlank()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // Always check for surviving .pausing intent markers FIRST — even if the index or watermark
        // is absent (covers atomic index write failure / M3).
        if (hasPausingIntent(base, profileId, info.loginGeneration())) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        Path indexPath;
        try {
            indexPath = Path.of(base + ".profiles.json");
        } catch (RuntimeException e) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        boolean hasWatermark = info.hasAuthWatermark();
        boolean indexExists = Files.exists(indexPath, LinkOption.NOFOLLOW_LINKS);

        if (strict) {
            // Production path: strictly fail-closed. Missing watermark or missing index is never valid.
            if (!hasWatermark || !indexExists) {
                return Optional.of(PlanErrorReason.SIGNED_OUT);
            }
        } else {
            // Explicit in-memory unit tests without watermarks and without a persisted profile index.
            if (!hasWatermark && !indexExists) {
                return Optional.empty();
            }
            if (!hasWatermark) {
                return Optional.of(PlanErrorReason.SIGNED_OUT);
            }
        }

        long expectedGen = info.loginGeneration();
        long expectedRev = info.stateRevision();

        JsonNode root = readIndexRoot(indexPath);
        if (root == null) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // Selected profile must match the active ProgramInfo's profileId.
        JsonNode selectedNode = root.get("selected");
        if (selectedNode == null || !selectedNode.isTextual()
                || !profileId.equals(selectedNode.asText())) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // ids array must contain profileId.
        JsonNode idsNode = root.get("ids");
        if (idsNode == null || !idsNode.isArray() || !containsText(idsNode, profileId)) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // Salted identity digest must be present and well-formed (cleared once suspension is acked).
        JsonNode identitiesNode = root.get("identities");
        if (identitiesNode == null || !identitiesNode.isObject()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        JsonNode digestNode = identitiesNode.get(profileId);
        if (digestNode == null || !digestNode.isTextual()
                || !SHA256_HEX.matcher(digestNode.asText()).matches()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // Generation must match exactly.
        JsonNode generationsNode = root.get("generations");
        if (generationsNode == null || !generationsNode.isObject()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        JsonNode genNode = generationsNode.get(profileId);
        if (genNode == null || !genNode.isIntegralNumber() || genNode.asLong() != expectedGen) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        // Revision entry must be state="ok", have NO awaitingPause, and match expectedRev.
        JsonNode revisionsNode = root.get("revisions");
        if (revisionsNode == null || !revisionsNode.isObject()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        JsonNode revEntry = revisionsNode.get(profileId);
        if (revEntry == null || !revEntry.isObject()) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        if (revEntry.has("awaitingPause")) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        JsonNode stateNode = revEntry.get("state");
        JsonNode valueNode = revEntry.get("value");
        if (stateNode == null || !stateNode.isTextual() || !"ok".equals(stateNode.asText())) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }
        if (valueNode == null || !valueNode.isIntegralNumber() || valueNode.asLong() != expectedRev) {
            return Optional.of(PlanErrorReason.SIGNED_OUT);
        }

        return Optional.empty();
    }

    /**
     * Reads the currently selected profile ID from the persisted {@code <base>.profiles.json}
     * corresponding to {@code info}, or {@link Optional#empty()} if unreadable/absent/invalid.
     */
    static Optional<String> readSelectedProfileId(PlanPrograms.ProgramInfo info) {
        if (info == null) return Optional.empty();
        String profileId = info.effectiveProfileId();
        if (!isValidProfileId(profileId)) return Optional.empty();
        String base = deriveBasePath(info.home(), profileId);
        if (base == null || base.isBlank()) return Optional.empty();
        Path indexPath;
        try {
            indexPath = Path.of(base + ".profiles.json");
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        JsonNode root = readIndexRoot(indexPath);
        if (root == null) return Optional.empty();
        JsonNode selectedNode = root.get("selected");
        if (selectedNode == null || !selectedNode.isTextual()) return Optional.empty();
        String selected = selectedNode.asText();
        return isValidProfileId(selected) ? Optional.of(selected) : Optional.empty();
    }

    private static JsonNode readIndexRoot(Path indexPath) {
        if (!Files.exists(indexPath, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(indexPath)
                || !Files.isRegularFile(indexPath, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            String raw = Files.readString(indexPath, StandardCharsets.UTF_8);
            JsonNode root = JSON.readTree(raw);
            return (root != null && root.isObject()) ? root : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasPausingIntent(String base, String profileId, Long expectedGen) {
        if (expectedGen != null && expectedGen > 0L) {
            try {
                Path exact = Path.of(base + ".profiles.json." + profileId + "." + expectedGen + ".pausing");
                if (Files.exists(exact, LinkOption.NOFOLLOW_LINKS)) {
                    return true;
                }
            } catch (RuntimeException e) {
                return true;
            }
        }
        try {
            Path indexPath = Path.of(base + ".profiles.json");
            Path parent = indexPath.getParent();
            if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            String prefix = indexPath.getFileName().toString() + "." + profileId + ".";
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent, prefix + "*.pausing")) {
                for (Path ignored : stream) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            // Cannot inspect directory safely -> fail closed.
            return true;
        }
    }

    static boolean isValidProfileId(String profileId) {
        return "default".equals(profileId)
                || (profileId != null && SLOT_UUID.matcher(profileId).matches());
    }

    static String deriveBasePath(String home, String profileId) {
        if (home == null || home.isBlank()) return null;
        String normalized = home.trim();
        while (normalized.length() > 1 && (normalized.endsWith("/") || normalized.endsWith("\\"))) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if ("default".equals(profileId)) {
            return normalized;
        }
        String suffix = "-" + profileId;
        if (!normalized.endsWith(suffix) || normalized.length() <= suffix.length()) {
            return null;
        }
        return normalized.substring(0, normalized.length() - suffix.length());
    }

    private static boolean containsText(JsonNode array, String target) {
        for (JsonNode item : array) {
            if (item != null && item.isTextual() && target.equals(item.asText())) {
                return true;
            }
        }
        return false;
    }
}
