// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.model.entity.FeedbackAttachment;
import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.FeedbackAttachmentRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.LangText;
import com.checkba.storage.ProjectStorageResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户反馈的落库与取用。
 *
 * <p>提交是**一次 multipart 请求**（正文 + 0..N 张图 + 0..1 段语音）而不是先建后传：
 * 分步上传会在用户网络抖动时留下一堆没有正文的空反馈，而反馈本身就是「出问题时」提交的。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FeedbackService {

    /** 单个附件上限 20MB；截图与几十秒语音都远小于此，超过多半是误传。 */
    public static final long MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024;
    public static final int MAX_IMAGES = 10;
    public static final int MAX_AUDIOS = 1;
    /** 正文上限：反馈不是文档，超长多半是粘贴了整份日志（日志有专门的上下文段） */
    public static final int MAX_TEXT_CHARS = 20000;

    private final UserFeedbackRepository feedbackRepository;
    private final FeedbackAttachmentRepository attachmentRepository;
    private final ProjectStorageResolver storageResolver;
    private final FeedbackContextCollector contextCollector;
    private final VoiceTranscriptionService transcriptionService;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 提交一条反馈。返回已落库的行（含 id）。 */
    public UserFeedback submit(Long userId, SubmitRequest req, List<MultipartFile> files) throws IOException {
        String text = req.text() == null ? "" : req.text().trim();
        List<MultipartFile> safeFiles = files == null ? List.of() : files;
        if (text.isEmpty() && safeFiles.isEmpty()) {
            throw new IllegalArgumentException(LangText.of("请至少写一句话，或附一张截图/一段语音", "Please write at least a sentence, or attach a screenshot/voice note"));
        }
        if (text.length() > MAX_TEXT_CHARS) {
            text = text.substring(0, MAX_TEXT_CHARS);
        }
        // 先把全部附件校验完（只读 MultipartFile 自身元信息，不碰磁盘/DB），
        // 任何一个不合法都在这里抛出，不该落下一条已提交、附件却只存了一半的行。
        validateAttachments(safeFiles);

        UserFeedback fb = new UserFeedback();
        fb.setUserId(userId);
        fb.setProjectId(req.projectId());
        fb.setKind(UserFeedback.KIND_IDEA.equals(req.kind()) ? UserFeedback.KIND_IDEA : UserFeedback.KIND_BUG);
        fb.setText(text);
        fb.setPage(trim(req.page(), 256));
        if (!isAiContentReport(req.clientContext())) {
            fb.setAppVersion(contextCollector.appVersion());
            fb.setPlatform(trim(contextCollector.platform(), 128));
        }
        fb.setStatus(UserFeedback.STATUS_NEW);
        fb.setAttempts(0);
        fb.setSource(UserFeedback.SOURCE_LOCAL);
        fb.setUploaded(false);
        fb.setCreatedAt(LocalDateTime.now());
        fb = feedbackRepository.save(fb);

        List<FeedbackAttachment> saved = storeAttachments(fb.getId(), safeFiles);

        // 语音转写：配了转写服务才有文本，否则留空由优化者转人工
        for (FeedbackAttachment a : saved) {
            if (!FeedbackAttachment.TYPE_AUDIO.equals(a.getType())) continue;
            byte[] bytes = Files.readAllBytes(attachmentPath(fb.getId(), a.getStoredName()));
            String transcript = transcriptionService.transcribe(bytes, a.getOriginalName(), a.getContentType());
            if (!transcript.isBlank()) fb.setVoiceTranscript(transcript.trim());
            break;
        }

        fb.setContextJson(buildContextJson(req.clientContext()));
        return feedbackRepository.save(fb);
    }

    /**
     * 只读每个 MultipartFile 自身的元信息（体积/ContentType），不碰磁盘也不碰 DB——
     * 因此可以、也必须在建反馈行之前先跑完整批，任何一个不合法就整体拒绝，
     * 不会出现"前几个已经落库、后面这个才失败"的半成品状态。
     * 判定逻辑必须和 storeAttachments 的落盘分支逐条对应，两边分开是因为
     * "校验会不会通过"与"通过之后具体怎么存"是两件不同的事，硬合成一趟循环
     * 才是当初留下这个坑的原因。
     */
    private void validateAttachments(List<MultipartFile> files) {
        int images = 0;
        int audios = 0;
        for (MultipartFile f : files) {
            if (f == null || f.isEmpty()) continue;
            if (f.getSize() > MAX_ATTACHMENT_BYTES) {
                throw new IllegalArgumentException(LangText.of("附件过大（上限 20MB）：", "Attachment is too large (20MB limit): ") + safeName(f.getOriginalFilename()));
            }
            String ct = f.getContentType() == null ? "" : f.getContentType().toLowerCase();
            if (ct.startsWith("audio/")) {
                if (++audios > MAX_AUDIOS) throw new IllegalArgumentException(LangText.of("最多附 1 段语音", "At most 1 voice note may be attached"));
            } else if (ct.startsWith("image/")) {
                if (++images > MAX_IMAGES) throw new IllegalArgumentException(LangText.of("最多附 " + MAX_IMAGES + " 张图片", "At most " + MAX_IMAGES + " images may be attached"));
            } else {
                throw new IllegalArgumentException(LangText.of("只接受图片与语音附件：", "Only image and voice attachments are accepted: ") + safeName(f.getOriginalFilename()));
            }
        }
    }

    /** 落盘 + 落库。调用前必须已经过 validateAttachments，这里不再重复校验、只管存。 */
    private List<FeedbackAttachment> storeAttachments(Long feedbackId, List<MultipartFile> files) throws IOException {
        Path dir = feedbackDir(feedbackId);
        Files.createDirectories(dir);
        List<FeedbackAttachment> out = new ArrayList<>();
        int seq = 0;
        for (MultipartFile f : files) {
            if (f == null || f.isEmpty()) continue;
            String ct = f.getContentType() == null ? "" : f.getContentType().toLowerCase();
            String type = ct.startsWith("audio/") ? FeedbackAttachment.TYPE_AUDIO : FeedbackAttachment.TYPE_IMAGE;

            // 落盘文件名由服务端生成：客户端文件名一律只作展示，不参与路径拼接
            String ext = extensionFor(type, ct, f.getOriginalFilename());
            String stored = (FeedbackAttachment.TYPE_AUDIO.equals(type) ? "voice-" : "img-") + (++seq) + ext;
            Path target = dir.resolve(stored);
            f.transferTo(target);

            FeedbackAttachment a = new FeedbackAttachment();
            a.setFeedbackId(feedbackId);
            a.setType(type);
            a.setStoredName(stored);
            a.setOriginalName(trim(safeName(f.getOriginalFilename()), 256));
            a.setContentType(trim(ct, 128));
            a.setSizeBytes(f.getSize());
            a.setCreatedAt(LocalDateTime.now());
            out.add(attachmentRepository.save(a));
        }
        return out;
    }

    private boolean isAiContentReport(Map<String, Object> clientContext) {
        return clientContext != null && "ai-content-report".equals(clientContext.get("type"));
    }

    private String buildContextJson(Map<String, Object> clientContext) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        if (isAiContentReport(clientContext)) {
            Map<String, Object> report = new LinkedHashMap<>();
            for (String key : List.of("type", "platform", "conversationId")) {
                if (clientContext.get(key) instanceof String value) report.put(key, value);
            }
            ctx.put("client", report);
        } else {
            ctx.put("runtime", contextCollector.runtimeInfo());
            ctx.put("client", clientContext == null ? Map.of() : clientContext);
            String logTail = contextCollector.backendLogTail();
            if (!logTail.isEmpty()) ctx.put("backendLogTail", logTail);
        }
        try {
            return mapper.writeValueAsString(ctx);
        } catch (Exception e) {
            log.warn("反馈上下文序列化失败: {}", e.toString());
            return "{}";
        }
    }

    /**
     * 云端收件箱：收下别的安装上传来的一条反馈。
     *
     * <p>与 {@link #submit} 的区别只有三处：没有登录用户、带上传方的 installId+clientRef
     * 做幂等、正文里的版本/平台**照抄上传方的**（云端自己的版本号对排障没有意义）。
     *
     * <p>行与附件行在同一个事务里：附件存不全就整体回滚，不留「有行无附件」的半成品给重试当成已收下
     * （dev-board#2587 复核）。
     *
     * @return 已存在则原样返回旧行（幂等），不会重复建
     */
    @Transactional(rollbackFor = Exception.class)
    public UserFeedback ingest(String installId, String clientRef, IngestRequest req,
                               List<MultipartFile> files) throws IOException {
        var existing = feedbackRepository.findByInstallIdAndClientRef(installId, clientRef);
        if (existing.isPresent()) return existing.get();

        String text = req.text() == null ? "" : req.text().trim();
        List<MultipartFile> safeFiles = files == null ? List.of() : files;
        if (text.isEmpty() && safeFiles.isEmpty() && (req.voiceTranscript() == null || req.voiceTranscript().isBlank())) {
            throw new IllegalArgumentException(LangText.of("空反馈", "Empty feedback"));
        }
        if (text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS);
        // 与 submit() 同理：先校验完全部附件，再落第一行库——ingest() 按 clientRef 去重，
        // 半成品行一旦落库，后续同 clientRef 的重试会直接命中它、永远没有机会补全附件。
        validateAttachments(safeFiles);

        LocalDateTime now = LocalDateTime.now();
        String noise = isDevBuild(req.appVersion()) && !isAiContentReportContext(req.contextJson()) ? "dev-build" : null;
        String hold = noise == null ? holdReason(installId, text, req.contextJson(), safeFiles.isEmpty(), now) : null;

        UserFeedback fb = new UserFeedback();
        fb.setUserId(null);
        fb.setSource(UserFeedback.SOURCE_CLOUD);
        fb.setInstallId(trim(installId, 64));
        fb.setClientRef(trim(clientRef, 64));
        fb.setKind(UserFeedback.KIND_IDEA.equals(req.kind()) ? UserFeedback.KIND_IDEA : UserFeedback.KIND_BUG);
        fb.setText(text);
        fb.setVoiceTranscript(req.voiceTranscript());
        fb.setPage(trim(req.page(), 256));
        fb.setAppVersion(trim(req.appVersion(), 64));
        fb.setPlatform(trim(req.platform(), 128));
        fb.setContextJson(req.contextJson());
        fb.setStatus(UserFeedback.STATUS_NEW);
        if (noise != null) {
            // 源码 dev 构建不是用户：收下但直接结案为噪声，/pending 只取 NEW，分诊不会再被它拉起来
            fb.setStatus(UserFeedback.STATUS_SKIPPED);
            fb.setTriageVerdict("NOISE");
            fb.setTriageJson("{\"verdict\":\"NOISE\",\"confidence\":1.0,\"reason\":\"" + noise + "\",\"auto\":true}");
            fb.setHandledAt(now);
        } else if (hold != null) {
            // 疑似重复只是「先放一边」，不下结论：没有分诊判定、没有结案时间，人在控制台随时可放回
            fb.setStatus(UserFeedback.STATUS_HELD);
            fb.setTriageJson("{\"held\":true,\"reason\":\"" + hold + "\",\"auto\":true}");
        }
        fb.setAttempts(0);
        fb.setUploaded(true);
        fb.setCreatedAt(now);
        fb = feedbackRepository.save(fb);

        try {
            storeAttachments(fb.getId(), safeFiles);
        } catch (IOException | RuntimeException e) {
            // 附件没存全：整个方法在一个事务里（见方法注解），抛出去后这一行连同已写的附件行一起回滚，
            // 上传方按失败重试同一个 clientRef 时不会命中缺附件的半成品；已落盘的文件这里顺手清掉（dev-board#2587 复核）。
            deleteQuietly(feedbackDir(fb.getId()));
            throw e;
        }
        return fb;
    }

    private static void deleteQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 尽力而为：剩下的孤儿文件不被任何行引用
                }
            });
        } catch (IOException | RuntimeException ignored) {
            // 目录不存在或不可读：没有可清的
        }
    }

    /** 跨安装同文判定的最短长度：太短的话（「打不开」「崩了」）不同用户真会撞上。 */
    static final int REPEATED_TEXT_MIN_CHARS = 24;
    /** 已有这么多个别的（非 dev）安装交过一字不差的同一段话，再来的才打噪声标签：前几份照常进分诊，人一定看得到。 */
    static final int REPEATED_TEXT_OTHER_INSTALLS = 2;

    /**
     * 源码 dev 构建（版本号就是字面量 {@code dev}）：开发/自动化环境，不是装了正式版的用户。
     * 桌面端上传前据此不发；云端收到老 dev 构建的也据此不进分诊队列。
     */
    public static boolean isDevBuild(String appVersion) {
        return appVersion != null && "dev".equalsIgnoreCase(appVersion.trim());
    }

    /**
     * 收件时先放一边（{@link UserFeedback#STATUS_HELD}）的原因（dev-board#2587），null 表示正常进分诊队列。
     * 只是疑似、不是结论：行、clientRef、版本、页面、现场全部照存，控制台可见可放回，回执对上传方报 NEW。
     * <ul>
     *   <li>AI 内容举报永远不扣——它必须走人工路线（OptimizerAgentService 的无条件人工分支）；</li>
     *   <li>同一安装 24 小时内同一段话、而前一条还在待分诊：{@code duplicate-of-<id>}（前一条人会看到）；</li>
     *   <li>无附件、足够长、且 7 天内已有至少 {@value #REPEATED_TEXT_OTHER_INSTALLS} 个别的正式版安装交过
     *       一字不差的同一段话：每轮换新 installId 的脚本灌库特征。dev 行不算进历史，前几份照常进队列。</li>
     * </ul>
     */
    private String holdReason(String installId, String text, String contextJson, boolean noFiles, LocalDateTime now) {
        if (isAiContentReportContext(contextJson)) return null;
        if (!noFiles || text.isEmpty()) return null;
        var pendingTwin = feedbackRepository.findFirstByInstallIdAndTextAndStatusAndCreatedAtAfterOrderByIdAsc(
                installId, text, UserFeedback.STATUS_NEW, now.minusDays(1));
        if (pendingTwin != null && pendingTwin.isPresent()) return "duplicate-of-" + pendingTwin.get().getId();
        if (text.length() >= REPEATED_TEXT_MIN_CHARS
                && feedbackRepository.countOtherReleaseInstallsWithText(text, installId, now.minusDays(7))
                >= REPEATED_TEXT_OTHER_INSTALLS) {
            return "repeated-text-across-installs";
        }
        return null;
    }

    /** 与 OptimizerAgentService 同一判据：contextJson.client.type = ai-content-report。 */
    private boolean isAiContentReportContext(String contextJson) {
        if (contextJson == null || contextJson.isBlank()) return false;
        try {
            return "ai-content-report".equals(new ObjectMapper().readTree(contextJson)
                    .path("client").path("type").asText());
        } catch (Exception e) {
            return false;
        }
    }

    public void markUploaded(UserFeedback fb) {
        fb.setUploaded(true);
        fb.setUploadedAt(LocalDateTime.now());
        feedbackRepository.save(fb);
    }

    public List<FeedbackAttachment> attachmentsOf(Long feedbackId) {
        return attachmentRepository.findByFeedbackIdOrderByIdAsc(feedbackId);
    }

    public Resource readAttachment(Long feedbackId, Long attachmentId) {
        FeedbackAttachment a = attachmentRepository.findById(attachmentId)
                .filter(x -> x.getFeedbackId().equals(feedbackId))
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("附件不存在", "Attachment not found")));
        return new FileSystemResource(attachmentPath(feedbackId, a.getStoredName()));
    }

    public List<UserFeedback> list(String status, int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        var page = PageRequest.of(0, safeLimit);
        if (status == null || status.isBlank()) {
            return feedbackRepository.findByOrderByIdDesc(page);
        }
        return feedbackRepository.findByStatusOrderByIdDesc(status.trim().toUpperCase(), page);
    }

    /** 用户自己提交过的反馈（浮窗「我的反馈」用）：不要求管理员，只看自己的行。 */
    public List<UserFeedback> listByUser(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return feedbackRepository.findByUserIdOrderByIdDesc(userId, PageRequest.of(0, safeLimit));
    }

    public Path feedbackDir(Long feedbackId) {
        return storageResolver.globalRoot().resolve("feedback").resolve(String.valueOf(feedbackId));
    }

    public Path attachmentPath(Long feedbackId, String storedName) {
        return feedbackDir(feedbackId).resolve(storedName);
    }

    private static String extensionFor(String type, String contentType, String originalName) {
        String ct = contentType == null ? "" : contentType;
        if (ct.contains("png")) return ".png";
        if (ct.contains("jpeg") || ct.contains("jpg")) return ".jpg";
        if (ct.contains("gif")) return ".gif";
        if (ct.contains("webp") && FeedbackAttachment.TYPE_IMAGE.equals(type)) return ".webp";
        if (ct.contains("webm")) return ".webm";
        if (ct.contains("ogg")) return ".ogg";
        if (ct.contains("mp4") || ct.contains("m4a")) return ".m4a";
        if (ct.contains("mpeg")) return ".mp3";
        if (ct.contains("wav")) return ".wav";
        return FeedbackAttachment.TYPE_AUDIO.equals(type) ? ".bin" : ".png";
    }

    /** 客户端文件名只用于展示：去掉路径分隔符，避免任何形式的目录穿越。 */
    private static String safeName(String name) {
        if (name == null) return "";
        return name.replaceAll("[\\\\/\\r\\n]", "_");
    }

    private static String trim(String v, int max) {
        if (v == null) return null;
        String s = v.trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** 提交请求（正文部分，与附件一起来自同一个 multipart 请求）。 */
    public record SubmitRequest(String kind, String text, Long projectId, String page,
                                Map<String, Object> clientContext) {
    }

    /** 云端收件箱的入站请求：上传方已经采好的现场原样带过来。 */
    public record IngestRequest(String kind, String text, String voiceTranscript, String page,
                                String appVersion, String platform, String contextJson) {
    }
}
