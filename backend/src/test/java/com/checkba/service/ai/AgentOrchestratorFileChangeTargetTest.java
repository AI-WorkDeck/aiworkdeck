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
import com.checkba.service.ai.tools.ToolMeta;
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
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * file_change 该指名道姓地报「改了哪份文件」（dev-board#852）。
 *
 * <p>病灶：sheet_* / doc_* / slide_* 直接作用于编辑器里当前打开的那份文档，
 * {@code @ToolMeta} 没有 fileArg，applyToolSideEffects 于是把文件名兜底成字面量
 * {@code "Current Document"} 推给前端。改动卡片按名字去项目里找这份文件，找不到，
 * 在用户刚看着 AI 改完的那份表格上弹一句「未找到文件: Current Document」。
 * 而编排器此刻明明知道活跃文档的 id 与名字（RunGuard.activeFileId / activeFileName）。
 */
class AgentOrchestratorFileChangeTargetTest {

    private static final String MODEL = "qwen/qwen3.7-flash";

    private ChatModelFactory chatModelFactory;
    private SseEmitterService sse;
    private AgentRunStateService runState;
    private ProjectAiMessageService messageService;
    private ToolRegistry toolRegistry;
    private TodoListService todoListService;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;
    private ProjectFileService projectFileService;
    private ConversationFileChangeService fileChangeService;
    private DocumentCheckpointService checkpointService;

    /** 按脚本逐轮吐内容的模型，同时留下最后一轮收到的完整消息栈 */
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
                        SystemMessage.from("system"), UserMessage.from("读一下这份合同"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        todoListService = mock(TodoListService.class);
        projectFileService = mock(ProjectFileService.class);
        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        fileChangeService = mock(ConversationFileChangeService.class);
        checkpointService = mock(DocumentCheckpointService.class);
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                projectFileService, mock(EditorBridgeService.class),
                fileChangeService, todoListService,
                checkpointService, runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private void run(String conversationId, String activeId, String activeName, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setClientRequestId("request-" + conversationId);
        request.setMessage("在末尾新增一行");
        request.setModel(MODEL);
        if (activeId != null) {
            AiAgentController.ContextItem active = new AiAgentController.ContextItem();
            active.setId(activeId);
            active.setName(activeName);
            active.setFileType("xlsx");
            request.setActiveContext(active);
        }
        orchestrator.handleUserMessage(request, 7L);
    }

    @Test void lateChildResultRetainsOriginalAssistantIdentityAfterAnotherRunStarts() throws Exception {
        var captured = new java.util.concurrent.atomic.AtomicReference<com.checkba.service.ai.tools.ToolContext>();
        var file = new com.checkba.model.entity.ProjectFile();
        file.setId(99L); file.setProjectId(1L); file.setName("迟到的成果.docx");
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(file));
        var sequence = new java.util.concurrent.atomic.AtomicLong(700L);
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(3) != null ? inv.getArgument(3) : sequence.incrementAndGet());
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            captured.set(inv.getArgument(2));
            return new ToolRegistry.ToolResult("{\"success\":false,\"error\":\"timed out\"}", null, false);
        });
        run("same-conversation", null, null, call("dispatch_subtask", "{}"), AiMessage.from("子任务超时"));
        run("same-conversation", null, null, AiMessage.from("新一轮完成"));
        org.mockito.Mockito.doThrow(new RuntimeException("temporary metadata outage")).doNothing()
                .when(fileChangeService).saveFileChange("same-conversation", "迟到的成果.docx", "ADDED", 99L, 1L, 701L);
        captured.get().fileChangeListener().accept(99L, "ADDED");
        captured.get().fileChangeListener().accept(99L, "ADDED");
        var events = eventDataAll("file_change");
        assertEquals(1, events.size(), "snapshot and listener cannot duplicate the same result");
        assertEquals(701L, json(events.get(0)).path("assistantMessageId").asLong());
        verify(fileChangeService, org.mockito.Mockito.times(2)).saveFileChange("same-conversation", "迟到的成果.docx", "ADDED", 99L, 1L, 701L);
    }

    private List<String> eventDataAll(String event) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < sseEvents.size(); i++) {
            if (event.equals(sseEvents.get(i))) out.add(sseData.get(i));
        }
        return out;
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String s) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(s);
    }

    @ToolMeta(displayName = "写入单元格", category = "document", fileEffect = "MODIFIED")
    public void fakeSheetWriteCells() {
    }

    @ToolMeta(displayName = "新建表格文件", category = "document", fileEffect = "ADDED")
    public void fakeSheetCreateFile() {
    }

    @ToolMeta(displayName = "PDF 高亮", category = "pdf", fileEffect = "MODIFIED")
    public void fakePdfHighlight() {
    }

    /** Same @ToolMeta as FileTools.write_file: the annotation describes create mode only. */
    @ToolMeta(displayName = "写入文件", category = "file", fileEffect = "ADDED", fileArg = "fileName", refreshFiles = true)
    public void fakeWriteFile() {
    }

    @Test
    @DisplayName("巡检 1202-2230：write_file 整篇覆盖已有 .md 是 MODIFIED，报那份文件的真名与 id，不是「当前文档 · 已新建」")
    void textOverwriteIsReportedAsModifiedOnTheRealFile() throws Exception {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(31L);
        f.setName("Untitled Markdown.md");
        when(projectFileService.getFile(31L)).thenReturn(f);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 Untitled Markdown.md（120 字符）。改动已进入版本记录。", tool("fakeWriteFile", "write_file"), true));

        run("conv-2230-a", "31", null,
                call("write_file", "{\"content\":\"| 诉讼费 | 1200 |\",\"projectId\":1,\"mode\":\"overwrite\",\"fileId\":31}"),
                AiMessage.from("<final>已更新表格。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), "应恰好一条 file_change：" + sseEvents);
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertEquals("MODIFIED", d.path("changeType").asText(), changes.get(0));
        assertEquals("Untitled Markdown.md", d.path("fileName").asText(), changes.get(0));
        assertEquals(31L, d.path("fileId").asLong(), changes.get(0));
    }

    @Test
    @DisplayName("write_file 新建模式仍是 ADDED")
    void textCreateStaysAdded() throws Exception {
        assertTrue(AgentOrchestrator.isTextOverwrite("write_file", "{\"mode\":\"overwrite\",\"fileId\":31}"));
        assertTrue(AgentOrchestrator.isTextOverwrite("write_file", "{\"mode\":\" OVERWRITE \"}"));
        assertFalse(AgentOrchestrator.isTextOverwrite("write_file", "{\"fileName\":\"notes.md\",\"content\":\"x\"}"));
        assertFalse(AgentOrchestrator.isTextOverwrite("write_file", "{\"mode\":\"create\"}"));
        assertFalse(AgentOrchestrator.isTextOverwrite("write_docx", "{\"mode\":\"overwrite\"}"));
        assertFalse(AgentOrchestrator.isTextOverwrite("write_file", "not json"));
    }

    @Test
    @DisplayName("dev-board#2087：AI 改写不在编辑器里的 .md 前先建快照，写成功后记下 AI 写入的内容")
    void textOverwriteOfANonActiveFileIsCheckpointed() throws Exception {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(31L);
        f.setName("notes.md");
        when(projectFileService.getFile(31L)).thenReturn(f);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 notes.md（12 字符）。改动已进入版本记录。", tool("fakeWriteFile", "write_file"), true));

        run("conv-2087-a", null, null,
                call("write_file", "{\"content\":\"新内容\",\"mode\":\"overwrite\",\"fileId\":31}"),
                AiMessage.from("<final>已改写。</final>"));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(checkpointService, toolRegistry);
        order.verify(checkpointService).ensureCheckpoint("conv-2087-a", 31L, 7L);
        order.verify(toolRegistry).execute(any(), any(), any());
        order.verify(checkpointService).noteAiWrite("conv-2087-a", 31L);
    }

    @Test
    @DisplayName("dev-board#2087：text_find_replace 一处没命中，不记 AI 写入（文件没被 AI 改过）")
    void textFindReplaceWithoutHitsDoesNotRecordAnAiWrite() throws Exception {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(32L);
        f.setName("todo.txt");
        when(projectFileService.getFile(32L)).thenReturn(f);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                ToolRegistry.ToolResult.UNCHANGED_PREFIX + "未找到 \"甲\"（文件共 3 字符）。",
                tool("fakeWriteFile", "text_find_replace"), true));

        run("conv-2087-b", null, null,
                call("text_find_replace", "{\"fileId\":32,\"find\":\"甲\",\"replace\":\"乙\",\"replaceAll\":true}"),
                AiMessage.from("<final>没有找到。</final>"));

        verify(checkpointService).ensureCheckpoint("conv-2087-b", 32L, 7L);
        verify(checkpointService, org.mockito.Mockito.never()).noteAiWrite(any(), any());
    }

    @ToolMeta(displayName = "文本查找替换", category = "file", fileEffect = "MODIFIED")
    public void fakeTextFindReplace() {
    }

    private boolean bubbleEndDocumentEdited() throws Exception {
        List<String> ends = eventDataAll("bubble_end");
        assertFalse(ends.isEmpty(), "应有 bubble_end：" + sseEvents);
        return json(ends.get(ends.size() - 1)).path("documentEdited").asBoolean();
    }

    @Test
    @DisplayName("dev-board#2087：write_file 覆盖已建快照的 .md → bubble_end.documentEdited=true，撤销入口才会出现")
    void textOverwriteWithCheckpointMarksDocumentEdited() throws Exception {
        when(checkpointService.hasCheckpoint("conv-2087-c", 44L)).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 q2087-a.md（12 字符）。改动已进入版本记录。", tool("fakeWriteFile", "write_file"), true));

        run("conv-2087-c", null, null,
                call("write_file", "{\"content\":\"新内容\",\"mode\":\"overwrite\",\"fileId\":44}"),
                AiMessage.from("<final>已改写。</final>"));

        assertTrue(bubbleEndDocumentEdited(), "bubble_end：" + eventDataAll("bubble_end"));
    }

    @Test
    @DisplayName("dev-board#2087：text_find_replace 改了没打开的 .txt → documentEdited=true，且不给活跃文档 .md 建快照")
    void textFindReplaceOnClosedFileMarksDocumentEditedAndSkipsActiveDoc() throws Exception {
        when(checkpointService.hasCheckpoint("conv-2087-d", 45L)).thenReturn(true);
        ToolRegistry.RegisteredTool findReplace = tool("fakeTextFindReplace", "text_find_replace");
        when(toolRegistry.resolve("text_find_replace")).thenReturn(java.util.Optional.of(findReplace));
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已替换 1 处。改动已进入版本记录。", findReplace, true));

        run("conv-2087-d", "44", "q2087-a.md",
                call("text_find_replace", "{\"fileId\":45,\"find\":\"甲\",\"replace\":\"乙\",\"replaceAll\":true}"),
                AiMessage.from("<final>已替换。</final>"));

        assertTrue(bubbleEndDocumentEdited(), "bubble_end：" + eventDataAll("bubble_end"));
        verify(checkpointService).ensureCheckpoint("conv-2087-d", 45L, 7L);
        verify(checkpointService, org.mockito.Mockito.never()).ensureCheckpoint("conv-2087-d", 44L, 7L);
    }

    @Test
    @DisplayName("dev-board#2087：没写东西（未命中）或没建成快照 → documentEdited 保持 false，不给撤不了的撤销")
    void noWriteOrNoCheckpointLeavesDocumentEditedFalse() throws Exception {
        when(checkpointService.hasCheckpoint("conv-2087-e", 46L)).thenReturn(true);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                ToolRegistry.ToolResult.UNCHANGED_PREFIX + "未找到 \"甲\"。",
                tool("fakeWriteFile", "text_find_replace"), true));
        run("conv-2087-e", null, null,
                call("text_find_replace", "{\"fileId\":46,\"find\":\"甲\",\"replace\":\"乙\",\"replaceAll\":true}"),
                AiMessage.from("<final>没有找到。</final>"));
        assertFalse(bubbleEndDocumentEdited(), "未命中：" + eventDataAll("bubble_end"));

        sseEvents.clear();
        sseData.clear();
        // 空文件建不了快照（ensureCheckpoint 跳过 0 字节），hasCheckpoint 为 false
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 empty.md（3 字符）。", tool("fakeWriteFile", "write_file"), true));
        run("conv-2087-f", null, null,
                call("write_file", "{\"content\":\"新内容\",\"mode\":\"overwrite\",\"fileId\":47}"),
                AiMessage.from("<final>已改写。</final>"));
        assertFalse(bubbleEndDocumentEdited(), "无快照：" + eventDataAll("bubble_end"));
    }

    @Test
    void textEditTargetOnlyForTextWrites() {
        assertEquals(31L, AgentOrchestrator.textEditTarget("write_file", "{\"mode\":\"overwrite\",\"fileId\":31}"));
        assertEquals(32L, AgentOrchestrator.textEditTarget("text_find_replace", "{\"fileId\":\"32\"}"));
        assertEquals(null, AgentOrchestrator.textEditTarget("write_file", "{\"fileName\":\"a.md\",\"content\":\"x\"}"));
        assertEquals(null, AgentOrchestrator.textEditTarget("doc_find_replace", "{\"fileId\":5}"));
        assertEquals(null, AgentOrchestrator.textEditTarget("text_find_replace", "not json"));
    }

    @ToolMeta(displayName = "出图", category = "document", fileEffect = "ADDED")
    public void fakeTimelineRender() {
    }

    @Test
    @DisplayName("dev-board#2130：出图失败后回答说「图已完整保存」，回答末尾如实补「这次没有生成新图」")
    void failedRenderGetsAnHonestNoticeWhateverTheAnswerSays() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "错误：出图失败：产物未能写入项目。", tool("fakeTimelineRender", "litigation_timeline_render"), true));

        run("conv-2130-a", null, null,
                call("litigation_timeline_render", "{\"projectId\":7,\"diagramName\":\"买卖合同纠纷事实经过时间轴\"}"),
                AiMessage.from("<final>该图已完整存在，交付已完成并保存，无需重新生成。</final>"));

        String streamed = String.join("", eventDataAll("text_delta"));
        assertTrue(streamed.contains("这次没有生成新图") || streamed.contains("no new diagram was produced"), streamed);
        ArgumentCaptor<String> saved = ArgumentCaptor.forClass(String.class);
        verify(messageService, org.mockito.Mockito.atLeastOnce())
                .upsertAssistantMessage(any(), any(), any(), any(), saved.capture());
        assertTrue(saved.getAllValues().stream().anyMatch(c -> c.contains("这次没有生成新图")
                || c.contains("no new diagram was produced")), saved.getAllValues().toString());
    }

    @Test
    @DisplayName("dev-board#2130：只认登记的产物——成功出图、同一份 items 的短路都算交付；失败后再成功不补说明")
    void diagramNoticeFollowsTheRenderResultOnly() {
        com.checkba.model.entity.ProjectFile svg = new com.checkba.model.entity.ProjectFile();
        svg.setId(901L);
        svg.setName("时间轴.svg");
        svg.setProjectId(7L);
        String delivered = com.checkba.service.ai.tools.GeneratedFileLocation.createdResults(List.of(svg), "[本图已交付]");

        AgentOrchestrator.RunGuard none = new AgentOrchestrator.RunGuard("c", "r", 1L);
        assertEquals(null, AgentOrchestrator.diagramNotDeliveredNotice(none), "no render this turn: nothing to say");

        AgentOrchestrator.RunGuard failed = new AgentOrchestrator.RunGuard("c", "r", 1L);
        AgentOrchestrator.noteDiagramRender(failed, "litigation_render", "出图被拦下：标题过长");
        assertNotNull(AgentOrchestrator.diagramNotDeliveredNotice(failed));

        AgentOrchestrator.RunGuard retried = new AgentOrchestrator.RunGuard("c", "r", 1L);
        AgentOrchestrator.noteDiagramRender(retried, "litigation_timeline_render", "错误：出图失败：产物未能写入项目。");
        AgentOrchestrator.noteDiagramRender(retried, "litigation_timeline_render", delivered);
        assertEquals(null, AgentOrchestrator.diagramNotDeliveredNotice(retried));

        AgentOrchestrator.RunGuard repeat = new AgentOrchestrator.RunGuard("c", "r", 1L);
        AgentOrchestrator.noteDiagramRender(repeat, "litigation_timeline_render",
                ToolRegistry.ToolResult.UNCHANGED_PREFIX + "[本图已交付]");
        assertEquals(null, AgentOrchestrator.diagramNotDeliveredNotice(repeat));

        AgentOrchestrator.RunGuard other = new AgentOrchestrator.RunGuard("c", "r", 1L);
        AgentOrchestrator.noteDiagramRender(other, "write_file", "Error: x");
        assertEquals(null, AgentOrchestrator.diagramNotDeliveredNotice(other));
    }

    private ToolRegistry.RegisteredTool tool(String methodName, String toolName) throws Exception {
        java.lang.reflect.Method m = getClass().getDeclaredMethod(methodName);
        return new ToolRegistry.RegisteredTool(this, m,
                ToolSpecification.builder().name(toolName).build(),
                m.getAnnotation(ToolMeta.class), false);
    }

    private static AiMessage call(String name, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder()
                .id("t1").name(name).arguments(args).build()));
    }

    private static final String WRITE_ARGS = "{\"range\":\"A8\",\"valuesJson\":\"[[\\\"x\\\"]]\"}";

    @Test
    @DisplayName("有活跃文档：file_change 报活跃文档的真名与 id，而不是 Current Document")
    void activeDocumentIsNamedWithId() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 1 个单元格。", tool("fakeSheetWriteCells", "sheet_write_cells"), true));

        run("conv-852-a", "42", "重大合同清单.xlsx",
                call("sheet_write_cells", WRITE_ARGS), AiMessage.from("<final>已新增一行。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), "应恰好一条 file_change：" + sseEvents);
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertEquals("重大合同清单.xlsx", d.path("fileName").asText(), "file_change 原文：" + changes.get(0));
        assertEquals(42L, d.path("fileId").asLong(), "file_change 要带 fileId：" + changes.get(0));
        assertEquals("MODIFIED", d.path("changeType").asText());
    }

    @Test
    @DisplayName("活跃文档只有 id 没有名字（中途 doc_open_file 换了文档）：按 id 查回真名")
    void activeDocumentNameResolvedById() throws Exception {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(42L);
        f.setName("重大合同清单.xlsx");
        when(projectFileService.getFile(42L)).thenReturn(f);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 1 个单元格。", tool("fakeSheetWriteCells", "sheet_write_cells"), true));

        run("conv-852-b", "42", null,
                call("sheet_write_cells", WRITE_ARGS), AiMessage.from("<final>已新增一行。</final>"));

        com.fasterxml.jackson.databind.JsonNode d = json(eventDataAll("file_change").get(0));
        assertEquals("重大合同清单.xlsx", d.path("fileName").asText());
        assertEquals(42L, d.path("fileId").asLong());
    }

    @Test
    @DisplayName("没有活跃文档：仍发 MODIFIED（检查点/改动卡片依赖它），但不再出现 Current Document 字面量")
    void noActiveDocumentStillNotifiesWithoutLiteral() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已写入 1 个单元格。", tool("fakeSheetWriteCells", "sheet_write_cells"), true));

        run("conv-852-c", null, null,
                call("sheet_write_cells", WRITE_ARGS), AiMessage.from("<final>已新增一行。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), "没有活跃文档也要发 MODIFIED：" + sseEvents);
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertEquals("MODIFIED", d.path("changeType").asText());
        assertEquals("当前文档", d.path("fileName").asText(), "file_change 原文：" + changes.get(0));
        assertTrue(d.path("fileId").isNull() || d.path("fileId").isMissingNode(),
                "不知道是哪份文件就不能编一个 id：" + changes.get(0));
        assertFalse(changes.get(0).contains("Current Document"), changes.get(0));
    }

    @Test
    @DisplayName("新建文件的工具不能被记在活跃文档头上")
    void newDocumentToolIsNotAttributedToActiveDocument() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已创建 费用明细表.xlsx。", tool("fakeSheetCreateFile", "sheet_create_file"), true));

        run("conv-852-d", "42", "重大合同清单.xlsx",
                call("sheet_create_file", "{\"fileName\":\"费用明细表.xlsx\",\"projectId\":1}"),
                AiMessage.from("<final>已新建。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), sseEvents.toString());
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertNotEquals("重大合同清单.xlsx", d.path("fileName").asText(), changes.get(0));
        assertFalse(d.path("fileId").asLong() == 42L, changes.get(0));
        assertFalse(changes.get(0).contains("Current Document"), changes.get(0));
    }

    @Test
    void generatedFileChangeUsesStructuredIdAndActualName() throws Exception {
        var created = new com.checkba.model.entity.ProjectFile();
        created.setId(99L); created.setProjectId(1L); created.setName("费用明细表 (1).xlsx");
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(created));
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "{\"status\":\"success\",\"db_id\":99}", tool("fakeSheetCreateFile", "sheet_create_file"), true));
        run("conv-1181-id", "42", "材料.xlsx", call("sheet_create_file", "{\"fileName\":\"费用明细表.xlsx\"}"), AiMessage.from("完成"));
        var d = json(eventDataAll("file_change").get(0));
        assertEquals(99, d.path("fileId").asLong());
        assertEquals("request-conv-1181-id", d.path("clientRequestId").asText());
        assertEquals("conv-1181-id", d.path("conversationId").asText());
        assertEquals("费用明细表 (1).xlsx", d.path("fileName").asText());
        org.mockito.Mockito.verify(fileChangeService).saveFileChange(
                "conv-1181-id", "费用明细表 (1).xlsx", "ADDED", 99L, 1L, 1L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"slide_create_file", "sheet_create_file", "doc_start_stream"})
    void editsAfterCreatingAndOpeningAFileFollowItsVerifiedIdentity(String createTool) throws Exception {
        String extension = createTool.startsWith("slide") ? "pptx" : createTool.startsWith("sheet") ? "xlsx" : "docx";
        String editTool = createTool.startsWith("slide") ? "slide_set_shape_text"
                : createTool.startsWith("sheet") ? "sheet_write_cells" : "doc_modify_paragraph";
        var created = new com.checkba.model.entity.ProjectFile();
        created.setId(99L); created.setProjectId(1L); created.setName("新成果 (1)." + extension);
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(created));
        var edit = tool("fakeSheetWriteCells", editTool);
        when(toolRegistry.resolve(editTool)).thenReturn(java.util.Optional.of(edit));
        var contexts = new ArrayList<com.checkba.service.ai.tools.ToolContext>();
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            contexts.add(inv.getArgument(2));
            return createTool.equals(inv.getArgument(0))
                    ? new ToolRegistry.ToolResult("{\"status\":\"success\",\"db_id\":99}",
                            tool("fakeSheetCreateFile", createTool), true)
                    : new ToolRegistry.ToolResult("已修改", edit, true);
        });
        run("conv-created-active", "42", "reference.docx", call(createTool, "{}"),
                call(editTool, "{}"), AiMessage.from("完成"));
        assertEquals(42L, contexts.get(0).activeFileId());
        assertEquals(99L, contexts.get(1).activeFileId());
        var changes = eventDataAll("file_change");
        assertEquals(2, changes.size());
        assertEquals("ADDED", json(changes.get(0)).path("changeType").asText());
        assertEquals("MODIFIED", json(changes.get(1)).path("changeType").asText());
        for (String change : changes) {
            assertEquals(99L, json(change).path("fileId").asLong());
            assertEquals(created.getName(), json(change).path("fileName").asText());
        }
        verify(checkpointService).ensureCheckpoint("conv-created-active", 99L, 7L);
        org.mockito.Mockito.verify(checkpointService, org.mockito.Mockito.never())
                .ensureCheckpoint(anyString(), org.mockito.ArgumentMatchers.eq(42L), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"foreign", "deleted", "folder", "missing", "failed", "existing-stream"})
    void unverifiedOrExistingFileCreationCannotRebindTheActiveDocument(String scenario) throws Exception {
        var created = new com.checkba.model.entity.ProjectFile();
        created.setId(99L); created.setProjectId("foreign".equals(scenario) ? 2L : 1L);
        created.setName("未验证成果.pptx"); created.setIsDeleted("deleted".equals(scenario));
        created.setIsFolder("folder".equals(scenario));
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(created));
        String createTool = "existing-stream".equals(scenario) ? "doc_start_stream" : "slide_create_file";
        String output = "missing".equals(scenario) ? "已创建"
                : "failed".equals(scenario) ? "{\"error\":\"failed\"}"
                : "{\"status\":\"success\",\"db_id\":99}";
        var contexts = new ArrayList<com.checkba.service.ai.tools.ToolContext>();
        var edit = tool("fakeSheetWriteCells", "doc_modify_paragraph");
        when(toolRegistry.resolve("doc_modify_paragraph")).thenReturn(java.util.Optional.of(edit));
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            contexts.add(inv.getArgument(2));
            return createTool.equals(inv.getArgument(0))
                    ? new ToolRegistry.ToolResult(output, tool("fakeSheetCreateFile", createTool), true)
                    : new ToolRegistry.ToolResult("已修改", edit, true);
        });
        run("conv-not-created-active", "42", "reference.docx",
                call(createTool, "existing-stream".equals(scenario) ? "{\"fileId\":42}" : "{}"),
                call("doc_modify_paragraph", "{}"), AiMessage.from("完成"));
        assertEquals(42L, contexts.get(1).activeFileId());
        var changes = eventDataAll("file_change");
        var last = json(changes.get(changes.size() - 1));
        assertEquals(42L, last.path("fileId").asLong());
        assertEquals("reference.docx", last.path("fileName").asText());
        verify(checkpointService).ensureCheckpoint("conv-not-created-active", 42L, 7L);
    }

    @ToolMeta(displayName = "生成PPT演示文稿", category = "pptx", fileEffect = "ADDED", fileArg = "fileName")
    public void fakePptxGenerate() {}

    /** pptx_generate only opens the options dialog; no 「已创建」 card until the deck really exists. */
    @Test
    void pptOptionsDialogIsNotReportedAsACreatedFile() throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已唤起 PPT 生成配置界面，请在界面上选择生成选项（可编辑版/纯图片版）并确认。等待用户操作...",
                tool("fakePptxGenerate", "pptx_generate"), true));
        run("conv-ppt-dialog", null, null, call("pptx_generate", "{\"topic\":\"x\",\"fileName\":\"汇报\"}"),
                AiMessage.from("请在弹窗里确认"));
        assertTrue(eventDataAll("file_change").isEmpty(), "the deck is made later, in the background");
        org.mockito.Mockito.verifyNoInteractions(fileChangeService);
    }

    @ToolMeta(displayName = "Generate litigation diagram", category = "litigation-visual",
            fileEffect = "ADDED", fileArg = "diagramName", refreshFiles = true)
    public void fakeLitigationRender() {}

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"litigation_render", "litigation_timeline_render"})
    void litigationWithoutVerifiedFilesCannotReportAnAddedPlaceholder(String toolName) throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "出图被拦下：尚未完成确认。", tool("fakeLitigationRender", toolName), true));
        run("conv-litigation-unverified", null, null, call(toolName, "{}"), AiMessage.from("请先确认"));
        assertTrue(eventDataAll("file_change").isEmpty(), "No current-document placeholder may be created");
        org.mockito.Mockito.verifyNoInteractions(fileChangeService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"litigation_render", "litigation_timeline_render"})
    void litigationNameAloneCannotReportANewFile(String toolName) throws Exception {
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "{\"status\":\"success\",\"files\":[]}", tool("fakeLitigationRender", toolName), true));
        run("conv-litigation-name", "42", "reference.docx",
                call(toolName, "{\"diagramName\":\"Timeline\"}"), AiMessage.from("完成"));
        assertTrue(eventDataAll("file_change").isEmpty(), "A diagram name is not a registered project file");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"litigation_render", "litigation_timeline_render"})
    void litigationReportsEveryVerifiedArtifactByItsRealIdentity(String toolName) throws Exception {
        var files = new ArrayList<com.checkba.model.entity.ProjectFile>();
        for (int index = 0; index < 3; index++) {
            var file = new com.checkba.model.entity.ProjectFile();
            file.setId(99L + index); file.setProjectId(1L);
            file.setName("Timeline (1)." + List.of("drawio", "svg", "png").get(index));
            files.add(file);
            when(projectFileService.findFile(file.getId())).thenReturn(java.util.Optional.of(file));
        }
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                com.checkba.service.ai.tools.GeneratedFileLocation.createdResults(files, "Saved"),
                tool("fakeLitigationRender", toolName), true));
        run("conv-litigation-files", null, null,
                call(toolName, "{\"diagramName\":\"Timeline\"}"), AiMessage.from("完成"));
        var changes = eventDataAll("file_change");
        assertEquals(3, changes.size());
        for (int index = 0; index < 3; index++) {
            var change = json(changes.get(index));
            assertEquals(files.get(index).getId(), change.path("fileId").asLong());
            assertEquals(files.get(index).getName(), change.path("fileName").asText());
            assertEquals("ADDED", change.path("changeType").asText());
        }
    }

    @ToolMeta(displayName = "导出 PDF", category = "files", refreshFiles = true)
    public void fakePdfExport() {}

    @Test void exportedPdfReportsOnlyTheConfirmedNewFileNotTheActiveSource() throws Exception {
        var created = new com.checkba.model.entity.ProjectFile();
        created.setId(99L); created.setProjectId(1L); created.setName("合同.pdf");
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(created));
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "{\"status\":\"success\",\"db_id\":99}", tool("fakePdfExport", "doc_export_pdf"), true));
        run("conv-export-id", "42", "合同.docx", call("doc_export_pdf", "{}"), AiMessage.from("完成"));
        assertEquals(1, eventDataAll("file_change").size());
        var change = json(eventDataAll("file_change").get(0));
        assertEquals(99L, change.path("fileId").asLong());
        assertEquals("ADDED", change.path("changeType").asText());
        org.mockito.Mockito.verify(fileChangeService).saveFileChange("conv-export-id", "合同.pdf", "ADDED", 99L, 1L, 1L);
    }

    @Test void subtaskPartialFailureReportsSavedFilesButRejectsForeignAndDeletedIdentities() throws Exception {
        for (long id : new long[]{99, 100, 101}) {
            var file = new com.checkba.model.entity.ProjectFile();
            file.setId(id); file.setProjectId(id == 100 ? 2L : 1L); file.setName("文件" + id);
            file.setIsDeleted(id == 101);
            when(projectFileService.findFile(id)).thenReturn(java.util.Optional.of(file));
        }
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "{\"subtaskId\":\"child\",\"success\":false,\"error\":\"later failed\",\"fileChanges\":[{\"fileId\":99,\"changeType\":\"ADDED\"},{\"fileId\":100,\"changeType\":\"ADDED\"},{\"fileId\":101,\"changeType\":\"ADDED\"}]}",
                tool("fakePdfExport", "dispatch_subtask"), true));
        run("conv-sub-files", "42", "原件.docx", call("dispatch_subtask", "{}"), AiMessage.from("部分完成"));
        assertEquals(1, eventDataAll("file_change").size());
        assertEquals(99L, json(eventDataAll("file_change").get(0)).path("fileId").asLong());
    }

    @Test
    void defaultOutputFolderIsCapturedFromValidatedInitialActiveFile() throws Exception {
        var source = new com.checkba.model.entity.ProjectFile();
        source.setId(42L); source.setProjectId(1L); source.setParentId(7L);
        var folder = new com.checkba.model.entity.ProjectFile();
        folder.setId(7L); folder.setProjectId(1L); folder.setIsFolder(true);
        when(projectFileService.findFile(42L)).thenReturn(java.util.Optional.of(source));
        when(projectFileService.findFile(7L)).thenReturn(java.util.Optional.of(folder));
        var contexts = new ArrayList<com.checkba.service.ai.tools.ToolContext>();
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            contexts.add(inv.getArgument(2));
            return new ToolRegistry.ToolResult("已创建", tool("fakeSheetCreateFile", "sheet_create_file"), true);
        });
        run("conv-1181-folder", "42", "材料.xlsx", call("sheet_create_file", "{}"), AiMessage.from("完成"));
        var data = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(contexts.get(0));
        assertEquals(7, data.path("defaultOutputFolderId").asLong(), "创建工具必须接到本轮源目录");
    }

    @Test
    void openingReferenceFileDoesNotChangeFrozenOutputFolder() throws Exception {
        var source = new com.checkba.model.entity.ProjectFile();
        source.setId(42L); source.setProjectId(1L); source.setParentId(7L);
        var folder = new com.checkba.model.entity.ProjectFile();
        folder.setId(7L); folder.setProjectId(1L); folder.setIsFolder(true);
        when(projectFileService.findFile(42L)).thenReturn(java.util.Optional.of(source));
        when(projectFileService.findFile(7L)).thenReturn(java.util.Optional.of(folder));
        var contexts = new ArrayList<com.checkba.service.ai.tools.ToolContext>();
        when(toolRegistry.execute(any(), any(), any())).thenAnswer(inv -> {
            contexts.add(inv.getArgument(2));
            return new ToolRegistry.ToolResult("已完成", null, true);
        });
        run("conv-1181-reference", "42", "材料.xlsx", call("doc_open_file", "{\"fileId\":90}"),
                call("sheet_create_file", "{}"), AiMessage.from("完成"));
        assertEquals(2, contexts.size());
        assertTrue(contexts.stream().allMatch(c -> Long.valueOf(7).equals(c.defaultOutputFolderId())));
    }

    @Test
    void generatedResultCannotExposeAnotherProjectsFileId() throws Exception {
        var foreign = new com.checkba.model.entity.ProjectFile();
        foreign.setId(99L); foreign.setProjectId(2L); foreign.setName("其他项目文件.xlsx");
        when(projectFileService.findFile(99L)).thenReturn(java.util.Optional.of(foreign));
        when(projectFileService.getFile(99L)).thenReturn(foreign);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "{\"status\":\"success\",\"db_id\":99}", tool("fakeSheetCreateFile", "sheet_create_file"), true));
        run("conv-1181-foreign", "42", "材料.xlsx", call("sheet_create_file", "{\"fileId\":99}"), AiMessage.from("完成"));
        assertTrue(eventDataAll("file_change").isEmpty(), "A foreign id must not create even a placeholder result row");
        org.mockito.Mockito.verifyNoInteractions(fileChangeService);
    }

    @Test
    @DisplayName("非活跃文档工具带数字 fileId 参数（pdf_* / text_* 一族）：按 id 查回真名，file_change 带该 id")
    void fileIdArgumentResolvedToRealName() throws Exception {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(12L);
        f.setName("尽调底稿-营业执照.pdf");
        when(projectFileService.getFile(12L)).thenReturn(f);
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已高亮 2 处。", tool("fakePdfHighlight", "pdf_highlight"), true));

        // 活跃文档是另一份：不能把 PDF 的改动记在它头上
        run("conv-852-e", "42", "重大合同清单.xlsx",
                call("pdf_highlight", "{\"fileId\":12,\"text\":\"统一社会信用代码\"}"),
                AiMessage.from("<final>已高亮。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), sseEvents.toString());
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertEquals("尽调底稿-营业执照.pdf", d.path("fileName").asText(), "file_change 原文：" + changes.get(0));
        assertEquals(12L, d.path("fileId").asLong(), "file_change 原文：" + changes.get(0));
    }

    @Test
    @DisplayName("fileId 参数指向查不到的文件：回落「当前文档」，fileId 为 null（不许编一个 id）")
    void unknownFileIdFallsBackWithoutId() throws Exception {
        when(projectFileService.getFile(404L)).thenThrow(new IllegalArgumentException("文件不存在: 404"));
        when(toolRegistry.execute(any(), any(), any())).thenReturn(new ToolRegistry.ToolResult(
                "已高亮 1 处。", tool("fakePdfHighlight", "pdf_highlight"), true));

        run("conv-852-f", "42", "重大合同清单.xlsx",
                call("pdf_highlight", "{\"fileId\":\"404\",\"text\":\"甲方\"}"),
                AiMessage.from("<final>已高亮。</final>"));

        List<String> changes = eventDataAll("file_change");
        assertEquals(1, changes.size(), sseEvents.toString());
        com.fasterxml.jackson.databind.JsonNode d = json(changes.get(0));
        assertEquals("当前文档", d.path("fileName").asText(), "file_change 原文：" + changes.get(0));
        assertTrue(d.path("fileId").isNull() || d.path("fileId").isMissingNode(), changes.get(0));
    }
}
