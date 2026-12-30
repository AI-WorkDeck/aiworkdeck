// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.ProjectFile;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssignmentRunFilesTest {
    /** dev-board#2801 */
    @Test
    void aRunLeavesOutAFileKeptFromTheAi() {
        ProjectFile f = new ProjectFile();
        f.setId(1L); f.setName("a.docx"); f.setFilePath("projects/1/a.docx"); f.setIsFolder(false);
        assertFalse(AssignmentRunFiles.excluded(f, Set.of()));
        f.setAiBlocked(true);
        assertTrue(AssignmentRunFiles.excluded(f, Set.of()));
        f.setAiBlocked(false);
        assertFalse(AssignmentRunFiles.excluded(f, Set.of()));
    }
}
