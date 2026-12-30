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

    /** A .docx with these extra parts (name -> XML), e.g. word/comments.xml. */
    private Path docxWith(String body, String... parts) throws IOException {
        Path out = docx(body);
        Path withParts = dir.resolve("p" + (files++) + ".docx");
        try (var in = new java.util.zip.ZipFile(out.toFile()); ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(withParts))) {
            for (var e = in.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                zip.putNextEntry(new ZipEntry(entry.getName()));
                try (var data = in.getInputStream(entry)) { data.transferTo(zip); }
                zip.closeEntry();
            }
            for (int i = 0; i < parts.length; i += 2) put(zip, parts[i], parts[i + 1]);
        }
        return withParts;
    }

    private static String ins(String author, String text) {
        return "<w:ins w:id=\"7\" w:author=\"" + author + "\"><w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r></w:ins>";
    }

    private static String del(String author, String text) {
        return "<w:del w:id=\"8\" w:author=\"" + author + "\"><w:r><w:delText xml:space=\"preserve\">" + text + "</w:delText></w:r></w:del>";
    }

    private static String run(String text) { return "<w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r>"; }

    private static String comments(String... texts) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\"?><w:comments " + W + ">");
        for (int i = 0; i < texts.length; i++) out.append("<w:comment w:id=\"").append(i + 1).append("\" w:author=\"C\">").append(p(texts[i])).append("</w:comment>");
        return out.append("</w:comments>").toString();
    }

    private static String notes(String... texts) {
        StringBuilder out = new StringBuilder("<w:footnote w:id=\"-1\" w:type=\"separator\"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>"
                + "<w:footnote w:id=\"0\" w:type=\"continuationSeparator\"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote>");
        for (int i = 0; i < texts.length; i++) out.append("<w:footnote w:id=\"").append(i + 2).append("\">").append(p(texts[i])).append("</w:footnote>");
        return out.toString();
    }

    private static String noteRef(int id) { return "<w:r><w:footnoteReference w:id=\"" + id + "\"/></w:r>"; }

    private static String comment(int id, String text) {
        return "<w:commentRangeStart w:id=\"" + id + "\"/>" + run(text) + "<w:commentRangeEnd w:id=\"" + id + "\"/><w:r><w:commentReference w:id=\"" + id + "\"/></w:r>";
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

    // ---- Tracked changes and comments: same words, lost marks (0FE, 0.99.1) ----

    @Test void trackedInsertionBecomingPlainTextIsALoss() throws IOException {
        assertFalse(compare("<w:p>" + run("Start ") + ins("A", "added words") + "</w:p>", p("Start added words"), "{}").isEmpty());
    }

    @Test void trackedDeletionBecomingPlainTextIsALoss() throws IOException {
        assertFalse(compare("<w:p>" + run("Start ") + del("A", "removed words") + "</w:p>", p("Start removed words"), "{}").isEmpty());
    }

    @Test void trackedChangeWithAnotherAuthorIsALoss() throws IOException {
        assertFalse(compare("<w:p>" + run("Start ") + ins("Alice", "added words") + "</w:p>",
                "<w:p>" + run("Start ") + ins("Unknown Author", "added words") + "</w:p>", "{}").isEmpty());
    }

    @Test void insertionTurnedIntoADeletionIsALoss() throws IOException {
        assertFalse(compare("<w:p>" + run("Start ") + ins("A", "added words") + "</w:p>",
                "<w:p>" + run("Start ") + del("A", "added words") + "</w:p>", "{}").isEmpty());
    }

    @Test void oneRevisionSplitOrMergedIsNotALoss() throws IOException {
        String one = "<w:p>" + run("Start ") + ins("A", "added words here") + run(" end") + "</w:p>";
        String split = "<w:p>" + run("Start ") + ins("A", "added ") + ins("A", "words") + ins("A", " here") + run(" end") + "</w:p>";
        assertTrue(compare(one, split, "{}").isEmpty(), "split");
        assertTrue(compare(split, one, "{}").isEmpty(), "merged");
    }

    @Test void commentThatDisappearsIsALoss() throws IOException {
        Path before = docxWith("<w:p>" + comment(1, "Price clause") + "</w:p>", "word/comments.xml", comments("Check the price"));
        Path after = docxWith(p("Price clause"), "word/comments.xml", comments("Check the price"));
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void commentWhoseTextChangedIsALoss() throws IOException {
        String body = "<w:p>" + comment(1, "Price clause") + "</w:p>";
        assertFalse(compare(docxWith(body, "word/comments.xml", comments("Check the price")),
                docxWith(body, "word/comments.xml", comments("Check")), "{}").isEmpty());
    }

    @Test void commentWhoseAnchorMovedIsALoss() throws IOException {
        Path before = docxWith("<w:p>" + run("Intro ") + comment(1, "Price clause") + run(" tail") + "</w:p>", "word/comments.xml", comments("Check"));
        Path after = docxWith("<w:p><w:commentRangeStart w:id=\"1\"/>" + run("Intro Price clause") + "<w:commentRangeEnd w:id=\"1\"/>"
                + "<w:r><w:commentReference w:id=\"1\"/></w:r>" + run(" tail") + "</w:p>", "word/comments.xml", comments("Check"));
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void renumberedCommentsAreEqual() throws IOException {
        Path before = docxWith("<w:p>" + comment(5, "Price clause") + "</w:p>",
                "word/comments.xml", comments("x", "x", "x", "x", "Check"));
        Path after = docxWith("<w:p>" + comment(1, "Price clause") + "</w:p>", "word/comments.xml", comments("Check"));
        assertTrue(compare(before, after, "{}").isEmpty());
    }

    // ---- Footnotes the engine added (docx-field-text-0991 random 41 / 45 / 110) ----

    @Test void extraFootnoteReferenceIsALoss() throws IOException {
        // random-41/110: the same footnote shows twice.
        Path before = docx("<w:p>" + run("Claim") + noteRef(2) + run(" more") + "</w:p>", notes("Source A"));
        Path after = docx("<w:p>" + run("Claim") + noteRef(2) + run(" more") + noteRef(3) + "</w:p>", notes("Source A", "Source A"));
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void footnotesNobodyRefersToAreALoss() throws IOException {
        // random-45: footnotes.xml goes from 2 to 6 notes, the body still refers to 2.
        String body = "<w:p>" + run("Claim") + noteRef(2) + run(" more") + noteRef(3) + "</w:p>";
        Path before = docx(body, notes("Source A", "Source B"));
        Path after = docx(body, notes("Source A", "Source B", "Source A", "Source A", "Source A", "Source B"));
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void aFootnoteTheSessionInsertedIsNotALoss() throws IOException {
        Path before = docx("<w:p>" + run("Claim") + noteRef(2) + "</w:p>", notes("Source A"));
        Path after = docx("<w:p>" + run("Claim") + noteRef(2) + run(" more") + noteRef(3) + "</w:p>", notes("Source A", "New source"));
        assertTrue(compare(before, after, "{\"touched\":[\"Claim more\",\"New source\"],\"notesAdded\":true}").isEmpty());
    }

    @Test void anEngineFootnoteNextToOneTheSessionInsertedIsStillALoss() throws IOException {
        // The user inserted one footnote (notesAdded); the engine also repeated an existing one (random-41/110).
        Path before = docx("<w:p>" + run("Claim") + noteRef(2) + "</w:p>", notes("Source A"));
        Path after = docx("<w:p>" + run("Claim") + noteRef(2) + run(" more") + noteRef(3) + noteRef(4) + "</w:p>",
                notes("Source A", "New source", "Source A"));
        assertFalse(compare(before, after, "{\"touched\":[\"Claim more\",\"New source\"],\"notesAdded\":true}").isEmpty());
    }

    @Test void textAddedInsideATrackedChangeNobodyMadeIsALoss() throws IOException {
        assertFalse(compare("<w:p>" + run("Start ") + ins("A", "added") + "</w:p>",
                "<w:p>" + run("Start ") + ins("A", "added x ") + "</w:p>", "{}").isEmpty());
    }

    // ---- Edited, then undone (0.99.1 sample A) ----

    @Test void aParagraphEditedAndUndoneIsNotTheSessionsEdit() throws IOException {
        // The worker's touched list holds the paragraph as it is after the undo, i.e. the file's own text. The
        // engine then wrote "页条款目录" into the PAGE field's code, where Word does not show it.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>%s"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String before = "<w:p>" + run("付款安排见 ") + field.formatted("") + run(" 页条款目录，以本合同为准。") + "</w:p>";
        String after = "<w:p>" + run("付款安排见 ") + field.formatted("<w:r><w:instrText>页条款目录</w:instrText></w:r>") + run("，以本合同为准。") + "</w:p>";
        String undone = "{\"touched\":[\"付款安排见 1 页条款目录，以本合同为准。\"]}";
        assertFalse(compare(before, after, undone).isEmpty());
        // A real edit of that paragraph is still the session's.
        String typed = "<w:p>" + run("付款安排见 ") + field.formatted("") + run(" 页，以本合同为准。") + "</w:p>";
        assertTrue(compare(before, typed, "{\"touched\":[\"付款安排见 1 页，以本合同为准。\"]}").isEmpty());
    }

    // ---- Kimi B3: repeated paragraphs ----

    @Test void oneOfTwoEqualParagraphsGoneIsALoss() throws IOException {
        assertFalse(compare(p("Same clause.") + p("Middle.") + p("Same clause."), p("Same clause.") + p("Middle."), "{}").isEmpty());
    }

    @Test void reorderedParagraphsAreNotALoss() throws IOException {
        assertTrue(compare(p("First box.") + p("Body text."), p("Body text.") + p("First box."), "{}").isEmpty());
    }

    // ---- 0FE item 1: a field that shows nothing ----

    @Test void emptyTableOfContentsFieldIsNothing() throws IOException {
        // fdo63164-1: an empty TOC field; the engine drops it.
        String toc = "<w:p><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> TOC \\o \"1-3\" </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>";
        assertTrue(compare(p("Title") + toc + p("Body."), p("Title") + p("Body."), "{}").isEmpty());
        String page = "<w:p><w:r><w:t>Page </w:t></w:r><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>";
        assertFalse(compare(page, p("Page"), "{}").isEmpty(), "a page number shows a number even when its saved result is empty");
    }

    // ---- 0FE item 5: a held field the save did not release ----

    @Test void heldFieldLeftInTheSaveIsALoss() throws IOException {
        String field = "<w:p><w:r><w:t>See </w:t></w:r><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText>%s</w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>Clause 4</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>";
        assertTrue(compare(field.formatted(" REF _Ref1 \\h "), field.formatted(" REF _Ref1 \\h "), "{}").isEmpty());
        assertFalse(compare(field.formatted(" REF _Ref1 \\h "), field.formatted(" ADDIN awd REF _Ref1 \\h "), "{}").isEmpty());
    }

    // ---- Kimi B5: accepting or rejecting one change exempts only its paragraphs ----

    @Test void oneAcceptedChangeExemptsOnlyItsParagraph() throws IOException {
        String before = "<w:p>" + run("Start ") + ins("A", "one") + "</w:p><w:p>" + run("Next ") + ins("A", "two") + "</w:p>";
        String accepted = p("Start one") + "<w:p>" + run("Next ") + ins("A", "two") + "</w:p>";
        // The editor reports the paragraph the accepted change covered, as it reads now.
        assertTrue(compare(before, accepted, "{\"touched\":[\"Start one\"]}").isEmpty());
        // The engine also turned the other insertion into plain text: still a loss.
        assertFalse(compare(before, p("Start one") + p("Next two"), "{\"touched\":[\"Start one\"]}").isEmpty());
        // A rejection: the paragraph lost the inserted word, reported, the other change kept.
        assertTrue(compare(before, p("Start ") + "<w:p>" + run("Next ") + ins("A", "two") + "</w:p>", "{\"touched\":[\"Start \"]}").isEmpty());
    }

    @Test void fieldsUpdatedInOneStoryOnly() {
        var edits = DocxTextGuard.SessionEdits.parse("{\"fieldsUpdatedIn\":[\"header\",\"footer\"]}");
        assertFalse(edits.fieldsUpdated());
        assertTrue(edits.inStory("header").fieldsUpdated());
        assertTrue(edits.inStory("footer").fieldsUpdated());
        assertFalse(edits.inStory("body").fieldsUpdated());
    }

    // ---- 0FE: rows, paragraph marks, moves, comment ranges (0.99.1) ----

    private static String row(String trPr, String cellMark, String cellRuns) {
        return "<w:tr>" + (trPr.isEmpty() ? "" : "<w:trPr>" + trPr + "</w:trPr>") + "<w:tc><w:p>"
                + (cellMark.isEmpty() ? "" : "<w:pPr><w:rPr>" + cellMark + "</w:rPr></w:pPr>") + cellRuns + "</w:p></w:tc></w:tr>";
    }

    private static String table(String... rows) { return "<w:tbl>" + String.join("", rows) + "</w:tbl>"; }

    @Test void insertedTableRowThatLostItsMarkIsALoss() throws IOException {
        String mark = "<w:ins w:id=\"3\" w:author=\"A\"/>";
        String before = table(row("", "", run("Old row")), row(mark, mark, ins("A", "New row"))) + p("After.");
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, table(row("", "", run("Old row")), row("", mark, ins("A", "New row"))) + p("After."), "{}").isEmpty());
        // The engine leaves out the cell's paragraph mark of a whole inserted row: redundant, not a loss.
        assertTrue(compare(before, table(row("", "", run("Old row")), row(mark, "", ins("A", "New row"))) + p("After."), "{}").isEmpty());
    }

    @Test void deletedTableRowThatLostItsMarkIsALoss() throws IOException {
        String mark = "<w:del w:id=\"3\" w:author=\"A\"/>";
        String before = table(row("", "", run("Kept row")), row(mark, mark, del("A", "Gone row"))) + p("After.");
        assertFalse(compare(before, table(row("", "", run("Kept row")), row("", mark, del("A", "Gone row"))) + p("After."), "{}").isEmpty());
        assertTrue(compare(before, table(row("", "", run("Kept row")), row(mark, "", del("A", "Gone row"))) + p("After."), "{}").isEmpty());
    }

    @Test void paragraphMarkRevisionLostOutsideATableIsALoss() throws IOException {
        // Two paragraphs joined as a tracked change (the first paragraph's mark deleted).
        String before = "<w:p><w:pPr><w:rPr><w:del w:id=\"4\" w:author=\"A\"/></w:rPr></w:pPr>" + run("First half") + "</w:p>" + p("second half.");
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, p("First half") + p("second half."), "{}").isEmpty());
        // Inside a table cell without a row or cell change the mark is not redundant either.
        String cell = "<w:del w:id=\"4\" w:author=\"A\"/>";
        assertFalse(compare(table(row("", cell, run("Cell"))) + p("After."), table(row("", "", run("Cell"))) + p("After."), "{}").isEmpty());
    }

    private static String moveFrom(String text) {
        return "<w:moveFrom w:id=\"5\" w:author=\"A\"><w:r><w:delText xml:space=\"preserve\">" + text + "</w:delText></w:r></w:moveFrom>";
    }

    private static String moveTo(String text) {
        return "<w:moveTo w:id=\"6\" w:author=\"A\"><w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r></w:moveTo>";
    }

    @Test void moveWrittenAsDeletionAndInsertionIsALoss() throws IOException {
        String moved = "<w:p>" + run("Start ") + moveFrom("Clause nine.") + "</w:p><w:p>" + run("End ") + moveTo("Clause nine.") + "</w:p>";
        String split = "<w:p>" + run("Start ") + del("A", "Clause nine.") + "</w:p><w:p>" + run("End ") + ins("A", "Clause nine.") + "</w:p>";
        assertTrue(compare(moved, moved, "{}").isEmpty());
        assertFalse(compare(moved, split, "{}").isEmpty(), "move lost");
        assertTrue(compare(split, moved, "{}").isEmpty(), "deletion plus insertion by one author written as a move");
        assertFalse(compare(moved, p("Start ") + p("End Clause nine."), "{}").isEmpty(), "move gone");
    }

    @Test void commentRangeCollapsedToAPointIsALoss() throws IOException {
        Path before = docxWith("<w:p>" + run("Intro ") + comment(1, "Price clause") + "</w:p>", "word/comments.xml", comments("Check"));
        Path after = docxWith("<w:p>" + run("Intro ") + "<w:commentRangeStart w:id=\"1\"/><w:commentRangeEnd w:id=\"1\"/>"
                + run("Price clause") + "<w:r><w:commentReference w:id=\"1\"/></w:r></w:p>", "word/comments.xml", comments("Check"));
        assertFalse(compare(before, after, "{}").isEmpty());
        Path noEnd = docxWith("<w:p>" + run("Intro ") + "<w:commentRangeStart w:id=\"1\"/>" + run("Price clause")
                + "<w:r><w:commentReference w:id=\"1\"/></w:r></w:p>", "word/comments.xml", comments("Check"));
        assertFalse(compare(before, noEnd, "{}").isEmpty(), "end marker gone");
    }

    @Test void deletedParagraphWithAFormatChangeRevivedIsALoss() throws IOException {
        // redline-para-join / forum-mso-en-13192-min / synthetic 02b: a whole paragraph deleted as a tracked change that
        // also carries a paragraph-format change comes back as ordinary text; the edit elsewhere is the session's.
        String change = "<w:pPrChange w:id=\"1\" w:author=\"A\"><w:pPr><w:jc w:val=\"left\"/></w:pPr></w:pPrChange>";
        String before = p("Opening clause.") + "<w:p><w:pPr><w:jc w:val=\"center\"/><w:rPr><w:del w:id=\"2\" w:author=\"A\"/></w:rPr>" + change + "</w:pPr>"
                + del("A", "Removed clause.") + "</w:p>" + p("Closing clause.");
        String after = p("Opening clause.x") + "<w:p><w:pPr><w:jc w:val=\"center\"/>" + change + "</w:pPr>" + run("Removed clause.") + "</w:p>" + p("Closing clause.");
        assertTrue(compare(before, before.replace("Opening clause.", "Opening clause.x"), "{\"touched\":[\"Opening clause.x\"]}").isEmpty());
        assertFalse(compare(before, after, "{\"touched\":[\"Opening clause.x\"]}").isEmpty());
    }

    @Test void insertedCellTextWithAFormatChangeTurnedPlainIsALoss() throws IOException {
        // synthetic 04b: an inserted row whose cell paragraphs carry a format change; the cells' insertions go plain.
        String mark = "<w:ins w:id=\"3\" w:author=\"A\"/>";
        String cell = "<w:tc><w:p><w:pPr><w:rPr>" + mark + "</w:rPr><w:pPrChange w:id=\"9\" w:author=\"A\"><w:pPr/></w:pPrChange></w:pPr>%s</w:p></w:tc>";
        String before = "<w:tbl><w:tr><w:trPr>" + mark + "</w:trPr>" + cell.formatted(ins("A", "第五期")) + cell.formatted(ins("A", "补充计费")) + "</w:tr></w:tbl>" + p("正文。");
        String after = "<w:tbl><w:tr><w:trPr>" + mark + "</w:trPr>" + cell.formatted(ins("A", "第五期")) + cell.formatted(run("补充计费")) + "</w:tr></w:tbl>" + p("正文。㐀");
        assertTrue(compare(before, before.replace("正文。", "正文。㐀"), "{\"touched\":[\"正文。㐀\"]}").isEmpty());
        assertFalse(compare(before, after, "{\"touched\":[\"正文。㐀\"]}").isEmpty());
    }

    @Test void commentOnATableOfContentsEntryEmptiedIsALoss() throws IOException {
        // tdf158360: a comment on a TOC entry comes back with no text.
        String toc = "<w:p><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> TOC \\o \"1-3\" \\h </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>" + comment(1, "1. Definitions") + run("\t3") + "</w:p>"
                + "<w:p>" + run("2. Price\t5") + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>";
        Path before = docxWith(toc + p("Body."), "word/comments.xml", comments("Check this heading"));
        Path after = docxWith(toc + p("Body."), "word/comments.xml", comments(""));
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void framedCellParagraphBeforeTrackedChanges() throws IOException {
        // CT-with-frame: a table cell paragraph with w:framePr, then a tracked insertion and a tracked deletion.
        String frame = "<w:tbl><w:tr><w:tc><w:p><w:pPr><w:framePr w:w=\"2000\" w:hAnchor=\"text\" w:vAnchor=\"text\"/></w:pPr>"
                + run("Boxed note") + "</w:p></w:tc></w:tr></w:tbl>";
        String before = frame + "<w:p>" + run("After ") + ins("A", "new words") + run(" and ") + del("A", "old words") + "</w:p>";
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, frame + "<w:p>" + run("After new words and ") + del("A", "old words") + "</w:p>", "{}").isEmpty(), "insertion went plain");
        assertFalse(compare(before, frame + "<w:p>" + run("After ") + ins("A", "new words") + run(" and old words") + "</w:p>", "{}").isEmpty(), "deletion revived");
        // The engine writes the framed paragraph after the table text: a re-order, not a loss.
        assertTrue(compare(before, "<w:p>" + run("After ") + ins("A", "new words") + run(" and ") + del("A", "old words") + "</w:p>"
                + frame, "{}").isEmpty());
    }

    @Test void trackedDeletionTypedByTheUserKeepsTheParagraphReadingTheSame() throws IOException {
        // Tracking on, the user deletes a word: the paragraph reads as before (the words stay, marked deleted).
        String before = p("Keep this clause.") + p("Other clause.");
        String after = "<w:p>" + run("Keep ") + del("U", "this ") + run("clause.") + "</w:p>" + p("Other clause.");
        assertTrue(compare(before, after, "{\"touched\":[\"Keep this clause.\"]}").isEmpty());
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    // ---- Typing with track changes on, in a file that already has tracked changes (1979-file rescan) ----

    private static String markIns(String author) { return "<w:pPr><w:rPr><w:ins w:id=\"4\" w:author=\"" + author + "\"/></w:rPr></w:pPr>"; }

    @Test void paragraphTheSessionAddsMakesThePreviousMarkInserted() throws IOException {
        // Enter at the end of a paragraph, then typing: the old paragraph's mark becomes the session's insertion.
        String before = "<w:p>" + run("Clause one.") + ins("A", " Added by A.") + "</w:p>" + p("Clause two.");
        String after = "<w:p>" + markIns("U") + run("Clause one.") + ins("A", " Added by A.") + "</w:p>"
                + "<w:p>" + ins("U", "New clause.") + "</w:p>" + p("Clause two.");
        assertTrue(compare(before, after, "{\"touched\":[\"New clause.\"]}").isEmpty());
        // Without the session having typed, a mark nobody made is still a change.
        assertFalse(compare(before, after, "{}").isEmpty());
    }

    @Test void insertedMarkOfAnAuthorInTheFileLostIsStillALoss() throws IOException {
        String before = "<w:p>" + markIns("A") + run("First half") + "</w:p>" + p("Second clause.");
        String after = p("First half") + p("Second clause.x");
        assertFalse(compare(before, after, "{\"touched\":[\"Second clause.x\"]}").isEmpty());
    }

    @Test void anEmptyParagraphTheSessionAddedIsNotALoss() throws IOException {
        String before = "<w:p>" + run("Clause one.") + ins("A", " Added by A.") + "</w:p>" + p("Clause two.");
        String after = "<w:p>" + run("Clause one.") + ins("A", " Added by A.") + "</w:p>" + "<w:p>" + markIns("U") + "</w:p>"
                + p("Clause two.x");
        assertTrue(compare(before, after, "{\"touched\":[\"Clause two.x\"]}").isEmpty());
    }

    @Test void commentsStartingAtOnePointWrittenInAnotherOrderAreEqual() throws IOException {
        // tdf160814: two comments on the same words; the engine writes their markers in the other order.
        String refs = "<w:r><w:commentReference w:id=\"1\"/></w:r><w:r><w:commentReference w:id=\"2\"/></w:r>";
        Path before = docxWith("<w:p><w:commentRangeStart w:id=\"1\"/><w:commentRangeStart w:id=\"2\"/>" + run("Price clause")
                + "<w:commentRangeEnd w:id=\"1\"/><w:commentRangeEnd w:id=\"2\"/>" + refs + "</w:p>", "word/comments.xml", comments("One", "Two"));
        Path after = docxWith("<w:p><w:commentRangeStart w:id=\"2\"/><w:commentRangeStart w:id=\"1\"/>" + run("Price clause")
                + "<w:commentRangeEnd w:id=\"2\"/><w:commentRangeEnd w:id=\"1\"/>" + refs + "</w:p>", "word/comments.xml", comments("One", "Two"));
        assertTrue(compare(before, after, "{}").isEmpty());
        Path moved = docxWith("<w:p><w:commentRangeStart w:id=\"1\"/>" + run("Price ") + "<w:commentRangeStart w:id=\"2\"/>" + run("clause")
                + "<w:commentRangeEnd w:id=\"1\"/><w:commentRangeEnd w:id=\"2\"/>" + refs + "</w:p>", "word/comments.xml", comments("One", "Two"));
        assertFalse(compare(before, moved, "{}").isEmpty(), "a range that really moved");
    }

    @Test void anEmptyTrackedChangeThatWentAwayIsNotALoss() throws IOException {
        // fdo78384: an insertion with no text in it is not written back.
        String before = "<w:p>" + run("Clause one.") + "<w:ins w:id=\"7\" w:author=\"A\"></w:ins>" + ins("A", " Added.") + "</w:p>";
        String after = "<w:p>" + run("Clause one.") + ins("A", " Added.") + "</w:p>";
        assertTrue(compare(before, after, "{}").isEmpty());
    }

    @Test void aParagraphTheSessionTypedNextToAPictureIsTheSessions() throws IOException {
        String before = "<w:p>" + run("Clause one.") + ins("A", " Added.") + "</w:p>";
        String after = before + "<w:p>" + ins("U", "New clause.") + PICTURE + "</w:p>";
        assertTrue(compare(before, after, "{\"touched\":[\"New clause.\"]}").isEmpty());
    }

    @Test void textTypedInASymbolFontIsTheSessions() throws IOException {
        String before = "<w:p>" + run("Clause one.") + ins("A", " Added.") + "</w:p>";
        String after = before + "<w:p>" + ins("U", "\uF041\uF042\uF043") + "</w:p>";
        assertTrue(compare(before, after, "{\"touched\":[\"ABC\"]}").isEmpty());
        assertFalse(compare(before, after, "{\"touched\":[\"XYZ\"]}").isEmpty());
    }

    @Test void aMoveOrMarkLostNextToAParagraphTheSessionTypedIsStillALoss() throws IOException {
        String moved = "<w:p>" + run("Start ") + moveFrom("Clause nine.") + "</w:p><w:p>" + run("End ") + moveTo("Clause nine.") + "</w:p>";
        String split = "<w:p>" + run("Start ") + del("A", "Clause nine.") + "</w:p><w:p>" + run("End ") + ins("A", "Clause nine.") + "</w:p>";
        String typed = "<w:p>" + ins("U", "New clause.") + PICTURE + "</w:p>";
        assertFalse(compare(moved, split + typed, "{\"touched\":[\"New clause.\"]}").isEmpty(), "move lost");
        String marked = "<w:p>" + markIns("A") + run("First half") + "</w:p>" + p("Second clause.");
        assertFalse(compare(marked, p("First half") + p("Second clause.") + typed, "{\"touched\":[\"New clause.\"]}").isEmpty(), "mark lost");
    }
}
