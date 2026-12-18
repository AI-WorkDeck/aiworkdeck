// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.UserSessionService;
import com.checkba.service.file.PdfQuoteLocatorTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** pdf-locate 的闸门（dev-board#2506）：登录、项目归属、读权限、只收 PDF、引文长度。 */
class ProjectFilePdfLocateControllerTest {
    ProjectFileService files = mock(ProjectFileService.class);
    ProjectFileAccessService access = mock(ProjectFileAccessService.class);
    ProjectFilePdfLocateController controller = new ProjectFilePdfLocateController(files, access);

    @BeforeEach
    void setUp() {
        AuthController.registerLocalIdentityService(new LocalIdentityService(null, null, null, null, false));
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.resolveUserId("sess")).thenReturn(5L);
        AuthController.registerUserSessionService(sessions);
    }

    static ProjectFile file(long id, long projectId, String name) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(projectId);
        f.setName(name);
        return f;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(Map<String, Object> res) { return (Map<String, Object>) res.get("data"); }

    @Test void requiresSignIn() throws Exception {
        assertThrows(UnauthorizedException.class, () -> controller.locate(1L, 2L, "q", null, null, null));
        verifyNoInteractions(files, access);
    }

    @Test void rejectsMissingAndOverlongQuoteBeforeReadingTheFile() {
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "  ", null, null, "sess"));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "x".repeat(501), null, null, "sess"));
        verifyNoInteractions(files, access);
    }

    @Test void rejectsFileFromAnotherProjectDeletedOrFolder() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 999L, "a.pdf")));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
        ProjectFile deleted = file(3L, 1L, "a.pdf"); deleted.setIsDeleted(true);
        when(files.findFile(3L)).thenReturn(Optional.of(deleted));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 3L, "q", null, null, "sess"));
        ProjectFile folder = file(4L, 1L, "dir.pdf"); folder.setIsFolder(true);
        when(files.findFile(4L)).thenReturn(Optional.of(folder));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 4L, "q", null, null, "sess"));
        when(files.findFile(5L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 5L, "q", null, null, "sess"));
        verify(files, never()).getFileBytes(anyLong());
    }

    @Test void readPermissionIsEnforcedBeforeBytesAreRead() throws Exception {
        ProjectFile f = file(2L, 1L, "a.pdf");
        when(files.findFile(2L)).thenReturn(Optional.of(f));
        doThrow(new ProjectFileAccessService.FileAccessDeniedException()).when(access).requireRead(f, 5L);
        assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
        verify(files, never()).getFileBytes(anyLong());
    }

    @Test void onlyPdf() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "a.docx")));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
        verify(files, never()).getFileBytes(anyLong());
    }

    @Test void foundAndNotFound() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "Contract.PDF")));
        when(files.getFileBytes(2L)).thenReturn(PdfQuoteLocatorTest.pdf(List.of(List.of("Cover"), List.of("Clause 4.1 governs payment."))));
        Map<String, Object> hit = data(controller.locate(1L, 2L, " Clause 4.1 ", null, null, "sess"));
        assertEquals(true, hit.get("found"));
        assertEquals(2, hit.get("page"));
        assertEquals(1, ((List<?>) hit.get("rects")).size());
        Map<String, Object> miss = data(controller.locate(1L, 2L, "arbitration", null, null, "sess"));
        assertEquals(false, miss.get("found"));
        assertNull(miss.get("page"));
        verify(access, times(2)).requireRead(any(), eq(5L));
    }

    @Test void unreadablePdfIsAnErrorNotAMiss() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "a.pdf")));
        when(files.getFileBytes(2L)).thenReturn("not a pdf".getBytes());
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
    }
}
