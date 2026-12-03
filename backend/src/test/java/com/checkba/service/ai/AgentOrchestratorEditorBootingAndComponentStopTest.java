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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#1016 / #1017 在编排器这一层的两条契约：
 * <ul>
 *   <li>编辑器仍在启动（EDITOR_BOOTING）不计入连续失败：三次也不触发「已连续 N 次失败」的收敛提示，
 *       打转干预也换成不诱导换路的专用提醒——那句提示曾被读成「改用新建文件」，一轮造出四份同名文档；</li>
 *   <li>工具发出 component_required 后本轮以「等待组件」收尾，不再把控制权交回模型。</li>
 * </ul>
 */
class AgentOrchestratorEditorBootingAndComponentStopTest {

    private static final String MODEL = "qwen/qwen3.7-flash";
    private static final String BOOTING =
            "{\"error\": \"编辑器仍在启动\", \"code\": \"EDITOR_BOOTING\", \"retryable\": true}";

    private ChatModelFactory chatModelFactory;
    private ToolRegistry toolRegistry;
    private EditorBridgeService bridge;
    private AgentRunStateService runState;
    private List<String> sseEvents;
    private List<String> sseData;
    private AgentOrchestrator orchestrator;

    private static final class ScriptModel implements StreamingChatLanguageModel {
        private final List<AiMessage> script;
        final AtomicInteger calls = new AtomicInteger();
        final List<List<ChatMessage>> seen = new CopyOnWriteArrayList<>();

        ScriptModel(List<AiMessage> script) {
            this.script = script;
        }

        @Override
        public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
            seen.add(new ArrayList<>(messages));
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
        SseEmitterService sse = mock(SseEmitterService.class);
        doAnswer(inv -> {
            sseEvents.add(inv.getArgument(1));
            sseData.add(String.valueOf((Object) inv.getArgument(2)));
            return null;
        }).when(sse).send(any(), any(), any());

        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        when(messageService.countByConversationId(any())).thenReturn(2L);
        when(messageService.listByConversationId(any()))
                .thenReturn(List.of(mock(ProjectAiMessage.class), mock(ProjectAiMessage.class)));
        when(messageService.upsertAssistantMessage(any(), any(), any(), any(), any())).thenReturn(1L);

        ContextAssemblerService assembler = mock(ContextAssemblerService.class);
        when(assembler.assemble(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new ArrayList<ChatMessage>(List.of(
                        SystemMessage.from("system"), UserMessage.from("把这份 PDF 精简一下"))));

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getAllSpecifications(any(), any())).thenReturn(List.of());
        when(toolRegistry.resolve(anyString())).thenReturn(java.util.Optional.empty());

        SkillRouter skillRouter = mock(SkillRouter.class);
        when(skillRouter.visibleTools(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(skillRouter.activeSkill(any())).thenReturn(java.util.Optional.empty());
        XmlToolCallParser parser = mock(XmlToolCallParser.class);
        when(parser.containsToolCall(any())).thenReturn(false);

        bridge = mock(EditorBridgeService.class);
        AiContextProperties contextProperties = new AiContextProperties();
        runState = new AgentRunStateService(
                mock(com.checkba.repository.AgentRunRecordRepository.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class));
        orchestrator = new AgentOrchestrator(
                chatModelFactory, messageService, sse, mock(TokenUsageService.class), assembler,
                toolRegistry, skillRouter, parser, mock(MemoryPipelineService.class),
                mock(ProjectFileService.class), bridge,
                mock(ConversationFileChangeService.class), mock(TodoListService.class),
                mock(DocumentCheckpointService.class), runState,
                mock(com.checkba.version.WorkSessionService.class), new AiFailoverProperties(),
                new RunLoopCompactor(contextProperties, new ContextCompressor(null, null, contextProperties)),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.telemetry.TelemetryTurnTracker.class),
                mock(com.checkba.service.telemetry.MatterClassifierService.class),
                new com.checkba.service.ai.OfficePassStateStore());
    }

    private ScriptModel run(String conversationId, AiMessage... script) {
        ScriptModel model = new ScriptModel(List.of(script));
        when(chatModelFactory.getStreamingChatModel(MODEL)).thenReturn(model);
        AiAgentController.AgentChatRequest request = new AiAgentController.AgentChatRequest();
        request.setProjectId(1L);
        request.setConversationId(conversationId);
        request.setMessage("把这份 PDF 精简一下");
        request.setModel(MODEL);
        orchestrator.handleUserMessage(request, 7L);
        return model;
    }

    private static AiMessage call(String id, String name, String args) {
        return AiMessage.from(List.of(ToolExecutionRequest.builder().id(id).name(name).arguments(args).build()));
    }

    private static List<String> toolResults(ScriptModel model) {
        List<ChatMessage> last = model.seen.get(model.seen.size() - 1);
        List<String> out = new ArrayList<>();
        for (ChatMessage m : last) {
            if (m instanceof ToolExecutionResultMessage t) out.add(t.text());
        }
        return out;
    }

    private static List<String> userTexts(ScriptModel model) {
        List<ChatMessage> last = model.seen.get(model.seen.size() - 1);
        List<String> out = new ArrayList<>();
        for (ChatMessage m : last) {
            if (m instanceof UserMessage u) out.add(u.singleText());
        }
        return out;
    }

    private String bubbleEnd() {
        for (int i = sseEvents.size() - 1; i >= 0; i--) {
            if ("bubble_end".equals(sseEvents.get(i))) return sseData.get(i);
        }
        return null;
    }

    @Test
    @DisplayName("EDITOR_BOOTING 连续三次：不触发「已连续 N 次失败」提示，打转提醒不诱导换路")
    void editorBootingThreeTimesNeverTriggersTheFailureNudge() {
        when(toolRegistry.execute(eq("doc_get_document_text"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult(BOOTING, null, true));

        ScriptModel model = run("conv-boot",
                call("t1", "doc_get_document_text", "{}"),
                call("t2", "doc_get_document_text", "{}"),
                call("t3", "doc_get_document_text", "{}"),
                AiMessage.from("<final>编辑器一直没加载好，请确认文档已打开。</final>"));

        assertEquals(4, model.calls.get(), "启动中的三次重试之后模型照常收尾");
        List<String> results = toolResults(model);
        assertEquals(3, results.size());
        for (String r : results) {
            assertFalse(r.contains("已连续"), "启动中不算失败，不该追加收敛提示：" + r);
            assertTrue(r.contains("EDITOR_BOOTING"), r);
        }
        String nudges = String.join("\n", userTexts(model));
        assertFalse(nudges.contains("改用其他工具"), "打转提醒不能诱导换路：" + nudges);
        assertTrue(nudges.contains("编辑器已连续多次仍在启动"), "应换成启动中专用提醒：" + nudges);
        assertTrue(nudges.contains("不要改用新建文件"), nudges);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-boot").status());
    }

    @Test
    @DisplayName("对照：普通失败连续三次照常触发收敛提示，且措辞不再说「停止当前思路」")
    void ordinaryFailuresStillNudgeWithoutSuggestingANewRoute() {
        when(toolRegistry.execute(eq("doc_find_replace"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("Error: 没找到要替换的文字", null, true));

        ScriptModel model = run("conv-fail",
                call("t1", "doc_find_replace", "{\"find\":\"a\"}"),
                call("t2", "doc_find_replace", "{\"find\":\"b\"}"),
                call("t3", "doc_find_replace", "{\"find\":\"c\"}"),
                AiMessage.from("<final>没找到。</final>"));

        List<String> results = toolResults(model);
        assertEquals(3, results.size());
        assertFalse(results.get(1).contains("已连续"));
        String third = results.get(2);
        assertTrue(third.contains("已连续 3 次工具执行失败"), third);
        assertFalse(third.contains("停止当前思路"), "这句曾被读成「换条路」：" + third);
        assertTrue(third.contains("不要为了绕开失败改用新建文件"), third);
        assertEquals(4, model.calls.get());
    }

    @Test
    @DisplayName("工具发出 component_required：本轮到此收尾（bubble_end awaiting_input + reason=component_required，运行状态 FINISHED），不再调模型")
    void componentRequiredEndsTheTurn() {
        when(toolRegistry.execute(eq("pdf_to_word"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("版式级转换需要本机组件……本轮到此为止。", null, true));
        when(bridge.consumeComponentWait("conv-comp")).thenReturn(true);

        ScriptModel model = run("conv-comp",
                AiMessage.from(List.of(
                        ToolExecutionRequest.builder().id("t1").name("pdf_to_word").arguments("{\"fileId\":7}").build(),
                        ToolExecutionRequest.builder().id("t2").name("write_docx").arguments("{}").build())),
                AiMessage.from("<final>不应走到这里</final>"));

        assertEquals(1, model.calls.get(), "等组件时不该再把控制权交回模型");
        String end = bubbleEnd();
        assertNotNull(end, sseEvents.toString());
        assertTrue(end.contains("\"status\":\"awaiting_input\""), end);
        assertTrue(end.contains("\"reason\":\"component_required\""), end);
        assertEquals(AgentRunStateService.RunStatus.FINISHED, runState.get("conv-comp").status(),
                "run_state 重连事件不带 reason，记 AWAITING_INPUT 会被刷新后的前端当成反问");
        org.mockito.Mockito.verify(toolRegistry, org.mockito.Mockito.never())
                .execute(eq("write_docx"), any(), any());
        assertTrue(sseData.stream().anyMatch(d -> d.contains("装好后会自动继续")), sseData.toString());
    }
    @Test
    void ocrChoiceUsesTheSameStopProtocolWithAccurateNotice() {
        when(toolRegistry.execute(eq("pdf_to_word"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("选择云端或本地后继续", null, true));
        when(bridge.consumeComponentWait("conv-ocr")).thenReturn(true);
        when(bridge.consumeOcrRouteWait("conv-ocr")).thenReturn(true);
        ScriptModel model = run("conv-ocr", AiMessage.from(List.of(
                ToolExecutionRequest.builder().id("t1").name("pdf_to_word").arguments("{\"fileId\":7}").build())),
                AiMessage.from("<final>不应再次调用模型</final>"));
        assertEquals(1, model.calls.get());
        assertTrue(sseData.stream().anyMatch(d -> d.contains("选择云端识别或本地处理")), sseData.toString());
        assertFalse(sseData.stream().anyMatch(d -> d.contains("请你确认下载")), sseData.toString());
        assertTrue(bubbleEnd().contains("component_required"));
    }


    // ---------- dev-board#1901：「每次询问」在对话里确认的整条接线 ----------

    /**
     * 工具读到一张要云端识别的图片 → 编排器把待确认文件变成 ocr_consent_required、本轮按「等组件」收尾、不再调模型；
     * 用户经 OcrConsentController 选择后，重跑同一工具：允许本次则放行识别，跳过则带「已跳过」说明且不再弹卡。
     * 拆掉任何一环（编排器不 drain、桥不发、控制器不记）这里都会红。
     */
    private com.checkba.service.ocr.OcrCloudConsent wireConsent(String conversation,
                                                                java.util.List<java.util.Map<String, Object>> sent,
                                                                java.util.List<String> gateResults) {
        com.checkba.service.SystemSettingService settings = mock(com.checkba.service.SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));   // 默认「每次询问」
        com.checkba.service.ocr.OcrCloudConsent consent = new com.checkba.service.ocr.OcrCloudConsent(settings);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "ocrCloudConsent", consent);
        java.util.concurrent.atomic.AtomicBoolean waiting = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> { sent.add(inv.getArgument(1)); waiting.set(true); return null; })
                .when(bridge).sendOcrConsentRequiredAction(eq(conversation), any());
        when(bridge.consumeComponentWait(conversation)).thenAnswer(inv -> waiting.get());
        when(bridge.consumeOcrConsentWait(conversation)).thenAnswer(inv -> waiting.getAndSet(false));
        // 工具读图：与 ProjectFileTextExtractor 一样在一轮的工具上下文里问同意闸
        when(toolRegistry.execute(eq("casefile_crosscheck"), any(), any())).thenAnswer(inv -> {
            com.checkba.service.ai.tools.ToolContextHolder.set(
                    new com.checkba.service.ai.tools.ToolContext(1L, conversation, 7L, null));
            try {
                String blocked = consent.blockedReason(7L, 11L, "银行流水.jpg");
                gateResults.add(blocked == null ? "ALLOWED" : blocked);
                return new ToolRegistry.ToolResult(blocked == null ? "已识别并核对" : blocked, null, true);
            } finally {
                com.checkba.service.ai.tools.ToolContextHolder.clear();
            }
        });
        return consent;
    }

    private void answer(com.checkba.service.ocr.OcrCloudConsent consent, String conversation,
                        java.util.Map<String, Object> prompt, String choice) {
        com.checkba.controller.OcrConsentController controller = new com.checkba.controller.OcrConsentController(
                consent, mock(com.checkba.service.ocr.OcrRoutingService.class));
        try (var auth = org.mockito.Mockito.mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("s1")).thenReturn(7L);
            com.fasterxml.jackson.databind.node.ObjectNode body = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            body.put("decisionId", (String) prompt.get("decisionId"));
            body.put("conversationId", conversation);
            body.put("choice", choice);
            body.put("version", (String) prompt.get("version"));
            assertEquals(0, controller.choose("s1", body).get("code"));
        }
    }

    @Test
    @DisplayName("每次询问：读图工具 → 对话内确认卡、本轮收尾；选「允许本次」后重跑即放行")
    void ocrConsentPromptEndsTheTurnAndAllowOnceUnblocksTheRerun() {
        String conv = "conv-consent";
        var sent = new java.util.ArrayList<java.util.Map<String, Object>>();
        var gate = new java.util.ArrayList<String>();
        var consent = wireConsent(conv, sent, gate);

        ScriptModel first = run(conv, call("t1", "casefile_crosscheck", "{}"), AiMessage.from("<final>不应走到这里</final>"));
        assertEquals(1, first.calls.get(), "等用户确认时不该再把控制权交回模型");
        assertEquals(1, sent.size(), "工具返回后应发出一张 ocr_consent_required 卡");
        assertTrue(String.valueOf(sent.get(0).get("files")).contains("银行流水.jpg"), sent.toString());
        assertTrue(bubbleEnd().contains("component_required"), bubbleEnd());
        assertTrue(sseData.stream().anyMatch(d -> d.contains("有图片或扫描件需要云端识别")), sseData.toString());

        answer(consent, conv, sent.get(0), "once");
        ScriptModel rerun = run(conv, call("t1", "casefile_crosscheck", "{}"), AiMessage.from("<final>核对完成</final>"));
        assertEquals("ALLOWED", gate.get(gate.size() - 1), "允许本次之后重跑应放行识别");
        assertEquals(1, sent.size(), "放行后不再弹卡");
        assertEquals(2, rerun.calls.get());
    }

    @Test
    @DisplayName("每次询问：选「跳过」后重跑不再弹卡，工具带「已跳过」说明继续")
    void ocrConsentSkipContinuesWithoutThoseFiles() {
        String conv = "conv-consent-skip";
        var sent = new java.util.ArrayList<java.util.Map<String, Object>>();
        var gate = new java.util.ArrayList<String>();
        var consent = wireConsent(conv, sent, gate);

        run(conv, call("t1", "casefile_crosscheck", "{}"), AiMessage.from("<final>不应走到这里</final>"));
        answer(consent, conv, sent.get(0), "skip");
        ScriptModel rerun = run(conv, call("t1", "casefile_crosscheck", "{}"), AiMessage.from("<final>已按跳过继续</final>"));
        assertEquals(1, sent.size(), "跳过的文件不再弹卡");
        assertTrue(gate.get(gate.size() - 1).contains("跳过"), gate.toString());
        assertEquals(2, rerun.calls.get(), "跳过后模型照常收尾");
    }

    @Test
    @DisplayName("没有待确认文件：不发卡、不收尾")
    void noPendingFilesNoPrompt() {
        String conv = "conv-consent-none";
        var sent = new java.util.ArrayList<java.util.Map<String, Object>>();
        wireConsent(conv, sent, new java.util.ArrayList<>());
        when(toolRegistry.execute(eq("doc_get_document_text"), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("正文", null, true));
        ScriptModel model = run(conv, call("t1", "doc_get_document_text", "{}"), AiMessage.from("<final>好了</final>"));
        assertEquals(0, sent.size());
        assertEquals(2, model.calls.get());
    }
}
