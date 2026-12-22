// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 删助理前停掉它在跑的对话（dev-board#2588）。 */
class AssistantChatsTest {
    final AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
    final AgentInboxService inbox = mock(AgentInboxService.class);
    final AssistantChats chats = new AssistantChats(orchestrator, inbox);

    @BeforeEach
    void setUp() {
        when(inbox.conversationLock(anyString())).thenReturn(new Object());
        when(inbox.snapshot("conv")).thenReturn(new AgentInboxService.Snapshot(List.of(), null, null));
    }

    @Test
    void waitsUntilTheCancelledTurnHasReallyEnded() {
        when(orchestrator.activeConversationIds(900L)).thenReturn(List.of("conv"), List.of("conv"), List.of());
        when(orchestrator.isCancelled("conv")).thenReturn(false, true);
        chats.stop(900L);
        verify(orchestrator, times(1)).setCancelled("conv");
        verify(orchestrator, times(3)).activeConversationIds(900L);
    }

    /** 排着的那条先撤掉再停：否则这一轮一收尾，下一条就接着起跑。 */
    @Test
    void queuedMessagesAreRemovedBeforeTheTurnIsCancelled() {
        var pending = new AgentInboxService.ItemView("item", "m", null, null, AgentInboxService.PENDING, 1, 4, null, null, null, null, null);
        when(inbox.snapshot("conv")).thenReturn(new AgentInboxService.Snapshot(List.of(pending), null, null));
        when(orchestrator.activeConversationIds(900L)).thenReturn(List.of("conv"), List.of());
        chats.stop(900L);
        InOrder order = inOrder(inbox, orchestrator);
        order.verify(inbox).delete(eq("conv"), eq("item"), eq(4L));
        order.verify(orchestrator).setCancelled("conv");
    }

    @Test
    void aTurnThatDoesNotEndStopsTheDeletion() {
        when(orchestrator.activeConversationIds(900L)).thenReturn(List.of("conv"));
        assertEquals(409, assertThrows(AssistantException.class, () -> chats.stop(900L, 120)).getStatus());
    }

    @Test
    void nothingRunningNothingToDo() {
        when(orchestrator.activeConversationIds(900L)).thenReturn(List.of());
        chats.stop(900L);
        verifyNoInteractions(inbox);
    }
}
