// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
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

    /**
     * A .docx whose body holds these paragraphs (raw w: XML), with one image part rId9, external links rId20
     * (https://new.example/), rId21 (file:///C:/Users/A/relative.docx) and rId22 (C:\\Users\\A\\My%20File.docx/), and one
     * footnote part.
     */
    private Path docx(String body) throws IOException {
        return docx(body, "");
    }

    private Path docx(String body, String footnotes) throws IOException {
        Path out = dir.resolve("f" + (files++) + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + W + "><w:body>" + body + "</w:body></w:document>");
            put(zip, "word/_rels/document.xml.rels", "<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/image1.png\"/>"
                    + link("rId20", "https://new.example/") + link("rId21", "file:///C:/Users/A/relative.docx")
                    + link("rId22", "C:\\Users\\A\\My%20File.docx/")
                    + "</Relationships>");
            put(zip, "word/media/image1.png", "png");
            if (!footnotes.isEmpty()) put(zip, "word/footnotes.xml", "<?xml version=\"1.0\"?><w:footnotes " + W + ">" + footnotes + "</w:footnotes>");
        }
        return out;
    }

    private static String link(String id, String target) {
        return "<Relationship Id=\"" + id + "\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink\" Target=\""
                + target + "\" TargetMode=\"External\"/>";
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

    @Test void pageFieldWrittenWithABackslashIsStillAPageNumber() throws IOException {
        // tdf138465min, tdf85232: the footer's field code is "\PAGE"; Word and the engine read it as PAGE, and the
        // engine saves it back as " PAGE ". The page number was not lost.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText>%s</w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String before = "<w:p>" + field.formatted("\\PAGE") + "</w:p>";
        assertTrue(compare(before, "<w:p>" + field.formatted(" PAGE ") + "</w:p>", "{}").isEmpty());
        // The page number itself may still not go.
        assertFalse(compare(before, p(""), "{}").isEmpty());
    }

    @Test void referenceFieldResultIsText() throws IOException {
        // tdf146248: a REF result became "Error! Reference source not found." in a place nobody touched.
        String field = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> REF _Ref1 \\h </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>%s</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String before = "<w:p><w:r><w:t>See </w:t></w:r>" + field.formatted("Clause 4.2") + "</w:p>";
        String after = "<w:p><w:r><w:t>See </w:t></w:r>" + field.formatted("Error! Reference source not found.") + "</w:p>";
        assertFalse(compare(before, after, "{}").isEmpty());
        // tdf135144: a STYLEREF in the footer became an error text; the same visible change, so it blocks too.
        assertFalse(compare(before.replace("REF _Ref1", "STYLEREF \"Heading 1\""), after.replace("REF _Ref1", "STYLEREF \"Heading 1\""), "{}").isEmpty());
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

    // ---- dev-board#3197: comments on no words; the engine leaves out the empty range and keeps the reference ----

    private static String start(int id) { return "<w:commentRangeStart w:id=\"" + id + "\"/>"; }

    private static String end(int id) { return "<w:commentRangeEnd w:id=\"" + id + "\"/>"; }

    private static String reference(int id) { return "<w:r><w:rPr/><w:commentReference w:id=\"" + id + "\"/></w:r>"; }

    private static String point(int id) { return start(id) + end(id) + reference(id); }

    private Path commented(String paragraph, String... texts) throws IOException {
        return docxWith("<w:p>" + paragraph + "</w:p>" + p("Next clause."), "word/comments.xml", comments(texts));
    }

    @Test void emptyCommentRangeWrittenAsItsReferenceIsEqual() throws IOException {
        // In the middle, at the start and at the end of a paragraph, and two in one place.
        String[][] places = {{run("Price "), run("clause")}, {"", run("Price clause")}, {run("Price clause"), ""}};
        for (String[] at : places) {
            assertTrue(compare(commented(at[0] + point(1) + at[1], "Check"), commented(at[0] + reference(1) + at[1], "Check"), "{}").isEmpty());
            assertTrue(compare(commented(at[0] + point(1) + point(2) + at[1], "Check", "Agreed"),
                    commented(at[0] + reference(1) + reference(2) + at[1], "Check", "Agreed"), "{}").isEmpty());
            assertTrue(compare(commented(at[0] + point(1) + at[1], "Check"), commented(at[0] + point(1) + at[1], "Check"), "{}").isEmpty());
        }
        // Beside tracked changes, and beside a comment that does mark words.
        String tracked = ins("A", "new ") + del("B", "old ");
        assertTrue(compare(commented(tracked + point(1) + run("tail"), "Check"), commented(tracked + reference(1) + run("tail"), "Check"), "{}").isEmpty());
        assertTrue(compare(commented(point(1) + comment(2, "Price clause"), "Check", "Words"),
                commented(reference(1) + comment(2, "Price clause"), "Check", "Words"), "{}").isEmpty());
        // A range of the next paragraph that starts at the end of this one, beside the point.
        String next = "<w:p>" + run("Term") + end(2) + reference(2) + "</w:p>";
        Path before = docxWith("<w:p>" + run("Price") + start(2) + point(1) + "</w:p>" + next, "word/comments.xml", comments("Check", "Words"));
        Path after = docxWith("<w:p>" + run("Price") + reference(1) + "</w:p>" + next.replace("<w:p>", "<w:p>" + start(2)), "word/comments.xml", comments("Check", "Words"));
        assertTrue(compare(before, after, "{}").isEmpty());
    }

    @Test void emptyCommentRangeWhoseCommentIsGoneIsALoss() throws IOException {
        Path before = commented(run("Price ") + point(1) + run("clause"), "Check");
        assertFalse(compare(before, commented(run("Price clause"), "Check"), "{}").isEmpty(), "reference gone");
        assertFalse(compare(before, commented(run("Price ") + reference(1) + run("clause"), "Other"), "{}").isEmpty(), "another comment");
        Path two = commented(run("Price ") + point(1) + point(2) + run("clause"), "Check", "Check");
        assertFalse(compare(two, commented(run("Price ") + reference(1) + run("clause"), "Check"), "{}").isEmpty(), "one of two gone");
    }

    @Test void emptyCommentRangeWhoseReferenceMovedIsALoss() throws IOException {
        Path before = commented(run("Price ") + point(1) + run("clause"), "Check");
        assertEquals(java.util.Set.of("comment"), kinds(compare(before, commented(run("Price clause") + reference(1), "Check"), "{}")));
        assertEquals(java.util.Set.of("comment"), kinds(compare(before, commented(reference(1) + run("Price clause"), "Check"), "{}")));
        // Two comments that changed places.
        assertFalse(compare(commented(point(1) + run("Price") + point(2), "One", "Two"),
                commented(reference(2) + run("Price") + reference(1), "One", "Two"), "{}").isEmpty());
        // The range is empty but its reference was not beside it in the file.
        Path apart = commented(run("Price ") + start(1) + end(1) + run("clause") + reference(1), "Check");
        assertFalse(compare(apart, commented(run("Price clause") + reference(1), "Check"), "{}").isEmpty());
        assertFalse(compare(apart, commented(run("Price ") + reference(1) + run("clause"), "Check"), "{}").isEmpty());
    }

    @Test void wordsLostBesideAnEmptyCommentRangeIsALoss() throws IOException {
        assertEquals(java.util.Set.of("text"), kinds(compare(commented(run("Price ") + point(1) + run("clause"), "Check"),
                commented(run("Price ") + reference(1), "Check"), "{}")));
    }

    @Test void rangeWithContentWrittenAsItsReferenceIsALoss() throws IOException {
        for (String held : new String[]{run("clause"), run(" "), "<w:r><w:br/></w:r>", "<w:r><w:tab/></w:r>", PICTURE, ins("A", "new"), del("B", "old")}) {
            assertEquals(java.util.Set.of("comment"), kinds(compare(commented(run("Price") + start(1) + held + end(1) + reference(1), "Check"),
                    commented(run("Price") + held + reference(1), "Check"), "{}")), held);
        }
        // Over a paragraph end.
        assertFalse(compare(docxWith("<w:p>" + run("One") + start(1) + "</w:p><w:p>" + end(1) + reference(1) + run("Two") + "</w:p>", "word/comments.xml", comments("Check")),
                docxWith(p("One") + "<w:p>" + reference(1) + run("Two") + "</w:p>", "word/comments.xml", comments("Check")), "{}").isEmpty());
    }

    @Test void placeOfAReferenceThatNeverHadARangeIsNotCompared() throws IOException {
        // As before #3197.
        assertTrue(compare(commented(run("Price ") + reference(1) + run("clause"), "Check"),
                commented(run("Price clause") + reference(1), "Check"), "{}").isEmpty());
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

    // ---- 2C7C / #2995 round: added paragraphs, row deletions, field-code revisions ----

    private Path resource(String name) throws IOException {
        Path out = dir.resolve(name);
        try (InputStream in = getClass().getResourceAsStream("/docx/text-guard/" + name)) {
            assertNotNull(in, name);
            Files.copy(in, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }

    @Test void deletedRowSampleFrom2996WhoseRowMarkIsLostIsALoss() throws IOException {
        // A row deleted as a tracked change; its cells carry a paragraph-format change and a tab between deleted runs.
        // The engine's save keeps the words deleted but drops the row's deletion mark.
        Path before = resource("row-deleted-ppr-tabmid.before.docx"), saved = resource("row-deleted-ppr-tabmid.saved.docx");
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, saved, "{}").isEmpty());
        assertFalse(compare(before, saved, "{\"touched\":[\"Before.x\"]}").isEmpty());
    }

    @Test void rowMarkSamplesWhoseRowDeletionIsLostAreLosses() throws IOException {
        // Self-made samples: a three-row table whose middle row is deleted as a tracked change; that row has a format
        // change and its deleted words in two or more runs. The r16 save keeps the words deleted but drops the row mark.
        List<String> passed = new java.util.ArrayList<>();
        for (String name : new String[]{"bold_mid", "br", "tab_run", "two_dels"}) {
            Path before = resource("row-mark-" + name + ".before.docx"), saved = resource("row-mark-" + name + ".saved.docx");
            assertTrue(compare(before, before, "{}").isEmpty(), name);
            if (compare(before, saved, "{}").isEmpty()) passed.add(name);
        }
        assertEquals(List.of(), passed, "row-mark samples that got through");
        // Control: the row mark is kept, so the save goes through.
        Path before = resource("row-mark-tab_nopp_first.before.docx"), saved = resource("row-mark-tab_nopp_first.saved.docx");
        assertTrue(compare(before, saved, "{}").isEmpty());
    }

    private static String deletedCell(String change, String... runs) {
        StringBuilder out = new StringBuilder("<w:tc><w:p><w:pPr><w:rPr><w:del w:id=\"11\" w:author=\"Li\"/></w:rPr>" + change + "</w:pPr>");
        for (String r : runs) out.append("<w:del w:id=\"12\" w:author=\"Li\"><w:r>")
                .append(change.isEmpty() ? "<w:rPr><w:b/><w:rPrChange w:id=\"13\" w:author=\"Li\"><w:rPr/></w:rPrChange></w:rPr>" : "")
                .append("<w:delText xml:space=\"preserve\">").append(r).append("</w:delText></w:r></w:del>");
        return out.append("</w:p></w:tc>").toString();
    }

    @Test void deletedRowWithAFormatChangeAndSplitRunsThatLostItsRowMarkIsALoss() throws IOException {
        // #2996: whole row deleted; the cell paragraph has a pPrChange (or an rPrChange) and its text in two runs.
        String rowMark = "<w:trPr><w:del w:id=\"10\" w:author=\"Li\"/></w:trPr>";
        for (String change : new String[]{"<w:pPrChange w:id=\"14\" w:author=\"Li\"><w:pPr/></w:pPrChange>", ""}) {
            String live = "<w:tr><w:tc>" + p("Kept cell") + "</w:tc><w:tc>" + p("Kept too") + "</w:tc></w:tr>";
            String cells = deletedCell(change, "Gone ", "words") + deletedCell(change, "Other");
            String before = "<w:tbl>" + live + "<w:tr>" + rowMark + cells + "</w:tr></w:tbl>" + p("After.");
            String after = "<w:tbl>" + live + "<w:tr>" + cells + "</w:tr></w:tbl>" + p("After.");
            assertTrue(compare(before, before, "{}").isEmpty(), change);
            assertFalse(compare(before, after, "{}").isEmpty(), change);
            assertFalse(compare(before, after.replace("After.", "After.x"), "{\"touched\":[\"After.x\"]}").isEmpty(), change);
        }
    }

    private static String field(String instrRuns, String result) {
        return "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>" + instrRuns + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>"
                + result + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
    }

    @Test void aTrackedChangeInsideALinksFieldCodeThatIsLostIsALoss() throws IOException {
        // tdf124472: a link whose address was changed as a tracked change (new code inserted, old code deleted),
        // and a link inserted as a tracked change; the save writes plain w:hyperlink elements.
        String changed = "<w:ins w:id=\"1\" w:author=\"A\"><w:r><w:instrText xml:space=\"preserve\"> HYPERLINK \"https://new.example/\" </w:instrText></w:r></w:ins>"
                + "<w:del w:id=\"2\" w:author=\"A\"><w:r><w:delInstrText xml:space=\"preserve\"> HYPERLINK \"https://old.example/\" </w:delInstrText></w:r></w:del>";
        String before = "<w:p>" + run("See ") + field(changed, run("the site")) + "</w:p>";
        String plainLink = "<w:p>" + run("See ") + "<w:hyperlink r:id=\"rId20\">" + run("the site") + "</w:hyperlink></w:p>";
        assertTrue(compare(before, before, "{}").isEmpty());
        assertFalse(compare(before, plainLink, "{}").isEmpty(), "address change lost");
        String inserted = "<w:p>" + run("Mail ") + "<w:ins w:id=\"3\" w:author=\"A\">" + field("<w:r><w:instrText xml:space=\"preserve\"> HYPERLINK \"mailto:a@example.com\" </w:instrText></w:r>",
                run("E-mail")) + "</w:ins></w:p>";
        String insertedSaved = "<w:p>" + run("Mail ") + "<w:hyperlink r:id=\"rId20\">" + ins("A", "E-mail") + "</w:hyperlink></w:p>";
        assertTrue(compare(inserted, inserted, "{}").isEmpty());
        assertFalse(compare(inserted, insertedSaved, "{}").isEmpty(), "inserted link's code lost its mark");
        // A link without tracked changes saved as w:hyperlink is the same link.
        String untracked = "<w:p>" + run("See ") + field("<w:r><w:instrText xml:space=\"preserve\"> HYPERLINK \"https://new.example/\" </w:instrText></w:r>", run("the site")) + "</w:p>";
        assertTrue(compare(untracked, plainLink, "{}").isEmpty());
    }

    // ---- plan B: links compared by address, fields Word shows nothing of ----

    private static String linkField(String code, String result) {
        return field("<w:r><w:instrText xml:space=\"preserve\"> HYPERLINK " + code + " </w:instrText></w:r>", result);
    }

    @Test void aLinkIsTheSameLinkWhetherWrittenAsAFieldOrAsAnElement() throws IOException {
        String asField = "<w:p>" + run("See ") + linkField("\"https://new.example/\" \\l \"part2\"", run("the site")) + "</w:p>";
        String asElement = "<w:p>" + run("See ") + "<w:hyperlink r:id=\"rId20\" w:anchor=\"part2\">" + run("the site") + "</w:hyperlink></w:p>";
        assertTrue(compare(asField, asElement, "{}").isEmpty(), "field to element");
        assertTrue(compare(asElement, asField, "{}").isEmpty(), "element to field");
        // Only backslashes, spaces, one trailing slash and percent-encoding are not differences.
        String windows = "<w:p>" + run("See ") + "<w:hyperlink r:id=\"rId22\">" + run("the file") + "</w:hyperlink></w:p>";
        assertTrue(compare(windows, "<w:p>" + run("See ") + linkField("\"C:/Users/A/My File.docx\"", run("the file")) + "</w:p>", "{}").isEmpty());
        assertFalse(compare(windows, "<w:p>" + run("See ") + linkField("\"c:/users/a/my file.docx\"", run("the file")) + "</w:p>", "{}").isEmpty(), "case kept");
        // Another bookmark is another link.
        assertFalse(compare(asElement, asElement.replace("part2", "part3"), "{}").isEmpty());
    }

    @Test void aFieldLinkThatBecomesPlainTextIsALoss() throws IOException {
        String before = "<w:p>" + run("See ") + linkField("\"https://new.example/\"", run("the site")) + "</w:p>";
        assertFalse(compare(before, "<w:p>" + run("See the site") + "</w:p>", "{}").isEmpty());
        String mail = "<w:p>" + run("Write to ") + linkField("\"mailto:a@example.com\"", run("us")) + "</w:p>";
        assertFalse(compare(mail, "<w:p>" + run("Write to us") + "</w:p>", "{}").isEmpty(), "mailto counts");
        // relative-link, tdf123627: the engine wrote another address; the link no longer goes where it went.
        String relative = "<w:p>" + run("See ") + linkField("\"relative.docx\"", run("it")) + "</w:p>";
        assertFalse(compare(relative, "<w:p>" + run("See ") + "<w:hyperlink r:id=\"rId21\">" + run("it") + "</w:hyperlink></w:p>", "{}").isEmpty());
    }

    @Test void aLinkInsideATrackedDeletionMustStillBeThere() throws IOException {
        String deleted = "<w:del w:id=\"5\" w:author=\"A\"><w:hyperlink r:id=\"rId20\"><w:r><w:delText>the site</w:delText></w:r></w:hyperlink></w:del>";
        String before = "<w:p>" + run("See ") + deleted + "</w:p>";
        assertTrue(compare(before, before, "{}").isEmpty());
        String plain = "<w:p>" + run("See ") + del("A", "the site") + "</w:p>";
        assertFalse(compare(before, plain, "{}").isEmpty());
    }

    @Test void aLinkFieldThatShowedNothingMayGo() throws IOException {
        // floattable-del-empty: HYPERLINK fields with an empty result; the engine leaves them out.
        String before = "<w:p>" + run("Text") + linkField("\"https://new.example/\"", "") + "</w:p>";
        assertTrue(compare(before, p("Text"), "{}").isEmpty());
    }

    @Test void aLinkInATableOfContentsCounts() throws IOException {
        // tdf170602: links inside a TOC's result, around a PAGEREF.
        String entry = linkField("\"https://new.example/\" \\l \"_Toc1\"", run("Chapter one") + "<w:r><w:tab/></w:r>"
                + field("<w:r><w:instrText xml:space=\"preserve\"> PAGEREF _Toc1 \\h </w:instrText></w:r>", run("5")));
        String before = "<w:p>" + field("<w:r><w:instrText xml:space=\"preserve\"> TOC \\h </w:instrText></w:r>", entry) + "</w:p>";
        assertTrue(compare(before, before, "{}").isEmpty());
        String lost = "<w:p>" + field("<w:r><w:instrText xml:space=\"preserve\"> TOC \\h </w:instrText></w:r>", run("Chapter one") + run("5")) + "</w:p>";
        assertFalse(compare(before, lost, "{}").isEmpty());
    }

    @Test void aFieldWordShowsNothingOfMayGainAResult() throws IOException {
        // tdf92157, tdf81345, tdf148494, cond-field-cached-value: a field nested in another field's code, a result
        // written as field code, or a MACROBUTTON without a result shows nothing in Word; the engine writes a result.
        String nested = field("<w:r><w:instrText xml:space=\"preserve\"> IF </w:instrText></w:r>"
                + field("<w:r><w:instrText xml:space=\"preserve\"> DOCPROPERTY Title </w:instrText></w:r>", run("Draft"))
                + "<w:r><w:instrText xml:space=\"preserve\"> = \"Draft\" \"Yes\" \"No\" </w:instrText></w:r>", run("Yes"));
        String nestedSaved = field("<w:r><w:instrText xml:space=\"preserve\"> IF Draft = \"Draft\" \"Yes\" \"No\" </w:instrText></w:r>", run("Draft Yes"));
        assertTrue(compare("<w:p>" + run("Status: ") + nested + "</w:p>", "<w:p>" + run("Status: ") + nestedSaved + "</w:p>", "{}").isEmpty(), "nested");
        String macro = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText xml:space=\"preserve\"> MACROBUTTON NoMacro [Name] </w:instrText></w:r>"
                + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
        String macroSaved = field("<w:r><w:instrText xml:space=\"preserve\"> MACROBUTTON NoMacro [Name] </w:instrText></w:r>", run("[Name]"));
        assertTrue(compare("<w:p>" + run("Signed: ") + macro + "</w:p>", "<w:p>" + run("Signed: ") + macroSaved + "</w:p>", "{}").isEmpty(), "macrobutton");
        String asCode = field("<w:r><w:instrText xml:space=\"preserve\"> REF _Ref1 </w:instrText></w:r>", "<w:r><w:instrText>Clause 4</w:instrText></w:r>");
        String asCodeSaved = field("<w:r><w:instrText xml:space=\"preserve\"> REF _Ref1 </w:instrText></w:r>", run("Clause 4"));
        assertTrue(compare("<w:p>" + run("See ") + asCode + "</w:p>", "<w:p>" + run("See ") + asCodeSaved + "</w:p>", "{}").isEmpty(), "result as code");
        // Text outside the field must still be there.
        assertFalse(compare("<w:p>" + run("Status: ") + nested + "</w:p>", "<w:p>" + run("Stat ") + nestedSaved + "</w:p>", "{}").isEmpty());
        // A field Word does show may not change its result.
        String shown = field("<w:r><w:instrText xml:space=\"preserve\"> REF _Ref1 </w:instrText></w:r>", run("Clause 4"));
        assertFalse(compare("<w:p>" + run("See ") + shown + "</w:p>", "<w:p>" + run("See ") + shown.replace("Clause 4", "Clause 4 and 5") + "</w:p>", "{}").isEmpty());
    }

    // ---- Drift on an untouched file (baseline-cost/drift.md) ----

    private static String hl(String text) { return "<w:hyperlink r:id=\"rId20\">" + run(text) + "</w:hyperlink>"; }

    @Test void aLinkThatSplitsShrinksOrJoinsItsNeighbourIsTheSameLink() throws IOException {
        String tab = "<w:r><w:tab/></w:r>";
        String before = "<w:p>" + run("lrNC ") + "<w:hyperlink r:id=\"rId20\">" + run("VZIGVR") + tab + "</w:hyperlink>" + run("fs") + "</w:p>";
        String shorter = "<w:p>" + run("lrNC ") + hl("VZIGV") + run("R") + tab + run("fs") + "</w:p>";
        String split = "<w:p>" + run("lrNC ") + hl("VZI") + hl("GVR") + tab + run("fs") + "</w:p>";
        assertTrue(compare(before, shorter, "{}").isEmpty(), "the link covers less text");
        assertTrue(compare(before, split, "{}").isEmpty(), "the link split in two");
        String two = "<w:p>" + run("a ") + hl("1") + hl("XBCKZ1") + run(" z") + "</w:p>";
        String joined = "<w:p>" + run("a ") + hl("1XBCKZ1") + run(" z") + "</w:p>";
        assertTrue(compare(two, joined, "{}").isEmpty(), "two neighbouring links to one place joined");
        String apart = "<w:p>" + run("a ") + hl("one") + run(" b ") + hl("two") + "</w:p>";
        String oneGone = "<w:p>" + run("a ") + run("one") + run(" b ") + hl("two") + "</w:p>";
        assertFalse(compare(apart, oneGone, "{}").isEmpty(), "two links to one place with text between: losing one is a loss");
    }

    private static String commentsBy(String... idAuthorText) {
        StringBuilder out = new StringBuilder("<?xml version=\"1.0\"?><w:comments " + W + ">");
        for (int i = 0; i < idAuthorText.length; i += 3)
            out.append("<w:comment w:id=\"").append(idAuthorText[i]).append("\" w:author=\"").append(idAuthorText[i + 1]).append("\">")
                    .append(p(idAuthorText[i + 2])).append("</w:comment>");
        return out.append("</w:comments>").toString();
    }

    @Test void commentsWrittenInAnotherOrderAreTheSame() throws IOException {
        // comments-thread: a parent and its reply on the same words come back in the other order, with other ids.
        String thread = "<w:p><w:commentRangeStart w:id=\"1\"/><w:commentRangeStart w:id=\"2\"/>" + run("Price clause")
                + "<w:commentRangeEnd w:id=\"1\"/><w:commentRangeEnd w:id=\"2\"/><w:r><w:commentReference w:id=\"1\"/></w:r>"
                + "<w:r><w:commentReference w:id=\"2\"/></w:r></w:p>";
        String renumbered = "<w:p><w:commentRangeStart w:id=\"1\"/><w:commentRangeStart w:id=\"0\"/>" + run("Price clause")
                + "<w:commentRangeEnd w:id=\"1\"/><w:commentRangeEnd w:id=\"0\"/><w:r><w:commentReference w:id=\"1\"/></w:r>"
                + "<w:r><w:commentReference w:id=\"0\"/></w:r></w:p>";
        Path before = docxWith(thread, "word/comments.xml", commentsBy("1", "A", "Parent", "2", "B", "Reply"));
        Path after = docxWith(renumbered, "word/comments.xml", commentsBy("1", "B", "Reply", "0", "A", "Parent"));
        assertTrue(compare(before, after, "{}").isEmpty());
        // Two comments on different words; only comments.xml lists them the other way round.
        String two = "<w:p>" + comment(1, "Price") + run(" and ") + comment(2, "term") + "</w:p>";
        assertTrue(compare(docxWith(two, "word/comments.xml", commentsBy("1", "A", "One", "2", "B", "Two")),
                docxWith(two, "word/comments.xml", commentsBy("2", "B", "Two", "1", "A", "One")), "{}").isEmpty());
        assertFalse(compare(docxWith(two, "word/comments.xml", commentsBy("1", "A", "One", "2", "B", "Two")),
                docxWith(two, "word/comments.xml", commentsBy("1", "A", "Two", "2", "B", "One")), "{}").isEmpty(),
                "the comments' texts changed places");
    }

    // ---- Plan B round: drawing count, synthetic contracts, #3013 ----

    private static java.util.Set<String> kinds(List<DocxTextGuard.Loss> losses) {
        java.util.Set<String> out = new java.util.TreeSet<>();
        for (DocxTextGuard.Loss l : losses) out.add(l.kind());
        return out;
    }

    private List<DocxTextGuard.Loss> saved(String name) throws IOException {
        return compare(resource(name + ".before.docx"), resource(name + ".saved.docx"), "{}");
    }

    private static final String V = "xmlns:v=\"urn:schemas-microsoft-com:vml\" xmlns:o=\"urn:schemas-microsoft-com:office:office\"";

    /** An EQ field as Word 16 writes it: an enclosed character has no result at all, the others an empty one. */
    private static String equation(boolean separate, String... code) {
        StringBuilder out = new StringBuilder("<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>");
        for (String piece : code) out.append("<w:r><w:instrText xml:space=\"preserve\">").append(piece).append("</w:instrText></w:r>");
        return out + (separate ? "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>" : "") + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";
    }

    private static final String CIRCLED = equation(false, " eq \\o\\ac(", "\u25cb", ",", "\u7532", ")"), FRACTION = equation(true, " EQ \\f(1,2) ");

    private static String line(String... content) { return "<w:p>" + run("Item ") + String.join("", content) + run(" applies.") + "</w:p>"; }

    @Test void anEquationFieldWithoutAStoredResultThatIsGoneIsReported() throws IOException {
        // Word shows it all the same; the engine drops it on opening, so only the code tells that something is lost.
        for (String eq : List.of(CIRCLED, FRACTION, equation(false, " EQ \\r(3,x) "), equation(true, " EQ \\x(", "ab", ") "))) {
            assertEquals(java.util.Set.of("picture"), kinds(compare(line(eq), line(), "{}")), eq);
            assertFalse(compare(line(eq), line(run("\u2460")), "{}").isEmpty(), "written as words: " + eq);
            assertTrue(compare(line(eq), line(eq), "{}").isEmpty(), eq);
            String deleted = "<w:del w:id=\"1\" w:author=\"A\">" + eq.replace("instrText", "delInstrText") + "</w:del>";
            assertTrue(compare(line(deleted), line(deleted), "{}").isEmpty(), "deleted: " + eq);
        }
        // With or without an empty result part, or as one element, it is the same field.
        assertTrue(compare(line(equation(false, " EQ \\f(1,2) ")), line(FRACTION), "{}").isEmpty());
        assertTrue(compare(line("<w:fldSimple w:instr=\" EQ \\f(1,2) \"/>"), line(FRACTION), "{}").isEmpty());
        assertFalse(compare(line(CIRCLED, FRACTION), line(FRACTION), "{}").isEmpty(), "one of two");
        assertFalse(compare(p("Body.") + "<w:tbl><w:tr><w:tc>" + line(CIRCLED) + "</w:tc></w:tr></w:tbl>",
                p("Body.") + "<w:tbl><w:tr><w:tc>" + line() + "</w:tc></w:tr></w:tbl>", "{}").isEmpty(), "in a table");
    }

    @Test void aSymbolFieldWithoutAStoredResultThatIsGoneIsReported() throws IOException {
        for (boolean separate : new boolean[]{false, true}) for (String code : List.of(" SYMBOL 94 \\f &quot;Symbol&quot; \\h ", " SYMBOL 9746 \\u ")) {
            String symbol = equation(separate, code);
            assertFalse(compare(line(symbol), line(), "{}").isEmpty(), code);
            assertTrue(compare(line(symbol), line(symbol), "{}").isEmpty(), code);
        }
        String full = field("<w:r><w:instrText> SYMBOL 94 \\f &quot;Symbol&quot; </w:instrText></w:r>", "<w:r><w:sym w:font=\"Symbol\" w:char=\"F05E\"/></w:r>");
        assertTrue(compare(line(full), line(full), "{}").isEmpty());
    }

    @Test void anEquationOrSymbolFieldThatIsGoneFromACommentIsReported() throws IOException {
        String body = "<w:p>" + comment(1, "Price clause") + "</w:p>";
        for (String field : List.of(CIRCLED, FRACTION, equation(false, " SYMBOL 94 \\f &quot;Symbol&quot; "), equation(true, " SYMBOL 94 \\f &quot;Symbol&quot; "))) {
            String with = comments("Check").replace("</w:p>", field + "</w:p>");
            assertTrue(with.contains(field));
            assertFalse(compare(docxWith(body, "word/comments.xml", with), docxWith(body, "word/comments.xml", comments("Check")), "{}").isEmpty(), field);
            assertTrue(compare(docxWith(body, "word/comments.xml", with), docxWith(body, "word/comments.xml", with), "{}").isEmpty(), field);
        }
    }

    @Test void aDeletedEquationFieldThatComesBackIsReported() throws IOException {
        String deleted = "<w:del w:id=\"1\" w:author=\"A\">" + FRACTION.replace("instrText", "delInstrText") + "</w:del>";
        assertFalse(compare(line(deleted), line(FRACTION), "{}").isEmpty());
        assertFalse(compare(line(deleted), line(), "{}").isEmpty());
    }

    @Test void editingBesideOrDeletingAnEquationFieldIsNotHeldBack() throws IOException {
        // The editor shows characters for the code (docxFieldShown.js): they are in what the session touched.
        String shown = "Item \u2460 applies.";
        assertTrue(compare(line(CIRCLED), "<w:p>" + run("Item ") + CIRCLED + run(" applies now.") + "</w:p>", "{\"touched\":[\"" + shown + "\",\"Item \u2460 applies now.\"]}").isEmpty());
        assertTrue(compare(line(CIRCLED), line(), "{\"touched\":[\"" + shown + "\",\"Item  applies.\"]}").isEmpty(), "deleted by the user");
        // Editing another paragraph is no reason to lose it.
        assertFalse(compare(line(CIRCLED) + p("Other"), line() + p("Others"), "{\"touched\":[\"Other\",\"Others\"]}").isEmpty());
    }

    @Test void anEquationFieldWithAResultOrInsideAnotherCodeIsComparedAsBefore() throws IOException {
        String full = field("<w:r><w:instrText> EQ \\f(1,2) </w:instrText></w:r>", run("1/2"));
        assertTrue(compare(line(full), line(full), "{}").isEmpty());
        assertEquals(java.util.Set.of("text"), kinds(compare(line(full), line(), "{}")));
        assertTrue(compare(line(run("equal")), line(run("equal")), "{}").isEmpty());
    }

    @Test void oleEquationSavedAsANativeFormulaIsNotAPictureLost() throws IOException {
        // An Equation.3 object: its picture is only the preview. The engine saves it as m:oMath and drops the preview.
        String object = "<w:p><w:r><w:object " + V + "><v:shape><v:imagedata r:id=\"rId9\"/></v:shape><o:OLEObject r:id=\"rId9\"/></w:object></w:r></w:p>";
        String pict = "<w:p><w:r><w:pict " + V + "><v:shape><v:imagedata r:id=\"rId9\"/></v:shape><o:OLEObject r:id=\"rId9\"/></w:pict></w:r></w:p>";
        String formula = "<w:p><m:oMathPara xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\"><m:oMath/></m:oMathPara></w:p>";
        assertTrue(compare(p("E") + object, p("E") + formula, "{}").isEmpty());
        assertTrue(compare(p("E") + pict, p("E") + formula, "{}").isEmpty());
        // A VML picture with no OLE object is a picture.
        String vml = "<w:p><w:r><w:pict " + V + "><v:shape><v:imagedata r:id=\"rId9\"/></v:shape></w:pict></w:r></w:p>";
        assertEquals(java.util.Set.of("picture"), kinds(compare(p("E") + vml, p("E") + formula, "{}")));
    }

    // dev-board#3201: Word move-range marks around whole paragraphs (LibreOffice's tdf150166 sample) are pending
    // moves; the engine drops them on save while the paragraphs stay.
    private static final String MOVE_MARKS = "<w:customXmlMoveFromRangeStart w:id=\"4\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/>"
            + p("Moved clause") + "<w:customXmlMoveFromRangeEnd w:id=\"4\"/>"
            + "<w:customXmlMoveToRangeStart w:id=\"17\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p/><w:customXmlMoveToRangeEnd w:id=\"17\"/>";

    @Test void customXmlMoveMarksLostIsKindRevision() throws IOException {
        List<DocxTextGuard.Loss> lost = compare(p("Contract") + MOVE_MARKS, p("Contract") + p("Moved clause") + "<w:p/>", "{}");
        assertEquals(java.util.Set.of("revision"), kinds(lost));
        assertEquals(List.of(new DocxTextGuard.Loss("body", "", "", "revision")), lost);
        assertTrue(compare(p("Contract") + MOVE_MARKS, p("Contract") + MOVE_MARKS, "{}").isEmpty());
        assertTrue(compare(p("Contract") + p("Moved clause"), p("Contract") + MOVE_MARKS, "{}").isEmpty(), "marks added by the save are not a loss");
        assertTrue(compare(p("Contract") + MOVE_MARKS, p("Contract") + p("Moved clause") + "<w:p/>", "{\"revisionsResolved\":true}").isEmpty(),
                "accepting or rejecting every tracked change may remove them");
    }

    @Test void customXmlInsAndDelMarksLostIsKindRevision() throws IOException {
        String marks = "<w:customXmlInsRangeStart w:id=\"21\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/>" + p("Added clause")
                + "<w:customXmlInsRangeEnd w:id=\"21\"/><w:customXmlDelRangeStart w:id=\"22\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/><w:p/><w:customXmlDelRangeEnd w:id=\"22\"/>";
        assertEquals(java.util.Set.of("revision"), kinds(compare(p("Contract") + marks, p("Contract") + p("Added clause") + "<w:p/>", "{}")));
        assertTrue(compare(p("Contract") + marks, p("Contract") + marks, "{}").isEmpty());
    }

    // ---- dev-board#3201 review round 2: marks belong to a paragraph, per story and tag ----

    private static final String[] RANGE_FAMILIES = {"customXmlMoveFromRange", "customXmlMoveToRange", "customXmlInsRange", "customXmlDelRange"};

    /** A paragraph wrapped in one range of this family (Start before it, End after it, as Word writes them). */
    private static String ranged(String family, int id, String text) {
        return "<w:" + family + "Start w:id=\"" + id + "\" w:author=\"Synthetic Reviewer\" w:date=\"2026-01-01T00:00:00Z\"/>"
                + p(text) + "<w:" + family + "End w:id=\"" + id + "\"/>";
    }

    /** Leaves out the one element {@code tag} (e.g. customXmlMoveFromRangeEnd) from {@code xml}. */
    private static String without(String xml, String tag) {
        return xml.replaceAll("<w:" + tag + " [^>]*/>", "");
    }

    /**
     * A .docx whose {@code story} (body, header, footer, footnotes, endnotes, comments) holds {@code inner}
     * (paragraphs), after a body paragraph "Contract". The header holds {@code header} unless it is the story.
     */
    private Path inStory(String story, String inner, String header) throws IOException {
        Path out = dir.resolve("s" + (files++) + ".docx");
        String body = switch (story) {
            case "body" -> p("Contract") + inner;
            case "footnotes" -> "<w:p>" + run("Contract") + noteRef(2) + "</w:p>";
            case "endnotes" -> "<w:p>" + run("Contract") + "<w:r><w:endnoteReference w:id=\"2\"/></w:r></w:p>";
            case "comments" -> "<w:p>" + comment(1, "Contract") + "</w:p>";
            default -> p("Contract");
        };
        String sect = "<w:sectPr><w:headerReference w:type=\"default\" r:id=\"rId30\"/><w:footerReference w:type=\"default\" r:id=\"rId31\"/></w:sectPr>";
        String headerXml = story.equals("header") ? inner : header, footerXml = story.equals("footer") ? inner : p("Page");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "word/document.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><w:document " + W + "><w:body>" + body + sect + "</w:body></w:document>");
            put(zip, "word/_rels/document.xml.rels", "<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId30\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/header\" Target=\"header1.xml\"/>"
                    + "<Relationship Id=\"rId31\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer\" Target=\"footer1.xml\"/>"
                    + "</Relationships>");
            put(zip, "word/header1.xml", "<?xml version=\"1.0\"?><w:hdr " + W + ">" + headerXml + "</w:hdr>");
            put(zip, "word/footer1.xml", "<?xml version=\"1.0\"?><w:ftr " + W + ">" + footerXml + "</w:ftr>");
            if (story.equals("footnotes")) put(zip, "word/footnotes.xml", "<?xml version=\"1.0\"?><w:footnotes " + W + "><w:footnote w:id=\"2\">" + inner + "</w:footnote></w:footnotes>");
            if (story.equals("endnotes")) put(zip, "word/endnotes.xml", "<?xml version=\"1.0\"?><w:endnotes " + W + "><w:endnote w:id=\"2\">" + inner + "</w:endnote></w:endnotes>");
            if (story.equals("comments")) put(zip, "word/comments.xml", "<?xml version=\"1.0\"?><w:comments " + W + "><w:comment w:id=\"1\" w:author=\"C\">" + inner + "</w:comment></w:comments>");
        }
        return out;
    }

    private Path inStory(String story, String inner) throws IOException { return inStory(story, inner, p("Title")); }

    @Test void deletingAWholeParagraphWithRangeMarksIsNotARevisionLoss() throws IOException {
        // ITEM2_DELETE_WHOLE_PARA_GUARD
        String marked = ranged("customXmlMoveFromRange", 1, "Moved clause");
        assertTrue(compare(docx(p("Contract") + marked + p("End")), docx(p("Contract") + p("End")),
                "{\"removed\":[\"Moved clause\"]}").isEmpty());
        // Not reported by the session: the words are gone, and that is what is named (not the revision).
        assertEquals(java.util.Set.of("text"), kinds(compare(docx(p("Contract") + marked + p("End")), docx(p("Contract") + p("End")), "{}")));
    }

    @Test void marksAddedOfAnotherTagDoNotHideLostOnes() throws IOException {
        // ITEM3B: the MoveFrom marks go, the same save adds Ins marks around another paragraph.
        String before = p("Contract") + ranged("customXmlMoveFromRange", 1, "Moved") + p("Added");
        String after = p("Contract") + p("Moved") + ranged("customXmlInsRange", 99, "Added");
        assertEquals(List.of(new DocxTextGuard.Loss("body", "", "", "revision")), compare(docx(before), docx(after), "{}"));
    }

    @Test void marksAddedInAnotherStoryDoNotHideLostOnes() throws IOException {
        // ITEM3C: the body's MoveFrom marks go, the header gains a MoveFrom range.
        Path before = inStory("body", ranged("customXmlMoveFromRange", 1, "Moved"), p("Title"));
        Path after = inStory("body", p("Moved"), ranged("customXmlMoveFromRange", 1, "Title"));
        assertEquals(List.of(new DocxTextGuard.Loss("body", "", "", "revision")), compare(before, after, "{}"));
    }

    @Test void marksAddedAroundAnotherParagraphDoNotHideLostOnes() throws IOException {
        // ITEM3D: same story, same tag, another paragraph.
        String before = p("Contract") + ranged("customXmlMoveFromRange", 1, "A clause") + p("B clause");
        String after = p("Contract") + p("A clause") + ranged("customXmlMoveFromRange", 1, "B clause");
        assertEquals(List.of(new DocxTextGuard.Loss("body", "", "", "revision")), compare(docx(before), docx(after), "{}"));
    }

    @Test void revisionMarksLostInAHeaderNameTheHeader() throws IOException {
        Path before = inStory("header", ranged("customXmlMoveFromRange", 1, "Title"));
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "revision")), compare(before, inStory("header", p("Title")), "{}"));
    }

    @Test void marksInsideAFallbackAreNotCounted() throws IOException {
        // A compatibility copy: the save may drop the whole fallback; what Word shows (the choice) is unchanged.
        String mc = "<mc:AlternateContent xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\"><mc:Choice Requires=\"w14\">" + p("Shape text") + "</mc:Choice>";
        String before = p("Contract") + "<w:p><w:r>" + mc + "<mc:Fallback>" + ranged("customXmlMoveFromRange", 5, "Shape text") + "</mc:Fallback></mc:AlternateContent></w:r></w:p>";
        String after = p("Contract") + "<w:p><w:r>" + mc + "</mc:AlternateContent></w:r></w:p>";
        assertTrue(compare(docx(before), docx(after), "{}").isEmpty());
    }

    @Test void everyRangeMarkLostInEveryStoryIsNamedWithItsStory() throws IOException {
        int found = 0;
        for (String story : List.of("body", "header", "footnotes", "endnotes", "comments")) {
            for (String family : RANGE_FAMILIES) for (String end : List.of("Start", "End")) {
                String marked = p("Clause one") + ranged(family, 3, "Clause two");
                Path before = inStory(story, marked), after = inStory(story, without(marked, family + end));
                assertEquals(List.of(new DocxTextGuard.Loss(story, "", "", "revision")), compare(before, after, "{}"), story + " " + family + end);
                found++;
                // Kept, renumbered, or moved into the paragraph it wraps: no loss.
                assertTrue(compare(before, inStory(story, marked), "{}").isEmpty(), story + " " + family);
                assertTrue(compare(before, inStory(story, marked.replace("w:id=\"3\"", "w:id=\"41\"")), "{}").isEmpty(), story + " " + family + " id");
                String inside = p("Clause one") + "<w:p><w:" + family + "Start w:id=\"3\" w:author=\"Synthetic Reviewer\"/>" + run("Clause two")
                        + "<w:" + family + "End w:id=\"3\"/></w:p>";
                assertTrue(compare(before, inStory(story, inside), "{}").isEmpty(), story + " " + family + " inside");
                // An ordinary tracked insertion added by the save does not make up for them.
                String plusIns = without(marked, family + end).replace(p("Clause one"), "<w:p>" + ins("A", "Clause one") + "</w:p>");
                assertEquals(List.of(new DocxTextGuard.Loss(story, "", "", "revision")),
                        compare(before, inStory(story, plusIns), "{\"touched\":[\"Clause one\"]}").stream().filter(l -> l.kind().equals("revision")).toList(),
                        story + " " + family + end + " ins");
            }
        }
        assertEquals(40, found);
        // The footer is read the same way.
        String marked = ranged("customXmlInsRange", 3, "Page");
        assertEquals(List.of(new DocxTextGuard.Loss("footer", "", "", "revision")), compare(inStory("footer", marked), inStory("footer", p("Page")), "{}"));
    }

    @Test void acceptingOrRejectingEveryRevisionMayDropMarksAnywhere() throws IOException {
        Path before = inStory("header", ranged("customXmlMoveFromRange", 1, "Title"));
        assertTrue(compare(before, inStory("header", p("Title")), "{\"revisionsResolved\":true}").isEmpty());
    }

    @Test void pictureLostIsKindPicture() throws IOException {
        assertEquals(java.util.Set.of("picture"), kinds(compare(p("Figure 1") + "<w:p>" + PICTURE + "</w:p>", p("Figure 1"), "{}")));
    }

    @Test void smartArtWrittenInTheMainNamespaceThatIsGoneIsALoss() throws IOException {
        // smartart-relids-main-namespace: relIds with the drawingml main prefix instead of the diagram one.
        String art = "<w:p><w:r><w:drawing><wp:inline><a:graphic><a:graphicData><a:relIds r:dm=\"rId9\"/></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>";
        assertEquals(java.util.Set.of("picture"), kinds(compare(p("Chart") + art, p("Chart"), "{}")));
        assertTrue(compare(p("Chart") + art, p("Chart") + art, "{}").isEmpty());
    }

    @Test void lockedCanvasRewrittenAsWordShapesIsALoss() throws IOException {
        // fdo76249, tdf143476_lockedCanvas_position: the engine keeps the canvas but writes wpg/wps inside it, which Word does not draw.
        String lc = "xmlns:lc=\"http://schemas.openxmlformats.org/drawingml/2006/lockedCanvas\"";
        String wps = "xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\"";
        String before = "<w:p><w:r><w:drawing><wp:inline><a:graphic><a:graphicData><lc:lockedCanvas " + lc + "><a:sp/><a:cxnSp/></lc:lockedCanvas></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>";
        String after = before.replace("<a:sp/><a:cxnSp/>", "<wps:wsp " + wps + "/><wps:wsp " + wps + "/>");
        assertEquals(java.util.Set.of("picture"), kinds(compare(p("Canvas") + before, p("Canvas") + after, "{}")));
        // The same shapes outside a canvas count as shapes.
        String plain = "<w:p><w:r><w:drawing><wp:anchor><a:graphic><a:graphicData><wps:wsp " + wps + "/></a:graphicData></a:graphic></wp:anchor></w:drawing></w:r></w:p>";
        assertTrue(compare(p("Shape") + plain, p("Shape") + plain, "{}").isEmpty());
        assertFalse(compare(p("Shape") + plain, p("Shape"), "{}").isEmpty());
    }

    @Test void ordinaryContractsWithLinksSavedByTheEngineGoThrough() throws IOException {
        // Self-made contracts, each saved as-is by the r16 engine (0.99.1 page build, no edits). Field and element form.
        for (String kind : new String[]{"web", "mail", "bookmark"}) {
            for (String form : new String[]{"element", "field"}) {
                assertTrue(saved("link-" + kind + "-" + form).isEmpty(), kind + " " + form);
            }
        }
    }

    @Test void sameFolderFileLinkRewrittenByTheEngineIsALinkLoss() throws IOException {
        // The engine writes "附件1.docx" back as "file:///tmp/附件1.docx", the folder it loaded the file from.
        for (String kind : new String[]{"file", "filespace"}) {
            for (String form : new String[]{"element", "field"}) {
                assertEquals(java.util.Set.of("link"), kinds(saved("link-" + kind + "-" + form)), kind + " " + form);
            }
        }
    }

    @Test void ordinaryContractsWithPicturesSavedByTheEngineGoThrough() throws IOException {
        // A picture in the body, a floating seal picture, a seal drawn as a shape, and a logo in the header.
        for (String name : new String[]{"pic-body", "pic-seal", "pic-seal-shape", "pic-header-logo"}) {
            assertTrue(saved(name).isEmpty(), name);
        }
    }

    @Test void insertionDeletedAgainAndLostByTheEngineIsALoss() throws IOException {
        // #3013: words (or a paragraph mark) one author inserted and another, or the same one, deleted again, saved as-is
        // by the r16 engine. Built by frontend/tests/lowa-e2e/fixtures/untouched-text-docx.mjs (2cc821bf24), 15 cases.
        String[] names = {"ending a paragraph", "part of an insertion, ending a paragraph", "ending the file",
                "paragraphs added and deleted whole", "the paragraph end only added or only deleted",
                "empty paragraph added and deleted again", "in a table cell", "in a header, a footer and notes",
                "beside tracked formatting", "paragraphs before a table", "a note number, a tab and a break",
                "accept", "accept at the end", "reject", "reject at the end"};
        for (int i = 1; i <= 15; i++) {
            String name = String.format("again-%02d", i), what = name + " " + names[i - 1];
            assertTrue(compare(resource(name + ".before.docx"), resource(name + ".before.docx"), "{}").isEmpty(), what);
            java.util.Set<String> kinds = kinds(saved(name));
            assertFalse(kinds.isEmpty(), what);
            // Case 01: the same author's add-then-delete comes back as plain text. The words are all still there,
            // only no longer tracked, so it is a revision loss like the others.
            assertTrue(kinds.contains("revision"), what + " " + kinds);
        }
    }

    @Test void aTrackedReplacementSavedAsPlainTextIsARevisionLoss() throws IOException {
        // 0.100 shape samples (framePr, pPrChange): clause 3 deleted (20%) and re-inserted (5%) as whole paragraphs;
        // the engine saved both as plain text. Every word is still there, in order; only the tracking went.
        String mark = "<w:pPr>%s<w:rPr><w:%s w:id=\"2\" w:author=\"B\"/></w:rPr>%s</w:pPr>";
        String pPrChange = "<w:pPrChange w:id=\"3\" w:author=\"B\"><w:pPr><w:jc w:val=\"left\"/></w:pPr></w:pPrChange>";
        String old20 = "Clause 3: 20% of the price.", new5 = "Clause 3: 5% of the price.";
        for (boolean withPPrChange : new boolean[]{false, true}) {
            String jc = withPPrChange ? "<w:jc w:val=\"both\"/>" : "", change = withPPrChange ? pPrChange : "";
            String opened = p("Clause 2.") + "<w:p>" + mark.formatted(jc, "del", change) + del("B", old20) + "</w:p>"
                    + "<w:p>" + mark.formatted(jc, "ins", change) + ins("B", new5) + "</w:p>" + p("Clause 4.");
            String saved = p("Clause 2.") + p(old20) + p(new5) + p("Clause 4.");
            assertTrue(compare(opened, opened, "{}").isEmpty(), "pPrChange " + withPPrChange);
            assertEquals(java.util.Set.of("revision"), kinds(compare(opened, saved, "{}")), "pPrChange " + withPPrChange);
        }
    }

    @Test void paragraphMarkInsertedByOneAuthorAndDeletedByAnotherKeepsBoth() throws IOException {
        // again-06: the engine kept only the deletion, so Reject All would leave an empty paragraph.
        String both = "<w:p><w:pPr><w:rPr><w:ins w:id=\"1\" w:author=\"A\"/><w:del w:id=\"2\" w:author=\"B\"/></w:rPr></w:pPr></w:p>";
        String delOnly = "<w:p><w:pPr><w:rPr><w:del w:id=\"2\" w:author=\"B\"/></w:rPr></w:pPr></w:p>";
        assertTrue(compare(p("x") + both + p("y"), p("x") + both + p("y"), "{}").isEmpty());
        assertEquals(java.util.Set.of("revision"), kinds(compare(p("x") + both + p("y"), p("x") + delOnly + p("y"), "{}")));
    }

    // ---- a table of contents with chapter numbers before its page numbers ----

    /** A complex field whose code is written in these pieces, around this result. */
    private static String toc(String result, String... code) {
        StringBuilder pieces = new StringBuilder();
        for (String piece : code) pieces.append("<w:r><w:instrText xml:space=\"preserve\">").append(piece).append("</w:instrText></w:r>");
        return "<w:p>" + field(pieces.toString(), result) + "</w:p>";
    }

    private static final String SEQ = field("<w:r><w:instrText> SEQ chapter \\* ARABIC </w:instrText></w:r>", run("1"));
    private static final String WITH_CHAPTER = run("Ch 1") + SEQ + run("\"1"), NO_CHAPTER = run("Ch 1") + run("\"1");
    private static final String ENGINE_CODE = " TOC \\z \\o \"1-3\" \\u \\p \"\"\" \\h";

    @Test void tableOfContentsThatLosesItsChapterNumbersIsALoss() throws IOException {
        // tdf154319-ToC_with_s_and_d: the engine drops \s and with it the chapter number before every page number.
        String after = p("Title") + toc(NO_CHAPTER, ENGINE_CODE) + p("Body.");
        String code = " TOC \\o \"1-3\" \\h \\z \\u \\s chapter \\d \"\\\"\" ";
        List<String> before = List.of(
                toc(WITH_CHAPTER, code),
                toc(WITH_CHAPTER, " TOC \\o \"1-3\" \\", "s chap", "ter \\d \"\\\"\" "),
                toc(WITH_CHAPTER, " toc \\O \"1-3\" \\S chapter "),
                "<w:sdt><w:sdtPr><w:docPartObj><w:docPartGallery w:val=\"Table of Contents\"/></w:docPartObj></w:sdtPr><w:sdtContent>"
                        + toc(WITH_CHAPTER, code) + "</w:sdtContent></w:sdt>",
                "<w:p><w:fldSimple w:instr=\"" + code.replace("\"", "&quot;") + "\">" + WITH_CHAPTER + "</w:fldSimple></w:p>");
        for (String one : before) {
            List<DocxTextGuard.Loss> losses = compare(p("Title") + one + p("Body."), after, "{\"touched\":[\"Body.\"]}");
            assertEquals(java.util.Set.of("toc"), kinds(losses), one);
            assertEquals("body", losses.get(0).story());
            assertTrue(compare(p("Title") + one + p("Body."), p("Title") + one + p("Body, edited."), "{\"touched\":[\"Body, edited.\"]}").isEmpty(), one);
        }
    }

    @Test void tableOfContentsWithoutChapterNumbersIsNotHeldBack() throws IOException {
        String after = p("Title") + toc(NO_CHAPTER, ENGINE_CODE) + p("Body, edited.");
        for (String code : List.of(" TOC \\o \"1-3\" \\h \\z \\u ", " TOC \\o \"1-3\" \\d \"-\" ", " TOC \\t \"A \\\\s style,1\" \\h ")) {
            assertTrue(compare(p("Title") + toc(NO_CHAPTER, code) + p("Body."), after, "{\"touched\":[\"Body, edited.\"]}").isEmpty(), code);
        }
        // The user deleted the whole table.
        assertTrue(compare(p("Title") + toc(WITH_CHAPTER, " TOC \\s chapter ") + p("Body."), p("Title") + p("Body."),
                "{\"removed\":[\"Ch 11\\\"1\"]}").stream().noneMatch(l -> l.kind().equals("toc")));
    }

    // ---- headers and footers by type ----

    /** A .docx with one header and one footer per type; texts[i] goes into both parts of types[i]. */
    private Path sections(String[] types, String[] texts) throws IOException {
        StringBuilder refs = new StringBuilder(), rels = new StringBuilder("<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        Path out = dir.resolve("s" + (files++) + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            for (int i = 0; i < types.length; i++) for (String part : List.of("header", "footer")) {
                String id = part + i;
                refs.append("<w:").append(part).append("Reference w:type=\"").append(types[i]).append("\" r:id=\"").append(id).append("\"/>");
                rels.append("<Relationship Id=\"").append(id).append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/")
                        .append(part).append("\" Target=\"").append(id).append(".xml\"/>");
                String root = part.equals("header") ? "w:hdr" : "w:ftr";
                put(zip, "word/" + id + ".xml", "<" + root + " " + W + ">" + p(texts[i] + " " + part) + "</" + root + ">");
            }
            put(zip, "word/_rels/document.xml.rels", rels + "</Relationships>");
            put(zip, "word/settings.xml", "<w:settings " + W + "><w:evenAndOddHeaders/></w:settings>");
            put(zip, "word/document.xml", "<w:document " + W + "><w:body>" + p("Body.") + "<w:sectPr>" + refs + "<w:titlePg/></w:sectPr></w:body></w:document>");
        }
        return out;
    }

    @Test void headerOfAnUnknownTypeCountsAsShown() throws IOException {
        // 60293: w:type="odd" is not a type the format knows; the engine drops that header.
        Path before = sections(new String[]{"first", "even", "odd"}, new String[]{"First", "Even", "Odd"});
        Path after = sections(new String[]{"first", "even", "default"}, new String[]{"First", "Even", ""});
        List<DocxTextGuard.Loss> losses = compare(before, after, "{}");
        assertEquals(java.util.Set.of("header", "footer"), losses.stream().map(DocxTextGuard.Loss::story).collect(java.util.stream.Collectors.toSet()));
        assertTrue(compare(before, sections(new String[]{"first", "even", "default"}, new String[]{"First", "Even", "Odd"}), "{}").isEmpty());
    }

    @Test void editedFirstOddAndEvenHeadersAndFootersAreNotHeldBack() throws IOException {
        String[] types = {"first", "even", "default"}, texts = {"First", "Even", "Odd"};
        Path before = sections(types, texts);
        for (int i = 0; i < types.length; i++) {
            String[] edited = texts.clone();
            edited[i] += "x";
            assertTrue(compare(before, sections(types, edited), "{\"touched\":[\"" + edited[i] + " header\",\"" + edited[i] + " footer\"]}").isEmpty(), types[i]);
        }
    }
}
