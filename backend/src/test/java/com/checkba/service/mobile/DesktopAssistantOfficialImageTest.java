// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.UserAssistant;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.MobileChatText;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assistant.AssignmentTargets;
import com.checkba.service.assistant.AssistantService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies mobile relay handling of desktop {@code official_image} confirmation cards (INTERFACE.md 7.5):
 * mobile hides buttons, appends "confirm on desktop", and {@code answer()} always returns {@code accepted:false}
 * without submitting or triggering Official AI.
 */
class DesktopAssistantOfficialImageTest {

    private AssistantService assistants;
    private ProjectAiMessageService messages;
    private AgentInboxService inbox;
    private AgentRunStateService runStates;
    private AgentOrchestrator orchestrator;
    private ChatModelFactory models;
    private DesktopAssistantRelayService relay;

    private final Long userId = 11L;
    private final Long assistantId = 22L;
    private final Long homeProjectId = 33L;
    private final String convId = "conv-mob-img-1";

    @BeforeEach
    void setUp() {
        LangText.reset();
        assistants = mock(AssistantService.class);
        messages = mock(ProjectAiMessageService.class);
        inbox = mock(AgentInboxService.class);
        runStates = mock(AgentRunStateService.class);
        orchestrator = mock(AgentOrchestrator.class);
        models = mock(ChatModelFactory.class);

        UserAssistant a = new UserAssistant();
        a.setId(assistantId);
        a.setHomeProjectId(homeProjectId);
        when(assistants.requireOwnForChat(userId, assistantId)).thenReturn(a);
        when(messages.isConversationOwnedBy(convId, userId)).thenReturn(true);
        when(messages.isConversationOfAnotherProject(convId, homeProjectId)).thenReturn(false);
        when(orchestrator.hasActiveRun(convId)).thenReturn(false);
        when(orchestrator.activeRunId(convId)).thenReturn(null);
        when(runStates.statusName(convId)).thenReturn(AgentRunStateService.RunStatus.AWAITING_INPUT.name());

        relay = new DesktopAssistantRelayService(
                assistants,
                mock(AssignmentService.class),
                mock(AssignmentCost.class),
                mock(AssignmentTargets.class),
                mock(ConversationIssuanceService.class),
                messages,
                inbox,
                mock(AgentInboxItemRepository.class),
                orchestrator,
                runStates,
                mock(AgentRunRecordRepository.class),
                models,
                mock(SseEmitterService.class),
                mock(ProjectFileRepository.class)
        );
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    @Test
    void mobileHidesOfficialImageCardButtonsAndAnswerAlwaysReturnsAcceptedFalseWithZeroOfficialCalls() {
        AskUserQuestion card = OfficialImageConfirmation.question(
                OfficialImageConfirmation.TOOL_PPTX_GENERATE,
                "{\"topic\":\"演示文稿\"}", "deepseek", "ask-mob-1");

        ProjectAiMessage assistantRow = new ProjectAiMessage();
        assistantRow.setId(901L);
        assistantRow.setRole("ASSISTANT");
        assistantRow.setContent(card.toMarkup());
        assistantRow.setCreatedAt(LocalDateTime.of(2026, 12, 26, 10, 0));

        when(messages.listByConversationIdPage(eq(convId), isNull(), anyInt()))
                .thenReturn(List.of(assistantRow));
        when(inbox.awaitingTool(convId, homeProjectId, userId, "ask-mob-1"))
                .thenReturn(OfficialImageConfirmation.TOOL_PPTX_GENERATE);

        // 1. Mobile history: question is null (no buttons), message appends confirmOnDesktop()
        @SuppressWarnings("unchecked")
        Map<String, Object> history = (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                relay, "history", userId, assistantId, convId, null);
        assertNotNull(history);
        assertNull(history.get("question"), "mobile must not expose buttons for official_image confirmation");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> shown = (List<Map<String, Object>>) history.get("messages");
        assertEquals(1, shown.size());
        assertTrue(String.valueOf(shown.get(0).get("text")).contains(MobileChatText.confirmOnDesktop()),
                "mobile message must tell user to confirm on desktop: " + shown.get(0).get("text"));

        // 2. Mobile answer(): every possible optionId returns accepted=false and invokes Official AI / orchestrator 0 times
        for (String optId : List.of("approve", "cancel", "o1", "o2", "o3")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> ans = (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                    relay, "answer", userId, assistantId, convId, "ask-mob-1", optId, RelayDeadline.startingNow());
            assertEquals(Boolean.FALSE, ans.get("accepted"), "answer must reject optionId=" + optId);
        }
        verify(models, times(0)).ensurePaidAccess(any());
        verify(inbox, times(0)).submit(any(), any());
        verify(orchestrator, times(0)).acceptInboxSubmission(any(), anyBoolean());
    }
}
