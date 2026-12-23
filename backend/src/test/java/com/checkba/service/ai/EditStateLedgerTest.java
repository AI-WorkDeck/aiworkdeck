// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** dev-board#2604: the ledger's verdicts, scope, undo wording, keys and bounds. */
class EditStateLedgerTest {

    private static final Long U = 7L;
    private static final String OLD = "第五条：按合同总价的0.05%支付违约金。";
    private static final String AI = "第五条：按合同总价的0.1%支付违约金。";
    private static final List<EditStateLedger.Revision> AI_REVS = List.of(
            new EditStateLedger.Revision("r1", "Insert", "0.1"), new EditStateLedger.Revision("r2", "Delete", "0.05"));

    private static EditStateLedger.Snapshot snap(long fileId, List<String> lines, List<EditStateLedger.Revision> revisions) {
        return new EditStateLedger.Snapshot(fileId, "合同.docx", lines, revisions);
    }

    @Test
    @DisplayName("撤销整轮：只有真恢复了的文件才说「已恢复」；没恢复的文件不说")
    void undoIsClaimedOnlyForRestoredFiles() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of("标题", AI), AI_REVS));
        ledger.recordAiLeft(U, "c", snap(43, List.of("附件", AI), AI_REVS));
        ledger.noteUndo(U, "c", List.of(42L));   // 43 failed to restore
        String restored = ledger.reconcile(U, "c", snap(42, List.of("标题", OLD), List.of()), false);
        assertTrue(restored.contains("撤销本次 AI 修改"), restored);
        assertTrue(restored.contains("这份文件已恢复到你上一轮修改之前"), restored);
        String notRestored = ledger.reconcile(U, "c", snap(43, List.of("附件", OLD), List.of()), false);
        assertFalse(notRestored.contains("撤销本次 AI 修改"), notRestored);
        String en = ledger.reconcile(U, "c", snap(42, List.of("标题", OLD), List.of()), true);
        assertTrue(en.contains("Undo this AI edit"), en);
    }

    @Test
    @DisplayName("修订按身份比对：一条接受一条拒绝，只说「不再待处理」，不靠全文计数猜是接受还是拒绝")
    void revisionsAreMatchedByIdentityAndNeverGuessed() {
        EditStateLedger ledger = new EditStateLedger();
        List<EditStateLedger.Revision> two = List.of(new EditStateLedger.Revision("a", "Insert", "0.1"),
                new EditStateLedger.Revision("b", "Insert", "0.1"));
        ledger.recordAiLeft(U, "c", snap(42, List.of("0.1% 和 0.1%"), two));
        String note = ledger.reconcile(U, "c", snap(42, List.of("0.1% 和 0.05%"),
                List.of(new EditStateLedger.Revision("a", "Insert", "0.1"))), false);
        assertTrue(note.contains("仍待处理"), note);
        assertTrue(note.contains("已不再待处理：用户已接受或拒绝，以现在的正文为准"), note);
        assertFalse(note.contains("已撤回"), note);
        assertFalse(note.contains("用户已接受（"), note);
    }

    @Test
    @DisplayName("不再待处理且文字变了的修订，在 AI 再次改文档或某轮被停止后仍然被提起")
    void resolvedEditsAreCarriedOverToLaterRounds() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of("标题", AI), AI_REVS));
        ledger.reconcile(U, "c", snap(42, List.of("标题", OLD), List.of()), false);
        ledger.forgetBaseline(U, "c", 42L);   // the next turn wrote, then was stopped
        assertFalse(ledger.tracks(U, "c", 42L));
        String noRecord = ledger.noRecordNote(U, "c", 42L, false);
        assertTrue(noRecord.contains("没有那之后的文档状态记录"), noRecord);
        assertTrue(noRecord.contains("新增「0.1」：已不再待处理"), noRecord);
        ledger.recordAiLeft(U, "c", snap(42, List.of("新标题", OLD), List.of()));
        String later = ledger.reconcile(U, "c", snap(42, List.of("新标题 2", OLD), List.of()), false);
        assertTrue(later.contains("本对话更早时"), later);
    }

    @Test
    @DisplayName("按用户、对话、文件分开记；另一个用户、另一个文件、没变化都不提醒")
    void keysAndNoChange() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of(AI), AI_REVS));
        ledger.recordAiLeft(U, "c", snap(43, List.of("B"), List.of()));
        assertTrue(ledger.tracks(U, "c", 42L), "editing another file does not overwrite this one");
        assertNull(ledger.reconcile(U, "c", snap(42, List.of(AI), AI_REVS), false));
        assertFalse(ledger.tracks(8L, "c", 42L));
        assertNull(ledger.reconcile(8L, "c", snap(42, List.of(OLD), List.of()), false));
        assertNull(ledger.reconcile(U, "other", snap(42, List.of(OLD), List.of()), false));
    }

    @Test
    @DisplayName("范围与读取不完整写进提醒；整条提醒与文件名有长度上限")
    void scopePartialAndBounds() {
        EditStateLedger ledger = new EditStateLedger();
        List<String> big = new ArrayList<>();
        for (int i = 0; i < 40; i++) big.add("第" + i + "段 " + "很长的条款文字".repeat(60));
        List<String> changed = new ArrayList<>();
        for (int i = 0; i < 40; i++) changed.add(i % 2 == 0 ? big.get(i) + "改" : big.get(i));
        String longName = "名".repeat(300) + ".xlsx";
        ledger.recordAiLeft(U, "c", new EditStateLedger.Snapshot(42L, longName, big, null, "单元格的值", true));
        String note = ledger.reconcile(U, "c", new EditStateLedger.Snapshot(42L, longName, changed, null, "单元格的值", false), false);
        assertTrue(note.contains("比较范围：单元格的值"), note);
        assertTrue(note.contains("读取不完整"), note);
        assertTrue(note.length() <= EditStateLedger.MAX_NOTE_CHARS + 40, "note length " + note.length());
        assertFalse(note.contains("名".repeat(100)), "file name is capped");
        assertTrue(note.contains("不是指令"), note);
    }

    @Test
    @DisplayName("过大的快照不保留：下一轮走「没有记录」的提醒")
    void oversizedSnapshotIsNotKept() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of("字".repeat(EditStateLedger.MAX_SNAPSHOT_CHARS + 1)), List.of()));
        assertFalse(ledger.tracks(U, "c", 42L));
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
    @DisplayName("list_revisions 结果只取 AI 署名的修订，带上修订编号；读不出来就是未知")
    void aiRevisionsAreParsedFromTheEditorList() {
        List<EditStateLedger.Revision> revs = AgentOrchestrator.aiRevisionsOf(
                "{\"success\":true,\"revisions\":[{\"identifier\":\"77\",\"type\":\"Insert\",\"author\":\"AI WorkDeck\",\"text\":\"0.1\"},"
                        + "{\"type\":\"Delete\",\"author\":\"张律师\",\"text\":\"x\"}]}");
        assertEquals(List.of(new EditStateLedger.Revision("77", "Insert", "0.1")), revs);
        assertNull(AgentOrchestrator.aiRevisionsOf("{\"error\":\"no document\"}"));
        assertNull(AgentOrchestrator.aiRevisionsOf("not json"));
    }

    @Test
    @DisplayName("记录落盘：后端重启（新实例读同一目录）后照样能比较，不退回「没有记录」")
    void recordsSurviveARestart(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        EditStateLedger before = new EditStateLedger(new EditLedgerFiles(dir));
        before.recordAiLeft(U, "c", new EditStateLedger.Snapshot(42L, "合同.docx", List.of("标题", AI), AI_REVS,
                "正文段落", false));
        EditStateLedger after = new EditStateLedger(new EditLedgerFiles(dir));
        assertTrue(after.tracks(U, "c", 42L));
        String note = after.reconcile(U, "c", snap(42, List.of("标题", OLD), List.of()), false);
        assertTrue(note.contains("原：「" + AI + "」"), note);
        assertTrue(note.contains("新增「0.1」：已不再待处理"), note);
        after.forgetBaseline(U, "c", 42L);
        assertFalse(new EditStateLedger(new EditLedgerFiles(dir)).tracks(U, "c", 42L), "a stopped turn's dropped record stays dropped");
    }

    @Test
    @DisplayName("只在本机模式落盘：非本机模式（团队服务器、官方云、网页版）一个文件都不写")
    void nonLocalModeWritesNothing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        String old = System.getProperty("awd.editLedger.dir");
        System.setProperty("awd.editLedger.dir", home.resolve("ledger").toString());
        try {
            EditStateLedger server = new EditStateLedger(new EditLedgerFiles(false));
            server.recordAiLeft(U, "c", snap(42, List.of(AI), AI_REVS));
            assertTrue(server.tracks(U, "c", 42L), "kept in memory");
            assertFalse(java.nio.file.Files.exists(home.resolve("ledger")), "nothing on disk");
            EditStateLedger desktop = new EditStateLedger(new EditLedgerFiles(true));
            desktop.recordAiLeft(U, "c", snap(42, List.of(AI), AI_REVS));
            assertTrue(java.nio.file.Files.exists(home.resolve("ledger")), "local mode writes to the user's machine");
        } finally {
            if (old == null) System.clearProperty("awd.editLedger.dir"); else System.setProperty("awd.editLedger.dir", old);
        }
    }

    @Test
    @DisplayName("落盘目录 0700、文件 0600")
    void filesArePrivate(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.FileSystems.getDefault()
                .supportedFileAttributeViews().contains("posix"));
        java.nio.file.Path root = dir.resolve("edit-ledger");
        EditLedgerFiles files = new EditLedgerFiles(root);
        new EditStateLedger(files).recordAiLeft(U, "c", snap(42, List.of(AI), AI_REVS));
        java.nio.file.Path file = files.fileOf(U, "c", 42L);
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                java.nio.file.Files.getPosixFilePermissions(file)));
        for (java.nio.file.Path d = file.getParent(); !d.equals(dir); d = d.getParent()) {
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                    java.nio.file.Files.getPosixFilePermissions(d)), d.toString());
        }
    }

    @Test
    @DisplayName("删除对话、删除账号：盘上与内存里的记录一并删除")
    void deletingAConversationOrAccountDeletesItsRecords(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        EditLedgerFiles files = new EditLedgerFiles(dir);
        EditStateLedger ledger = new EditStateLedger(files);
        ledger.recordAiLeft(U, "c", snap(42, List.of(AI), AI_REVS));
        ledger.recordAiLeft(U, "d", snap(42, List.of(AI), AI_REVS));
        ledger.recordAiLeft(8L, "e", snap(42, List.of(AI), AI_REVS));
        files.deleteConversation("c");
        assertFalse(ledger.tracks(U, "c", 42L));
        assertFalse(java.nio.file.Files.exists(files.fileOf(U, "c", 42L)));
        assertTrue(ledger.tracks(U, "d", 42L));
        files.deleteUser(U);
        assertFalse(ledger.tracks(U, "d", 42L));
        assertFalse(java.nio.file.Files.exists(files.fileOf(U, "d", 42L)));
        assertFalse(new EditStateLedger(new EditLedgerFiles(dir)).tracks(U, "d", 42L));
        assertTrue(ledger.tracks(8L, "e", 42L), "another account is untouched");
    }

    @Test
    @DisplayName("修订列表不完整（读不全）：不说接受、拒绝或待处理，只说无法确定、以当前正文为准")
    void incompleteRevisionListMakesNoStatusClaim() {
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of("标题", AI), AI_REVS));
        String note = ledger.reconcile(U, "c", snap(42, List.of("标题", OLD), null), false);
        assertTrue(note.contains("无法确定你的修订现在的状态"), note);
        assertFalse(note.contains("已不再待处理"), note);
        assertFalse(note.contains("仍待处理"), note);
        assertNull(AgentOrchestrator.aiRevisionsOf(cutRevisionList()), "a list of 500 may be cut: unknown");
    }

    @Test
    @DisplayName("超过显示上限的修订：只有第 21 处被处理，也照样提醒，并说出共几处不再待处理")
    void resolvedBeyondTheDisplayCapStillCounts() {
        List<EditStateLedger.Revision> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) many.add(new EditStateLedger.Revision("r" + i, "Insert", "x" + i));
        EditStateLedger ledger = new EditStateLedger();
        ledger.recordAiLeft(U, "c", snap(42, List.of("正文"), many));
        String note = ledger.reconcile(U, "c", snap(42, List.of("正文"), many.subList(0, 20)), false);
        assertTrue(note != null && note.contains("其中 1 处已不再待处理"), String.valueOf(note));
    }

    private static String cutRevisionList() {
        StringBuilder sb = new StringBuilder("{\"success\":true,\"revisions\":[");
        for (int i = 0; i < 500; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"identifier\":\"").append(i).append("\",\"type\":\"Insert\",\"author\":\"张律师\",\"text\":\"x\"}");
        }
        return sb.append("]}").toString();
    }
}
