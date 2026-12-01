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
        try (var files = Files.list(dir)) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith("[pdf-text]-")), "intermediate DOCX removed");
        }
    }

    @Test
    void previewShowsTheDocxTextAndLeavesNoIntermediateFile() throws Exception {
        Path source = pdf();
        var preview = service.previewFile(source.toString(), token(), null);
        assertFalse(preview.text().contains("Starriver"));
        assertTrue(preview.text().contains("Party A: [["), preview.text());
        assertTrue(preview.warnings().get(0).contains("DOCX"));
        try (var files = Files.list(dir)) { assertEquals(1, files.count()); }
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
}
