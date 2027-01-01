// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.Project;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentRunStateService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class RecentConversationsControllerTest {

    private final ProjectService projects = mock(ProjectService.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
    private final AgentRunStateService runs = mock(AgentRunStateService.class);
    private final RecentConversationsController controller = new RecentConversationsController(projects, members, messages, runs);

    private Map<Long, Map<String, Object>> call(Long userId, int limit) {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(userId);
            return controller.recent(limit, "s");
        }
    }

    private static Project project(long id) {
        Project p = new Project();
        p.setId(id);
        return p;
    }

    private static Map<String, Object> found(String conversationId) {
        return new LinkedHashMap<>(Map.of("total", 1, "conversations", List.of(new HashMap<>(Map.of("conversationId", conversationId)))));
    }

    @Test
    void looksUpConversationsOnlyAfterDroppingTheProjectsJoinedAsClient() {
        List<Project> visible = List.of(project(1), project(2));
        when(projects.getTaskVisibleProjects(7L)).thenReturn(visible);
        when(members.withoutClientProjects(visible, 7L)).thenReturn(visible.subList(0, 1));
        when(runs.statusName("a")).thenReturn("RUNNING");
        when(messages.listRecentConversations(any(), any(), anyInt(), any()))
                .thenReturn(new LinkedHashMap<>(Map.of(1L, found("a"))));

        Map<Long, Map<String, Object>> out = call(7L, 6);

        verify(messages).listRecentConversations(eq(List.of(1L)), eq(7L), eq(6), any());
        verify(members, never()).isClient(any(), any());
        assertEquals(Set.of(1L), out.keySet());
        assertEquals("RUNNING", ((Map<?, ?>) ((List<?>) out.get(1L).get("conversations")).get(0)).get("runStatus"));
    }

    @Test
    void keepsConversationsThatNeedAttentionAndClampsTheLimit() {
        when(projects.getTaskVisibleProjects(7L)).thenReturn(List.of(project(1)));
        when(messages.listRecentConversations(any(), any(), anyInt(), any())).thenReturn(new LinkedHashMap<>());
        when(runs.statusName("waiting")).thenReturn("AWAITING_APPROVAL");
        when(runs.statusName("done")).thenReturn("FINISHED");

        call(7L, 100000);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Predicate<String>> always = ArgumentCaptor.forClass(Predicate.class);
        verify(messages).listRecentConversations(any(), any(), eq(200), always.capture());
        assertTrue(always.getValue().test("waiting"));
        assertFalse(always.getValue().test("done"));
        assertFalse(always.getValue().test("never-ran"));
    }

    @Test
    void signedOutGetsNothing() {
        assertThrows(IllegalArgumentException.class, () -> call(null, 6));
        verifyNoInteractions(projects, messages);
    }
}
