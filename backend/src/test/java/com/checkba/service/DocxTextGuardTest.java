// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#2775: the text check that keeps a save off a .docx when the engine dropped or changed text the user
 * never touched. Real .docx packages written here; each case says what the file looks like before and after.
 */
class DocxTextGuardTest {
    @TempDir Path dir;
    private int files;

    private static final String W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
            + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
            + "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" "
            + "xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"";
    private static final String PICTURE = "<w:r><w:drawing><wp:inline><a:graphic><a:graphicData><pic:pic><pic:blipFill>"
            + "<a:blip r:embed=\"rId9\"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>";

    private static String p(String text) { return "<w:p><w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r></w:p>"; }

    /** A .docx whose body holds these paragraphs (raw w: XML), with one image part rId9 and one footnote part. */
    private Path docx(String body) throws IOException {
        return docx(body, "");
    }

    private Path docx(String body, String footnotes) throws IOException {
        Path out = dir.resolve("f" + (files++) + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + W + "><w:body>" + body + "</w:body></w:document>");
            put(zip, "word/_rels/document.xml.rels", "<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/image1.png\"/>"
                    + "</Relationships>");
            put(zip, "word/media/image1.png", "png");
            if (!footnotes.isEmpty()) put(zip, "word/footnotes.xml", "<?xml version=\"1.0\"?><w:footnotes " + W + ">" + footnotes + "</w:footnotes>");
        }
        return out;
    }

    private static void put(ZipOutputStream zip, String name, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private List<DocxTextGuard.Loss> compare(Path before, Path after, String edits) {
        return DocxTextGuard.compare(DocxTextGuard.read(before), DocxTextGuard.read(after), DocxTextGuard.SessionEdits.parse(edits), 3);
    }

    private List<DocxTextGuard.Loss> compare(String before, String after, String edits) throws IOException {
        return compare(docx(before), docx(after), edits);
    }

    @Test void sameWordsDifferentRunsAndSpacesAreEqual() throws IOException {
        String before = p("Clause one applies.") + p("Clause two applies.");
        String after = "<w:p><w:r><w:t>Clause </w:t></w:r><w:r><w:t>one  applies.</w:t></w:r></w:p>" + p("Clause two applies.");
        assertTrue(compare(before, after, "{}").isEmpty());
    }

    @Test void paragraphGoneIsALoss() throws IOException {
        var losses = compare(p("Clause one.") + p("Clause two must stay."), p("Clause one."), "{}");
        assertEquals(1, losses.size());
        assertEquals("body", losses.get(0).story());
        assertTrue(losses.get(0).before().contains("Clause two must stay."), losses.toString());
    }

    @Test void wordChangedNobodyTypedIsALoss() throws IOException {
        // sdt-company-multipara: "company" came back as "ccompany".
        assertFalse(compare(p("The company shall pay."), p("The ccompany shall pay."), "{}").isEmpty());
    }

    @Test void addedTextTheSessionTypedIsNotALoss() throws IOException {
        assertTrue(compare(p("Clause one."), p("Clause one.") + p("New clause."), "{\"touched\":[\"New clause.\"]}").isEmpty());
    }

    @Test void untrackedTextNobodyTypedIsALoss() throws IOException {
        // Deleted text that came back after the changes were accepted looks like this (tdf150166).
        assertFalse(compare(p("Clause one."), p("Clause one.") + p("Old deleted clause."), "{}").isEmpty());
    }

    @Test void aWordReplacedInsideAParagraphIsTheSessionsEdit() throws IOException {
        String before = p("The buyer pays 100 within ten days.") + p("Untouched.");
        String after = p("The buyer pays 250 within ten days.") + p("Untouched.");
        assertTrue(compare(before, after, "{\"touched\":[\"The buyer pays 250 within ten days.\"]}").isEmpty());
    }

    @Test void editsTheSessionReportsAreNotLosses() throws IOException {
        String before = p("Price is 100.") + p("Term is one year.") + p("Untouched clause.");
        String after = p("Price is 200.") + p("Untouched clause.");
        assertFalse(compare(before, after, "{}").isEmpty(), "without the session's edits these are changes");
        assertTrue(compare(before, after, "{\"touched\":[\"Price is 200.\"],\"removed\":[\"Term is one year.\"]}").isEmpty());
    }

    @Test void anEditNextToALossDoesNotExcuseIt() throws IOException {
        // tdf104823: a new paragraph typed between paragraphs 1 and 2 must not hide that paragraph 3 changed.
        String before = p("Title") + p("Value: INVALID") + p("Other: INVALID");
        String after = p("Title") + p("TYPED") + p("Value: True") + p("Other: True");
        var losses = compare(before, after, "{\"touched\":[\"TYPED\"]}");
        assertFalse(losses.isEmpty(), "only TYPED was the session's");
    }

    @Test void pageNumberFieldResultMayChange() throws IOException {
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>%s</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String before = "<w:p><w:r><w:t>Page </w:t></w:r>" + field.formatted("3") + "</w:p>";
        String after = "<w:p><w:r><w:t>Page </w:t></w:r>" + field.formatted("7") + "</w:p>";
        assertTrue(compare(before, after, "{}").isEmpty());
        // But the field itself may not go.
        assertFalse(compare(before, "<w:p><w:r><w:t>Page </w:t></w:r></w:p>", "{}").isEmpty());
    }

    @Test void referenceFieldResultIsText() throws IOException {
        // tdf146248: a REF result became "Error! Reference source not found." in a place nobody touched.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> REF _Ref1 \\h </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>%s</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String before = "<w:p><w:r><w:t>See </w:t></w:r>" + field.formatted("Clause 4.2") + "</w:p>";
        String after = "<w:p><w:r><w:t>See </w:t></w:r>" + field.formatted("Error! Reference source not found.") + "</w:p>";
        assertFalse(compare(before, after, "{}").isEmpty());
        // The user clicked "update fields": what the fields show may change.
        assertTrue(compare(before, after, "{\"fieldsUpdated\":true}").isEmpty());
    }

    @Test void textPutIntoATrackedDeletionNobodyMadeIsALoss() throws IOException {
        String before = p("Keep this sentence.");
        String after = "<w:p><w:del w:id=\"1\" w:author=\"A\"><w:r><w:delText>Keep this sentence.</w:delText></w:r></w:del></w:p>";
        // The words are still in the file, but accepting the changes would remove them.
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void acceptedOrRejectedChangesOnlyNeedTheWordsKept() throws IOException {
        // After accept/reject the text outside tracked changes is meant to change; words may still not vanish.
        String before = p("Start.") + "<w:p><w:ins w:id=\"2\" w:author=\"A\"><w:r><w:t>Added.</w:t></w:r></w:ins></w:p>";
        String accepted = p("Start.") + p("Added.");
        assertFalse(compare(before, accepted, "{}").isEmpty());
        assertTrue(compare(before, accepted, "{\"revisionsResolved\":true}").isEmpty());
        assertFalse(compare(before, p("Added."), "{\"revisionsResolved\":true}").isEmpty(), "Start. is gone");
    }

    @Test void deletedTextThatCameBackIsALoss() throws IOException {
        // C4 (redline-para-join, tdf150443): a tracked deletion came back as ordinary text.
        String before = p("Start.") + "<w:p><w:del w:id=\"1\" w:author=\"A\"><w:r><w:delText>Removed words.</w:delText></w:r></w:del></w:p>";
        String after = p("Start.") + p("Removed words.");
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void trackedChangesKeptAsTheyWereAreEqual() throws IOException {
        String tracked = p("Start.") + "<w:p><w:ins w:id=\"2\" w:author=\"A\"><w:r><w:t>Added.</w:t></w:r></w:ins>"
                + "<w:del w:id=\"1\" w:author=\"A\"><w:r><w:delText>Removed.</w:delText></w:r></w:del></w:p>";
        assertTrue(compare(tracked, tracked, "{}").isEmpty());
    }

    @Test void pictureGoneIsALoss() throws IOException {
        String before = p("Figure 1") + "<w:p>" + PICTURE + "</w:p>";
        assertFalse(compare(before, p("Figure 1"), "{}").isEmpty(), "same words, one picture fewer");
        assertTrue(compare(before, before, "{}").isEmpty());
    }

    @Test void pictureMovedIntoATrackedDeletionIsALoss() throws IOException {
        // The picture is still in the file, but accepting the changes would remove it.
        String before = p("Figure 1") + "<w:p>" + PICTURE + "</w:p>";
        String after = p("Figure 1") + "<w:p><w:del w:id=\"3\" w:author=\"A\">" + PICTURE + "</w:del></w:p>";
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void pictureWithoutDataIsNotCounted() throws IOException {
        // An empty frame whose image part is missing: the engine drops it, nothing the user could miss.
        String broken = PICTURE.replace("rId9", "rId404");
        assertTrue(compare(p("Figure") + "<w:p>" + broken + "</w:p>", p("Figure"), "{}").isEmpty());
    }

    @Test void footnoteTextIsCompared() throws IOException {
        String body = "<w:p><w:r><w:t>Claim</w:t></w:r><w:r><w:footnoteReference w:id=\"2\"/></w:r></w:p>";
        Path before = docx(body, "<w:footnote w:id=\"2\">" + p("Source: annual report 2025.") + "</w:footnote>");
        Path after = docx(body, "<w:footnote w:id=\"2\">" + p("Source:") + "</w:footnote>");
        var losses = compare(before, after, "{}");
        assertEquals(1, losses.size());
        assertEquals("footnotes", losses.get(0).story());
    }

    @Test void deletedCommentReportedByTheSessionIsNotALoss() throws IOException {
        Path before = docx(p("Body."), "");
        assertTrue(compare(before, docx(p("Body.")), "{\"removed\":[\"x\"]}").isEmpty());
    }

    @Test void unreadableFilesStayOutOfTheWay() throws IOException {
        assertNull(DocxTextGuard.read(dir.resolve("missing.docx")));
        assertTrue(DocxTextGuard.compare(null, DocxTextGuard.read(docx(p("a"))), null, 3).isEmpty());
        Path notDocx = dir.resolve("x.docx");
        Files.writeString(notDocx, "not a zip");
        assertTrue(compare(notDocx, docx(p("a")), "{}").isEmpty(), "an original Word cannot open is not guarded");
    }

    // ---- A file that cannot be read gets no verdict here: the editor's XML check (#2732) refuses it before upload ----
    // Structures of content-control-around-note and tdf169413_asciiTheme, built by hand.

    @Test void footnoteWithAnUnclosedContentControlGetsNoVerdict() throws IOException {
        String body = p("See note.") + "<w:p><w:r><w:footnoteReference w:id=\"1\"/></w:r></w:p>";
        String good = "<w:footnote w:id=\"1\"><w:sdt><w:sdtPr><w:docPartObj/></w:sdtPr><w:sdtContent>" + p("Note text.")
                + "</w:sdtContent></w:sdt></w:footnote>";
        String broken = "<w:footnote w:id=\"1\"><w:sdt><w:sdtPr><w:docPartObj/></w:sdtPr><w:sdtContent>" + p("Note text.")
                + "</w:footnote>";
        assertTrue(compare(docx(body, good), docx(body, good), "{}").isEmpty());
        assertTrue(compare(docx(body, good), docx(body, broken), "{}").isEmpty());
    }

    @Test void duplicateAttributeInTheBodyGetsNoVerdict() throws IOException {
        String good = "<w:p><w:r><w:rPr><w:rFonts w:asciiTheme=\"minorHAnsi\"/></w:rPr><w:t>Figure 1</w:t></w:r></w:p>";
        String broken = "<w:p><w:r><w:rPr><w:rFonts w:asciiTheme=\"minorHAnsi\" w:asciiTheme=\"minorHAnsi\"/></w:rPr><w:t>Figure 1</w:t></w:r></w:p>";
        assertTrue(compare(good, broken, "{}").isEmpty());
    }

    @Test void brokenPartWordDoesNotNeedIsStillCompared() throws IOException {
        // tdf151912: the engine writes an empty customXml/item1.xml; Word opens the document.
        Path after = docx(p("Clause."));
        Path withItem = dir.resolve("item.docx");
        try (var in = new java.util.zip.ZipFile(after.toFile()); ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(withItem))) {
            for (var e = in.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                zip.putNextEntry(new ZipEntry(entry.getName()));
                try (var data = in.getInputStream(entry)) { data.transferTo(zip); }
                zip.closeEntry();
            }
            put(zip, "customXml/item1.xml", "");
        }
        assertTrue(compare(docx(p("Clause.")), withItem, "{}").isEmpty());
        assertEquals(1, compare(docx(p("Clause.") + p("Payment is due in thirty days.")), withItem, "{}").size(),
                "a carried part that does not parse must not switch the text check off");
    }

    @Test void damagedZipGetsNoVerdict() throws IOException {
        Path damaged = dir.resolve("damaged.docx");
        Files.writeString(damaged, "PK not really a zip");
        assertTrue(compare(docx(p("Clause.")), damaged, "{}").isEmpty());
    }

    @Test void badSessionJsonMeansNoEdits() {
        assertEquals(DocxTextGuard.SessionEdits.NONE, DocxTextGuard.SessionEdits.parse("{not json"));
        assertEquals(DocxTextGuard.SessionEdits.NONE, DocxTextGuard.SessionEdits.parse(null));
    }
}
