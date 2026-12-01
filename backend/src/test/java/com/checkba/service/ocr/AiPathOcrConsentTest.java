// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.config.AiContextProperties;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.DocumentTextService;
import com.checkba.service.OcrService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.context.FileContentExtractorService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.CaseFileCrossCheckTools;
import com.checkba.service.evidence.EvidenceTextExtractor;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;

import java.io.File;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * dev-board#1901: AI file-reading paths must honour the「扫描件识别」preference like the Explorer does.
 * Only an explicit, current-version {@code cloud} choice lets them upload page images to cloud OCR.
 */
class AiPathOcrConsentTest {

    private static final long USER = 9L;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<String, String> prefs = new HashMap<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final OcrService ocrService = mock(OcrService.class);
    private final DocumentTextService documentText = mock(DocumentTextService.class);
    private final ProjectFileService fileService = mock(ProjectFileService.class);
    private final ProjectFileRepository files = mock(ProjectFileRepository.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private FileContentExtractorService extractorService;
    private CaseFileCrossCheckTools crossCheck;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        when(settings.get(anyString(), anyString()))
                .thenAnswer(inv -> prefs.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(ocrService.recognizeGeneral(anyString()))
                .thenReturn(new OcrResult("2026-03-15 转账 50,000.00 张三", ""));
        extractorService = new FileContentExtractorService(ocrService, new AiContextProperties(),
                new OcrCloudConsent(settings));

        ProjectContextHolder.setProjectId("1");
        ProjectContextHolder.setUserId(USER);
        when(members.hasReadPermission(1L, USER)).thenReturn(true);
        ProjectFile complaint = file(10L, "起诉状.docx", "docx");
        ProjectFile photo = file(11L, "银行流水.jpg", "jpg");
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(1L)).thenReturn(List.of(complaint, photo));
        when(documentText.extractText(complaint)).thenReturn("原告于3月5日向被告张三转账支付借款人民币50,000元。");
        when(fileService.getFileBytes(11L)).thenReturn(new byte[]{1, 2, 3});
        ProjectFileTextExtractor textExtractor =
                new ProjectFileTextExtractor(documentText, extractorService, fileService, null, null);
        crossCheck = new CaseFileCrossCheckTools(files, textExtractor, members);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
    }

    private void choose(String choice, String version) {
        prefs.put("user." + USER + ".ocr.fallback", choice);
        prefs.put("user." + USER + ".ocr.fallback.version", version);
    }

    private static ProjectFile file(long id, String name, String type) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(1L);
        f.setName(name);
        f.setFileType(type);
        f.setFilePath("p/" + name);
        f.setFileSize(1024L);
        f.setIsFolder(false);
        return f;
    }

    @Test
    @DisplayName("每次询问（默认）：对照卷宗核对不上传图片，跳过并说明一次")
    void crossCheckAskSkipsWithoutUploading() throws Exception {
        JsonNode j = om.readTree(crossCheck.casefile_crosscheck(10L));

        verify(ocrService, never()).recognizeGeneral(anyString());
        assertEquals(0, j.get("checkedFiles").size(), j.toString());
        assertEquals("银行流水.jpg", j.at("/skippedFiles/0/file").asText());
        assertTrue(j.path("ocrConsentNote").asText().contains("每次询问"), j.toString());
    }

    @Test
    @DisplayName("准备本地引擎：同样不走云端")
    void crossCheckLocalSkipsWithoutUploading() throws Exception {
        choose("local", OcrRoutingService.VERSION);
        JsonNode j = om.readTree(crossCheck.casefile_crosscheck(10L));

        verify(ocrService, never()).recognizeGeneral(anyString());
        assertEquals(0, j.get("checkedFiles").size());
        assertTrue(j.path("ocrConsentNote").asText().contains("准备本地引擎"), j.toString());
    }

    @Test
    @DisplayName("对旧版说明同意过的「云端」按每次询问处理")
    void staleCloudConsentCountsAsAsk() throws Exception {
        choose("cloud", "2020-01-01");
        crossCheck.casefile_crosscheck(10L);
        verify(ocrService, never()).recognizeGeneral(anyString());
    }

    @Test
    @DisplayName("允许云端识别并计费：照常识别、参与核对")
    void crossCheckCloudRecognizes() throws Exception {
        choose("cloud", OcrRoutingService.VERSION);
        JsonNode j = om.readTree(crossCheck.casefile_crosscheck(10L));

        verify(ocrService, times(1)).recognizeGeneral(anyString());
        assertEquals("银行流水.jpg", j.at("/checkedFiles/0").asText(), j.toString());
        assertTrue(j.path("ocrConsentNote").isMissingNode());
    }

    @Test
    @DisplayName("read_file / 对话上下文那条路（extractTextWithOcr）：扫描 PDF 在每次询问下不渲染不上传")
    void scannedPdfThroughExtractTextWithOcrIsGated() throws Exception {
        File pdf = tmp.resolve("扫描件.pdf").toFile();
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(pdf);
        }
        String out = PlatformAiUserScope.call(USER, () -> extractorService.extractTextWithOcr(pdf));

        verify(ocrService, never()).recognizeGeneral(anyString());
        assertTrue(out.startsWith("[System:") && out.contains("每次询问"), out);
    }

    @Test
    @DisplayName("没有用户上下文就读不到同意：不上传")
    void noUserScopeFailsClosed() throws Exception {
        choose("cloud", OcrRoutingService.VERSION);
        File img = tmp.resolve("照片.jpg").toFile();
        java.nio.file.Files.write(img.toPath(), new byte[]{1, 2, 3});

        String out = extractorService.extractTextWithOcr(img);

        verify(ocrService, never()).recognizeGeneral(anyString());
        assertTrue(out.startsWith("[System:"), out);
    }

    @Test
    @DisplayName("勾稽核查 / 尽调取底稿：每次询问下图片取不到（null），不上传")
    void evidenceExtractorIsGated() throws Exception {
        StorageServiceFactory storageFactory = mock(StorageServiceFactory.class);
        StorageService storage = mock(StorageService.class);
        when(storageFactory.getStorageService()).thenReturn(storage);
        when(storage.load(anyString())).thenReturn(new ByteArrayResource(new byte[]{1, 2, 3}));
        EvidenceTextExtractor evidence = new EvidenceTextExtractor(documentText, ocrService, storageFactory,
                new OcrCloudConsent(settings));

        assertNull(evidence.textOf(file(11L, "银行流水.jpg", "jpg"), USER));
        verify(ocrService, never()).recognizeGeneral(anyString());

        choose("cloud", OcrRoutingService.VERSION);
        assertNotNull(evidence.textOf(file(11L, "银行流水.jpg", "jpg"), USER));
    }
}
