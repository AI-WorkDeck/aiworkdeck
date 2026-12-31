// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.DocumentTextService;
import com.checkba.service.DocxPendingRevisionText;
import com.checkba.service.ai.PdfEditService;
import com.checkba.service.ai.context.FileContentExtractorService;
import com.checkba.storage.StorageServiceFactory;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;

/**
 * 「存入 vault」把项目里的文档转成 Markdown：
 * md/txt 等纯文本原样；docx 按段落样式出标题/列表/表格/粗斜体；PDF 走既有的
 * {@link PdfEditService#extractMarkdown}；其余格式（doc/xlsx/pptx…）退回既有纯文本抽取。
 */
@Service
public class VaultDocumentConverter {

    private final StorageServiceFactory storage;
    private final DocumentTextService documentText;
    private final PdfEditService pdf;

    public VaultDocumentConverter(StorageServiceFactory storage, DocumentTextService documentText, PdfEditService pdf) {
        this.storage = storage;
        this.documentText = documentText;
        this.pdf = pdf;
    }

    public String toMarkdown(ProjectFile file) throws Exception {
        // The AI reads the knowledge base: a copy there would hand it the file.
        if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) throw new IOException(com.checkba.service.ProjectFileAccessService.aiBlockedNotice());
        String name = file.getName() == null ? "" : file.getName().toLowerCase(Locale.ROOT);
        if (FileContentExtractorService.isPlainTextName(name)) return documentText.extractPlainText(file);
        if (name.endsWith(".docx")) {
            documentText.extractText(file); // 同一道恢复包/敏感件闸门：不允许时这里抛出
            Resource res = storage.getStorageService().load(file.getFilePath());
            try (InputStream in = res.getInputStream()) {
                return docxToMarkdown(in.readAllBytes());
            }
        }
        if (name.endsWith(".pdf")) {
            Resource res = storage.getStorageService().load(file.getFilePath());
            File f = null;
            try {
                f = res.getFile();
            } catch (IOException ignored) {
                // 非本地存储：退回纯文本
            }
            if (f != null) {
                PdfEditService.ExtractedText t = pdf.extractMarkdown(f.toPath());
                if (t != null && t.markdown() != null && !t.markdown().isBlank()) return t.markdown();
            }
        }
        return documentText.extractText(file);
    }

    /**
     * 首次引导（dev-board#2007）：本机任意文件夹里的文件（不是项目文件）→ Markdown，口径同 {@link #toMarkdown(ProjectFile)}。
     * 只读，不改原文件。
     */
    public String toMarkdown(java.nio.file.Path path) throws Exception {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (com.checkba.service.sensitive.SensitiveRecoveryKit.isRecoveryFile(name)) {
            throw new IOException(com.checkba.service.sensitive.SensitiveRecoveryKit.aiReadNotice());
        }
        if (FileContentExtractorService.isPlainTextName(name)) {
            return FileContentExtractorService.decodeText(java.nio.file.Files.readAllBytes(path));
        }
        if (name.endsWith(".docx")) return docxToMarkdown(java.nio.file.Files.readAllBytes(path));
        if (name.endsWith(".pdf")) {
            PdfEditService.ExtractedText t = pdf.extractMarkdown(path);
            if (t != null && t.markdown() != null && !t.markdown().isBlank()) return t.markdown();
            try (InputStream in = java.nio.file.Files.newInputStream(path)) {
                return documentText.parsePdf(in);
            }
        }
        try (InputStream in = java.nio.file.Files.newInputStream(path)) {
            return documentText.parse(in);
        }
    }

    /**
     * docx → Markdown。待处理修订先经 {@link DocxPendingRevisionText#render} 改写成标记、再按「接受修订后」取文
     * （否则「7 → 15」会被读成「715」），与 AI 读文档同一口径。
     * 抽取正文不需要内嵌字体（word/fonts/*.odttf），先在内存副本中置空，避免官方 Word 文档的稀疏 CJK 字体子集
     * 触发 POI 流式解压比阈值误报，同时保持全局 ZipSecureFile 炸弹防护不被放宽。
     */
    static String docxToMarkdown(byte[] docx) throws IOException {
        StringBuilder md = new StringBuilder();
        DocxPendingRevisionText.Marked marked = DocxPendingRevisionText.mark(docx);
        if (marked.notice() != null) md.append("> ").append(marked.notice()).append("\n\n");
        byte[] rendered = stripEmbeddedFontsForTextRead(marked.bytes());
        try (XWPFDocument doc = new XWPFDocument(new java.io.ByteArrayInputStream(rendered))) {
            for (IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph p) {
                    appendParagraph(md, p);
                } else if (el instanceof XWPFTable t) {
                    appendTable(md, t);
                }
            }
        }
        return DocxPendingRevisionText.stripMarkers(md.toString()).replaceAll("\n{3,}", "\n\n").trim() + "\n";
    }

    private static final int MAX_ZIP_ENTRY_BYTES = 64 * 1024 * 1024;
    private static final long MAX_ZIP_TOTAL_BYTES = 128L * 1024 * 1024;

    private static byte[] stripEmbeddedFontsForTextRead(byte[] bytes) {
        if (bytes == null || bytes.length < 4 || bytes[0] != 'P' || bytes[1] != 'K') return bytes;
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(bytes.length);
            boolean stripped = false;
            long totalBytes = 0;
            try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bytes));
                 java.util.zip.ZipOutputStream zout = new java.util.zip.ZipOutputStream(out)) {
                java.util.zip.ZipEntry entry;
                while ((entry = zin.getNextEntry()) != null) {
                    String name = entry.getName();
                    boolean isEmbeddedFont = !entry.isDirectory() && name != null
                            && name.toLowerCase(Locale.ROOT).startsWith("word/fonts/");
                    if (isEmbeddedFont) {
                        zout.putNextEntry(new java.util.zip.ZipEntry(name));
                        zout.closeEntry();
                        stripped = true;
                        continue;
                    }
                    byte[] data = zin.readNBytes(MAX_ZIP_ENTRY_BYTES + 1);
                    totalBytes += data.length;
                    if (data.length > MAX_ZIP_ENTRY_BYTES || totalBytes > MAX_ZIP_TOTAL_BYTES) return bytes;
                    zout.putNextEntry(new java.util.zip.ZipEntry(name));
                    zout.write(data);
                    zout.closeEntry();
                }
            }
            return stripped ? out.toByteArray() : bytes;
        } catch (Exception ignored) {
            return bytes;
        }
    }

    private static void appendParagraph(StringBuilder md, XWPFParagraph p) {
        String text = runs(p.getRuns()).trim();
        if (text.isEmpty()) {
            md.append('\n');
            return;
        }
        int level = headingLevel(p);
        if (level > 0) {
            md.append("#".repeat(level)).append(' ').append(escapeInline(plain(p.getRuns()).trim())).append("\n\n");
            return;
        }
        if (p.getNumID() != null) {
            int ilvl = p.getNumIlvl() == null ? 0 : p.getNumIlvl().intValue();
            String fmt = p.getNumFmt();
            String marker = fmt != null && !"bullet".equals(fmt) ? "1." : "-";
            md.append("  ".repeat(Math.max(0, ilvl))).append(marker).append(' ').append(text).append('\n');
            return;
        }
        md.append(escapeLineStart(text)).append("\n\n");
    }

    /** # 也转义：正文里的「 #词」在 Obsidian 里会变成标签。 */
    private static final String INLINE_SPECIALS = "\\`*_[]<>|#";

    /** 正文里会被当成 Markdown 语法的字符加反斜杠：文书里的 [[、*、_ 不能变成链接或强调。 */
    static String escapeInline(String t) {
        StringBuilder sb = new StringBuilder(t.length() + 8);
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (INLINE_SPECIALS.indexOf(c) >= 0) sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    /** 行首会变成标题/引用/列表的写法（# > - + 1.）前加反斜杠。 */
    static String escapeLineStart(String t) {
        // 整段是 --- / === 会变成分隔线或 setext 标题下划线
        if (t.matches("^ {0,3}(-{3,}|={3,})\\s*$")) return "\\" + t.trim();
        if (t.matches("(?s)^(#{1,6}\\s|>|[-+]\\s|\\d+[.)]\\s).*")) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)([.)])").matcher(t);
            if (m.find()) return m.group(1) + "\\" + t.substring(m.group(1).length());
            return "\\" + t;
        }
        return t;
    }

    private static String plain(List<XWPFRun> runs) {
        StringBuilder sb = new StringBuilder();
        for (XWPFRun r : runs) if (r.text() != null) sb.append(r.text());
        return sb.toString().replace("\t", " ");
    }

    /** 标题级别：Heading N / 标题 N 样式，或段落大纲级别。 */
    static int headingLevel(XWPFParagraph p) {
        String style = p.getStyle();
        String styleName = null;
        if (style != null && p.getDocument() != null && p.getDocument().getStyles() != null
                && p.getDocument().getStyles().getStyle(style) != null) {
            styleName = p.getDocument().getStyles().getStyle(style).getName();
        }
        for (String s : new String[]{styleName, style}) {
            if (s == null) continue;
            String l = s.toLowerCase(Locale.ROOT).replace(" ", "");
            if (l.equals("title")) return 1;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(heading|标题)([1-6])$").matcher(l);
            if (m.find()) return Integer.parseInt(m.group(2));
        }
        try {
            var ppr = p.getCTP().getPPr();
            if (ppr != null && ppr.getOutlineLvl() != null) {
                int lvl = ppr.getOutlineLvl().getVal().intValue();
                if (lvl >= 0 && lvl < 6) return lvl + 1;
            }
        } catch (Exception ignored) {
            // 大纲级别读不到就当正文
        }
        return 0;
    }

    /** 相邻同格式的 run 先合并再加粗斜体标记：Word 常把一段粗体拆成很多 run，逐个包会得到「**2026** **年**」。 */
    private static String runs(List<XWPFRun> runs) {
        StringBuilder sb = new StringBuilder();
        StringBuilder group = new StringBuilder();
        String groupMark = "";
        for (XWPFRun r : runs) {
            String t = r.text();
            if (t == null || t.isEmpty()) continue;
            String mark = r.isBold() && r.isItalic() ? "***" : r.isBold() ? "**" : r.isItalic() ? "*" : "";
            if (!mark.equals(groupMark)) {
                flush(sb, group, groupMark);
                groupMark = mark;
            }
            group.append(t);
        }
        flush(sb, group, groupMark);
        return sb.toString().replace("\t", " ");
    }

    private static void flush(StringBuilder sb, StringBuilder group, String mark) {
        String t = group.toString();
        group.setLength(0);
        String core = t.strip();
        if (mark.isEmpty() || core.isEmpty()) {
            sb.append(escapeInline(t));
            return;
        }
        int at = t.indexOf(core);
        sb.append(t, 0, at).append(mark).append(escapeInline(core)).append(mark).append(t.substring(at + core.length()));
    }

    private static void appendTable(StringBuilder md, XWPFTable t) {
        List<XWPFTableRow> rows = t.getRows();
        if (rows.isEmpty()) return;
        int cols = 0;
        for (XWPFTableRow r : rows) cols = Math.max(cols, r.getTableCells().size());
        if (cols == 0) return;
        md.append('\n');
        for (int i = 0; i < rows.size(); i++) {
            List<XWPFTableCell> cells = rows.get(i).getTableCells();
            md.append('|');
            for (int c = 0; c < cols; c++) {
                String text = c < cells.size() ? cells.get(c).getText() : "";
                md.append(' ').append(escapeInline(text).replaceAll("\\s*\\n\\s*", "<br>").trim()).append(" |");
            }
            md.append('\n');
            if (i == 0) md.append("|").append(" --- |".repeat(cols)).append('\n');
        }
        md.append('\n');
    }
}
