// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import com.checkba.storage.PendingOfficeDraftStore;
import com.checkba.storage.RetainedOriginalStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class OfficeSaveGuardTest {
    @TempDir Path root;
    private final PendingOfficeDraftStore.Context context = new PendingOfficeDraftStore.Context(3, "file-uid", "open-document");
    private Path fixture(String folder, String name) throws Exception {
        return Path.of(getClass().getResource("/office-loss-2891/" + folder + "/" + name).toURI());
    }
    private OfficeSaveGuard guard(long budget) { return new OfficeSaveGuard(new RetainedOriginalStore(root.resolve("recovery"), budget)); }

    @Test void ordinaryContractNeedsNoDecisionOrDraft() throws Exception {
        assertNull(guard(1_000_000).check(fixture("source", "contract.docx"), fixture("exported", "contract.docx"), "docx", context, 1, Set.of()));
        assertFalse(Files.exists(root.resolve("recovery")));
    }

    @Test void aLossLeavesTheSourceUntouchedAndDurablyKeepsTheExactCandidate() throws Exception {
        Path source = fixture("source", "smartart-minimal.docx"), candidate = fixture("exported", "smartart-minimal.docx");
        byte[] original = Files.readAllBytes(source);
        var pending = guard(1_000_000).check(source, candidate, "docx", context, 1, Set.of());
        assertNotNull(pending);
        assertEquals("smartArt", pending.findings().get(0).kind());
        var store = new PendingOfficeDraftStore(new RetainedOriginalStore(root.resolve("recovery"), 1_000_000));
        try (var input = store.open(context, pending.id())) { assertArrayEquals(Files.readAllBytes(candidate), input.readAllBytes()); }
        assertArrayEquals(original, Files.readAllBytes(source));
    }

    @Test void onlyConsentForTheActualFindingAllowsPublication() throws Exception {
        Path source = fixture("source", "smartart-minimal.docx"), candidate = fixture("exported", "smartart-minimal.docx");
        var guard = guard(1_000_000);
        var pending = guard.check(source, candidate, "docx", context, 1, Set.of());
        assertNotNull(guard.check(source, candidate, "docx", context, 2, Set.of("0".repeat(64))));
        var accepted = pending.findings().stream().map(OfficePackageLoss.Finding::fingerprint).collect(java.util.stream.Collectors.toSet());
        assertNull(guard.check(source, candidate, "docx", context, 3, accepted));
    }

    @Test void consentCannotMoveToAnotherAccountFileOrOpenDocument() throws Exception {
        Path source = fixture("source", "smartart-minimal.docx"), candidate = fixture("exported", "smartart-minimal.docx");
        var guard = guard(1_000_000);
        var pending = guard.check(source, candidate, "docx", context, 1, Set.of());
        var accepted = pending.findings().stream().map(OfficePackageLoss.Finding::fingerprint).collect(java.util.stream.Collectors.toSet());
        for (var other : java.util.List.of(new PendingOfficeDraftStore.Context(4, "file-uid", "open-document"),
                new PendingOfficeDraftStore.Context(3, "other-file", "open-document"),
                new PendingOfficeDraftStore.Context(3, "file-uid", "other-document"))) {
            assertNotNull(guard.check(source, candidate, "docx", other, 2, accepted));
        }
    }

    @Test void aFullRecoveryStoreNeverAuthorizesAnOverwrite() throws Exception {
        Path source = fixture("source", "smartart-minimal.docx"), candidate = fixture("exported", "smartart-minimal.docx");
        byte[] original = Files.readAllBytes(source);
        assertThrows(java.io.IOException.class, () -> guard(1).check(source, candidate, "docx", context, 1, Set.of()));
        assertArrayEquals(original, Files.readAllBytes(source));
    }

    @Test void metadataSelectsInspectionIndependentlyOfAnOddFilename() throws Exception {
        for (String type : new String[]{"docx", "xlsx", "pptx"}) {
            Path source = Files.copy(fixture("source", "smartart-minimal.docx"), root.resolve(type + ".bak"));
            assertNotNull(guard(1_000_000).check(source, fixture("exported", "smartart-minimal.docx"), type,
                    new PendingOfficeDraftStore.Context(3, type, "session"), 1, Set.of()));
        }
    }

    @Test void aFailedInspectionNeverCertifiesTheExportAsLossless() throws Exception {
        Path candidate = Files.writeString(root.resolve("broken.docx"), "broken export");
        assertThrows(java.io.IOException.class, () -> guard(1_000_000).check(fixture("source", "contract.docx"), candidate,
                "docx", context, 1, Set.of()));
    }
}
