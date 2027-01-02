// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import com.checkba.storage.PendingOfficeDraftStore;
import com.checkba.storage.RetainedOriginalStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Called inside the publication lock, with a complete export and freshly authorized source. */
public final class OfficeSaveGuard {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    /** Marks of tracked changes the editor itself says are missing from the export: changes made since can hide them from a count. */
    private static final String UNPLACED = "unplacedRevisions";
    private final PendingOfficeDraftStore drafts;
    private final RetainedOriginalStore originals;

    public OfficeSaveGuard(RetainedOriginalStore originals) { this.originals = originals; drafts = new PendingOfficeDraftStore(originals); }

    /** Bounded transport representation; missing consent always means no permission to lose content. */
    public static Set<String> parseConsent(String header) {
        if (header == null || header.isBlank()) return Set.of();
        if (header.length() > 8192) throw new IllegalArgumentException("INVALID_OFFICE_LOSS_CONSENT");
        var accepted = new java.util.HashSet<String>();
        for (String value : header.split(",", -1)) {
            if (!value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("INVALID_OFFICE_LOSS_CONSENT");
            accepted.add(value);
        }
        return Set.copyOf(accepted);
    }

    public static java.util.Map<String, Integer> parseIntent(String header) {
        if (header == null || header.isBlank()) return java.util.Map.of();
        try {
            if (header.length() > 256) throw new IllegalArgumentException();
            var value = JSON.readTree(header); var result = new java.util.HashMap<String, Integer>();
            if (!value.isObject()) throw new IllegalArgumentException();
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!Set.of("comments", "revisions", UNPLACED).contains(field.getKey()) || !field.getValue().isIntegralNumber()
                        || !field.getValue().canConvertToInt() || field.getValue().asInt() < 0 || field.getValue().asInt() > 1000000)
                    throw new IllegalArgumentException();
                result.put(field.getKey(), field.getValue().asInt());
            }
            return java.util.Map.copyOf(result);
        } catch (IOException | RuntimeException invalid) { throw new IllegalArgumentException("INVALID_OFFICE_EDIT_INTENT"); }
    }

    public static boolean supports(String fileType) {
        return fileType != null && Set.of("docx", "xlsx", "pptx").contains(fileType.toLowerCase(Locale.ROOT));
    }

    public static class DecisionRequired extends IOException {
        private final PendingOfficeDraftStore.Draft draft;
        public DecisionRequired(String reason, PendingOfficeDraftStore.Draft draft, IOException cause) {
            super(reason, cause); this.draft = draft;
        }
        public PendingOfficeDraftStore.Draft draft() { return draft; }
    }

    /** Null permits publication; every other result needs an explicit choice before replacement. */
    public PendingOfficeDraftStore.Draft check(Path source, Path candidate, String fileType,
            PendingOfficeDraftStore.Context context, long revision, Set<String> accepted) throws IOException {
        return check(source, candidate, fileType, context, revision, accepted, false, java.util.Map.of());
    }

    public PendingOfficeDraftStore.Draft check(Path source, Path candidate, String fileType,
            PendingOfficeDraftStore.Context context, long revision, Set<String> accepted,
            boolean retainOriginal, java.util.Map<String, Integer> intentionalRemovals) throws IOException {
        if (!Files.exists(source)) return null;
        var findings = new java.util.ArrayList<OfficePackageLoss.Finding>();
        if (retainOriginal && !accepted.contains(consent(context, "originalStoreFull"))
                && !accepted.contains(consent(context, "originalUnavailable"))
                && !accepted.contains(consent(context, "originalDamaged"))) {
            try { originals.retain(context.fileUid(), source); }
            catch (IOException failure) { findings.add(finding(context, storageKind(failure), 1)); }
        }
        if (supports(fileType) && Files.size(source) > 0) {
            try {
                int unplaced = intentionalRemovals.getOrDefault(UNPLACED, 0);
                for (var loss : OfficePackageLoss.compare(source, candidate)) {
                    // Only model-observed removals of comments/revisions may account for deliberate edits.
                    int removed = Set.of("comments", "revisions").contains(loss.kind())
                            ? Math.max(0, intentionalRemovals.getOrDefault(loss.kind(), 0)) : 0;
                    int missing = loss.count() - removed;
                    if ("revisions".equals(loss.kind())) { missing = Math.max(missing, unplaced); unplaced = 0; }
                    if (missing > 0) findings.add(finding(context, loss.kind(), missing));
                }
                if (unplaced > 0) findings.add(finding(context, "revisions", unplaced));
            } catch (IOException failed) {
                findings.add(finding(context, encrypted(source) && !encrypted(candidate) ? "passwordRemoved" : "inspectionFailed", 1));
            }
        }
        findings.removeIf(f -> accepted.contains(f.fingerprint()));
        if (findings.isEmpty()) return null;
        return keepDecision(source, candidate, context, revision, findings, accepted);
    }

    /** A full store cannot turn a protected rejection into a permanent prohibition on saving. */
    public PendingOfficeDraftStore.Draft keepDecision(Path source, Path candidate,
            PendingOfficeDraftStore.Context context, long revision, List<OfficePackageLoss.Finding> findings,
            Set<String> accepted) throws IOException {
        try { return drafts.write(context, candidate, digest(source), findings, revision); }
        catch (IOException failure) {
            if ("OFFICE_DRAFT_STALE".equals(failure.getMessage())) throw failure;
            var choices = new java.util.ArrayList<>(findings);
            var storage = finding(context, storageKind(failure), 1);
            if (!accepted.contains(storage.fingerprint()) && choices.stream().noneMatch(f -> f.kind().equals(storage.kind()))) choices.add(storage);
            // This is an export receipt, NOT a durable-draft receipt. The UI must say it is only in the editor.
            return new PendingOfficeDraftStore.Draft("unretained", context, revision, Files.size(candidate), digest(candidate),
                    digest(source), java.time.Instant.now().toString(), List.copyOf(choices), false);
        }
    }

    public static String storageKind(IOException failure) {
        return switch (String.valueOf(failure.getMessage())) {
            case "ORIGINAL_STORE_FULL" -> "originalStoreFull";
            case "ORIGINAL_STORE_DAMAGED" -> "originalDamaged";
            default -> "originalUnavailable";
        };
    }
    public static OfficePackageLoss.Finding finding(PendingOfficeDraftStore.Context context, String kind, int count) {
        return new OfficePackageLoss.Finding(kind, count, consent(context, kind));
    }
    public static String consent(PendingOfficeDraftStore.Context context, String kind) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    JSON.writeValueAsBytes(List.of(context.actorId(), context.fileUid(), context.documentSession(), kind))));
        } catch (IOException | NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static boolean encrypted(Path path) {
        try (var input = Files.newInputStream(path)) {
            if (!java.util.Arrays.equals(input.readNBytes(8), new byte[]{(byte)0xd0,(byte)0xcf,0x11,(byte)0xe0,(byte)0xa1,(byte)0xb1,0x1a,(byte)0xe1})) return false;
        } catch (IOException failure) { return false; }
        try (var compound = new org.apache.poi.poifs.filesystem.POIFSFileSystem(path.toFile(), true)) {
            return compound.getRoot().hasEntry("EncryptedPackage");
        } catch (IOException failure) { return false; }
    }

    private static String digest(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
