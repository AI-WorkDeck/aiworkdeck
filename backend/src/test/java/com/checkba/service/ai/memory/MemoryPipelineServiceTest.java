// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.ConversationSummarizer;
import com.checkba.version.memory.MemorySyncService;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Markdown 记忆工具已经让模型在确定内容时立即持久化。每轮结束再跑正则和 LLM 抽取会
 * 形成两个独立写者，产生重复主题与覆盖竞态；后台管线只保留长对话摘要和 Git 同步。
 */
@DisplayName("MemoryPipelineService：不再无条件重复抽取模型已写入的记忆")
class MemoryPipelineServiceTest {

    private MemorySyncService memorySyncService;
    private MemoryPipelineService pipeline;

    @BeforeEach
    void setUp() {
        MemoryManager memoryManager = mock(MemoryManager.class);
        ConversationSummarizer conversationSummarizer = mock(ConversationSummarizer.class);
        ContextCompressor contextCompressor = mock(ContextCompressor.class);
        memorySyncService = mock(MemorySyncService.class);

        pipeline = new MemoryPipelineService(memoryManager, conversationSummarizer,
                contextCompressor, memorySyncService);
    }

    private static List<ChatMessage> messages(int count) {
        List<ChatMessage> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(UserMessage.from("消息 " + i));
        }
        return list;
    }

    @Test
    void officeDoesNotSummarizeOrSyncTransientDocumentContext() {
        var manager = mock(MemoryManager.class);
        var summarizer = mock(ConversationSummarizer.class);
        var compressor = mock(ContextCompressor.class);
        var sync = mock(MemorySyncService.class);
        var subject = new MemoryPipelineService(manager, summarizer, compressor, sync);
        var caps = new com.checkba.service.ai.ClientCapabilityService();
        caps.record("office", "office");
        org.springframework.test.util.ReflectionTestUtils.setField(subject, "clientCapabilities", caps);
        subject.onConversationTurnCompleted("office", "1", 9L, messages(20));
        org.mockito.Mockito.verifyNoInteractions(manager, summarizer, compressor, sync);
    }

    @Test
    @DisplayName("普通轮次不调用正则或 LLM 记忆抽取器")
    void completedTurnDoesNotRunLegacyExtractors() {
        // @Async 方法在没有 Spring 代理的单测里就是普通同步调用，直接验证副作用即可
        pipeline.onConversationTurnCompleted("conv-1", "1", 9L, messages(4));

        verify(memorySyncService).onMemoriesTouched(1L, 9L);
    }

    @Test
    @DisplayName("dev-board#2280：摘要替这一轮的会话模型干活（绑定 HelperModelScope），跑完即解绑")
    void episodeSummaryRunsWithTheTurnModelBound() {
        var summarizer = mock(ConversationSummarizer.class);
        var subject = new MemoryPipelineService(mock(MemoryManager.class), summarizer,
                mock(ContextCompressor.class), mock(MemorySyncService.class));
        java.util.concurrent.atomic.AtomicReference<String> seen = new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.when(summarizer.generateEpisode(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            seen.set(com.checkba.service.ai.HelperModelScope.current());
            throw new IllegalStateException("stop after capture");
        });

        subject.onConversationTurnCompleted("conv-1", "1", 9L, messages(20), null, "anthropic/claude-sonnet-5.5");

        org.junit.jupiter.api.Assertions.assertEquals("anthropic/claude-sonnet-5.5", seen.get());
        org.junit.jupiter.api.Assertions.assertNull(com.checkba.service.ai.HelperModelScope.current());
    }
}
