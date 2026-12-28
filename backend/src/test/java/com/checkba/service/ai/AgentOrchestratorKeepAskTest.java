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
import com.checkba.service.ai.keep.KeepAskService;
import com.checkba.service.ai.memory.MemoryPipelineService;
import com.checkba.service.ai.skill.SkillRouter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** dev-board#2816 第二步：律师说了「以后都这样」的一轮，模型和程序都不自己存，答完来问。 */
class AgentOrchestratorKeepAskTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private ToolRegistry toolRegistry;
    private ProjectAiMessageService messageService;
    private List<String> sseEvents;
    private List<String> sseData;
    private com.checkba.version.WorkSessionService workSessions;
    private AgentOrchestrator orchestrator;
    private final KeepAskService keepAsk = mock(KeepAskService.class);
    private final com.checkba.service.ai.harness.HarnessEvolutionService learning = mock(com.checkba.service.ai.harness.HarnessEvolutionService.class);

    /** 按脚本逐轮吐内容的模型（与 AgentOrchestratorQuestionStopTest 同款） */
    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            int idx = calls.getAndIncrement();
            AiMessage msg = script.get(Math.min(idx, script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) {
                handler.onNext(msg.text());
            }
            handler.onComplete(Response.from(msg));
        }

        @Override
        public void generate(List<ChatMessage> messages, List<ToolSpecification> tools,
                             StreamingResponseHandler<AiMessage> handler) {
            generate(messages, handler);
        }
    }

    @BeforeEach
    void setUp() {
        chatModelFactory = mock(ChatModelFactory.class);
        sseEvents = new CopyOnWriteArrayList<>();
        sseData = new CopyOnWriteArrayList<>();
        sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        messageService = mock(ProjectAiMessageService.class);
        // dev-board#729 ⑤：编排器改用 countByConversationId 判首轮；mock 默认回 0 会误判首轮、起异步标题线程
        // 与下一次 when(...) 打架（CI 上 Mockito WrongTypeOfReturnValue）。计数跟随 list 桩，保持各用例原语义。
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("把第三条的违约金改成 10%"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("ok", null, true));

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        workSessions = mock(com.checkba.version.WorkSessionService.class);
        AiContextProperties contextProperties = new AiContextProperties();
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class),
                new AgentRunStateService(
                        mock(com.checkba.repository.AgentRunRecordRepository.class),
                        mock(com.checkba.service.telemetry.TelemetryTurnTracker.class)),
                workSessions, new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                new com.checkba.service.ai.OfficePassStateStore());
        when(keepAsk.asksIn(any(), any())).thenReturn(true);
        orchestrator.setKeepAsk(keepAsk);
        orchestrator.setHarnessEvolutionService(learning);
    }

    private void run(String conversationId, String message, AiMessage... script) {
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(new ScriptModel(List.of(script)));
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
    }

    private String bubbleEndData() {
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("bubble_end".equals(sseEvents.get(i))) return sseData.get(i);
        }
        return null;
    }

    private static AiMessage calls(String tool, String arguments) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("1").name(tool).arguments(arguments).build()));
    }

    private static final String ASKED = "把函改一下，以后写函都用贵公司";
    private static final AiMessage DONE = AiMessage.from("<final>改好了。</final>");
    private static final String HABIT = "{\"type\":\"preference\",\"title\":\"称谓\",\"value\":\"贵公司\",\"scope\":\"%s\"}";

    @Test
    void aTurnWithFromNowOnEndsWithTheQuestion() {
        run("asked", ASKED, DONE);
        assertEquals("{\"status\":\"finished\",\"documentEdited\":false,\"keepAsk\":true}", bubbleEndData());
        verify(keepAsk).turnStarted("asked");
        verify(keepAsk).turnEnded(eq("asked"), eq(7L), eq(1L), any(), eq(List.of(ASKED)));
        verify(learning, never()).evaluateTurnEvolution(any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** 记下的字面写法：回答和写进文档的都照着来，要去原文里找的字不动。 */
    @Test
    void whatIsKeptIsWrittenThatWay() {
        when(keepAsk.kept(7L, 1L)).thenReturn(List.of("用“贵公司”，不用“贵司”"));
        run("forms", "改一下函", calls("doc_replace_text", "{\"searchText\":\"贵司\",\"replaceText\":\"请贵司\"}"), AiMessage.from("<final>请贵司核对。</final>"));
        verify(toolRegistry).execute(eq("doc_replace_text"), eq("{\"searchText\":\"贵司\",\"replaceText\":\"请贵公司\"}"), any());
        assertTrue(String.join("", sseData).contains("请贵公司核对"), sseData.toString());
        assertFalse(String.join("", sseData).contains("请贵司核对"));
    }

    /** 交办运行没有律师在场：记下的话既不读，也不改它写的字。 */
    @Test
    void anAssignmentRunNeitherReadsNorAppliesWhatIsKept() {
        when(keepAsk.kept(any(), any())).thenReturn(List.of("用“贵公司”，不用“贵司”"));
        when(messageService.conversationScopeOf("assigned")).thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);
        run("assigned", "写一份函", calls("review_files", "{\"query\":\"贵司\"}"), AiMessage.from("<final>请贵司核对。</final>"));
        verify(keepAsk, never()).kept(any(), any());
        verify(toolRegistry).execute(eq("review_files"), eq("{\"query\":\"贵司\"}"), any());
        assertTrue(String.join("", sseData).contains("请贵司核对"), sseData.toString());
        assertFalse(String.join("", sseData).contains("贵公司"), sseData.toString());
    }

    /** 读不到记下的话，照常回答。 */
    @Test
    void withoutTheListTheAnswerStillComes() {
        when(keepAsk.kept(any(), any())).thenThrow(new IllegalStateException("db"));
        run("no-list", "改一下函", DONE);
        assertTrue(bubbleEndData().contains("finished"));
    }

    @Test
    void anOrdinaryTurnAsksNothing() {
        run("plain", "把函里的贵司改成贵公司", DONE);
        assertEquals("{\"status\":\"finished\",\"documentEdited\":false}", bubbleEndData());
        verify(keepAsk, never()).turnEnded(any(), any(), any(), any(), any());
        verify(learning).evaluateTurnEvolution(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void whereItIsNotAskedNothingChanges() {
        when(keepAsk.asksIn(any(), any())).thenReturn(false);
        run("word", ASKED, calls("save_memory", HABIT.formatted("user")), DONE);
        assertFalse(bubbleEndData().contains("keepAsk"));
        verify(toolRegistry).execute(eq("save_memory"), any(), any());
    }

    @Test
    void theModelDoesNotSaveInSuchATurn() {
        run("save", ASKED, calls("save_memory", HABIT.formatted("project")), DONE);
        verify(toolRegistry, never()).execute(eq("save_memory"), any(), any());
        assertTrue(bubbleEndData().contains("\"keepAsk\":true"));
        assertFalse(String.join("", sseData).contains("save_memory"), "the refused step is not shown");
    }

    @Test
    void aTurnThatStopsForAQuestionDoesNotAskASecondOne() {
        run("stops", ASKED, AiMessage.from("<question>第三条还是第四条？</question>"));
        assertFalse(bubbleEndData().contains("keepAsk"));
        verify(keepAsk, never()).turnEnded(any(), any(), any(), any(), any());
    }

    /** 案件对话里，个人习惯只由律师点头才记；案件里的事实、团队的规矩照旧。 */
    @Test
    void outsideSuchATurnTheModelStillKeepsNoPersonalHabits() {
        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("c", "r", 0);
        guard.opinionInstructions.add("把函里的贵司改成贵公司");
        guard.asksToKeep = true;
        assertTrue(AgentOrchestrator.keepRefusal(guard, "save_memory", HABIT.formatted("user")) != null);
        assertTrue(AgentOrchestrator.keepRefusal(guard, "memory_write", "{\"scope\":\"user\",\"path\":\"a.md\"}") != null);
        assertTrue(AgentOrchestrator.keepRefusal(guard, "save_memory", "{\"type\":\"preference\"}") != null);
        for (String scope : List.of("project", "team", "firm")) assertEquals(null, AgentOrchestrator.keepRefusal(guard, "save_memory", HABIT.formatted(scope)), scope);
        assertEquals(null, AgentOrchestrator.keepRefusal(guard, "save_memory", "{\"type\":\"fact\"}"));
        assertEquals(null, AgentOrchestrator.keepRefusal(guard, "read_document", "{}"));
        guard.opinionInstructions.add(ASKED);
        assertTrue(AgentOrchestrator.keepRefusal(guard, "save_memory", "{\"type\":\"fact\"}") != null);
        assertEquals(null, AgentOrchestrator.keepRefusal(guard, "save_memory", HABIT.formatted("team")));
        assertTrue(AgentOrchestrator.keepRefusal(null, "memory_write", "{\"scope\":\"project\",\"path\":\"kept/a.md\"}") != null, "only the lawyer puts something there");
        guard.asksToKeep = false;
        assertEquals(null, AgentOrchestrator.keepRefusal(guard, "save_memory", HABIT.formatted("user")));
    }

    /** 中途插话说的也算；这样的一轮不再催模型去存。 */
    @Test
    void whatIsSaidWhileItWritesCountsToo() {
        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("c", "r", 0);
        guard.opinionInstructions.add("起草一份函");
        guard.asksToKeep = true;
        assertFalse(AgentOrchestrator.keepWanted(guard));
        guard.opinionInstructions.add("以后写函都用贵公司");
        assertTrue(AgentOrchestrator.keepWanted(guard));

        AgentOrchestrator.RunGuard remember = new AgentOrchestrator.RunGuard("c", "r", 0);
        remember.userMessage = "记住：写函用贵公司";
        remember.opinionInstructions.add(remember.userMessage);
        assertTrue(AgentOrchestrator.rememberNudgeIfNeeded(remember, com.checkba.model.ai.AgentMode.AGENT) != null);
        remember.rememberNudged = false;
        remember.asksToKeep = true;
        assertEquals(null, AgentOrchestrator.rememberNudgeIfNeeded(remember, com.checkba.model.ai.AgentMode.AGENT));
    }

    /** 续写被打断的回答：律师要求长期照办的那句在上一条里。 */
    @Test
    void anInterruptedAnswerThatIsContinuedStillAsks() {
        AgentOrchestrator.RunGuard guard = new AgentOrchestrator.RunGuard("c", "r", 0);
        guard.asksToKeep = true;
        guard.opinionInstructions.add("从断开的地方接着写");
        assertFalse(AgentOrchestrator.keepWanted(guard));
        guard.keepBefore = ASKED;
        assertTrue(AgentOrchestrator.keepWanted(guard));
    }
}
