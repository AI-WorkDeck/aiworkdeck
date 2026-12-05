// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.DocumentFullReviewTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.BitSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 全文结论闸（dev-board#1902）：本轮活跃文档只有前一部分进了上下文，模型也没把其余正文读完
 * （没用 {@code doc_review_full_text} 审出完整覆盖，也没用 {@code doc_get_document_text} 一页页读到末尾），
 * 回答却下了「术语前后一致」「未发现其他问题」这类全文结论 → 收尾前隐形纠正一次；纠正后仍这么说，
 * 在回答末尾如实告诉用户这些结论没有经过全文核验。
 *
 * <p>只看活跃文档的截断（附件截断另有 extract_file_text 分页，不在本闸）。每个 RunGuard 一份，非线程共享。
 */
final class ReviewCoverageGate {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 全文结论句：一致性断言、「未发现其他问题」、英文同义说法。 */
    private static final Pattern GLOBAL_CLAIM = Pattern.compile(
            "(?:前后|全文|通篇|全篇|整体|始终|全部|均|都|统一)(?:保持|基本)?一致(?![吗？?])"
                    + "|未(?:发现|见)(?:其他|其它|任何|别的|更多)?(?:问题|不一致|矛盾|冲突|异常|错误)"
                    + "|没有(?:发现)?(?:其他|其它|别的|更多)(?:问题|不一致|矛盾|冲突)"
                    + "|(?:全文|通篇|其余(?:条款)?)(?:均|都)?(?:无|没有)(?:其他|其它)?(?:问题|不一致|矛盾)"
                    + "|consistent(?:ly)?\\s+(?:used\\s+)?throughout|used\\s+consistently|no\\s+other\\s+(?:issues|inconsistencies|problems)"
                    + "|no\\s+(?:further\\s+)?inconsistenc(?:y|ies)|consistent\\s+across\\s+the\\s+(?:whole\\s+|entire\\s+)?(?:document|agreement|contract)",
            Pattern.CASE_INSENSITIVE);
    /** 结论前面紧挨着这些词 = 是在提问或建议，不是断言。 */
    private static final Pattern NOT_ASSERTED = Pattern.compile("(?:是否|确认|建议|应当|应|须|需|请|核对|检查|\\b(?:if|whether|ensure|check)\\b)\\s*[^。.!?！？\\n]{0,8}$",
            Pattern.CASE_INSENSITIVE);
    /** 回答已明确把结论限定在已审部分。 */
    private static final Pattern QUALIFIED = Pattern.compile(
            "仅就|仅限于|只就|仅对已|已审(?:阅|查)?(?:的)?部分|已读(?:的)?部分|未审|未覆盖|没有审|未读到|未核验|未经全文"
                    + "|only\\s+(?:for|within|in|on)\\s+the\\s+(?:reviewed|first|part)|(?:were|was)\\s+not\\s+reviewed|not\\s+yet\\s+reviewed",
            Pattern.CASE_INSENSITIVE);

    private volatile String truncatedName;
    private volatile int suppliedChars;
    private boolean fullReviewComplete;
    private final BitSet read = new BitSet();
    private int documentEnd = -1;
    private boolean nudged;

    /** 上下文装配处：活跃文档只装进了前 suppliedChars 个字符。 */
    void noteActiveDocumentTruncated(String name, int suppliedChars) {
        this.truncatedName = name == null || name.isBlank() ? "?" : name;
        this.suppliedChars = suppliedChars;
    }

    void noteToolResult(String toolName, boolean success, String output) {
        if (!success || output == null || truncatedName == null) return;
        if (DocumentFullReviewTools.TOOL_NAME.equals(toolName)) {
            JsonNode n = parse(output);
            if (n != null && n.path("coverage").path("complete").asBoolean(false)) fullReviewComplete = true;
        } else if ("doc_get_document_text".equals(toolName)) {
            JsonNode n = parse(output);
            JsonNode ps = n == null ? null : n.get("paragraphs");
            if (ps == null || !ps.isArray() || ps.isEmpty()) return;
            int max = -1;
            for (JsonNode p : ps) {
                int i = p.path("index").asInt(-1);
                if (i >= 0) {
                    read.set(i);
                    max = Math.max(max, i);
                }
            }
            if (!n.path("truncated").asBoolean(false) && max >= 0) documentEnd = Math.max(documentEnd, max + 1);
        }
    }

    boolean covered() {
        if (truncatedName == null || fullReviewComplete) return true;
        return documentEnd > 0 && read.nextClearBit(0) >= documentEnd;
    }

    /** 第一次：返回给模型的隐形纠正（null = 放行）。 */
    String nudgeIfNeeded(String content) {
        if (nudged || covered() || !claimsGlobalConclusion(content)) return null;
        nudged = true;
        return LangText.of(
                "[系统提醒] 本轮上下文只装下了《" + truncatedName + "》的前 " + suppliedChars + " 个字符，你也没有把其余正文读完，"
                        + "回答却对全文下了「前后一致 / 未发现其他问题」之类的整体结论——这没有依据。二选一：\n"
                        + "① 本会话有 doc_review_full_text 时，用它逐段审完全文（覆盖记录 complete=true）后再下结论；\n"
                        + "② 把结论限定在已读部分，明确告诉用户哪些部分没有审。\n不要重复已经给出的其他内容。",
                "[System reminder] Only the first " + suppliedChars + " characters of \"" + truncatedName + "\" were in context and you did not read "
                        + "the rest, yet your answer states a document-wide conclusion (\"consistent throughout\", \"no other issues\"). That is unsupported. Either:\n"
                        + "1. if doc_review_full_text is available in this session, use it to review every paragraph (coverage complete=true) before concluding; or\n"
                        + "2. limit the conclusion to what you read and tell the user which parts were not reviewed.\nDo not repeat the rest of your answer.");
    }

    /** 纠正过一次仍下全文结论：回答末尾给用户的如实说明（null = 不需要）。 */
    String noticeIfStillClaimed(String content) {
        if (!nudged || covered() || !claimsGlobalConclusion(content)) return null;
        return LangText.of(
                "\n\n> 提示：本轮没有逐段读完《" + truncatedName + "》（只有前 " + suppliedChars + " 个字符进入了 AI 的上下文），"
                        + "上文关于全文一致或「未发现其他问题」的结论没有经过全文核验。需要的话请让 AI 用「逐段全文审查」重新审一遍。",
                "\n\n> Note: this turn did not read all of \"" + truncatedName + "\" (only the first " + suppliedChars
                        + " characters reached the AI). Any document-wide conclusion above (\"consistent throughout\", \"no other issues\") was not "
                        + "checked against the full text. Ask the AI to run a full paragraph-by-paragraph review if you need one.");
    }

    static boolean claimsGlobalConclusion(String content) {
        if (content == null || content.isBlank() || QUALIFIED.matcher(content).find()) return false;
        Matcher m = GLOBAL_CLAIM.matcher(content);
        while (m.find()) {
            String before = content.substring(Math.max(0, m.start() - 16), m.start());
            if (!NOT_ASSERTED.matcher(before).find()) return true;
        }
        return false;
    }

    private static JsonNode parse(String raw) {
        try {
            JsonNode n = JSON.readTree(raw);
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            return null;
        }
    }
}
