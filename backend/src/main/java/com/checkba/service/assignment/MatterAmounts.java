// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AiAssistantFiles;
import com.checkba.service.DocumentTextService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.LateChargeAmounts;
import com.checkba.service.ai.context.FileContentExtractorService;
import com.checkba.service.file.PdfTextLayer;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.util.LogSafe;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 案件全部文件里写着的数（dev-board#2810）：替换「AI 自己算的」违约金之前，程序自己来找一遍，不看这次运行读过哪些。
 * 只在本机抽文字，不触发云端识别。complete 只有在每一份都确实读全时为真：拿不准就是没读全——
 * 把真实的合同金额显示成「未计算」是绝不能出的错。
 */
@Service
@Slf4j
public class MatterAmounts {
    static final int MAX_FILES = 300, MAX_PAGES = 500, MAX_FILE_BYTES = 20 * 1024 * 1024;
    /** DocumentTextService.parse 到 5×1024×1024 字就静默截断。 */
    static final int MAX_CHARS = 5 * 1024 * 1024;
    /** 大过这个的图多半是扫描页或截图，里面的字抽不出来；徽标、印章不到。 */
    static final int IMAGE_BYTES = 20 * 1024, IMAGE_PIXELS = 500_000;

    public record Found(NavigableSet<BigDecimal> numbers, boolean complete) {}

    private final ProjectFileRepository files;
    private final ProjectFileService storage;
    private final DocumentTextService texts;
    private final ProjectFileTextExtractor extractor;

    public MatterAmounts(ProjectFileRepository files, ProjectFileService storage, DocumentTextService texts,
                         ProjectFileTextExtractor extractor) {
        this.files = files;
        this.storage = storage;
        this.texts = texts;
        this.extractor = extractor;
    }

    /** 到时限就停，已经找到的照样返回，complete 为假。 */
    public Found of(Collection<Long> projectIds, Duration limit) {
        NavigableSet<BigDecimal> numbers = new ConcurrentSkipListSet<>();
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            boolean complete = true;
            for (Long id : projectIds) complete &= scan(id, numbers);
            return complete;
        });
        Thread t = new Thread(task, "matter-amounts");
        t.setDaemon(true);
        t.start();
        try {
            return new Found(numbers, task.get(limit.toMillis(), TimeUnit.MILLISECONDS));
        } catch (Exception e) {
            task.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.info("[LateCharge] files not fully checked: {}", LogSafe.why(e));
            return new Found(numbers, false);
        }
    }

    /** 助理自己起草的：「AI 助手文件」里的，或文件行上登记着是交办产出的（挪到别处也认得）。不看文件名。 */
    public boolean draft(ProjectFile f) {
        return AssignmentOutputs.hasRunId(f.getMetaJson()) || AiAssistantFiles.contains(f, files);
    }

    private boolean scan(Long projectId, NavigableSet<BigDecimal> numbers) {
        Set<Long> assistant = AiAssistantFiles.subtreeIds(projectId, files);
        List<ProjectFile> rows = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !"folder".equalsIgnoreCase(f.getFileType()) && !assistant.contains(f.getId())).toList();
        boolean complete = rows.size() <= MAX_FILES;
        for (ProjectFile f : rows.subList(0, Math.min(rows.size(), MAX_FILES))) {
            if (Thread.currentThread().isInterrupted()) return false;
            boolean whole = false;
            // 律师挪出去用的交办草稿：里面的数不算出处，但也可能已经改成定稿，拿不准
            if (!AssignmentOutputs.hasRunId(f.getMetaJson())) {
                try {
                    whole = read(f, numbers);
                } catch (Exception | LinkageError | StackOverflowError e) {
                    log.debug("[LateCharge] file {} could not be read in full: {}", f.getId(), LogSafe.why(e));
                }
            }
            if (!whole) log.info("[LateCharge] file {} not read in full", f.getId());
            complete &= whole;
        }
        return complete;
    }

    /** 只有这几种格式说得出读没读全；其余（旧版 Office、图片、录音、压缩包……）有现成文字就收，一律算没读全。 */
    private boolean read(ProjectFile f, NavigableSet<BigDecimal> numbers) throws Exception {
        String name = f.getName() == null ? "" : f.getName().toLowerCase(Locale.ROOT);
        boolean pdf = name.endsWith(".pdf"), office = name.endsWith(".docx") || name.endsWith(".xlsx") || name.endsWith(".pptx");
        boolean plain = FileContentExtractorService.isPlainTextName(name);
        if (AssignmentEngine.sensitive(f)) return false;
        if (pdf || office || plain) {
            byte[] bytes = storage.getFileBytes(f.getId(), MAX_FILE_BYTES);
            if (bytes == null) return false;
            if (plain) return LateChargeAmounts.collect(FileContentExtractorService.decodeText(bytes), numbers);
            if (office) {
                if (bytes.length < 2 || bytes[0] != 'P' || bytes[1] != 'K') return false;   // 加了密、坏了、或只是改了扩展名
                String text = texts.parse(new ByteArrayInputStream(bytes));
                return LateChargeAmounts.collect(text, numbers) & text.length() < MAX_CHARS & !text.isBlank() & noPictures(bytes);
            }
            if (pdf(bytes, numbers)) return true;
        }
        // 扫描件以前识别过的，缓存里有（也可能只识别了前几页）；没有就抛 NEEDS_OCR，不去识别
        LateChargeAmounts.collect(extractor.extractTextWithoutOcr(f), numbers);
        return false;
    }

    private static boolean noPictures(byte[] bytes) throws java.io.IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                String n = e.getName().toLowerCase(Locale.ROOT);
                if (n.contains("/embeddings/") || n.contains("/charts/") || n.contains("/diagrams/")) return false;
                if (n.contains("/media/") && zip.readNBytes(IMAGE_BYTES + 1).length > IMAGE_BYTES) return false;
            }
        }
        return true;
    }

    /** 逐页看：每一页都要有够用的文字层、没有大图、没有表单或批注（那些字抽不出来）。 */
    private static boolean pdf(byte[] bytes, NavigableSet<BigDecimal> numbers) throws java.io.IOException {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            boolean whole = doc.getNumberOfPages() <= MAX_PAGES && doc.getDocumentCatalog().getAcroForm(null) == null;
            PDFTextStripper stripper = new PDFTextStripper();
            for (int i = 1; i <= Math.min(doc.getNumberOfPages(), MAX_PAGES) && !Thread.currentThread().isInterrupted(); i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                String text = stripper.getText(doc);
                PDPage page = doc.getPage(i - 1);
                whole &= LateChargeAmounts.collect(text, numbers) & PdfTextLayer.isUsable(text) && !bigPicture(page.getResources(), 0)
                        && page.getAnnotations().stream().allMatch(a -> a instanceof PDAnnotationLink);
            }
            return whole;
        }
    }

    private static boolean bigPicture(PDResources resources, int depth) throws java.io.IOException {
        if (resources == null) return false;
        if (depth > 4) return true;
        for (COSName n : resources.getXObjectNames()) {
            PDXObject x = resources.getXObject(n);
            if (x instanceof PDImageXObject image && (long) image.getWidth() * image.getHeight() >= IMAGE_PIXELS) return true;
            if (x instanceof PDFormXObject form && bigPicture(form.getResources(), depth + 1)) return true;
        }
        return false;
    }
}
