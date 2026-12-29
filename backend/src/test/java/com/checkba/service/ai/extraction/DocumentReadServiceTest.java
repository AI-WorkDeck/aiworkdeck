// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.ProjectFileTextExtractor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/** 读取口径（dev-board#2506）：review_files 的失败分类原样保留；抽取运行按页读 PDF、超长只读前面并如实标出。 */
class DocumentReadServiceTest {

    private final ProjectFileTextExtractor extractor = Mockito.mock(ProjectFileTextExtractor.class);
    private final ProjectFileService files = Mockito.mock(ProjectFileService.class);

    private DocumentReadService service() {
        DocumentReadService s = new DocumentReadService(extractor);
        s.setProjectFileService(files);
        return s;
    }

    private static ProjectFile file(long id, String name) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setName(name);
        f.setProjectId(7L);
        f.setFileType(name.substring(name.lastIndexOf('.') + 1));
        return f;
    }

    @Test
    @DisplayName("PR #2416 复核 #4：超过 50MB 的非 PDF 文件，开跑前的预估与运行同样去读（运行对它们没有 50MB 闸），预估不再少算")
    void estimateReadsLargeNonPdfLikeTheRun(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        java.nio.file.Path onDisk = java.nio.file.Files.writeString(tmp.resolve("big.html"),
                "<html><body><p>第一条 本合同有效期三年。</p></body></html>", java.nio.charset.StandardCharsets.UTF_8);
        var storageFactory = Mockito.mock(com.checkba.storage.StorageServiceFactory.class);
        var storage = Mockito.mock(com.checkba.storage.StorageService.class);
        when(storageFactory.getStorageService()).thenReturn(storage);
        when(storage.load("projects/7/big.html")).thenReturn(new org.springframework.core.io.FileSystemResource(onDisk));
        var real = new ProjectFileTextExtractor(new com.checkba.service.DocumentTextService(storageFactory),
                Mockito.mock(com.checkba.service.ai.context.FileContentExtractorService.class), files, null,
                Mockito.mock(com.checkba.service.meeting.MeetingRecordingService.class));
        DocumentReadService s = new DocumentReadService(real);
        ProjectFile big = file(30, "big.html");
        big.setFilePath("projects/7/big.html");
        big.setFileSize(60L * 1024 * 1024);
        big.setIsFolder(false);
        DocumentReadService.RunText run = s.readForRun(big, 100_000);
        DocumentReadService.RunText est = s.readForEstimate(big, 100_000);
        assertNull(run.failureClass());
        assertNull(est.failureClass(), "estimate reads what the run reads: " + est.reason());
        assertEquals(run.text(), est.text());
    }

    @Test
    @DisplayName("失败分类：图片、不认识的格式、空文件、扫描件未开识别、识别失败、加密、损坏")
    void failureClasses() throws IOException {
        DocumentReadService s = service();
        assertEquals("unsupported", s.read(file(1, "a.png")).failureClass());
        assertEquals("unsupported", s.read(file(2, "a.zip")).failureClass());
        when(extractor.extractText(Mockito.argThat(f -> f != null && f.getId() == 3))).thenReturn("  ");
        assertEquals("empty", s.read(file(3, "empty.docx")).failureClass());
        when(extractor.extractText(Mockito.argThat(f -> f != null && f.getId() == 4)))
                .thenThrow(new ProjectFileTextExtractor.OcrConsentRequiredException("off"));
        DocumentReadService.Result scan = s.read(file(4, "scan.pdf"));
        assertEquals("no_text_layer", scan.failureClass());
        assertNull(scan.text());
        when(extractor.extractText(Mockito.argThat(f -> f != null && f.getId() == 5)))
                .thenThrow(new IOException(new org.apache.tika.exception.EncryptedDocumentException("x")));
        assertEquals("encrypted", s.read(file(5, "locked.docx")).failureClass());
        when(extractor.extractText(Mockito.argThat(f -> f != null && f.getId() == 6))).thenThrow(new IOException("zip broken"));
        DocumentReadService.Result bad = s.read(file(6, "broken.docx"));
        assertEquals("corrupt", bad.failureClass());
        assertNotNull(bad.reason());
        when(extractor.extractText(Mockito.argThat(f -> f != null && f.getId() == 8))).thenReturn("合同正文");
        assertEquals("合同正文", s.read(file(8, "ok.docx")).text());
    }

    @Test
    @DisplayName("带文字层的 PDF 按页读：页之间 \\f，页起点可换算页码")
    void pdfPages() throws Exception {
        when(files.getFileBytes(9L)).thenReturn(pdf("Payment is due within thirty days of invoice date.",
                "This Agreement is governed by the laws of England and Wales.", "Signed by both parties."));
        DocumentReadService.RunText t = service().readForRun(file(9, "contract.pdf"), 2_000_000);
        assertFalse(t.failed());
        assertEquals(3, t.pageCount());
        assertTrue(t.fullyRead());
        int at = t.text().indexOf("governed by the laws");
        assertEquals(2, t.pageOf(at));
        assertEquals(2, t.text().chars().filter(c -> c == '\f').count());
        QuoteVerifier.Match m = new QuoteVerifier(t.text(), t).verify("This Agreement is governed by the laws of England and Wales.");
        assertNotNull(m);
        assertEquals(2, m.page());
    }

    @Test
    @DisplayName("超过单份上限只读前面：fullyRead=false，charsTotal 是全文长度")
    void clipsLongText() throws IOException {
        when(extractor.extractText(Mockito.any())).thenReturn("条".repeat(5_000));
        DocumentReadService.RunText t = service().readForRun(file(10, "long.docx"), 3_000);
        assertEquals(3_000, t.text().length());
        assertEquals(5_000, t.charsTotal());
        assertFalse(t.fullyRead());
    }

    @Test
    @DisplayName("PDF 文字层不可用（扫描件）：交给抽取器，未开识别时归 no_text_layer")
    void scannedPdfFallsBack() throws Exception {
        when(files.getFileBytes(11L)).thenReturn(pdf("", "", ""));
        when(extractor.extractText(Mockito.any())).thenThrow(new ProjectFileTextExtractor.OcrConsentRequiredException("off"));
        DocumentReadService.RunText t = service().readForRun(file(11, "scan.pdf"), 2_000_000);
        assertTrue(t.failed());
        assertEquals("no_text_layer", t.failureClass());
    }

    @Test
    @DisplayName("抽不出文字的 docx：字节不是 zip 包记损坏，是正常包记空文件")
    void corruptVersusEmptyDocx() throws IOException {
        when(extractor.extractText(Mockito.any())).thenReturn("");
        when(files.getFileBytes(12L)).thenReturn("not a zip at all".getBytes());
        assertEquals("corrupt", service().readForRun(file(12, "broken.docx"), 1000).failureClass());
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bos)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
            zip.write("<w:document/>".getBytes());
            zip.closeEntry();
        }
        when(files.getFileBytes(13L)).thenReturn(bos.toByteArray());
        assertEquals("empty", service().readForRun(file(13, "empty.docx"), 1000).failureClass());
    }

    static byte[] pdf(String... pages) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                if (text.isEmpty()) continue;
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 11);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("不给 AI 看的文件：每种格式、每个读取入口都不取字节（dev-board#2801）")
    void aFileKeptFromTheAiIsNotReadInAnyFormat() {
        for (String name : java.util.List.of("a.docx", "a.pdf", "a.xlsx", "a.xls", "a.eml", "a.msg", "a.txt")) {
            ProjectFile original = file(40, name);
            original.setAiBlocked(true);
            String notice = com.checkba.service.ProjectFileAccessService.aiBlockedNotice();
            assertEquals(notice, service().read(original).reason(), name);
            assertEquals(notice, service().readForRun(original, 1000).reason(), name);
            assertEquals(notice, service().readForEstimate(original, 1000).reason(), name);
            assertEquals(notice, service().readPlaybook(original, true, "zh-CN").reason(), name);
        }
        Mockito.verifyNoInteractions(files, extractor);
    }
}
