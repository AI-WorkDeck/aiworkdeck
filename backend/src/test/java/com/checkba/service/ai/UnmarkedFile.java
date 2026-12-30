// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;

import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The open document of a test needs a record: a file without one counts as kept from the AI (dev-board#2801). */
final class UnmarkedFile {
    private UnmarkedFile() {}

    static ProjectFileService in(Long projectId, Long fileId, String name) {
        ProjectFile file = new ProjectFile();
        file.setId(fileId);
        file.setProjectId(projectId);
        file.setName(name);
        ProjectFileService files = mock(ProjectFileService.class);
        when(files.findFile(fileId)).thenReturn(Optional.of(file));
        return files;
    }
}
