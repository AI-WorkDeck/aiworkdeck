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
        var guard = guard(1);
        var choice = guard.check(source, candidate, "docx", context, 1, Set.of());
        assertFalse(choice.retained());
        assertTrue(choice.findings().stream().anyMatch(f -> f.kind().equals("originalStoreFull")));
        assertNotNull(guard.check(source, candidate, "docx", context, 2, Set.of(OfficeSaveGuard.consent(context, "originalStoreFull"))));
        assertNull(guard.check(source, candidate, "docx", context, 3,
                choice.findings().stream().map(OfficePackageLoss.Finding::fingerprint).collect(java.util.stream.Collectors.toSet())));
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
        var guard = guard(1_000_000);
        var choice = guard.check(fixture("source", "contract.docx"), candidate, "docx", context, 1, Set.of());
        assertTrue(choice.retained());
        assertEquals("inspectionFailed", choice.findings().get(0).kind());
        assertNull(guard.check(fixture("source", "contract.docx"), candidate, "docx", context, 2,
                Set.of(choice.findings().get(0).fingerprint())));
    }
    @Test void modelObservedEditsExcludeOnlyTheirCountAndDoNotHideAdditionalExportLoss() throws Exception {
        Path source = Files.copy(fixture("source", "contract.docx"), root.resolve("tracked.docx"));
        try (var zip = java.nio.file.FileSystems.newFileSystem(source)) {
            Path main = zip.getPath("word/document.xml");
            Files.writeString(main, Files.readString(main).replace("</w:body>",
                    "<w:p><w:ins w:id=\"90\" w:author=\"Synthetic\"><w:r><w:t>First</w:t></w:r></w:ins></w:p>"
                    + "<w:p><w:ins w:id=\"91\" w:author=\"Synthetic\"><w:r><w:t>Second</w:t></w:r></w:ins></w:p></w:body>"));
        }
        var guard = guard(1_000_000); Path candidate = fixture("exported", "contract.docx");
        var unknown = guard.check(source, candidate, "docx", context, 1, Set.of(), false, java.util.Map.of());
        assertEquals(2, unknown.findings().get(0).count());
        var oneActualEdit = guard.check(source, candidate, "docx", context, 2, Set.of(), false, java.util.Map.of("revisions", 1));
        assertEquals(1, oneActualEdit.findings().get(0).count());
        assertEquals(unknown.findings().get(0).fingerprint(), oneActualEdit.findings().get(0).fingerprint());
        assertNull(guard.check(source, candidate, "docx", context, 3, Set.of(), false, java.util.Map.of("revisions", 2)));
        assertNull(guard.check(source, candidate, "docx", context, 4, Set.of(oneActualEdit.findings().get(0).fingerprint())));
    }

    @Test void marksTheEditorCouldNotPutBackNeedADecisionEvenWhenTheCountsAgree() throws Exception {
        Path source = fixture("source", "contract.docx"), candidate = fixture("exported", "contract.docx");
        var guard = guard(1_000_000);
        assertNull(guard.check(source, candidate, "docx", context, 1, Set.of(), false, java.util.Map.of("revisions", 1)));
        var told = guard.check(source, candidate, "docx", context, 2, Set.of(), false, java.util.Map.of("revisions", 3, "unplacedRevisions", 2));
        assertEquals(java.util.List.of(OfficeSaveGuard.finding(context, "revisions", 2)), told.findings());
        assertTrue(told.retained());
        assertNull(guard.check(source, candidate, "docx", context, 3, Set.of(told.findings().get(0).fingerprint()), false, java.util.Map.of("unplacedRevisions", 2)));
    }

    @Test void oversizedBodyStillHasAnExplicitProtectedSaveChoice() throws Exception {
        Path source = Files.copy(fixture("source", "contract.docx"), root.resolve("large.docx"));
        try (var zip = java.nio.file.FileSystems.newFileSystem(source)) {
            Files.writeString(zip.getPath("word/document.xml"), "<body>" + "a".repeat(64 * 1024 * 1024) + "</body>");
        }
        var guard = guard(1_000_000); var candidate = fixture("exported", "contract.docx");
        var choice = guard.check(source, candidate, "docx", context, 1, Set.of(), true, java.util.Map.of());
        assertTrue(choice.retained()); assertEquals("inspectionFailed", choice.findings().get(0).kind());
        try (var kept = new RetainedOriginalStore(root.resolve("recovery"), 1_000_000).open(context.fileUid())) {
            assertArrayEquals(Files.readAllBytes(source), kept.readAllBytes());
        }
        assertNull(guard.check(source, candidate, "docx", context, 2, Set.of(choice.findings().get(0).fingerprint()), true, java.util.Map.of()));
    }

    @Test void intentTransportAcceptsOnlyBoundedKnownModelCounts() {
        assertEquals(java.util.Map.of("comments", 2), OfficeSaveGuard.parseIntent("{\"comments\":2}"));
        assertEquals(java.util.Map.of("unplacedRevisions", 1), OfficeSaveGuard.parseIntent("{\"unplacedRevisions\":1}"));
        for (String invalid : java.util.List.of("{\"comments\":-1}", "{\"revisions\":1.5}", "{\"images\":2}", "[]", "{"))
            assertThrows(IllegalArgumentException.class, () -> OfficeSaveGuard.parseIntent(invalid));
    }

    // ---- dev-board#3201: Word range marks on the path that trusts the editor (textBaseline=clean) ----

    /** A .docx whose body holds these paragraphs (raw w: XML). */
    private Path docx(String body) throws Exception {
        Path file = Files.createTempFile(root, "synthetic-", ".docx");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(file))) {
            for (String[] entry : new String[][]{
                    {"[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                            + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>"},
                    {"_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"main\" "
                            + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"/word/document.xml\"/></Relationships>"},
                    {"word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>" + body + "</w:body></w:document>"}}) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry[0]));
                zip.write(entry[1].getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return file;
    }

    private static String para(String text) { return "<w:p><w:r><w:t>" + text + "</w:t></w:r></w:p>"; }

    private static String ranged(String family, int id, String text) {
        return "<w:" + family + "Start w:id=\"" + id + "\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/>"
                + para(text) + "<w:" + family + "End w:id=\"" + id + "\"/>";
    }

    /** Two paragraphs moved as in LibreOffice's tdf150166 sample: each is in a move-from range and again in a move-to range. */
    private static final String MOVED = para("Contract") + ranged("customXmlMoveToRange", 1, "First moved") + ranged("customXmlMoveToRange", 2, "Second moved")
            + para("Middle") + ranged("customXmlMoveFromRange", 3, "First moved") + ranged("customXmlMoveFromRange", 4, "Second moved") + para("End");

    @Test void acceptingOrRejectingEveryMoveIsNotHeldBack() throws Exception {
        // ITEM2E: the engine counts the moves in its model (tdf150166: 3); accepting all keeps the moved-to paragraphs,
        // rejecting all the moved-from ones, without marks.
        var guard = guard(1_000_000);
        Path source = docx(MOVED);
        Path accepted = docx(para("Contract") + para("First moved") + para("Second moved") + para("Middle") + para("End"));
        Path rejected = docx(para("Contract") + para("Middle") + para("First moved") + para("Second moved") + para("End"));
        assertNull(guard.check(source, accepted, "docx", context, 1, Set.of(), false, java.util.Map.of("revisions", 3)));
        assertNull(guard.check(source, rejected, "docx", context, 2, Set.of(), false, java.util.Map.of("revisions", 3)));
        // The engine dropping every mark while the paragraphs stay is still asked about, even with some removals seen.
        Path dropped = docx(MOVED.replaceAll("<w:customXml[A-Za-z]+ [^>]*/>", ""));
        var asked = guard.check(source, dropped, "docx", context, 3, Set.of(), false, java.util.Map.of("revisions", 3));
        assertNotNull(asked);
        assertEquals("revisions", asked.findings().get(0).kind());
    }

    @Test void deletingAParagraphWithRangeMarksIsNotHeldBack() throws Exception {
        // ITEM2F: no revision was resolved in the model; the paragraph with the marks is gone.
        Path source = docx(para("Contract") + ranged("customXmlMoveFromRange", 1, "Moved clause") + para("End"));
        assertNull(guard(1_000_000).check(source, docx(para("Contract") + para("End")), "docx", context, 1, Set.of(), false, java.util.Map.of()));
    }

}
