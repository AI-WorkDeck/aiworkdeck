// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.subagent;

import com.checkba.service.ai.AllowedModels;
import com.checkba.service.ai.AuxModelResolver;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.XmlToolCallParser;
import com.checkba.service.ai.tools.ToolContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SubAgentService 单测：循环上限 / token 预算 / 超时 / 防递归 / 工具域 / 身份继承（不变式 3）
 * / 模型解析链与白名单护栏 / 每轮记账。
 * LLM 用 Mockito 打桩，ToolRegistry 用 mock 记录分发（不真执行工具）。
 */
@DisplayName("子 Agent 服务（Phase 3C）")
class SubAgentServiceTest {

    /** 主会话选的是贵模型：子 Agent 默认不再继承它（省钱语义） */
    private static final ToolContext PARENT_CTX =
            new ToolContext(42L, "conv-main", 7L, AllowedModels.CLAUDE_SONNET_5.getModelId());

    /** 默认解析到的子 Agent 模型 = 辅助模型 */
    private static final String AUX_MODEL = AllowedModels.QWEN_3_7_FLASH.getModelId();

    private ToolRegistry registry;
    private ChatModelFactory modelFactory;
    private ChatLanguageModel model;
    private SseEmitterService sse;
    private SubAgentProperties props;
    private AuxModelResolver auxModelResolver;
    private TokenUsageService tokenUsageService;

    @BeforeEach
    void setUp() {
        registry = mock(ToolRegistry.class);
        // 子 Agent 走会话能力感知的 getAllSpecifications(conversationId)（Phase C）
        when(registry.getAllSpecifications(any())).thenReturn(List.of(
                ToolSpecification.builder().name("search_web").description("web search").build(),
                ToolSpecification.builder().name("read_document").description("read file").build(),
                ToolSpecification.builder().name("dispatch_subtask").description("delegate").build()));
        when(registry.execute(any(), any(), any()))
                .thenReturn(new ToolRegistry.ToolResult("tool output (test stub)", null, true));

        model = mock(ChatLanguageModel.class);
        modelFactory = mock(ChatModelFactory.class);
        when(modelFactory.getChatModel(any())).thenReturn(model);

        sse = mock(SseEmitterService.class);
        props = new SubAgentProperties();

        // 默认：ai.subagentModel / yml 都没配 → 回退辅助模型
        auxModelResolver = mock(AuxModelResolver.class);
        when(auxModelResolver.subAgentModelId(any())).thenReturn(AUX_MODEL);
        when(auxModelResolver.auxModelId()).thenReturn(AUX_MODEL);
        tokenUsageService = mock(TokenUsageService.class);
    }

    private SubAgentService newService() {
        return new SubAgentService(registry, modelFactory, new XmlToolCallParser(registry), sse, props,
                auxModelResolver, tokenUsageService);
    }

    private static Response<AiMessage> toolCallTurn(String toolName, String argsJson) {
        return Response.from(AiMessage.from(ToolExecutionRequest.builder()
                .id("req-" + toolName).name(toolName).arguments(argsJson).build()));
    }

    private static Response<AiMessage> textTurn(String text) {
        return Response.from(AiMessage.from(text));
    }

    @Test void timedOutToolReportsConfirmedFileThroughOriginalListenerWhenItEventuallyReturns() throws Exception {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("write_docx").description("test").build()));
        props.setTimeoutSeconds(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var delivered = new java.util.concurrent.CountDownLatch(1);
        var ids = new java.util.concurrent.CopyOnWriteArrayList<Long>();
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("write_docx", "{}"));
        when(registry.execute(eq("write_docx"), any(), any())).thenAnswer(inv -> {
            // The save has completed, but a downstream editor refresh ignores interruption.
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { }
            }
            return new ToolRegistry.ToolResult("{\"status\":\"success\",\"db_id\":99}", null, true);
        });
        var parent = new ToolContext(42L, "conv-main", 7L, AUX_MODEL, List.of(), null,
                "parent-run", null, null, null, null, (id, kind) -> { ids.add(id); delivered.countDown(); });
        try {
            var result = newService().dispatch("创建文件", "文件", List.of("write_docx"), parent);
            assertFalse(result.success());
            assertTrue(result.error().contains("timed out"));
            assertTrue(result.fileChanges().isEmpty(), "At timeout the result identity is not confirmed yet");
            release.countDown();
            assertTrue(delivered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(List.of(99L), ids);
        } finally { release.countDown(); }
    }

    /** 子 Agent 读过的文件，主对话里不能再说「没打开」（dev-board#2588）。 */
    @Test void aFileReadByASubAgentIsRegisteredForTheConversation() {
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("read_document", "{\"fileId\":\"321\"}")).thenReturn(textTurn("读完"));
        newService().dispatch("读文件", "摘要", List.of("read_document"),
                new ToolContext(42L, "conv-sub-reads", 7L, AUX_MODEL, List.of(), null, "parent-run", null));
        assertTrue(com.checkba.service.ai.FileReadLedger.chat("conv-sub-reads").touched().contains(321L));
    }

    /** 子 Agent 在法律数据库里查到的法条，主对话里有出处；没查成的不算（dev-board#2969）。 */
    @Test void anArticleASubAgentLookedUpIsASourceForTheConversation() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("law_search").description("test").build()));
        for (boolean found : new boolean[]{false, true}) {
            // #3050 第八轮：law_search 只有逐条记录（法宝 search_article 的真实回执形状）才算出处，自由文本按未核实处理，所以输入改成记录。
            when(registry.execute(eq("law_search"), any(), any())).thenReturn(new ToolRegistry.ToolResult("{\n  \"gid\": \"aa00daaeb5a4fe4ebdfb\",\n  \"law_title\": \"中华人民共和国民法典\",\n  \"article_content\": \"第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。\",\n  \"article_number\": \"585.0\",\n  \"article_label\": \"第五百八十五条\"\n}", null, found));
            when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("law_search", "{\"query\":\"违约金\"}")).thenReturn(textTurn("查完"));
            newService().dispatch("查法条", "摘要", List.of("law_search"),
                    new ToolContext(42L, "conv-sub-law-" + found, 7L, AUX_MODEL, List.of(), null, "parent-run", null));
            var basis = com.checkba.service.ai.FileReadLedger.legal("conv-sub-law-" + found);
            assertEquals(found, basis != null && !basis.given().isEmpty());
        }
    }

    /**
     * #2924 r11 BLOCKING 1：子 Agent 单条查询的法条，回执里这一条的法名要与所查的法名对上才算出处；
     * 回的是别的法（《公司法》第五百八十五条）或没写法名，都不算。
     */
    @Test void anArticleASubAgentLookedUpCountsOnlyWhenTheReturnedLawMatches() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("get_law_article").description("test").build()));
        String body = "第五百八十五条　当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";
        var cases = new java.util.LinkedHashMap<String, Boolean>();
        cases.put("《中华人民共和国民法典》第五百八十五条（现行有效）\n" + body, true);
        cases.put("《中华人民共和国公司法》第五百八十五条（现行有效）\n" + body, false);
        cases.put(body, false);
        int i = 0;
        for (var c : cases.entrySet()) {
            String conv = "conv-sub-article-" + (i++);
            com.checkba.service.ai.FileReadLedger.forget(conv);
            when(registry.execute(eq("get_law_article"), any(), any())).thenReturn(new ToolRegistry.ToolResult(c.getKey(), null, true));
            when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("get_law_article", "{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}"))
                    .thenReturn(textTurn("查完"));
            newService().dispatch("查法条", "摘要", List.of("get_law_article"),
                    new ToolContext(42L, conv, 7L, AUX_MODEL, List.of(), null, "parent-run", null));
            var basis = com.checkba.service.ai.FileReadLedger.legal(conv);
            String answer = "按《民法典》第585条可以请求酌减。";
            boolean backed = basis != null && com.checkba.service.ai.LegalSourceCheck.known(
                    com.checkba.service.ai.LegalSourceCheck.find(answer).get(0), basis, java.util.Map.of());
            assertEquals(c.getValue(), backed, c.getKey());
            com.checkba.service.ai.FileReadLedger.forget(conv);
        }
    }

    @Test void implicitDocumentEditUsesInheritedIdentityAndSuccessfulOpenUpdatesIt() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("doc_open_file").description("test").build(), ToolSpecification.builder().name("doc_find_replace").description("test").build()));
        var meta = mock(com.checkba.service.ai.tools.ToolMeta.class);
        when(meta.fileEffect()).thenReturn("MODIFIED");
        when(meta.fileArg()).thenReturn("");
        var registered = new ToolRegistry.RegisteredTool(null, null, null, meta, false);
        when(registry.execute(eq("doc_find_replace"), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("已修改", registered, true));
        when(registry.execute(eq("doc_open_file"), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("已打开", null, true));
        when(model.generate(anyList(), anyList()))
                .thenReturn(toolCallTurn("doc_find_replace", "{}"))
                .thenReturn(toolCallTurn("doc_open_file", "{\"fileId\":102}"))
                .thenReturn(toolCallTurn("doc_find_replace", "{}"))
                .thenReturn(textTurn("已完成"));
        var parent = new ToolContext(42L, "conv-main", 7L, AUX_MODEL, List.of(), null,
                "parent-run", null, null, null, 101L);
        var result = newService().dispatch("修订文件", "文件", List.of("doc_find_replace", "doc_open_file"), parent);
        assertEquals(List.of(new SubAgentResult.FileChange(101L, "MODIFIED"),
                new SubAgentResult.FileChange(102L, "MODIFIED")), result.fileChanges());
    }

    /** 子任务改到一半文件被关掉：它的模型也要看到程序记的清单，否则会把没写的说给主 Agent。 */
    @Test void stepNotExecutedListsWhatTheSubtaskReallyWrote() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(
                ToolSpecification.builder().name("doc_find_replace").description("test").build()));
        var meta = mock(com.checkba.service.ai.tools.ToolMeta.class);
        when(meta.fileEffect()).thenReturn("MODIFIED");
        when(meta.fileArg()).thenReturn("");
        var registered = new ToolRegistry.RegisteredTool(null, null, null, meta, false);
        when(registry.execute(eq("doc_find_replace"), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("{\"success\":true,\"replaced\":1}", registered, true),
                new ToolRegistry.ToolResult("{\"error\":\"没有写入\",\"code\":\"EDITOR_NOT_EXECUTED\"}", registered, true));
        List<String> receipts = new java.util.ArrayList<>();
        java.util.Iterator<Response<AiMessage>> turns = List.of(
                toolCallTurn("doc_find_replace", "{\"findText\":\"第1处\"}"),
                toolCallTurn("doc_find_replace", "{\"findText\":\"第2处\"}"),
                textTurn("已完成")).iterator();
        when(model.generate(anyList(), anyList())).thenAnswer(inv -> {
            receipts.clear();
            for (Object message : inv.<List<?>>getArgument(0)) {
                if (message instanceof dev.langchain4j.data.message.ToolExecutionResultMessage r) receipts.add(r.text());
            }
            return turns.next();
        });

        newService().dispatch("修订文件", "文件", List.of("doc_find_replace"), PARENT_CTX);

        assertEquals(2, receipts.size());
        assertFalse(receipts.get(0).contains("按程序记录"), receipts.get(0));
        assertTrue(receipts.get(1).contains("只有 1 处") && receipts.get(1).contains("第1处"), receipts.get(1));
        assertFalse(receipts.get(1).contains("第2处"), receipts.get(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"doc_start_stream", "sheet_create_file", "pdf_to_word"})
    void newEditorDocumentMovesImplicitEditsToTheCreatedFile(String openingTool) {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name(openingTool).description("test").build(), ToolSpecification.builder().name("doc_find_replace").description("test").build()));
        var meta = mock(com.checkba.service.ai.tools.ToolMeta.class);
        when(meta.fileEffect()).thenReturn("MODIFIED");
        when(meta.fileArg()).thenReturn("");
        var registered = new ToolRegistry.RegisteredTool(null, null, null, meta, false);
        when(registry.execute(eq("doc_find_replace"), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("已修改", registered, true));
        when(registry.execute(eq(openingTool), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("{\"status\":\"success\",\"db_id\":99}", null, true));
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn(openingTool, "{}"))
                .thenReturn(toolCallTurn("doc_find_replace", "{}"))
                .thenReturn(textTurn("已完成"));
        var parent = new ToolContext(42L, "conv-main", 7L, AUX_MODEL, List.of(), null,
                "parent-run", null, null, null, 101L);
        var result = newService().dispatch("创建并修改", "文件", List.of(openingTool, "doc_find_replace"), parent);
        assertEquals(List.of(new SubAgentResult.FileChange(99L, "ADDED"),
                new SubAgentResult.FileChange(99L, "MODIFIED")), result.fileChanges());
    }

    @Test void confirmedCreatedFilesSurviveLaterSubtaskFailureWithoutTrustingSummaryText() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(
                ToolSpecification.builder().name("write_docx").description("create document").build()));
        when(registry.execute(eq("write_docx"), any(), any())).thenReturn(
                new ToolRegistry.ToolResult("{\"status\":\"success\",\"db_id\":99}", null, true));
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("write_docx", "{}"))
                .thenThrow(new RuntimeException("later model failure"));
        var result = newService().dispatch("创建文件", "文件", List.of("write_docx"), PARENT_CTX);
        assertFalse(result.success());
        assertEquals(List.of(new SubAgentResult.FileChange(99L, "ADDED")), result.fileChanges());
        assertTrue(result.toJson().contains("fileChanges"));
    }

    @Test
    void generatedFilesInheritParentRunFolderWithoutInheritingSkillState() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(
                ToolSpecification.builder().name("write_docx").description("create document").build()));
        ToolContext parent = new ToolContext(42L, "conv-main", 7L, AUX_MODEL, List.of(), null,
                "parent-run", java.util.Set.of("files"), null, 9L);
        for (ToolContext context : new ToolContext[]{parent, null}) {
            org.mockito.Mockito.clearInvocations(registry);
            when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("write_docx", "{}"), textTurn("完成"));
            assertTrue(newService().dispatch("创建文件", "文件", List.of("write_docx"), context).success());
            ArgumentCaptor<ToolContext> captured = ArgumentCaptor.forClass(ToolContext.class);
            verify(registry).execute(eq("write_docx"), any(), captured.capture());
            assertEquals(context == null ? null : Long.valueOf(9), captured.getValue().defaultOutputFolderId());
            assertNull(captured.getValue().runId());
            assertNull(captured.getValue().disclosedCategories());
        }
    }

    @Test
    void invalidQuotedXmlIsNotExecutedAndErrorAllowsCorrection() {
        when(model.generate(anyList(), anyList())).thenReturn(
                textTurn("<tool_code>search_web(query=\"原稿称\"无条件\"，有误\")</tool_code>"),
                textTurn("<tool_code>search_web(query=\"修正后的完整参数\")</tool_code>"),
                textTurn("完成"));
        SubAgentResult result = newService().dispatch("任务", "结果", List.of("search_web"), PARENT_CTX);
        assertTrue(result.success());
        assertEquals(3, result.rounds());
        ArgumentCaptor<String> args = ArgumentCaptor.forClass(String.class);
        verify(registry, times(1)).execute(eq("search_web"), args.capture(), any());
        assertEquals("修正后的完整参数", cn.hutool.json.JSONUtil.parseObj(args.getValue()).getStr("query"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessage>> messages = ArgumentCaptor.forClass((Class) List.class);
        verify(model, atLeastOnce()).generate(messages.capture(), anyList());
        assertTrue(messages.getValue().toString().contains("invalid quoted tool argument"));
    }

    @Test
    void accountGateIsCheckedAgainBeforeNextModelRound() {
        when(modelFactory.getChatModel(any())).thenReturn(model).thenThrow(
                com.checkba.service.account.AccountRequired.exception("platform_ai", "Sign in"));
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("search_web", "{}"));
        SubAgentResult result = newService().dispatch("task", "result", List.of("search_web"), PARENT_CTX);
        assertFalse(result.success());
        verify(model, times(1)).generate(anyList(), anyList());
        verify(modelFactory, times(2)).getChatModel(AUX_MODEL);
    }

    @Test
    @DisplayName("W6：mustConsult——一次工具都没调就想交卷，顶回一次；之后读了材料再交卷")
    void mustConsultPushesBackOnceWhenNothingWasRead() {
        when(model.generate(anyList(), anyList())).thenReturn(
                textTurn("凭当前稿直接判断：全部有依据。"),
                toolCallTurn("read_document", "{\"fileId\":55}"),
                textTurn("命题 1 整句判定：有依据（验资报告.docx fileId=55 引文「…」）"));
        SubAgentResult result = newService().dispatch("核验", "清单", List.of("read_document"), PARENT_CTX, null, true);
        assertTrue(result.success(), result.toJson());
        assertEquals(List.of("read_document"), result.toolsUsed());
        assertEquals(List.of(55L), result.filesRead());
        assertEquals(3, result.rounds());
        assertTrue(result.result().contains("fileId=55"));
    }

    @Test
    @DisplayName("W6：mustConsult 第一轮强制的工具——优先全文检索，没有就读文件，都没有就不强制")
    void forcedConsultToolPrefersSearchThenRead() {
        java.util.function.Function<String, ToolSpecification> spec = n -> ToolSpecification.builder().name(n).description(n).build();
        assertEquals("search_project_content", SubAgentService.forcedConsultTool(List.of(spec.apply("extract_file_text"), spec.apply("search_project_content"))));
        assertEquals("extract_file_text", SubAgentService.forcedConsultTool(List.of(spec.apply("doc_get_document_text"), spec.apply("extract_file_text"))));
        assertEquals(null, SubAgentService.forcedConsultTool(List.of(spec.apply("search_web"))));
    }

    @Test
    @DisplayName("W6 费用：核验员每轮都带并行工具调用；第一轮强制检索，查满 4 轮后 tool_choice=none 只许作答")
    void verifierReadRoundsAreCapped() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(
                ToolSpecification.builder().name("search_project_content").description("search").build(),
                ToolSpecification.builder().name("read_document").description("read file").build()));
        com.checkba.service.ai.OpenRouterStreamingChatModel streaming =
                org.mockito.Mockito.mock(com.checkba.service.ai.OpenRouterStreamingChatModel.class);
        when(modelFactory.getStreamingChatModel(any())).thenReturn(streaming);
        List<String> choices = new java.util.ArrayList<>();
        // 模型一直想一轮读一个文件；只有 tool_choice=none 那轮给结论
        org.mockito.Mockito.doAnswer(inv -> {
            String choice = inv.getArgument(2);
            choices.add(choice);
            com.checkba.service.ai.ReasoningStreamingHandler h = inv.getArgument(3);
            h.onComplete("none".equals(choice) ? textTurn("命题 1：有依据（fileId=55 引文「…」）")
                    : toolCallTurn("read_document", "{\"fileId\":55}"));
            return null;
        }).when(streaming).consultRound(anyList(), anyList(), any(),
                org.mockito.ArgumentMatchers.<dev.langchain4j.model.StreamingResponseHandler<AiMessage>>any());

        SubAgentResult result = newService().dispatch("核验", "清单",
                List.of("search_project_content", "read_document"), PARENT_CTX, null, true);

        assertTrue(result.success(), result.toJson());
        assertEquals(List.of("search_project_content", "auto", "auto", "auto", "none"), choices);
        assertEquals(5, result.rounds());
        assertEquals(4, result.toolsUsed().size());
    }

    @Test
    @DisplayName("W6 费用：读取轮次用完后模型仍调工具——不执行；再犯一次判失败，不会无限转")
    void verifierIgnoringToolChoiceNoneStops() {
        com.checkba.service.ai.OpenRouterStreamingChatModel streaming =
                org.mockito.Mockito.mock(com.checkba.service.ai.OpenRouterStreamingChatModel.class);
        when(modelFactory.getStreamingChatModel(any())).thenReturn(streaming);
        org.mockito.Mockito.doAnswer(inv -> {
            com.checkba.service.ai.ReasoningStreamingHandler h = inv.getArgument(3);
            h.onComplete(toolCallTurn("read_document", "{\"fileId\":55}"));
            return null;
        }).when(streaming).consultRound(anyList(), anyList(), any(),
                org.mockito.ArgumentMatchers.<dev.langchain4j.model.StreamingResponseHandler<AiMessage>>any());

        SubAgentResult result = newService().dispatch("核验", "清单", List.of("read_document"), PARENT_CTX, null, true);

        assertFalse(result.success());
        assertEquals(4, result.toolsUsed().size(), "nothing executed after the read budget");
    }

    /** dev-board#2863: the configured sub-agent model is an official id; on the user's own account it must not be used. */
    @Test
    void ownAccountSubtasksRunOnTheAccountAndNeverOnTheConfiguredOfficialModel() {
        when(modelFactory.usesOwnAccount()).thenReturn(true);
        when(modelFactory.auxModelIdInEffect()).thenReturn("deepseek-flash");
        when(modelFactory.resolveEffectiveModelId(any())).thenAnswer(inv -> inv.getArgument(0));
        com.checkba.service.ai.CancellableStreamingChatModel streaming = mock(com.checkba.service.ai.CancellableStreamingChatModel.class);
        when(modelFactory.getStreamingChatModel(any())).thenReturn(streaming);
        org.mockito.Mockito.doAnswer(inv -> {
            dev.langchain4j.model.StreamingResponseHandler<AiMessage> h = inv.getArgument(2);
            h.onComplete(textTurn("done"));
            return null;
        }).when(streaming).generate(anyList(), anyList(), any());

        assertTrue(newService().dispatch("look it up", "a line", null, PARENT_CTX).success());
        assertTrue(newService().dispatch("verify", "a list", null, PARENT_CTX, "deepseek-v4-pro").success());

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(modelFactory);
        order.verify(modelFactory).getStreamingChatModel("deepseek-flash");
        order.verify(modelFactory).getStreamingChatModel("deepseek-v4-pro");
        verify(auxModelResolver, never()).subAgentModelId(any());
    }

    @Test
    @DisplayName("W6 费用：tool_choice 轮次表")
    void consultToolChoiceSchedule() {
        List<ToolSpecification> specs = List.of(ToolSpecification.builder().name("search_project_content").description("s").build());
        assertEquals("search_project_content", SubAgentService.consultToolChoice(1, true, specs));
        assertEquals("auto", SubAgentService.consultToolChoice(1, false, specs));
        assertEquals("auto", SubAgentService.consultToolChoice(SubAgentService.MAX_CONSULT_ROUNDS, false, specs));
        assertEquals("none", SubAgentService.consultToolChoice(SubAgentService.MAX_CONSULT_ROUNDS + 1, false, specs));
    }

    @Test
    @DisplayName("W6：mustConsult 只顶一次；不带 mustConsult 的子任务行为不变")
    void mustConsultPushesBackOnlyOnce() {
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("不查也行。"), textTurn("还是不查。"));
        SubAgentResult pushed = newService().dispatch("核验", "清单", List.of("read_document"), PARENT_CTX, null, true);
        assertTrue(pushed.success());
        assertEquals(2, pushed.rounds(), "顶回一次后照常交卷，由调用方判未查阅");
        assertTrue(pushed.toolsUsed().isEmpty());

        when(model.generate(anyList(), anyList())).thenReturn(textTurn("直接回答。"));
        SubAgentResult plain = newService().dispatch("调研", "要点", List.of("read_document"), PARENT_CTX);
        assertEquals(1, plain.rounds(), "普通子任务不受影响");
    }

    @Test
    @DisplayName("W6：读文件工具成功读过的 fileId 记入 filesRead（去重）；检索类工具不算读过底稿")
    void filesReadRecordsSuccessfulFileReads() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("read_document", "{\"fileId\":55}"),
                toolCallTurn("search_web", "{\"query\":\"贷款\"}"),
                toolCallTurn("read_document", "{\"fileId\":\"58\"}"),
                toolCallTurn("read_document", "{\"fileId\":55}"),
                textTurn("逐项核对完成"));

        SubAgentResult result = newService().dispatch("核验", "清单",
                List.of("read_document", "search_web"), PARENT_CTX);

        assertTrue(result.success(), result.toJson());
        assertEquals(List.of(55L, 58L), result.filesRead());
    }

    @Test
    @DisplayName("身份继承（不变式 3）：子 Agent 工具调用的 ToolContext 与主会话一致 + 进度事件成对发送")
    void identityInheritedFromParentContext() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("search_web", "{\"query\":\"对赌协议\"}"),
                textTurn("要点：1……"));

        SubAgentResult result = newService().dispatch("调研对赌协议裁判观点", "要点列表",
                List.of("search_web"), PARENT_CTX);

        assertTrue(result.success(), "应成功: " + result.toJson());
        assertEquals(List.of("search_web"), result.toolsUsed());
        assertEquals(2, result.rounds());
        assertTrue(result.result().contains("要点"));

        ArgumentCaptor<ToolContext> ctxCaptor = ArgumentCaptor.forClass(ToolContext.class);
        verify(registry).execute(eq("search_web"), any(), ctxCaptor.capture());
        ToolContext used = ctxCaptor.getValue();
        assertNotNull(used);
        assertEquals(PARENT_CTX.projectId(), used.projectId(), "projectId 必须继承主会话");
        assertEquals(PARENT_CTX.conversationId(), used.conversationId(), "conversationId 必须继承主会话");
        assertEquals(PARENT_CTX.userId(), used.userId(), "userId 必须继承主会话");
        // 模型不再继承主会话：未配置时落到便宜的辅助模型（省钱语义，见 SubAgentProperties.model）
        assertEquals(AUX_MODEL, used.modelId());

        // 子任务开始/结束各发一次 subtask_progress（发到主会话 conversationId）
        verify(sse, times(2)).send(eq("conv-main"), eq("subtask_progress"), any());
    }

    @Test
    @DisplayName("防递归：子 Agent 内调用 dispatch_subtask 被拒绝，不经 ToolRegistry 分发")
    void recursionRefused() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("dispatch_subtask", "{\"task_description\":\"再拆一层\"}"),
                textTurn("最终结果"));

        SubAgentResult result = newService().dispatch("任务", "结果", List.of(), PARENT_CTX);

        assertTrue(result.success());
        // dispatch_subtask 从未真正分发
        verify(registry, never()).execute(eq("dispatch_subtask"), any(), any());
        assertTrue(result.toolsUsed().isEmpty(), "拒绝的调用不计入 toolsUsed");

        // 拒绝错误作为工具结果回喂给了子模型
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessage>> messagesCaptor = ArgumentCaptor.forClass((Class) List.class);
        verify(model, atLeastOnce()).generate(messagesCaptor.capture(), anyList());
        boolean refusalFedBack = messagesCaptor.getValue().stream()
                .anyMatch(m -> {
                    try {
                        return m.text() != null && m.text().contains("nested delegation refused");
                    } catch (Exception e) {
                        return false;
                    }
                });
        assertTrue(refusalFedBack, "子模型应收到明确的递归拒绝错误");
    }

    @Test
    @DisplayName("ask_user 在子 Agent 里不可用：子任务没有用户可问，也停不了父轮次（dev-board#868）")
    void askUserRefusedInsideSubAgent() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("ask_user", "{\"question\":\"清理指什么？\",\"options\":[\"A\",\"B\"]}"),
                textTurn("最终结果"));

        SubAgentResult result = newService().dispatch("任务", "结果", List.of(), PARENT_CTX);

        assertTrue(result.success());
        verify(registry, never()).execute(eq("ask_user"), any(), any());
        assertTrue(result.toolsUsed().isEmpty(), "拒绝的调用不计入 toolsUsed");
    }

    @Test
    @DisplayName("子 Agent 不能建日程事项：用户有没有要求、要不要出确认卡只有主 Agent 判得了（dev-board#2895）")
    void scheduleItemsAreNotCreatedInsideASubAgent() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("task_create").description("test").build()));
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("task_create", "{\"title\":\"开庭\",\"dueDate\":\"2027-01-05\"}"),
                textTurn("最终结果"));

        SubAgentResult result = newService().dispatch("把开庭加到日程", "结果", List.of("task_create"), PARENT_CTX);

        assertTrue(result.success());
        verify(registry, never()).execute(eq("task_create"), any(), any());
    }

    @Test
    @DisplayName("助理对话专用的工具不进子 Agent，点名要也不给（dev-board#2588）")
    void assistantChatToolsAreNotForSubAgents() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("read_matter_file", "{\"matterId\":1,\"fileId\":2}"),
                textTurn("最终结果"));

        SubAgentResult result = newService().dispatch("任务", "结果", List.of("read_matter_file", "search_web"), PARENT_CTX);

        assertTrue(result.success());
        verify(registry, never()).execute(eq("read_matter_file"), any(), any());
        assertTrue(result.toolsUsed().isEmpty());
    }

    @Test
    @DisplayName("助理对话派出的子 Agent 用同一份名单：能看负责的案件，点名别的工具不给（dev-board#2588）")
    void subAgentsOfAnAssistantChatStayInsideItsList() {
        when(registry.isAssistantChat(42L)).thenReturn(true);
        when(registry.assistantChatSpecifications("conv-main")).thenReturn(java.util.stream.Stream.of(
                "read_matter_file", "search_web", "create_assignment", "assistant_remember", "ask_user", "dispatch_subtask")
                .map(n -> ToolSpecification.builder().name(n).description(n).build()).toList());
        for (List<String> scope : List.of(List.<String>of(), List.of("read_matter_file", "desensitize_preview", "read_document",
                "assistant_remember", "create_assignment"))) {
            org.mockito.Mockito.clearInvocations(registry);
            when(model.generate(anyList(), anyList())).thenReturn(
                    toolCallTurn("desensitize_preview", "{}"), toolCallTurn("read_document", "{}"),
                    toolCallTurn("assistant_remember", "{}"), toolCallTurn("create_assignment", "{}"),
                    toolCallTurn("read_matter_file", "{\"matterId\":1,\"fileId\":2}"), textTurn("最终结果"));
            SubAgentResult result = newService().dispatch("任务", "结果", scope, PARENT_CTX);
            assertEquals(List.of("read_matter_file"), result.toolsUsed(), scope.toString());
            verify(registry, never()).getAllSpecifications(any());
        }
    }

    @Test
    @DisplayName("远程一轮派出的子 Agent 也只读：点名写工具不给，读工具的上下文带着标记（dev-board#1918）")
    void subAgentsOfARemoteTurnStayReadOnly() {
        ToolContext remote = PARENT_CTX.withRemoteReadOnly(true);
        when(registry.remoteTurnSpecifications("conv-main", false)).thenReturn(java.util.stream.Stream.of(
                "read_file", "search_web", "ask_user", "dispatch_subtask")
                .map(n -> ToolSpecification.builder().name(n).description(n).build()).toList());
        for (List<String> scope : List.of(List.<String>of(), List.of("read_file", "write_file", "run_python"))) {
            org.mockito.Mockito.clearInvocations(registry);
            when(model.generate(anyList(), anyList())).thenReturn(
                    toolCallTurn("write_file", "{}"), toolCallTurn("run_python", "{}"),
                    toolCallTurn("read_file", "{}"), textTurn("最终结果"));
            SubAgentResult result = newService().dispatch("任务", "结果", scope, remote);
            assertEquals(List.of("read_file"), result.toolsUsed(), scope.toString());
            verify(registry, never()).getAllSpecifications(any());
            verify(registry, never()).execute(eq("write_file"), any(), any());
            verify(registry, never()).execute(eq("run_python"), any(), any());
            verify(registry).execute(eq("read_file"), any(), org.mockito.ArgumentMatchers.argThat(ToolContext::remoteReadOnly));
        }
    }

    @Test
    @DisplayName("需要用户确认的工具在子 Agent 里不可用：子 Agent 出不了确认卡，交回主 Agent 走确认闸")
    void confirmationGatedToolRefusedInsideSubAgent() {
        when(registry.requiresConfirmation("calendar_wipe")).thenReturn(true);
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("calendar_wipe", "{}"),
                textTurn("最终结果"));

        SubAgentResult result = newService().dispatch("任务", "结果", List.of(), PARENT_CTX);

        assertTrue(result.success());
        verify(registry, never()).execute(eq("calendar_wipe"), any(), any());
        assertTrue(result.toolsUsed().isEmpty());
    }

    @Test
    @DisplayName("用户还没看过价格的收费服务：子 Agent 不调用，交回主 Agent；看过以后照常调用（dev-board#2827）")
    void paidToolWaitsForThePrice() {
        when(registry.getAllSpecifications(any())).thenReturn(List.of(ToolSpecification.builder().name("law_search").description("law").build()));
        var prices = mock(com.checkba.service.platform.PaidServicePrices.class);
        when(prices.toAsk(any(), any())).thenReturn(Set.of("pkulaw"));
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("law_search", "{}"), textTurn("最终结果"));
        SubAgentService service = newService();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paidServicePrices", prices);

        assertTrue(service.dispatch("任务", "结果", List.of("law_search"), PARENT_CTX).toolsUsed().isEmpty());
        verify(registry, never()).execute(eq("law_search"), any(), any());

        when(prices.toAsk(any(), any())).thenReturn(Set.of());
        when(prices.payer()).thenReturn("cn:a#1");
        var spentAs = new java.util.ArrayList<String>();
        when(registry.execute(eq("law_search"), any(), any())).thenAnswer(inv -> {
            spentAs.add(com.checkba.service.platform.PaidCallScope.payer());
            return new ToolRegistry.ToolResult("条文", null, true);
        });
        when(model.generate(anyList(), anyList())).thenReturn(toolCallTurn("law_search", "{}"), textTurn("最终结果"));
        service.dispatch("任务", "结果", List.of("law_search"), PARENT_CTX);
        assertEquals(List.of("cn:a#1"), spentAs, "只花刚核对过的账户");
    }

    @Test
    @DisplayName("子 Agent 没有 6 轮硬停止，可完成超过 100 个生产性轮次")
    void productiveRoundsAreUnlimited() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList(), anyList())).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            return n <= 101
                    ? toolCallTurn("search_web", "{\"query\":\"" + n + "\"}")
                    : textTurn("最终结论");
        });

        SubAgentResult result = newService().dispatch("长任务", null, List.of("search_web"), PARENT_CTX);

        assertTrue(result.success(), result.toJson());
        assertEquals(102, result.rounds());
        assertEquals(101, result.toolsUsed().size());
    }

    @Test
    @DisplayName("token 预算：超出后立即中止，不再调用 LLM")
    void tokenBudgetExceeded() {
        props.setTokenBudget(1);
        props.setCharsPerToken(1.0);

        SubAgentResult result = newService().dispatch("这条任务描述本身就超过一个 token 的预算了",
                null, List.of("search_web"), PARENT_CTX);

        assertFalse(result.success());
        assertTrue(result.error().contains("token budget"), "错误信息应说明预算超限: " + result.error());
        verify(model, never()).generate(anyList(), anyList());
    }

    @Test
    @DisplayName("超时：返回明确错误结果，不挂死调用方")
    void timeoutReturnsExplicitError() {
        props.setTimeoutSeconds(1);
        when(model.generate(anyList(), anyList())).thenAnswer(inv -> {
            Thread.sleep(10_000);
            return textTurn("太迟了");
        });

        SubAgentResult result = newService().dispatch("慢任务", null, List.of("search_web"), PARENT_CTX);

        assertFalse(result.success());
        assertTrue(result.error().contains("timed out"), "错误信息应说明超时: " + result.error());
    }

    @Test
    @DisplayName("修复：超时前已经真实跑完的轮次与工具调用，不能被超时结果抹成空列表/0")
    void timeoutPreservesRealPartialProgress() {
        props.setTimeoutSeconds(1);
        // 第一轮：正常调用一次工具（真实执行，有副作用）；第二轮：模型调用直接卡住触发超时
        when(model.generate(anyList(), anyList()))
                .thenReturn(toolCallTurn("search_web", "{\"query\":\"x\"}"))
                .thenAnswer(inv -> {
                    Thread.sleep(10_000);
                    return textTurn("太迟了");
                });

        SubAgentResult result = newService().dispatch("慢任务", null, List.of("search_web"), PARENT_CTX);

        assertFalse(result.success());
        assertTrue(result.error().contains("timed out"), "错误信息应说明超时: " + result.error());
        assertEquals(List.of("search_web"), result.toolsUsed(),
                "第一轮已经真实调用过 search_web，超时结果不该把它抹成空列表");
        assertEquals(1, result.rounds(), "第一轮已完整跑完，rounds 不该恒为 0");
    }

    @Test
    @DisplayName("工具域：scope 外的工具被拒绝，不经 ToolRegistry 分发")
    void toolScopeEnforced() {
        when(model.generate(anyList(), anyList())).thenReturn(
                toolCallTurn("read_document", "{\"fileId\":\"1\"}"),
                textTurn("好的，我不读文件了，直接给结论"));

        SubAgentResult result = newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        assertTrue(result.success());
        verify(registry, never()).execute(eq("read_document"), any(), any());
        assertTrue(result.toolsUsed().isEmpty());
    }

    @Test
    @DisplayName("省钱语义：未配置子 Agent 模型时用辅助模型建模，而不是主会话的贵模型")
    void defaultsToAuxModelInsteadOfParentModel() {
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("结论"));

        newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        verify(modelFactory).getChatModel(AUX_MODEL);
        verify(modelFactory, never()).getChatModel(PARENT_CTX.modelId());
    }

    @Test
    @DisplayName("护栏：子 Agent 模型不在白名单时拒绝派发（不静默回落成主模型），提示可读")
    void rejectsModelOutsideAllowList() {
        when(auxModelResolver.subAgentModelId(any())).thenReturn("vendor/not-in-allowlist");

        SubAgentResult result = newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        assertFalse(result.success());
        assertTrue(result.error().contains("vendor/not-in-allowlist"), "提示要点名是哪个模型：" + result.error());
        assertTrue(result.error().contains("设置页"), "提示要能行动：" + result.error());
        // 账户类文案禁用子串（api.js 用它们判掉线会清会话）
        assertFalse(result.error().contains("登录"));
        assertFalse(result.error().contains("未授权"));
        assertFalse(result.error().contains("请先"));
        // 一次模型都没建、一次 LLM 都没调
        verify(modelFactory, never()).getChatModel(any());
        verify(model, never()).generate(anyList(), anyList());
        // 进度事件仍成对（前端子任务卡按 taskId 配对渲染，只发 failed 会渲染不出来）
        verify(sse, times(2)).send(eq("conv-main"), eq("subtask_progress"), any());
    }

    @Test
    @DisplayName("记账：每一轮的 tokenUsage 都落 token_usage，归属主会话的 project/conversation/user")
    void recordsTokenUsagePerRound() {
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(ToolExecutionRequest.builder()
                                .id("r1").name("search_web").arguments("{\"query\":\"a\"}").build()),
                        new TokenUsage(100, 20)),
                Response.from(AiMessage.from("最终结论"), new TokenUsage(300, 40)));

        SubAgentResult result = newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        assertTrue(result.success());
        verify(tokenUsageService).recordUsage(eq(42L), eq(7L), eq(AUX_MODEL),
                eq(new TokenUsage(100, 20)), eq("conv-main"));
        verify(tokenUsageService).recordUsage(eq(42L), eq(7L), eq(AUX_MODEL),
                eq(new TokenUsage(300, 40)), eq("conv-main"));
    }

    @Test
    @DisplayName("平台身份：子 Agent 线程按 parentCtx.userId 重建作用域（提交线程没有作用域也成立）")
    void rebuildsPlatformScopeOnSubAgentThread() {
        AtomicReference<Long> seenInSubAgentThread = new AtomicReference<>();
        when(model.generate(anyList(), anyList())).thenAnswer(inv -> {
            seenInSubAgentThread.set(PlatformAiUserScope.current());
            return textTurn("结论");
        });

        // 提交线程刻意不建立作用域：真实链路里工具分发跑在流式回调线程上，
        // 请求线程的 ThreadLocal 不跟着走——缺身份时云多租户会抛「未携带用户身份」
        assertNull(PlatformAiUserScope.current());
        SubAgentResult result = newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        assertTrue(result.success());
        assertEquals(PARENT_CTX.userId(), seenInSubAgentThread.get(),
                "子 Agent 线程里必须能取到主会话身份，否则平台通道拿不到 per-user 密钥");
    }

    // ===== 任务级取消（长任务可控） =====

    /**
     * 停一个正在跑的子任务：结果必须明说「是用户停的、不要自动重派」——
     * 只回一句 failed 的话，主循环下一轮会立刻再 dispatch 一次，
     * 用户看到的是「点了停止反而又跑起来了」。
     * 顺带守住鉴权：换一个 conversationId 停不掉别人会话里的子任务。
     */
    @Test
    @DisplayName("取消：停掉在跑的子任务，结果明说是用户停的；跨会话停不动")
    void cancelStopsRunningSubtask() throws Exception {
        java.util.concurrent.CountDownLatch llmEntered = new java.util.concurrent.CountDownLatch(1);
        when(model.generate(anyList(), anyList())).thenAnswer(inv -> {
            llmEntered.countDown();
            Thread.sleep(10_000); // 模拟在途 LLM 调用（cancel(true) 打不断它）
            return textTurn("太迟了");
        });
        // 用 doAnswer 收事件而不是事后 verify：dispatch 跑在另一个线程上，
        // 并发 invoke + verify 会让断言时序敏感
        java.util.concurrent.BlockingQueue<String> events = new java.util.concurrent.LinkedBlockingQueue<>();
        org.mockito.Mockito.doAnswer(inv -> {
            // 必须显式给出类型（getArgument(2, String.class)）。写成
            // String.valueOf(inv.getArgument(2)) 会踩 Java 重载决议：getArgument 是泛型
            // <T> T，编译期挑最具体的 String.valueOf(char[]) 并把 T 推成 char[]，
            // 运行时传进来的是 String 就抛 ClassCastException——而异常被 sendProgress
            // 的 catch 吞掉只 log.warn，于是队列永远空、断言以「没收到 started 事件」失败，
            // 看起来像生产代码不发事件，其实是测试自己炸了。
            events.add(inv.getArgument(2, String.class));
            return null;
        }).when(sse).send(eq("conv-main"), eq("subtask_progress"), any());

        SubAgentService service = newService();
        AtomicReference<SubAgentResult> out = new AtomicReference<>();
        Thread caller = new Thread(() ->
                out.set(service.dispatch("慢任务", null, List.of("search_web"), PARENT_CTX)));
        caller.setDaemon(true);
        caller.start();

        assertTrue(llmEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), "子 Agent 应已进入 LLM 调用");
        String started = events.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(started, "应先收到 started 进度事件");
        String subtaskId = cn.hutool.json.JSONUtil.parseObj(started).getStr("taskId");
        assertNotNull(subtaskId);

        assertFalse(service.cancel(subtaskId, "conv-other"), "别的会话不得停掉本会话的子任务");
        assertTrue(service.cancel(subtaskId, "conv-main"), "本会话应能停掉自己的子任务");

        caller.join(10_000);
        SubAgentResult result = out.get();
        assertNotNull(result, "dispatch 必须返回，不能挂死调用方");
        assertFalse(result.success());
        assertTrue(result.error().contains("stopped by the user"), "要点明是用户停的：" + result.error());
        assertTrue(result.error().contains("Do NOT"), "要禁止自动重派：" + result.error());
        // 结束事件仍与 started 成对（前端按 taskId 配对渲染）
        String finished = events.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        assertNotNull(finished, "停止后仍要发一条结束事件");
        assertTrue(cn.hutool.json.JSONUtil.parseObj(finished).getStr("message").contains("已停止"),
                "给用户看的文案不该是模型看的那段英文：" + finished);
    }

    @Test
    @DisplayName("取消：不存在或已结束的子任务返回 false（登记簿在 dispatch 返回前已移除）")
    void cancelUnknownOrFinishedSubtask() {
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("结论"));
        SubAgentService service = newService();

        assertFalse(service.cancel("subtask-nope", "conv-main"));
        assertFalse(service.cancel(null, "conv-main"));

        SubAgentResult done = service.dispatch("任务", null, List.of("search_web"), PARENT_CTX);
        assertTrue(done.success());
        assertFalse(service.cancel(done.subtaskId(), "conv-main"), "跑完的子任务不再可停");
    }

    @Test
    @DisplayName("tool_scope 容错解析：JSON 数组与逗号/顿号分隔均可")
    void parseToolScopeTolerant() {
        assertEquals(List.of("search_web", "browse_url"),
                com.checkba.service.ai.tools.SubAgentTools.parseToolScope("[\"search_web\", \"browse_url\"]"));
        assertEquals(List.of("search_web", "browse_url"),
                com.checkba.service.ai.tools.SubAgentTools.parseToolScope("search_web, browse_url"));
        assertEquals(List.of("search_web", "browse_url"),
                com.checkba.service.ai.tools.SubAgentTools.parseToolScope("search_web、browse_url"));
        assertTrue(com.checkba.service.ai.tools.SubAgentTools.parseToolScope("  ").isEmpty());
        assertTrue(com.checkba.service.ai.tools.SubAgentTools.parseToolScope(null).isEmpty());
    }

    @Test
    @DisplayName("W6：平台/OpenRouter 流式通道可用时子任务走它（system 提示缓存断点），并把 cached_tokens 记进 token_usage")
    void usesCachedStreamingChannelAndRecordsCachedTokens() {
        com.checkba.service.ai.OpenRouterStreamingChatModel streaming =
                org.mockito.Mockito.mock(com.checkba.service.ai.OpenRouterStreamingChatModel.class);
        when(modelFactory.getStreamingChatModel(any())).thenReturn(streaming);
        org.mockito.stubbing.Answer<Object> reply = inv -> {
            com.checkba.service.ai.ReasoningStreamingHandler h = inv.getArgument(inv.getArguments().length - 1);
            h.onCacheUsage(5000, 4096, 0);
            h.onComplete(Response.from(AiMessage.from("最终结论"), new TokenUsage(5000, 50)));
            return null;
        };
        org.mockito.Mockito.doAnswer(reply).when(streaming).generate(anyList(),
                org.mockito.ArgumentMatchers.<dev.langchain4j.model.StreamingResponseHandler<AiMessage>>any());
        org.mockito.Mockito.doAnswer(reply).when(streaming).generate(anyList(), anyList(),
                org.mockito.ArgumentMatchers.<dev.langchain4j.model.StreamingResponseHandler<AiMessage>>any());

        SubAgentResult result = newService().dispatch("任务", null, List.of(), PARENT_CTX);

        assertTrue(result.success(), String.valueOf(result.error()));
        assertEquals("最终结论", result.result());
        verify(model, never()).generate(anyList());
        verify(model, never()).generate(anyList(), anyList());
        verify(tokenUsageService).recordUsage(eq(42L), eq(7L), eq(AUX_MODEL),
                eq(new TokenUsage(5000, 50)), eq("conv-main"), eq(4096), eq(0));
    }

    @Test
    @DisplayName("dev-board#2280：父会话模型强制零留存时，未指定模型的子 Agent 改走零留存辅助模型")
    void zeroRetentionParentRunsSubAgentOnTheZeroRetentionHelper() {
        String helper = AllowedModels.DEEPSEEK_V4_FLASH.getModelId();
        when(modelFactory.zdrHelperFor(PARENT_CTX.modelId())).thenReturn(helper);
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("结论"));

        newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX);

        verify(modelFactory).getChatModel(helper);
        verify(modelFactory, never()).getChatModel(AUX_MODEL);
    }

    @Test
    @DisplayName("dev-board#2280：零留存会话里指定的模型本身零留存才照用（核验员用主模型），否则改走零留存辅助模型")
    void zeroRetentionParentKeepsAForcedOverrideButReplacesAnUnforcedOne() {
        String helper = AllowedModels.DEEPSEEK_V4_FLASH.getModelId();
        String main = PARENT_CTX.modelId();
        String unforced = AllowedModels.QWEN_3_7_FLASH.getModelId();
        when(modelFactory.zdrHelperFor(main)).thenReturn(helper);
        when(modelFactory.namedHelperModelId(main, main)).thenReturn(main);
        when(modelFactory.namedHelperModelId(unforced, main)).thenReturn(helper);
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("结论"));

        newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX, main);
        verify(modelFactory).getChatModel(main);

        newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX, unforced);
        verify(modelFactory).getChatModel(helper);
        verify(modelFactory, never()).getChatModel(unforced);
    }

    @Test
    @DisplayName("dev-board#2280：父会话模型不在零留存名单上时子 Agent 照旧（指定的模型照用）")
    void ordinaryParentKeepsTheConfiguredOrOverriddenModel() {
        String override = AllowedModels.QWEN_3_7_FLASH.getModelId();
        when(model.generate(anyList(), anyList())).thenReturn(textTurn("结论"));

        newService().dispatch("任务", null, List.of("search_web"), PARENT_CTX, override);

        verify(modelFactory).getChatModel(override);
    }
}

