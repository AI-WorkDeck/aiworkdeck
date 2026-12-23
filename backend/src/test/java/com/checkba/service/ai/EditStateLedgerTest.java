// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2604: the ledger's verdicts, diff and wording. */
class EditStateLedgerTest {

    private static final String OLD = "第五条：按合同总价的0.05%支付违约金。";
    private static final String AI = "第五条：按合同总价的0.1%支付违约金。";
    private static final List<EditStateLedger.Revision> AI_REVS = List.of(
            new EditStateLedger.Revision("Insert", "0.1"), new EditStateLedger.Revision("Delete", "0.05"));

    private static EditStateLedger.Snapshot snap(List<String> paragraphs, List<EditStateLedger.Revision> revisions) {
        return new EditStateLedger.Snapshot(42L, "合同.docx", paragraphs, revisions);
    }

    @Test
    @DisplayName("撤销整轮：提醒点明用户点了「撤销本次 AI 修改」，英文同样")
    void undoIsNamed() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft("c", snap(List.of("标题", AI), AI_REVS));
        ledger.noteUndo("c");
        String zh = ledger.reconcile("c", snap(List.of("标题", OLD), List.of()), false);
        assertTrue(zh.contains("撤销本次 AI 修改"), zh);
        assertTrue(zh.contains("新增「0.1」：已撤回"), zh);
        assertTrue(zh.contains("删除「0.05」：已撤回"), zh);
        String en = ledger.reconcile("c", snap(List.of("标题", OLD), List.of()), true);
        assertTrue(en.contains("Undo this AI edit"), en);
        assertTrue(en.contains("Inserted \"0.1\": withdrawn"), en);
    }

    @Test
    @DisplayName("撤回的修改在 AI 再次改文档后仍然被提起")
    void withdrawnEditsAreCarriedOverToLaterRounds() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft("c", snap(List.of("标题", AI), AI_REVS));
        assertTrue(ledger.reconcile("c", snap(List.of("标题", OLD), List.of()), false).contains("：已撤回"));
        // the AI edits something else later; the document as it left it now has 0.05%
        ledger.recordAiLeft("c", snap(List.of("新标题", OLD), List.of(new EditStateLedger.Revision("Insert", "新"))));
        String later = ledger.reconcile("c", snap(List.of("新标题", OLD), List.of(new EditStateLedger.Revision("Insert", "新"))), false);
        assertTrue(later.contains("更早时，用户还撤回过你的这些修改"), later);
        assertTrue(later.contains("新增「0.1」：已撤回"), later);
    }

    @Test
    @DisplayName("另一个文件、另一个对话、没变化：不提醒")
    void noNoteWhenNothingApplies() {
        EditStateLedger ledger = new EditStateLedger();
        assertNull(ledger.reconcile("c", snap(List.of(AI), AI_REVS), false));
        ledger.recordAiLeft("c", snap(List.of(AI), AI_REVS));
        assertNull(ledger.reconcile("c", snap(List.of(AI), AI_REVS), false));
        assertNull(ledger.reconcile("other", snap(List.of(OLD), List.of()), false));
        assertNull(ledger.reconcile("c", new EditStateLedger.Snapshot(7L, "b.docx", List.of(OLD), List.of()), false));
        assertFalse(ledger.tracks("c", 7L));
        assertTrue(ledger.tracks("c", 42L));
    }

    @Test
    @DisplayName("判定按文字出现次数，别处已有同样文字不误判")
    void verdictCountsOccurrences() {
        String base = "0.1% 另一处也写了 0.1%";
        assertEquals(EditStateLedger.Verdict.WITHDRAWN,
                EditStateLedger.verdict(new EditStateLedger.Revision("Insert", "0.1"), base, "0.05% 另一处也写了 0.1%"));
        assertEquals(EditStateLedger.Verdict.ACCEPTED,
                EditStateLedger.verdict(new EditStateLedger.Revision("Insert", "0.1"), base, base));
        assertEquals(EditStateLedger.Verdict.WITHDRAWN,
                EditStateLedger.verdict(new EditStateLedger.Revision("Delete", "0.05"), "0.1%", "0.05%"));
        assertEquals(EditStateLedger.Verdict.RESOLVED,
                EditStateLedger.verdict(new EditStateLedger.Revision("ParagraphFormat", ""), "a", "a"));
    }

    @Test
    @DisplayName("段落比对只列改动处，插入与删除段落都认")
    void diffListsOnlyChangedPlaces() {
        List<EditStateLedger.Hunk> hunks = EditStateLedger.diff(
                List.of("a", "b", "c", "d", "e"), List.of("a", "B", "c", "d", "x", "e"));
        assertEquals(2, hunks.size());
        assertEquals(List.of("b"), hunks.get(0).before());
        assertEquals(List.of("B"), hunks.get(0).after());
        assertEquals(List.of(), hunks.get(1).before());
        assertEquals(List.of("x"), hunks.get(1).after());
    }

    @Test
    @DisplayName("list_revisions 结果只取 AI 署名的修订；读不出来就是未知")
    void aiRevisionsAreParsedFromTheEditorList() {
        List<EditStateLedger.Revision> revs = AgentOrchestrator.aiRevisionsOf(
                "{\"success\":true,\"revisions\":[{\"type\":\"Insert\",\"author\":\"AI WorkDeck\",\"text\":\"0.1\"},"
                        + "{\"type\":\"Delete\",\"author\":\"张律师\",\"text\":\"x\"}]}");
        assertEquals(List.of(new EditStateLedger.Revision("Insert", "0.1")), revs);
        assertNull(AgentOrchestrator.aiRevisionsOf("{\"error\":\"no document\"}"));
        assertNull(AgentOrchestrator.aiRevisionsOf("not json"));
    }
}
