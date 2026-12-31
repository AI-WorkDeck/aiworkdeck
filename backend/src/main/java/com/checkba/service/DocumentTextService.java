// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.util.LogSafe;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.model.entity.ProjectFile;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageServiceFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * 文档全文抽取服务：docx/xlsx 等走 Apache Tika；PDF 走 PDFBox 3 原生 API。
 * 注意：不能用 Tika 解析 PDF——项目 classpath 是 PDFBox 3.0.1，而 Tika 2.9.x 的
 * PDFParser 依赖 PDFBox 2.x 的 PDDocument.load（3.x 已删除），运行时会
 * NoSuchMethodError。由 FileController（/text、/compare）与 AI 工具
 * extract_file_text 共用。
 */
@Service
public class DocumentTextService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DocumentTextService.class);

    /**
     * 抽取结果的小容量 LRU（dev-board#729 ⑤）。
     *
     * <p>本机实测 {@code read_document} 中位 1128ms，而一轮对话里同一份文档常被读多次
     *（模型自己读一次、上下文组装注入一次、勾稽/审计工具再读一次），此前每次都重新跑
     * 一遍 Tika/PDFBox。条数刻意小：这不是持久缓存，只为了吃掉「同一轮里的重复抽取」。
     *
     * <p><b>不引 Caffeine</b>：全仓没有这个依赖，为 32 条缓存加一个新依赖不值当。
     */
    private static final int CACHE_MAX_ENTRIES = 32;

    /**
     * 超过这个长度的正文不进缓存：32 条 × 无上限 = 堆里随时可能躺着几百 MB 文本。
     * 200 万字符约 4MB（Java String 的 UTF-16），32 条封顶约 128MB 是上界，
     * 实际远达不到（单条到这个量级的文档极少）。
     */
    private static final int CACHE_MAX_TEXT_CHARS = 2_000_000;

    /**
     * 一条缓存。{@code lastModified}/{@code size} 取自 {@link Resource}（物理文件的 mtime 与长度），
     * <b>不是 project_file 表的 updatedAt</b>——编辑器保存、版本回退、插件写回都可能只动磁盘
     * 不动那一行，按 DB 时间戳判新旧会把改过的文档当成没改，喂给模型一份旧正文。
     */
    private record CachedText(long lastModified, long size, String text) {}

    /**
     * 物理文件的指纹：mtime + 字节数。
     *
     * <p>失效判据在本仓只有这一份（内存 LRU 与 project_file_text_cache 落库缓存共用），
     * 各写一份的后果是两层缓存对「文件改没改」给出不同答案。
     */
    public record FileStamp(long lastModified, long size) {}

    private final Map<String, CachedText> textCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedText> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            });

    private final StorageServiceFactory storageServiceFactory;

    public DocumentTextService(StorageServiceFactory storageServiceFactory) {
        this.storageServiceFactory = storageServiceFactory;
    }

    /**
     * 抽取项目文件的纯文本内容。
     *
     * <p>按 (fileId 或路径, 物理文件 mtime, 长度) 命中小容量 LRU；mtime/长度取不到
     *（某些 Resource 实现不支持）时一律当缓存未命中处理，宁可重抽一次也不给出陈旧正文。
     */
    /** 未接受修订的 w:ins / w:del 起始标签（不含 w:delText、w:insideH 之类同前缀元素）。 */
    private static final java.util.regex.Pattern PENDING_REVISION = java.util.regex.Pattern.compile("<w:(?:ins|del)[\\s>/]");

    /**
     * docx 正文里还没接受或拒绝的修订数（巡检 1203-0250）。{@link #extractText} 读的是「全部接受」后的文字，
     * 按标准审查时结论可能建立在未接受的修订上，调用方据此提示用户。读不到或不是 docx 时返回 0，不影响主流程。
     */
    public int pendingTrackedChanges(ProjectFile file) {
        try {
            Resource resource = storageServiceFactory.getStorageService().load(resolvePath(file));
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(resource.getInputStream())) {
                for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    if ("word/document.xml".equals(entry.getName())) {
                        return countPendingRevisions(new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (Exception ignored) {
            // 计数只是提示，读不到不挡审查
        }
        return 0;
    }

    static int countPendingRevisions(String documentXml) {
        if (documentXml == null || documentXml.isEmpty()) return 0;
        java.util.regex.Matcher m = PENDING_REVISION.matcher(documentXml);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    public String extractText(ProjectFile file) throws IOException, TikaException {
        refuseAi(file);
        return extractTextForUser(file);
    }

    /**
     * Same text for something the user reads themselves (own search, comparison, export). Never pass the result to a model:
     * {@link #extractText} refuses files the lawyer keeps from the AI, this one does not (dev-board#2801).
     */
    public String extractTextForUser(ProjectFile file) throws IOException, TikaException {
        if (SensitiveRecoveryKit.isRecoveryFile(file.getName()) || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath()))
            throw new IOException(SensitiveRecoveryKit.aiReadNotice());
        String filePath = resolvePath(file);

        boolean isPdf = "pdf".equalsIgnoreCase(file.getFileType())
                || (file.getName() != null && file.getName().toLowerCase().endsWith(".pdf"));

        try {
            Resource resource = storageServiceFactory.getStorageService().load(filePath);
            String key = file.getId() != null ? "id:" + file.getId() : "path:" + filePath;
            FileStamp stamp = stampOf(resource, filePath);
            if (stamp != null) {
                CachedText hit = textCache.get(key);
                if (hit != null && hit.lastModified() == stamp.lastModified() && hit.size() == stamp.size()) {
                    return hit.text();
                }
            }
            String text;
            try (InputStream is = resource.getInputStream()) {
                text = isPdf ? parsePdf(is) : parse(is);
            }
            if (stamp != null && text != null && text.length() <= CACHE_MAX_TEXT_CHARS) {
                textCache.put(key, new CachedText(stamp.lastModified(), stamp.size(), text));
            }
            return text;
        } catch (StorageException e) {
            throw new IOException("加载文件失败: " + filePath, e);
        }
    }


    /**
     * 纯文本文件（txt/md/csv…）按字节解码，口径见
     * {@link com.checkba.service.ai.context.FileContentExtractorService#decodeText}：UTF-8 严格解码、失败回退 GBK。
     *
     * <p>不走 Tika：短小的 GBK 中文 txt 它常常抽回空串，于是全文检索搜不到一份 AI 读得出的会议纪要
     *（dev-board#1065）。判据用 {@code FileContentExtractorService.isPlainTextName}，与 AI 读文件同一份。
     */
    public String extractPlainText(ProjectFile file) throws IOException {
        refuseAi(file);
        return extractPlainTextForUser(file);
    }

    private static void refuseAi(ProjectFile file) throws IOException {
        if (SensitiveRecoveryKit.isRecoveryFile(file.getName()) || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath()))
            throw new IOException(SensitiveRecoveryKit.aiReadNotice());
        if (!ProjectFileAccessService.canAiRead(file)) throw new IOException(ProjectFileAccessService.aiBlockedNotice());
    }

    /** {@link #extractPlainText} for the user's own eyes; see {@link #extractTextForUser}. */
    public String extractPlainTextForUser(ProjectFile file) throws IOException {
        if (SensitiveRecoveryKit.isRecoveryFile(file.getName()) || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath()))
            throw new IOException(SensitiveRecoveryKit.aiReadNotice());
        String filePath = resolvePath(file);
        try {
            Resource resource = storageServiceFactory.getStorageService().load(filePath);
            try (InputStream is = resource.getInputStream()) {
                return com.checkba.service.ai.context.FileContentExtractorService.decodeText(is.readAllBytes());
            }
        } catch (StorageException e) {
            throw new IOException("加载文件失败: " + filePath, e);
        }
    }

    /**
     * 取物理文件的指纹，供落库缓存（project_file_text_cache）判失效。
     *
     * <p>返回 null 表示「拿不到指纹」（远端存储、特殊 Resource、文件不存在），
     * 调用方一律按<b>不缓存</b>处理——宁可每次重抽，也不能给出陈旧正文。
     */
    public FileStamp stampOf(ProjectFile file) {
        try {
            String filePath = resolvePath(file);
            Resource resource = storageServiceFactory.getStorageService().load(filePath);
            return stampOf(resource, filePath);
        } catch (Exception e) {
            log.debug("无法取得 fileId={} 的文件指纹: {}", file == null ? null : file.getId(), LogSafe.why(e));
            return null;
        }
    }

    private FileStamp stampOf(Resource resource, String filePath) {
        try {
            long mtime = resource.lastModified();
            long size = resource.contentLength();
            return mtime > 0 && size >= 0 ? new FileStamp(mtime, size) : null;
        } catch (Exception e) {
            // 拿不到指纹就不缓存（远端存储/特殊 Resource）：只是少一层加速
            log.debug("无法读取 {} 的 mtime/size，本次不走抽取缓存: {}", LogSafe.chars(filePath), LogSafe.why(e));
            return null;
        }
    }

    private static String resolvePath(ProjectFile file) throws IOException {
        // 只认 filePath（dev-board#1035）：wpsFileId 不是存储键，拿它当路径读到的是无关文件或根本不存在
        String filePath = file.getFilePath();
        if (!StringUtils.hasText(filePath)) {
            throw new IOException("文件路径为空: " + file.getId());
        }
        return filePath;
    }

    /**
     * 非 PDF 格式的通用抽取（docx/xlsx/pptx/txt 等）。
     * docx 的待处理修订先按 {@link DocxPendingRevisionText} 改写成「最终文本 + ⟦⟧ 标记」，
     * 否则 Tika 会把删除与插入拼在一起（「7 → 15」读成「715」）。
     */
    public String parse(InputStream is) throws IOException, TikaException {
        Tika tika = new Tika();
        // 默认 100k chars 上限会截断长文档，放宽到 5M chars
        tika.setMaxStringLength(5 * 1024 * 1024);
        // 只有 zip 容器（docx/xlsx/pptx）才读进内存改写——POI 打开 OOXML 本来就整包进内存；
        // 其余格式照旧流式交给 Tika。
        java.io.BufferedInputStream in = new java.io.BufferedInputStream(is);
        in.mark(2);
        boolean zip = in.read() == 'P' && in.read() == 'K';
        in.reset();
        if (!zip) return tika.parseToString(in);
        DocxPendingRevisionText.Marked marked = DocxPendingRevisionText.mark(in.readAllBytes());
        String text = tika.parseToString(new java.io.ByteArrayInputStream(marked.bytes()));
        return marked.notice() == null ? text : "⟦注:" + marked.notice() + "⟧\n" + text;
    }

    /**
     * 朗读口径（patrol 20261203-1110）：docx 待处理修订按接受后的文本、不带 ⟦⟧ 标记，批注不进正文。
     * 只给「文本转语音 › 导入」用；AI 与检索仍走 {@link #parse}。
     */
    public String parseForReading(InputStream is) throws IOException, TikaException {
        java.io.BufferedInputStream in = new java.io.BufferedInputStream(is);
        in.mark(2);
        boolean zip = in.read() == 'P' && in.read() == 'K';
        in.reset();
        if (!zip) return parse(in);
        byte[] bytes = DocxPendingRevisionText.withoutComments(in.readAllBytes());
        String text = DocxPendingRevisionText.stripMarkers(parse(new java.io.ByteArrayInputStream(bytes)));
        String notice = DocxPendingRevisionText.mark(bytes).notice();
        return notice == null ? text : notice + "\n" + text;
    }

    /** {@link #extractText} 的朗读口径；不进缓存（用的地方少，量小）。结果交给插件面板和合同审阅，同样不给已设为不给 AI 看的文件。 */
    public String extractReadingText(ProjectFile file) throws IOException, TikaException {
        refuseAi(file);
        if (SensitiveRecoveryKit.isRecoveryFile(file.getName()) || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath()))
            throw new IOException(SensitiveRecoveryKit.aiReadNotice());
        String filePath = resolvePath(file);
        boolean isPdf = "pdf".equalsIgnoreCase(file.getFileType())
                || (file.getName() != null && file.getName().toLowerCase().endsWith(".pdf"));
        try (InputStream is = storageServiceFactory.getStorageService().load(filePath).getInputStream()) {
            return isPdf ? parsePdf(is) : parseForReading(is);
        } catch (StorageException e) {
            throw new IOException("加载文件失败: " + filePath, e);
        }
    }

    /**
     * PDF 文本抽取（PDFBox 3 原生 API）。扫描版 PDF 无文本层时返回空串。
     */
    public String parsePdf(InputStream is) throws IOException {
        try (PDDocument doc = Loader.loadPDF(is.readAllBytes())) {
            PDFTextStripper stripper = new PDFTextStripper();
            return stripper.getText(doc);
        }
    }
}
