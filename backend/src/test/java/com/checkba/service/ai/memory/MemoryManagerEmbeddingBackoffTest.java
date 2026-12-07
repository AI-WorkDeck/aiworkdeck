// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.memory;

import com.checkba.repository.ConversationSummaryRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.repository.UserMemoryRepository;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Patrol 20261203-0650: the default install has no local Ollama, yet every memory save and memory
 * search called it again (three refused connections each, then a warning). After one failure, memory
 * goes straight to keyword search for a while instead of paying for the same failure every time.
 */
class MemoryManagerEmbeddingBackoffTest {

    @Test
    void anUnreachableEmbeddingModelIsNotCalledAgainOnTheNextSearch() {
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> store = mock(EmbeddingStore.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenThrow(new RuntimeException("Failed to connect to localhost/127.0.0.1:11434"));
        MemoryManager manager = new MemoryManager(mock(MemoryEntryRepository.class), mock(ConversationSummaryRepository.class),
                mock(ProjectMemoryRepository.class), mock(UserMemoryRepository.class), store, model);

        manager.semanticSearch(1L, "承办法官", 5);
        manager.semanticSearch(1L, "开庭时间", 5);
        manager.semanticSearch(1L, "合同期限", 5);

        verify(model, times(1)).embed(anyString());
    }
}
