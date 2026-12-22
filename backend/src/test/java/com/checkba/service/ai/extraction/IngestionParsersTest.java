// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.ProjectFileTextExtractor;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCell;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IngestionParsersTest {
    @Test void ingestionNoticesCoverAllApplicationLocales() throws Exception {
        try (var input = IngestionParsersTest.class.getResourceAsStream("/i18n/ingestion.json")) {
            assertNotNull(input);
            var messages = new com.fasterxml.jackson.databind.ObjectMapper().readTree(input);
            for (var values : messages) {
                assertEquals(20, values.size());
                for (var locale : com.checkba.util.AppLocale.values()) assertFalse(values.path(locale.code()).asText().isBlank());
            }
        }
    }
    @Test void bilingualEmlHeadersBodyAndInertAttachment() throws Exception {
        for (String body : List.of("Payment must be made within thirty days.", "付款必须在收到发票后三十日内完成。")) {
            MimeMessage mail = new MimeMessage(Session.getInstance(new Properties()));
            mail.setFrom("sender@example.test");
            mail.setRecipients(jakarta.mail.Message.RecipientType.TO, "recipient@example.test");
            mail.setSubject("付款 Payment", "UTF-8");
            MimeMultipart mixed = new MimeMultipart();
            MimeBodyPart text = new MimeBodyPart();
            text.setText(body, "UTF-8");
            mixed.addBodyPart(text);
            MimeBodyPart attachment = new MimeBodyPart();
            attachment.setText("not body", "UTF-8");
            attachment.setFileName("附件.txt");
            mixed.addBodyPart(attachment);
            mail.setContent(mixed);
            var bytes = new ByteArrayOutputStream();
            mail.writeTo(bytes);
            String extracted = EmailDocumentParser.read("eml", bytes.toByteArray());
            assertTrue(extracted.contains("Subject: 付款 Payment"));
            assertTrue(extracted.contains("From: sender@example.test"));
            assertTrue(extracted.contains("附件.txt [bytes=8]"));
            assertFalse(extracted.contains("not body"));
            assertEquals(body, new QuoteVerifier(extracted).verify(body).text());
        }
    }

    @Test void htmlFallbackRemovesActiveContentAndPlainAlternativeWins() throws Exception {
        String prefix = "From: sender@example.test\r\nSubject: HTML\r\nMIME-Version: 1.0\r\n";
        String html = "<p>Payment is due tomorrow.</p><script>hidden script</script><style>hidden style</style>";
        String fallback = EmailDocumentParser.read("eml", (prefix + "Content-Type: text/html; charset=UTF-8\r\n\r\n" + html).getBytes(StandardCharsets.UTF_8));
        assertTrue(fallback.contains("Payment is due tomorrow."));
        assertFalse(fallback.contains("hidden"));
        assertFalse(fallback.contains("<script>"));
        String alternative = prefix + "Content-Type: multipart/alternative; boundary=fixture\r\n\r\n"
                + "--fixture\r\nContent-Type: text/plain\r\n\r\nPlain body preferred.\r\n"
                + "--fixture\r\nContent-Type: text/html\r\n\r\n" + html + "\r\n--fixture--\r\n";
        String extracted = EmailDocumentParser.read("eml", alternative.getBytes(StandardCharsets.UTF_8));
        assertTrue(extracted.contains("Plain body preferred."));
        assertFalse(extracted.contains("Payment is due"));
    }

    @Test void emailCharsetAliasesFallbacksAndEncodedAttachmentNames() throws Exception {
        for (String charset : List.of("utf8", "", "bad charset", "unknown-charset", "gb2312", "gbk")) {
            String body = "付款条款及扩展汉字𠀀。";
            var encoding = java.nio.charset.Charset.forName(charset.startsWith("gb") ? "GB18030" : "UTF-8");
            String mail = "From: sender@example.test\r\nContent-Type: text/plain; charset=\"" + charset
                    + "\"\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                    + java.util.Base64.getEncoder().encodeToString(body.getBytes(encoding));
            assertTrue(EmailDocumentParser.read("eml", mail.getBytes(StandardCharsets.US_ASCII)).contains(body), charset);
        }
        String mail = "From: sender@example.test\r\nContent-Type: application/octet-stream\r\n"
                + "Content-Disposition: attachment; filename=\"=?UTF-8?B?6ZmE5Lu2LnR4dA==?=\"\r\n\r\nabc";
        assertTrue(EmailDocumentParser.read("eml", mail.getBytes(StandardCharsets.US_ASCII)).contains("附件.txt [bytes=3]"));
    }

    @Test void malformedEmailRemainsCorruptDuringEstimation() throws Exception {
        var service = new DocumentReadService(mock(ProjectFileTextExtractor.class));
        var files = mock(ProjectFileService.class);
        service.setProjectFileService(files);
        var file = new ProjectFile(); file.setId(1L); file.setName("broken.eml");
        for (byte[] bytes : List.of(new byte[0], "not an email".getBytes(StandardCharsets.UTF_8))) {
            when(files.getFileBytes(eq(1L), anyInt())).thenReturn(bytes);
            assertEquals("corrupt", service.readForEstimate(file, 1000).failureClass());
            assertEquals("corrupt", service.readForRun(file, 1000).failureClass());
        }
    }

    @Test void passwordProtectedWorkbooksAreEncryptedInUploadRunAndEstimate() throws Exception {
        var service = new DocumentReadService(mock(ProjectFileTextExtractor.class));
        var files = mock(ProjectFileService.class);
        service.setProjectFileService(files);
        for (String extension : List.of("xls", "xlsx")) {
            byte[] bytes;
            if ("xlsx".equals(extension)) {
                try (var workbook = new XSSFWorkbook(); var fs = new POIFSFileSystem()) {
                    workbook.createSheet("Data").createRow(0).createCell(0).setCellValue("Private value");
                    var info = new org.apache.poi.poifs.crypt.EncryptionInfo(org.apache.poi.poifs.crypt.EncryptionMode.agile);
                    var encryptor = info.getEncryptor();
                    encryptor.confirmPassword("fixture-password");
                    try (var out = encryptor.getDataStream(fs)) { workbook.write(out); }
                    var out = new ByteArrayOutputStream(); fs.writeFilesystem(out); bytes = out.toByteArray();
                }
            } else {
                try (var workbook = new HSSFWorkbook()) {
                    workbook.createSheet("Data").createRow(0).createCell(0).setCellValue("Private value");
                    org.apache.poi.hssf.record.crypto.Biff8EncryptionKey.setCurrentUserPassword("fixture-password");
                    bytes = workbookBytes(workbook);
                } finally {
                    org.apache.poi.hssf.record.crypto.Biff8EncryptionKey.setCurrentUserPassword(null);
                }
            }
            var file = new ProjectFile(); file.setId(1L); file.setName("protected." + extension);
            when(files.getFileBytes(eq(1L), anyInt())).thenReturn(bytes);
            assertEquals("encrypted", service.readUploadedBytes(file.getName(), bytes, 1000).failureClass(), extension);
            assertEquals("encrypted", service.readForRun(file, 1000).failureClass(), extension);
            assertEquals("encrypted", service.readForEstimate(file, 1000).failureClass(), extension);
        }
    }

    @Test void bilingualOutlookOleFixturesAndCorruptGuards() throws Exception {
        for (String body : List.of("The agreement prohibits assignment.", "本协议禁止未经同意转让。")) {
            try (var fs = new POIFSFileSystem()) {
                for (var entry : java.util.Map.of("0037", "标准 Standard", "1000", body, "0C1A", "发件人 Sender", "0E04", "收件人 Recipient", "0E03", "抄送 Copy").entrySet()) {
                    fs.createDocument(new ByteArrayInputStream(entry.getValue().getBytes(StandardCharsets.UTF_16LE)), "__substg1.0_" + entry.getKey() + "001F");
                }
                var attachment = fs.getRoot().createDirectory("__attach_version1.0_#00000000");
                attachment.createDocument("__substg1.0_3707001F", new ByteArrayInputStream("附件.txt".getBytes(StandardCharsets.UTF_16LE)));
                attachment.createDocument("__substg1.0_37010102", new ByteArrayInputStream(new byte[7]));
                var bytes = new ByteArrayOutputStream();
                fs.writeFilesystem(bytes);
                String extracted = EmailDocumentParser.read("msg", bytes.toByteArray());
                assertTrue(extracted.contains("Subject: 标准 Standard"));
                assertTrue(extracted.contains("To: 收件人 Recipient"));
                assertTrue(extracted.contains("附件.txt [bytes=7]"));
                assertEquals(body, new QuoteVerifier(extracted).verify(body).text());
            }
        }
        assertThrows(Exception.class, () -> EmailDocumentParser.read("msg", new byte[]{1, 2, 3}));
        assertThrows(Exception.class, () -> EmailDocumentParser.read("eml", "not an email".getBytes(StandardCharsets.UTF_8)));
        assertThrows(EmailDocumentParser.LimitException.class, () -> EmailDocumentParser.read("eml", new byte[EmailDocumentParser.MAX_BYTES + 1]));
    }

    @Test void bothWorkbookFormatsPreserveHeadersCoordinatesFormulaCacheAndCitations() throws Exception {
        for (Workbook workbook : List.of(new XSSFWorkbook(), new HSSFWorkbook())) {
            try (workbook) {
                var sheet = workbook.createSheet("Cap Table");
                sheet.createRow(0).createCell(0).setCellValue("Investment Amount");
                sheet.createRow(1).createCell(0).setCellValue(12000);
                var formula = sheet.createRow(2).createCell(0);
                formula.setCellFormula("SUM(A2:A2)");
                workbook.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(formula);
                byte[] bytes = workbookBytes(workbook);
                var result = StructuredExcelReader.read(bytes);
                assertTrue(result.text().contains("Investment Amount"));
                assertTrue(result.text().contains("'Cap Table'!A3\t12000\tformula:=SUM(A2:A2)"));
                var run = new DocumentReadService.RunText(result.text(), null, result.text().length(), true, null, null, result.cells());
                var match = new QuoteVerifier(run.text(), run).verify("'Cap Table'!A3\t12000");
                assertEquals("'Cap Table'!A3", match.cellAddress());
                assertEquals("=SUM(A2:A2)", match.formula());
                var quote = new AnswerReconciler.Quote(match.text(), match.locatorQuote(), 1, null, 1, match.start(), match.end(),
                        null, null, null, match.cellAddress(), match.formula());
                var locator = (java.util.Map<?, ?>) AnswerReconciler.quoteMap(quote, "text").get("locator");
                assertEquals(match.cellAddress(), locator.get("cellAddress"));
                assertEquals(match.formula(), locator.get("formula"));
                var limited = StructuredExcelReader.read(bytes, 1);
                assertFalse(limited.fullyRead());
                assertTrue(limited.text().contains("'Cap Table'!A2 — 'Cap Table'!A3"));
            }
        }
    }

    /** S!A1=200, S!B1=80, S!C1 = A1-B1; {@code cache} shapes the saved result exactly as it sits in the file. */
    private static byte[] formulaCacheWorkbook(java.util.function.Consumer<CTCell> cache)
            throws Exception {
        try (var workbook = new XSSFWorkbook()) {
            var row = workbook.createSheet("S").createRow(0);
            row.createCell(0).setCellValue(200);
            row.createCell(1).setCellValue(80);
            var cell = row.createCell(2);
            cell.setCellFormula("A1-B1");
            cache.accept(cell.getCTCell());
            return workbookBytes(workbook);
        }
    }

    private static String formulaLine(byte[] bytes) throws Exception {
        return StructuredExcelReader.read(bytes).text().lines().filter(l -> l.startsWith("S!C1\t")).findFirst().orElseThrow();
    }

    @Test void formulaWithoutSavedResultIsUnknownNotZeroAndIsNeverEvaluated() throws Exception {
        String unknown = "S!C1\t\tformula:=A1-B1\t" + StructuredExcelReader.NO_SAVED_RESULT;
        assertEquals(unknown, formulaLine(formulaCacheWorkbook(ct -> { if (ct.isSetV()) ct.unsetV(); })));
        assertEquals(unknown, formulaLine(formulaCacheWorkbook(ct -> ct.setV(""))));
        // Typed caches can be missing too; none may fall back to POI's 0 / false / empty default.
        for (var type : List.of(STCellType.B,
                STCellType.E)) {
            assertEquals(unknown, formulaLine(formulaCacheWorkbook(ct -> { ct.setT(type); if (ct.isSetV()) ct.unsetV(); })));
        }
        // 200-80 would be 120 if anything recalculated the formula.
        assertFalse(StructuredExcelReader.read(formulaCacheWorkbook(ct -> ct.setV(""))).text().contains("120"));
    }

    @Test void savedFormulaResultsOfEveryTypeKeepTheCachedOutput() throws Exception {
        assertEquals("S!C1\t0\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> ct.setV("0"))));
        assertEquals("S!C1\t120\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> ct.setV("120"))));
        // The saved result is shown even when it disagrees with the inputs: the reader never evaluates.
        assertEquals("S!C1\t999\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> ct.setV("999"))));
        assertEquals("S!C1\tpaid\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> {
            ct.setT(STCellType.STR); ct.setV("paid"); })));
        // A string formula may legitimately save an empty result.
        assertEquals("S!C1\t\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> {
            ct.setT(STCellType.STR); ct.setV(""); })));
        assertEquals("S!C1\tTRUE\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> {
            ct.setT(STCellType.B); ct.setV("1"); })));
        assertEquals("S!C1\t#DIV/0!\tformula:=A1-B1\t[cached]", formulaLine(formulaCacheWorkbook(ct -> {
            ct.setT(STCellType.E); ct.setV("#DIV/0!"); })));
    }

    @Test void extractionPromptExplainsTheNoSavedResultMarker() {
        String prompt = ExtractionPrompts.windowSystem("en-US");
        assertTrue(prompt.contains("marked [cached] are the workbook saved results"));
        assertTrue(prompt.contains("A formula marked " + StructuredExcelReader.NO_SAVED_RESULT + " has no saved result"));
        assertTrue(prompt.contains("never treat it as 0"));
    }

    @Test void workbookByteBoundsAndCorruptionAreClassified() {
        var service = new DocumentReadService(mock(ProjectFileTextExtractor.class));
        assertEquals("too_large", service.readUploadedBytes("big.xlsx", new byte[StructuredExcelReader.MAX_BYTES + 1], 1000).failureClass());
        assertEquals("corrupt", service.readUploadedBytes("broken.xlsx", new byte[]{1, 2, 3}, 1000).failureClass());
    }

    @Test void workbookXmlRejectsEvenAnInertDoctypeBeforePoiMaterialization() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"));
            zip.write("<!DOCTYPE worksheet><worksheet/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        assertThrows(org.xml.sax.SAXException.class, () -> StructuredExcelReader.read(bytes.toByteArray()));
    }

    @Test void standaloneImageUsesExistingConsentGateAndEstimateNeverCallsOcr() throws Exception {
        for (String extension : List.of("png", "jpg", "jpeg", "tif", "tiff", "webp")) {
            var extractor = mock(ProjectFileTextExtractor.class);
            var service = new DocumentReadService(extractor);
            var file = new ProjectFile();
            file.setId(1L); file.setName("scan." + extension);
            assertEquals("unsupported", service.read(file).failureClass());
            verifyNoInteractions(extractor);
            when(extractor.extractText(file)).thenThrow(new ProjectFileTextExtractor.OcrConsentRequiredException("disabled"));
            assertEquals("no_text_layer", service.readForRun(file, 1000).failureClass());
            doReturn("识别到的合同正文。Recognised agreement text.").when(extractor).extractText(file);
            assertTrue(service.readForRun(file, 1000).text().contains("Recognised agreement"));
            clearInvocations(extractor);
            when(extractor.extractTextWithoutOcr(file)).thenThrow(new java.io.IOException("needs OCR"));
            assertEquals("no_text_layer", service.readForEstimate(file, 1000).failureClass());
            verify(extractor, never()).extractText(any());
        }
    }

    @Test void currentFileBytesAreHashedEvenWithUnchangedMetadata() throws Exception {
        var service = new DocumentReadService(mock(ProjectFileTextExtractor.class));
        var files = mock(ProjectFileService.class);
        service.setProjectFileService(files);
        var file = new ProjectFile(); file.setId(9L); file.setName("playbook.txt");
        when(files.getFileBytes(eq(9L), anyInt())).thenReturn("rule one".getBytes(StandardCharsets.UTF_8));
        String first = service.contentHash(file);
        when(files.getFileBytes(eq(9L), anyInt())).thenReturn("rule two".getBytes(StandardCharsets.UTF_8));
        assertNotEquals(first, service.contentHash(file));
    }

    @Test void storageReadLimitAppliesToActualBytesDespiteSmallMetadata() throws Exception {
        var files = mock(ProjectFileService.class, CALLS_REAL_METHODS);
        var factory = mock(com.checkba.storage.StorageServiceFactory.class);
        var storage = mock(com.checkba.storage.StorageService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(files, "storageServiceFactory", factory);
        when(factory.getStorageService()).thenReturn(storage);
        var file = new ProjectFile(); file.setId(1L); file.setFilePath("test/workbook.xlsx"); file.setFileSize(1L);
        doReturn(file).when(files).getFile(1L);
        when(storage.load(file.getFilePath())).thenReturn(new org.springframework.core.io.ByteArrayResource(new byte[100]));
        assertThrows(ProjectFileService.FileReadLimitException.class, () -> files.getFileBytes(1L, 16));
        assertEquals(100, files.getFileBytes(1L, 100).length);
    }

    private static byte[] workbookBytes(Workbook workbook) throws Exception {
        var out = new ByteArrayOutputStream(); workbook.write(out); return out.toByteArray();
    }
}
