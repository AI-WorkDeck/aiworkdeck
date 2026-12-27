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
    private final PendingOfficeDraftStore drafts;

    public OfficeSaveGuard(RetainedOriginalStore originals) { drafts = new PendingOfficeDraftStore(originals); }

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

    public static final class InspectionFailure extends DecisionRequired {
        InspectionFailure(PendingOfficeDraftStore.Draft draft, IOException cause) {
            super("OFFICE_INSPECTION_FAILED", draft, cause);
        }
    }

    /** Null means this check permits publication; a draft means wait for the user's decision. */
    public PendingOfficeDraftStore.Draft check(Path source, Path candidate, String fileType,
            PendingOfficeDraftStore.Context context, long revision, Set<String> accepted) throws IOException {
        return check(source, candidate, fileType, context, revision, accepted, false);
    }

    public PendingOfficeDraftStore.Draft check(Path source, Path candidate, String fileType,
            PendingOfficeDraftStore.Context context, long revision, Set<String> accepted, boolean inputPending) throws IOException {
        if (!supports(fileType) || !Files.exists(source)) return null;
        if (inputPending) {
            // Keep already-committed model edits too, but do not normalize/replace the source
            // while the user is still typing into an uncommitted cell/text box.
            var draft = drafts.write(context, candidate, digest(source), List.of(), revision);
            throw new DecisionRequired("OFFICE_INPUT_PENDING", draft, null);
        }
        if (Files.size(source) == 0) return null;
        List<OfficePackageLoss.Finding> findings;
        try { findings = OfficePackageLoss.compare(source, candidate); }
        catch (IOException failed) {
            // An unreadable/encrypted source is not evidence that nothing is lost. Keep the export,
            // stop publication and let the host offer recovery/copy without an overwrite shortcut.
            var draft = drafts.write(context, candidate, digest(source), List.of(), revision);
            throw new InspectionFailure(draft, failed);
        }
        var scoped = new java.util.ArrayList<OfficePackageLoss.Finding>();
        for (var finding : findings) {
            byte[] identity = JSON.writeValueAsBytes(List.of(context.actorId(), context.fileUid(), context.documentSession(), finding.fingerprint()));
            try {
                String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
                scoped.add(new OfficePackageLoss.Finding(finding.kind(), finding.count(), fingerprint));
            } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
        findings = List.copyOf(scoped);
        if (findings.isEmpty() || findings.stream().allMatch(finding -> accepted.contains(finding.fingerprint()))) return null;
        return drafts.write(context, candidate, digest(source), findings, revision);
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
