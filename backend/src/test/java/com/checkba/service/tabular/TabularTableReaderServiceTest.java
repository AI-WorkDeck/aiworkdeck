// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TabularTableReaderServiceTest {
    @Test void persistedPlaybookStalenessAppearsInAuthoritativeSnapshot() {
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
