// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.model.entity.Project;
import com.checkba.service.ProjectService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 助理自有工作区不能当项目删（dev-board#2588）；普通项目照旧。 */
class ProjectControllerDeleteAssistantWorkspaceTest {

    @Test
    void anAssistantsWorkspaceIsNotDeletedAsAProject() {
        ProjectService projects = mock(ProjectService.class);
        Project p = new Project();
        p.setId(5L);
        p.setUserId(1L);
        p.setProjectType(Project.ASSISTANT);
        when(projects.getProject(5L)).thenReturn(p);
        ProjectController controller = new ProjectController(projects, null, null, null);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> controller.deleteProject(5L, "s"));
            assertTrue(e.getMessage().contains("请删除助理"), e.getMessage());
            verify(projects, never()).deleteProject(any());
            p.setProjectType("LITIGATION");
            controller.deleteProject(5L, "s");
            verify(projects).deleteProject(5L);
        }
    }

    /** 插件存的那一份还没清掉时，回执里说明，界面据此告诉用户（dev-board#3032）。 */
    @Test
    void theAnswerSaysWhenPluginFilesAreStillThere() {
        ProjectService projects = mock(ProjectService.class);
        Project p = new Project();
        p.setId(5L);
        p.setUserId(1L);
        p.setProjectType("LITIGATION");
        when(projects.getProject(5L)).thenReturn(p);
        ProjectController controller = new ProjectController(projects, null, null, null);
        var cleanups = mock(com.checkba.service.ProjectCleanupService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "cleanups", cleanups);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            assertEquals(java.util.Map.of("pluginFilesLater", false), controller.deleteProject(5L, "s").get("data"));
            when(cleanups.pluginFilesLeft(5L)).thenReturn(true);
            var answer = controller.deleteProject(5L, "s");
            assertEquals(0, answer.get("code"));
            assertEquals(java.util.Map.of("pluginFilesLater", true), answer.get("data"));
        }
    }
}
