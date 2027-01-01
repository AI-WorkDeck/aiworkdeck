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
    private OcrCloudConsent consent;
    private CaseFileCrossCheckTools crossCheck;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        when(settings.get(anyString(), anyString()))
                .thenAnswer(inv -> prefs.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(ocrService.recognizeGeneral(anyString()))
                .thenReturn(new OcrResult("2026-03-15 转账 50,000.00 张三", ""));
        consent = new OcrCloudConsent(settings);
        extractorService = new FileContentExtractorService(ocrService, new AiContextProperties(), consent);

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
        com.checkba.service.ai.tools.ToolContextHolder.clear();
    }

    /** 在一轮 AI 对话里（有会话 ID）执行，与编排器分发工具时一致。 */
    private void inRun(String conversation) {
        com.checkba.service.ai.tools.ToolContextHolder.set(
                new com.checkba.service.ai.tools.ToolContext(1L, conversation, USER, null));
    }

    private void inRemoteRun(String conversation) {
        com.checkba.service.ai.tools.ToolContextHolder.set(
                new com.checkba.service.ai.tools.ToolContext(1L, conversation, USER, null).withRemoteReadOnly(true));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filesOf(Map<String, Object> prompt) {
        return (List<Map<String, Object>>) prompt.get("files");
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
    @DisplayName("对话里的每次询问：跳过的文件攒成一张确认卡；选「允许本次」后重跑即识别并参与核对")
    void askInAChatRunPromptsThenAllowOnceReadsTheFile() throws Exception {
        inRun("c1");
        JsonNode first = om.readTree(crossCheck.casefile_crosscheck(10L));
        verify(ocrService, never()).recognizeGeneral(anyString());
        assertEquals(0, first.get("checkedFiles").size());
        assertTrue(first.path("ocrConsentNote").asText().contains("已在对话里请用户确认"), first.toString());

        Map<String, Object> prompt = consent.drainPending(USER, "c1");
        assertNotNull(prompt, "工具返回后应有一张确认卡");
        assertEquals("银行流水.jpg", filesOf(prompt).get(0).get("name"));
        assertEquals(11L, filesOf(prompt).get(0).get("id"));
        assertEquals(OcrRoutingService.VERSION, prompt.get("version"));
        assertNull(consent.drainPending(USER, "c1"), "同一批只提示一次");

        consent.choose(USER, "c1", (String) prompt.get("decisionId"), OcrCloudConsent.CHOICE_ONCE);
        JsonNode again = om.readTree(crossCheck.casefile_crosscheck(10L));
        verify(ocrService, times(1)).recognizeGeneral(anyString());
        assertEquals("银行流水.jpg", again.at("/checkedFiles/0").asText(), again.toString());
        assertNull(consent.drainPending(USER, "c1"));
    }

    @Test
    @DisplayName("从手机或网页发起的一轮（dev-board#1918）：没同意过就不上传、不弹卡，请用户到电脑上完成；电脑上同意过的照旧识别")
    void aRemoteTurnNeitherUploadsNorAsks() throws Exception {
        var clients = new com.checkba.service.ai.ClientCapabilityService();
        clients.record("c1", "lowa");
        consent.setClientCapabilities(clients);
        inRemoteRun("c1");
        String note = om.readTree(crossCheck.casefile_crosscheck(10L)).path("ocrConsentNote").asText();
        verify(ocrService, never()).recognizeGeneral(anyString());
        assertNull(consent.drainPending(USER, "c1"), "远程不弹同意");
        assertTrue(note.contains("回到电脑上") && note.contains("未上传"), note);

        // 电脑上的同样一轮：照常弹卡；在电脑上同意以后，远程可以读
        inRun("c1");
        crossCheck.casefile_crosscheck(10L);
        Map<String, Object> prompt = consent.drainPending(USER, "c1");
        assertNotNull(prompt, "电脑上照常请用户确认");
        verify(ocrService, never()).recognizeGeneral(anyString());
        consent.choose(USER, "c1", (String) prompt.get("decisionId"), OcrCloudConsent.CHOICE_ONCE);
        inRemoteRun("c1");
        crossCheck.casefile_crosscheck(10L);
        verify(ocrService, times(1)).recognizeGeneral(anyString());
    }

    @Test
    @DisplayName("远程一轮：设置里已允许云端识别的照旧识别；选了本地的不上传")
    void aRemoteTurnFollowsTheSavedChoice() throws Exception {
        inRemoteRun("c1");
        choose("local", OcrRoutingService.VERSION);
        crossCheck.casefile_crosscheck(10L);
        verify(ocrService, never()).recognizeGeneral(anyString());
        choose("cloud", OcrRoutingService.VERSION);
        crossCheck.casefile_crosscheck(10L);
        verify(ocrService, times(1)).recognizeGeneral(anyString());
    }

    @Test
    @DisplayName("选「跳过」：重跑不再识别、也不再弹卡，告诉模型这份没参与")
    void skipIsRememberedForTheConversation() throws Exception {
        inRun("c1");
        crossCheck.casefile_crosscheck(10L);
        Map<String, Object> prompt = consent.drainPending(USER, "c1");
        consent.choose(USER, "c1", (String) prompt.get("decisionId"), OcrCloudConsent.CHOICE_SKIP);

        JsonNode again = om.readTree(crossCheck.casefile_crosscheck(10L));
        verify(ocrService, never()).recognizeGeneral(anyString());
        assertTrue(again.path("ocrConsentNote").asText().contains("跳过"), again.toString());
        assertNull(consent.drainPending(USER, "c1"), "跳过的文件不再提示");
        // 另一个会话不继承这次跳过
        inRun("c2");
        crossCheck.casefile_crosscheck(10L);
        assertNotNull(consent.drainPending(USER, "c2"));
    }

    @Test
    @DisplayName("选择只认本人、本会话、未过期的那张卡")
    void choicesAreBoundToTheirDecision() {
        inRun("c1");
        crossCheck.casefile_crosscheck(10L);
        String id = (String) consent.drainPending(USER, "c1").get("decisionId");
        assertThrows(IllegalArgumentException.class, () -> consent.choose(USER + 1, "c1", id, OcrCloudConsent.CHOICE_ONCE));
        assertThrows(IllegalArgumentException.class, () -> consent.choose(USER, "other", id, OcrCloudConsent.CHOICE_ONCE));
        assertThrows(IllegalArgumentException.class, () -> consent.choose(USER, "c1", id, "cloud"));
        consent.choose(USER, "c1", id, OcrCloudConsent.CHOICE_ALWAYS);
        assertThrows(IllegalArgumentException.class, () -> consent.choose(USER, "c1", id, OcrCloudConsent.CHOICE_ONCE),
                "一张卡只能答一次");
    }

    @Test
    @DisplayName("Office/WPS 任务窗格等画不出确认卡的客户端：不停轮、不攒卡，回原来的说明")
    void clientsWithoutTheCardGetTheAdviceNote() throws Exception {
        var clients = new com.checkba.service.ai.ClientCapabilityService();
        clients.record("c-office", "office");
        consent.setClientCapabilities(clients);
        inRun("c-office");
        JsonNode j = om.readTree(crossCheck.casefile_crosscheck(10L));
        assertNull(consent.drainPending(USER, "c-office"));
        assertTrue(j.path("ocrConsentNote").asText().contains("识别文字"), j.toString());
        verify(ocrService, never()).recognizeGeneral(anyString());
    }

    @Test
    @DisplayName("QA N7：图表（litigation-visual）面板里的运行画不出确认卡：不停轮、不攒卡，告诉模型跳过该文件继续并如实说明")
    void chartsPanelRunSkipsTheImageAndSaysSo() throws Exception {
        var issuance = new com.checkba.service.ai.ConversationIssuanceService(false, true);
        String conv = issuance.issue(USER, 1L, "litigation-visual");
        consent.setConversationIssuance(issuance);
        inRun(conv);
        JsonNode j = om.readTree(crossCheck.casefile_crosscheck(10L));
        assertNull(consent.drainPending(USER, conv), "no card that nobody can see");
        String note = j.path("ocrConsentNote").asText();
        assertTrue(note.contains("面板") && note.contains("没有参与"), j.toString());
        verify(ocrService, never()).recognizeGeneral(anyString());

        // the chat beside it still asks: unscoped conversations are unchanged
        String chat = issuance.issue(USER, 1L);
        inRun(chat);
        crossCheck.casefile_crosscheck(10L);
        assertNotNull(consent.drainPending(USER, chat));
    }

    @Test
    @DisplayName("准备本地引擎：对话里也不弹云端确认卡")
    void localPreferenceNeverPrompts() {
        choose("local", OcrRoutingService.VERSION);
        inRun("c1");
        crossCheck.casefile_crosscheck(10L);
        assertNull(consent.drainPending(USER, "c1"));
        verify(ocrService, never()).recognizeGeneral(anyString());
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
        String note = evidence.ocrConsentNote(file(11L, "银行流水.jpg", "jpg"), USER);
        assertTrue(note != null && note.contains("每次询问") && note.contains("识别文字"), "核查结果要说清原因与怎么放行：" + note);
        assertNull(evidence.ocrConsentNote(file(10L, "起诉状.docx", "docx"), USER), "非图片不是这个原因");

        choose("cloud", OcrRoutingService.VERSION);
        assertNotNull(evidence.textOf(file(11L, "银行流水.jpg", "jpg"), USER));
    }
}
