// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** patrol 20261203-1750: the xlsx version comparison showed print header/footer codes as added content. */
class VersionFileTextTest {

    @ParameterizedTest
    @ValueSource(strings = {"txt", "TXT", "md", "markdown", "json", "js", "mjs", "css", "html", "htm", "yml", "yaml"})
    void plainTextVersionDoesNotBecomeAnImageBecauseOfItsFirstLine(String extension) throws Exception {
        String original = "P1 synthetic baseline\nalpha original\nend\n";
        String changed = "P1 synthetic baseline\nalpha changed\nnew synthetic line\nend\n";
        String name = "notes/comparison." + extension;
        assertTrue(VersionController.versionText(original.getBytes(StandardCharsets.UTF_8), name).contains(original));
        assertTrue(VersionController.versionText(changed.getBytes(StandardCharsets.UTF_8), name).contains(changed));
    }

    @Test
    void plainTextVersionPreservesBomEncodingAndEmptyFiles() throws Exception {
        String text = "P1 合同条款\n保留中文正文\n";
        assertTrue(VersionController.versionText(("\ufeff" + text).getBytes(StandardCharsets.UTF_16LE), "条款.txt").contains(text));
        assertTrue(VersionController.versionText(new byte[0], "empty.txt").isBlank());
    }

    @Test
    void binaryAndUnrecognizedExtensionsKeepAutomaticDetection() throws Exception {
        byte[] image = "P1\n2 2\n0 1\n1 0\n".getBytes(StandardCharsets.US_ASCII);
        assertEquals("", VersionController.versionText(image, "image.pbm"));
        assertEquals("", VersionController.versionText(image, "image.unknown"));
    }

    @Test
    void presentationTextStillUsesOfficeExtraction() throws Exception {
        byte[] bytes;
        try (var deck = new org.apache.poi.xslf.usermodel.XMLSlideShow(); var out = new ByteArrayOutputStream()) {
            deck.createSlide().createTextBox().setText("P1 presentation clause");
            deck.write(out);
            bytes = out.toByteArray();
        }
        assertTrue(VersionController.versionText(bytes, "comparison.pptx").contains("P1 presentation clause"));
    }

    @Test
    void pdfTextStillUsesPdfExtraction() throws Exception {
        byte[] bytes;
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            doc.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(
                        org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText("P1 PDF clause");
                content.endText();
            }
            doc.save(out);
            bytes = out.toByteArray();
        }
        assertTrue(VersionController.versionText(bytes, "comparison.pdf").contains("P1 PDF clause"));
    }

    @Test
    void spreadsheetTextHasCellsAndSheetNamesButNoHeaderFooterCodes() throws Exception {
        byte[] bytes;
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("费用明细");
            sheet.createRow(0).createCell(0).setCellValue("差旅费 1200");
            sheet.getHeader().setCenter("&\"Times New Roman,Regular\"&12&A");
            sheet.getFooter().setCenter("&\"Times New Roman,Regular\"&12Page &P");
            wb.write(out);
            bytes = out.toByteArray();
        }
        String text = VersionController.versionText(bytes, "财务/New workbook.xlsx");
        assertTrue(text.contains("费用明细"), text);
        assertTrue(text.contains("差旅费 1200"), text);
        assertFalse(text.contains("&A") || text.contains("&P") || text.contains("Times New Roman"), text);
    }

    @Test
    void wordHeadersStayInTheComparisonText() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("正文条款");
            XWPFHeader header = doc.createHeader(HeaderFooterType.DEFAULT);
            header.createParagraph().createRun().setText("保密文件");
            doc.write(out);
            bytes = out.toByteArray();
        }
        String text = VersionController.versionText(bytes, "合同.docx");
        assertTrue(text.contains("正文条款") && text.contains("保密文件"), text);
    }
}
