// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/** 附在对话里的文件清单：到点运行写出的文件不列，挪出 AI 助手文件夹以后也不列。 */
@ExtendWith(MockitoExtension.class)
class ProjectFileServiceAiReadableListTest {

    @Mock
    private ProjectFileRepository projectFileRepository;

    @InjectMocks
    private ProjectFileService projectFileService;

    @Test
    void filesWrittenByARunAreNotListedEvenAfterBeingMoved() {
        when(projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(88L)).thenReturn(List.of(
                file(1L, "欠租明细.docx", null),
                file(2L, "挪出来的催款函草稿.docx", "{\"origin\":\"assignment\",\"assignmentId\":3,\"runId\":55}"),
                file(3L, "律师自己的文件.docx", "{\"origin\":\"upload\"}")));
        assertEquals(List.of(1L, 3L), projectFileService.listAiReadableFiles(88L).stream().map(ProjectFile::getId).toList());
    }

    private static ProjectFile file(long id, String name, String meta) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(88L);
        f.setName(name);
        f.setFileType("docx");
        f.setMetaJson(meta);
        return f;
    }
}
