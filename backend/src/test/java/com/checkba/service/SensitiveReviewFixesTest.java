// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.sensitive.SensitiveMapping;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static com.checkba.service.SensitiveMultiRoundTest.allXml;
import static com.checkba.service.SensitiveMultiRoundTest.read;
import static com.checkba.service.SensitiveMultiRoundTest.writeZip;
import static org.junit.jupiter.api.Assertions.*;

/**
 * CEO review of PR #1880 (dev-board#1897). Each test failed on the reviewed code and passes after the
 * fix; they only use APIs that existed before the fix so they can be run against it.
 */
class SensitiveReviewFixesTest {
    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();
    private static final String PASSWORD = "review-fixes-2026";
    private static final String W = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"";
    private static final String TYPES = "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>";
    private static final String RELS = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>";

    private SensitiveService.Options options(String mode, String... custom) {
        return new SensitiveService.Options(List.of("COMPANY", "PHONE", "EMAIL"), mode, List.of(custom), List.of(), mode.equals("TOKEN") ? PASSWORD : null);
    }

    /** Item 1: the leftover report must never contain restored originals (Chinese has no spaces to stop a look-back). */
    @Test
    void unresolvedReportNeverEchoesARestoredOriginal() throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        String company = mapping.add("北京星河科技有限公司", "COMPANY", "公司名称", Set.of());
        String phone = mapping.add("13800001111", "PHONE", "手机号", Set.of());
        Path edited = dir.resolve("returned.docx");
        writeZip(edited, Map.of("[Content_Types].xml", TYPES, "_rels/.rels", RELS, "word/document.xml",
                "<w:document " + W + "><w:body><w:p><w:r><w:t>甲方：" + company + "，电话" + phone.substring(2) + "</w:t></w:r></w:p>"
                        + "<w:p><w:r><w:t>乙方联系人" + phone.substring(0, phone.length() - 2) + "</w:t></w:r></w:p></w:body></w:document>"));
        var restored = service.restoreFile(edited.toString(), mapping.restoreMap(), null);
        assertTrue(read(Path.of(restored.path()), "word/document.xml").contains("甲方：北京星河科技有限公司，电话"));
        assertFalse(restored.unresolved().isEmpty());
        for (var row : restored.unresolved()) {
            String placeholder = (String) row.get("placeholder");
            assertFalse(placeholder.contains("13800001111"), placeholder);
            String name = "北京星河科技有限公司";
            for (int i = 0; i + 2 <= name.length(); i++) {
                assertFalse(placeholder.contains(name.substring(i, i + 2)), "report echoes original text: " + placeholder);
            }
            assertFalse(placeholder.contains("电话") || placeholder.contains("联系人"), "report reaches into document text: " + placeholder);
            assertEquals("damaged", row.get("reason"));
        }
    }

    private Path formulaWorkbook() throws Exception {
        Path file = dir.resolve("formulas.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(file)) {
            Row row = book.createSheet("S").createRow(0);
            row.createCell(0).setCellValue(13800001111d);
            row.createCell(1).setCellFormula("A1");
            row.createCell(2).setCellFormula("A1&\"\"");
            row.createCell(3).setCellValue(15000d);
            row.createCell(4).setCellValue(500d);
            book.getCreationHelper().createFormulaEvaluator().evaluateAll(); // cache 13800001111 in B1/C1
            book.write(out);
        }
        String xml = allXml(file);
        assertTrue(xml.contains("1.3800001111E10") || xml.contains("13800001111"), "fixture caches the formula results");
        return file;
    }

    /** Item 2: a formula's cached value must not keep the original (numeric or scientific form). */
    @Test
    void formulaCachesDoNotKeepOriginalsAndWorkbookRecalculates() throws Exception {
        Path source = formulaWorkbook();
        SensitiveMapping mapping = SensitiveMapping.create();
        for (String mode : List.of("MASK", "TOKEN")) {
            var result = service.processFile(source.toString(), options(mode), null, mapping);
            String xml = allXml(Path.of(result.path()));
            for (String form : List.of("13800001111", "1.3800001111E10", "1.3800001111E+10", "13800001111.0")) {
                assertFalse(xml.contains(form), mode + " leaked " + form);
            }
            assertTrue(read(Path.of(result.path()), "xl/workbook.xml").contains("fullCalcOnLoad=\"1\""), mode);
            try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(result.path())))) {
                assertEquals("A1", book.getSheetAt(0).getRow(0).getCell(1).getCellFormula(), "formula kept");
            }
        }
    }

    /** Item 6: number cells are whole values: a term never cuts inside an amount, and restore gives numbers back. */
    @Test
    void numberCellsAreMatchedWholeAndRestoredAsNumbers() throws Exception {
        Path source = formulaWorkbook();
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(source.toString(), options("TOKEN", "500"), null, mapping);
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(redacted.path())))) {
            Row row = book.getSheetAt(0).getRow(0);
            assertEquals(CellType.NUMERIC, row.getCell(3).getCellType(), "15000 untouched");
            assertEquals(15000d, row.getCell(3).getNumericCellValue());
            String token = mapping.tokenFor("500").orElseThrow();
            assertEquals(token.substring(0, token.length() - 15) + "#" + token.substring(token.length() - 15),
                    row.getCell(4).getStringCellValue(), "whole-cell 500 redacted, marked as a former number");
        }
        var restored = service.restoreFile(redacted.path(), mapping.restoreMap(), null);
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(restored.path())))) {
            Row row = book.getSheetAt(0).getRow(0);
            assertEquals(CellType.NUMERIC, row.getCell(0).getCellType());
            assertEquals(13800001111d, row.getCell(0).getNumericCellValue());
            assertEquals(CellType.NUMERIC, row.getCell(4).getCellType());
            assertEquals(500d, row.getCell(4).getNumericCellValue());
        }
    }

    /** Item 5: terms in the project mapping apply in mask mode and to PDFs, not just to token rounds. */
    @Test
    void mappingTermsApplyInMaskModeAndPdfPreview() throws Exception {
        SensitiveMapping mapping = SensitiveMapping.create();
        mapping.add("星河", "CUSTOM", "自定义", Set.of()); // e.g. a short name added in the mapping tab
        Path text = dir.resolve("memo.txt");
        Files.writeString(text, "本案由星河负责联络。");
        var masked = service.processFile(text.toString(), options("MASK"), null, mapping);
        assertFalse(Files.readString(Path.of(masked.path())).contains("星河"));
        assertEquals(1, mapping.entries.size(), "a mask round never adds codes");

        Path pdf = dir.resolve("memo.pdf");
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                cs.beginText();
                cs.setFont(new org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(72, 700);
                cs.showText("Counterparty Starriver confirmed.");
                cs.endText();
            }
            document.save(pdf.toFile());
        }
        SensitiveMapping latin = SensitiveMapping.create();
        latin.add("Starriver", "CUSTOM", "自定义", Set.of());
        var preview = service.previewFile(pdf.toString(), options("MASK"), latin);
        assertFalse(preview.text().contains("Starriver"), preview.text());
        assertEquals(1, preview.counts().get("CUSTOM"));
    }

    /** Item 4: embedded packages share one budget; too many embedded Office files are refused. */
    @Test
    void tooManyEmbeddedOfficeFilesAreRefused() throws Exception {
        Path inner = dir.resolve("inner.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(inner)) {
            book.createSheet("S").createRow(0).createCell(0).setCellValue("13800001111");
            book.write(out);
        }
        byte[] innerBytes = Files.readAllBytes(inner);
        Path outer = dir.resolve("many.pptx");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("ppt/presentation.xml"));
            zip.write("<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"/>".getBytes());
            zip.closeEntry();
            for (int i = 0; i < 40; i++) {
                zip.putNextEntry(new ZipEntry("ppt/embeddings/Microsoft_Excel_Worksheet" + i + ".xlsx"));
                zip.write(innerBytes);
                zip.closeEntry();
            }
        }
        Files.write(outer, bytes.toByteArray());
        var error = assertThrows(IllegalArgumentException.class, () -> service.processFile(outer.toString(), options("MASK"), null, null));
        assertTrue(error.getMessage().contains("嵌入") || error.getMessage().contains("embedded"), error.getMessage());
    }
}
