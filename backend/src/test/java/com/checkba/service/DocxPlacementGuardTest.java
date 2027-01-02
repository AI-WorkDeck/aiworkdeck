// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** dev-board#2775: made-up files the way the engine writes them back. */
class DocxPlacementGuardTest {
    @TempDir Path directory;

    private static final String DATE = "<w:date w:fullDate=\"2026-01-02T00:00:00Z\"><w:dateFormat w:val=\"d.M.yyyy\"/></w:date>", TEXT = "<w:text/>";
    private static final String SHAPE = "<w:r><mc:AlternateContent><mc:Choice Requires=\"wps\"><w:drawing/></mc:Choice><mc:Fallback><w:pict/></mc:Fallback></mc:AlternateContent></w:r>";

    @ParameterizedTest @ValueSource(strings = {SHAPE, "<w:r><w:drawing/></w:r>", "<w:r><w:pict/></w:r>", "<w:r><w:object/></w:r>"})
    void aGraphicThatMovedIntoATextControlIsFound(String graphic) throws Exception {
        for (String kind : List.of(DATE, TEXT, "<w:text w:multiLine=\"1\"/>")) {
            assertEquals(List.of(moved("body")), compare(Map.of("document", graphic + control("1", kind, words())), Map.of("document", control("1", kind, words() + graphic))), kind);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"header", "footer", "footnotes", "endnotes"})
    void headersFootersAndNotesAreReadToo(String story) throws Exception {
        // Headers and footers are numbered afresh on every save.
        String was = story.endsWith("er") ? story + "1" : story, now = story.endsWith("er") ? story + "3" : story;
        assertEquals(List.of(moved(story)), compare(Map.of("document", "", was, SHAPE + control("1", TEXT, words())), Map.of("document", "", now, control("1", TEXT, words() + SHAPE))));
    }

    @Test void anOrdinaryControlWrittenAsAPlainTextOneIsFound() throws Exception {
        assertEquals(List.of(moved("body")), compare(Map.of("document", control("1", "", SHAPE)), Map.of("document", control("1", TEXT, SHAPE))));
    }

    @Test void aControlInsideAnotherIsJudgedByItself() throws Exception {
        String inner = control("2", TEXT, words());
        assertEquals(List.of(moved("body")), compare(Map.of("document", control("1", "", SHAPE + inner)), Map.of("document", control("1", "", control("2", TEXT, SHAPE)))));
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", control("1", "", inner + SHAPE))), "beside the inner one");
    }

    @Test void whatWasThereBeforeOrMayHoldAGraphicIsNoLoss() throws Exception {
        String odd = control("1", TEXT, SHAPE);
        assertEquals(List.of(), compare(Map.of("document", odd), Map.of("document", odd)), "in the original already");
        assertEquals(List.of(), compare(Map.of("document", "", "header1", odd), Map.of("document", "", "header1", odd, "header2", odd)), "one header written per section");
        assertEquals(List.of(moved("body")), compare(Map.of("document", odd + control("2", TEXT, words())), Map.of("document", odd + control("2", TEXT, SHAPE))), "another control");
        for (String kind : List.of("", "<w:picture/>", "<w:richText/>", "<w:rPr><w:text/></w:rPr>")) {
            assertEquals(List.of(), compare(Map.of("document", SHAPE), Map.of("document", control("1", kind, SHAPE))), kind);
        }
        assertEquals(List.of(), compare(Map.of("document", SHAPE + control("1", DATE, words())), Map.of("document", control("1", DATE, words()) + SHAPE)), "on the other side of it");
    }

    @Test void mailMergeSettingsThatAreGoneAreFound() throws Exception {
        String merge = "<w:mailMerge><w:mainDocumentType w:val=\"formLetters\"/><w:query w:val=\"SELECT * FROM Clients\"/></w:mailMerge>";
        var gone = List.of(new DocxTextGuard.Loss("settings", "", "", "mailMerge"));
        assertEquals(gone, compare(Map.of("document", "", "settings", merge), Map.of("document", "", "settings", "<w:zoom w:percent=\"100\"/>")));
        assertEquals(gone, compare(Map.of("document", "", "settings", "<w:mailMerge/>"), Map.of("document", "")));
        assertEquals(List.of(), compare(Map.of("document", "", "settings", merge), Map.of("document", "", "settings", merge)));
        assertEquals(List.of(), compare(Map.of("document", "", "settings", "<w:docVar w:name=\"mailMerge\" w:val=\"1\"/>"), Map.of("document", "")), "only a name");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", "", "settings", merge)));
    }

    @ParameterizedTest @ValueSource(strings = {"待定", "2027年  月  日", "Week #", "   2012./2013.T00:00:00Z", "2027-02-30T00:00:00Z", "2027-13-01T00:00:00Z", "2027-01-01", "0000-01-01T00:00:00Z", ""})
    void aDateControlWithoutAStandardDateIsFound(String value) throws Exception {
        String was = control("1", "<w:date/>", words()), now = control("1", "<w:date w:fullDate=\"" + value + "\"/>", words());
        assertEquals(List.of(broken("body")), compare(Map.of("document", was), Map.of("document", now)));
        assertEquals(List.of(broken("footer")), compare(Map.of("document", "", "footer1", was), Map.of("document", "", "footer2", now)));
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "in the original already");
    }

    @ParameterizedTest @ValueSource(strings = {"2027-01-01T00:00:00Z", "2028-02-29T23:59:59.5+08:00", "2027-01-01T00:00:00", "1899-12-30T00:00:00Z"})
    void aStandardDateIsNoLoss(String value) throws Exception {
        assertEquals(List.of(), compare(Map.of("document", control("1", "<w:date/>", words())), Map.of("document", control("1", "<w:date w:fullDate=\"" + value + "\"/>", words()))));
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", control("1", "<w:text/>", "<w:r><w:t>w:date w:fullDate=\"待定\"</w:t></w:r>"))), "only words");
    }

    @Test void aControlInsideAPlainTextOneIsFound() throws Exception {
        String was = control("1", TEXT, words()), now = control("1", TEXT, "<w:r/>" + control("1", "", words()));
        var nested = List.of(new DocxTextGuard.Loss("body", "", "", "control"));
        assertEquals(nested, compare(Map.of("document", was), Map.of("document", now)));
        assertEquals(nested, compare(Map.of("document", was.replace("<w:id w:val=\"1\"/>", "")), Map.of("document", now.replace("<w:id w:val=\"1\"/>", ""))), "without ids, as in the public sample");
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "control")), compare(Map.of("document", "", "header1", was), Map.of("document", "", "header2", now)));
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "in the original already");
        for (String kind : List.of("", "<w:richText/>", "<w:group/>", "<w:docPartObj/>")) {
            assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", control("1", kind, control("2", TEXT, words()) + control("3", DATE, words())))), "ordinary nesting " + kind);
        }
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", was + control("2", TEXT, words()))), "side by side");
    }

    private static String paragraph(String properties) { return "<w:p><w:pPr>" + properties + "</w:pPr><w:r><w:t>Annex</w:t></w:r></w:p>"; }

    private static String table(String first, String second) {
        return "<w:tbl><w:tblPr><w:tblpPr w:vertAnchor=\"text\"/></w:tblPr><w:tr><w:tc><w:tcPr/>" + first + "</w:tc><w:tc>" + second + "</w:tc></w:tr></w:tbl>";
    }

    @Test void aFramedParagraphWrittenIntoTheTableBelowItIsFound() throws Exception {
        String framed = paragraph("<w:framePr w:w=\"9000\" w:hSpace=\"180\" w:wrap=\"around\" w:y=\"1\"/>"), cell = paragraph("");
        String was = framed + table(cell, cell), now = table(framed + cell, cell);
        var boxed = List.of(new DocxTextGuard.Loss("body", "", "", "frame"));
        assertEquals(boxed, compare(Map.of("document", was), Map.of("document", now)));
        assertEquals(boxed, compare(Map.of("document", now + was), Map.of("document", now + now)), "one more than before");
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "frame")), compare(Map.of("document", "", "header1", was), Map.of("document", "", "header2", now)));
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "in the original already");
        assertEquals(List.of(), compare(Map.of("document", "", "header1", now), Map.of("document", "", "header1", now, "header2", now)), "one header written per section");
        assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", was)), "above the table");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", table(cell, cell) + framed)), "below it");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", table(cell, framed))), "another cell");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", table(paragraph("<w:pPrChange w:id=\"1\"><w:pPr><w:framePr/></w:pPr></w:pPrChange>"), cell))), "only before a tracked change");
        String further = table(cell + framed + framed, cell);
        assertEquals(boxed, compare(Map.of("document", further), Map.of("document", now)), "the original had more of them, none at the head of the cell");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", further)), "not at the head of the cell");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", table("<w:p/>" + framed, cell))), "after an empty paragraph");
    }

    @Test void aParagraphWrittenWithTwoFramesIsFound() throws Exception {
        String frame = "<w:framePr w:w=\"5103\" w:h=\"1565\" w:hRule=\"exact\" w:x=\"6345\" w:y=\"2225\"/>", former = "<w:pPrChange w:id=\"1\"><w:pPr>" + frame + "</w:pPr></w:pPrChange>";
        String was = paragraph(frame), now = paragraph(frame + "<w:rPr/>" + frame);
        var framed = List.of(new DocxTextGuard.Loss("body", "", "", "frame"));
        assertEquals(framed, compare(Map.of("document", was + was), Map.of("document", was + now)));
        assertEquals(framed, compare(Map.of("document", now + was), Map.of("document", now + now)), "one more than before");
        assertEquals(List.of(new DocxTextGuard.Loss("footer", "", "", "frame")), compare(Map.of("document", "", "footer1", was), Map.of("document", "", "footer2", now)));
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "in the original already");
        assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", was + was + paragraph(frame + former))), "one each, and one before a tracked change");
    }

    @ParameterizedTest @ValueSource(strings = {"<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>", "<w:fldSimple w:instr=\"PAGE\"/>", "<w:hyperlink/>", "<w:r><w:footnoteReference w:id=\"2\"/></w:r>", "<w:r><w:endnoteReference w:id=\"2\"/></w:r>", "<m:oMath xmlns:m=\"m\"/>"})
    void anOrdinaryControlWithMoreThanTextWrittenAsAPlainTextOneIsFound(String inside) throws Exception {
        String was = control("1", "", words() + inside), now = control("1", TEXT, words() + inside);
        assertEquals(List.of(new DocxTextGuard.Loss("body", "", "", "control")), compare(Map.of("document", was), Map.of("document", now)));
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "control")), compare(Map.of("document", "", "header1", was), Map.of("document", "", "header2", now)));
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "in the original already");
        assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", was)), "still an ordinary one");
        assertEquals(List.of(), compare(Map.of("document", control("1", "", words())), Map.of("document", control("1", TEXT, "<w:p><w:r><w:tab/><w:br/></w:r>" + words() + "</w:p>"))), "nothing but text");
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", control("1", TEXT, words()) + inside)), "beside it");
    }

    @ParameterizedTest @ValueSource(strings = {"<w:dropDownList/>", "<w:comboBox/>", TEXT, DATE, "<w:dataBinding w:xpath=\"x\" w:storeItemID=\"{1}\"/><w:dropDownList/>"})
    void aBookmarkWithOneEndInAControlOfWordsIsFound(String kind) throws Exception {
        String start = "<w:bookmarkStart w:id=\"7\" w:name=\"Test\"/>", end = "<w:bookmarkEnd w:id=\"7\"/>";
        String outside = start + control("1", kind, words()) + end, inside = control("1", kind, start + words() + end);
        String ends = start + control("1", kind, words() + end), starts = control("1", kind, start + words()) + end;
        var broken = List.of(new DocxTextGuard.Loss("body", "", "", "control"));
        for (String was : List.of(outside, inside, words())) for (String now : List.of(ends, starts, start + control("2", "", control("1", kind, words() + end))))
            assertEquals(broken, compare(Map.of("document", was), Map.of("document", now)));
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "control")), compare(Map.of("document", "", "header1", outside), Map.of("document", "", "header2", ends)));
        assertEquals(List.of(), compare(Map.of("document", ends), Map.of("document", ends)), "in the original already");
        for (String other : List.of("", "<w:richText/>", "<w:picture/>", "<w:docPartObj/>", "<w:dataBinding w:xpath=\"x\" w:storeItemID=\"{1}\"/>")) {
            String half = start + control("3", other, words() + end);
            assertEquals(List.of(), compare(Map.of("document", outside), Map.of("document", half + control("1", kind, words()))), "Word opens it with one end in " + other);
            assertEquals(broken, compare(Map.of("document", half), Map.of("document", ends)), "the control before was " + other);
        }
        for (String now : List.of(outside, inside)) assertEquals(List.of(), compare(Map.of("document", words()), Map.of("document", now)), "both ends on one side");
    }

    @Test void theMarkOfACommentThatIsNotThereIsFound() throws Exception {
        String one = "<w:r><w:commentReference w:id=\"1\"/></w:r>", other = "<w:r><w:commentReference w:id=\"2\"/></w:r>";
        String comments = "<w:comment w:id=\"1\" w:author=\"A\"/>", both = comments + "<w:comment w:author=\"A\" w:id=\"2\"/>";
        var orphan = List.of(new DocxTextGuard.Loss("body", "", "", "commentRef"));
        assertEquals(orphan, compare(Map.of("document", one, "comments", comments), Map.of("document", one + other, "comments", comments)));
        assertEquals(orphan, compare(Map.of("document", one, "comments", comments), Map.of("document", one)), "no comments at all");
        assertEquals(List.of(), compare(Map.of("document", one, "comments", comments), Map.of("document", one + other, "comments", both)), "a comment the user added");
        assertEquals(List.of(), compare(Map.of("document", one), Map.of("document", other)), "in the original already, under another number");
    }

    private static final String BARS = "<c:barChart><c:ser/><c:axId w:val=\"1\"/></c:barChart><c:catAx/><c:valAx/>", PIE = "<c:pie3DChart/>", EMPTY = "<c:spPr/>";

    /** A document with these charts, in this order. */
    private static Map<String, String> charts(String... plots) {
        Map<String, String> parts = new java.util.LinkedHashMap<>();
        StringBuilder body = new StringBuilder(), rels = new StringBuilder();
        for (int i = 0; i < plots.length; i++) {
            body.append("<w:r><w:drawing><c:chart xmlns:c=\"http://schemas.openxmlformats.org/drawingml/2006/chart\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" r:id=\"rId").append(i).append("\"/></w:drawing></w:r>");
            rels.append("<Relationship Id=\"rId").append(i).append("\" Type=\"t/chart\" Target=\"").append(i % 2 == 0 ? "charts/" : "/word/charts/").append("chart").append(i).append(".xml\"/>");
            parts.put("charts/chart" + i, "<c:chart xmlns:c=\"c\"><c:plotArea>" + plots[i] + "</c:plotArea></c:chart>");
        }
        parts.put("document", body.toString());
        parts.put("_rels/document.xml.rels", rels.toString());
        return parts;
    }

    @Test void aChartWithoutItsTypeIsFound() throws Exception {
        var emptied = List.of(new DocxTextGuard.Loss("body", "", "", "chart"));
        assertEquals(emptied, compare(charts(BARS), charts(EMPTY)));
        assertEquals(emptied, compare(charts(PIE, BARS), charts(PIE, EMPTY)), "the second of two");
        assertEquals(emptied, compare(charts(EMPTY, BARS), charts(EMPTY, EMPTY)), "one was empty before");
        assertEquals(emptied, compare(charts(PIE), charts(PIE, EMPTY)));
        assertEquals(List.of(), compare(charts(BARS, PIE), charts(BARS, PIE)), "ordinary charts");
        assertEquals(List.of(), compare(charts(EMPTY), charts(EMPTY)), "empty in the original already");
        assertEquals(List.of(), compare(charts(BARS, PIE), charts(PIE)), "a chart the user deleted");
    }

    private static final String GRADIENT = "<v:fill color2=\"#aaa\" type=\"gradient\"/>", SHADOW = "<v:shadow on=\"t\" color=\"#4d4d4d\"/>";
    private static final String BARE = "stroked=\"f\"", WHITE = "fillcolor=\"white\" stroked=\"f\"", PLAIN = "<v:fill color2=\"#aaaaaa\"/>";

    @Test void whiteWordArtThatLostWhatMadeItVisibleIsFound() throws Exception {
        var unseen = List.of(new DocxTextGuard.Loss("body", "", "", "wordArt"));
        String now = art(WHITE, PLAIN, "My text");
        for (String by : List.of(GRADIENT, SHADOW, GRADIENT + SHADOW, "<v:fill type=\"gradientRadial\"/>", "<v:fill type=\"pattern\"/>")) {
            for (String white : List.of(BARE, WHITE, "fillcolor=\"#FFF\" stroked=\"false\"", "fillcolor=\"white [3212]\" stroked=\"f\"")) {
                assertEquals(unseen, compare(Map.of("document", art(white, by, "My text&#xA;")), Map.of("document", now)), white + by);
            }
        }
        assertEquals(unseen, compare(Map.of("document", art("", "<v:stroke on=\"f\"/>" + SHADOW, "My text")), Map.of("document", now)), "no outline, said in an element");
        assertEquals(unseen, compare(Map.of("document", art("filled=\"f\" stroked=\"f\"", SHADOW, "My text")), Map.of("document", art("filled=\"f\" stroked=\"f\"", "", "My text"))), "only its shadow");
        assertEquals(unseen, compare(Map.of("document", art(BARE, GRADIENT, "My text") + art(BARE, "", "My text")), Map.of("document", now + now)), "beside one not seen before");
        assertEquals(List.of(new DocxTextGuard.Loss("header", "", "", "wordArt")),
                compare(Map.of("document", "", "header1", art(BARE, SHADOW, "Draft")), Map.of("document", "", "header1", art(WHITE, PLAIN, "Draft"), "header2", art(WHITE, PLAIN, "Draft"))));
    }

    @Test void wordArtThatCanBeSeenOrWasNotSeenBeforeIsNoLoss() throws Exception {
        String was = art(BARE, GRADIENT + SHADOW, "My text"), now = art(WHITE, PLAIN, "My text");
        for (String seen : List.of(art("fillcolor=\"white\" stroked=\"t\"", PLAIN, "My text"), art("fillcolor=\"white\"", PLAIN, "My text"), art(WHITE, GRADIENT, "My text"), art(WHITE, PLAIN + SHADOW, "My text"),
                art("fillcolor=\"#aaa\" stroked=\"f\"", "", "My text"), art(WHITE, "<v:fill color=\"red\"/>", "My text"))) {
            assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", seen)), "saved as " + seen);
        }
        for (String other : List.of(art("", SHADOW, "My text"), art("fillcolor=\"yellow\" stroked=\"f\"", GRADIENT + SHADOW, "My text"), art(BARE, "<v:shadow color=\"#868686\"/>", "My text"), art(BARE, GRADIENT, "Other"))) {
            assertEquals(List.of(), compare(Map.of("document", other), Map.of("document", now)), "opened as " + other);
        }
        assertEquals(List.of(), compare(Map.of("document", now), Map.of("document", now)), "not seen in the original");
        assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", "")), "deleted");
        assertEquals(List.of(), compare(Map.of("document", "", "header1", now, "header2", was), Map.of("document", "", "header1", now, "header2", was, "header3", now)), "one header written per section");
        assertEquals(List.of(), compare(Map.of("document", was), Map.of("document", "<v:shape stroked=\"f\"><v:textbox>" + was + "</v:textbox></v:shape>")), "inside another shape");
    }

    @Test void aFileThatCannotBeReadIsLeftToTheOtherCheck() throws Exception {
        Path broken = Files.writeString(directory.resolve("broken.docx"), "not a zip");
        assertEquals(List.of(), DocxPlacementGuard.compare(broken, broken));
        assertEquals(List.of(), compare(Map.of("document", ""), Map.of("document", control("1", TEXT, SHAPE) + "<w:p>")));
    }

    // ---- helpers ----

    private static DocxTextGuard.Loss moved(String story) { return new DocxTextGuard.Loss(story, "", "", "control"); }

    private static DocxTextGuard.Loss broken(String story) { return new DocxTextGuard.Loss(story, "", "", "date"); }

    private static String art(String look, String inside, String words) {
        return "<w:r><w:pict><v:shape type=\"#_x0000_t136\" " + look + ">" + inside + "<v:textpath on=\"t\" string=\"" + words + "\"/></v:shape></w:pict></w:r>";
    }

    private static String words() { return "<w:r><w:t>2 January 2026</w:t></w:r>"; }

    private static String control(String id, String kind, String content) {
        return "<w:sdt><w:sdtPr><w:id w:val=\"" + id + "\"/>" + kind + "</w:sdtPr><w:sdtContent>" + content + "</w:sdtContent></w:sdt>";
    }

    private int made;

    private List<DocxTextGuard.Loss> compare(Map<String, String> before, Map<String, String> after) throws Exception {
        return DocxPlacementGuard.compare(file(before), file(after));
    }

    private Path file(Map<String, String> parts) throws Exception {
        Path path = directory.resolve(made++ + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new ZipEntry("word/" + part.getKey() + (part.getKey().endsWith(".rels") ? "" : ".xml")));
                zip.write(("<w:x xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\" xmlns:v=\"urn:schemas-microsoft-com:vml\">"
                        + part.getValue() + "</w:x>").getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return path;
    }
}
