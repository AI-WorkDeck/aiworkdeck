// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.ExtractionFile;
import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import com.checkba.service.ai.extraction.DocumentReadService;
import com.checkba.service.ai.extraction.ExtractionColumn;
import com.checkba.service.ai.extraction.ExtractionRunService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression tests for unified EffectiveCell semantics in TabularTableReaderService (dev-board#2572, #2465):
 * <ul>
 *   <li>P0-3: Explicit {@code rv.locked=true} lock propagates into {@code EffectiveCell.locked()}.</li>
 *   <li>P0-4: Live file content change ({@code stale_file}), Playbook version staleness ({@code stale_playbook}),
 *       File Group member addition ({@code scopeSeq} / members), column prompt change ({@code promptHash}),
 *       and transitive/batch dependencies all mark cells stale and invalidate prior {@code confirmed} state.</li>
 *   <li>P1-1: File Group member {@code fileId} &amp; {@code fileName} are preserved inside {@code QuoteRef}.</li>
 * </ul>
 */
class TabularTableReaderServiceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static PluginDocEntry entry(String docId, String key, Object valueObj) throws Exception {
        PluginDocEntry e = new PluginDocEntry();
        e.setDocId(docId);
        e.setEntryKey(key);
        e.setEntryValue(JSON.writeValueAsString(valueObj));
        e.setVersion(1L);
        return e;
    }

    private static ProjectFile file(long id, String name) {
        ProjectFile pf = new ProjectFile();
        pf.setId(id);
        pf.setProjectId(1L);
        pf.setName(name);
        pf.setIsFolder(false);
        pf.setIsDeleted(false);
        return pf;
    }

    private static PluginDoc doc(String id, String name) {
        PluginDoc d = new PluginDoc();
        d.setId(id);
        d.setPluginId("tabular-review");
        d.setProjectId(1L);
        d.setKind(TabularTableSnapshot.TABLE_KIND);
        d.setName(name);
        d.setVersion(1L);
        return d;
    }

    private static ExtractionCell cell(long fileId, String colId, String text, String promptHash,
                                       String fileStamp, long seq, String runId, String quotesJson) {
        ExtractionCell ec = new ExtractionCell();
        ec.setPluginId("tabular-review");
        ec.setProjectId(1L);
        ec.setTableRef("tbl1");
        ec.setFileId(fileId);
        ec.setColumnId(colId);
        ec.setStatus(ExtractionCell.DONE);
        ec.setBasis("clause");
        ec.setVerified(true);
        ec.setValueJson("{\"type\":\"text\",\"text\":\"" + text + "\",\"reason\":\"Clause 12\"}");
        ec.setPromptHash(promptHash);
        ec.setFileStamp(fileStamp);
        ec.setSeq(seq);
        ec.setRunId(runId);
        ec.setQuotesJson(quotesJson);
        ec.setUpdatedAt(LocalDateTime.now());
        return ec;
    }

    @Test
    void p0_3_explicitLockedUnconfirmedCellIsMarkedLockedInEffectiveCell() throws Exception {
        PluginDoc doc = new PluginDoc();
        doc.setId("tbl1");
        doc.setPluginId("tabular-review");
        doc.setProjectId(1L);
        doc.setKind(TabularTableSnapshot.TABLE_KIND);
        doc.setName("Lock Test");
        doc.setVersion(1L);

        String pHash = ExtractionColumn.hash("控制权变更", "是否需要同意", "text", null, "");
        ExtractionCell ec = cell(101L, "q1", "需书面同意", pHash, "1000:500", 1L, "run1", "[]");

        List<PluginDocEntry> entries = List.of(
                entry("tbl1", "col:q1", Map.of("title", "控制权变更", "prompt", "是否需要同意", "type", "text", "order", 0)),
                entry("tbl1", "row:101", Map.of("pathAtAdd", "A.docx", "order", 0)),
                entry("tbl1", "rv:101:q1", Map.of("locked", true, "lockedAt", "2026-12-20T00:00:00Z"))
        );

        TabularTableSnapshot snap = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc, entries, List.of(file(101L, "A.docx")),
                List.of(ec), Map.of(), Map.of(), null);

        TabularTableSnapshot.EffectiveCell eff = snap.cell(101L, "q1");
        assertNotNull(eff);
        assertTrue(eff.locked(), "Explicit rv.locked=true must set EffectiveCell.locked=true even when unconfirmed/unedited");
        assertTrue(eff.explicitLocked());
        assertFalse(eff.lawyerConfirmed());
        assertFalse(eff.lawyerEdited());
    }

    @Test
    void p0_4_liveFileChangeGroupMemberChangeAndPromptChangeInvalidateStaleConfirmations() throws Exception {
        PluginDoc doc = new PluginDoc();
        doc.setId("tbl1");
        doc.setPluginId("tabular-review");
        doc.setProjectId(1L);
        doc.setKind(TabularTableSnapshot.TABLE_KIND);
        doc.setName("Staleness Test");
        doc.setVersion(1L);

        ProjectFile mainFile = file(101L, "主合同.docx");
        ProjectFile amendFile = file(102L, "补充协议一.docx");

        String origPromptHash = ExtractionColumn.hash("控制权变更", "是否需要对方同意", "text", null, "");
        ExtractionCell ec = cell(101L, "q1", "需提前30日书面同意", origPromptHash, "1000:500", 5L, "run1", "[]");
        String validAiHash = TabularTableReaderService.answerHash(ec);

        DocumentReadService docRead = Mockito.mock(DocumentReadService.class);
        when(docRead.stamp(mainFile)).thenReturn("1000:500");
        when(docRead.stamp(amendFile)).thenReturn("2000:300");

        Map<String, Object> colMap = Map.of("title", "控制权变更", "prompt", "是否需要对方同意", "type", "text", "order", 0);
        Map<String, Object> rowMap = Map.of("pathAtAdd", "主合同.docx", "order", 0, "scopeSeq", 0);
        Map<String, Object> confirmedRv = Map.of("state", "confirmed", "aiHash", validAiHash, "aiSeq", 5L, "scopeSeq", 0);

        // Baseline: fresh file, same prompt, single file -> valid confirmed
        TabularTableSnapshot baseline = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(entry("tbl1", "col:q1", colMap), entry("tbl1", "row:101", rowMap), entry("tbl1", "rv:101:q1", confirmedRv)),
                List.of(mainFile, amendFile), List.of(ec), Map.of(), Map.of("run1|101", List.of(101L)), docRead);
        TabularTableSnapshot.EffectiveCell baseCell = baseline.cell(101L, "q1");
        assertTrue(baseCell.lawyerConfirmed());
        assertFalse(baseCell.stale());
        assertEquals("confirmed", baseCell.reviewCategory());

        // Scenario 1: File content modified on disk -> live stamp changes to "1001:555"
        when(docRead.stamp(mainFile)).thenReturn("1001:555");
        TabularTableSnapshot afterFileEdit = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(entry("tbl1", "col:q1", colMap), entry("tbl1", "row:101", rowMap), entry("tbl1", "rv:101:q1", confirmedRv)),
                List.of(mainFile, amendFile), List.of(ec), Map.of(), Map.of("run1|101", List.of(101L)), docRead);
        TabularTableSnapshot.EffectiveCell staleFileCell = afterFileEdit.cell(101L, "q1");
        assertTrue(staleFileCell.stale(), "Modified file fingerprint must mark cell stale");
        assertFalse(staleFileCell.lawyerConfirmed(), "Stale file must invalidate prior confirmation");
        assertTrue(staleFileCell.reconfirm());
        assertEquals("stale", staleFileCell.reviewCategory());
        assertEquals(0, afterFileEdit.coverage().confirmedCells(), "Invalidated confirmation must not inflate confirmed count");

        // Restore stamp; Scenario 2: Add member to File Group (groupFileIds=[101, 102], scopeSeq=6)
        when(docRead.stamp(mainFile)).thenReturn("1000:500");
        Map<String, Object> groupRow = Map.of(
                "pathAtAdd", "主合同.docx", "order", 0,
                "groupName", "战略采购协议组", "groupFileIds", List.of("101", "102"), "scopeSeq", 6L);
        TabularTableSnapshot afterGroupAdd = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(entry("tbl1", "col:q1", colMap), entry("tbl1", "row:101", groupRow), entry("tbl1", "rv:101:q1", confirmedRv)),
                List.of(mainFile, amendFile), List.of(ec), Map.of(), Map.of("run1|101", List.of(101L)), docRead);
        TabularTableSnapshot.EffectiveCell staleGroupCell = afterGroupAdd.cell(101L, "q1");
        assertTrue(staleGroupCell.stale(), "Adding a File Group member must mark cell stale");
        assertFalse(staleGroupCell.lawyerConfirmed(), "Group scope change must invalidate prior confirmation");
        assertEquals("stale", staleGroupCell.reviewCategory());
        assertTrue(afterGroupAdd.findActiveRow(101L).isGroup());
        assertEquals(List.of(101L, 102L), afterGroupAdd.findActiveRow(101L).groupFileIds());

        // Scenario 3: Column prompt changed -> promptHash drifts
        Map<String, Object> changedCol = Map.of(
                "title", "控制权变更", "prompt", "是否需要对方事先书面同意及豁免期限？", "type", "text", "order", 0);
        TabularTableSnapshot afterPromptChange = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(entry("tbl1", "col:q1", changedCol), entry("tbl1", "row:101", rowMap), entry("tbl1", "rv:101:q1", confirmedRv)),
                List.of(mainFile, amendFile), List.of(ec), Map.of(), Map.of("run1|101", List.of(101L)), docRead);
        TabularTableSnapshot.EffectiveCell stalePromptCell = afterPromptChange.cell(101L, "q1");
        assertTrue(stalePromptCell.stale(), "Column prompt edit must mark cell stale");
        assertFalse(stalePromptCell.lawyerConfirmed(), "Prompt change must invalidate prior confirmation");
        assertEquals("stale", stalePromptCell.reviewCategory());

        // Also check Ask & DD Report honor the stale state rather than treating it as confirmed
        String serialized = TabularAskService.serializeRowCompact(afterPromptChange, afterPromptChange.findActiveRow(101L), null);
        assertTrue(serialized.contains("STALE_NEEDS_RERUN"));
        assertFalse(serialized.contains("CONFIRMED}"));

        TabularDdReportService ddService = new TabularDdReportService(null, null, null, null, null);
        byte[] docx = ddService.buildReportBytes(afterPromptChange,
                new TabularDdReportService.ReportOptions("all", "zh-CN", List.of(), "", "", false), "");
        assertTrue(docx.length > 1000);
        String xml = new String(docx);
        assertFalse(xml.isEmpty());
    }

    @Test
    void p1_1_parseQuotesPreservesFileGroupMemberFileIdAndFileName() throws Exception {
        String quotesJson = JSON.writeValueAsString(List.of(
                Map.of(
                        "text", "第三条 双方同意将违约金上限调整为合同总额的 30%。",
                        "fileId", "202",
                        "fileName", "补充协议一.docx",
                        "locator", Map.of("type", "docx", "page", 2, "occurrence", 1, "fileId", "202", "fileName", "补充协议一.docx")
                )
        ));
        List<TabularTableSnapshot.QuoteRef> refs = TabularTableReaderService.parseQuotes(
                quotesJson, Map.of(202L, file(202L, "补充协议一.docx")));

        assertEquals(1, refs.size());
        assertEquals(202L, refs.get(0).fileId());
        assertEquals("补充协议一.docx", refs.get(0).fileName());
        assertEquals(2, refs.get(0).page());
    }

    @Test
    void p0_4_round2_transitiveDependencyAndBatchOverrideAndExplicitLockPropagation() throws Exception {
        PluginDoc doc = doc("tbl_dep", "依赖链测试表");
        ProjectFile f1 = file(101L, "合同A.docx");
        ProjectFile pbFile = file(901L, "标准审查清单_v3.docx");
        DocumentReadService docRead = Mockito.mock(DocumentReadService.class);
        when(docRead.stamp(f1)).thenReturn("stamp-1");
        when(docRead.stamp(pbFile)).thenReturn("pb-v3-stamp");

        Map<String, Object> colA = Map.of("title", "列A", "prompt", "旧问题A", "type", "text", "order", 0, "playbookFileId", 901L, "playbookStamp", "pb-v3-stamp");
        Map<String, Object> colB = Map.of("title", "列B", "prompt", "问题B", "type", "text", "order", 1, "dependsOnColumnIds", List.of("A"));
        Map<String, Object> colC = Map.of("title", "列C", "prompt", "问题C", "type", "text", "order", 2, "dependsOnColumnIds", List.of("B"));
        Map<String, Object> row = Map.of("pathAtAdd", "合同A.docx", "order", 0);

        String hashA = ExtractionColumn.hash("列A", "旧问题A", "text", null, null, List.of(), 901L);
        String hashB = ExtractionColumn.hash("列B", "问题B", "text", null, null, List.of("A"), null);
        String hashC = ExtractionColumn.hash("列C", "问题C", "text", null, null, List.of("B"), null);

        LocalDateTime t0 = LocalDateTime.of(2026, 12, 20, 10, 0, 0);
        ExtractionCell ecA = cell(101L, "A", "值A", hashA, "stamp-1", 1L, "run1", "[]");
        ecA.setUpdatedAt(t0);
        ExtractionCell ecB = cell(101L, "B", "值B", hashB, "stamp-1", 1L, "run1", "[]");
        ecB.setUpdatedAt(t0);
        ExtractionCell ecC = cell(101L, "C", "值C", hashC, "stamp-1", 1L, "run1", "[]");
        ecC.setUpdatedAt(t0);

        Map<String, Object> confirmedC = Map.of("state", "confirmed", "aiSeq", 1L, "aiHash", TabularTableReaderService.answerHash(ecC));

        // 1. Transitive A -> B -> C when A's prompt changes (even if A is explicitly locked!)
        Map<String, Object> colAChanged = Map.of("title", "列A", "prompt", "新问题A", "type", "text", "order", 0, "playbookFileId", 901L, "playbookStamp", "pb-v3-stamp");
        Map<String, Object> explicitLockA = Map.of("locked", true);
        TabularTableSnapshot afterPromptA = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(
                        entry("tbl_dep", "col:A", colAChanged),
                        entry("tbl_dep", "col:B", colB),
                        entry("tbl_dep", "col:C", colC),
                        entry("tbl_dep", "row:101", row),
                        entry("tbl_dep", "rv:101:A", explicitLockA),
                        entry("tbl_dep", "rv:101:C", confirmedC)
                ),
                List.of(f1, pbFile), List.of(ecA, ecB, ecC), Map.of(), Map.of(), docRead);

        assertEquals("标准审查清单_v3.docx", afterPromptA.findColumn("A").playbookFileName(), "Playbook filename must be preserved on ColumnDef");
        assertEquals("pb-v3-stamp", afterPromptA.findColumn("A").playbookStamp(), "Playbook stamp must be preserved on ColumnDef");
        assertTrue(afterPromptA.cell(101L, "A").stale(), "A is base stale");
        assertTrue(afterPromptA.cell(101L, "B").stale(), "Explicit lock on A must NOT block stale propagation to B");
        assertTrue(afterPromptA.cell(101L, "C").stale(), "Transitive dependency A -> B -> C must invalidate C");
        assertFalse(afterPromptA.cell(101L, "C").lawyerConfirmed(), "Transitive staleness must invalidate C's prior confirmation");

        // 2. Upstream batchValue override on A (timestamp strictly after ecB.updatedAt in any timezone) must invalidate downstream B AND C
        String batchAtIso = t0.plusHours(2).atZone(java.time.ZoneId.systemDefault()).toInstant().toString();
        Map<String, Object> batchOnA = Map.of(
                "batchValue", "批量新归类A",
                "batch", Map.of("batchId", "b1", "at", batchAtIso)
        );
        TabularTableSnapshot afterBatchA = TabularTableReaderService.assembleSnapshot(
                "tabular-review", 1L, doc,
                List.of(
                        entry("tbl_dep", "col:A", colA),
                        entry("tbl_dep", "col:B", colB),
                        entry("tbl_dep", "col:C", colC),
                        entry("tbl_dep", "row:101", row),
                        entry("tbl_dep", "rv:101:A", batchOnA),
                        entry("tbl_dep", "rv:101:C", confirmedC)
                ),
                List.of(f1, pbFile), List.of(ecA, ecB, ecC), Map.of(), Map.of(), docRead);

        assertFalse(afterBatchA.cell(101L, "A").stale());
        assertTrue(afterBatchA.cell(101L, "B").stale(), "Batch reclassification on upstream A must mark B stale");
        assertTrue(afterBatchA.cell(101L, "C").stale(), "Batch reclassification on upstream A must transitively mark C stale");
        assertFalse(afterBatchA.cell(101L, "C").lawyerConfirmed(), "Batch change on upstream A must invalidate C's confirmation");
    }

    @Test
    void p1_9_round2_loadConsistentEntriesRetriesConcurrentVersionChangeAndRejectsIncompleteCount() throws Exception {
        com.checkba.repository.PluginDocRepository docRepo = Mockito.mock(com.checkba.repository.PluginDocRepository.class);
        com.checkba.repository.PluginDocEntryRepository entryRepo = Mockito.mock(com.checkba.repository.PluginDocEntryRepository.class);

        PluginDoc v1 = doc("tbl_con", "并发测试表");
        v1.setVersion(1L);
        v1.setEntryCount(2);
        PluginDoc v2 = doc("tbl_con", "并发测试表");
        v2.setVersion(2L);
        v2.setEntryCount(2);

        PluginDocEntry e1 = entry("tbl_con", "col:q1", Map.of("title", "Q1"));
        PluginDocEntry e2 = entry("tbl_con", "row:1", Map.of("order", 0));

        // Attempt 1 sees scalar live version jump 1 -> 2 (even if findById returned stale cached v1!), Attempt 2 stabilizes at version 2
        when(docRepo.findLiveVersionById("tbl_con")).thenReturn(1L, 2L, 2L, 2L);
        when(docRepo.findLiveEntryCountById("tbl_con")).thenReturn(2, 2, 2, 2);
        when(docRepo.findById("tbl_con")).thenReturn(java.util.Optional.of(v1));
        when(entryRepo.page(Mockito.eq("tbl_con"), Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(List.of(e1, e2));

        TabularTableReaderService.ConsistentEntryLoad res =
                TabularTableReaderService.loadConsistentEntries(docRepo, entryRepo, v1, "%");
        assertEquals(2L, res.doc().getVersion());
        assertEquals(2, res.entries().size());

        // Persistent entryCount mismatch (doc claims 5 entries, pagination only yields 2) -> must throw conflict
        PluginDoc mismatchDoc = doc("tbl_bad", "残缺表");
        mismatchDoc.setVersion(3L);
        mismatchDoc.setEntryCount(5);
        when(docRepo.findLiveVersionById("tbl_bad")).thenReturn(3L);
        when(docRepo.findLiveEntryCountById("tbl_bad")).thenReturn(5);
        when(docRepo.findById("tbl_bad")).thenReturn(java.util.Optional.of(mismatchDoc));
        when(entryRepo.page(Mockito.eq("tbl_bad"), Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(List.of(e1, e2));

        assertThrows(com.checkba.service.plugin.PluginBridgeException.class,
                () -> TabularTableReaderService.loadConsistentEntries(docRepo, entryRepo, mismatchDoc, "%"),
                "Entry count mismatch against live scalar doc.entryCount must refuse to return truncated snapshot");

        // Quote version honesty: never fabricate historical sourceVersion from live file stamp
        String unversionedQuote = JSON.writeValueAsString(List.of(
                Map.of("text", "第三条 违约金条款。", "fileId", "202", "fileName", "主合同.docx")));
        List<TabularTableSnapshot.QuoteRef> unv = TabularTableReaderService.parseQuotes(
                unversionedQuote, Map.of(202L, file(202L, "主合同.docx")), Map.of(202L, "live-mutated-stamp"));
        assertNull(unv.get(0).sourceVersion(), "Must NEVER fabricate historical quote version from live file stamp");

        String versionedQuote = JSON.writeValueAsString(List.of(
                Map.of("text", "第三条 违约金条款。", "fileId", "202", "fileName", "主合同.docx", "fileStamp", "extracted-v1")));
        List<TabularTableSnapshot.QuoteRef> ver = TabularTableReaderService.parseQuotes(
                versionedQuote, Map.of(202L, file(202L, "主合同.docx")), Map.of(202L, "live-mutated-stamp"));
        assertEquals("extracted-v1", ver.get(0).sourceVersion(), "Explicitly recorded quote fileStamp must be preserved verbatim");
    }

    @Test
    void persistedPlaybookStalenessAppearsInAuthoritativeSnapshot() {
        var docs = mock(PluginDocRepository.class);
        var entries = mock(PluginDocEntryRepository.class);
        var cells = mock(ExtractionCellRepository.class);
        var files = mock(ProjectFileRepository.class);
        var reader = new TabularTableReaderService(docs, entries, cells,
                mock(ExtractionRunRepository.class), mock(ExtractionFileRepository.class), files);
        var doc = new PluginDoc();
        doc.setId("table"); doc.setProjectId(1L); doc.setPluginId("tabular-review");
        doc.setKind(TabularTableSnapshot.TABLE_KIND);
        when(docs.findById("table")).thenReturn(Optional.of(doc));
        var column = new PluginDocEntry(); column.setEntryKey("col:notice");
        column.setEntryValue("{\"title\":\"Notice\",\"type\":\"text\"}");
        var row = new PluginDocEntry(); row.setEntryKey("row:2"); row.setEntryValue("{}");
        when(entries.page(eq("table"), anyString(), eq("%"), any())).thenReturn(List.of(column, row));
        var file = new ProjectFile(); file.setId(2L); file.setName("agreement.txt");
        when(files.findByProjectId(1L)).thenReturn(List.of(file));
        var cell = new ExtractionCell(); cell.setFileId(2L); cell.setColumnId("notice");
        cell.setBasis("clause"); cell.setVerified(true); cell.setStatus("stale_playbook");
        cell.setValueJson("{\"text\":\"Thirty days\"}");
        when(cells.findByPluginIdAndProjectIdAndTableRef("tabular-review", 1L, "table"))
                .thenReturn(List.of(cell));

        var snapshot = reader.loadSnapshot("tabular-review", 1L, "table");
        assertEquals("stale", snapshot.cellsByKey().get("2:notice").reviewCategory());
    }
}
