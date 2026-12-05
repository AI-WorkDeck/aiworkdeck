// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.FileTagService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * dev-board#1910：用户在工作台里「新建空白 Word」（不带文件大小 = 不是上传、不是导入）记一笔来源
 * {"origin":"blank"}，编辑器据此对作者本人不开修订记录。上传 / 导入 / 截图等带大小的创建、
 * 非 Word 文件一律不记——那些是别人的或带内容来的文档，修订照旧默认开。
 */
@ExtendWith(MockitoExtension.class)
class ProjectFileControllerBlankDraftTest {

    @Mock private ProjectFileService projectFileService;
    @Mock private ProjectMemberService projectMemberService;
    @Mock private FileTagService fileTagService;
    @Mock private com.checkba.service.quota.StageQuotaService stageQuotaService;
    @Mock private com.checkba.service.ProjectFileAccessService fileAccess;

    @InjectMocks
    private ProjectFileController controller;

    private ProjectFile create(String name, String type, Long size) {
        lenient().when(projectMemberService.hasReadPermission(1L, 7L)).thenReturn(true);
        lenient().when(fileAccess.isClient(1L, 7L)).thenReturn(false);
        lenient().when(projectMemberService.hasWritePermission(1L, 7L)).thenReturn(true);
        ProjectFile created = new ProjectFile();
        created.setId(55L);
        created.setProjectId(1L);
        created.setName(name);
        created.setFileType(type);
        created.setUserId(7L);
        when(projectFileService.createFile(eq(1L), any(), eq(name), eq(type), eq(size), any(), any(), eq(7L))).thenReturn(created);
        ProjectFileController.CreateFileRequest req = new ProjectFileController.CreateFileRequest();
        req.setName(name);
        req.setFileType(type);
        req.setFileSize(size);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("sess")).thenReturn(7L);
            return controller.createFile(1L, req, "sess");
        }
    }

    @Test
    void blankWordDocumentIsMarkedAsTheAuthorsOwnDraft() {
        ProjectFile created = create("Untitled document.docx", "docx", null);
        verify(projectFileService).markBlankDraft(created);
    }

    @Test
    void uploadsSpreadsheetsAndLegacyDocAreNotMarked() {
        create("对方来稿.docx", "docx", 20480L);
        create("台账.xlsx", "xlsx", null);
        create("旧稿.doc", "doc", null);
        verify(projectFileService, never()).markBlankDraft(any());
    }
}
