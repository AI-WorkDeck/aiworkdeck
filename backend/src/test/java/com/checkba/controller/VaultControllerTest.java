// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import java.util.Map;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.mockito.MockedStatic;
import com.checkba.service.vault.VaultReviewService;
import com.checkba.service.vault.VaultLocalAiFolders;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.vault.VaultService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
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
