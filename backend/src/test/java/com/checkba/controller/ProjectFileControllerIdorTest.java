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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

/**
 * 锁定 ProjectFileController 的越权(IDOR)防护：
 * 用户是 URL 中 projectId 的成员，但传入他人项目的 fileId 时必须被拒绝。
 */
@ExtendWith(MockitoExtension.class)
class ProjectFileControllerIdorTest {

    @Mock
    private ProjectFileService projectFileService;
    @Mock
    private ProjectMemberService projectMemberService;
    @Mock
    private FileTagService fileTagService;

    @Mock private com.checkba.service.ProjectFileAccessService fileAccess;

    @Mock private com.checkba.service.ProjectFilePdfService projectFilePdfService;

    @InjectMocks
    private ProjectFileController controller;

    @Test
    void renameRejectsFileFromAnotherProject() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("sess")).thenReturn(1L);
            // 用户是项目 1 的合法成员
            when(projectMemberService.hasReadPermission(1L, 1L)).thenReturn(true);
            when(fileAccess.isClient(1L, 1L)).thenReturn(false);
            when(projectMemberService.hasWritePermission(1L, 1L)).thenReturn(true);
            // 但目标文件属于项目 999
            ProjectFile foreign = new ProjectFile();
            foreign.setId(50L);
            foreign.setProjectId(999L);
            when(projectFileService.getFile(50L)).thenReturn(foreign);

            ProjectFileController.RenameRequest req = new ProjectFileController.RenameRequest();
            req.setName("hacked");

            assertThrows(IllegalArgumentException.class,
                    () -> controller.rename(1L, 50L, req, "sess"));
            // 校验失败后不得真正执行重命名
            verify(projectFileService, never()).rename(anyLong(), anyString(), anyLong());
        }
    }

    @Test
    void renameAllowsFileWithinSameProject() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("sess")).thenReturn(1L);
            when(projectMemberService.hasReadPermission(1L, 1L)).thenReturn(true);
            when(fileAccess.isClient(1L, 1L)).thenReturn(false);
            when(projectMemberService.hasWritePermission(1L, 1L)).thenReturn(true);
            ProjectFile own = new ProjectFile();
            own.setId(50L);
            own.setProjectId(1L);
            when(projectFileService.getFile(50L)).thenReturn(own);

            ProjectFileController.RenameRequest req = new ProjectFileController.RenameRequest();
            req.setName("ok");

            controller.rename(1L, 50L, req, "sess");
            verify(projectFileService).rename(50L, "ok", 1L);
        }
    }

    /** 合并进度与合并本身同一道门（dev-board#2485）：未登录、非成员、只读成员都读不到。 */
    @Test
    void mergeProgressNeedsWriteAccess() {
        controller.setProjectFilePdfServiceForTest(projectFilePdfService);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            assertThrows(com.checkba.exception.UnauthorizedException.class, () -> controller.mergeToPdfProgress(1L, "p1", null));

            auth.when(() -> AuthController.getUserIdFromSession("sess")).thenReturn(1L);
            when(projectMemberService.hasReadPermission(1L, 1L)).thenReturn(false);
            assertThrows(IllegalArgumentException.class, () -> controller.mergeToPdfProgress(1L, "p1", "sess"));

            when(projectMemberService.hasReadPermission(1L, 1L)).thenReturn(true);
            when(fileAccess.isClient(1L, 1L)).thenReturn(false);
            when(projectMemberService.hasWritePermission(1L, 1L)).thenReturn(false);
            assertThrows(IllegalArgumentException.class, () -> controller.mergeToPdfProgress(1L, "p1", "sess"));
            verifyNoInteractions(projectFilePdfService);

            when(projectMemberService.hasWritePermission(1L, 1L)).thenReturn(true);
            when(projectFilePdfService.mergeProgress(1L, "p1", 1L)).thenReturn(2);
            assertEquals(java.util.Map.of("current", 2), controller.mergeToPdfProgress(1L, "p1", "sess").get("data"));
        }
    }
}
