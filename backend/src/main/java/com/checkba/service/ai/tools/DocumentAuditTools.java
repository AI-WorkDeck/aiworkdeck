// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.review.ContractStructureAudit;
import com.checkba.service.ai.review.ContractStructureAudit.Paragraph;
import com.checkba.service.ai.review.ContractStructureAudit.Revision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * 合同审查的「机械核对」工具（dev-board#375）：把全文从编辑器分页拉完，交给
 * {@link ContractStructureAudit} 做确定性检查，报告回给模型。
 *
 * <p>为什么要有它：模型分页读正文（每页 15000 字符）时数编号、核算式、找悬空引用靠肉眼，
 * 弱模型必漏、强模型也要烧步数。Claude Code 审同一份合约时是临时写脚本做这些事的，
 * 工作台里模型没有脚本可写，就把脚本做成工具。
 *
 * <p>只读：不改文档、不建检查点。走 LOWA worker 的 get_document_text / list_revisions 两个既有
 * action，不新增 worker 契约。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class DocumentAuditTools implements AgentToolComponent {

    /** 分页读取每页段落数（worker 上限 500）与最多页数（500 × 60 = 3 万段，远超任何合同）。 */
    static final int PAGE_SIZE = 500;
    static final int MAX_PAGES = 60;
    static final int REVISION_LIMIT = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final EditorBridgeService editorBridgeService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileService projectFileService;

    @ToolMeta(displayName = "结构审计", category = "document")
    @Tool("【看·审查合同必用】对当前打开的文档做一次机械核对，返回事实报告。\n"
            + "核对项：繁简字形与混入段落、各套条款编号是否连续、「第X条」「附表X」引用是否存在、空白与待定处、金额/股数台账与「股数×每股价=总价」算术、多币种并存、前一轮修订汇总与大段删除。\n"
            + "何时用：审查合同时在通读之后、动手修改之前调用一次，把报告里每一项核成结论或排除。只报事实不下法律结论；自己会把全文读完，不必先 doc_get_document_text。")
    public String doc_audit_structure() {
        log.info("Tool: doc_audit_structure called");
        ParagraphRead read = readParagraphs(editorBridgeService::executeEditorCommand, MAX_PAGES);
        if (read.error() != null) {
            return "Error: " + read.error();
        }
        List<Paragraph> paragraphs = read.paragraphs();

        List<Revision> revisions = new ArrayList<>();
        String revisionNote = null;
        String uncertain = "";
        try {
            String raw = editorBridgeService.executeEditorCommand("list_revisions", Map.of("limit", REVISION_LIMIT));
            uncertain = TrackedChangeNotes.recordedLines(read.sourceFileId(), raw, projectFileService);
            JsonNode node = parse(raw);
            if (node == null || node.hasNonNull("error") || !node.path("revisions").isArray()) {
                revisionNote = "（修订清单读取失败，已跳过：" + head(raw) + "）";
            } else if (!TrackedChangeNotes.sameFile(read.sourceFileId(), TrackedChangeNotes.fileId(node))) {
                revisionNote = "（" + TrackedChangeNotes.switched() + "）";   // these are another document's changes
            } else {
                for (JsonNode rv : node.get("revisions")) {
                    revisions.add(new Revision(rv.path("type").asText(""), rv.path("author").asText(""),
                            rv.path("text").asText(""), rv.path("paragraph").asText("")));
                }
            }
        } catch (Exception e) {
            log.warn("doc_audit_structure: list_revisions failed: {}", LogSafe.why(e));
            revisionNote = "（修订清单读取失败，已跳过：" + e.getMessage() + "）";
        }

        return uncertain + ContractStructureAudit.run(paragraphs, revisions, revisionNote).render();
    }

    /**
     * 分页读全文的结果：error 非空表示读取失败（文案可直接接在「Error: 」后）；complete=false 表示到页数上限还没读完。
     * sourceFileId 是编辑器报的来源文件；各页不是同一份时为 {@link #MIXED}，和哪份都对不上。
     */
    public record ParagraphRead(List<Paragraph> paragraphs, String error, boolean complete, String sourceFileId) {

        static final String MIXED = "mixed";

        /** 日志用：读不成的类别与长度。error 里可能带着正文开头或编辑器原话，不许直接写日志。 */
        public String logReason() {
            if (error == null) return "too long";
            String kind = error.startsWith(UNPARSEABLE) ? "unparseable reply" : NO_PARAGRAPHS.equals(error) ? "no paragraphs" : "editor error";
            return kind + " " + LogSafe.chars(error);
        }
    }

    private static final String UNPARSEABLE = "编辑器返回了无法解析的内容：";
    private static final String NO_PARAGRAPHS = "编辑器没有返回段落列表（当前文档可能不是 Word 文档，或没有打开文档）";

    /**
     * 用既有 worker action {@code get_document_text} 分页读完全文（含原生编号元数据）。
     * 收尾核对（{@link com.checkba.service.ai.PostWriteCheck}）与本工具共用这一份读取，口径一致。
     */
    public static ParagraphRead readParagraphs(BiFunction<String, Map<String, Object>, String> bridge, int maxPages) {
        List<Paragraph> paragraphs = new ArrayList<>();
        int start = 0;
        String source = null;
        for (int page = 0; page < maxPages; page++) {
            Map<String, Object> params = new HashMap<>();
            params.put("startParagraph", start);
            params.put("maxParagraphs", PAGE_SIZE);
            String raw;
            try {
                raw = bridge.apply("get_document_text", params);
            } catch (Exception e) {
                log.error("get_document_text failed", LogSafe.trace(e));
                return new ParagraphRead(paragraphs, String.valueOf(e.getMessage()), false, source);
            }
            JsonNode node = parse(raw);
            if (node == null) {
                return new ParagraphRead(paragraphs, UNPARSEABLE + head(raw), false, source);
            }
            if (node.hasNonNull("error")) {
                return new ParagraphRead(paragraphs, node.get("error").asText(), false, source);
            }
            JsonNode arr = node.get("paragraphs");
            if (arr == null || !arr.isArray()) {
                return new ParagraphRead(paragraphs, NO_PARAGRAPHS, false, source);
            }
            source = page == 0 || TrackedChangeNotes.sameFile(source, TrackedChangeNotes.fileId(node))
                    ? TrackedChangeNotes.fileId(node) : ParagraphRead.MIXED;
            int before = paragraphs.size();
            for (JsonNode p : arr) {
                paragraphs.add(new Paragraph(p.path("index").asInt(paragraphs.size()), p.path("text").asText(""), numbering(p.get("numbering"))));
            }
            if (!node.path("truncated").asBoolean(false) || paragraphs.size() == before) {
                return new ParagraphRead(paragraphs, paragraphs.isEmpty() ? "文档没有可读的段落" : null, true, source);
            }
            start = node.path("nextStartParagraph").asInt(paragraphs.size());
        }
        return new ParagraphRead(paragraphs, paragraphs.isEmpty() ? "文档没有可读的段落" : null, false, source);
    }

    private static ContractStructureAudit.Numbering numbering(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        try { return MAPPER.treeToValue(node, ContractStructureAudit.Numbering.class); }
        catch (Exception invalid) { return null; }
    }

    private static JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String head(String raw) {
        if (raw == null) return "null";
        return raw.length() <= 200 ? raw : raw.substring(0, 200) + "…";
    }
}
