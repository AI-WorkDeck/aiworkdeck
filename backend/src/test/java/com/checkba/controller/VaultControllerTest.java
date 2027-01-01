// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.vault.VaultLocalAiFolders;
import com.checkba.service.vault.VaultReviewService;
import com.checkba.service.vault.VaultService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        VaultController vault = new VaultController(null, null, null, mock(ProjectFileRepository.class), null, null, null, null, null, projects, null, null, null);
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
        when(review.savedProps(any(), any(), any(), any(), any(), anyBoolean())).thenReturn(java.util.Map.of());
        VaultController controller = new VaultController(vault, null, converter, files, access, null, null, review,
                mock(com.checkba.service.vault.VaultAskService.class), mock(ProjectRepository.class), null,
                mock(com.checkba.service.vault.VaultAiMarks.class), mock(com.checkba.service.mobile.ProjectCatalogService.class));
        ReflectionTestUtils.setField(controller, "localMode", true);
        try (var session = mockStatic(AuthController.class)) {
            session.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(1L);
            var answer = controller.importFile("s", java.util.Map.of("fileId", "5", "name", "合同"));
            assertTrue(String.valueOf(answer.getBody()).contains("vault_changed"), String.valueOf(answer.getBody()));
        }
        verify(vault, never()).createUnique(any(), any(), any());
    }

    /** dev-board#2018: POST /api/vault/save strips leading blank lines before adding frontmatter and writing to the vault. */
    @Test
    void saveEndpointStripsLeadingBlankLinesBeforeWriting() throws Exception {
        VaultService vaultService = mock(VaultService.class);
        VaultReviewService reviewService = mock(VaultReviewService.class);
        Map<String, String> props = new LinkedHashMap<>();
        props.put("status", "pending");
        when(reviewService.savedProps(any(), isNull(), isNull(), isNull(), isNull(), eq(false))).thenReturn(props);
        when(vaultService.createUnique(anyString(), anyString(), anyString()))
                .thenReturn(new VaultService.Entry("AI笔记/回答.md", "回答.md", false, 0L, 0L));

        VaultController controller = new VaultController(
                vaultService, null, null, null, null, null, null, reviewService, null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "localMode", true);

        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(7L);
            var response = controller.save("session", Map.of(
                    "folder", "AI笔记",
                    "name", "回答",
                    "markdown", "\n\r\n   \n# 标题\n\n正文内容\n"));
            assertEquals(200, response.getStatusCode().value());
        }

        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(vaultService).createUnique(eq("AI笔记"), eq("回答"), written.capture());
        assertEquals("---\nstatus: \"pending\"\n---\n# 标题\n\n正文内容\n", written.getValue(),
                "Saved note body must not start with a blank line after frontmatter");
    }

    /** dev-board#3009: in a team only an administrator decides which folders cloud AI may read. */
    @Test
    void onlyATeamAdministratorChangesTheFoldersForLocalAi() throws Exception {
        VaultReviewService review = mock(VaultReviewService.class);
        VaultLocalAiFolders folders = mock(VaultLocalAiFolders.class);
        var state = new VaultLocalAiFolders.State(List.of("Matters"), List.of(), List.of(), false, false);
        when(folders.state()).thenReturn(state);
        when(folders.set("Matters", true)).thenReturn(state);
        VaultController vault = new VaultController(null, null, null, null, null, null, null, review, null, null, null, null, null);
        ReflectionTestUtils.setField(vault, "localMode", true);
        ReflectionTestUtils.setField(vault, "localAiFolders", folders);
        Map<String, Object> on = Map.of("folder", "Matters", "on", true);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            when(review.team()).thenReturn(new VaultReviewService.Team(true, "T", "F", 2, "member", "u", "U"));
            assertEquals("forbidden", vault.setLocalAiFolder("s", on).getBody().get("error"));
            assertEquals(false, ((Map<?, ?>) vault.localAiFolders("s").getBody().get("data")).get("canChange"));
            verify(folders, never()).set(anyString(), anyBoolean());
            verify(folders, never()).rewrite(anyBoolean());

            // Only this computer's own memory is damaged: any member may clear it, and the team's list stays as it is
            var forgotten = new VaultLocalAiFolders.State(List.of(), List.of(), List.of(), true, false);
            var damaged = new VaultLocalAiFolders.State(List.of(), List.of(), List.of(), true, true);
            when(folders.rewrite(false)).thenReturn(state);
            when(folders.state()).thenReturn(damaged);
            assertEquals("forbidden", vault.setLocalAiFolder("s", Map.of("rewrite", true)).getBody().get("error"));
            assertEquals(false, ((Map<?, ?>) vault.localAiFolders("s").getBody().get("data")).get("canRewrite"));
            when(folders.state()).thenReturn(forgotten);
            assertEquals(true, ((Map<?, ?>) vault.localAiFolders("s").getBody().get("data")).get("canRewrite"));
            assertEquals(0, vault.setLocalAiFolder("s", Map.of("rewrite", true)).getBody().get("code"));
            verify(folders, never()).rewrite(true);

            when(review.team()).thenReturn(new VaultReviewService.Team(true, "T", "F", 2, "admin", "u", "U"));
            assertEquals(0, vault.setLocalAiFolder("s", on).getBody().get("code"));
            assertEquals("invalid_request", vault.setLocalAiFolder("s", Map.of("folder", "Matters", "on", "yes")).getBody().get("error"));
            assertEquals(HttpStatus.UNAUTHORIZED, vault.setLocalAiFolder(null, on).getStatusCode());
            verify(folders, times(1)).set("Matters", true);
        }
    }
}
