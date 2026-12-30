// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.telemetry.TelemetryService;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.Invocation;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * dev-board#2787：新会话没命中 skill 时，不再把首句发给模型猜事项类型。
 * 这一轮只有用户自己那次提问的模型调用与用量；没有分类模型调用、没有多出的用量行、
 * 没有 source=ai 的 matter.classified。（带 category 的 skill 记事项类型见 SkillMatterCategoryTelemetryTest。）
 */
class AgentOrchestratorNoMatterClassifierTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    private static final class OneShotModel implements StreamingChatLanguageModel {
        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            AiMessage msg = AiMessage.from("<final>好的。</final>");
            handler.onNext(msg.text());
            handler.onComplete(Response.from(msg, new TokenUsage(20, 5), FinishReason.STOP));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }
    }

    @Test
    void firstTurnWithoutSkillMakesNoClassificationCall() throws Exception {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.getStreamingChatModel(MODEL)).thenReturn(new OneShotModel());

        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        // 首轮：库里只有刚存的这条用户消息
        when(messages.countByConversationId(any())).thenReturn(1L);
        when(messages.listByConversationId(any())).thenReturn(List.of(mock(ProjectAiMessage.class)));
        when(messages.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("对方违约了怎么办"))));
        ToolRegistry tools = mock(ToolRegistry.class);
        when(tools.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(tools.resolve(anyString())).thenReturn(java.util.Optional.empty());
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        TokenUsageService tokenUsage = mock(TokenUsageService.class);
        TelemetryService telemetry = mock(TelemetryService.class);

        AiContextProperties contextProperties = new AiContextProperties();
        AgentOrchestrator orchestrator = new AgentOrchestrator(
                factory, messages, mock(SseEmitterService.class), tokenUsage, assembler,
                tools, skills, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                telemetry, mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new OfficePassStateStore());

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-no-classifier");
        request.setMessage("对方违约了怎么办");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);

        // 分类曾在后台线程里跑；给足时间让它（若存在）发生
        Thread.sleep(1500);

        // 没有分类模型：分类走的是点名模型 namedHelperModelId + getChatModel(id)
        verify(factory, never()).namedHelperModelId(any(), any());
        verify(factory, never()).getChatModel(anyString());
        // 没有事项类型记录（skill 没命中就不记）
        verify(telemetry, never()).recordConv(eq("matter.classified"), any(), any());
        // 用量只有用户这次提问那一行
        List<Invocation> usageRows = mockingDetails(tokenUsage).getInvocations().stream()
                .filter(i -> i.getMethod().getName().startsWith("recordUsage")
                        || i.getMethod().getName().equals("recordPlatformUsage"))
                .toList();
        assertEquals(1, usageRows.size(), "只该有本轮提问的用量：" + usageRows);
        assertTrue(usageRows.get(0).getArguments()[2].equals(MODEL), "用量记在用户所选模型上：" + usageRows);
    }
}
