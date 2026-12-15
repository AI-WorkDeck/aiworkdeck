// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.sensitive.SensitiveMapping;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.checkba.service.SensitiveMultiRoundTest.allXml;
import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#1897 follow-up: restorable PDF = the text layer as a text-only DOCX, redacted with the
 * project mapping. Black boxes remain the PDF default. Latin-only fixture (Standard 14 font) so the
 * test does not depend on system CJK fonts.
 */
class SensitivePdfDocxTest {
    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();
    private static final String PASSWORD = "pdf-docx-2026";
    private static final String COMPANY = "Starriver Technology Co., Ltd.";
    private static final List<List<String>> PAGES = List.of(
            List.of("Party A: " + COMPANY, "Phone 13800001111"),
            List.of("Contact: zhang.san@example.com", COMPANY + " signs."));

    private Path pdf() throws Exception {
        Path file = dir.resolve("contract.pdf");
        try (PDDocument document = new PDDocument()) {
            for (List<String> lines : PAGES) {
                PDPage page = new PDPage();
                document.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(document, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.setLeading(18);
                    cs.newLineAtOffset(72, 700);
                    for (String line : lines) { cs.showText(line); cs.newLine(); }
                    cs.endText();
                }
            }
            document.save(file.toFile());
        }
        return file;
    }

    private SensitiveService.Options token() {
        return new SensitiveService.Options(List.of("COMPANY", "PHONE", "EMAIL"), "TOKEN", List.of(), List.of(), PASSWORD);
    }

    private static List<String> paragraphs(Path docx) throws Exception {
        try (XWPFDocument document = new XWPFDocument(Files.newInputStream(docx))) {
            return document.getParagraphs().stream().map(XWPFParagraph::getText).toList();
        }
    }

    @Test
    void tokenModeTurnsThePdfTextLayerIntoARestorableDocx() throws Exception {
        Path source = pdf();
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(source.toString(), token(), "contract.pdf", mapping);
        Path out = Path.of(redacted.path());
        assertTrue(out.toString().endsWith(".docx"));
        assertTrue(redacted.name().endsWith(".docx") && redacted.name().startsWith("contract"), redacted.name());
        assertEquals(21, com.checkba.util.DocxDefaultsTest.defaultHalfPoints(Files.newInputStream(out)),
                "no language set = zh-CN interface = 10.5 pt (dev-board#2357)");
        String xml = allXml(out);
        for (String secret : List.of("Starriver", "13800001111", "zhang.san@example.com")) assertFalse(xml.contains(secret), "leaked " + secret);
        String code = mapping.tokenFor(COMPANY).orElseThrow();
        List<String> lines = paragraphs(out);
        assertEquals(4, lines.size(), lines.toString());
        assertEquals("Party A: " + code, lines.get(0));
        assertTrue(lines.get(3).startsWith(code), "same entity, same code on every page");
        try (XWPFDocument document = new XWPFDocument(Files.newInputStream(out))) {
            assertFalse(document.getParagraphs().get(0).isPageBreak());
            assertTrue(document.getParagraphs().get(2).isPageBreak(), "page 2 starts on a new page");
        }
        assertTrue(redacted.warnings().get(0).contains("DOCX"), redacted.warnings().toString());
        assertFalse(redacted.recoveryKit().isEmpty());

        var restored = service.restoreFile(out.toString(), mapping.restoreMap(), redacted.name());
        assertEquals(List.of("Party A: " + COMPANY, "Phone 13800001111", "Contact: zhang.san@example.com", COMPANY + " signs."),
                paragraphs(Path.of(restored.path())));
        assertTrue(restored.unresolved().isEmpty());
        assertNoIntermediate();
    }

    @Test
    void previewShowsTheDocxTextAndLeavesNoIntermediateFile() throws Exception {
        Path source = pdf();
        var preview = service.previewFile(source.toString(), token(), null);
        assertFalse(preview.text().contains("Starriver"));
        assertTrue(preview.text().contains("Party A: [["), preview.text());
        assertTrue(preview.warnings().get(0).contains("DOCX"));
        try (var files = Files.list(dir)) { assertEquals(1, files.count(), "nothing written into the project folder"); }
        assertNoIntermediate();
    }

    @Test
    void blackBoxesStayTheDefaultAndAPdfIsNeverRestored() throws Exception {
        Path source = pdf();
        var masked = service.processFile(source.toString(), new SensitiveService.Options(
                List.of("COMPANY", "PHONE", "EMAIL"), "MASK", List.of(), List.of(), null), "contract.pdf");
        assertTrue(masked.path().endsWith(".pdf"));
        assertEquals("", masked.recoveryKit());
        var error = assertThrows(IllegalArgumentException.class,
                () -> service.restoreFile(masked.path(), java.util.Map.of("[[公司名称1_0123456789ab]]", "x"), null));
        assertTrue(error.getMessage().contains("DOCX"));
    }

    /** CEO re-review #1881: the unredacted intermediate never lands in the project folder and never outlives the call. */
    private void assertNoIntermediate() throws Exception {
        try (var files = Files.list(dir)) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().contains("pdf-text")), "no intermediate in the project folder");
        }
        try (var files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith("awd-pdf-text-")
                    && f.toFile().lastModified() >= started), "intermediate removed from the temp dir");
        }
    }

    private final long started = System.currentTimeMillis() - 1000;

    /** CEO re-review #1881: while it exists, the unredacted intermediate lives in the system temp dir, not the project. */
    @Test
    void intermediateDocxIsWrittenToTheSystemTempDirNotTheProject() throws Exception {
        Path source = pdf();
        Path intermediate = service.pdfToDocx(source);
        try {
            assertFalse(intermediate.toAbsolutePath().startsWith(dir.toAbsolutePath()), "never in the project folder: " + intermediate);
            assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(), intermediate.toRealPath().getParent());
        } finally {
            Files.deleteIfExists(intermediate);
        }
    }

    /** CEO re-review #1881: oversized PDFs are refused before any DOCX is built, with a PDF-specific message. */
    @Test
    void oversizedPdfIsRefusedWithAPdfMessage() throws Exception {
        Path source = pdf();
        int pages = SensitiveService.maxPdfDocxPages, chars = SensitiveService.maxPdfDocxChars;
        try {
            SensitiveService.maxPdfDocxPages = 1;
            var tooMany = assertThrows(IllegalArgumentException.class, () -> service.processFile(source.toString(), token(), null, SensitiveMapping.create()));
            assertTrue(tooMany.getMessage().contains("PDF") && !tooMany.getMessage().contains("Office"), tooMany.getMessage());
            SensitiveService.maxPdfDocxPages = pages;
            SensitiveService.maxPdfDocxChars = 20;
            var tooLong = assertThrows(IllegalArgumentException.class, () -> service.previewFile(source.toString(), token(), null));
            assertTrue(tooLong.getMessage().contains("PDF"), tooLong.getMessage());
        } finally {
            SensitiveService.maxPdfDocxPages = pages;
            SensitiveService.maxPdfDocxChars = chars;
        }
        assertNoIntermediate();
    }

    // ---- CJK: company, phone and person across two pages ----

    /**
     * A Type3 font whose glyphs are named uniXXXX: PDFBox maps the names back to Unicode on extraction,
     * so the fixture needs no CJK font file (the backend CI job has none installed).
     */
    private static Path cjkPdf(Path target, List<List<String>> pages) throws Exception {
        java.util.LinkedHashMap<Integer, Integer> codes = new java.util.LinkedHashMap<>();
        for (List<String> lines : pages) for (String line : lines) line.codePoints().forEach(cp -> codes.putIfAbsent(cp, codes.size() + 1));
        if (codes.size() > 250) throw new IllegalStateException("fixture needs more than one Type3 font");
        try (PDDocument document = new PDDocument()) {
            var font = new org.apache.pdfbox.cos.COSDictionary();
            font.setItem(org.apache.pdfbox.cos.COSName.TYPE, org.apache.pdfbox.cos.COSName.FONT);
            font.setItem(org.apache.pdfbox.cos.COSName.SUBTYPE, org.apache.pdfbox.cos.COSName.TYPE3);
            font.setItem(org.apache.pdfbox.cos.COSName.FONT_BBOX, new org.apache.pdfbox.pdmodel.common.PDRectangle(0, -200, 1000, 1000));
            var matrix = new org.apache.pdfbox.cos.COSArray();
            for (float v : new float[] {0.001f, 0, 0, 0.001f, 0, 0}) matrix.add(new org.apache.pdfbox.cos.COSFloat(v));
            font.setItem(org.apache.pdfbox.cos.COSName.FONT_MATRIX, matrix);
            var differences = new org.apache.pdfbox.cos.COSArray();
            differences.add(org.apache.pdfbox.cos.COSInteger.get(1));
            var procs = new org.apache.pdfbox.cos.COSDictionary();
            var widths = new org.apache.pdfbox.cos.COSArray();
            for (int cp : codes.keySet()) {
                String name = String.format("uni%04X", cp);
                differences.add(org.apache.pdfbox.cos.COSName.getPDFName(name));
                var glyph = new org.apache.pdfbox.pdmodel.common.PDStream(document);
                try (var out = glyph.createOutputStream()) { out.write("1000 0 d0\n".getBytes()); }
                procs.setItem(name, glyph.getCOSObject());
                widths.add(org.apache.pdfbox.cos.COSInteger.get(1000));
            }
            var encoding = new org.apache.pdfbox.cos.COSDictionary();
            encoding.setItem(org.apache.pdfbox.cos.COSName.TYPE, org.apache.pdfbox.cos.COSName.ENCODING);
            encoding.setItem(org.apache.pdfbox.cos.COSName.DIFFERENCES, differences);
            font.setItem(org.apache.pdfbox.cos.COSName.ENCODING, encoding);
            font.setItem(org.apache.pdfbox.cos.COSName.CHAR_PROCS, procs);
            font.setInt(org.apache.pdfbox.cos.COSName.FIRST_CHAR, 1);
            font.setInt(org.apache.pdfbox.cos.COSName.LAST_CHAR, codes.size());
            font.setItem(org.apache.pdfbox.cos.COSName.WIDTHS, widths);
            font.setItem(org.apache.pdfbox.cos.COSName.RESOURCES, new org.apache.pdfbox.cos.COSDictionary());
            for (List<String> lines : pages) {
                PDPage page = new PDPage();
                var resources = new org.apache.pdfbox.pdmodel.PDResources();
                resources.getCOSObject().setItem(org.apache.pdfbox.cos.COSName.FONT, new org.apache.pdfbox.cos.COSDictionary());
                ((org.apache.pdfbox.cos.COSDictionary) resources.getCOSObject().getDictionaryObject(org.apache.pdfbox.cos.COSName.FONT)).setItem("F1", font);
                page.setResources(resources);
                StringBuilder content = new StringBuilder("BT /F1 12 Tf 18 TL 72 700 Td\n");
                for (String line : lines) {
                    content.append('<');
                    line.codePoints().forEach(cp -> content.append(String.format("%02X", codes.get(cp))));
                    content.append("> Tj T*\n");
                }
                content.append("ET\n");
                var stream = new org.apache.pdfbox.pdmodel.common.PDStream(document);
                try (var out = stream.createOutputStream()) { out.write(content.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)); }
                page.setContents(stream);
                document.addPage(page);
            }
            document.save(target.toFile());
        }
        return target;
    }

    /** CEO re-review #1881: CJK company + phone + person across two pages; same token on both; byte-exact restore. */
    @Test
    void chinesePdfRoundTripsWithOneTokenPerEntity() throws Exception {
        List<List<String>> pages = List.of(
                List.of("甲方：北京星河科技有限公司", "联系人：张三，电话13800001111"),
                List.of("乙方：北京星河科技有限公司已付款", "经办人：张三"));
        Path source = cjkPdf(dir.resolve("合同.pdf"), pages);
        List<String> expected = pages.stream().flatMap(List::stream).toList();
        var preview = service.previewFile(source.toString(), new SensitiveService.Options(
                List.of("COMPANY", "PHONE"), "MASK", List.of(), List.of(), null), null);
        assertFalse(preview.text().contains("北京星河"), "fixture text is extractable and detected: " + preview.text());

        SensitiveMapping mapping = SensitiveMapping.create();
        var options = new SensitiveService.Options(List.of("COMPANY", "PHONE", "CHINESE_NAME"), "TOKEN", List.of(), List.of(), PASSWORD);
        var redacted = service.processFile(source.toString(), options, "合同.pdf", mapping);
        Path out = Path.of(redacted.path());
        String xml = allXml(out);
        for (String secret : List.of("北京星河科技有限公司", "13800001111", "张三")) assertFalse(xml.contains(secret), "leaked " + secret + " in " + paragraphs(out));
        String company = mapping.tokenFor("北京星河科技有限公司").orElseThrow();
        String person = mapping.tokenFor("张三").orElseThrow();
        List<String> lines = paragraphs(out);
        assertTrue(lines.get(0).contains(company) && lines.get(2).contains(company), "same company token on both pages: " + lines);
        assertTrue(lines.get(1).contains(person) && lines.get(3).contains(person), "same person token on both pages: " + lines);

        var restored = service.restoreFile(out.toString(), mapping.restoreMap(), redacted.name());
        assertEquals(expected, paragraphs(Path.of(restored.path())), "byte-exact restore of every line");
        assertTrue(restored.unresolved().isEmpty());
        assertNoIntermediate();
    }
}
