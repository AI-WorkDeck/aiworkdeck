// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** A deep search looks in the notes of the conversation it is asked from, in its first search and in the ones it adds. */
class AgenticRetrieverConversationTest {

    @Test
    void everySearchCarriesTheConversation() {
        MemoryManager memories = mock(MemoryManager.class);
        when(memories.hybridSearch(any(), any(), anyInt(), any())).thenReturn(List.of());
        // no model: the added searches are made by rule from the two words of the question
        AgenticRetriever retriever = new AgenticRetriever(memories, mock(ChatModelFactory.class), mock(TokenUsageService.class));
        try {
            retriever.agenticRetrieve(1L, "付款 期限", 5, "conv-1");
        } finally {
            retriever.shutdown();
        }
        verify(memories).hybridSearch(1L, "付款 期限", 5, "conv-1");
        verify(memories).hybridSearch(1L, "期限 付款", 5, "conv-1");
        verify(memories).rrfFusionMultiple(any(), eq(5));
        verifyNoMoreInteractions(memories);
    }
}
