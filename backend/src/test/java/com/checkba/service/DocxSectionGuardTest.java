// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2775: a save that changes the sections of a Word file is seen, and other ways of writing the same are not. */
class DocxSectionGuardTest {
    private static final String NS = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"";
    private static final String A4 = "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>", LAND = "<w:pgSz w:w=\"16838\" w:h=\"11906\" w:orient=\"landscape\"/>";
    private static final String PAGE = "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r><w:r><w:fldChar w:fldCharType=\"separate\"/></w:r><w:r><w:t>%s</w:t></w:r><w:r><w:fldChar w:fldCharType=\"end\"/></w:r>";

    @TempDir Path directory;
    private int files;

    // ---- what must be seen

    @Test void fewerSections() throws Exception {
        assertEquals(List.of("sections: 3 -> 1"), changes(file(A4, LAND, A4), file(A4)));
        assertEquals(List.of("sections: 1 -> 2"), changes(file(A4), file(A4, A4)));
    }

    @Test void anotherOrientationOrPaper() throws Exception {
        assertEquals(List.of("section 2 paper: 16838x11906 -> 11906x16838"), changes(file(A4, LAND, A4), file(A4, A4, A4)));
        assertEquals(List.of("section 1 paper: 11906x16838 -> 12240x15840"), changes(file(A4), file("")));
    }

    @Test void anotherStart() throws Exception {
        assertEquals(List.of("section 2 starts: continuous -> nextPage"), changes(file(A4, type("continuous") + A4), file(A4, A4)));
        assertEquals(List.of("section 2 starts: nextPage -> continuous"), changes(file(A4, A4), file(A4, type("continuous") + A4)));
        assertEquals(List.of("section 2 starts: nextColumn -> nextPage"), changes(file(A4, type("nextColumn") + A4), file(A4, A4)));
        assertEquals(List.of("section 2 starts: oddPage -> continuous"), changes(file(A4, type("oddPage") + A4), file(A4, type("continuous") + A4)));
        assertEquals(List.of("section 2 starts: oddPage -> evenPage"), changes(file(A4, type("oddPage") + A4), file(A4, type("evenPage") + A4)));
    }

    @Test void headersOfAnotherSection() throws Exception {
        String[] parts = {"h1", say("Contract"), "h2", say("Annex")};
        Path original = file(parts, head("default", "h1") + A4, head("default", "h2") + A4);
        assertEquals(List.of("section 2 header default", "section 2 header even", "section 2 header first"), changes(original, file(parts, head("default", "h1") + A4, A4)), "taken over from the section before");
        assertEquals(List.of("section 1 header default", "section 1 header even", "section 1 header first"), changes(original, file(parts, A4, head("default", "h2") + A4)), "gone");
        Path inherits = file(parts, head("default", "h1") + A4, A4);
        assertEquals(List.of("section 2 header default", "section 2 header even", "section 2 header first"), changes(inherits, file(new String[]{"h1", say("Contract"), "h2", say("")}, head("default", "h1") + A4, head("default", "h2") + A4)), "no longer taken over");
        assertEquals(List.of("section 2 header default", "section 2 header even", "section 2 header first"), changes(inherits, file(new String[]{"h1", say("Contract"), "h2", say("Contract Contract")}, head("default", "h1") + A4, head("default", "h2") + A4)), "two sections that showed one header show two");
        assertEquals(List.of("section 2 footer default", "section 2 footer even", "section 2 footer first"), changes(file(new String[]{"f1", PAGE.formatted("1")}, A4, foot("default", "f1") + A4), file(A4, A4)));
    }

    @Test void aFirstPageOfItsOwn() throws Exception {
        String[] parts = {"h1", say("Contract"), "h2", say("Cover")};
        String both = head("default", "h1") + head("first", "h2");
        assertEquals(List.of("section 1 header first"), changes(file(parts, both + A4 + "<w:titlePg/>"), file(parts, both + A4)));
        assertEquals(List.of("section 1 header first"), changes(file(parts, both + A4), file(parts, both + A4 + "<w:titlePg/>")));
        assertEquals(List.of("section 1 header first"), changes(file(parts, both + A4 + "<w:titlePg/>"), file(parts, head("default", "h1") + head("first", "h1") + A4 + "<w:titlePg/>")), "the cover has the ordinary header");
    }

    @Test void anImagedataThatNamesNoPicture() throws Exception {
        String empty = "<w:r><w:pict xmlns:v=\"v\" xmlns:o=\"o\"><v:imagedata o:title=\"\"/></w:pict></w:r>", picture = "<w:r><w:pict xmlns:v=\"v\"><v:imagedata r:id=\"i\"/></w:pict></w:r>";
        String[] now = {"f1", say("Page"), "f2", say("Page")}, sections = {foot("default", "f1") + A4, foot("default", "f2") + A4};
        assertEquals(List.of(), changes(file(new String[]{"f1", say("Page") + empty, "f2", say("Page")}, sections), file(now, sections)), "WPS writes it in every text box");
        assertEquals(List.of("section 1 footer default", "section 1 footer even", "section 1 footer first"), changes(file(new String[]{"f1", say("Page") + picture, "f2", say("Page")}, sections), file(now, sections)));
    }

    @Test void evenPagesOfTheirOwn() throws Exception {
        String[] parts = {"h1", say("Odd"), "h2", say("Even")}, both = {"h1", say("Odd"), "h2", say("Even"), "settings", "<w:evenAndOddHeaders/>"};
        String refs = head("default", "h1") + head("even", "h2") + A4;
        assertEquals(List.of("section 1 header even"), changes(file(both, refs), file(parts, refs)));
        assertEquals(List.of("section 1 header even"), changes(file(parts, refs), file(both, refs)));
        assertEquals(List.of("section 1 header even"), changes(file(both, refs), file(both, head("default", "h1") + A4)));
    }

    @Test void pageNumbers() throws Exception {
        assertEquals(List.of("section 2 page number start: 1 -> null"), changes(file(A4, A4 + numbers("w:start=\"1\"")), file(A4, A4)));
        assertEquals(List.of("section 2 page number start: null -> 1"), changes(file(A4, A4), file(A4, A4 + numbers("w:start=\"1\""))));
        assertEquals(List.of("section 1 page number start: 1 -> 2"), changes(file(A4 + numbers("w:start=\"1\"")), file(A4 + numbers("w:start=\"2\""))));
        assertEquals(List.of("section 1 page number format: lowerRoman -> decimal"), changes(file(A4 + numbers("w:fmt=\"lowerRoman\"")), file(A4)));
        assertEquals(List.of("section 1 page number format: decimal by heading 1 colon -> decimal"), changes(file(A4 + numbers("w:chapStyle=\"1\" w:chapSep=\"colon\"")), file(A4)));
    }

    @Test void anotherNumberOfColumns() throws Exception {
        assertEquals(List.of("section 2 columns: 2 -> 1"), changes(file(A4, A4 + "<w:cols w:num=\"2\"/>"), file(A4, A4)));
        assertEquals(List.of("section 1 columns: 1 -> 3"), changes(file(A4), file(A4 + "<w:cols w:num=\"3\" w:space=\"720\"/>")));
        assertEquals(List.of("section 1 columns: 2 -> 1"), changes(file(A4 + UNEQUAL), file(A4 + "<w:cols w:space=\"720\"/>")));
    }

    @Test void otherMargins() throws Exception {
        assertEquals(List.of("section 2 margin gutter: 567 -> 0", "section 2 margin left: 720 -> 1440"), changes(file(A4, A4 + margins(1440, 720, 567)), file(A4, A4 + margins(1440, 1440, 0))));
        assertEquals(List.of("section 1 margin top: -1440 -> 1440"), changes(file(A4 + margins(-1440, 720, 0)), file(A4 + margins(1440, 720, 0))));
        assertEquals(List.of("section 1 mirrored margins: on -> null"), changes(file(new String[]{"settings", "<w:mirrorMargins/>"}, A4), file(A4)));
        String far = "<w:pgMar w:top=\"1440\" w:header=\"708\"/>", near = "<w:pgMar w:top=\"1440\" w:header=\"0\"/>", header = head("default", "h1");
        assertEquals(List.of("section 1 margin header: 708 -> 0"), changes(file(new String[]{"h1", say("Contract")}, header + A4 + far), file(new String[]{"h1", say("Contract")}, header + A4 + near)));
        assertEquals(List.of(), changes(file(A4 + far), file(A4 + near)), "no header there");
        assertEquals(List.of(), changes(file(A4 + margins(1440, 1440, 0)), file(A4 + margins(1418, 1440, 0))), "rounded");
        assertEquals(List.of(), changes(file(A4), file(A4 + margins(1440, 1440, 0))), "none given");
    }

    @Test void theRestOfThePageSetup() throws Exception {
        String borders = "<w:pgBorders w:offsetFrom=\"page\"><w:top w:val=\"single\" w:sz=\"4\"/><w:left w:val=\"nil\"/></w:pgBorders>";
        assertEquals(List.of("section 1 top border: single -> null"), changes(file(A4 + borders), file(A4)));
        assertEquals(List.of("section 1 text direction: tbRl -> null"), changes(file(A4 + "<w:textDirection w:val=\"tbRl\"/>"), file(A4)));
        assertEquals(List.of("section 1 vertical alignment: center -> null"), changes(file(A4 + "<w:vAlign w:val=\"center\"/>"), file(A4)));
        assertEquals(List.of("section 1 grid: lines -> linesAndChars"), changes(file(A4 + "<w:docGrid w:type=\"lines\" w:linePitch=\"312\"/>"), file(A4 + "<w:docGrid w:type=\"linesAndChars\" w:linePitch=\"312\"/>")));
        assertEquals(List.of("section 1 line numbers: 5 -> null"), changes(file(A4 + "<w:lnNumType w:countBy=\"5\"/>"), file(A4)));
        assertEquals(List.of(), changes(file(A4 + "<w:docGrid w:linePitch=\"312\"/><w:textDirection w:val=\"lrTb\"/><w:vAlign w:val=\"top\"/><w:bidi w:val=\"0\"/><w:pgBorders><w:top w:val=\"none\"/></w:pgBorders>"), file(A4)));
    }
    private static String margins(int top, int left, int gutter) { return "<w:pgMar w:top=\"" + top + "\" w:left=\"" + left + "\" w:gutter=\"" + gutter + "\"/>"; }

    @Test void columnBreaksGone() throws Exception {
        String words = say("One"), line = "<w:r><w:br/></w:r>", column = "<w:r><w:br w:type=\"column\"/></w:r>";
        assertEquals(List.of("column breaks: 2 -> 1"), changes(body(words + column + words + column), body(words + column + words)));
        assertEquals(List.of("column breaks: 1 -> 0"), changes(body(words + column + words), body(words + line + words)));
        assertEquals(List.of(), changes(body(words + line + words + column), body(words + words + column)), "line breaks are for the words check");
    }

    @Test void aPageBreakAtTheEndOfASectionGone() throws Exception {
        String words = say("One"), page = "<w:r><w:br w:type=\"page\"/></w:r>", next = "<w:p>" + words + "</w:p><w:sectPr>" + type("continuous") + A4 + "</w:sectPr>";
        String ends = "<w:p><w:pPr><w:sectPr>" + A4 + "</w:sectPr></w:pPr>";
        assertEquals(List.of("section 1 page break at its end: on -> null", "page breaks: 1 -> 0"), changes(text(ends + page + "</w:p>" + next), text(ends + "</w:p>" + next)));
        assertEquals(List.of("section 1 page break at its end: on -> null", "page breaks: 1 -> 0"), changes(text(ends + words + page + "</w:p>" + next), text(ends + words + "</w:p>" + next)));
        assertEquals(List.of(), changes(text(ends + words + "</w:p>" + next), text(ends + words + page + "</w:p>" + next)), "the editor writes some of its own");
        assertEquals(List.of("page breaks: 1 -> 0"), changes(text(ends + page + words + "</w:p>" + next), text(ends + words + "</w:p>" + next)), "one with words behind it is not a section's end");
    }

    @Test void pageBreaksGone() throws Exception {
        String page = "<w:r><w:br w:type=\"page\"/></w:r>", words = say("One"), p = "<w:p>", end = "</w:p>", last = "<w:sectPr>" + A4 + "</w:sectPr>";
        String before = "<w:p><w:pPr><w:pageBreakBefore/></w:pPr>", not = "<w:p><w:pPr><w:pageBreakBefore w:val=\"0\"/></w:pPr>";
        assertEquals(List.of("page breaks: 2 -> 1"), changes(text(p + page + end + p + page + words + end + last), text(p + end + p + page + words + end + last)));
        assertEquals(List.of("page breaks: 1 -> 0"), changes(text(before + words + end + last), text(p + words + end + last)));
        assertEquals(List.of(), changes(text(before + words + end + last), text(p + page + words + end + last)), "said another way");
        assertEquals(List.of(), changes(text(not + words + end + last), text(p + words + end + last)), "none to begin with");
        assertEquals(List.of(), changes(text(p + words + end + last), text(p + page + words + end + last)), "the editor writes some of its own");
        String former = "<w:p><w:pPr><w:pPrChange w:id=\"1\" w:author=\"A\"><w:pPr><w:pageBreakBefore/></w:pPr></w:pPrChange></w:pPr>";
        assertEquals(List.of(), changes(text(former + words + end + last), text(p + words + end + last)), "what a paragraph was set to before a tracked change");
        String deleted = "<w:del w:id=\"1\" w:author=\"A\">" + page + "</w:del>";
        assertEquals(List.of("deleted page breaks: 1 -> 0"), changes(text(p + deleted + words + end + last), text(p + page + words + end + last)), "back in the text");
        assertEquals(List.of(), changes(text(p + deleted + words + end + last), text(p + deleted + words + end + last)));
    }

    // ---- what must not be

    @Test void theSameColumnsWrittenAnotherWay() throws Exception {
        assertEquals(List.of(), changes(file(A4 + "<w:cols w:space=\"720\"/>"), file(A4)));
        assertEquals(List.of(), changes(file(A4 + "<w:cols w:num=\"2\"/>"), file(A4 + "<w:cols w:num=\"2\" w:space=\"720\" w:equalWidth=\"true\" w:sep=\"false\"/>")));
        assertEquals(List.of(), changes(file(A4 + UNEQUAL), file(A4 + UNEQUAL.replace("<w:cols ", "<w:cols w:num=\"2\" "))));
        assertEquals(List.of(), changes(file(A4 + "<w:cols w:num=\"1\" w:equalWidth=\"0\"><w:col w:w=\"9000\"/></w:cols>"), file(A4)));
    }

    @Test void anOddOrEvenPageStartThatBecomesTheNextPageIsLetThrough() throws Exception {
        assertEquals(List.of(), changes(file(A4, type("oddPage") + A4, type("evenPage") + A4), file(A4, A4, type("nextPage") + A4)));
        assertEquals(List.of("section 3 paper: 16838x11906 -> 11906x16838"), changes(file(A4, type("oddPage") + A4, LAND), file(A4, A4, A4)), "and nothing with it");
    }

    @Test void theSameWrittenAnotherWay() throws Exception {
        assertEquals(List.of(), changes(file(type("continuous") + A4), file(A4)), "the first section starts the document");
        assertEquals(List.of(), changes(file(""), file("<w:pgSz w:w=\"12240\" w:h=\"15840\"/>" + numbers("w:fmt=\"decimal\""))), "defaults written out");
        assertEquals(List.of(), changes(file("<w:pgSz w:w=\"11907\" w:h=\"16840\" w:code=\"9\"/>"), file(A4)), "paper rounded");
        assertEquals(List.of(), changes(file("<w:pgSz w:w=\"210mm\" w:h=\"297mm\"/>"), file(A4)));
        assertEquals(List.of(), changes(file("<w:pgSz w:w=\"16838\" w:h=\"11906\"/>"), file(LAND)), "the sides say the orientation");
        assertEquals(List.of(), changes(file(A4 + "<w:titlePg w:val=\"0\"/>"), file(A4)));
        String[] once = {"h1", say("Contract"), "f1", PAGE.formatted("1")}, each = {"h1", say("Contract"), "h2", say("Contract"), "h3", say(""), "f1", PAGE.formatted("1"), "f2", PAGE.formatted("7")};
        assertEquals(List.of(), changes(file(once, head("default", "h1") + foot("default", "f1") + A4, A4),
                file(each, head("default", "h1") + head("even", "h3") + foot("default", "f1") + A4, head("default", "h2") + head("first", "h3") + foot("default", "f2") + A4)), "headers written out for every section, others not in use, results of fields");
        String[] reworded = {"h1", "<w:r><w:t>Con</w:t></w:r><w:r><w:t>tract </w:t></w:r>"};
        assertEquals(List.of(), changes(file(once, head("default", "h1") + A4, A4), file(reworded, head("default", "h1") + A4, A4)));
        assertEquals(List.of(), changes(file(new String[]{"settings", "<w:evenAndOddHeaders/>"}, A4), file(A4)), "without headers this shows nowhere");
        assertEquals(List.of(), changes(file(A4 + "<w:titlePg/>"), file(A4)));
        assertEquals(List.of(), changes(file(new String[]{"h1", say("Contract")}, head("default", "h1") + head("first", "h1") + A4 + "<w:titlePg/>"), file(new String[]{"h1", say("Contract")}, head("default", "h1") + A4)), "a first page of its own that shows what the others do");
        assertEquals(List.of(), changes(file(A4 + numbers("w:start=\"1\"")), file(A4)), "the first section counts from 1 anyway");
    }

    @Test void theLastSectionNeedNotBeWrittenDown() throws Exception {
        String words = "<w:p>" + say("One") + "</w:p>", table = "<w:tbl><w:tr><w:tc>" + words + "</w:tc></w:tr></w:tbl>";
        String wide = "<w:p><w:pPr><w:sectPr>" + LAND + "</w:sectPr></w:pPr></w:p>", letter = "<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/></w:sectPr>", a4 = "<w:sectPr>" + A4 + "</w:sectPr>";
        assertEquals(List.of(), changes(text(words), text(words + letter)), "none said, so the editor writes one");
        assertEquals(List.of(), changes(text(words + table), text(words + table + a4)), "on the paper it takes");
        assertEquals(List.of(), changes(text(words + wide + words), text(words + wide + words + letter)));
        assertEquals(List.of(), changes(text(words + wide + table), text(words + wide + table + letter)));
        assertEquals(List.of("sections: 1 -> 2"), changes(text(words), text(words + wide + words + letter)));
        assertEquals(List.of("sections: 2 -> 1"), changes(text(words + wide + words), text(words + words + letter)));
        assertEquals(List.of("section 1 paper: 16838x11906 -> 11906x16838"), changes(text(words + wide + words), text(words + wide.replace(LAND, A4) + words + letter)));
        assertEquals(List.of("section 1 columns: 1 -> 2"), changes(text(words), text(words + "<w:sectPr>" + A4 + "<w:cols w:num=\"2\"/></w:sectPr>")));
        assertEquals(List.of(), changes(text(words + a4), text(words + a4)));
    }

    @Test void propertiesATrackedChangeKeepsAreNoSection() throws Exception {
        assertEquals(List.of(), changes(file(A4 + "<w:sectPrChange w:id=\"1\" w:author=\"A\"><w:sectPr>" + type("oddPage") + LAND + "</w:sectPr></w:sectPrChange>"), file(A4)));
    }

    @Test void aFileThatCannotBeReadSaysNothing() throws Exception {
        Path broken = Files.writeString(directory.resolve("broken.docx"), "no zip");
        assertNull(DocxSectionGuard.read(broken));
        assertEquals(List.of(), DocxSectionGuard.changes(broken, file(A4)));
        assertEquals(List.of(), DocxSectionGuard.changes(file(A4), broken));
    }

    // ---- helpers ----

    private static List<String> changes(Path original, Path saved) {
        assertNotNull(DocxSectionGuard.read(original));
        assertNotNull(DocxSectionGuard.read(saved));
        return DocxSectionGuard.changes(original, saved);
    }

    private static String type(String value) { return "<w:type w:val=\"" + value + "\"/>"; }

    private static String numbers(String attributes) { return "<w:pgNumType " + attributes + "/>"; }

    private static String head(String when, String part) { return "<w:headerReference w:type=\"" + when + "\" r:id=\"" + part + "\"/>"; }

    private static String foot(String when, String part) { return "<w:footerReference w:type=\"" + when + "\" r:id=\"" + part + "\"/>"; }

    private static String say(String words) { return "<w:r><w:t>" + words + "</w:t></w:r>"; }

    private static final String UNEQUAL = "<w:cols w:equalWidth=\"0\"><w:col w:w=\"5670\" w:space=\"200\"/><w:col w:w=\"2835\"/></w:cols>";

    /** One section and one paragraph of these runs. */
    private Path body(String runs) throws Exception { return text("<w:p>" + runs + "</w:p><w:sectPr>" + A4 + "</w:sectPr>"); }

    private Path text(String body) throws Exception {
        Path file = directory.resolve(++files + ".docx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            put(zip, "word/document.xml", "<w:document " + NS + "><w:body>" + body + "</w:body></w:document>");
        }
        return file;
    }

    private Path file(String... sections) throws Exception { return file(new String[0], sections); }

    /** A minimal .docx with a paragraph a section; parts: headers and footers (name, their one paragraph), settings. */
    private Path file(String[] parts, String... sections) throws Exception {
        StringBuilder body = new StringBuilder(), rels = new StringBuilder();
        for (int i = 0; i < sections.length; i++) {
            String sect = "<w:sectPr>" + sections[i] + "</w:sectPr>", words = say("Section " + i);
            body.append(i < sections.length - 1 ? "<w:p><w:pPr>" + sect + "</w:pPr>" + words + "</w:p>" : "<w:p>" + words + "</w:p>" + sect);
        }
        Path file = directory.resolve(++files + ".docx");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (int i = 0; i < parts.length; i += 2) {
                String name = parts[i], root = name.equals("settings") ? "settings" : name.startsWith("h") ? "hdr" : "ftr";
                put(zip, "word/" + name + ".xml", "<w:" + root + " " + NS + ">" + (root.equals("settings") ? parts[i + 1] : "<w:p>" + parts[i + 1] + "</w:p>") + "</w:" + root + ">");
                rels.append("<Relationship Id=\"").append(name).append("\" Target=\"").append(name).append(".xml\"/>");
            }
            put(zip, "word/_rels/document.xml.rels", "<Relationships>" + rels + "</Relationships>");
            put(zip, "word/document.xml", "<w:document " + NS + "><w:body>" + body + "</w:body></w:document>");
        }
        return file;
    }

    private static void put(ZipOutputStream zip, String name, String xml) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
