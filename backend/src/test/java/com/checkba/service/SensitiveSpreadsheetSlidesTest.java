// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.sensitive.SensitiveMapping;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xslf.usermodel.*;
import org.apache.poi.xssf.usermodel.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Rectangle;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.checkba.service.SensitiveMultiRoundTest.allXml;
import static org.junit.jupiter.api.Assertions.*;

/** dev-board#1897: XLSX and PPTX de-identification and restore, original → redacted → edited → restored. */
class SensitiveSpreadsheetSlidesTest {
    @TempDir Path dir;
    private final SensitiveService service = new SensitiveService();
    private static final String PASSWORD = "sheet-slide-2026";
    private static final List<String> SECRETS = List.of("北京星河科技有限公司", "上海云帆贸易有限公司", "13800001111", "zhang.san@example.com");

    private SensitiveService.Options options() {
        return new SensitiveService.Options(List.of("COMPANY", "PHONE", "EMAIL"), "TOKEN", List.of(), List.of(), PASSWORD);
    }

    private Path workbook() throws Exception {
        Path file = dir.resolve("clients.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(file)) {
            XSSFSheet sheet = book.createSheet("客户");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("客户");
            header.createCell(1).setCellValue("电话");
            header.createCell(2).setCellValue("邮箱");
            Row row = sheet.createRow(1);
            row.createCell(0).setCellValue("北京星河科技有限公司");          // shared string
            row.createCell(1).setCellValue(13800001111d);                 // plain number cell
            row.createCell(2).setCellValue("zhang.san@example.com");
            Row second = sheet.createRow(2);
            second.createCell(0).setCellValue("上海云帆贸易有限公司");
            second.createCell(1).setCellValue(12345d);                    // ordinary amount stays numeric
            sheet.getHeader().setCenter("北京星河科技有限公司 内部资料");
            Drawing<?> drawing = sheet.createDrawingPatriarch();
            Comment comment = drawing.createCellComment(book.getCreationHelper().createClientAnchor());
            comment.setString(new XSSFRichTextString("请联系上海云帆贸易有限公司核实"));
            row.getCell(0).setCellComment(comment);
            book.write(out);
        }
        return file;
    }

    @Test
    void workbookCellsHeaderAndCommentsRoundTrip() throws Exception {
        Path source = workbook();
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(source.toString(), options(), "clients.xlsx", mapping);
        Path out = Path.of(redacted.path());
        String xml = allXml(out);
        for (String secret : SECRETS) assertFalse(xml.contains(secret), "leaked " + secret);
        String phoneCode = mapping.tokenFor("13800001111").orElseThrow();
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(out))) {
            Sheet sheet = book.getSheetAt(0);
            assertEquals(mapping.tokenFor("北京星河科技有限公司").orElseThrow(), sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals(CellType.STRING, sheet.getRow(1).getCell(1).getCellType(), "replaced number became text");
            // A former number cell carries the number-origin marker ('#') so restore can make it a number again.
            assertEquals(phoneCode.substring(0, phoneCode.length() - 15) + "#" + phoneCode.substring(phoneCode.length() - 15),
                    sheet.getRow(1).getCell(1).getStringCellValue());
            assertEquals(12345d, sheet.getRow(2).getCell(1).getNumericCellValue());
            assertEquals("客户", sheet.getSheetName(), "sheet names are not touched");
        }

        // Counterparty edits: adds a row reusing a placeholder, then returns the file.
        Path edited = dir.resolve("clients-returned.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(out)); OutputStream stream = Files.newOutputStream(edited)) {
            book.getSheetAt(0).createRow(3).createCell(0).setCellValue("备注：" + phoneCode + " 已确认");
            book.write(stream);
        }
        var restored = service.restoreFile(edited.toString(), mapping.restoreMap(), "clients-returned.xlsx");
        assertTrue(restored.unresolved().isEmpty(), restored.unresolved().toString());
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(restored.path())))) {
            XSSFSheet sheet = book.getSheetAt(0);
            assertEquals("北京星河科技有限公司", sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals(CellType.NUMERIC, sheet.getRow(1).getCell(1).getCellType(), "a number again after restore (CEO review #1880 item 6)");
            assertEquals(13800001111d, sheet.getRow(1).getCell(1).getNumericCellValue());
            assertEquals("zhang.san@example.com", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals("备注：13800001111 已确认", sheet.getRow(3).getCell(0).getStringCellValue());
            assertEquals("北京星河科技有限公司 内部资料", sheet.getHeader().getCenter());
            assertEquals("请联系上海云帆贸易有限公司核实", sheet.getRow(1).getCell(0).getCellComment().getString().getString());
        }
    }

    @Test
    void maskModeAlsoCoversWorkbooks() throws Exception {
        var result = service.processFile(workbook().toString(), new SensitiveService.Options(
                List.of("COMPANY", "PHONE", "EMAIL"), "MASK", List.of(), List.of(), null));
        String xml = allXml(Path.of(result.path()));
        for (String secret : SECRETS) assertFalse(xml.contains(secret), "leaked " + secret);
        assertEquals("", result.recoveryKit());
    }

    private Path deck() throws Exception {
        Path file = dir.resolve("pitch.pptx");
        try (XMLSlideShow show = new XMLSlideShow(); OutputStream out = Files.newOutputStream(file)) {
            XSLFSlide slide = show.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.setAnchor(new Rectangle(20, 20, 400, 60));
            XSLFTextParagraph paragraph = box.addNewTextParagraph();
            paragraph.addNewTextRun().setText("致：北京星河");
            XSLFTextRun bold = paragraph.addNewTextRun();
            bold.setText("科技有限公司");           // entity split across two runs
            bold.setBold(true);
            XSLFTable table = slide.createTable(2, 2);
            table.setAnchor(new Rectangle(20, 120, 400, 80));
            table.getCell(0, 0).setText("对方");
            table.getCell(0, 1).setText("上海云帆贸易有限公司");
            table.getCell(1, 0).setText("电话");
            table.getCell(1, 1).setText("13800001111");
            XSLFNotes notes = show.getNotesSlide(slide);
            for (XSLFTextShape shape : notes.getPlaceholders()) {
                if (shape.getTextType() == org.apache.poi.sl.usermodel.Placeholder.BODY) shape.setText("讲者备注：zhang.san@example.com");
            }
            show.write(out);
        }
        return file;
    }

    @Test
    void slidesTablesAndNotesRoundTrip() throws Exception {
        Path source = deck();
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(source.toString(), options(), "pitch.pptx", mapping);
        Path out = Path.of(redacted.path());
        String xml = allXml(out);
        for (String secret : SECRETS) assertFalse(xml.contains(secret), "leaked " + secret);
        assertTrue(xml.contains("<a:b") || xml.contains("b=\"1\""), "run formatting kept");

        // Counterparty adds a slide that quotes a placeholder.
        Path edited = dir.resolve("pitch-returned.pptx");
        String cloud = mapping.tokenFor("上海云帆贸易有限公司").orElseThrow();
        try (XMLSlideShow show = new XMLSlideShow(Files.newInputStream(out)); OutputStream stream = Files.newOutputStream(edited)) {
            XSLFTextBox box = show.createSlide().createTextBox();
            box.setAnchor(new Rectangle(20, 20, 400, 60));
            box.setText("对方意见：" + cloud + "同意");
            show.write(stream);
        }
        var restored = service.restoreFile(edited.toString(), mapping.restoreMap(), "pitch-returned.pptx");
        assertTrue(restored.unresolved().isEmpty(), restored.unresolved().toString());
        try (XMLSlideShow show = new XMLSlideShow(Files.newInputStream(Path.of(restored.path())))) {
            XSLFSlide first = show.getSlides().get(0);
            List<String> texts = new ArrayList<>();
            for (XSLFShape shape : first.getShapes()) {
                if (shape instanceof XSLFTextShape text) texts.add(text.getText());
                if (shape instanceof XSLFTable table) for (var row : table.getRows()) for (var cell : row.getCells()) texts.add(cell.getText());
            }
            assertTrue(texts.contains("致：北京星河科技有限公司"), texts.toString());
            assertTrue(texts.containsAll(List.of("上海云帆贸易有限公司", "13800001111")), texts.toString());
            String notes = java.util.Arrays.stream(show.getNotesSlide(first).getPlaceholders()).map(XSLFTextShape::getText).reduce("", String::concat);
            assertTrue(notes.contains("zhang.san@example.com"), notes);
            assertEquals("对方意见：上海云帆贸易有限公司同意",
                    ((XSLFTextShape) show.getSlides().get(1).getShapes().get(0)).getText());
        }
    }

    @Test
    void chartSourceWorkbookEmbeddedInSlidesIsProcessed() throws Exception {
        // A pptx carrying an embedded workbook (as chart data does): the embedded cells are redacted too.
        Path inner = workbook();
        Path deck = deck();
        Path withEmbedding = dir.resolve("chart.pptx");
        try (var in = new java.util.zip.ZipInputStream(Files.newInputStream(deck));
             var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(withEmbedding))) {
            java.util.zip.ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                zip.write(in.readAllBytes());
                zip.closeEntry();
            }
            zip.putNextEntry(new java.util.zip.ZipEntry("ppt/embeddings/Microsoft_Excel_Worksheet1.xlsx"));
            zip.write(Files.readAllBytes(inner));
            zip.closeEntry();
        }
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(withEmbedding.toString(), options(), null, mapping);
        byte[] embedded = null;
        try (var in = new java.util.zip.ZipInputStream(Files.newInputStream(Path.of(redacted.path())))) {
            java.util.zip.ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) if (entry.getName().endsWith(".xlsx")) embedded = in.readAllBytes();
        }
        assertNotNull(embedded);
        Path extracted = dir.resolve("embedded.xlsx");
        Files.write(extracted, embedded);
        String xml = allXml(extracted);
        for (String secret : SECRETS) assertFalse(xml.contains(secret), "embedded leaked " + secret);
        var restored = service.restoreFile(redacted.path(), mapping.restoreMap(), null);
        assertTrue(restored.counts().get("RESTORED") > 0);
    }

    /** CEO re-review #1880: workbooks streamed by POI SXSSF (data-descriptor zip entries) must open. */
    @Test
    void streamedSxssfWorkbookRoundTrips() throws Exception {
        Path file = dir.resolve("streamed.xlsx");
        try (var book = new org.apache.poi.xssf.streaming.SXSSFWorkbook(); OutputStream out = Files.newOutputStream(file)) {
            Row row = book.createSheet("S").createRow(0);
            row.createCell(0).setCellValue("北京星河科技有限公司");
            row.createCell(1).setCellValue("13800001111");
            book.write(out);
        }
        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(file.toString(), options(), "streamed.xlsx", mapping);
        String xml = allXml(Path.of(redacted.path()));
        assertFalse(xml.contains("星河") || xml.contains("13800001111"));
        var restored = service.restoreFile(redacted.path(), mapping.restoreMap(), null);
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(restored.path())))) {
            assertEquals("北京星河科技有限公司", book.getSheetAt(0).getRow(0).getCell(0).getStringCellValue());
        }
    }

    /**
     * CEO re-review #1880: only a cell that was a NUMBER before redaction becomes a number again.
     * An inline-text cell holding the same digits stays text, even after the counterparty re-saves.
     */
    @Test
    void onlyOriginallyNumericCellsComeBackAsNumbers() throws Exception {
        Path file = dir.resolve("mixed.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(); OutputStream out = Files.newOutputStream(file)) {
            Row row = book.createSheet("S").createRow(0);
            row.createCell(0).setCellValue(13800001111d);          // number
            row.createCell(1).setCellValue("13800001111");         // text (shared string)
            book.write(out);
        }
        // Make B1 an inline string, as some writers do.
        Path inline = dir.resolve("mixed-inline.xlsx");
        rewriteSheet(file, inline, xml -> xml.replaceFirst("<c r=\"B1\" t=\"s\"([^>]*)><v>\\d+</v></c>",
                "<c r=\"B1\" t=\"inlineStr\"$1><is><t>13800001111</t></is></c>"));
        assertTrue(SensitiveMultiRoundTest.read(inline, "xl/worksheets/sheet1.xml").contains("inlineStr"), "fixture has an inline text cell");

        SensitiveMapping mapping = SensitiveMapping.create();
        var redacted = service.processFile(inline.toString(), options(), null, mapping);
        // Counterparty opens and re-saves the file (markers must survive an ordinary editor round trip).
        Path resaved = dir.resolve("resaved.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(redacted.path()))); OutputStream out = Files.newOutputStream(resaved)) {
            book.write(out);
        }
        var restored = service.restoreFile(resaved.toString(), mapping.restoreMap(), null);
        assertTrue(restored.unresolved().isEmpty(), restored.unresolved().toString());
        try (XSSFWorkbook book = new XSSFWorkbook(Files.newInputStream(Path.of(restored.path())))) {
            Row row = book.getSheetAt(0).getRow(0);
            assertEquals(CellType.NUMERIC, row.getCell(0).getCellType(), "was a number");
            assertEquals(13800001111d, row.getCell(0).getNumericCellValue());
            assertEquals(CellType.STRING, row.getCell(1).getCellType(), "was text: stays text");
            assertEquals("13800001111", row.getCell(1).getStringCellValue());
        }
    }

    private static void rewriteSheet(Path in, Path out, java.util.function.UnaryOperator<String> edit) throws Exception {
        try (var zin = new java.util.zip.ZipInputStream(Files.newInputStream(in));
             var zout = new java.util.zip.ZipOutputStream(Files.newOutputStream(out))) {
            java.util.zip.ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                byte[] bytes = zin.readAllBytes();
                if (e.getName().equals("xl/worksheets/sheet1.xml")) bytes = edit.apply(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                zout.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
                zout.write(bytes);
                zout.closeEntry();
            }
        }
    }
}
