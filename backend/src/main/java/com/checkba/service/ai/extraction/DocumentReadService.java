// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.DocumentTextService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.PdfTextLayer;
import com.checkba.service.file.ProjectFileTextExtractor;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * 读一份项目文件的正文，并给出「读不了」的原因分类（dev-board#2506）。
 *
 * <p>两个调用方共用这一份口径：AI 工具 {@code review_files}（{@link #read}，输出与改动前逐字相同）
 * 和表格化审阅的服务端抽取运行（{@link #readForRun}：带文字层的 PDF 按页读，记下每页起点，引文据此给页码）。
 * 扫描件只在用户的「扫描件识别」允许云端识别时才识别（抽取器自己的规则，dev-board#1901）。
 */
@Service
public class DocumentReadService {

    /** 能读出正文的类型（与 search_project_content 同一口径，外加图片/扫描件走抽取器自己的 OCR 规则）。 */
    public static final Set<String> READABLE = Set.of(
            "doc", "docx", "rtf", "odt", "wps", "xls", "xlsx", "csv", "ods", "et", "ppt", "pptx", "odp", "dps",
            "pdf", "txt", "md", "markdown", "html", "htm", "json", "xml", "eml", "msg");
    /** 图片复用抽取器的用户 OCR 授权检查；预估绝不触发付费识别。 */
    public static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "bmp", "tif", "tiff", "webp", "heic");

    /** 读不了的原因分类（抽取运行的 failure_class）。 */
    public static final String NO_TEXT_LAYER = "no_text_layer";
    public static final String EMPTY = "empty";
    public static final String CORRUPT = "corrupt";
    public static final String ENCRYPTED = "encrypted";
    public static final String TOO_LARGE = "too_large";
    public static final String UNSUPPORTED = "unsupported";

    /** PDFBox 按页读之前的字节上限（同抽取器 MAX_BYTES）。 */
    static final long MAX_PDF_BYTES = ProjectFileTextExtractor.MAX_BYTES;

    /**
     * 一次读取的结果。text 为 null 表示读不了，此时 failureClass 与 reason 有值（reason 按界面语言，一句人话）。
     */
    public record Result(String text, String failureClass, String reason) {
        static Result ok(String text) {
            return new Result(text, null, null);
        }

        static Result fail(String cls, String reason) {
            return new Result(null, cls, reason);
        }
    }

    /**
     * 抽取运行读到的正文。pageStarts 非空时是 PDF 每页在 text 里的起点（页之间以 \f 相隔）。
     * charsTotal 是全文长度，text 最多 maxChars 字（超出的不读，fullyRead=false）。
     */
    public record RunText(String text, int[] pageStarts, long charsTotal, boolean fullyRead,
                          String failureClass, String reason, java.util.List<StructuredExcelReader.CellSpan> cells) {
        public RunText(String text, int[] pageStarts, long charsTotal, boolean fullyRead, String failureClass, String reason) {
            this(text, pageStarts, charsTotal, fullyRead, failureClass, reason, java.util.List.of());
        }
        public StructuredExcelReader.CellSpan cellAt(int start, int end) {
            for (var cell : cells) if (start >= cell.start() && end <= cell.end()) return cell;
            return null;
        }
        public boolean failed() {
            return text == null;
        }

        /** offset 所在页（从 1 起）；不是按页读的返回 null。 */
        public Integer pageOf(int offset) {
            if (pageStarts == null || pageStarts.length == 0) return null;
            int i = Arrays.binarySearch(pageStarts, offset);
            if (i < 0) i = -i - 2;
            return Math.max(0, i) + 1;
        }

        public Integer pageCount() {
            return pageStarts == null ? null : pageStarts.length;
        }
    }

    private final ProjectFileTextExtractor textExtractor;
    private ProjectFileService projectFileService;
    private DocumentTextService documentTextService;

    public DocumentReadService(ProjectFileTextExtractor textExtractor) {
        this.textExtractor = textExtractor;
    }

    @Autowired(required = false)
    public void setProjectFileService(ProjectFileService projectFileService) {
        this.projectFileService = projectFileService;
    }

    @Autowired(required = false)
    public void setDocumentTextService(DocumentTextService documentTextService) {
        this.documentTextService = documentTextService;
    }

    /**
     * review_files 的读取口径（原 {@code FileReviewTools.read}，原因文案逐字不变）。
     */
    public Result read(ProjectFile file) {
        return read(file, null);
    }

    /**
     * runLanguage 非空是抽取运行在读：扫描件因「扫描件识别」没有允许云端识别而没读时，原因写成运行语言的一句人话，
     * 说明去哪里改设置（film #5）；review_files 的回执不变。
     */
    private Result read(ProjectFile file, String runLanguage) {
        return read(file, runLanguage, true);
    }

    /** allowOcr=false：只取文字层，扫描件记 no_text_layer，从不上传识别（开跑前的预估用）。 */
    private Result read(ProjectFile file, String runLanguage, boolean allowOcr) {
        if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) return Result.fail(UNSUPPORTED, com.checkba.service.ProjectFileAccessService.aiBlockedNotice());
        String ext = ext(file.getName());
        if (runLanguage == null && IMAGES.contains(ext)) {
            return Result.fail(UNSUPPORTED, LangText.of("图片，未逐张识别（需要时请单独打开识别）", "image, not recognised in a batch review (open it to recognise)"));
        }
        if (!READABLE.contains(ext) && !IMAGES.contains(ext)) {
            return Result.fail(UNSUPPORTED, LangText.of("这种格式读不出正文（." + ext + "）", "no readable text in this format (." + ext + ")"));
        }
        try {
            String text;
            try {
                // 预估与运行同一条路由、同样没有 50MB 闸（参考入口 extract 有，超大 docx 会被预估少算），只是不识别
                if (projectFileService != null && ("eml".equals(ext) || "msg".equals(ext))) {
                    if (file.getFileSize() != null && file.getFileSize() > EmailDocumentParser.MAX_BYTES)
                        throw new EmailDocumentParser.LimitException();
                    text = EmailDocumentParser.read(ext, projectFileService.getFileBytes(file.getId(), EmailDocumentParser.MAX_BYTES));
                } else if (projectFileService != null && ("xls".equals(ext) || "xlsx".equals(ext))) {
                    text = excel(file).text();
                } else text = allowOcr ? textExtractor.extractText(file) : textExtractor.extractTextWithoutOcr(file);
            } catch (java.io.IOException e) {
                if (allowOcr || "eml".equals(ext) || "msg".equals(ext) || e instanceof EmailDocumentParser.LimitException
                        || e instanceof ProjectFileService.FileReadLimitException || encryptedDocument(e) || e.getCause() != null) throw e;
                // 不识别的入口对扫描件给的是一句话的 IOException：预估里按没读处理
                return Result.fail(NO_TEXT_LAYER, LangText.of("扫描件，预估时不识别", "scanned file; not recognised for an estimate"));
            }
            if (!StringUtils.hasText(text)) {
                return Result.fail(IMAGES.contains(ext) ? NO_TEXT_LAYER : EMPTY, LangText.of("没有可读的文字（可能是空文件或未识别的扫描件）", "no readable text (empty, or an unrecognised scan)"));
            }
            return Result.ok(text);
        } catch (EmailDocumentParser.LimitException | ProjectFileService.FileReadLimitException e) {
            return Result.fail(TOO_LARGE, IngestionText.get("tooLarge"));
        } catch (ProjectFileTextExtractor.OcrConsentRequiredException e) {
            if (runLanguage != null) return Result.fail(NO_TEXT_LAYER, ocrOffReason(runLanguage));
            return Result.fail(NO_TEXT_LAYER, LangText.of("扫描件，未开启云端识别", "scanned file; cloud OCR is not enabled"));
        } catch (ProjectFileTextExtractor.OcrFailedException e) {
            return Result.fail(NO_TEXT_LAYER, LangText.of("扫描件识别失败", "scanned file could not be recognised"));
        } catch (ProjectFileTextExtractor.AudioNotTranscribedException e) {
            return Result.fail(UNSUPPORTED, LangText.of("音视频尚未转写", "audio/video not transcribed yet"));
        } catch (Exception e) {
            return encryptedDocument(e)
                    ? Result.fail(ENCRYPTED, LangText.of("文件已加密，打不开", "file is encrypted"))
                    : Result.fail(CORRUPT, LangText.of("文件打不开（可能已损坏）", "file could not be opened (possibly damaged)"));
        }
    }

    /**
     * 抽取运行的读取：带可用文字层的 PDF 按页读（引文据此给页码）；其余走 {@link #read}。
     * 打不开的再试一次（偶发的存储/解析失败，Phase 1 走查见过一份正常 PDF 首读失败）。
     */
    public RunText readForRun(ProjectFile file, int maxChars) {
        return readForRun(file, maxChars, null);
    }

    /** 同上；language 是运行语言（扫描件没识别的原因按它写）。 */
    public RunText readForRun(ProjectFile file, int maxChars, String language) {
        RunText first = readOnce(file, maxChars, language, true);
        if (first.failed() && CORRUPT.equals(first.failureClass())) {
            return readOnce(file, maxChars, language, true);
        }
        return first;
    }

    /** 开跑前预估（extract.estimate）的读取：同 {@link #readForRun}，但从不做云端识别（识别要计费）。 */
    public RunText readForEstimate(ProjectFile file, int maxChars) {
        return readOnce(file, maxChars, null, false);
    }

    /**
     * 从上传的内存字节抽取正文（如 DRL 导入，不写项目磁盘、不做云端识别）。
     */
    public RunText readUploadedBytes(String fileName, byte[] bytes, int maxChars) {
        String ext = ext(fileName);
        if (!READABLE.contains(ext)) {
            return new RunText(null, null, 0, false, UNSUPPORTED,
                    LangText.of("这种格式读不出正文（." + ext + "）", "no readable text in this format (." + ext + ")"));
        }
        try {
            if ("xls".equals(ext) || "xlsx".equals(ext)) return workbookText(StructuredExcelReader.read(bytes), maxChars);
            String text = "eml".equals(ext) || "msg".equals(ext) ? EmailDocumentParser.read(ext, bytes) : textExtractor.extractBytes(fileName, bytes);
            if (!StringUtils.hasText(text)) {
                return new RunText(null, null, 0, false, EMPTY,
                        LangText.of("没有可读的文字（可能是空文件或扫描件）", "no readable text (empty, or a scan)"));
            }
            return clip(text, null, maxChars);
        } catch (EmailDocumentParser.LimitException | ProjectFileService.FileReadLimitException e) {
            return new RunText(null, null, 0, false, TOO_LARGE,
                    IngestionText.get("tooLarge"));
        } catch (Exception e) {
            if (encryptedDocument(e) || encrypted(e)) {
                return new RunText(null, null, 0, false, ENCRYPTED, LangText.of("文件已加密，打不开", "file is encrypted"));
            }
            return new RunText(null, null, 0, false, CORRUPT,
                    LangText.of("文件打不开（可能已损坏或为扫描件）", "file could not be opened (possibly damaged or a scan)"));
        }
    }

    /** 扫描件、用户的「扫描件识别」不允许云端识别：一句话说清没读的原因和去哪里打开（≤200 字）。 */
    static String ocrOffReason(String language) {
        boolean zh = language != null && language.startsWith("zh");
        if (zh && language.equalsIgnoreCase("zh-TW")) return com.checkba.util.ZhHantConverter.toTraditional(ocrOffReason("zh-CN"));
        return zh ? "扫描件没有文字层；「扫描件识别」没有设为允许云端识别，所以没有读。可在 设置 → AI 功能设置 → 扫描件识别 中改为「允许云端识别并计费」后重读。"
                : "Scanned file with no text layer. Scanned Document Recognition is not set to allow cloud recognition, so it was not read. "
                + "Change it in Settings → AI → Scanned Document Recognition, then reread.";
    }

    private static RunText keptFromAi() {
        return new RunText(null, null, 0, false, UNSUPPORTED, com.checkba.service.ProjectFileAccessService.aiBlockedNotice());
    }

    private RunText readOnce(ProjectFile file, int maxChars, String language, boolean allowOcr) {
        if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) return keptFromAi();
        String ext = ext(file.getName());
        if (projectFileService != null && ("xls".equals(ext) || "xlsx".equals(ext))) {
            try {
                return workbookText(excel(file), maxChars);
            } catch (EmailDocumentParser.LimitException | ProjectFileService.FileReadLimitException e) {
                return new RunText(null, null, 0, false, TOO_LARGE,
                        IngestionText.get("tooLarge"));
            } catch (Exception e) {
                return new RunText(null, null, 0, false, encrypted(e) ? ENCRYPTED : CORRUPT,
                        IngestionText.get("workbookUnreadable"));
            }
        }
        if (isPdf(file) && projectFileService != null) {
            if (file.getFileSize() != null && file.getFileSize() > MAX_PDF_BYTES) {
                return new RunText(null, null, 0, false, TOO_LARGE,
                        LangText.of("文件超过 50MB，未读取", "file is larger than 50 MB; not read"));
            }
            PdfPages pages = null;
            try {
                pages = pdfPages(file);
            } catch (Exception e) {
                if (encrypted(e)) {
                    return new RunText(null, null, 0, false, ENCRYPTED, LangText.of("文件已加密，打不开", "file is encrypted"));
                }
                // 交给通用读取再判一次（它会给出损坏/扫描件等原因）
            }
            if (pages != null && PdfTextLayer.isUsable(pages.text())) {
                return clip(pages.text(), pages.starts(), maxChars);
            }
        }
        Result r = read(file, language == null ? "" : language, allowOcr);
        if (r.text() == null) {
            if (EMPTY.equals(r.failureClass()) && notAnOfficeZip(file)) {
                // Tika 对坏掉的 docx 常常抽回空串：字节不是 zip 包就是损坏，不是空文件
                return new RunText(null, null, 0, false, CORRUPT, LangText.of("文件打不开（可能已损坏）", "file could not be opened (possibly damaged)"));
            }
            return new RunText(null, null, 0, false, r.failureClass(), r.reason());
        }
        return clip(r.text(), null, maxChars);
    }

    private static RunText clip(String text, int[] starts, int maxChars) {
        long total = text.length();
        if (total <= maxChars) return new RunText(text, starts, total, true, null, null);
        String cut = text.substring(0, maxChars);
        int[] s = starts;
        if (starts != null) {
            int n = 0;
            while (n < starts.length && starts[n] < maxChars) n++;
            s = Arrays.copyOf(starts, Math.max(1, n));
        }
        return new RunText(cut, s, total, false, null, null);
    }

    private StructuredExcelReader.Result excel(ProjectFile file) throws Exception {
        if (file.getFileSize() != null && file.getFileSize() > StructuredExcelReader.MAX_BYTES)
            throw new EmailDocumentParser.LimitException();
        return StructuredExcelReader.read(projectFileService.getFileBytes(file.getId(), StructuredExcelReader.MAX_BYTES));
    }

    private static RunText workbookText(StructuredExcelReader.Result workbook, int maxChars) {
        RunText clipped = clip(workbook.text(), null, maxChars);
        return new RunText(clipped.text(), null, clipped.charsTotal(), clipped.fullyRead() && workbook.fullyRead(),
                null, null, workbook.cells().stream().filter(c -> c.end() <= clipped.text().length()).toList());
    }

    static final Set<String> OFFICE_ZIP = Set.of("docx", "xlsx", "pptx");

    /** docx/xlsx/pptx 本应是 zip 包：有字节却打不开 zip 的算损坏。读不到字节时不下结论。 */
    boolean notAnOfficeZip(ProjectFile file) {
        if (projectFileService == null || !OFFICE_ZIP.contains(ext(file.getName()))) return false;
        try {
            byte[] bytes = projectFileService.getFileBytes(file.getId());
            if (bytes == null || bytes.length == 0) return false;
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes))) {
                return zip.getNextEntry() == null;
            }
        } catch (Exception e) {
            return true;
        }
    }

    record PdfPages(String text, int[] starts) {}

    /** 每页单独抽（同 PluginHostImpl.pdfPageTexts），页之间用 \f 相隔，记下每页起点。 */
    PdfPages pdfPages(ProjectFile file) throws Exception {
        byte[] bytes = projectFileService.getFileBytes(file.getId());
        if (bytes == null) throw new java.io.IOException("no bytes");
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int n = doc.getNumberOfPages();
            int[] starts = new int[Math.max(1, n)];
            StringBuilder sb = new StringBuilder();
            PDFTextStripper stripper = new PDFTextStripper();
            for (int pg = 1; pg <= n; pg++) {
                if (pg > 1) sb.append('\f');
                starts[pg - 1] = sb.length();
                stripper.setStartPage(pg);
                stripper.setEndPage(pg);
                String t = stripper.getText(doc);
                sb.append(t == null ? "" : t.replace('\f', '\n'));
            }
            return new PdfPages(sb.toString(), starts);
        }
    }

    /** Content version of current stored bytes; unavailable or over-limit files return null. */
    public String contentHash(ProjectFile file) {
        try {
            if (file.getFileSize() != null && file.getFileSize() > ProjectFileTextExtractor.MAX_BYTES) return null;
            if (projectFileService != null) {
                byte[] bytes = projectFileService.getFileBytes(file.getId(), (int) ProjectFileTextExtractor.MAX_BYTES);
                return bytes == null || bytes.length > ProjectFileTextExtractor.MAX_BYTES ? null : PlaybookChunkService.hash(bytes);
            }
            RunText text = readForEstimate(file, PlaybookChunkService.MAX_DOCUMENT_CHARS);
            return text.failed() || !text.fullyRead() ? null : PlaybookChunkService.hash(text.text());
        } catch (Exception e) { return null; }
    }

    /** Read current bytes, avoiding an mtime/size cache for a versioned reference standard. */
    public RunText readPlaybook(ProjectFile file, boolean allowOcr, String language) {
        if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) return keptFromAi();
        if (projectFileService != null) {
            try {
                if (file.getFileSize() != null && file.getFileSize() > ProjectFileTextExtractor.MAX_BYTES)
                    return new RunText(null, null, 0, false, TOO_LARGE, null);
                RunText text = readUploadedBytes(file.getName(), projectFileService.getFileBytes(file.getId(), (int) ProjectFileTextExtractor.MAX_BYTES), PlaybookChunkService.MAX_DOCUMENT_CHARS);
                if (!text.failed() || !allowOcr) return text;
            } catch (Exception e) {
                return new RunText(null, null, 0, false, CORRUPT, null);
            }
        }
        return allowOcr ? readForRun(file, PlaybookChunkService.MAX_DOCUMENT_CHARS, language)
                : readForEstimate(file, PlaybookChunkService.MAX_DOCUMENT_CHARS);
    }

    /** 文件指纹（mtime:size），判断结果是否过期；取不到返回 null。 */
    public String stamp(ProjectFile file) {
        if (documentTextService == null || file == null) return null;
        try {
            DocumentTextService.FileStamp s = documentTextService.stampOf(file);
            return s == null ? null : s.lastModified() + ":" + s.size();
        } catch (Exception e) {
            return null;
        }
    }

    /** review_files 原有的加密判据（只认 Tika 的加密异常），保持回执不变。 */
    static boolean encryptedDocument(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.tika.exception.EncryptedDocumentException
                    || t instanceof org.apache.poi.EncryptedDocumentException
                    || (t.getMessage() != null && t.getMessage().contains("EncryptedDocument"))) return true;
        }
        return false;
    }

    /** PDFBox 直读时还要认密码保护的 PDF。 */
    static boolean encrypted(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.tika.exception.EncryptedDocumentException
                    || t instanceof org.apache.poi.EncryptedDocumentException
                    || t instanceof org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
                    || (t.getMessage() != null && t.getMessage().contains("EncryptedDocument"))) return true;
        }
        return false;
    }

    static boolean isPdf(ProjectFile f) {
        return "pdf".equals(ext(f.getName())) || "pdf".equalsIgnoreCase(f.getFileType());
    }

    public static String ext(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
