// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.UserSessionService;
import com.checkba.service.file.PdfQuoteLocator;
import com.checkba.service.file.PdfQuoteLocatorTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** pdf-locate 的闸门（dev-board#2506）：登录、项目归属、读权限、只收 PDF、引文长度、文件大小、结果缓存。 */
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

    @Test void missingAndDeniedAreIndistinguishable() throws Exception {
        when(files.findFile(5L)).thenReturn(Optional.empty());
        Exception missing = assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> controller.locate(1L, 5L, "q", null, null, "sess"));
        when(files.findFile(6L)).thenReturn(Optional.of(file(6L, 999L, "a.pdf")));
        Exception otherProject = assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> controller.locate(1L, 6L, "q", null, null, "sess"));
        ProjectFile f = file(2L, 1L, "a.pdf");
        when(files.findFile(2L)).thenReturn(Optional.of(f));
        doThrow(new ProjectFileAccessService.FileAccessDeniedException()).when(access).requireRead(f, 5L);
        Exception denied = assertThrows(ProjectFileAccessService.FileAccessDeniedException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
        assertEquals(denied.getMessage(), missing.getMessage());
        assertEquals(denied.getMessage(), otherProject.getMessage());
    }

    @Test void oversizedPdfIsRejectedBeforeReadingBytes() throws Exception {
        ProjectFile big = file(2L, 1L, "big.pdf");
        big.setFileSize(ProjectFilePdfLocateController.MAX_PDF_BYTES + 1);
        when(files.findFile(2L)).thenReturn(Optional.of(big));
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
        verify(files, never()).getFileBytes(anyLong());
    }

    @Test void resultsAreCachedPerFileVersionAndStayCorrect() throws Exception {
        ProjectFile f = file(2L, 1L, "a.pdf");
        f.setUpdatedAt(LocalDateTime.of(2026, 12, 18, 9, 0));
        when(files.findFile(2L)).thenReturn(Optional.of(f));
        when(files.getFileBytes(2L)).thenReturn(PdfQuoteLocatorTest.pdf(List.of(List.of("Cover"), List.of("Clause 4.1 governs payment."))));
        Map<String, Object> a = data(controller.locate(1L, 2L, "Clause 4.1", null, null, "sess"));
        Map<String, Object> b = data(controller.locate(1L, 2L, "Clause 4.1", null, null, "sess"));
        assertEquals(a, b);
        assertEquals(2, b.get("page"));
        verify(files, times(1)).getFileBytes(2L);
        verify(access, times(2)).requireRead(any(), eq(5L)); // 命中缓存也先过读权限
        // 另一条引文不是同一个键
        assertEquals(false, data(controller.locate(1L, 2L, "arbitration", null, null, "sess")).get("found"));
        verify(files, times(2)).getFileBytes(2L);
        // 文件改过（更新时间变了）：重新读，结果跟着新内容走
        f.setUpdatedAt(LocalDateTime.of(2026, 12, 18, 10, 0));
        when(files.getFileBytes(2L)).thenReturn(PdfQuoteLocatorTest.pdf(List.of(List.of("Clause 4.1 governs payment."))));
        Map<String, Object> c = data(controller.locate(1L, 2L, "Clause 4.1", null, null, "sess"));
        assertEquals(1, c.get("page"));
        verify(files, times(3)).getFileBytes(2L);
    }

    @Test void pdfWithoutTextLayerSaysSo() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "scan.pdf")));
        when(files.getFileBytes(2L)).thenReturn(PdfQuoteLocatorTest.pdf(List.of(List.of())));
        Map<String, Object> d = data(controller.locate(1L, 2L, "anything", null, null, "sess"));
        assertEquals(false, d.get("found"));
        assertEquals(false, d.get("hasText"));
        when(files.findFile(3L)).thenReturn(Optional.of(file(3L, 1L, "text.pdf")));
        when(files.getFileBytes(3L)).thenReturn(PdfQuoteLocatorTest.pdf(List.of(List.of("Only this sentence."))));
        Map<String, Object> t = data(controller.locate(1L, 3L, "anything", null, null, "sess"));
        assertEquals(false, t.get("found"));
        assertEquals(true, t.get("hasText"));
    }

    @Test void libraryRuntimeErrorsDoNotLeakTheirMessage() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "a.pdf")));
        when(files.getFileBytes(2L)).thenReturn(new byte[] {1, 2, 3});
        try (MockedStatic<PdfQuoteLocator> locator = mockStatic(PdfQuoteLocator.class)) {
            locator.when(() -> PdfQuoteLocator.locate(any(byte[].class), anyString(), any(), any()))
                    .thenThrow(new IllegalArgumentException("internal pdfbox detail /tmp/x"));
            Exception e = assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
            assertFalse(e.getMessage().contains("pdfbox"), e.getMessage());
        }
    }

    @Test void unreadablePdfIsAnErrorNotAMiss() throws Exception {
        when(files.findFile(2L)).thenReturn(Optional.of(file(2L, 1L, "a.pdf")));
        when(files.getFileBytes(2L)).thenReturn("not a pdf".getBytes());
        assertThrows(IllegalArgumentException.class, () -> controller.locate(1L, 2L, "q", null, null, "sess"));
    }
}
