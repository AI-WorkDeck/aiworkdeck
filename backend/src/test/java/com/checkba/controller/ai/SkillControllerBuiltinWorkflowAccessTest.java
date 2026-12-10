// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.exception.UnauthorizedException;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.skill.BuiltinWorkflowVersionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * S9b tier 4: built-in workflow versions are per user, but a projectId writes that project's selection.
 * Anonymous callers and non-members must not reach the service (server mode).
 */
class SkillControllerBuiltinWorkflowAccessTest {

    private final BuiltinWorkflowVersionService workflows = mock(BuiltinWorkflowVersionService.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private SkillController controller;

    @BeforeEach
    void setUp() {
        controller = new SkillController(null, null, null, null, null, null);
        controller.setBuiltinWorkflowVersionService(workflows);
        controller.setProjectMemberService(members);
        when(members.hasReadPermission(5L, 2L)).thenReturn(true);
        when(members.hasWritePermission(5L, 2L)).thenReturn(true);
    }

    private static MockedStatic<AuthController> session(Long userId) {
        MockedStatic<AuthController> auth = mockStatic(AuthController.class);
        auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(userId);
        return auth;
    }

    private int[] allFour(String projectId) {
        var save = new BuiltinWorkflowVersionService.SaveVersionRequest();
        save.setProjectId(projectId);
        var select = new BuiltinWorkflowVersionService.SelectVersionRequest();
        select.setProjectId(projectId);
        select.setVersionId("default");
        return new int[] {
                controller.listBuiltinWorkflows(projectId, "s").getStatusCode().value(),
                controller.saveBuiltinWorkflowVersion("legal-research", null, save, "s").getStatusCode().value(),
                controller.selectBuiltinWorkflowVersion("legal-research", null, select, "s").getStatusCode().value(),
                controller.deleteBuiltinWorkflowVersion("legal-research", "v_1", projectId,
                        projectId == null ? Map.of() : Map.of("projectId", projectId), "s").getStatusCode().value(),
        };
    }

    @Test
    void anonymousIsRefusedEverywhere() {
        try (var auth = session(null)) {
            for (String projectId : new String[] {null, "5"}) {
                var save = new BuiltinWorkflowVersionService.SaveVersionRequest();
                save.setProjectId(projectId);
                var select = new BuiltinWorkflowVersionService.SelectVersionRequest();
                select.setProjectId(projectId);
                // GlobalExceptionHandler turns this into HTTP 200 + code 4010 (the client's "signed out" code)
                assertThrows(UnauthorizedException.class, () -> controller.listBuiltinWorkflows(projectId, null));
                assertThrows(UnauthorizedException.class, () -> controller.saveBuiltinWorkflowVersion("legal-research", null, save, null));
                assertThrows(UnauthorizedException.class, () -> controller.selectBuiltinWorkflowVersion("legal-research", null, select, null));
                assertThrows(UnauthorizedException.class, () -> controller.deleteBuiltinWorkflowVersion("legal-research", "v_1", projectId, Map.of(), null));
            }
        }
        verifyNoInteractions(workflows);
    }

    @Test
    void nonMemberCannotReadOrChangeAnotherProjectsSelection() {
        try (var auth = session(3L)) {
            for (int status : allFour("5")) assertEquals(403, status);
        }
        verifyNoInteractions(workflows);
    }

    @Test
    void readOnlyMemberMayListButNotChange() {
        when(members.hasReadPermission(5L, 4L)).thenReturn(true);
        try (var auth = session(4L)) {
            int[] s = allFour("5");
            assertEquals(200, s[0]);
            assertEquals(403, s[1]);
            assertEquals(403, s[2]);
            assertEquals(403, s[3]);
        }
        verify(workflows, never()).saveCustomVersion(any(), any(), anyString(), any());
        verify(workflows, never()).selectVersion(any(), any(), anyString(), any(), any());
        verify(workflows, never()).deleteCustomVersion(any(), any(), anyString(), anyString());
    }

    @Test
    void memberAndPersonalScopeStillWork() {
        try (var auth = session(2L)) {
            for (int status : allFour("5")) assertEquals(200, status);
            for (int status : allFour(null)) assertEquals(200, status);
        }
        verify(workflows, times(2)).saveCustomVersion(eq(2L), any(), eq("legal-research"), any());
    }

    @Test
    void nonNumericProjectIdIsRejected() {
        try (var auth = session(2L)) {
            for (int status : allFour("../x")) assertEquals(400, status);
        }
        verifyNoInteractions(workflows);
    }
}
