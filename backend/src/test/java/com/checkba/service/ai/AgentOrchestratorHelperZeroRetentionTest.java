// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import com.checkba.service.telemetry.MatterClassifierService;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * dev-board#2280 复审 1/3：智能模式（model="auto"）下，首轮的起标题与事项分类替「路由出来的模型」干活。
 * 病灶：标题曾在路由之前按请求里的 "auto" 绑定，"auto" 不在零留存名单上，用户首句被发给不带过滤的辅助模型。
 */
class AgentOrchestratorHelperZeroRetentionTest {

    private static final String ROUTED = "anthropic/claude-sonnet-5.5";

    @Test
    @DisplayName("auto 路由到零留存模型：起标题绑定路由出的模型、事项分类也拿到它")
    void firstTurnTitleAndClassifierAreKeyedOnTheRoutedModelNotOnAuto() throws Exception {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        when(messages.countByConversationId(any())).thenReturn(1L);
        when(messages.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        when(messages.generateConversationTitle(any(), any())).thenReturn("标题");

        AtomicReference<String> titleKey = new AtomicReference<>();
        CountDownLatch titled = new CountDownLatch(1);
        ChatLanguageModel aux = mock(ChatLanguageModel.class);
        when(factory.getAuxChatModel()).thenAnswer(inv -> {
            titleKey.set(HelperModelScope.current());
            titled.countDown();
            return aux;
        });
        when(factory.getStreamingChatModel(ROUTED)).thenReturn(new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> m, StreamingResponseHandler<AiMessage> h) {
                h.onNext("好的。");
                h.onComplete(Response.from(AiMessage.from("好的。")));
            }

            @Override
            public void generate(List<ChatMessage> m, List<ToolSpecification> t, StreamingResponseHandler<AiMessage> h) {
                generate(m, h);
            }
        });

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(SystemMessage.from("system"), UserMessage.from("帮我看看"))));
        ToolRegistry tools = mock(ToolRegistry.class);
        when(tools.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(tools.resolve(anyString())).thenReturn(java.util.Optional.empty());
        SkillRouter skills = mock(SkillRouter.class);
        when(skills.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skills.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        MatterClassifierService classifier = mock(MatterClassifierService.class);
        AiContextProperties contextProperties = new AiContextProperties();
        AgentRunStateService runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        AgentOrchestrator orchestrator = new AgentOrchestrator(
                factory, messages, mock(SseEmitterService.class), mock(TokenUsageService.class), assembler,
                tools, skills, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                classifier, new OfficePassStateStore());
        SmartModelRouter router = mock(SmartModelRouter.class);
        when(router.route(any(), any(), any(), any(), any(), any(), any(), anyBoolean())).thenReturn(
                new SmartModelRouter.RouteDecision(SmartModelRouter.AUTO_MODEL_ID, ROUTED, "Claude Sonnet 5.5",
                        SmartModelRouter.Tier.BALANCED, null, true));
        orchestrator.setSmartModelRouter(router);

        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId("conv-auto");
        request.setMessage("帮我看看");
        request.setModel(SmartModelRouter.AUTO_MODEL_ID);
        orchestrator.handleUserMessage(request, 7L);

        assertTrue(titled.await(10, TimeUnit.SECONDS), "首轮要起标题");
        assertEquals(ROUTED, titleKey.get(), "标题替路由出的模型干活，不是 auto");
        assertEquals(ROUTED, runState.turnModel("conv-auto"), "记下真正跑这一轮的模型，供下一句建议判零留存");
        verify(classifier, timeout(5000)).classifyAsync(eq("conv-auto"), any(), anyBoolean(), eq(ROUTED));
    }
}
