// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.service.insight.CaseFileCrossCheck;
import com.checkba.service.insight.CaseFileCrossCheck.Conflict;
import com.checkba.service.insight.CaseFileCrossCheck.Source;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 对照卷宗核对（dev-board#1891）：把当前文书与本项目里的证据材料逐份读出（图片/扫描件走既有 OCR，
 * 经 {@link ProjectFileTextExtractor} 的落库缓存，同一份材料再核一次不再识别、不再计费），
 * 交给 {@link CaseFileCrossCheck} 做确定性比对，把冲突连同两边原文、文件名与位置交给模型。
 *
 * <p>只读：不改文档。冲突的处理由模型按回执里的说明走既有修订原语，<b>每一处都以修订形式提出</b>，
 * 由律师在修订面板逐条接受或拒绝；本工具与模型都不替律师接受修订。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class CaseFileCrossCheckTools implements AgentToolComponent {

    /** 一次最多读这么多份材料：卷宗再大，也不能把一轮对话拖成几十分钟的 OCR。 */
    static final int MAX_FILES = 40;
    /** 单份材料最多比这么多字符（与勾稽核查同口径）。 */
    static final int MAX_CHARS = 200_000;
    static final int MAX_CONFLICTS = 30;

    static final Set<String> READABLE = Set.of("docx", "doc", "pdf", "txt", "md", "rtf", "odt", "wps",
            "jpg", "jpeg", "png", "bmp", "webp", "tif", "tiff", "gif");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProjectFileRepository projectFileRepository;
    private final ProjectFileTextExtractor textExtractor;
    private final ProjectMemberService projectMemberService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    @ToolMeta(displayName = "对照卷宗核对", category = "document")
    @Tool("【核对·对照卷宗必用】把当前文书与本项目卷宗里的其他材料逐份比对，找出日期、金额、名称、信用代码、账号不一致之处。"
            + "文书可以是起诉状、答辩状、代理词、合同等；金额含大写。"
            + "图片与扫描件按用户的扫描件识别设置做文字识别（识别结果有缓存，重复核对不重复识别）；未识别的材料见回执 ocrConsentNote，如实转告用户。"
            + "确定性比对、不调模型：只有同一件事（共享同一笔金额/同一主体/同一账号等，且都在说转账或签订等同类事件）"
            + "里同类要素对不上才报，返回每处冲突的两边原文、证据文件名与位置。\n"
            + "何时用：用户说「对照卷宗核对」「和证据核对一下」「核对起诉状与证据」等时调用一次；不要自己逐份读材料来比。\n"
            + "回执里没有的冲突不要自己补；能否修改由律师决定，修改一律以修订提出。")
    public String casefile_crosscheck(
            @P(value = "要核对的文书文件 ID；不传即当前打开的文档", required = false) Long docFileId
    ) {
        Long projectId = ProjectContextHolder.getProjectIdAsLong();
        Long userId = ProjectContextHolder.getUserId();
        if (projectId == null || userId == null) {
            return "Error: 缺少项目或用户上下文，无法对照卷宗核对";
        }
        if (!projectMemberService.hasReadPermission(projectId, userId)) {
            return "Error: 无权访问该项目";
        }
        Long targetId = docFileId;
        if (targetId == null) {
            ToolContext ctx = ToolContextHolder.get();
            targetId = ctx == null ? null : ctx.activeFileId();
        }
        if (targetId == null) {
            return "Error: 不知道要核对哪份文书——请传 docFileId（系统提醒里的 id=），或先打开这份文书";
        }
        final Long docId = targetId;
        List<ProjectFile> files = projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId);
        ProjectFile doc = files.stream().filter(f -> docId.equals(f.getId())).findFirst().orElse(null);
        if (doc == null || Boolean.TRUE.equals(doc.getIsFolder())) {
            return "Error: 本项目里没有 fileId=" + docId + " 的文件";
        }
        String kept = ToolFileGuard.rejectIfAiBlocked(doc, fileAccess);
        if (kept != null) return kept;
        log.info("Tool: casefile_crosscheck projectId={} docFileId={}", projectId, docId);

        String docText;
        try {
            docText = read(doc, userId);
        } catch (Exception e) {
            return "Error: 读不出文书「" + doc.getName() + "」的文字：" + e.getMessage();
        }
        if (docText.isBlank()) {
            return "Error: 文书「" + doc.getName() + "」没有可读的文字";
        }

        List<Source> sources = new ArrayList<>();
        List<String> checked = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        String ocrConsentNote = null;
        int considered = 0;
        for (ProjectFile f : files) {
            if (f.getId() == null || f.getId().equals(docId) || Boolean.TRUE.equals(f.getIsFolder())) continue;
            if (!READABLE.contains(ext(f.getName()))) continue;
            String keptSource = ToolFileGuard.rejectIfAiBlocked(f, fileAccess);
            if (keptSource != null) {
                skipped.add(Map.of("file", ToolFileGuard.listedName(f), "reason", keptSource));
                continue;
            }
            if (++considered > MAX_FILES) {
                skipped.add(Map.of("file", f.getName(), "reason", "超过单次核对上限 " + MAX_FILES + " 份"));
                continue;
            }
            if (f.getFileSize() != null && f.getFileSize() > ProjectFileTextExtractor.MAX_BYTES) {
                skipped.add(Map.of("file", f.getName(), "reason", "文件超过 50MB"));
                continue;
            }
            try {
                String text = read(f, userId);
                if (text.isBlank()) {
                    skipped.add(Map.of("file", f.getName(), "reason", "没有可读的文字"));
                    continue;
                }
                sources.add(new Source(f.getId(), f.getName(), CaseFileCrossCheck.evidenceSegments(text)));
                checked.add(f.getName());
            } catch (ProjectFileTextExtractor.OcrConsentRequiredException e) {
                // 一次核对可能有几十份图片：每份只记短原因，完整说明在回执里只放一次（dev-board#1901）
                skipped.add(Map.of("file", f.getName(), "reason", "图片或扫描件，按用户的扫描件识别设置未做云端识别"));
                if (ocrConsentNote == null) ocrConsentNote = e.getMessage();
            } catch (Exception e) {
                skipped.add(Map.of("file", f.getName(), "reason", String.valueOf(e.getMessage())));
            }
        }

        List<Conflict> conflicts = CaseFileCrossCheck.compare(CaseFileCrossCheck.documentSegments(docText), sources);
        return render(doc, checked, skipped, ocrConsentNote, conflicts);
    }

    /** 平台档 OCR 按用户计费，显式带上用户身份（PlatformAiUserScope 不跟随线程）。 */
    private String read(ProjectFile f, Long userId) throws java.io.IOException {
        String text;
        try {
            text = PlatformAiUserScope.call(userId, () -> {
                try {
                    return textExtractor.extractText(f);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        if (text == null) return "";
        return text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) : text;
    }

    static String render(ProjectFile doc, List<String> checked, List<Map<String, Object>> skipped,
                         String ocrConsentNote, List<Conflict> conflicts) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("document", Map.of("fileId", doc.getId(), "name", doc.getName()));
        out.put("checkedFiles", checked);
        if (!skipped.isEmpty()) out.put("skippedFiles", skipped);
        if (ocrConsentNote != null) out.put("ocrConsentNote", ocrConsentNote);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Conflict c : conflicts) {
            if (items.size() >= MAX_CONFLICTS) {
                out.put("conflictsTruncated", true);
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", items.size() + 1);
            m.put("kind", CaseFileCrossCheck.kindName(c.kind()));
            m.put("document", Map.of("value", c.docRaw(), "quote", c.docQuote(), "locator", c.docLocator()));
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("file", c.evidenceFile());
            ev.put("fileId", c.evidenceFileId());
            ev.put("value", c.evidenceRaw());
            ev.put("quote", c.evidenceQuote());
            ev.put("locator", c.evidenceLocator());
            m.put("evidence", ev);
            m.put("matchedOn", c.anchors());
            if (c.suggestedText() != null) {
                m.put("suggestedRevision", Map.of("find", c.docRaw(), "replace", c.suggestedText()));
            }
            items.add(m);
        }
        out.put("conflicts", items);
        out.put("instructions", conflicts.isEmpty()
                ? "未发现可确定的冲突。这只说明五类要素在可关联的地方没有对不上，不等于文书全部正确；"
                        + "skippedFiles 里的材料未参与核对，如实告诉用户。"
                : "逐条向用户列出：两边原文（document.quote 与 evidence.quote）、证据文件名与位置，可按重要性排序并解释，"
                        + "但不得增删冲突、不得改写引文。哪一边是对的由律师判断（也可能是证据本身有误或识别有误）。"
                        + "用户要求改文书时：每处冲突以修订提出——doc_find_text(keyword=suggestedRevision.find)，"
                        + "按 document.quote 挑出上下文相符的那一处 anchorId，再 doc_replace_at_anchor(anchorId, suggestedRevision.replace)；"
                        + "没有 suggestedRevision 的（如大写金额）请用户给出改法。修订留给律师在修订面板逐条接受或拒绝，"
                        + "不要替用户接受修订；当前不是 Word 编辑器会话时只列冲突、不改文档。");
        try {
            return JSON.writeValueAsString(out);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String ext(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }
}
