// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.model.dto.SearchRequest;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.FileTagRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.TagRepository;
import com.checkba.service.ContentSearchService;
import com.checkba.service.DocumentTextService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.QichachaService;
import com.checkba.service.TushareService;
import com.checkba.service.ai.tools.EnterpriseDataTools;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 日志只记长度：AI 回答、搜索词、查询的公司名不进后端日志，级别调到最细也一样。 */
class LogLengthsOnlyTest {

    private static final String MARK = "独特字串QX7319";

    private final Logger app = (Logger) LoggerFactory.getLogger("com.checkba");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level previous;

    @BeforeEach
    void capture() {
        previous = app.getLevel();
        app.setLevel(Level.TRACE);
        logs.start();
        app.addAppender(logs);
    }

    @AfterEach
    void release() {
        app.detachAppender(logs);
        logs.stop();
        app.setLevel(previous);
    }

    private String logged() {
        return List.copyOf(logs.list).stream().map(e -> e.getFormattedMessage()
                + (e.getThrowableProxy() == null ? "" : "\n" + ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(e.getThrowableProxy()))).collect(Collectors.joining("\n"));
    }

    private void finishAnswer(String answer) {
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv-log",
                mock(TokenUsageService.class), "1", 1L, "m", 0L);
        handler.setOnComplete(ignored -> {});
        handler.onNext(answer.substring(0, 5));
        handler.onNext(answer.substring(5));
        handler.onComplete(Response.from(AiMessage.from(answer), new TokenUsage(10, 2)));
    }

    @Test
    void answerIsLoggedByLengthOnly() {
        String answer = "<final>第三条的违约金为" + MARK + "。</final>";
        finishAnswer(answer);
        String out = logged();
        assertFalse(out.contains(MARK), out);
        assertTrue(out.contains("Response completed for conv-log (" + answer.length() + " chars)"), out);
    }

    @Test
    void searchTermAndFileNameAreNotLogged() throws Exception {
        ProjectFile file = new ProjectFile();
        file.setId(41L);
        file.setProjectId(10L);
        file.setName(MARK + ".txt");
        file.setFileType("txt");
        file.setFilePath("projects/10/" + MARK + ".txt");
        file.setIsDeleted(false);
        file.setIsFolder(false);
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(10L)).thenReturn(List.of(file));
        DocumentTextService text = mock(DocumentTextService.class);
        when(text.extractPlainText(any())).thenReturn("前文 " + MARK + " 后文");
        ProjectFileAccessService access = mock(ProjectFileAccessService.class);
        when(access.readFilterForProject(any(), any())).thenReturn(f -> true);
        ContentSearchService service = new ContentSearchService(files, mock(FileTagRepository.class),
                mock(TagRepository.class), text, null, access);
        try {
            SearchRequest request = new SearchRequest();
            request.setQuery(MARK);
            assertTrue(service.searchContent(10L, request, 7L).getTotalFiles() > 0, "the search itself still finds the file");
        } finally {
            service.shutdown();
        }
        String out = logged();
        assertFalse(out.contains(MARK), out);
        assertTrue(out.contains("query='[" + MARK.length() + " chars]'"), out);
    }

    @Test
    void queriedCompanyNameIsNotLogged() throws Exception {
        String company = MARK + "有限公司";
        QichachaService qichacha = mock(QichachaService.class);
        when(qichacha.queryEciInfoJson(company)).thenReturn("{}");
        new EnterpriseDataTools(qichacha, mock(TushareService.class)).qichacha_query(company);
        String out = logged();
        assertFalse(out.contains(MARK), out);
        assertTrue(out.contains("[" + company.length() + " chars]"), out);
    }

    @Test
    void memoryLookupDoesNotLogTheQuestion() {
        com.checkba.service.ai.memory.MemoryManager memory = new com.checkba.service.ai.memory.MemoryManager(
                mock(com.checkba.repository.MemoryEntryRepository.class), mock(com.checkba.repository.ConversationSummaryRepository.class),
                mock(com.checkba.repository.ProjectMemoryRepository.class), mock(com.checkba.repository.UserMemoryRepository.class), null, null);
        String question = "请看" + MARK + "的付款条款";
        for (String only : List.of("retrieve", "semantic", "hybrid", "typed")) {
            try {
                switch (only) {
                    case "retrieve" -> memory.retrieveMemories(1L, question, null, 5);
                    case "semantic" -> memory.semanticSearch(1L, question, 5);
                    case "hybrid" -> memory.hybridSearch(1L, question, 5);
                    default -> memory.hybridSearch(1L, question, "decision", 5);
                }
            } catch (RuntimeException noVectorStore) {
                // 只看日志
            }
        }
        String out = logged();
        assertFalse(out.contains(MARK), out);
        for (String line : List.of("Retrieving memories", "Semantic search", "Hybrid search (RRF)", "Hybrid search with type filter")) {
            assertTrue(out.lines().anyMatch(l -> l.startsWith(line) && l.contains("query=[" + question.length() + " chars]")), line + "\n" + out);
        }
    }

    @Test
    void conversationTitleIsNotLogged() throws Exception {
        String title = MARK + "违约责任";
        var messages = mock(com.checkba.service.ProjectAiMessageService.class);
        when(messages.generateConversationTitle(any(), any())).thenReturn(title);
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "messageService", messages);
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "chatModelFactory", mock(ChatModelFactory.class));
        org.springframework.test.util.ReflectionTestUtils.setField(orchestrator, "sseEmitterService", mock(SseEmitterService.class));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(orchestrator, "submitConversationTitle", "conv-log", MARK, "m", 1L);
        String line = "Conversation title generated: conv-log -> [" + title.length() + " chars]";
        for (int i = 0; i < 100 && !logged().contains(line); i++) Thread.sleep(50); // 异步起标题
        String out = logged();
        assertTrue(out.contains(line), out);
        assertFalse(out.contains(MARK), out);
    }

    @Test
    void autoTagAnswerIsNotLogged() {
        ChatModelFactory models = mock(ChatModelFactory.class);
        var model = mock(dev.langchain4j.model.chat.ChatLanguageModel.class, org.mockito.Mockito.withSettings()
                .defaultAnswer(call -> call.getMethod().getReturnType() == Response.class
                        ? Response.from(AiMessage.from(MARK + ",违约责任")) : null));
        when(models.getAuxChatModel()).thenReturn(model);
        DocumentTextService text = mock(DocumentTextService.class, org.mockito.Mockito.withSettings()
                .defaultAnswer(call -> call.getMethod().getReturnType() == String.class ? (MARK + "正文").repeat(20) : null));
        var tags = mock(com.checkba.service.TagService.class);
        when(tags.getOrCreateSystemTag(any(), any(), any())).thenThrow(new IllegalStateException("exists: " + MARK));
        AutoTaggingService service = new AutoTaggingService(models, tags, mock(com.checkba.service.FileTagService.class),
                text, mock(TokenUsageService.class));
        service.setFileAccess(mock(com.checkba.service.ProjectFileAccessService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "autoTaggingEnabled", true);
        service.autoTagFile(1L, 41L, "projects/1/" + MARK + ".docx", 7L);
        String out = logged();
        assertFalse(out.contains(MARK), out);
        assertTrue(out.contains("LLM Auto-tag response: [" + (MARK + ",违约责任").length() + " chars]"), out);
        assertTrue(out.contains("Failed to add tag"), out);
    }

    /** 服务商报错：固定字段照记，照抄进来的用户输入（不管放在哪个字段）一个字都没有。 */
    @Test
    void upstreamErrorKeepsFixedFieldsAndNeverTheUsersWords() throws Exception {
        String english = "Acme will sue Beta";
        String good = refused(400, "{\"error\":{\"code\":\"invalid_request\",\"type\":\"invalid_request_error\",\"message\":\"cannot use: " + MARK + " " + english
                + "\",\"metadata\":{\"provider_name\":\"Together AI\",\"flagged_input\":\"" + MARK + "\",\"raw\":\"" + english + "\"}},\"request_id\":\"req_7f-3\"}");
        assertTrue(good.contains("Model call refused: model=test/model kind=FATAL refusal=- provider=- ms="), good);
        assertTrue(good.contains("HTTP 400 code=invalid_request type=invalid_request_error requestId=req_7f-3 provider=Together-AI"), good);
        assertTrue(good.matches("(?s).* requestChars=\\d+ .*"), good);

        String echoed = refused(400, "{\"error\":{\"code\":\"" + MARK + "\",\"type\":\"" + english + "\",\"message\":\"x\",\"metadata\":{\"provider_name\":\""
                + english + ", " + MARK + "\"}},\"request_id\":\"13800138000\"}");
        assertTrue(echoed.contains("code=格式不符 type=格式不符 requestId=格式不符 provider=未知供应商"), echoed);
        assertFalse(echoed.contains("13800138000"), echoed);

        String numeric = refused(429, "{\"error\":{\"code\":429,\"message\":\"" + MARK + "\"}}");
        assertTrue(numeric.contains("HTTP 429 code=429 type=- requestId=req-hdr1"), numeric);
        String quota = refused(402, "{\"error\":{\"code\":402,\"message\":\"" + MARK + "\",\"metadata\":{\"limit_source\":\"openrouter_credits\"}}}");
        assertTrue(quota.contains("kind=QUOTA_EXHAUSTED") && quota.contains("code=402 type=- limitSource=openrouter_credits"), quota);
        String terms = refused(403, "{\"error\":{\"code\":403,\"message\":\"The request is prohibited due to a violation of provider Terms Of Service. " + MARK + "\"}}");
        assertTrue(terms.contains("kind=FATAL refusal=provider_terms provider=") && terms.contains("HTTP 403"), terms);
        String gone = refused(404, "{\"error\":{\"code\":404,\"message\":\"No endpoints found for " + MARK + "\"}}");
        assertTrue(gone.contains("kind=MODEL_UNAVAILABLE refusal=no_endpoints provider=") && gone.contains("HTTP 404"), gone);
        String object = refused(500, "{\"error\":{\"code\":{\"text\":\"" + MARK + "\"},\"type\":[\"" + english + "\"]}}");
        assertTrue(object.contains("HTTP 500 code=格式不符 type=格式不符"), object);
        assertTrue(refused(502, "<html>" + MARK + " " + english + "</html>").contains("HTTP 502 code=- type=-"));
        // 先 200 再用 data 事件送来的报错
        assertTrue(refused(200, "data: {\"error\":{\"code\":503,\"message\":\"" + MARK + " " + english + "\"}}\n\n").contains("HTTP 503 code=503"));
    }

    /** 用真的流式通道与真的 AgentStreamHandler 打一次本机假服务商，返回这一次写出的全部日志。 */
    private String refused(int status, String body) throws Exception {
        logs.list.clear();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("X-Request-Id", "req-hdr1");
            ex.getResponseHeaders().add("Content-Type", status == 200 ? "text/event-stream" : "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            try (var out = ex.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var done = new java.util.concurrent.CountDownLatch(1);
            AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv-log",
                    mock(TokenUsageService.class), "1", 1L, "test/model", 0L);
            handler.setOnError(e -> {
                org.slf4j.LoggerFactory.getLogger("com.checkba.test").warn("why: {}", com.checkba.util.LogSafe.why(e));
                done.countDown();
            });
            new OpenRouterStreamingChatModel("sk-test", "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1", "test/model",
                    java.time.Duration.ofSeconds(5)).generate(List.of(dev.langchain4j.data.message.UserMessage.from(MARK)), handler);
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            server.stop(0);
        }
        String out = logged();
        assertFalse(out.contains(MARK) || out.contains("Acme") || out.contains("sue Beta"), out);
        return out;
    }
}
