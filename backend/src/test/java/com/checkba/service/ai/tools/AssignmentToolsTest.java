// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.assignment.AssignmentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssignmentToolsTest {

    AssignmentService service;
    ProjectAiMessageService messages;
    SseEmitterService sse;
    AssignmentTools tools;

    @BeforeEach
    void setUp() {
        LangText.reset();
        service = mock(AssignmentService.class);
        messages = mock(ProjectAiMessageService.class);
        sse = mock(SseEmitterService.class);
        tools = new AssignmentTools(service, messages, sse, true);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    @Test
    void refusedInsideAnAssignmentRun() {
        when(messages.conversationScopeOf("conv-a")).thenReturn("assignment");
        String out = tools.create_assignment("t", "i", "NEW_FILE", null, null, null, 7L, "conv-a", 3L);
        assertTrue(out.startsWith("Error:"), out);
        verifyNoInteractions(service, sse);
    }

    @Test
    void invalidArgumentsCreateNothing() {
        String out = tools.create_assignment("t", "i", "DATE", null, null, null, 7L, "conv-1", 3L);
        assertTrue(out.startsWith("Error:") && out.contains("没有建立"), out);
        verifyNoInteractions(service, sse);
    }

    @Test
    void createsAndTellsTheOpenListToRefresh() {
        AssistantAssignment a = new AssistantAssignment();
        a.setId(12L);
        a.setTitle("新文件摘要");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        when(service.create(any(), eq(7L), eq(3L), eq("conv-1"), any(), any())).thenReturn(a);

        String out = tools.create_assignment("新文件摘要", "先出摘要和风险清单", "NEW_FILE", null, null, null, 7L, "conv-1", 3L);

        assertFalse(out.startsWith("Error"), out);
        assertTrue(out.contains("新文件摘要"));
        verify(sse).send("conv-1", "client_action", "{\"action\":\"assignment_changed\",\"projectId\":7}");
    }
}
