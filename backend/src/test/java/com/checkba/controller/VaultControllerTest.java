// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.vault.VaultService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class VaultControllerTest {

    @Test
    void malformedNumbersAreBadRequestsNotServerErrors() {
        assertEquals(42L, VaultController.parseLong(" 42 "));
        for (String bad : new String[]{null, "", "abc", "1.5", "99999999999999999999"}) {
            VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> VaultController.parseLong(bad));
            assertEquals("invalid_request", e.code());
        }
    }

    /** dev-board#2588: a file an assistant wrote is saved without naming its hidden workspace; a matter's file keeps its place. */
    @Test
    void theSourceNamesTheMatterButNeverAnAssistantsHiddenWorkspace() {
        ProjectRepository projects = mock(ProjectRepository.class);
        for (String type : new String[]{Project.ASSISTANT, "BLANK"}) {
            Project p = new Project();
            p.setId("BLANK".equals(type) ? 2L : 1L);
            p.setName("BLANK".equals(type) ? "甲案" : "助理工作区");
            p.setProjectType(type);
            when(projects.findById(p.getId())).thenReturn(Optional.of(p));
        }
        VaultController vault = new VaultController(null, null, null, mock(ProjectFileRepository.class), null, null, null, null, null, projects, null);
        ProjectFile file = new ProjectFile();
        file.setName("回函.docx");
        file.setProjectId(1L);
        assertEquals("回函.docx", ReflectionTestUtils.invokeMethod(vault, "sourceLabel", file));
        file.setProjectId(2L);
        assertEquals("甲案 / 回函.docx", ReflectionTestUtils.invokeMethod(vault, "sourceLabel", file));
    }

    /** dev-board#2669: whether client names must go is decided for the knowledge base the note is saved to, not for the one before. */
    @Test
    void aFileIsNotSavedToATeamJoinedWhileItWasBeingPrepared() throws Exception {
        VaultService vault = mock(VaultService.class);
        when(vault.selectionNumber()).thenReturn(1L);
        when(vault.whileSelected(eq(1L), any())).thenThrow(new VaultService.VaultException("vault_changed", "changed"));
        ProjectFile file = new ProjectFile();
        file.setId(5L);
        file.setName("合同.docx");
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findById(5L)).thenReturn(Optional.of(file));
        var access = mock(com.checkba.service.ProjectFileAccessService.class);
        when(access.canRead(any(), any())).thenReturn(true);
        var converter = mock(com.checkba.service.vault.VaultDocumentConverter.class);
        when(converter.toMarkdown(file)).thenReturn("正文");
        var review = mock(com.checkba.service.vault.VaultReviewService.class);
        when(review.team()).thenReturn(new com.checkba.service.vault.VaultReviewService.Team(false, "", "", 1, null, null, null));
        when(review.savedProps(any(), any(), any(), any(), anyBoolean())).thenReturn(java.util.Map.of());
        VaultController controller = new VaultController(vault, null, converter, files, access, null, null, review,
                mock(com.checkba.service.vault.VaultAskService.class), mock(ProjectRepository.class), null);
        ReflectionTestUtils.setField(controller, "localMode", true);
        try (var session = mockStatic(AuthController.class)) {
            session.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(1L);
            var answer = controller.importFile("s", java.util.Map.of("fileId", "5", "name", "合同"));
            assertTrue(String.valueOf(answer.getBody()).contains("vault_changed"), String.valueOf(answer.getBody()));
        }
        verify(vault, never()).createUnique(any(), any(), any());
    }
}
