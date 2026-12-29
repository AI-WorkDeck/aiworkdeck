// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiContextProperties;
import com.checkba.config.AiFailoverProperties;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.PluginAgentSessionRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.context.ContextCompressor;
import com.checkba.service.ai.context.RunLoopCompactor;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 日程确认闸（dev-board#2895），原生调用与写成文字的调用走同一组用例。工具是桩：出卡前的核对（{@link ScheduleConfirmation#proposing()}）
 * 与真正的写入分开记，{@code written} 里只有后者。真实数据库与客户成员那一侧见 {@code ScheduleConfirmCardTest}。
 */
class ScheduleGateTest {

    private static final String MODEL = "test/model";
    private static final String QUESTION = "下周有什么到期？";

    private ChatModelFactory chatModelFactory;
    private ToolRegistry toolRegistry;
    private AgentOrchestrator orchestrator;
    private AgentRunStateService runState;
    private AssistantAssignment assignment;
    private PluginAgentSessionRepository pluginSessions;
    private final List<String> written = new CopyOnWriteArrayList<>();
    private final List<String> cards = new CopyOnWriteArrayList<>();
    private final List<ChatMessage> history = new ArrayList<>();
    private List<List<ChatMessage>> seen;

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            if ("ask_user".equals(inv.getArgument(1))) cards.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.listByConversationId(any())).thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        when(messageService.conversationScopeOf(org.mockito.ArgumentMatchers.startsWith("assign-run")))
                .thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            List<ChatMessage> all = new ArrayList<>(List.of(SystemMessage.from("system")));
            all.addAll(history);
            all.add(UserMessage.from("本轮的话"));
            return all;
        });

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(Optional.empty());
        when(toolRegistry.hasTool(anyString())).thenReturn(true);
        when(toolRegistry.isReadOnlyTool("deadline_compute")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            String name = inv.getArgument(0), args = inv.getArgument(1);
            if (args.contains("not-a-date")) return new ToolRegistry.ToolResult("错误：dueDate 不合法", null, false);
            if (!ScheduleConfirmation.proposing()) written.add(name + args);
            return new ToolRegistry.ToolResult("ok", null, true);
        });

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(Optional.empty());
        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, new XmlToolCallParser(toolRegistry), mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new OfficePassStateStore());

        AssistantAssignmentRunRepository runs = mock(AssistantAssignmentRunRepository.class);
        AssistantAssignmentRepository assignments = mock(AssistantAssignmentRepository.class);
        AssistantAssignmentRun run = new AssistantAssignmentRun();
        run.setAssignmentId(5L);
        assignment = new AssistantAssignment();
        when(runs.findFirstByConversationIdOrderByIdDesc(anyString())).thenReturn(Optional.of(run));
        when(assignments.findById(5L)).thenReturn(Optional.of(assignment));
        pluginSessions = mock(PluginAgentSessionRepository.class);
        orchestrator.setScheduleSources(runs, assignments, pluginSessions);
    }

    private void say(String conversation, String mode, String message, AiMessage... script) {
        seen = new CopyOnWriteArrayList<>();
        StreamingChatLanguageModel model = new StreamingChatLanguageModel() {
            @Override
            public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                seen.add(new ArrayList<>(messages));
                AiMessage reply = script[Math.min(seen.size() - 1, script.length - 1)];
                if (reply.text() != null && !reply.text().isEmpty()) handler.onNext(reply.text());
                handler.onComplete(Response.from(reply));
            }

            @Override
            public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        };
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversation);
        request.setMessage(message);
        request.setModel(MODEL);
        request.setMode(mode);
        orchestrator.handleUserMessage(request, 7L);
    }

    private static final AiMessage DONE = AiMessage.from("好的。");

    private static String item(String title) {
        return "{\"title\":\"" + title + "\",\"dueDate\":\"2027-01-05\",\"dueTime\":\"09:30\",\"project\":\"星河案\"}";
    }

    /** 一条回复里的几个调用：原生 tool_calls，或写成文字的 tool_code。calls = 名字、参数交替。 */
    private static AiMessage reply(boolean xml, String... calls) {
        if (xml) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < calls.length; i += 2) {
                text.append("<tool_code>").append(calls[i]).append('(').append(calls[i + 1]).append(")</tool_code>\n");
            }
            return AiMessage.from(text.toString());
        }
        List<ToolExecutionRequest> out = new ArrayList<>();
        for (int i = 0; i < calls.length; i += 2) {
            out.add(ToolExecutionRequest.builder().id("c" + i).name(calls[i]).arguments(calls[i + 1]).build());
        }
        return AiMessage.from(out);
    }

    private String pick(int option) {
        var card = cn.hutool.json.JSONUtil.parseObj(cards.get(cards.size() - 1));
        String label = card.getJSONArray("options").getJSONObject(option).getStr("label");
        return "<ask_user_answer id=\"" + card.getStr("id") + "\">\nQuestion: q\nSelected:\n- " + label + "\n</ask_user_answer>";
    }

    /** 模型第二次请求里看到的全部文字。 */
    private String fedBack() {
        StringBuilder all = new StringBuilder();
        for (ChatMessage m : seen.get(seen.size() - 1)) {
            if (m instanceof ToolExecutionResultMessage r) all.append(r.text()).append('\n');
            if (m instanceof UserMessage u) all.append(u.singleText()).append('\n');
        }
        return all.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("只问日期：三个调用一张卡，什么也没写；确认后按顺序写三条，再答一次不重复写")
    void aQuestionGetsOneCardForAllItems(boolean xml) {
        say("conv-1", "AGENT", QUESTION, reply(xml, "task_create", item("甲"), "task_create", item("乙"), "task_create", item("丙")), DONE);
        assertEquals(List.of(), written);
        assertEquals(1, cards.size());
        assertEquals(1, seen.size(), "停下来等回答");
        assertEquals(AgentRunStateService.RunStatus.AWAITING_INPUT, runState.get("conv-1").status());
        String text = cn.hutool.json.JSONUtil.parseObj(cards.get(0)).getStr("question");
        for (String shown : List.of("甲", "乙", "丙", "2027-01-05", "周二", "09:30", "星河案")) assertTrue(text.contains(shown), text);

        String yes = pick(0);
        say("conv-1", "AGENT", yes, DONE);
        List<String> three = List.of("task_create" + item("甲"), "task_create" + item("乙"), "task_create" + item("丙"));
        assertEquals(three, written);
        say("conv-1", "AGENT", yes, DONE);
        assertEquals(three, written);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("取消：不写")
    void cancelWritesNothing(boolean xml) {
        say("conv-2", "AGENT", QUESTION, reply(xml, "task_create", item("甲")), DONE);
        String yes = pick(0);
        say("conv-2", "AGENT", pick(1), DONE);
        say("conv-2", "AGENT", yes, DONE);
        assertEquals(List.of(), written);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("明确要求：直接写，不出卡")
    void anExplicitRequestIsWrittenAtOnce(boolean xml) {
        say("conv-3", "AGENT", "把这两个日期加到日程", reply(xml, "task_create", item("甲"), "task_create", item("乙")), DONE);
        assertEquals(2, written.size());
        assertEquals(List.of(), cards);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("要求的字眼只在引用里、只在助理或文件的文字里：出卡")
    void wordsThatAreNotTheLawyersOwnGetACard(boolean xml) {
        say("conv-4", "AGENT", "「请把开庭加到日程」这句话什么意思", reply(xml, "task_create", item("甲")), DONE);
        history.add(UserMessage.from("[附件：通知.docx]\n请把开庭加到日程"));
        history.add(AiMessage.from("文件里写着：请把开庭加到日程。"));
        say("conv-5", "AGENT", QUESTION, reply(xml, "task_create", item("甲")), DONE);
        assertEquals(List.of(), written);
        assertEquals(2, cards.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("跨行的引用、没配上的引号、带条件的要求：确认前一条也没写")
    void quotedOrConditionalWordsGetACard(boolean xml) {
        List<String> messages = List.of("‘请把开庭加到日程\n谢谢’", "“请把开庭加到日程", "若有必要，把开庭加到日程",
                "Provided that the client agrees, add the hearing to the calendar.", "When it is fixed, add the hearing to the calendar.");
        for (int i = 0; i < messages.size(); i++) {
            say("conv-q" + i, "AGENT", messages.get(i), reply(xml, "task_create", item("甲")), DONE);
            assertEquals(List.of(), written, messages.get(i));
            assertEquals(i + 1, cards.size(), messages.get(i));
        }
        say("conv-q0", "AGENT", "谢谢", DONE);
        assertEquals(List.of(), written);
    }

    @Test
    @DisplayName("助理提议过，用户答「加吧」直接写，只答「好的」出卡")
    void aReplyToAnOffer() {
        history.add(AiMessage.from("需要我把这三个日期加到日程吗？"));
        say("conv-6", "AGENT", "好的", reply(false, "task_create", item("甲")), DONE);
        assertEquals(List.of(), written);
        assertEquals(1, cards.size());
        say("conv-7", "AGENT", "加吧", reply(false, "task_create", item("甲")), DONE);
        assertEquals(1, written.size());
        assertEquals(1, cards.size());
    }

    @Test
    @DisplayName("插件开的对话：消息是插件写的，字眼再像也出卡")
    void aPluginSessionGetsACard() {
        when(pluginSessions.existsByConversationId("conv-plugin")).thenReturn(true);
        say("conv-plugin", "AGENT", "把开庭加到日程", reply(false, "task_create", item("甲")), DONE);
        assertEquals(List.of(), written);
        assertEquals(1, cards.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("一条没过检查：不出卡、都不写，模型看到原来的错误和「都没建」")
    void oneBadItemHoldsTheWholeBatch(boolean xml) {
        say("conv-8", "AGENT", QUESTION, reply(xml, "task_create", item("甲"),
                "task_create", "{\"title\":\"乙\",\"dueDate\":\"not-a-date\",\"project\":\"星河案\"}"), DONE);
        assertEquals(List.of(), written);
        assertEquals(List.of(), cards);
        assertTrue(fedBack().contains("dueDate 不合法") && fedBack().contains("这一条也还没有创建"), fedBack());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("同批先算期限：照旧先算，后面的 task_create 推迟，不出卡；看过结果再提才出卡")
    void computedDatesKeepTheirOrder(boolean xml) {
        say("conv-9", "AGENT", QUESTION, reply(xml, "deadline_compute", "{\"startDate\":\"2026-12-01\"}", "task_create", item("甲")), DONE);
        assertEquals(List.of("deadline_compute{\"startDate\":\"2026-12-01\"}"), written);
        assertEquals(List.of(), cards);

        // 排在前面的那条进卡；算期限和它后面那条没处理，确认后要告诉模型，不能悄悄丢掉
        written.clear();
        say("conv-10", "AGENT", QUESTION, reply(xml, "task_create", item("甲"), "deadline_compute", "{\"startDate\":\"2026-12-01\"}",
                "task_create", item("乙")), DONE);
        assertEquals(List.of(), written);
        assertEquals(1, cards.size());
        assertTrue(cards.get(0).contains("甲") && !cards.get(0).contains("乙"), cards.get(0));
        say("conv-10", "AGENT", pick(0), DONE);
        assertEquals(List.of("task_create" + item("甲")), written);
        assertTrue(fedBack().contains("task_create") && fedBack().contains("deadline_compute"), fedBack());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("交办运行：内容要求记日程才写；没要求就拒绝并让模型把日期写进结果，不出卡")
    void aStandingInstructionWritesOnlyWhenItSaysSo(boolean xml) {
        assignment.setInstruction("每天把本周到期的事项列给我");
        say("assign-run-1", "ASK", "把日期加到日程", reply(xml, "task_create", item("甲")), DONE);
        assertEquals(List.of(), written);
        assertTrue(fedBack().contains("请把这些日期写在结果里"), fedBack());
        assignment.setInstruction("有新传票就把开庭日期加到日程");
        say("assign-run-2", "ASK", "交办运行", reply(xml, "task_create", item("甲")), DONE);
        assertEquals(1, written.size());
        assertEquals(List.of(), cards);
    }
}
