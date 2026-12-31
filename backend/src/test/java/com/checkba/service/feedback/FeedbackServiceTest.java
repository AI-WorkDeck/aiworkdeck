// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.model.entity.FeedbackAttachment;
import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.FeedbackAttachmentRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 提交侧的契约：一次 multipart 落一条反馈 + N 个附件，附件名由服务端生成，
 * 非图片/语音一律拒绝，上下文里带上运行环境与日志尾巴。
 */
class FeedbackServiceTest {

    @TempDir
    Path root;

    UserFeedbackRepository feedbackRepo;
    FeedbackAttachmentRepository attachmentRepo;
    FeedbackService service;
    List<FeedbackAttachment> savedAttachments;
    final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setup() {
        feedbackRepo = mock(UserFeedbackRepository.class);
        attachmentRepo = mock(FeedbackAttachmentRepository.class);
        savedAttachments = new ArrayList<>();

        AtomicLong ids = new AtomicLong(100);
        when(feedbackRepo.save(any(UserFeedback.class))).thenAnswer(inv -> {
            UserFeedback fb = inv.getArgument(0);
            if (fb.getId() == null) fb.setId(42L);
            return fb;
        });
        when(attachmentRepo.save(any(FeedbackAttachment.class))).thenAnswer(inv -> {
            FeedbackAttachment a = inv.getArgument(0);
            a.setId(ids.incrementAndGet());
            savedAttachments.add(a);
            return a;
        });
        when(attachmentRepo.findByFeedbackIdOrderByIdAsc(any())).thenAnswer(inv -> savedAttachments);

        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);

        service = new FeedbackService(feedbackRepo, attachmentRepo, resolver,
                new FeedbackContextCollector("9.9.9-test"),
                new VoiceTranscriptionService(false, "", "", "whisper-1", null));
    }

    private static MockMultipartFile png(String name) {
        return new MockMultipartFile("files", name, "image/png", new byte[]{1, 2, 3, 4});
    }

    private static MockMultipartFile audio(String name) {
        return new MockMultipartFile("files", name, "audio/webm", new byte[]{9, 8, 7});
    }

    /** 非图片/语音附件——用来触发 storeAttachments 里段落中段的校验失败。 */
    private static MockMultipartFile rejectedType(String name) {
        return new MockMultipartFile("files", name, "video/mp4", new byte[]{1, 2, 3});
    }

    @Test
    void submitStoresRowAndAttachments() throws Exception {
        UserFeedback fb = service.submit(7L,
                new FeedbackService.SubmitRequest("BUG", "点保存没反应", 3L,
                        "pages/project-overview/project-overview", Map.of("page", "x")),
                List.of(png("a.png"), audio("v.webm")));

        assertEquals(42L, fb.getId());
        assertEquals(UserFeedback.STATUS_NEW, fb.getStatus());
        assertEquals("9.9.9-test", fb.getAppVersion());
        assertEquals(0, fb.getAttempts());
        assertEquals("点保存没反应", fb.getText());

        assertEquals(2, savedAttachments.size());
        assertEquals(FeedbackAttachment.TYPE_IMAGE, savedAttachments.get(0).getType());
        assertEquals(FeedbackAttachment.TYPE_AUDIO, savedAttachments.get(1).getType());
        // 落盘名由服务端生成，客户端文件名只留作展示
        assertEquals("img-1.png", savedAttachments.get(0).getStoredName());
        assertEquals("voice-2.webm", savedAttachments.get(1).getStoredName());
        assertEquals("a.png", savedAttachments.get(0).getOriginalName());
        assertTrue(Files.exists(root.resolve("feedback").resolve("42").resolve("img-1.png")));
        assertTrue(Files.exists(root.resolve("feedback").resolve("42").resolve("voice-2.webm")));

        Map<?, ?> ctx = mapper.readValue(fb.getContextJson(), Map.class);
        assertTrue(ctx.containsKey("runtime"));
        assertTrue(ctx.containsKey("client"));
        assertEquals("9.9.9-test", ((Map<?, ?>) ctx.get("runtime")).get("appVersion"));
    }

    @Test
    void aiContentReportDoesNotCollectDiagnosticsOrImplicitContent() throws Exception {
        FeedbackContextCollector collector = mock(FeedbackContextCollector.class);
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);
        FeedbackService reports = new FeedbackService(feedbackRepo, attachmentRepo, resolver,
                collector, new VoiceTranscriptionService(false, "", "", "", null));
        Map<String, Object> client = Map.of("type", "ai-content-report", "platform", "android",
                "conversationId", "conversation-1", "chatHistory", List.of("private chat"),
                "files", List.of("private.docx"), "runtime", Map.of("secret", "private"),
                "backendLogTail", "private log");
        UserFeedback fb = reports.submit(7L, new FeedbackService.SubmitRequest("BUG",
                "user supplied report", null, "mobile/personal/assistant", client), List.of());
        assertEquals(Map.of("client", Map.of("type", "ai-content-report", "platform", "android",
                "conversationId", "conversation-1")), mapper.readValue(fb.getContextJson(), Map.class));
        assertEquals("user supplied report", fb.getText());
        assertNull(fb.getAppVersion());
        assertNull(fb.getPlatform());
        assertNull(fb.getVoiceTranscript());
        assertTrue(savedAttachments.isEmpty());
        verifyNoInteractions(collector);
        verify(attachmentRepo, never()).save(any());
    }

    @Test
    void aiContentReportDoesNotAcceptNestedContentInAllowlistedFields() throws Exception {
        UserFeedback fb = service.submit(7L, new FeedbackService.SubmitRequest("BUG", "report", null,
                null, Map.of("type", "ai-content-report", "platform", Map.of("logs", "private"),
                        "conversationId", List.of("chat"))), List.of());
        assertEquals(Map.of("client", Map.of("type", "ai-content-report")),
                mapper.readValue(fb.getContextJson(), Map.class));
    }

    @Test
    void clientFilenameNeverEscapesTheFeedbackDirectory() throws Exception {
        service.submit(7L, new FeedbackService.SubmitRequest("BUG", "x", null, null, null),
                List.of(new MockMultipartFile("files", "../../evil.png", "image/png", new byte[]{1})));

        assertEquals("img-1.png", savedAttachments.get(0).getStoredName());
        assertFalse(savedAttachments.get(0).getOriginalName().contains("/"));
        assertTrue(Files.exists(root.resolve("feedback").resolve("42").resolve("img-1.png")));
    }

    @Test
    void emptySubmissionIsRejected() {
        assertThrows(IllegalArgumentException.class, () ->
                service.submit(7L, new FeedbackService.SubmitRequest("BUG", "   ", null, null, null), List.of()));
    }

    @Test
    void nonMediaAttachmentIsRejected() {
        assertThrows(IllegalArgumentException.class, () ->
                service.submit(7L, new FeedbackService.SubmitRequest("BUG", "看这个", null, null, null),
                        List.of(new MockMultipartFile("files", "a.exe", "application/octet-stream", new byte[]{1}))));
    }

    @Test
    void tooManyImagesRejected() {
        List<MockMultipartFile> files = new ArrayList<>();
        for (int i = 0; i <= FeedbackService.MAX_IMAGES; i++) files.add(png("a" + i + ".png"));
        assertThrows(IllegalArgumentException.class, () ->
                service.submit(7L, new FeedbackService.SubmitRequest("BUG", "多图", null, null, null),
                        List.copyOf(files)));
    }

    @Test
    void secondAudioRejected() {
        assertThrows(IllegalArgumentException.class, () ->
                service.submit(7L, new FeedbackService.SubmitRequest("BUG", "两段语音", null, null, null),
                        List.of(audio("a.webm"), audio("b.webm"))));
    }

    @Test
    void transcriptionFillsVoiceTranscriptWhenConfigured() throws Exception {
        VoiceTranscriptionService asr = new VoiceTranscriptionService(true, "http://stub/v1", "k", "whisper-1",
                (url, key, ct, body) -> {
                    assertTrue(url.endsWith("/audio/transcriptions"));
                    assertTrue(ct.startsWith("multipart/form-data; boundary="));
                    return "{\"text\":\"保存按钮点了没反应\"}";
                });
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);
        FeedbackService withAsr = new FeedbackService(feedbackRepo, attachmentRepo, resolver,
                new FeedbackContextCollector("9.9.9-test"), asr);

        UserFeedback fb = withAsr.submit(7L,
                new FeedbackService.SubmitRequest("BUG", "", null, null, null), List.of(audio("v.webm")));

        assertEquals("保存按钮点了没反应", fb.getVoiceTranscript());
    }

    @Test
    void transcriptionFailureNeverBlocksSubmission() throws Exception {
        VoiceTranscriptionService asr = new VoiceTranscriptionService(true, "http://stub/v1", "k", "whisper-1",
                (url, key, ct, body) -> {
                    throw new IllegalStateException("转写服务 500");
                });
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);
        FeedbackService withAsr = new FeedbackService(feedbackRepo, attachmentRepo, resolver,
                new FeedbackContextCollector("9.9.9-test"), asr);

        UserFeedback fb = withAsr.submit(7L,
                new FeedbackService.SubmitRequest("BUG", "有声音", null, null, null), List.of(audio("v.webm")));

        assertNull(fb.getVoiceTranscript());
        assertEquals(1, savedAttachments.size()); // 语音仍然存下来了
    }

    /** 用户没有亲手写进反馈里的文件名、正文与令牌，整份上下文里一处都没有；写死的日志仍在。 */
    @Test
    void theContextCarriesTheLogTailWithoutFileNamesUserTextOrTokens() throws Exception {
        FeedbackContextCollector collector = new FeedbackContextCollector("9.9.9-test");
        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);
        FeedbackService withLog = new FeedbackService(feedbackRepo, attachmentRepo, resolver, collector,
                new VoiceTranscriptionService(false, "", "", "", null));
        List<String> secrets = List.of("张三离婚协议.docx", "请把违约金改成三十万", "awdt_S3CRETVALUE");
        collector.startRecording();
        try {
            org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger("com.checkba.service.Demo");
            for (String secret : secrets) log.warn("保存 {} 失败", secret, new IllegalStateException(secret));

            UserFeedback fb = withLog.submit(7L, new FeedbackService.SubmitRequest("BUG", "崩了", null, null, Map.of("page", "p")), List.of());

            for (String secret : secrets) assertFalse(fb.getContextJson().contains(secret), fb.getContextJson());
            String tail = String.valueOf(mapper.readValue(fb.getContextJson(), Map.class).get("backendLogTail"));
            assertTrue(tail.contains("WARN Demo : 保存 [11 chars] 失败\njava.lang.IllegalStateException\n\tat com.checkba."), tail);
        } finally {
            collector.stopRecording();
        }
    }

    /**
     * 病灶：storeAttachments 是"边校验边落盘落库"的单趟循环——第 1 个附件校验通过、
     * 已经落库，第 2 个才校验失败抛异常，但反馈行本身在 storeAttachments 被调用之前
     * 就已经 save() 过一次了。异常从 submit() 冒泡出去，调用方看到"提交失败"、
     * 通常会精简附件后重试，留下第一次那条已提交但 contextJson==null、缺诊断信息的
     * 半成品行——它不会被标成任何错误，会被当成正常行继续走上传/分诊流程。
     *
     * <p>修法：把附件校验拆成独立的、只读 MultipartFile 自身元信息（不碰磁盘/DB）的
     * 预检查，挪到 feedbackRepository.save(fb) 之前跑完；任何一个附件不合法，整条提交
     * 都不该落下任何行。
     */
    @Test
    void submitDoesNotPersistFeedbackRowWhenALaterAttachmentFailsValidation() {
        assertThrows(IllegalArgumentException.class, () -> service.submit(7L,
                new FeedbackService.SubmitRequest("BUG", "点保存没反应", null, null, null),
                List.of(png("a.png"), rejectedType("b.mp4"))));

        verify(feedbackRepo, never()).save(any());
        verify(attachmentRepo, never()).save(any());
        assertTrue(savedAttachments.isEmpty());
    }

    @Test
    void ingestDoesNotPersistFeedbackRowWhenALaterAttachmentFailsValidation() {
        when(feedbackRepo.findByInstallIdAndClientRef(any(), any())).thenReturn(java.util.Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> service.ingest("install-1", "ref-1",
                new FeedbackService.IngestRequest("BUG", "崩了", null, null, "9.9.9", "mac", null),
                List.of(png("a.png"), rejectedType("b.mp4"))));

        verify(feedbackRepo, never()).save(any());
        verify(attachmentRepo, never()).save(any());
        assertTrue(savedAttachments.isEmpty());
    }
}
