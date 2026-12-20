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
}
