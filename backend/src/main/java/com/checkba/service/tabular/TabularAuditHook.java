// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionRun;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Optional hook between {@code ExtractionRunService} and Tabular Review collaboration
 * (dev-board#2558): enforces explicit cell locks server-side and records immutable AI
 * extraction / rerun audit events.
 */
public interface TabularAuditHook {

    record ExtractedCellEvent(String columnId, boolean rerun, String oldValue, String newValue, String basis, String sourceVersion) {
        public ExtractedCellEvent(String columnId, boolean rerun, String oldValue, String newValue, String basis) {
            this(columnId, rerun, oldValue, newValue, basis, null);
        }
    }

    /** Returns {@code "fileId:columnId"} keys explicitly locked by a lawyer on this table. */
    Set<String> lockedCellKeys(String pluginId, Long projectId, String tableRef, Collection<Long> fileIds);

    /** Records append-only AI extraction / rerun audit entries after cells finish saving. */
    void onCellsExtracted(ExtractionRun run, Long fileId, List<ExtractedCellEvent> events);

    default void onRunCompleted(ExtractionRun run) {}
}
