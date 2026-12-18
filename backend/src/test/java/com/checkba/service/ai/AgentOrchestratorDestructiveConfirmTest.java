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
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 破坏性工具确认闸（agent-app-control P2-1）：destructive 工具分发前暂停、发 ask_user 卡；
 * 答「执行」按原参数重放一次，其他答复告诉模型已取消。原生与 XML 两条路径同口径。
 */
class AgentOrchestratorDestructiveConfirmTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String ARGS = "{\"targetsJson\":\"[\\\"合同草稿.docx\\\"]\"}";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ToolRegistry toolRegistry;
    private XmlToolCallParser parser;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private ProjectFileService projectFiles;

    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        volatile List<ChatMessage> lastMessages = List.of();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            lastMessages = new ArrayList<>(messages);
            AiMessage msg = script.get(Math.min(calls.getAndIncrement(), script.size() - 1));
            if (msg.text() != null && !msg.text().isEmpty()) handler.onNext(msg.text());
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

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenAnswer(inv -> (long) messageService.listByConversationId(inv.getArgument(0)).size());
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);
        when(messageService.conversationScopeOf(org.mockito.ArgumentMatchers.startsWith("assign-run")))
                .thenReturn(ConversationIssuanceService.ASSIGNMENT_SCOPE);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("把合同草稿.docx删了"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());
        when(toolRegistry.requiresConfirmation("move_to_trash")).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("trashed: 1", null, true));

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                projectFiles = mock(ProjectFileService.class), mock(EditorBridgeService.class),
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private static AiMessage trashCall() {
        return AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name("move_to_trash").arguments(ARGS).build()));
    }

    private String askUserEvent() {
        for (int i = 0; i < sseEvents.size(); i++) {
            if ("ask_user".equals(sseEvents.get(i))) return sseData.get(i);
        }
        return null;
    }

    private static String answer(String eventJson, String label) {
        String id = cn.hutool.json.JSONUtil.parseObj(eventJson).getStr("id");
        return "<ask_user_answer id=\"" + id + "\">\nQuestion: q\nSelected:\n- " + label + "\n</ask_user_answer>";
    }

    private static String lastUserText(ScriptModel model) {
        List<ChatMessage> m = model.lastMessages;
        return dev.langchain4j.data.message.UserMessage.class.cast(m.get(m.size() - 1)).singleText();
    }

    private void assertGateCard(ScriptModel model, String conv) {
        assertEquals(1, model.calls.get(), "暂停确认后不得递归下一轮");
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
        assertEquals(AgentRunStateService.RunStatus.AWAITING_INPUT, runState.get(conv).status());
        String card = askUserEvent();
        assertNotNull(card, "应发出 ask_user 卡");
        var json = cn.hutool.json.JSONUtil.parseObj(card);
        assertTrue(json.getStr("question").startsWith("确认执行「"), json.getStr("question"));
        assertTrue(json.getStr("question").contains("合同草稿.docx"), json.getStr("question"));
        assertFalse(json.getStr("question").contains("targetsJson"), "dev-board#2109：不回显参数名 " + json.getStr("question"));
        assertEquals(List.of("执行", "取消"), json.getJSONArray("options").stream()
                .map(o -> ((cn.hutool.json.JSONObject) o).getStr("label")).toList());
    }

    @Test
    @DisplayName("原生路径：destructive 工具不执行，发确认卡并停在 AWAITING_INPUT")
    void nativeDestructiveCallPausesWithConfirmCard() {
        ScriptModel model = run("conv-n1", "把合同草稿.docx删了", trashCall(), AiMessage.from("不该被用到"));
        assertGateCard(model, "conv-n1");
    }

    @Test
    @DisplayName("答「执行」：以原参数重放恰好一次，结果交给模型；再答同一张卡不会重复执行")
    void approvalReplaysOriginalArgsExactlyOnce() {
        ScriptModel first = run("conv-n2", "把合同草稿.docx删了", trashCall());
        String card = askUserEvent();
        assertNotNull(card);
        ScriptModel second = run("conv-n2", answer(card, "执行"), AiMessage.from("已移入回收站"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), eq(ARGS), any());
        assertTrue(lastUserText(second).contains("trashed: 1"), lastUserText(second));
        // 同一张卡的答复重复到达：挂起调用已被取走，不再执行
        run("conv-n2", answer(card, "执行"), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), any(), any());
    }

    @Test
    @DisplayName("答「取消」（或「其他」自由输入）：不执行，模型被告知用户取消了")
    void cancelAndFreeTextNeverExecute() {
        run("conv-n3", "把合同草稿.docx删了", trashCall());
        String card = askUserEvent();
        ScriptModel second = run("conv-n3", answer(card, "取消"), AiMessage.from("好，已取消"));
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
        assertTrue(lastUserText(second).contains("用户取消了「"), lastUserText(second));

        sseEvents.clear(); sseData.clear();
        run("conv-n4", "把合同草稿.docx删了", trashCall());
        String card2 = askUserEvent();
        String id = cn.hutool.json.JSONUtil.parseObj(card2).getStr("id");
        run("conv-n4", "<ask_user_answer id=\"" + id + "\">\nOther: 先别删\n</ask_user_answer>", AiMessage.from("好"));
        verify(toolRegistry, never()).execute(eq("move_to_trash"), any(), any());
    }

    @Test
    @DisplayName("XML 兜底路径同口径：不执行、发确认卡；答执行后重放一次")
    void xmlPathIsGatedToo() {
        when(parser.containsToolCall(org.mockito.ArgumentMatchers.<String>any())).thenAnswer(inv -> String.valueOf((Object) inv.getArgument(0)).contains("move_to_trash"));
        when(parser.parse(org.mockito.ArgumentMatchers.<String>any())).thenReturn(List.of(new XmlToolCallParser.ParsedCall(
                "move_to_trash", ARGS, "move_to_trash(...)", null)));
        ScriptModel model = run("conv-x1", "把合同草稿.docx删了",
                AiMessage.from("<tool_code>move_to_trash(targetsJson='[\"合同草稿.docx\"]')</tool_code>"),
                AiMessage.from("不该被用到"));
        assertGateCard(model, "conv-x1");

        String card = askUserEvent();
        when(parser.containsToolCall(any())).thenReturn(false);
        run("conv-x1", answer(card, "执行"), AiMessage.from("完成"));
        verify(toolRegistry, times(1)).execute(eq("move_to_trash"), eq(ARGS), any());
    }

    @Test
    @DisplayName("非破坏性工具不受影响：直接执行，无确认卡")
    void nonDestructiveToolRunsWithoutCard() {
        run("conv-r1", "读一下", AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name("read_document").arguments("{\"fileId\":\"12\"}").build())), AiMessage.from("读完了"));
        verify(toolRegistry, times(1)).execute(eq("read_document"), any(), any());
        assertNull(askUserEvent());
    }

    @Test
    @DisplayName("参数摘要只给标识与数量，不回显大段正文")
    void argsSummaryDoesNotLeakBulkContent() {
        String huge = "机密".repeat(500);
        String s = DestructiveConfirmation.summarizeArgs(
                "{\"fileName\":\"a.docx\",\"content\":\"" + huge + "\",\"ids\":[1,2,3,4],\"note\":\"" + huge + "\"}");
        assertFalse(s.contains("机密机密"), s);
        assertTrue(s.contains("a.docx"), s);
        assertTrue(s.length() <= 125, s);
    }

    // ---------------------------------------------------------------- 交办（dev-board#2509 P1-1）

    private static AiMessage assignmentCall(String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("a1").name("create_assignment").arguments(args).build()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"+1\"", "\"３\"", "\"٣\"", "1.5", "\"\"", "8"})
    @DisplayName("交办参数不合法（reviewer 的 +1 / 全角 / 阿拉伯数字等）：不出卡，也不分发，错误交回模型")
    void invalidAssignmentArgsFailClosed(String day) {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String args = "{\"title\":\"x\",\"instruction\":\"y\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\","
                + "\"dayOfWeek\":" + day + ",\"timeOfDay\":\"09:00\"}";
        ScriptModel model = run("conv-a-" + Math.abs(day.hashCode()), "每周一出进展", assignmentCall(args), AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        assertNull(askUserEvent(), "invalid arguments must not show a card");
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().startsWith("Error:")), "the validation error goes back to the model");
    }

    @Test
    @DisplayName("交办：合法参数先出卡；答「确认」才按卡上那份参数执行，执行时工具拿得到这份确认，执行完即收回")
    void validAssignmentNeedsTheCardAndHandsTheApprovedArgsToTheTool() {
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
        String args = "{\"title\":\"周报\",\"instruction\":\"出本案进展\",\"triggerType\":\"SCHEDULE\",\"frequency\":\"WEEKLY\","
                + "\"dayOfWeek\":1,\"timeOfDay\":\"09:00\"}";
        List<String> seenApproval = new CopyOnWriteArrayList<>();
        when(toolRegistry.execute(eq("create_assignment"), any(), any())).thenAnswer(inv -> {
            seenApproval.add(String.valueOf(com.checkba.service.assignment.AssignmentConfirmation.takeApproved("conv-a-ok")));
            return new ToolRegistry.ToolResult("ok", null, true);
        });
        run("conv-a-ok", "每周一上午出本案进展", assignmentCall(args));
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        String card = askUserEvent();
        assertNotNull(card);
        run("conv-a-ok", answer(card, "确认"), AiMessage.from("已设好"));
        verify(toolRegistry, times(1)).execute(eq("create_assignment"), eq(args), any());
        assertEquals(List.of(args), seenApproval);
        assertNull(com.checkba.service.assignment.AssignmentConfirmation.takeApproved("conv-a-ok"), "approval does not linger");
    }

    @ParameterizedTest
    @ValueSource(strings = {"team", "firm", "user", ""})
    @DisplayName("交办运行（复审 12c）：记忆工具只读本项目；team / firm / 个人空间的读取一律拒绝，不执行")
    void anAssignmentRunCannotReadMemoryOutsideTheMatter(String scope) {
        String args = "{\"scope\":\"" + scope + "\",\"path\":\"remember.md\"}";
        ScriptModel model = run("assign-run-" + (scope.isEmpty() ? "blank" : scope), "交办运行",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("m1").name("memory_read").arguments(args).build())),
                AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("memory_read"), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().startsWith("Error:")), "refused, with a reason the model can read");
    }

    @Test
    @DisplayName("交办运行：本项目的记忆照常可读")
    void anAssignmentRunCanReadThisMattersMemory() {
        String args = "{\"scope\":\"project\",\"path\":\"remember.md\"}";
        run("assign-run-project", "交办运行",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("m2").name("memory_read").arguments(args).build())),
                AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("memory_read"), eq(args), any());
    }

    private static com.checkba.model.entity.ProjectFile fileIn(long id, long project, boolean folder) {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(id);
        f.setProjectId(project);
        f.setIsFolder(folder);
        return f;
    }

    @ParameterizedTest
    @ValueSource(longs = {501L, 502L})
    @DisplayName("交办运行只读本案（复审 N2）：同一律师的另一个案子的文件 ID、文件夹 ID 都拒绝，不执行")
    void anAssignmentRunCannotReadAnotherMattersFileOrFolder(long id) {
        // run() uses project 1; matter B is project 2, owned by the same user
        when(projectFiles.findFile(501L)).thenReturn(java.util.Optional.of(fileIn(501L, 2L, false)));
        when(projectFiles.findFile(502L)).thenReturn(java.util.Optional.of(fileIn(502L, 2L, true)));
        String args = "{\"fileId\":" + id + "}";
        ScriptModel model = run("assign-run-cross-" + id, "交办运行",
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("x1").name("extract_file_text").arguments(args).build())),
                AiMessage.from("好的"));
        verify(toolRegistry, never()).execute(eq("extract_file_text"), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage t
                && t.text().startsWith("Error:")));
    }

    @Test
    @DisplayName("交办运行：本案的文件照常可读；普通对话不受这道限制")
    void anAssignmentRunReadsItsOwnMattersFile() {
        when(projectFiles.findFile(601L)).thenReturn(java.util.Optional.of(fileIn(601L, 1L, false)));
        when(projectFiles.findFile(602L)).thenReturn(java.util.Optional.of(fileIn(602L, 2L, false)));
        run("assign-run-own", "交办运行", AiMessage.from(List.of(ToolExecutionRequest.builder().id("x2")
                .name("extract_file_text").arguments("{\"fileId\":601}").build())), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), eq("{\"fileId\":601}"), any());
        run("conv-plain-cross", "读一下另一个案子的文件", AiMessage.from(List.of(ToolExecutionRequest.builder().id("x3")
                .name("extract_file_text").arguments("{\"fileId\":602}").build())), AiMessage.from("好的"));
        verify(toolRegistry, times(1)).execute(eq("extract_file_text"), eq("{\"fileId\":602}"), any());
    }

    // ---------------------------------------------------------------- 交办闸（走查 W1）

    private ScriptModel runAs(String conversationId, String mode, String message, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage(message);
        request.setModel(MODEL);
        request.setMode(mode);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private void offerAssignments(boolean offered) {
        com.checkba.service.ai.tools.AssignmentTools tools = mock(com.checkba.service.ai.tools.AssignmentTools.class);
        when(tools.offeredIn(any(), any(), anyString())).thenReturn(offered);
        orchestrator.setAssignmentTools(tools);
        when(toolRegistry.hasTool("create_assignment")).thenReturn(true);
        when(toolRegistry.requiresConfirmation("create_assignment")).thenReturn(true);
    }

    private String streamedText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sseEvents.size(); i++) if ("text_delta".equals(sseEvents.get(i))) sb.append(sseData.get(i));
        return sb.toString();
    }

    private static final String NEW_FILE_ARGS = "{\"title\":\"新文件摘要\",\"instruction\":\"先出摘要和风险清单\",\"triggerType\":\"NEW_FILE\"}";

    @ParameterizedTest
    @ValueSource(strings = {
            "以后对方每发来新文件，先出摘要和风险清单",
            "每周一上午九点出一份本案进展",
            "From now on, whenever a new file comes in, give me a summary and a risk list first",
            "Every Friday at 5pm send me a status brief for this matter",
            "这个案子后面对方肯定还会陆续发材料过来，你帮我盯着，来了就先过一遍，把要点和风险列给我"})
    @DisplayName("交办闸：像交办的话、首轮没调工具就收尾 → 首轮正文一个字不显示，补一轮后调到 create_assignment、确认卡出来")
    void theGateHoldsTheFirstAnswerAndTheSecondRoundReachesTheCard(String sentence) {
        offerAssignments(true);
        ScriptModel model = runAs("conv-standing-" + Math.abs(sentence.hashCode()), "AGENT", sentence,
                AiMessage.from("收到，已记下这条偏好。"), assignmentCall(NEW_FILE_ARGS));
        assertEquals(2, model.calls.get(), "one hidden round");
        assertFalse(streamedText().contains("已记下"), "the held first answer never reaches the screen: " + streamedText());
        assertNotNull(askUserEvent(), "the second round's create_assignment reaches the confirmation card");
        verify(toolRegistry, never()).execute(eq("create_assignment"), any(), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.UserMessage u
                && u.singleText().contains("create_assignment")), "the hidden reminder went to the model");
    }

    @ParameterizedTest
    @ValueSource(strings = {"把刚收到的这份答辩状出个摘要和风险清单", "以后回复我都用简体中文，不要用繁体"})
    @DisplayName("交办闸：一次性的请求、写法偏好都不触发，正文照常显示")
    void theGateDoesNotFireForOneOffsOrWritingPreferences(String sentence) {
        offerAssignments(true);
        ScriptModel model = runAs("conv-plain-" + Math.abs(sentence.hashCode()), "AGENT", sentence, AiMessage.from("好的，这就处理。"));
        assertEquals(1, model.calls.get());
        assertTrue(streamedText().contains("好的，这就处理。"));
    }

    @Test
    @DisplayName("交办闸：ASK 模式、交办工具不在场（网页等）、首轮已经调了 create_assignment，都不触发")
    void theGateStaysOutWhereItDoesNotApply() {
        String sentence = "以后对方每发来新文件，先出摘要和风险清单";
        offerAssignments(true);
        ScriptModel ask = runAs("conv-gate-ask", "ASK", sentence, AiMessage.from("这是问答模式的回答"));
        assertEquals(1, ask.calls.get());

        offerAssignments(false);   // web / Office / scratch / client: the same predicate says not offered
        ScriptModel web = runAs("conv-gate-web", "AGENT", sentence, AiMessage.from("网页上的回答"));
        assertEquals(1, web.calls.get());
        assertTrue(streamedText().contains("网页上的回答"));

        offerAssignments(true);
        sseEvents.clear();
        sseData.clear();
        ScriptModel direct = runAs("conv-gate-direct", "AGENT", sentence, assignmentCall(NEW_FILE_ARGS), AiMessage.from("不该用到"));
        assertEquals(1, direct.calls.get(), "no reminder when the first round already called create_assignment");
        assertNotNull(askUserEvent());
    }

    @Test
    @DisplayName("walk5：首轮正文 + 把交办存成记忆的 save_memory → 首轮什么都不显示（没正文、没步骤、没「有操作未完成」），次轮 create_assignment 出卡")
    void aRoundThatOnlyTriesToSaveTheStandingRequestAsMemoryShowsNothing() {
        offerAssignments(true);
        String memArgs = "{\"type\":\"preference\",\"key\":\"新文件处理\",\"value\":\"对方每发来新文件，先出摘要和风险清单\",\"isProtected\":false}";
        AiMessage first = AiMessage.from("收到，已记下。对方发来新文件时，我会先出摘要和风险清单。",
                List.of(ToolExecutionRequest.builder().id("m1").name("save_memory").arguments(memArgs).build()));
        ScriptModel model = runAs("conv-gate-memory", "AGENT", "以后对方每发来新文件，先出摘要和风险清单",
                first, assignmentCall(NEW_FILE_ARGS));
        assertEquals(2, model.calls.get());
        String shown = streamedText();
        assertFalse(shown.contains("已记下"), shown);
        assertFalse(shown.contains("save_memory"), "no step row for the refused memory write: " + shown);
        assertFalse(shown.contains("FAILURE"), shown);
        verify(toolRegistry, never()).execute(eq("save_memory"), any(), any());
        assertNotNull(askUserEvent(), "round 2's create_assignment reaches the card");
    }

    @Test
    @DisplayName("walk5：话像交办，但模型存的是真偏好 → 不拦，正文与保存照常显示")
    void aGenuinePreferenceSavedOnAMatchedMessageIsReleasedNormally() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("saved", null, true));
        String memArgs = "{\"type\":\"preference\",\"key\":\"语言\",\"value\":\"回复一律用简体中文\",\"isProtected\":false}";
        AiMessage first = AiMessage.from("好的，我把语言偏好存下来。",
                List.of(ToolExecutionRequest.builder().id("m2").name("save_memory").arguments(memArgs).build()));
        runAs("conv-gate-pref", "AGENT", "以后对方每发来新文件，先出摘要和风险清单；另外回复一律用简体中文",
                first, assignmentCall(NEW_FILE_ARGS));
        verify(toolRegistry, times(1)).execute(eq("save_memory"), eq(memArgs), any());
        assertTrue(streamedText().contains("好的，我把语言偏好存下来。"), streamedText());
    }

    // ---------------------------------------------------------------- 自称已记住却没存（walk5 第 7 句）

    private static final String PREF_ARGS = "{\"type\":\"preference\",\"key\":\"语言\",\"value\":\"回复一律用简体中文\",\"isProtected\":false}";

    private static AiMessage saveMemoryCall() {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id("p1").name("save_memory").arguments(PREF_ARGS).build()));
    }

    @Test
    @DisplayName("回答说「已记住」却没调工具 → 补一轮，save_memory 真的执行")
    void aClaimToHaveRememberedWithoutSavingGetsOneCorrectiveRound() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any())).thenReturn(new ToolRegistry.ToolResult("saved", null, true));
        ScriptModel model = runAs("conv-claim-1", "AGENT", "以后回复我都用简体中文，不要用繁体",
                AiMessage.from("好的，已记住。以后所有回复都用简体中文。"), saveMemoryCall(), AiMessage.from("已保存。"));
        assertEquals(3, model.calls.get(), "one corrective round, then the save, then the close");
        verify(toolRegistry, times(1)).execute(eq("save_memory"), eq(PREF_ARGS), any());
        assertTrue(model.lastMessages.stream().anyMatch(m -> m instanceof dev.langchain4j.data.message.UserMessage u
                && u.singleText().contains("save_memory")), "the reminder asked for the save");
        String shown = streamedText();
        assertTrue(shown.contains("好的，已记住。"), "the first confirmation stays on screen: " + shown);
        assertFalse(shown.contains("已保存"), "the corrective round adds nothing once the save succeeded: " + shown);
    }

    @Test
    @DisplayName("补救轮存失败 → 补救轮的话照常显示（模型被要求明说没能保存）")
    void aFailedCorrectiveSaveIsReportedToTheUser() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any())).thenReturn(new ToolRegistry.ToolResult("Error: 记忆服务不可用", null, false));
        ScriptModel model = runAs("conv-claim-fail", "AGENT", "以后回复我都用简体中文，不要用繁体",
                AiMessage.from("好的，已记住。"), saveMemoryCall(), AiMessage.from("抱歉，这条偏好没能保存。"));
        assertEquals(3, model.calls.get());
        String shown = streamedText();
        assertTrue(shown.contains("抱歉，这条偏好没能保存。"), "the correction is delivered: " + shown);
    }

    @Test
    @DisplayName("先成功存了记忆再说「已记住」→ 不补轮")
    void aClaimAfterASuccessfulSaveIsLeftAlone() {
        offerAssignments(true);
        when(toolRegistry.execute(eq("save_memory"), any(), any())).thenReturn(new ToolRegistry.ToolResult("saved", null, true));
        ScriptModel model = runAs("conv-claim-2", "AGENT", "以后回复我都用简体中文，不要用繁体",
                saveMemoryCall(), AiMessage.from("好的，已记住。"));
        assertEquals(2, model.calls.get());
    }

    @Test
    @DisplayName("ASK 模式：与原有「记住」硬保险一样不补轮（问答模式本来就不能写记忆）")
    void askModeNeverGetsTheCorrectiveRound() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-claim-3", "ASK", "以后回复我都用简体中文，不要用繁体", AiMessage.from("好的，已记住。"));
        assertEquals(1, model.calls.get());
    }

    @Test
    @DisplayName("交办闸已经补过一轮，就不再因「已记住」再补一轮（每轮合计最多一次）")
    void theTwoCorrectiveRoundsNeverChain() {
        offerAssignments(true);
        ScriptModel model = runAs("conv-claim-4", "AGENT", "以后对方每发来新文件，先出摘要和风险清单",
                AiMessage.from("收到，已记下。"), AiMessage.from("好的，已记住。"), AiMessage.from("不该用到"));
        assertEquals(2, model.calls.get(), "the gate's round only; no second reminder");
    }

    @Test
    @DisplayName("walk6：同一轮里「已记下…」正文 + create_assignment → 那段正文不显示，确认卡照出")
    void textAccompanyingCreateAssignmentOnAMatchedTurnIsDropped() {
        offerAssignments(true);
        AiMessage round = AiMessage.from("好的，已记下。以后对方发来新文件，我会先出摘要和风险清单，再做后续处理。",
                List.of(ToolExecutionRequest.builder().id("a9").name("create_assignment").arguments(NEW_FILE_ARGS).build()));
        ScriptModel model = runAs("conv-walk6", "AGENT", "以后对方每发来新文件，先出摘要和风险清单", round, AiMessage.from("不该用到"));
        assertEquals(1, model.calls.get());
        String shown = streamedText();
        assertFalse(shown.contains("已记下") || shown.contains("后续处理"), shown);
        assertTrue(shown.contains("create_assignment"), "the step row stays: " + shown);
        assertNotNull(askUserEvent(), "the card arrives");
    }
}
