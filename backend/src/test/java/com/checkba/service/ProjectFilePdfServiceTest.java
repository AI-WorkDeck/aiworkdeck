// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.LitigationPngService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectFilePdfServiceTest {

    @TempDir
    Path tempDir;

    ProjectFileService projectFileService = mock(ProjectFileService.class);
    ProjectFileRepository projectFileRepository = mock(ProjectFileRepository.class);
    ProjectFileAccessService fileAccess = mock(ProjectFileAccessService.class);
    StorageServiceFactory storageServiceFactory = mock(StorageServiceFactory.class);
    StorageService storageService = mock(StorageService.class);
    LibreOfficePdfConverter converter = mock(LibreOfficePdfConverter.class);
    LitigationPngService litigationPngService = new LitigationPngService();

    final Map<Long, ProjectFile> store = new ConcurrentHashMap<>();
    final Map<Long, byte[]> contentStore = new ConcurrentHashMap<>();
    final AtomicLong idSeq = new AtomicLong(100L);

    ProjectFilePdfService service;

    @BeforeEach
    void setUp() throws Exception {
        when(storageServiceFactory.getStorageService()).thenReturn(storageService);
        when(projectFileService.getFile(anyLong())).thenAnswer(inv -> {
            ProjectFile pf = store.get(inv.getArgument(0, Long.class));
            if (pf == null) throw new IllegalArgumentException("File not found");
            return pf;
        });
        when(projectFileService.getFileBytes(anyLong())).thenAnswer(inv ->
                contentStore.get(inv.getArgument(0, Long.class)));
        when(projectFileService.generateWpsFileId(anyLong())).thenReturn("wps_test_id");

        when(projectFileService.createFile(
                anyLong(), any(), anyString(), anyString(), anyLong(), any(), anyString(), anyLong(), any()
        )).thenAnswer(inv -> {
            Long projectId = inv.getArgument(0, Long.class);
            Long parentId = inv.getArgument(1, Long.class);
            String name = inv.getArgument(2, String.class);
            String fileType = inv.getArgument(3, String.class);
            Long size = inv.getArgument(4, Long.class);
            Long userId = inv.getArgument(7, Long.class);

            Path outPath = tempDir.resolve(name);
            ProjectFile saved = new ProjectFile();
            saved.setId(idSeq.incrementAndGet());
            saved.setProjectId(projectId);
            saved.setParentId(parentId);
            saved.setIsFolder(false);
            saved.setIsDeleted(false);
            saved.setName(name);
            saved.setFileType(fileType);
            saved.setFileSize(size);
            saved.setFilePath(outPath.toString());
            saved.setUserId(userId);
            store.put(saved.getId(), saved);
            return saved;
        });

        when(storageService.save(anyString(), any(InputStream.class))).thenAnswer(inv -> {
            String pathStr = inv.getArgument(0, String.class);
            InputStream in = inv.getArgument(1, InputStream.class);
            byte[] bytes = in.readAllBytes();
            Files.write(Path.of(pathStr), bytes);
            return pathStr;
        });

        when(projectFileRepository.save(any(ProjectFile.class))).thenAnswer(inv -> {
            ProjectFile pf = inv.getArgument(0, ProjectFile.class);
            store.put(pf.getId(), pf);
            if (pf.getFilePath() != null && Files.isRegularFile(Path.of(pf.getFilePath()))) {
                contentStore.put(pf.getId(), Files.readAllBytes(Path.of(pf.getFilePath())));
            }
            return pf;
        });

        when(converter.convert(any(), anyString())).thenAnswer(inv -> {
            try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
                doc.addPage(new org.apache.pdfbox.pdmodel.PDPage()); doc.save(out); return out.toByteArray();
            }
        });

        service = new ProjectFilePdfService(
                projectFileService,
                projectFileRepository,
                fileAccess,
                storageServiceFactory,
                converter,
                litigationPngService
        );
    }

    @Test
    @DisplayName("Word / Excel / PPT / 图片可单文件转为同目录 PDF，且多选可分别转 PDF 后合并为单个 PDF（dev-board#1291）")
    void convertAndMergeSupportedFilesIntoPdf() throws Exception {
        ProjectFile docxFile = registerFile("服务合同.docx", "docx", createSampleDocx("第一条 合同标的与履行要求"));
        ProjectFile xlsxFile = registerFile("付款台账.xlsx", "xlsx", createSampleXlsx("期次", "100万元"));
        ProjectFile pptxFile = registerFile("项目汇报.pptx", "pptx", createSamplePptx());
        ProjectFile pngFile = registerFile("营业执照.png", "png", createSamplePng());

        ProjectFile convertedDocx = service.convertFileToPdf(1L, docxFile.getId(), 9L);
        assertEquals("服务合同.pdf", convertedDocx.getName());
        assertEquals("pdf", convertedDocx.getFileType());
        assertTrue(convertedDocx.getFileSize() > 0);
        try (PDDocument doc = Loader.loadPDF(Path.of(convertedDocx.getFilePath()).toFile())) {
            assertTrue(doc.getNumberOfPages() >= 1);
        }

        ProjectFile merged = service.mergeFilesToPdf(
                1L,
                List.of(docxFile.getId(), xlsxFile.getId(), pptxFile.getId(), pngFile.getId()),
                9L
        );
        assertNotNull(merged);
        assertEquals("服务合同等4份合并.pdf", merged.getName());
        assertEquals("pdf", merged.getFileType());
        try (PDDocument mergedDoc = Loader.loadPDF(Path.of(merged.getFilePath()).toFile())) {
            assertTrue(mergedDoc.getNumberOfPages() >= 4,
                    "4 份文件分别转 PDF 后合并应至少包含 4 页，实际页数=" + mergedDoc.getNumberOfPages());
        }
    }

    @Test
    @DisplayName("dev-board#1967：转为 PDF / 合并 PDF 把有修订的 DOCX 按最终稿视图交给排版引擎并报告隐藏的修订数；打印照原样")
    void convertAndMergeUseTheFinalViewAndReportHiddenRevisions() throws Exception {
        var tracked = registerFile("草稿.docx", "docx", DocxFinalViewTest.trackedDocx(""));
        byte[] original = contentStore.get(tracked.getId()).clone();
        var clean = registerFile("营业执照.png", "png", createSamplePng());
        var seen = new java.util.ArrayList<byte[]>();
        when(converter.convert(any(), anyString())).thenAnswer(inv -> {
            seen.add(inv.getArgument(0, byte[].class));
            try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
                doc.addPage(new org.apache.pdfbox.pdmodel.PDPage()); doc.save(out); return out.toByteArray();
            }
        });

        var converted = service.convertFileToPdfReport(1L, tracked.getId(), 9L);
        assertEquals(2, converted.revisionsHidden());
        assertEquals("草稿.pdf", converted.file().getName());
        assertTrue(DocxFinalViewTest.entries(seen.get(0)).get("word/settings.xml").contains(DocxFinalView.FINAL_VIEW));

        var merged = service.mergeFilesToPdfReport(1L, List.of(tracked.getId(), clean.getId()), 9L);
        assertEquals(2, merged.revisionsHidden());
        assertTrue(DocxFinalViewTest.entries(seen.get(1)).get("word/settings.xml").contains(DocxFinalView.FINAL_VIEW));

        service.renderPrintablePdf(1L, tracked.getId(), 9L);
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, seen.get(2), "print keeps the document's own markup setting");
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, contentStore.get(tracked.getId()), "source untouched");
    }

    @Test
    @DisplayName("dev-board#2485：合并进度按全部份数计（已是 PDF 的也算一份），只有本人读得到，结束或失败后清掉")
    void mergeReportsWhichFileItIsOnCountingExistingPdfs() throws Exception {
        byte[] pdf;
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage()); document.save(out); pdf = out.toByteArray();
        }
        var existing = registerFile("existing.pdf", "pdf", pdf);
        var word = registerFile("contract.docx", "docx", createSampleDocx("合同"));
        var sheet = registerFile("ledger.xlsx", "xlsx", createSampleXlsx("期次", "100"));
        var seen = new java.util.ArrayList<Integer>();
        when(converter.convert(any(), anyString())).thenAnswer(inv -> {
            seen.add(service.mergeProgress(1L, "p1", 9L));
            assertEquals(0, service.mergeProgress(1L, "p1", 8L), "another user sees nothing");
            return pdf;
        });
        var ids = List.of(existing.getId(), word.getId(), sheet.getId());

        var merged = service.mergeFilesToPdfReport(1L, ids, 9L, "p1");
        assertEquals(List.of(2, 3), seen, "the PDF in front counts as file 1");
        assertEquals("existing等3份合并.pdf", merged.file().getName());
        assertEquals(0, service.mergeProgress(1L, "p1", 9L));

        when(converter.convert(any(), anyString())).thenThrow(new LibreOfficePdfConverter.ConversionException(
                LibreOfficePdfConverter.Failure.NOT_INSTALLED, "LibreOffice missing"));
        assertThrows(RuntimeException.class, () -> service.mergeFilesToPdfReport(1L, ids, 9L, "p1"));
        assertEquals(0, service.mergeProgress(1L, "p1", 9L));
    }

    @Test
    @DisplayName("dev-board#2485：没带进度号的合并结束时，不清掉别的合并的进度")
    void mergeWithoutProgressIdLeavesOtherProgressAlone() throws Exception {
        byte[] pdf;
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage()); document.save(out); pdf = out.toByteArray();
        }
        var first = registerFile("a.pdf", "pdf", pdf);
        var second = registerFile("b.pdf", "pdf", pdf);
        var word = registerFile("contract.docx", "docx", createSampleDocx("合同"));
        var seen = new java.util.ArrayList<Integer>();
        when(converter.convert(any(), anyString())).thenAnswer(inv -> {
            service.mergeFilesToPdf(1L, List.of(first.getId(), second.getId()), 9L);
            seen.add(service.mergeProgress(1L, "null", 9L));
            return pdf;
        });
        service.mergeFilesToPdfReport(1L, List.of(first.getId(), word.getId()), 9L, "null");
        assertEquals(List.of(2), seen);
    }

    @Test
    void imagesAndExistingPdfMergeWithoutLibreOffice() throws Exception {
        var image = registerFile("scan.png", "png", createSamplePng());
        byte[] pdf;
        try (var document = new PDDocument(); var out = new ByteArrayOutputStream()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage()); document.save(out); pdf = out.toByteArray();
        }
        var existing = registerFile("existing.pdf", "pdf", pdf);
        var merged = service.mergeFilesToPdf(1L, List.of(image.getId(), existing.getId()), 9L);
        try (var document = Loader.loadPDF(Path.of(merged.getFilePath()).toFile())) {
            assertEquals(2, document.getNumberOfPages());
            assertTrue(document.getPage(0).getResources().getXObjectNames().iterator().hasNext(), "image survives merge");
        }
        org.mockito.Mockito.verifyNoInteractions(converter);
    }

    @Test
    void failedOfficeConversionNeverCreatesOrSavesReplacementPdf() throws Exception {
        var source = registerFile("contract.docx", "docx", createSampleDocx("合同金额 CNY 100"));
        byte[] original = contentStore.get(source.getId()).clone();
        when(converter.convert(any(), anyString())).thenThrow(new LibreOfficePdfConverter.ConversionException(
                LibreOfficePdfConverter.Failure.NOT_INSTALLED, "LibreOffice missing"));
        int originalFileCount = store.size();
        assertThrows(LibreOfficePdfConverter.ConversionException.class, () -> service.convertFileToPdf(1L, source.getId(), 9L));
        org.mockito.Mockito.verify(storageService, org.mockito.Mockito.never()).save(anyString(), any(InputStream.class));
        assertEquals(originalFileCount, store.size());
        org.junit.jupiter.api.Assertions.assertArrayEquals(original, Files.readAllBytes(Path.of(source.getFilePath())));
    }

    @Test
    @DisplayName("不支持转 PDF 的文件或少于 2 个文件的合并请求应明确拒绝（dev-board#1291）")
    void rejectsUnsupportedExtensionsAndSingleFileMerge() throws Exception {
        ProjectFile pdfFile = registerFile("已转文档.pdf", "pdf", createSampleDocx("占位"));
        assertThrows(IllegalArgumentException.class,
                () -> service.convertFileToPdf(1L, pdfFile.getId(), 9L));
        assertThrows(IllegalArgumentException.class,
                () -> service.mergeFilesToPdf(1L, List.of(pdfFile.getId()), 9L));
    }

    private ProjectFile registerFile(String name, String ext, byte[] bytes) throws Exception {
        Path p = tempDir.resolve(name);
        Files.write(p, bytes);
        ProjectFile pf = new ProjectFile();
        pf.setId(idSeq.incrementAndGet());
        pf.setProjectId(1L);
        pf.setParentId(10L);
        pf.setIsFolder(false);
        pf.setIsDeleted(false);
        pf.setName(name);
        pf.setFileType(ext);
        pf.setFilePath(p.toString());
        pf.setFileSize((long) bytes.length);
        store.put(pf.getId(), pf);
        contentStore.put(pf.getId(), bytes);
        return pf;
    }

    private static byte[] createSampleDocx(String text) throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText(text);
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createSampleXlsx(String col1, String col2) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("台账");
            Row row = sheet.createRow(0);
            row.createCell(0).setCellValue(col1);
            row.createCell(1).setCellValue(col2);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createSamplePptx() throws Exception {
        try (XMLSlideShow ppt = new XMLSlideShow();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide slide = ppt.createSlide();
            assertNotNull(slide);
            ppt.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] createSamplePng() throws Exception {
        BufferedImage img = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = img.createGraphics();
        g2d.setColor(Color.WHITE);
        g2d.fillRect(0, 0, 120, 80);
        g2d.setColor(Color.BLUE);
        g2d.drawRect(10, 10, 100, 60);
        g2d.dispose();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("dev-board#3049：转成的 PDF 沿用源文件的 AIGC 编号；合并后的 PDF 只有一份；律师自己的文件不带")
    void pdfsKeepTheAigcRecordOfTheirSource(@TempDir Path home) throws Exception {
        // the own key now: carrying a record over needs no platform AI
        service.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, false));
        String first = "0123456789abcdef0123456789abcdef", second = "fedcba9876543210fedcba9876543210";
        var own = registerFile("合同.docx", "docx", createSampleDocx("合同"));
        var one = registerFile("备忘.docx", "docx", com.checkba.service.aigc.AigcTestLabels.marked("docx", first));
        var two = registerFile("图.png", "png", com.checkba.service.aigc.AigcTestLabels.marked("png", second));

        assertEquals(null, com.checkba.service.aigc.AigcTestLabels.record(pdfOf(service.convertFileToPdf(1L, own.getId(), 9L)), "pdf"));
        assertEquals(first, com.checkba.service.aigc.AigcTestLabels.numberIn(pdfOf(service.convertFileToPdf(1L, one.getId(), 9L)), "pdf"));
        assertEquals(second, com.checkba.service.aigc.AigcTestLabels.numberIn(pdfOf(service.convertFileToPdf(1L, two.getId(), 9L)), "pdf"));
        assertEquals(first, com.checkba.service.aigc.AigcTestLabels.numberIn(service.renderPrintablePdf(1L, one.getId(), 9L), "pdf"));
        assertEquals(first, com.checkba.service.aigc.AigcTestLabels.numberIn(pdfOf(service.mergeFilesToPdf(1L, List.of(own.getId(), one.getId(), two.getId()), 9L)), "pdf"));
    }

    @Test
    @DisplayName("dev-board#3049：编辑器自己导出的 PDF，按源文件补标识；不用补时回 null")
    void theEditorsOwnPdfGetsTheRecordOfItsSource(@TempDir Path home) throws Exception {
        String id = "0123456789abcdef0123456789abcdef";
        byte[] pdf = com.checkba.service.aigc.AigcTestLabels.sample("pdf");
        var made = registerFile("备忘.docx", "docx", com.checkba.service.aigc.AigcTestLabels.marked("docx", id));
        var own = registerFile("合同.docx", "docx", createSampleDocx("合同"));
        assertEquals(null, service.labelExportedPdf(1L, made.getId(), 9L, pdf), "no label service");
        service.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.international(home));
        assertEquals(null, service.labelExportedPdf(1L, made.getId(), 9L, pdf), "international edition");
        service.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, true));
        assertEquals(id, com.checkba.service.aigc.AigcTestLabels.numberIn(service.labelExportedPdf(1L, made.getId(), 9L, pdf), "pdf"));
        assertEquals(null, service.labelExportedPdf(1L, own.getId(), 9L, pdf));
        assertThrows(IllegalArgumentException.class, () -> service.labelExportedPdf(2L, made.getId(), 9L, pdf), "another project's file");
    }

    private static byte[] pdfOf(ProjectFile file) throws Exception { return Files.readAllBytes(Path.of(file.getFilePath())); }
}
