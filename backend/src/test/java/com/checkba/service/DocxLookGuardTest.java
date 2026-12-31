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

/** dev-board#3200: words that a save keeps in the file and Word no longer shows. The forms are those the engine writes. */
class DocxLookGuardTest {
    @TempDir Path dir;
    private int files;

    private static final String NS = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:v=\"urn:schemas-microsoft-com:vml\" "
            + "xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\" xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
            + "xmlns:wps=\"http://schemas.microsoft.com/office/word/2010/wordprocessingShape\" xmlns:wpg=\"http://schemas.microsoft.com/office/word/2010/wordprocessingGroup\"";
    private static final String OLD = "<v:group><v:rect><v:textbox style=\"layout-flow:vertical\" inset=\"3.6pt,54pt,3.6pt,180pt\">" + text("竖排 大字") + "</v:textbox></v:rect></v:group>";
    private static final String TURNED = " vert=\"eaVert\" lIns=\"2286000\" rIns=\"685800\"", RIGHT = " vert=\"vert\" lIns=\"45720\" tIns=\"685800\" rIns=\"45720\" bIns=\"2286000\"";

    private static String text(String words) { return "<w:txbxContent><w:p><w:r><w:t>" + words + "</w:t></w:r></w:p></w:txbxContent>"; }
    private static String box(String body, String words) { return "<wps:wsp><wps:spPr><a:xfrm/></wps:spPr><wps:txbx>" + text(words) + "</wps:txbx><wps:bodyPr" + body + "/></wps:wsp>"; }
    private static String group(String inner) { return "<mc:AlternateContent><mc:Choice><wpg:wgp>" + inner + "</wpg:wgp></mc:Choice><mc:Fallback>" + OLD + "</mc:Fallback></mc:AlternateContent>"; }

    private DocxTextGuard.Snapshot docx(String run, String note) throws IOException {
        Path out = dir.resolve("f" + files++ + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "word/document.xml", "<w:document " + NS + "><w:body><w:p><w:r>" + run + "</w:r></w:p></w:body></w:document>");
            if (note != null) put(zip, "word/footnotes.xml", "<w:footnotes " + NS + "><w:footnote w:id=\"2\"><w:p><w:r>" + note + "</w:r><w:r><w:t> 注文</w:t></w:r></w:p></w:footnote></w:footnotes>");
        }
        return DocxTextGuard.read(out);
    }

    private DocxTextGuard.Snapshot headed(String run, String header) throws IOException {
        Path out = dir.resolve("f" + files++ + ".docx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "word/document.xml", "<w:document " + NS + "><w:body><w:p><w:r>" + run + "</w:r></w:p></w:body></w:document>");
            put(zip, "word/header1.xml", "<w:hdr " + NS + "><w:p><w:r>" + header + "</w:r></w:p></w:hdr>");
        }
        return DocxTextGuard.read(out);
    }

    private static void put(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /** What is reported, as story and words. */
    private static List<String> lost(DocxTextGuard.Snapshot before, DocxTextGuard.Snapshot after) {
        return DocxTextGuard.compare(before, after, DocxTextGuard.SessionEdits.NONE, 9).stream().map(l -> l.story() + ":" + l.before() + ">" + l.after()).toList();
    }

    private List<String> boxes(String before, String after) throws IOException { return lost(docx(before, null), docx(after, null)); }

    @Test void marginsUnderTheNameOfTheNextSideAreALoss() throws IOException {
        assertEquals(List.of("body:竖排 大字>"), boxes(OLD, group(box(TURNED, "竖排 大字"))));
        assertEquals(List.of(), boxes(OLD, group(box(RIGHT, "竖排 大字"))));
        String upwards = " vert=\"vert270\" lIns=\"1000\" tIns=\"20000\" rIns=\"30000\" bIns=\"40000\"";
        assertEquals(List.of("body:甲>"), boxes(box(upwards, "甲"), box(" vert=\"vert270\" bIns=\"1000\" lIns=\"20000\" tIns=\"30000\" rIns=\"40000\"", "甲")));
        assertEquals(List.of(), boxes(box(upwards, "甲"), box(upwards.replace("1000\"", "1300\""), "甲")));
        // Saved twice, three times: two and three sides on.
        assertEquals(List.of("body:甲>"), boxes(box(upwards, "甲"), box(" vert=\"vert270\" rIns=\"1000\" bIns=\"20000\" lIns=\"30000\" tIns=\"40000\"", "甲")));
        assertEquals(List.of("body:甲>"), boxes(box(upwards, "甲"), box(" vert=\"vert270\" tIns=\"1000\" rIns=\"20000\" bIns=\"30000\" lIns=\"40000\"", "甲")));
    }

    @Test void marginsTheUserSetPass() throws IOException {
        assertEquals(List.of(), boxes(box(RIGHT, "甲"), box(RIGHT.replace("lIns=\"45720\"", "lIns=\"900000\""), "甲")));
        assertEquals(List.of(), boxes(box(RIGHT, "甲"), box(" vert=\"vert\" lIns=\"0\" tIns=\"0\" rIns=\"0\" bIns=\"0\"", "甲")));
        // All alike: nothing to tell, and nothing to lose.
        String alike = " vert=\"vert\" lIns=\"9\" tIns=\"9\" rIns=\"9\" bIns=\"9\"";
        assertEquals(List.of(), boxes(box(alike, "甲"), box(alike, "甲")));
    }

    @Test void verticalTextLyingDownIsALossInAGroupOrATurnedBoxOnly() throws IOException {
        String flat = RIGHT.replace("\"vert\"", "\"horz\""), turnedBox = box(RIGHT, "甲").replace("<a:xfrm/>", "<a:xfrm rot=\"5400000\"/>");
        assertEquals(List.of("body:甲>"), boxes(group(box(RIGHT, "甲")), group(box(flat, "甲"))));
        assertEquals(List.of("body:甲>"), boxes(turnedBox, box(flat, "甲")));
        assertEquals(List.of(), boxes(box(RIGHT, "甲"), box(flat, "甲")));
        // Of two boxes with the same words one is still right.
        String two = group(box(flat, "甲") + box(RIGHT, "甲"));
        assertEquals(List.of(), boxes(two, two));
        assertEquals(List.of(), boxes(group(box(flat, "甲")), group(box(flat, "甲"))));
    }

    private static String cited(String font, String sign) { return "<w:rPr>" + font + "</w:rPr><w:footnoteReference w:customMarkFollows=\"1\" w:id=\"2\"/>" + sign; }

    @Test void aSignOfANoteWithoutItsFontIsALoss() throws IOException {
        String symbol = "<w:rPr><w:rFonts w:ascii=\"Symbol\" w:hAnsi=\"Symbol\"/></w:rPr>", sym = "<w:sym w:font=\"Symbol\" w:char=\"F0A7\"/>", letter = "<w:t>\uF0A7</w:t>";
        var before = docx(cited("", sym), sym);
        assertEquals(List.of("footnotes:\u00A7>"), lost(before, docx(cited("<w:rFonts w:ascii=\"Symbol\"/>", letter), letter)));
        assertEquals(List.of(), lost(before, docx(cited("<w:rFonts w:ascii=\"Symbol\"/>", letter), symbol + letter)));
        assertEquals(List.of("footnotes:\u00A7>"), lost(before, docx(cited("", letter), sym)));
        // Without a font when it was opened, too.
        assertEquals(List.of(), lost(docx(cited("", letter), letter), docx(cited("", letter), letter)));
        // A sign in letters needs no font.
        assertEquals(List.of(), lost(docx(cited("", "<w:t>*</w:t>"), "<w:t>*</w:t>"), docx(cited("", "<w:t>*</w:t>"), "<w:t>*</w:t>")));
    }

    @Test void aSignWithItsFontForOtherLettersOnlyIsNoLoss() throws IOException {
        // Word takes the font of U+F000 to U+F0FF from hAnsi, that of a plain letter from ascii.
        String symbol = "<w:rPr><w:rFonts w:hAnsi=\"Symbol\"/></w:rPr>", sym = "<w:sym w:font=\"Symbol\" w:char=\"F0A7\"/>", letter = "<w:t>\uF0A7</w:t>";
        assertEquals(List.of(), lost(docx(cited("", sym), sym), docx(cited("<w:rFonts w:ascii=\"Symbol\" w:hAnsi=\"Symbol\"/>", letter), symbol + letter)));
        String star = cited("<w:rFonts w:ascii=\"Arial\" w:hAnsi=\"Symbol\"/>", "<w:t>*</w:t>");
        assertEquals(List.of(), lost(docx(cited("", "<w:t>*</w:t>"), "<w:t>*</w:t>"), docx(star, "<w:t>*</w:t>")));
    }

    @Test void aSignInAnOrdinaryFontMayBecomeALetter() throws IOException {
        String star = "<w:sym w:font=\"Times New Roman\" w:char=\"002A\"/>", letter = "<w:t>*</w:t>";
        // Only this check: the count of words has always taken a w:sym and a letter for two different characters.
        var before = docx(cited("", star), star).looks();
        assertEquals(List.of(), DocxLookGuard.compare(before, docx(cited("", star), letter).looks()));
        assertEquals(List.of(), DocxLookGuard.compare(before, docx(cited("", letter), letter).looks()));
    }

    @Test void aBoxInAHeaderIsNotTakenForOneInTheBody() throws IOException {
        String upwards = " vert=\"vert270\" lIns=\"1000\" tIns=\"20000\" rIns=\"30000\" bIns=\"40000\"", next = " vert=\"vert270\" bIns=\"1000\" lIns=\"20000\" tIns=\"30000\" rIns=\"40000\"";
        String body = "<w:t>正文</w:t>" + box("", "密级");
        assertEquals(List.of("header:密级>"), lost(headed(body, box(upwards, "密级")), headed(body, box(next, "密级"))));
        assertEquals(List.of(), lost(headed(body, box(upwards, "密级")), headed(body, box(upwards, "密级"))));
    }

    @Test void aFileWithNothingOfThisIsNotReadTwice() throws IOException {
        assertSame(DocxLookGuard.Looks.NONE, docx("<w:t>正文</w:t>", "<w:t>注</w:t>").looks());
        // Also where the words sought lie across two of the pieces the part is read in.
        for (int before = 65_300; before < 65_560; before += 7) {
            assertEquals(1, docx("<w:t>" + "x".repeat(before - NS.length()) + "</w:t>" + box(RIGHT, "甲"), null).looks().boxes().size());
        }
    }
}
