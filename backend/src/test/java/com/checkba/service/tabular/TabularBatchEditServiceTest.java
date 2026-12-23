// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.TabularBatchSnapshot;
import com.checkba.repository.TabularBatchSnapshotRepository;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TabularBatchEditServiceTest {

    private static TabularTableSnapshot buildSnapshot(boolean row101Edited, boolean row102Confirmed) {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需要对方同意", "text", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = List.of(
                new TabularTableSnapshot.RowEntry(101L, "合同A.docx", "合同A.docx", "", 0, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(102L, "合同B.docx", "合同B.docx", "", 1, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(103L, "合同C.docx", "合同C.docx", "", 2, false, "read", 100, "", "")
        );
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        Map<String, Map<String, Object>> rawRv = new LinkedHashMap<>();

        cells.put("101:q1", new TabularTableSnapshot.EffectiveCell(
                101L, "q1", row101Edited ? "律师手改结论" : "需对方书面同意", "需对方书面同意", "",
                "clause", row101Edited ? "edited" : "todo", row101Edited, row101Edited, false, false, false,
                "none", "", List.of(), List.of(), "", ""));
        if (row101Edited) {
            rawRv.put("101:q1", new LinkedHashMap<>(Map.of("state", "edited", "value", "律师手改结论")));
        }

        cells.put("102:q1", new TabularTableSnapshot.EffectiveCell(
                102L, "q1", "需提前30日书面同意", "需提前30日书面同意", "",
                "clause", row102Confirmed ? "confirmed" : "todo", row102Confirmed, false, row102Confirmed, false, false,
                "none", "", List.of(), List.of(), "", ""));
        if (row102Confirmed) {
            rawRv.put("102:q1", new LinkedHashMap<>(Map.of("state", "confirmed", "aiSeq", 1)));
        }

        cells.put("103:q1", new TabularTableSnapshot.EffectiveCell(
                103L, "q1", "仅需书面通知", "仅需书面通知", "",
                "clause", "todo", false, false, false, false, false,
                "none", "", List.of(), List.of(), "", ""));

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                3, 3, 0, 0, 0, 0, 0, 3, row102Confirmed ? 1 : 0, row101Edited ? 1 : 0, 0, 0, 0, 0, 0, 0, List.of());
        return new TabularTableSnapshot("tabular-review", 1L, "tbl1", "审阅表", 1L, "2026-12-19T00:00:00Z",
                cols, rows, cells, rawRv, Map.of(), cov);
    }

    @Test
    void skipsLawyerEditedAndConfirmedCellsByDefaultAndAllowsOptInOverride() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);

        TabularTableSnapshot snap = buildSnapshot(true, true);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        List<TabularBatchEditService.ExplicitCellChange> changes = List.of(
                new TabularBatchEditService.ExplicitCellChange(101L, "q1", "red", null, "需同意"),
                new TabularBatchEditService.ExplicitCellChange(102L, "q1", "red", null, "需同意"),
                new TabularBatchEditService.ExplicitCellChange(103L, "q1", "amber", null, "仅通知")
        );

        TabularBatchEditService.PreviewResult pv = service.previewExplicitChanges(
                "tabular-review", 1L, 7L, "tbl1", "flag", "标红需同意合同", changes, false);

        assertEquals(1, pv.affectedCells(), "Only unlocked cell 103 should be updated by default");
        assertEquals(2, pv.skippedLockedCount(), "Both lawyer-edited (101) and confirmed (102) cells must be skipped");

        AtomicReference<TabularBatchSnapshot> savedSnap = new AtomicReference<>();
        when(repo.save(any())).thenAnswer(inv -> {
            TabularBatchSnapshot s = inv.getArgument(0);
            savedSnap.set(s);
            return s;
        });

        TabularBatchEditService.ApplyResult applied = service.apply("tabular-review", 1L, 7L, "tbl1", pv.previewId(), false);
        assertEquals(1, applied.appliedCells());
        assertEquals(2, applied.skippedLockedCount());
        assertNotNull(applied.batchId());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> setCaptor = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Long>> verCaptor = ArgumentCaptor.forClass(Map.class);
        verify(docs).patch(eq("tabular-review"), eq(1L), eq(7L), eq("tbl1"), setCaptor.capture(), isNull(), verCaptor.capture());
        Map<String, Object> written = setCaptor.getValue();
        assertTrue(written.containsKey("rv:103:q1"));
        assertFalse(written.containsKey("rv:101:q1"), "Must NEVER write lawyer-edited cell without opt-in");
        assertFalse(written.containsKey("rv:102:q1"), "Must NEVER write confirmed cell without opt-in");
        assertEquals(0L, verCaptor.getValue().get("rv:103:q1"), "New entry must carry ifVersions=0L to prevent TOCTOU overwrite");

        @SuppressWarnings("unchecked")
        Map<String, Object> rv103 = (Map<String, Object>) written.get("rv:103:q1");
        assertEquals("amber", rv103.get("flag"));
        assertNotNull(rv103.get("batch"), "Batch edit metadata must be recorded");

        // Live table now holds the batch-written rv:103:q1 entry
        Map<String, Map<String, Object>> liveAfterApply = new LinkedHashMap<>(snap.rawRvByKey());
        liveAfterApply.put("103:q1", rv103);
        TabularTableSnapshot snapAfterApply = new TabularTableSnapshot(
                snap.pluginId(), snap.projectId(), snap.tableId(), snap.tableName(), 2L, snap.updatedAt(),
                snap.columns(), snap.rows(), snap.cellsByKey(), liveAfterApply, Map.of("rv:103:q1", 1L), snap.coverage());
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snapAfterApply);

        // Test one-click undo removes the newly created rv:103:q1 entry with version guard
        when(repo.findByIdAndPluginIdAndProjectIdAndTableId(applied.batchId(), "tabular-review", 1L, "tbl1"))
                .thenReturn(Optional.of(savedSnap.get()));
        TabularBatchEditService.UndoResult undone = service.undo("tabular-review", 1L, 7L, "tbl1", applied.batchId());
        assertEquals(0, undone.restoredEntries());
        assertEquals(1, undone.removedEntries());
        assertEquals(0, undone.skippedModifiedEntries());
        verify(docs).patch(eq("tabular-review"), eq(1L), eq(7L), eq("tbl1"), isNull(), eq(List.of("rv:103:q1")), eq(Map.of("rv:103:q1", 1L)));

        // Second undo must fail cleanly
        assertThrows(PluginBridgeException.class,
                () -> service.undo("tabular-review", 1L, 7L, "tbl1", applied.batchId()));
    }

    /** A preview or a batch of one project means nothing in another one, or for another person. */
    @Test
    void aPreviewAndABatchBelongToTheirProject() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);
        TabularTableSnapshot snap = buildSnapshot(false, false);
        when(reader.loadSnapshot(eq("tabular-review"), any(), eq("tbl1"))).thenReturn(snap);
        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        String preview = service.previewExplicitChanges("tabular-review", 1L, 7L, "tbl1", "flag", "s",
                List.of(new TabularBatchEditService.ExplicitCellChange(103L, "q1", "amber", null, "r")), false).previewId();
        assertThrows(PluginBridgeException.class, () -> service.apply("tabular-review", 2L, 7L, "tbl1", preview, false));
        assertThrows(PluginBridgeException.class, () -> service.apply("tabular-review", 1L, 8L, "tbl1", preview, false));
        assertThrows(PluginBridgeException.class, () -> service.undo("tabular-review", 2L, 7L, "tbl1", "batch-of-project-1"));
        Mockito.verifyNoInteractions(docs);
        verify(repo).findByIdAndPluginIdAndProjectIdAndTableId("batch-of-project-1", "tabular-review", 2L, "tbl1");
    }

    @Test
    void reclassifyPreservesOriginalAiValueAndUndoRestoresPreviousLawyerEditWhenOverridden() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);

        TabularTableSnapshot snap = buildSnapshot(true, false);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        AtomicReference<TabularBatchSnapshot> savedSnap = new AtomicReference<>();
        when(repo.save(any())).thenAnswer(inv -> {
            TabularBatchSnapshot s = inv.getArgument(0);
            savedSnap.set(s);
            return s;
        });

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        List<TabularBatchEditService.ExplicitCellChange> changes = List.of(
                new TabularBatchEditService.ExplicitCellChange(101L, "q1", null, "需同意", "统一归类"),
                new TabularBatchEditService.ExplicitCellChange(103L, "q1", null, "仅通知", "统一归类")
        );

        TabularBatchEditService.PreviewResult pv = service.previewExplicitChanges(
                "tabular-review", 1L, 7L, "tbl1", "reclassify", "统一归类", changes, true);
        assertEquals(2, pv.affectedCells());
        assertEquals(0, pv.skippedLockedCount());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> setCaptor = ArgumentCaptor.forClass(Map.class);
        TabularBatchEditService.ApplyResult applied = service.apply("tabular-review", 1L, 7L, "tbl1", pv.previewId(), true);
        assertEquals(2, applied.appliedCells());
        verify(docs).patch(eq("tabular-review"), eq(1L), eq(7L), eq("tbl1"), setCaptor.capture(), isNull(), anyMap());

        // Reflect batch-written entries in live snapshot
        Map<String, Map<String, Object>> liveAfterApply = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : setCaptor.getValue().entrySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> val = (Map<String, Object>) e.getValue();
            liveAfterApply.put(e.getKey().substring(3), val);
        }
        TabularTableSnapshot snapAfterApply = new TabularTableSnapshot(
                snap.pluginId(), snap.projectId(), snap.tableId(), snap.tableName(), 2L, snap.updatedAt(),
                snap.columns(), snap.rows(), snap.cellsByKey(), liveAfterApply,
                Map.of("rv:101:q1", 2L, "rv:103:q1", 1L), snap.coverage());
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snapAfterApply);

        when(repo.findByIdAndPluginIdAndProjectIdAndTableId(applied.batchId(), "tabular-review", 1L, "tbl1"))
                .thenReturn(Optional.of(savedSnap.get()));
        TabularBatchEditService.UndoResult undone = service.undo("tabular-review", 1L, 7L, "tbl1", applied.batchId());
        assertEquals(1, undone.restoredEntries(), "Prior lawyer edit on 101 must be restored");
        assertEquals(1, undone.removedEntries(), "Newly created entry on 103 must be removed");
    }

    @Test
    void rejectsConcurrentPatchConflictAndUndoSkipsSubsequentLawyerEdit() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);

        TabularTableSnapshot snap = buildSnapshot(false, false);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);
        when(docs.patch(anyString(), anyLong(), anyLong(), anyString(), any(), any(), any()))
                .thenReturn(Map.of("conflicts", List.of(Map.of("key", "rv:103:q1", "version", 2L))));

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        TabularBatchEditService.PreviewResult pv = service.previewExplicitChanges(
                "tabular-review", 1L, 7L, "tbl1", "flag", "标红",
                List.of(new TabularBatchEditService.ExplicitCellChange(103L, "q1", "red", null, "测试")), false);

        // Null userId must be rejected (fail-closed)
        assertThrows(PluginBridgeException.class,
                () -> service.apply("tabular-review", 1L, null, "tbl1", pv.previewId(), false));

        // Optimistic concurrency conflict must abort apply without saving snapshot
        PluginBridgeException conflictEx = assertThrows(PluginBridgeException.class,
                () -> service.apply("tabular-review", 1L, 7L, "tbl1", pv.previewId(), false));
        assertEquals("conflict", conflictEx.code());
        verify(repo, never()).save(any());

        // Undo must skip cells that a lawyer manually edited after the batch ran
        TabularBatchSnapshot past = new TabularBatchSnapshot();
        past.setId("b_old");
        past.setPluginId("tabular-review");
        past.setProjectId(1L);
        past.setTableId("tbl1");
        past.setUndone(false);
        past.setBeforeJson("{\"rv:103:q1\":null}");
        when(repo.findByIdAndPluginIdAndProjectIdAndTableId("b_old", "tabular-review", 1L, "tbl1"))
                .thenReturn(Optional.of(past));
        Map<String, Map<String, Object>> liveEditedByLawyer = Map.of(
                "103:q1", Map.of("state", "edited", "value", "律师后来手改", "batch", Map.of("batchId", "b_old"))
        );
        TabularTableSnapshot liveSnap = new TabularTableSnapshot(
                snap.pluginId(), snap.projectId(), snap.tableId(), snap.tableName(), 3L, snap.updatedAt(),
                snap.columns(), snap.rows(), snap.cellsByKey(), liveEditedByLawyer, Map.of("rv:103:q1", 3L), snap.coverage());
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(liveSnap);

        TabularBatchEditService.UndoResult undoRes = service.undo("tabular-review", 1L, 7L, "tbl1", "b_old");
        assertEquals(0, undoRes.restoredEntries());
        assertEquals(0, undoRes.removedEntries());
        assertEquals(1, undoRes.skippedModifiedEntries(), "Subsequent lawyer edit must NOT be clobbered by undo");
    }

    @Test
    void yesnoReclassifyToCustomCategoryClearsStaleShortAndBatchShort() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);

        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "yesno", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = List.of(
                new TabularTableSnapshot.RowEntry(101L, "A.docx", "A.docx", "", 0, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(102L, "B.docx", "B.docx", "", 1, false, "read", 100, "", "")
        );
        Map<String, TabularTableSnapshot.EffectiveCell> cells = Map.of(
                "101:q1", new TabularTableSnapshot.EffectiveCell(101L, "q1", "是", "是", "", "clause", "edited", true, true, false, false, false, "none", "", List.of(), List.of(), "", ""),
                "102:q1", new TabularTableSnapshot.EffectiveCell(102L, "q1", "是", "是", "", "clause", "todo", false, false, false, true, false, "none", "", List.of(), List.of(), "", "")
        );
        Map<String, Map<String, Object>> rawRv = Map.of(
                "101:q1", new LinkedHashMap<>(Map.of("state", "edited", "short", "yes")),
                "102:q1", new LinkedHashMap<>(Map.of("batchShort", "yes", "batchValue", "是"))
        );
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                2, 2, 0, 0, 0, 0, 0, 2, 0, 1, 0, 0, 0, 0, 0, 0, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "审阅表", 1L, "2026-12-19T00:00:00Z",
                cols, rows, cells, rawRv, Map.of("rv:101:q1", 1L, "rv:102:q1", 1L), cov);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        TabularBatchEditService.PreviewResult pv = service.previewExplicitChanges(
                "tabular-review", 1L, 7L, "tbl1", "reclassify", "统一归类",
                List.of(
                        new TabularBatchEditService.ExplicitCellChange(101L, "q1", null, "需书面同意", "归类"),
                        new TabularBatchEditService.ExplicitCellChange(102L, "q1", null, "仅需通知", "归类")
                ), true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> setCaptor = ArgumentCaptor.forClass(Map.class);
        service.apply("tabular-review", 1L, 7L, "tbl1", pv.previewId(), true);
        verify(docs).patch(eq("tabular-review"), eq(1L), eq(7L), eq("tbl1"), setCaptor.capture(), isNull(), anyMap());

        @SuppressWarnings("unchecked")
        Map<String, Object> rv101 = (Map<String, Object>) setCaptor.getValue().get("rv:101:q1");
        assertNull(rv101.get("short"), "Stale short must be cleared when writing custom category on yesno column");
        assertEquals("需书面同意", rv101.get("value"));

        @SuppressWarnings("unchecked")
        Map<String, Object> rv102 = (Map<String, Object>) setCaptor.getValue().get("rv:102:q1");
        assertNull(rv102.get("batchShort"), "Stale batchShort must be cleared when writing custom category on yesno column");
        assertEquals("仅需通知", rv102.get("batchValue"));
    }

    @Test
    void p0_2_uncaps800RowCeilingReachesRow1999AndDisclosesMiddleBatchParseFailures() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "text", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = new java.util.ArrayList<>(2000);
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>(2000);
        for (int i = 1; i <= 2000; i++) {
            long fid = 100L + i;
            String fname = String.format("DOC-%04d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fname, fname, "", i - 1, false, "read", 100, "", ""));
            boolean soleTarget = (i == 1999);
            cells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1", soleTarget ? "需事先书面同意" : "无限制", "原抽取", "",
                    "clause", "todo", false, false, false, false, false,
                    "none", "", List.of(), List.of(), "", ""));
        }
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                2000, 2000, 0, 0, 0, 0, 0, 2000, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "2000行表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);
        com.checkba.service.ai.ChatModelFactory factory = Mockito.mock(com.checkba.service.ai.ChatModelFactory.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        java.util.concurrent.atomic.AtomicInteger writeBatchSeq = new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.chat.ChatLanguageModel writeModel = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            if (p.contains("Columns:\n")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"operation\":\"reclassify\",\"targetColIds\":[\"q1\"],\"categories\":[\"需同意\",\"无限制\"],\"criteria\":\"normalize\",\"summary\":\"归类\"}"));
            }
            int b = writeBatchSeq.incrementAndGet();
            if (b == 10) {
                // Inject malformed JSON on middle batch #10 (rows 361..400 -> 40 rows)
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("{BROKEN_JSON_BATCH_10"));
            }
            if (p.contains("fileId=2099")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "[{\"fileId\":2099,\"colId\":\"q1\",\"newValue\":\"需同意\",\"reason\":\"控制权变更需同意\"}]"));
            }
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("[]"));
        };
        when(factory.getAuxChatModel()).thenReturn(writeModel);

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, factory, null);
        TabularBatchEditService.PreviewResult pv = service.previewNaturalLanguage(
                "tabular-review", 1L, 7L, "tbl1", "归类控制权变更列", "reclassify", "q1", false, "zh-CN");

        assertEquals(2000, pv.totalCandidates());
        assertEquals(1960, pv.inspectedCount());
        assertEquals(40, pv.failedCount(), "Malformed middle batch must be disclosed as failedCount=40");
        assertEquals(0, pv.uninspectedCount());
        assertEquals(40, pv.failedRowIds().size(), "failedRowIds must list every row in the failed batch");
        assertEquals(1, pv.plannedEditCount());
        assertEquals(1, pv.changes().size());
        assertEquals(2099L, pv.changes().get(0).fileId(), "Must reach row #1,999 past the old 800-row ceiling");

        // Also verify NL filter on 2,000 rows reaches row #1,999 and distinguishes unknown/failed from non-matched
        java.util.concurrent.atomic.AtomicInteger filterBatchSeq = new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.chat.ChatLanguageModel filterModel = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            if (p.contains("Columns:\n")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"operation\":\"filter\",\"targetColIds\":[\"q1\"],\"criteria\":\"need consent\",\"summary\":\"筛选需同意\"}"));
            }
            int b = filterBatchSeq.incrementAndGet();
            if (b == 12) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("NOT_JSON"));
            }
            if (p.contains("fileId=2099")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"matchingFileIds\":[2099],\"riskFlags\":[],\"chip\":\"\",\"search\":\"\"}"));
            }
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                    "{\"matchingFileIds\":[],\"riskFlags\":[],\"chip\":\"\",\"search\":\"\"}"));
        };
        when(factory.getAuxChatModel()).thenReturn(filterModel);
        TabularBatchEditService.PreviewResult filterPv = service.previewNaturalLanguage(
                "tabular-review", 1L, 7L, "tbl1", "只看需书面同意的合同", "filter", "q1", false, "zh-CN");

        assertNotNull(filterPv.filterSpec());
        assertEquals(List.of("2099"), filterPv.filterSpec().matchingFileIds());
        assertEquals(2000, filterPv.filterSpec().totalCandidates());
        assertEquals(1960, filterPv.filterSpec().inspectedCount());
        assertEquals(40, filterPv.filterSpec().failedCount());
        assertEquals(40, filterPv.filterSpec().failedRowIds().size(), "NL filter must keep failed/unknown rows separate from non-matching");
    }

    @Test
    void p0_3_protectsAllFourLockStatesIncludingExplicitLockAndLockedAfterPreview() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "text", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = List.of(
                new TabularTableSnapshot.RowEntry(101L, "显式锁.docx", "显式锁.docx", "", 0, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(102L, "已确认.docx", "已确认.docx", "", 1, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(103L, "已修改.docx", "已修改.docx", "", 2, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(104L, "预览后加锁.docx", "预览后加锁.docx", "", 3, false, "read", 100, "", ""),
                new TabularTableSnapshot.RowEntry(105L, "未锁定.docx", "未锁定.docx", "", 4, false, "read", 100, "", "")
        );

        Map<String, TabularTableSnapshot.EffectiveCell> previewCells = new LinkedHashMap<>();
        previewCells.put("101:q1", new TabularTableSnapshot.EffectiveCell(101L, "q1", "原值", "原值", "", "clause", "todo", true, true, false, false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        previewCells.put("102:q1", new TabularTableSnapshot.EffectiveCell(102L, "q1", "原值", "原值", "", "clause", "confirmed", true, false, false, true, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        previewCells.put("103:q1", new TabularTableSnapshot.EffectiveCell(103L, "q1", "律师改值", "原值", "", "clause", "edited", true, false, true, false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        previewCells.put("104:q1", new TabularTableSnapshot.EffectiveCell(104L, "q1", "原值", "原值", "", "clause", "todo", false, false, false, false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        previewCells.put("105:q1", new TabularTableSnapshot.EffectiveCell(105L, "q1", "原值", "原值", "", "clause", "todo", false, false, false, false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));

        Map<String, Map<String, Object>> previewRv = new LinkedHashMap<>();
        previewRv.put("101:q1", new LinkedHashMap<>(Map.of("locked", true)));
        previewRv.put("102:q1", new LinkedHashMap<>(Map.of("state", "confirmed")));
        previewRv.put("103:q1", new LinkedHashMap<>(Map.of("state", "edited", "value", "律师改值")));

        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(5, 5, 0, 0, 0, 0, 0, 5, 1, 1, 0, 0, 0, 0, 0, 0, List.of());
        TabularTableSnapshot previewSnap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "锁测试表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, previewCells, previewRv, Map.of("rv:101:q1", 1L, "rv:102:q1", 1L, "rv:103:q1", 1L), cov);

        // Between preview and apply, lawyer explicitly locks cell 104:q1!
        Map<String, TabularTableSnapshot.EffectiveCell> applyCells = new LinkedHashMap<>(previewCells);
        applyCells.put("104:q1", new TabularTableSnapshot.EffectiveCell(104L, "q1", "原值", "原值", "", "clause", "todo", true, true, false, false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        Map<String, Map<String, Object>> applyRv = new LinkedHashMap<>(previewRv);
        applyRv.put("104:q1", new LinkedHashMap<>(Map.of("locked", true)));
        TabularTableSnapshot applySnap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "锁测试表", 2L, "2026-12-20T00:00:01Z",
                cols, rows, applyCells, applyRv, Map.of("rv:101:q1", 1L, "rv:102:q1", 1L, "rv:103:q1", 1L, "rv:104:q1", 2L), cov);

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(previewSnap, applySnap);

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        TabularBatchEditService.PreviewResult pv = service.previewExplicitChanges(
                "tabular-review", 1L, 7L, "tbl1", "reclassify", "归类测试",
                List.of(
                        new TabularBatchEditService.ExplicitCellChange(101L, "q1", null, "新归类", "r"),
                        new TabularBatchEditService.ExplicitCellChange(102L, "q1", null, "新归类", "r"),
                        new TabularBatchEditService.ExplicitCellChange(103L, "q1", null, "新归类", "r"),
                        new TabularBatchEditService.ExplicitCellChange(104L, "q1", null, "新归类", "r"),
                        new TabularBatchEditService.ExplicitCellChange(105L, "q1", null, "新归类", "r")
                ), false);

        assertEquals(3, pv.skippedLockedCount(), "Preview must skip (a) explicit lock, (b) confirmed, (c) edited");
        assertEquals(2, pv.affectedCells());

        TabularBatchEditService.ApplyResult applied = service.apply("tabular-review", 1L, 7L, "tbl1", pv.previewId(), false);
        assertEquals(1, applied.appliedCells(), "Apply must ONLY write unlocked cell 105");
        assertEquals(4, applied.skippedLockedCount(), "Apply must skip all 4 locked states including (d) locked after preview");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> setCaptor = ArgumentCaptor.forClass(Map.class);
        verify(docs).patch(eq("tabular-review"), eq(1L), eq(7L), eq("tbl1"), setCaptor.capture(), isNull(), anyMap());
        assertEquals(java.util.Set.of("rv:105:q1"), setCaptor.getValue().keySet());
    }

    @Test
    void p0_6_undoSkipsBatchCellConfirmedByLawyerAfterBatchApply() {
        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);

        TabularBatchSnapshot snapEntity = new TabularBatchSnapshot();
        snapEntity.setId("b_reclass");
        snapEntity.setPluginId("tabular-review");
        snapEntity.setProjectId(1L);
        snapEntity.setTableId("tbl1");
        snapEntity.setBeforeJson("{\"rv:103:q1\":null}");
        snapEntity.setUndone(false);
        when(repo.findByIdAndPluginIdAndProjectIdAndTableId("b_reclass", "tabular-review", 1L, "tbl1"))
                .thenReturn(Optional.of(snapEntity));

        TabularTableSnapshot base = buildSnapshot(false, false);
        Map<String, Map<String, Object>> liveAfterConfirm = new LinkedHashMap<>();
        liveAfterConfirm.put("103:q1", new LinkedHashMap<>(Map.of(
                "state", "confirmed",
                "batchValue", "统一归类值",
                "confirmedValue", "统一归类值",
                "confirmedFrom", "batch",
                "batch", Map.of("batchId", "b_reclass", "op", "reclassify")
        )));
        TabularTableSnapshot liveSnap = new TabularTableSnapshot(
                base.pluginId(), base.projectId(), base.tableId(), base.tableName(), 4L, base.updatedAt(),
                base.columns(), base.rows(), base.cellsByKey(), liveAfterConfirm, Map.of("rv:103:q1", 4L), base.coverage());
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(liveSnap);

        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, null, null);
        TabularBatchEditService.UndoResult undoRes = service.undo("tabular-review", 1L, 7L, "tbl1", "b_reclass");
        assertEquals(0, undoRes.restoredEntries());
        assertEquals(0, undoRes.removedEntries());
        assertEquals(1, undoRes.skippedModifiedEntries(), "Lawyer-confirmed batch value must NOT be undone");
    }

    @Test
    void p0_2_round2_rejectsMalformedJsonSchemasAndSupportsResumableOffsets() {
        List<TabularTableSnapshot.ColumnDef> cols = List.of(
                new TabularTableSnapshot.ColumnDef("q1", "控制权变更", "是否需同意", "text", 0, "")
        );
        List<TabularTableSnapshot.RowEntry> rows = new java.util.ArrayList<>(100);
        Map<String, TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>(100);
        for (int i = 1; i <= 100; i++) {
            long fid = 500L + i;
            String fname = String.format("SCHEMA-%03d.docx", i);
            rows.add(new TabularTableSnapshot.RowEntry(fid, fname, fname, "", i - 1, false, "read", 100, "", ""));
            cells.put(TabularTableSnapshot.cellKey(fid, "q1"), new TabularTableSnapshot.EffectiveCell(
                    fid, "q1", i == 90 ? "需书面同意" : "无限制", "原值", "", "clause", "todo",
                    false, false, false, false, false, "none", "", List.of(), List.of(), "", ""));
        }
        TabularTableSnapshot.CoverageAudit cov = new TabularTableSnapshot.CoverageAudit(
                100, 100, 0, 0, 0, 0, 0, 100, 0, 0, 0, 0, 0, 0, 0, 0, List.of());
        TabularTableSnapshot snap = new TabularTableSnapshot("tabular-review", 1L, "tbl1", "Schema表", 1L, "2026-12-20T00:00:00Z",
                cols, rows, cells, Map.of(), Map.of(), cov);

        TabularTableReaderService reader = Mockito.mock(TabularTableReaderService.class);
        PluginDocService docs = Mockito.mock(PluginDocService.class);
        TabularBatchSnapshotRepository repo = Mockito.mock(TabularBatchSnapshotRepository.class);
        com.checkba.service.ai.ChatModelFactory factory = Mockito.mock(com.checkba.service.ai.ChatModelFactory.class);
        when(reader.loadSnapshot("tabular-review", 1L, "tbl1")).thenReturn(snap);

        // 1. Filter: batch 1 returns `{}` (missing matchingFileIds array!) -> MUST fail (40 rows), NOT count as inspected
        java.util.concurrent.atomic.AtomicInteger filterBatch = new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.chat.ChatLanguageModel filterModel = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            if (p.contains("Columns:\n")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"operation\":\"filter\",\"targetColIds\":[\"q1\"],\"criteria\":\"c\",\"summary\":\"s\"}"));
            }
            int b = filterBatch.incrementAndGet();
            if (b == 1) return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("{}"));
            if (p.contains("fileId=590")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("{\"matchingFileIds\":[590]}"));
            }
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("{\"matchingFileIds\":[]}"));
        };
        when(factory.getAuxChatModel()).thenReturn(filterModel);
        TabularBatchEditService service = new TabularBatchEditService(reader, docs, repo, factory, null);

        TabularBatchEditService.PreviewResult filterPv = service.previewNaturalLanguage(
                "tabular-review", 1L, 7L, "tbl1", "筛选需同意", "filter", "q1", false, "zh-CN");
        assertEquals(100, filterPv.totalCandidates());
        assertEquals(60, filterPv.inspectedCount(), "Empty {} response missing matchingFileIds must NOT increment inspectedCount");
        assertEquals(40, filterPv.failedCount(), "Empty {} response must mark all 40 rows failed/unknown");
        assertEquals(40, filterPv.failedRowIds().size());
        assertEquals(List.of("590"), filterPv.filterSpec().matchingFileIds());

        // 2. Write: batch 1 returns `[{}]` (missing fileId/newValue!) -> MUST fail (40 rows); also test startOffset/maxRowsToInspect + nextOffset
        java.util.concurrent.atomic.AtomicInteger writeBatch = new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.chat.ChatLanguageModel writeModel = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            if (p.contains("Columns:\n")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"operation\":\"reclassify\",\"targetColIds\":[\"q1\"],\"categories\":[\"需同意\"],\"criteria\":\"c\",\"summary\":\"s\"}"));
            }
            int b = writeBatch.incrementAndGet();
            if (b == 1) return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("[{}]"));
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("[]"));
        };
        when(factory.getAuxChatModel()).thenReturn(writeModel);

        TabularBatchEditService.PreviewResult slicedPv = service.previewNaturalLanguage(
                "tabular-review", 1L, 7L, "tbl1", "归类", "reclassify", "q1", false, "zh-CN", 0, 80);
        assertEquals(100, slicedPv.totalCandidates());
        assertEquals(40, slicedPv.inspectedCount(), "[{}] malformed batch must NOT count as inspected");
        assertEquals(40, slicedPv.failedCount(), "[{}] malformed batch must mark 40 rows failed");
        assertEquals(20, slicedPv.uninspectedCount(), "Bounded slice 0..80 of 100 must report 20 uninspected rows");
        assertEquals(80, slicedPv.nextOffset(), "Bounded slice must return resumable nextOffset=80");
        assertEquals(80, slicedPv.toMap().get("nextOffset"));

        // 3. Flag operation: invalid colId OR invalid nonempty flag ("bogus_flag") must fail batch instead of clearing risk flags
        java.util.concurrent.atomic.AtomicInteger flagBatch = new java.util.concurrent.atomic.AtomicInteger();
        dev.langchain4j.model.chat.ChatLanguageModel flagModel = messages -> {
            String p = messages.get(messages.size() - 1).toString();
            if (p.contains("Columns:\n")) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "{\"operation\":\"flag\",\"targetColIds\":[\"q1\"],\"targetFlag\":\"red\",\"criteria\":\"c\",\"summary\":\"s\"}"));
            }
            int b = flagBatch.incrementAndGet();
            if (b == 1) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "[{\"fileId\":501,\"colId\":\"q1\",\"flag\":\"bogus_flag\",\"reason\":\"bad\"}]"));
            }
            if (b == 2) {
                return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from(
                        "[{\"fileId\":541,\"colId\":\"nonexistent_col\",\"flag\":\"red\",\"reason\":\"bad\"}]"));
            }
            return dev.langchain4j.model.output.Response.from(dev.langchain4j.data.message.AiMessage.from("[]"));
        };
        when(factory.getAuxChatModel()).thenReturn(flagModel);
        TabularBatchEditService.PreviewResult flagPv = service.previewNaturalLanguage(
                "tabular-review", 1L, 7L, "tbl1", "标红", "flag", "q1", false, "zh-CN");
        assertEquals(20, flagPv.inspectedCount(), "Batches with invalid flag token or invalid colId must NOT count as inspected");
        assertEquals(80, flagPv.failedCount(), "Both invalid batches (40+40=80 rows) must be disclosed as failedCount");
        assertEquals(0, flagPv.changes().size(), "Invalid flag token must NEVER silently normalize to none and emit a clear edit");
    }
}
