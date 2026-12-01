// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#1902：活跃文档只装进了前一部分、本轮也没把其余读完，回答却下「术语前后一致」这类全文结论
 * → 先隐形纠正一次；纠正后仍这么说 → 回答末尾如实告诉用户没有全文核验。
 */
class ReviewCoverageGateTest {

    /** 0.92.0 QA 的原话（抽样 + 定向检索后宣称一致）。 */
    private static final String QA_ANSWER = "全文审查结论：发现 2 处问题（第999.9条不存在；300万与350万不一致）。"
            + "其余条款术语使用、主体称谓前后一致，未发现其他问题。";

    private static ReviewCoverageGate truncatedGate() {
        ReviewCoverageGate g = new ReviewCoverageGate();
        g.noteActiveDocumentTruncated("长合同-300页.docx", 45356);
        return g;
    }

    private static String page(int start, int end, boolean more) {
        StringBuilder sb = new StringBuilder("{\"paragraphs\":[");
        for (int i = start; i < end; i++) sb.append(i > start ? "," : "").append("{\"index\":").append(i).append(",\"text\":\"t\"}");
        sb.append(']');
        if (more) sb.append(",\"truncated\":true,\"nextStartParagraph\":").append(end);
        return sb.append('}').toString();
    }

    @Test
    @DisplayName("QA 原样：截断 + 没读完 + 宣称前后一致 → 纠正一次，点名 doc_review_full_text；再犯 → 给用户的如实提示")
    void truncatedReviewClaimingConsistencyIsCorrected() {
        ReviewCoverageGate g = truncatedGate();
        g.noteToolResult("doc_audit_structure", true, "# 结构审计报告");
        g.noteToolResult("doc_find_text", true, "{\"matches\":[]}");
        String nudge = g.nudgeIfNeeded(QA_ANSWER);
        assertNotNull(nudge);
        assertTrue(nudge.contains("doc_review_full_text") && nudge.contains("长合同-300页.docx"), nudge);
        assertNull(g.nudgeIfNeeded(QA_ANSWER), "只纠正一次");
        String notice = g.noticeIfStillClaimed(QA_ANSWER);
        assertNotNull(notice);
        assertTrue(notice.contains("长合同-300页.docx"), notice);
    }

    @Test
    @DisplayName("纠正前不出用户提示；纠正后改成只就已审部分下结论 → 不再提示")
    void qualifiedAnswerPasses() {
        ReviewCoverageGate g = truncatedGate();
        assertNull(g.noticeIfStillClaimed(QA_ANSWER), "还没纠正过，不直接贴提示");
        assertNotNull(g.nudgeIfNeeded(QA_ANSWER));
        assertNull(g.noticeIfStillClaimed("仅就已审的前 76 条而言术语前后一致；第 77 条以后未审，不能对全文下结论。"));
    }

    @Test
    @DisplayName("逐段全文审查覆盖完整 → 放行；覆盖不全 → 仍拦")
    void fullReviewCoverageCounts() {
        ReviewCoverageGate ok = truncatedGate();
        ok.noteToolResult("doc_review_full_text", true, "{\"coverage\":{\"complete\":true,\"paragraphs\":902}}");
        assertNull(ok.nudgeIfNeeded(QA_ANSWER));

        ReviewCoverageGate partial = truncatedGate();
        partial.noteToolResult("doc_review_full_text", true, "{\"coverage\":{\"complete\":false}}");
        assertNotNull(partial.nudgeIfNeeded(QA_ANSWER));
    }

    @Test
    @DisplayName("doc_get_document_text 一页页读到末尾 → 放行；中间漏了一页 → 仍拦")
    void pagedReadingToTheEndCounts() {
        ReviewCoverageGate ok = truncatedGate();
        ok.noteToolResult("doc_get_document_text", true, page(0, 500, true));
        ok.noteToolResult("doc_get_document_text", true, page(500, 902, false));
        assertNull(ok.nudgeIfNeeded(QA_ANSWER));

        ReviewCoverageGate gap = truncatedGate();
        gap.noteToolResult("doc_get_document_text", true, page(0, 300, true));
        gap.noteToolResult("doc_get_document_text", true, page(500, 902, false));
        assertNotNull(gap.nudgeIfNeeded(QA_ANSWER));
    }

    @Test
    @DisplayName("没有截断、或回答没有全文结论 → 不触发")
    void noFalseAlarms() {
        assertNull(new ReviewCoverageGate().nudgeIfNeeded(QA_ANSWER), "全文都在上下文里");
        assertNull(truncatedGate().nudgeIfNeeded("第 5 条的违约金偏高，建议调到 20%。"));
        assertFalse(ReviewCoverageGate.claimsGlobalConclusion("请确认第 3 条与附件金额是否一致。"));
        assertTrue(ReviewCoverageGate.claimsGlobalConclusion("The defined terms are used consistently throughout the agreement."));
    }
}
