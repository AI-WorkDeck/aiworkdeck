// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** dev-board#2357: a .docx without a default size changes size and pages on its first save in the editor. */
public class DocxDefaultsTest {

    /** The default size, in half-points, that a .docx carries; fails when it has no styles part. */
    public static int defaultHalfPoints(InputStream docx) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(docx)) {
            assertNotNull(doc.getStyles(), "the .docx has no styles part");
            return new java.math.BigDecimal(doc.getStyle().getDocDefaults().getRPrDefault().getRPr()
                    .getSzArray(0).getVal().toString()).intValueExact();
        }
    }

    /**
     * The paragraph defaults a .docx carries, as "before/after/line/lineRule/widowControl"; the values the
     * editor shows for a new document are "0/0/240/auto/off". Without them Word uses its own 8 pt after
     * and 1.16 lines, and the page count changes after the first save.
     */
    public static String defaultParagraph(InputStream docx) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(docx)) {
            var dd = doc.getStyle().getDocDefaults();
            if (dd == null || !dd.isSetPPrDefault() || !dd.getPPrDefault().isSetPPr()) return "none";
            var pPr = dd.getPPrDefault().getPPr();
            var sp = pPr.getSpacing();
            String w = pPr.isSetWidowControl() ? (String.valueOf(pPr.getWidowControl().getVal()).matches("0|false|off") ? "off" : "on") : "unset";
            return sp == null ? "nospacing/" + w
                    : sp.getBefore() + "/" + sp.getAfter() + "/" + sp.getLine() + "/" + sp.getLineRule() + "/" + w;
        }
    }

    /** The East Asian font named in docDefaults, or "none". */
    public static String defaultEastAsiaFont(InputStream docx) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(docx)) {
            var f = doc.getStyle().getDocDefaults().getRPrDefault().getRPr().getRFontsArray(0);
            return f.isSetEastAsia() ? f.getEastAsia() : "none";
        }
    }

    @Test
    void appliedDefaultsSurviveSaving() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XWPFDocument doc = DocxDefaults.apply(new XWPFDocument())) {
            doc.createParagraph().createRun().setText("正文 body");
            doc.write(out);
        }
        assertEquals(21, defaultHalfPoints(new ByteArrayInputStream(out.toByteArray())));
        assertEquals("0/0/240/auto/off", defaultParagraph(new ByteArrayInputStream(out.toByteArray())));
        assertEquals("Noto Serif SC", defaultEastAsiaFont(new ByteArrayInputStream(out.toByteArray())));
    }

    /** Owner decision (dev-board#2357): Chinese interface 10.5 pt, every other language 11 pt. */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} -> {1}")
    @org.junit.jupiter.params.provider.CsvSource(nullValues = "null", value = {
            "zh-CN, 21", "zh-TW, 21", "zh-Hant, 21", "zh, 21",
            "en-US, 22", "ja-JP, 22", "fr-FR, 22", "de-DE, 22", "ar-SA, 22",
            "null, 21", "'', 21",
    })
    void defaultSizeFollowsInterfaceLanguage(String language, int halfPoints) throws Exception {
        assertEquals(halfPoints, DocxDefaults.halfPointsFor(language));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (XWPFDocument doc = DocxDefaults.apply(new XWPFDocument(), language)) {
            doc.createParagraph().createRun().setText("正文 body");
            doc.write(out);
        }
        assertEquals(halfPoints, defaultHalfPoints(new ByteArrayInputStream(out.toByteArray())));
    }

    /** {@code apply(doc)} reads the current interface language. */
    @Test
    void applyUsesTheCurrentInterfaceLanguage() throws Exception {
        for (String lang : List.of("zh-CN", "en-US")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            com.checkba.service.AppLanguageScope.run(lang, () -> {
                try (XWPFDocument doc = DocxDefaults.apply(new XWPFDocument())) {
                    doc.write(out);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertEquals("zh-CN".equals(lang) ? 21 : 22, defaultHalfPoints(new ByteArrayInputStream(out.toByteArray())), lang);
        }
    }

    /** Every writer goes through {@link DocxDefaults}; a bare {@code new XWPFDocument()} brings the bug back. */
    @Test
    void noWriterStartsFromABareDocument() throws Exception {
        List<String> bare = new ArrayList<>();
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && !p.endsWith("DocxDefaults.java")).toList()) {
                String code = Files.readString(f).replace("DocxDefaults.apply(new XWPFDocument())", "");
                if (code.contains("new XWPFDocument()")) bare.add(f.toString());
            }
        }
        assertEquals(List.of(), bare);
    }
}
