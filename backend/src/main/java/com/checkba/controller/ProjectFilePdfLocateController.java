// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.file.PdfQuoteLocator;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 打开证据定位时查 PDF 引文在哪一页、哪几行（dev-board#2506）。只读：读文件字节、不改任何东西、
 * 不出站。宿主 FilePreview 收到 {@code {type:'pdf', quote}} 且没有坐标时调用。
 *
 * <p>GET /api/projects/{projectId}/files/{fileId}/pdf-locate?quote=&amp;page=&amp;occurrence=
 * → {@code {code:0, data:{found, page, rects:[{page,x,y,w,h}], rotated, hasText, truncated}}}，坐标 0..1、左上原点。
 * 没找到是 {@code found:false}（不是错误；{@code hasText:false} 表示扫到的页没有文字层）；鉴权、归属、格式不对走全站 code≠0。
 * 文件不存在、不属于该项目与无权读取回同一句话（不给存在性探测留口子）。
 *
 * <p>开销：超过 {@link #MAX_PDF_BYTES} 的文件不查；结果按 文件 id + 更新时间 + 大小 + 参数 缓存（同一份文件
 * 反复点同一条引文不再重新解析），文件改过后键变、自然失效。
 */
@RestController
@RequestMapping("/api/projects/{projectId}/files")
public class ProjectFilePdfLocateController {
    /** 超过这个大小的 PDF 不做文字层定位（整份读进内存解析）。 */
    static final long MAX_PDF_BYTES = 64L * 1024 * 1024;
    private static final int CACHE_ENTRIES = 256;

    private final ProjectFileService files;
    private final ProjectFileAccessService access;
    private final Map<String, PdfQuoteLocator.Result> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, PdfQuoteLocator.Result> eldest) {
            return size() > CACHE_ENTRIES;
        }
    };

    public ProjectFilePdfLocateController(ProjectFileService files, ProjectFileAccessService access) {
        this.files = files;
        this.access = access;
    }

    @GetMapping("/{fileId}/pdf-locate")
    public Map<String, Object> locate(@PathVariable Long projectId, @PathVariable Long fileId,
                                      @RequestParam(value = "quote", required = false) String quote,
                                      @RequestParam(value = "page", required = false) Integer page,
                                      @RequestParam(value = "occurrence", required = false) Integer occurrence,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) throws Exception {
        Long user = AuthController.getUserIdFromSession(session);
        if (user == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in"));
        String q = quote == null ? "" : quote.trim();
        if (q.isEmpty()) throw new IllegalArgumentException(LangText.of("缺少引文", "Quote is required"));
        if (q.length() > PdfQuoteLocator.MAX_QUOTE_CHARS) {
            throw new IllegalArgumentException(LangText.of("引文过长（最多 500 字）", "Quote is too long (500 characters at most)"));
        }
        ProjectFile file = files.findFile(fileId).orElse(null);
        if (file == null || !Objects.equals(projectId, file.getProjectId())
                || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())) {
            // 与 requireRead 拒绝时同一个异常、同一句话：不让「不存在」和「没权限」可区分
            throw new ProjectFileAccessService.FileAccessDeniedException();
        }
        access.requireRead(file, user);
        if (!isPdf(file)) throw new IllegalArgumentException(LangText.of("只支持 PDF 文件", "Only PDF files are supported"));
        if (file.getFileSize() != null && file.getFileSize() > MAX_PDF_BYTES) throw tooLarge();

        String key = fileId + "|" + file.getUpdatedAt() + "|" + file.getFileSize() + "|" + page + "|" + occurrence + "|" + q;
        PdfQuoteLocator.Result r;
        synchronized (cache) { r = cache.get(key); }
        if (r == null) {
            byte[] bytes = files.getFileBytes(fileId);
            if (bytes != null && bytes.length > MAX_PDF_BYTES) throw tooLarge();
            try {
                r = bytes == null || bytes.length == 0 ? null : PdfQuoteLocator.locate(bytes, q, page, occurrence);
            } catch (java.io.IOException | RuntimeException e) {
                // 加密、损坏，或 PDFBox 内部抛的运行时异常：读不了文字层不等于「没有这段引文」，
                // 如实报读不了，且不把库的异常原文透给前端
                throw new IllegalArgumentException(LangText.of("无法读取这份 PDF 的文字", "Could not read the text of this PDF"));
            }
            if (r != null) synchronized (cache) { cache.put(key, r); }
        }
        Map<String, Object> data = new HashMap<>();
        data.put("found", r != null && r.found());
        data.put("page", r == null ? null : r.page());
        data.put("rotated", r != null && r.rotated());
        data.put("hasText", r != null && r.hasText());
        data.put("truncated", r != null && r.truncated());
        List<Map<String, Object>> rects = new ArrayList<>();
        if (r != null) {
            for (PdfQuoteLocator.Rect rect : r.rects()) {
                rects.add(Map.of("page", rect.page(), "x", rect.x(), "y", rect.y(), "w", rect.w(), "h", rect.h()));
            }
        }
        data.put("rects", rects);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", data);
        return result;
    }

    private static IllegalArgumentException tooLarge() {
        return new IllegalArgumentException(LangText.of("PDF 太大，无法在文字层里定位引文", "This PDF is too large to search its text for the quote"));
    }

    private static boolean isPdf(ProjectFile file) {
        String name = file.getName() == null ? "" : file.getName().toLowerCase(Locale.ROOT);
        return name.endsWith(".pdf") || "pdf".equalsIgnoreCase(file.getFileType());
    }
}
