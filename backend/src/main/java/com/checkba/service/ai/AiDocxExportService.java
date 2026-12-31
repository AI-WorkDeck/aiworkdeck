// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.util.style.StyleProfile;
import com.vladsch.flexmark.docx.converter.DocxRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.data.MutableDataSet;
import org.docx4j.openpackaging.packages.WordprocessingMLPackage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;

/**
 * AI 导出 Word 文档服务：
 * - 接收 markdown 文本
 * - 在后端生成 docx
 * - 经 ProjectFileService 一次建好记录与磁盘文件，供前端和 WPS 使用
 */
@Service
@RequiredArgsConstructor
public class AiDocxExportService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiDocxExportService.class);

    private final ProjectFileService projectFileService;
    private final ProjectRagService projectRagService;
    private final StyleProfileResolver styleProfileResolver;

    /** dev-board#3049: the implicit label of files the AI makes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.aigc.AigcFileLabels aigcLabels;

    public void setAigcLabelsForTest(com.checkba.service.aigc.AigcFileLabels labels) { this.aigcLabels = labels; }

    /** write_docx 两条路径共用的 flexmark 配置：表格扩展（GFM 管道表）必须开。 */
    public static MutableDataSet markdownOptions() {
        MutableDataSet options = new MutableDataSet();
        options.set(Parser.EXTENSIONS, java.util.List.of(com.vladsch.flexmark.ext.tables.TablesExtension.create()));
        return options;
    }

    /**
     * Markdown 分页符：独占一行的 {@code <!-- pagebreak -->}（不分大小写）。flexmark 的 docx 渲染器
     * 不认分页，所以渲染前把它换成一段哨兵文字，渲染后由 {@link #applyPageBreaks} 换成真分页
     *（generate_documents_batch 合并模式靠它把每条记录各放一页，dev-board#1889）。
     */
    public static final String PAGE_BREAK_MARKER = "<!-- pagebreak -->";
    public static final String NOTICE_BLOCK_START = "<!-- awd-notice:start -->";
    public static final String NOTICE_BLOCK_END = "<!-- awd-notice:end -->";
    private static final java.util.regex.Pattern PAGE_BREAK_LINE =
            java.util.regex.Pattern.compile("(?im)^[ \\t]*<!--\\s*pagebreak\\s*-->[ \\t]*$");
    private static final String PAGE_BREAK_SENTINEL = "\uE000AWDPAGEBREAK\uE000";
    private static final String NOTICE_SENTINEL = "\uE001AWDNOTICE\uE001";

    /** 渲染前：元数据提示块标记 → 逐段哨兵前缀（线性 indexOf 扫描，避免正则回溯）。 */
    public static String markNoticeBlocks(String markdown) {
        if (markdown == null || !markdown.contains(NOTICE_BLOCK_START)) return markdown;
        StringBuilder sb = new StringBuilder(markdown.length() + 32);
        int pos = 0;
        while (pos < markdown.length()) {
            int start = markdown.indexOf(NOTICE_BLOCK_START, pos);
            if (start < 0) {
                sb.append(markdown, pos, markdown.length());
                break;
            }
            int contentStart = start + NOTICE_BLOCK_START.length();
            int end = markdown.indexOf(NOTICE_BLOCK_END, contentStart);
            if (end < 0) {
                sb.append(markdown, pos, markdown.length());
                break;
            }
            sb.append(markdown, pos, start);
            String inner = markdown.substring(contentStart, end);
            StringBuilder current = new StringBuilder();
            boolean first = true;
            for (String rawLine : inner.split("\n", -1)) {
                String trimmed = rawLine.replace("\r", "").strip();
                if (trimmed.isEmpty()) {
                    if (current.length() > 0) {
                        if (!first) sb.append("\n\n");
                        first = false;
                        sb.append(NOTICE_SENTINEL).append(current);
                        current.setLength(0);
                    }
                } else {
                    if (current.length() > 0) current.append('\n');
                    current.append(trimmed);
                }
            }
            if (current.length() > 0) {
                if (!first) sb.append("\n\n");
                sb.append(NOTICE_SENTINEL).append(current);
            }
            pos = end + NOTICE_BLOCK_END.length();
        }
        return sb.toString();
    }

    /**
     * 渲染后：把带哨兵前缀的提示段落排版为柔和的浅底元数据块（9.5pt 灰字 #6B7280、
     * 浅灰绿底 #F4F7F5、左侧色条 #8FA89B、取消首行缩进），相邻提示段合并为一个整体块。
     */
    public static int applyNoticeBlocks(WordprocessingMLPackage pkg) {
        java.util.List<Object> body = pkg.getMainDocumentPart().getContent();
        org.docx4j.wml.ObjectFactory f = new org.docx4j.wml.ObjectFactory();
        java.util.List<Integer> noticeIndices = new java.util.ArrayList<>();
        for (int i = 0; i < body.size(); i++) {
            if (org.docx4j.XmlUtils.unwrap(body.get(i)) instanceof org.docx4j.wml.P p
                    && plainText(p).startsWith(NOTICE_SENTINEL)) {
                noticeIndices.add(i);
            }
        }
        if (noticeIndices.isEmpty()) return 0;
        java.util.Set<Integer> noticeSet = new java.util.HashSet<>(noticeIndices);
        for (int idx : noticeIndices) {
            org.docx4j.wml.P p = (org.docx4j.wml.P) org.docx4j.XmlUtils.unwrap(body.get(idx));
            stripLeadingSentinel(p, NOTICE_SENTINEL);
            boolean firstInGroup = !noticeSet.contains(idx - 1);
            boolean lastInGroup = !noticeSet.contains(idx + 1);

            org.docx4j.wml.PPr pPr = p.getPPr() != null ? p.getPPr() : f.createPPr();
            p.setPPr(pPr);

            // 清除正文默认首行缩进（须同时清 firstLine 与 firstLineChars，否则 house-default 的 w:firstLineChars="200" 仍会缩进两字），
            // 并显式左对齐，避免多文件名「依据文件：…」在 justify 模式下被拉散
            org.docx4j.wml.PPrBase.Ind ind = f.createPPrBaseInd();
            ind.setLeft(java.math.BigInteger.valueOf(180));
            ind.setRight(java.math.BigInteger.valueOf(180));
            ind.setFirstLine(java.math.BigInteger.ZERO);
            ind.setFirstLineChars(java.math.BigInteger.ZERO);
            pPr.setInd(ind);

            org.docx4j.wml.Jc jc = f.createJc();
            jc.setVal(org.docx4j.wml.JcEnumeration.LEFT);
            pPr.setJc(jc);

            // 紧凑段距与 1.2 倍行距；块前 6pt、块后 10pt、块内 2pt
            org.docx4j.wml.PPrBase.Spacing spacing = f.createPPrBaseSpacing();
            spacing.setBefore(java.math.BigInteger.valueOf(firstInGroup ? 100 : 40));
            spacing.setAfter(java.math.BigInteger.valueOf(lastInGroup ? 200 : 40));
            spacing.setLine(java.math.BigInteger.valueOf(288));
            spacing.setLineRule(org.docx4j.wml.STLineSpacingRule.AUTO);
            pPr.setSpacing(spacing);

            // 浅灰绿底色（匹配 AWD 静谧底色）
            org.docx4j.wml.CTShd shd = f.createCTShd();
            shd.setVal(org.docx4j.wml.STShd.CLEAR);
            shd.setColor("auto");
            shd.setFill("F4F7F5");
            pPr.setShd(shd);

            // 左侧柔和色条 + 上下极浅内距（相邻同边框段在 Word/LibreOffice 自动合并为连续卡片）
            org.docx4j.wml.PPrBase.PBdr bdr = f.createPPrBasePBdr();
            org.docx4j.wml.CTBorder left = f.createCTBorder();
            left.setVal(org.docx4j.wml.STBorder.SINGLE);
            left.setSz(java.math.BigInteger.valueOf(18));
            left.setSpace(java.math.BigInteger.valueOf(8));
            left.setColor("8FA89B");
            bdr.setLeft(left);
            org.docx4j.wml.CTBorder pad = f.createCTBorder();
            pad.setVal(org.docx4j.wml.STBorder.SINGLE);
            pad.setSz(java.math.BigInteger.valueOf(4));
            pad.setSpace(java.math.BigInteger.valueOf(4));
            pad.setColor("F4F7F5");
            bdr.setTop(pad);
            bdr.setBottom(pad);
            pPr.setPBdr(bdr);

            // 小字号 9.5pt（19 half-points）+ 柔和灰字 #6B7280
            for (Object o : p.getContent()) {
                if (org.docx4j.XmlUtils.unwrap(o) instanceof org.docx4j.wml.R r) {
                    org.docx4j.wml.RPr rPr = r.getRPr() != null ? r.getRPr() : f.createRPr();
                    r.setRPr(rPr);
                    org.docx4j.wml.HpsMeasure sz = f.createHpsMeasure();
                    sz.setVal(java.math.BigInteger.valueOf(19));
                    rPr.setSz(sz);
                    org.docx4j.wml.HpsMeasure szCs = f.createHpsMeasure();
                    szCs.setVal(java.math.BigInteger.valueOf(19));
                    rPr.setSzCs(szCs);
                    org.docx4j.wml.Color color = f.createColor();
                    color.setVal("6B7280");
                    rPr.setColor(color);
                }
            }
        }
        return noticeIndices.size();
    }

    private static void stripLeadingSentinel(org.docx4j.wml.P p, String sentinel) {
        int remaining = sentinel.length();
        for (Object o : p.getContent()) {
            if (remaining <= 0) break;
            if (org.docx4j.XmlUtils.unwrap(o) instanceof org.docx4j.wml.R r) {
                for (Object c : r.getContent()) {
                    if (remaining <= 0) break;
                    if (org.docx4j.XmlUtils.unwrap(c) instanceof org.docx4j.wml.Text t && t.getValue() != null) {
                        String val = t.getValue();
                        if (val.length() <= remaining) {
                            remaining -= val.length();
                            t.setValue("");
                        } else {
                            t.setValue(val.substring(remaining));
                            remaining = 0;
                        }
                    }
                }
            }
        }
    }

    /** 渲染前：分页标记行 → 独立成段的哨兵。没有标记时原样返回。 */
    public static String markPageBreaks(String markdown) {
        if (markdown == null || !markdown.contains("<!--")) return markdown;
        return PAGE_BREAK_LINE.matcher(markdown).replaceAll("\n\n" + PAGE_BREAK_SENTINEL + "\n\n");
    }

    /**
     * 渲染后：哨兵段删掉，下一段设「段前分页」；下一项不是段落（表格）或已到末尾时，
     * 哨兵段原地换成一个分页符。返回插入的分页数。
     */
    public static int applyPageBreaks(WordprocessingMLPackage pkg) {
        java.util.List<Object> body = pkg.getMainDocumentPart().getContent();
        org.docx4j.wml.ObjectFactory f = new org.docx4j.wml.ObjectFactory();
        int breaks = 0;
        for (int i = 0; i < body.size(); i++) {
            if (!(org.docx4j.XmlUtils.unwrap(body.get(i)) instanceof org.docx4j.wml.P p)
                    || !PAGE_BREAK_SENTINEL.equals(plainText(p).trim())) continue;
            // flexmark 把标题书签（bookmarkStart/End）放在标题段之前的 body 层，跳过它们找下一段
            int j = i + 1;
            while (j < body.size() && org.docx4j.XmlUtils.unwrap(body.get(j)) instanceof org.docx4j.wml.CTMarkupRange) j++;
            Object next = j < body.size() ? org.docx4j.XmlUtils.unwrap(body.get(j)) : null;
            if (next instanceof org.docx4j.wml.P np && !PAGE_BREAK_SENTINEL.equals(plainText(np).trim())) {
                if (np.getPPr() == null) np.setPPr(f.createPPr());
                np.getPPr().setPageBreakBefore(new org.docx4j.wml.BooleanDefaultTrue());
                body.remove(i--);
            } else {
                p.getContent().clear();
                org.docx4j.wml.R r = f.createR();
                org.docx4j.wml.Br br = f.createBr();
                br.setType(org.docx4j.wml.STBrType.PAGE);
                r.getContent().add(br);
                p.getContent().add(r);
            }
            breaks++;
        }
        return breaks;
    }

    private static String plainText(org.docx4j.wml.P p) {
        StringBuilder sb = new StringBuilder();
        for (Object o : p.getContent()) {
            if (org.docx4j.XmlUtils.unwrap(o) instanceof org.docx4j.wml.R r) {
                for (Object c : r.getContent()) {
                    if (org.docx4j.XmlUtils.unwrap(c) instanceof org.docx4j.wml.Text t) sb.append(t.getValue());
                }
            }
        }
        return sb.toString();
    }

    /**
     * 剔除 XML 1.0 不允许的字符（dev-board#1016/#1018）：C0 控制字符（保留 \t \n \r）、
     * 孤立代理项、U+FFFE / U+FFFF。
     *
     * <p>PDF 文字层里常夹着这类字符（字体私有编码的残留），docx4j 不替你挡，原样写进
     * word/document.xml——产出的 docx 编辑器打不开、预览也渲染不出，表现为「一直卡在加载」。
     * 干净文本原样返回同一实例（常态零分配）。
     */
    public static String stripXmlInvalidChars(String text) {
        if (text == null || text.isEmpty()) return text;
        int n = text.length();
        int i = 0;
        while (i < n && isXmlCharAt(text, i)) i += Character.charCount(text.codePointAt(i));
        if (i >= n) return text;
        StringBuilder sb = new StringBuilder(n);
        sb.append(text, 0, i);
        while (i < n) {
            int cp = text.codePointAt(i);
            int len = Character.charCount(cp);
            if (isXmlCharAt(text, i)) sb.appendCodePoint(cp);
            i += len;
        }
        return sb.toString();
    }

    private static boolean isXmlCharAt(String s, int i) {
        char c = s.charAt(i);
        if (Character.isHighSurrogate(c)) {
            return i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
        }
        if (Character.isLowSurrogate(c)) return false;   // 孤立低代理
        return c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xFFFD);
    }

    /** 转换来的文字（PDF 转 Word、扫描件识别）：内容不是 AI 写的，不带 AIGC 标识。AI 写的走带 profile 的那个。 */
    @Transactional
    public ProjectFile exportMarkdownToDocx(Long projectId,
                                            Long parentId,
                                            Long userId,
                                            String fileName,
                                            String markdownContent) {
        return export(projectId, parentId, userId, fileName, markdownContent, null, bytes -> bytes);
    }

    /**
     * 把对话里的一条回答存成 Word。{@code conversationId} 只在这次对话全部由平台通道回答时传，
     * 文件才带 AIGC 标识；null = 不带（可能是用户自己的钥匙写的）。
     */
    @Transactional
    public ProjectFile exportAnswerToDocx(Long projectId, Long parentId, Long userId, String fileName,
                                          String markdownContent, String conversationId) {
        return export(projectId, parentId, userId, fileName, markdownContent, null,
                bytes -> aigcLabels == null || conversationId == null ? bytes
                        : aigcLabels.stamp(bytes, "docx", "export-answer", userId, conversationId));
    }

    /**
     * 同上，另按可见标识的规矩处理（dev-board#3062）；只有要考虑可见标识时才走这里。
     *
     * @param record  隐藏标识可以写：整个对话都由平台生成
     * @param visible 文首加「AI生成内容」；false = 用户申请过不加
     */
    @Transactional
    public ProjectFile exportAnswerToDocx(Long projectId, Long parentId, Long userId, String fileName,
                                          String markdownContent, String conversationId, boolean record, boolean visible) {
        return export(projectId, parentId, userId, fileName, markdownContent, null,
                bytes -> aigcLabels == null ? bytes : aigcLabels.exportAnswer(bytes, userId, conversationId, record, visible));
    }

    /**
     * AI 写的内容，国内版带 AIGC 标识（dev-board#3049）。
     *
     * @param profile 样式画像；null 时按 {@link StyleProfileResolver} 的顺序解析
     *                （项目 _模板/画像.json → SystemSetting → house-default）
     */
    @Transactional
    public ProjectFile exportMarkdownToDocx(Long projectId,
                                            Long parentId,
                                            Long userId,
                                            String fileName,
                                            String markdownContent,
                                            StyleProfile profile) {
        return export(projectId, parentId, userId, fileName, markdownContent, profile, this::labelled);
    }

    private byte[] labelled(byte[] docx) {
        return aigcLabels == null ? docx : aigcLabels.stamp(docx, "docx", "write-docx");
    }

    private ProjectFile export(Long projectId, Long parentId, Long userId, String fileName, String markdownContent,
                               StyleProfile profile, java.util.function.UnaryOperator<byte[]> label) {
        if (projectId == null) {
            throw new IllegalArgumentException("项目 ID 不能为空");
        }
        if (!StringUtils.hasText(fileName)) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        if (!StringUtils.hasText(markdownContent)) {
            markdownContent = "";
        }
        // 落盘前剔除 XML 非法字符：一个 U+0002 就能让整份 docx 打不开（dev-board#1018）
        markdownContent = stripXmlInvalidChars(markdownContent);

        // 生成 WPS 文件 ID，供在线编辑与回调使用
        String wpsFileId = "project_" + projectId + "_ai_" + System.currentTimeMillis();

        byte[] bytes;
        try {
            bytes = label.apply(renderDocx(projectId, markdownContent, profile).toByteArray());
        } catch (Exception e) {
            log.error("AI 导出 Word 生成失败", e);
            throw new RuntimeException("生成 Word 文件失败: " + e.getMessage(), e);
        }

        // 先有完整字节再建行：空间按实际大小检查，建不成就什么都不留。
        // 同名时自动编号而非报错：AI 导出/OCR 转换是后端内部落盘调用点，不应该因为
        // 用户已有一份同名文档就整个失败。
        ProjectFile file = projectFileService.createFileWithContent(projectId, parentId, fileName, "docx", userId,
                ProjectFileService.ConflictPolicy.RENAME, bytes, null, wpsFileId);
        log.info("AI 导出 Word 成功: projectId={}, fileId={}, path={}", projectId, file.getId(), LogSafe.chars(file.getFilePath()));

        // 刷新项目知识库（增量）
        try {
            projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), file.getFilePath());
        } catch (Exception ragEx) {
            log.warn("刷新项目知识库失败: projectId={}, fileId={}", projectId, file.getId(), ragEx);
        }
        return file;
    }

    /**
     * 先生成完整的 docx 字节，再一次建好文件行（带元数据）与磁盘文件（dev-board#2509 交办结果）：
     * 项目文件夹里不出现空白模板那一刻，文件夹监听看到的只会是完整的文件。其他调用方照旧用 {@link #exportMarkdownToDocx}。
     *
     * @param askedBy        交办的用户；{@code conversationId} 是这次运行的对话。这里不在工具调用里，
     *                       AIGC 编号要靠它们对回那次生成（dev-board#3049）
     */
    public ProjectFile exportMarkdownToDocxComplete(Long projectId, Long parentId, Long userId, String fileName,
                                                    String markdownContent, String metaJson, Long askedBy, String conversationId) {
        if (projectId == null) throw new IllegalArgumentException("项目 ID 不能为空");
        if (!StringUtils.hasText(fileName)) throw new IllegalArgumentException("文件名不能为空");
        String markdown = stripXmlInvalidChars(markdownContent == null ? "" : markdownContent);
        byte[] bytes;
        try {
            bytes = renderDocx(projectId, markdown, null).toByteArray();
            if (aigcLabels != null) bytes = aigcLabels.stamp(bytes, "docx", "assignment", askedBy, conversationId);
        } catch (Exception e) {
            throw new RuntimeException("生成 Word 文件失败: " + e.getMessage(), e);
        }
        ProjectFile file = projectFileService.createFileWithContent(projectId, parentId, fileName, "docx", userId,
                ProjectFileService.ConflictPolicy.RENAME, bytes, metaJson);
        try {
            projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), file.getFilePath());
        } catch (Exception ragEx) {
            log.warn("刷新项目知识库失败: projectId={}, fileId={}", projectId, file.getId(), ragEx);
        }
        return file;
    }

    /**
     * 用新的 Markdown 整篇重写一份已有的 docx（write_docx 同轮重写/分段追加本轮自己生成的那份，tasks-10 t03/t04）。
     * 不新建行、不改名：字节经 {@link ProjectFileService#overwriteBinaryContent} 落盘并进版本记录，再增量刷新知识库。
     */
    public ProjectFile overwriteMarkdownDocx(Long projectId, Long fileId, Long userId,
                                             String markdownContent, StyleProfile profile) {
        return overwrite(projectId, fileId, userId, markdownContent, profile,
                (old, next) -> aigcLabels.rewrite(old, next, "docx", "write-docx"));
    }

    /** 交办结果覆盖自己没写完的那份；后两个参数同 {@link #exportMarkdownToDocxComplete}。 */
    public ProjectFile overwriteMarkdownDocx(Long projectId, Long fileId, Long userId, String markdownContent,
                                             Long askedBy, String conversationId) {
        return overwrite(projectId, fileId, userId, markdownContent, null,
                (old, next) -> aigcLabels.rewrite(old, next, "docx", "assignment", askedBy, conversationId));
    }

    private ProjectFile overwrite(Long projectId, Long fileId, Long userId, String markdownContent, StyleProfile profile,
                                  java.util.function.BinaryOperator<byte[]> label) {
        String markdown = stripXmlInvalidChars(markdownContent == null ? "" : markdownContent);
        byte[] bytes;
        try {
            bytes = renderDocx(projectId, markdown, profile).toByteArray();
            if (aigcLabels != null) bytes = label.apply(bytesOrNull(fileId), bytes);
        } catch (Exception e) {
            throw new RuntimeException("生成 Word 文件失败: " + e.getMessage(), e);
        }
        ProjectFile file = projectFileService.overwriteBinaryContent(projectId, fileId, bytes, userId);
        try {
            projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), file.getFilePath());
        } catch (Exception ragEx) {
            log.warn("刷新项目知识库失败: projectId={}, fileId={}", projectId, file.getId(), ragEx);
        }
        return file;
    }

    private byte[] bytesOrNull(Long fileId) {
        try {
            return projectFileService.getFileBytes(fileId);
        } catch (Exception e) {
            return null;
        }
    }

    /** 供单测与导出路径共用：把 Markdown 渲染为应用过样式画像、分页符与元数据提示块的 OOXML 字节。 */
    public static ByteArrayOutputStream renderMarkdownWithProfile(String markdownContent, StyleProfile profile)
            throws Exception {
        // flexmark 配置：表格扩展必须开，否则 markdown 表格会退化成竖线文本，
        // 画像里的表格格式（边框/列宽/表头）根本没有落点
        MutableDataSet options = markdownOptions();
        Parser parser = Parser.builder(options).build();
        DocxRenderer renderer = DocxRenderer.builder(options).build();

        String prepared = markNoticeBlocks(markPageBreaks(markdownContent));
        Document mdDocument = parser.parse(prepared);
        DocxImagePolicy.apply(mdDocument);

        // 渲染为 docx 到内存中的 WordprocessingMLPackage
        WordprocessingMLPackage wordMLPackage = WordprocessingMLPackage.createPackage();
        // 添加缺失的样式（BodyText, Quotations），避免 docx4j PropertyResolver 报错
        com.checkba.util.DocxStyleHelper.addMissingStyles(wordMLPackage);
        renderer.render(mdDocument, wordMLPackage);
        // 样式画像：缺省 = 项目画像 / 系统默认 / house-default（律所标准格式）
        com.checkba.util.DocxStyleHelper.applyProfile(wordMLPackage, profile);
        applyPageBreaks(wordMLPackage);
        applyNoticeBlocks(wordMLPackage);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        wordMLPackage.save(bos);
        return bos;
    }

    private ByteArrayOutputStream renderDocx(Long projectId, String markdownContent, StyleProfile profile)
            throws Exception {
        StyleProfile effective = profile != null ? profile : styleProfileResolver.resolve(projectId, null);
        return renderMarkdownWithProfile(markdownContent, effective);
    }
}
