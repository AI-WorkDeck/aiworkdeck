// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentOrchestratorGreetingTitleTest {
    @Test
    void greetingTableSkipsModelsButNeverSwallowsARequest() {
        List<String> greetings = List.of("你好", "您好！", "👋你好😊", "在吗？", "在嗎？", "早上好。", "嗨～",
                "hi", "HELLO!", "👋 Good morning ☀️", "good   evening", "are you there?", "Bonjour !",
                "¡Hola!", "Guten Morgen!", "こんにちは！", "안녕하세요 👋", "Привет!", "مرحبا", "नमस्ते");
        List<String> requests = List.of("你好，请看这份合同", "您好，合同有问题", "hi, review this contract",
                "hello world", "good morning, please help", "在吗，帮我看看", "你好2", "hello123",
                "你好\n请看附件", "こんにちは、契約を確認して", "Bonjour, relisez ce contrat", "hi😊help",
                "hello 👋 2026", "", "👋", "!!!", "this morning");
        for (boolean greeting : List.of(true, false)) {
            for (String input : greeting ? greetings : requests) {
                assertEquals(greeting, ProjectAiMessageService.isGreetingOnly(input), input);
                var factory = mock(ChatModelFactory.class);
                var usage = mock(TokenUsageService.class);
                var messages = mock(ProjectAiMessageService.class, CALLS_REAL_METHODS);
                doNothing().when(messages).updateConversationTitle(anyString(), anyString());
                ChatLanguageModel model = history -> Response.from(AiMessage.from("Contract review"), new TokenUsage(3, 2));
                when(factory.getSmallHelperModel()).thenReturn(model);
                when(factory.modelIdOf(model)).thenReturn("qwen3.8-flash");
                var orchestrator = mock(AgentOrchestrator.class, CALLS_REAL_METHODS);
                ReflectionTestUtils.setField(orchestrator, "chatModelFactory", factory);
                ReflectionTestUtils.setField(orchestrator, "messageService", messages);
                ReflectionTestUtils.setField(orchestrator, "tokenUsageService", usage);
                ReflectionTestUtils.setField(orchestrator, "sseEmitterService", mock(SseEmitterService.class));
                PlatformAiUserScope.run(7L, () -> ReflectionTestUtils.invokeMethod(orchestrator,
                        "submitConversationTitle", "greeting", input, "qwen3.8-max", 1L));
                verify(messages, timeout(5000)).updateConversationTitle("greeting",
                        greeting ? LangText.of("新对话", "New chat") : "Contract review");
                if (greeting) {
                    verifyNoInteractions(factory, usage);
                    verify(messages, never()).generateConversationTitle(any(), any());
                } else {
                    verify(factory).getSmallHelperModel();
                    verify(usage).recordUsage(eq(1L), eq(7L), eq("qwen3.8-flash"), any(), eq("greeting"));
                }
            }
        }
        assertFalse(ProjectAiMessageService.isGreetingOnly(null));
    }
}
