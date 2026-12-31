// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3197: what the engine wrote for made-up formulas is on the right. */
class DocxFormulaGuardTest {
    @TempDir Path directory;

    @Test void wordsAndSignsTheEngineDropsAreFound() throws Exception {
        lost(t("sum=x"), "<m:nary><m:naryPr><m:chr m:val=\"∑\"/></m:naryPr><m:sub/><m:sup/><m:e/></m:nary>" + t("x"), "sum=x", "∑x");
        lost(t("MAJ=x"), t("x"), "MAJ=x", "x");
        lost(t("=") + fraction("", t("注册资本"), t("总股本")), fraction("", t("注册资本"), t("总股本")), "=(注册资本/总股本)", "(注册资本/总股本)");
        lost(t("="), "", "=", "");
        lost(bracket("[", "[", t("0;+∞")), "", "[0;+∞[", "");
        lost(script("sSub", t("P"), "sub", t("abs")) + t("~B"), script("sSub", t("P"), "sub", bracket("|", "|", "") + t("B")), "P_abs~B", "P_||B");
        lost(t("a+-b"), t("a±b"), "a+-b", "a±b");
    }

    @Test void aSignThatMovedOrAFractionThatWentIsFound() throws Exception {
        lost(fraction("", t("P="), t("2")), t("P=") + fraction("", "", t("2")), "(P=/2)", "P=(/2)");
        lost(fraction("", t("A−B"), t("C")), t("A−BC"), "(A-B/C)", "A-BC");
        lost(script("sSup", t("x"), "sup", t("2")), t("x2"), "x^2", "x2");
    }

    @Test void theSameFormulaWrittenTheEnginesWayIsNotALoss() throws Exception {
        kept(t("总价 = 单价 × 数量 - 折扣"), t("总价=单价") + t("×") + t("数量−折扣"));
        kept(t("E[") + t("x") + t("]"), t("E") + bracket("[", "]", t("x")));
        kept(bracket(null, null, t("a+b")), bracket("(", ")", t("a+b")));
        kept(bracket("〈", "〉", t("6")), bracket("⟨", "⟩", t("6")));
        kept(fraction("noBar", t("n"), t("k")), "<m:eqArr><m:e>" + t("n") + "</m:e><m:e>" + t("k") + "</m:e></m:eqArr>");
        kept(fraction("lin", t("a"), t("b")), fraction("lin", t("a"), t("b")));
        kept("<m:func><m:fName>" + t("cos") + "</m:fName><m:e>" + t("α") + "</m:e></m:func>", t("cos") + t("α"));
        kept("<m:groupChr><m:groupChrPr><m:chr m:val=\"→\"/></m:groupChrPr><m:e>" + t("e") + "</m:e></m:groupChr>",
                "<m:limLow><m:e>" + t("e") + "</m:e><m:lim>" + t("→") + "</m:lim></m:limLow>");
        kept("<m:nary><m:e>" + t("x") + "</m:e></m:nary>", "<m:nary><m:naryPr><m:chr m:val=\"∫\"/></m:naryPr><m:sub/><m:sup/><m:e>" + t("x") + "</m:e></m:nary>");
        kept(script("sSubSup", t("x"), "sub", t("i")), script("sSub", t("x"), "sub", t("i")));
        kept("", t("x"));
    }

    @Test void formulasAreFoundByWhatTheyReadNotByTheirNumber() throws Exception {
        String a = math(t("a=1")), b = math(t("b=2"));
        assertEquals(List.of(), compare(Map.of("document", a + b), Map.of("document", math(t("OLE")) + b + a)));
        assertEquals(List.of(new DocxTextGuard.Loss("body", "a=1", "")), compare(Map.of("document", a + a), Map.of("document", a)), "each one counts");
        assertEquals(1, DocxFormulaGuard.compare(file(Map.of("document", a + b)), file(Map.of("document", "")), 1).size());
    }

    @Test void notesHeadersTablesAndTrackedChangesAreRead() throws Exception {
        String bad = math(t("sum=x")), good = math(t("x"));
        for (String wrap : List.of("<w:tbl><w:tr><w:tc><w:p>%s</w:p></w:tc></w:tr></w:tbl>", "<w:p><w:ins w:id=\"1\">%s</w:ins></w:p>", "<w:p><w:del w:id=\"1\">%s</w:del></w:p>", "<m:oMathPara>%s</m:oMathPara>")) {
            assertEquals("body", compare(Map.of("document", wrap.formatted(bad)), Map.of("document", wrap.formatted(good))).get(0).story(), wrap);
        }
        String refs = "<w:footnoteReference w:id=\"2\"/><w:headerReference r:id=\"h\"/>";
        String unused = "<w:footnote w:id=\"9\">" + bad + "</w:footnote>";
        assertEquals("footnotes", compare(Map.of("document", refs, "footnotes", "<w:footnote w:id=\"2\">" + bad + "</w:footnote>"),
                Map.of("document", refs, "footnotes", "<w:footnote w:id=\"2\">" + good + "</w:footnote>")).get(0).story());
        assertEquals(List.of(), compare(Map.of("document", refs, "footnotes", unused, "header2", bad), Map.of("document", refs)), "nothing refers to them");
        assertEquals("header", compare(Map.of("document", refs, "header1", bad), Map.of("document", refs, "header1", good)).get(0).story());
        assertEquals(List.of(), compare(Map.of("document", refs, "header1", bad + bad), Map.of("document", refs, "header1", bad)), "one header for two sections");
        String shape = "<mc:AlternateContent><mc:Choice>" + good + "</mc:Choice><mc:Fallback>" + good + "</mc:Fallback></mc:AlternateContent>";
        assertEquals(List.of(), compare(Map.of("document", shape), Map.of("document", good)), "one text box, two versions of it");
    }

    @Test void aFileThatCannotBeReadIsLeftToTheOtherCheck() throws Exception {
        Path broken = Files.writeString(directory.resolve("broken.docx"), "not a zip");
        assertEquals(List.of(), DocxFormulaGuard.compare(broken, broken, 3));
    }

    // ---- helpers ----

    private void lost(String before, String after, String shownBefore, String shownAfter) throws Exception {
        assertEquals(List.of(new DocxTextGuard.Loss("body", shownBefore, shownAfter)), compare(Map.of("document", math(before)), Map.of("document", math(after))));
    }

    private void kept(String before, String after) throws Exception {
        assertEquals(List.of(), compare(Map.of("document", math(before)), Map.of("document", math(after))), before);
    }

    private List<DocxTextGuard.Loss> compare(Map<String, String> before, Map<String, String> after) throws Exception {
        return DocxFormulaGuard.compare(file(before), file(after), 9);
    }

    private static String t(String text) { return "<m:r><m:rPr><m:nor/></m:rPr><w:rPr/><m:t xml:space=\"preserve\">" + text + "</m:t></m:r>"; }
    private static String math(String inside) { return "<m:oMath>" + inside + "</m:oMath>"; }
    private static String fraction(String type, String over, String under) {
        return "<m:f><m:fPr>" + (type.isEmpty() ? "" : "<m:type m:val=\"" + type + "\"/>") + "</m:fPr><m:num>" + over + "</m:num><m:den>" + under + "</m:den></m:f>";
    }
    private static String bracket(String open, String close, String inside) {
        return "<m:d>" + (open == null ? "" : "<m:dPr><m:begChr m:val=\"" + open + "\"/><m:endChr m:val=\"" + close + "\"/></m:dPr>") + "<m:e>" + inside + "</m:e></m:d>";
    }
    private static String script(String kind, String base, String place, String inside) {
        return "<m:" + kind + "><m:e>" + base + "</m:e><m:" + place + ">" + inside + "</m:" + place + "></m:" + kind + ">";
    }

    private int made;

    private Path file(Map<String, String> parts) throws Exception {
        Path path = directory.resolve(made++ + ".docx");
        try (OutputStream out = Files.newOutputStream(path); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var part : parts.entrySet()) {
                write(zip, "word/" + part.getKey() + ".xml", "<w:x xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\""
                        + " xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" + part.getValue() + "</w:x>");
            }
            write(zip, "word/_rels/document.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"h\" Type=\"header\" Target=\"header1.xml\"/></Relationships>");
        }
        return path;
    }

    private static void write(ZipOutputStream zip, String name, String xml) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
