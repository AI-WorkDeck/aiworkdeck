// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.sun.net.httpserver.HttpServer;
import dev.ai4j.openai4j.OpenAiHttpException;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自有流式客户端的协议契约（dev-board#364）。
 *
 * <p>假服务端回放的是 2026-09-02 对 OpenRouter {@code moonshotai/kimi-k3} 真机探测抓到的
 * 片段形状：思考期间每个 chunk 都是 {@code content:""} + {@code reasoning:"…"} +
 * {@code reasoning_details:[…]}，前面夹着 {@code : OPENROUTER PROCESSING} 注释行；
 * 正文开始后 reasoning 变 null；最后一个 chunk 只带 usage、choices 为空。
 * 旧实现（langchain4j 0.36 / openai4j 0.23）对这条流的行为是：思考全部丢掉、
 * 注释行吞掉、只往 handler 灌一串空字符串——这就是「思考 281 秒前端零提示」的成因。
 */
class OpenRouterStreamingChatModelTest {

    private HttpServer server;
    private volatile String lastRequestBody;
    private volatile String lastAuthHeader;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    /** 注册一条 200 + text/event-stream 的回放；body 里的 "\n" 原样写出。 */
    private void serveStream(String sseBody) {
        serve(200, "text/event-stream", sseBody);
    }

    private void serve(int status, String contentType, String body) {
        server.createContext("/api/v1/chat/completions", ex -> {
            // openai4j 的 Json 开了 INDENT_OUTPUT（"stream" : true），断言前去掉空白
            lastRequestBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).replaceAll("\\s+", "");
            lastAuthHeader = ex.getRequestHeaders().getFirst("Authorization");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", contentType);
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    private static String chunk(String deltaJson, String finish) {
        return "data: {\"id\":\"gen-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                + "\"delta\":" + deltaJson + ",\"finish_reason\":" + (finish == null ? "null" : "\"" + finish + "\"")
                + "}]}\n\n";
    }

    /** 收集三条通道的测试 handler。 */
    private static final class Collector implements ReasoningStreamingHandler {
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final AtomicInteger keepAlives = new AtomicInteger();
        final AtomicInteger emptyTokens = new AtomicInteger();
        final AtomicInteger toolCallDeltas = new AtomicInteger();
        final AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch settled = new CountDownLatch(1);

        @Override public void onNext(String token) {
            if (token.isEmpty()) emptyTokens.incrementAndGet();
            content.append(token);
        }
        @Override public void onReasoning(String d) { reasoning.append(d); }
        @Override public void onKeepAlive() { keepAlives.incrementAndGet(); }
        @Override public void onToolCallDelta() { toolCallDeltas.incrementAndGet(); }
        @Override public void onComplete(Response<AiMessage> r) { done.set(r); settled.countDown(); }
        @Override public void onError(Throwable t) { error.set(t); settled.countDown(); }

        void await() throws InterruptedException {
            assertTrue(settled.await(10, TimeUnit.SECONDS), "流必须在 10 秒内到达终态");
        }
    }

    @Test
    @DisplayName("百炼 qwen 先说一句话再发工具调用：正文与工具调用都要保留（2026-11-11 实录）")
    void bailianQwenTextThenToolCallKeepsToolCall() throws Exception {
        serveStream(new String(getClass().getResourceAsStream("/sse/bailian-qwen-text-then-tool.sse").readAllBytes(),
                StandardCharsets.UTF_8));
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "qwen/qwen3.7-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("在第五条前插入保密条款")),
                List.of(ToolSpecification.builder().name("doc_find_text").description("find").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        AiMessage m = c.done.get().content();
        assertTrue(m.text() != null && m.text().contains("confidentiality"), m::toString);
        assertTrue(m.hasToolExecutionRequests(), m::toString);
        assertEquals("doc_find_text", m.toolExecutionRequests().get(0).name());
        // 工具参数分片也要报给看门狗（dev-board#2213）：它们不走 onNext
        assertTrue(c.toolCallDeltas.get() > 0, "tool_calls 增量必须回调 onToolCallDelta");
    }

    @Test
    @DisplayName("首个工具调用的 id/name 与正文同一分片到达：不能变成无名调用（deepseek 并行调用实录形态）")
    void toolCallHeaderBesideContentKeepsName() throws Exception {
        serveStream(chunk("{\"content\":\"先定位。\",\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"doc_find_text\",\"arguments\":\"\"}}]}", null)
                + chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"keyword\\\":\\\"第三条\\\"}\"}}]}", null)
                + chunk("{\"tool_calls\":[{\"index\":1,\"id\":\"call_b\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"doc_find_text\",\"arguments\":\"{\\\"keyword\\\":\\\"第四条\\\"}\"}}]}", null)
                + chunk("{}", "tool_calls") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("改第三条和第四条")),
                List.of(ToolSpecification.builder().name("doc_find_text").description("find").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        AiMessage m = c.done.get().content();
        assertEquals("先定位。", m.text());
        assertEquals(2, m.toolExecutionRequests().size(), m::toString);
        assertEquals("call_a", m.toolExecutionRequests().get(0).id());
        assertEquals("doc_find_text", m.toolExecutionRequests().get(0).name());
        assertEquals("{\"keyword\":\"第三条\"}", m.toolExecutionRequests().get(0).arguments());
        assertEquals("doc_find_text", m.toolExecutionRequests().get(1).name());
    }

    @Test
    void bailianStreamsToolsAndReasoningWithoutOpenRouterExtensions() throws Exception {
        serveStream(chunk("{\"reasoning_content\":\"consider\"}", null)
                + chunk("{\"tool_calls\":[{\"index\":0,\"id\":\"call_bailian\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]}", null)
                + chunk("{}", "tool_calls") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "awdai_synthetic", baseUrl(), "qwen3.8-flash", Duration.ofSeconds(5), 5, "high",
                new OpenRouterStreamingChatModel.ProviderRouting("price", List.of("bf16"), true, 5));
        Collector collector = new Collector();
        model.generate(List.of(UserMessage.from("read")),
                List.of(ToolSpecification.builder().name("read_file").description("read").build()), collector);
        collector.await();
        assertNull(collector.error.get());
        assertEquals("consider", collector.reasoning.toString());
        assertEquals("read_file", collector.done.get().content().toolExecutionRequests().get(0).name());
        assertEquals("Bearer awdai_synthetic", lastAuthHeader);
        assertTrue(lastRequestBody.contains("\"model\":\"qwen3.8-flash\""));
        for (String field : List.of("provider", "reasoning", "cache_control")) {
            assertFalse(lastRequestBody.contains("\"" + field + "\":"), lastRequestBody);
        }
    }

    @Test
    @DisplayName("Claude through the website gateway: no cache marker and no session id, the gateway refuses both (dev-board#2989)")
    void claudeThroughTheGatewayCarriesNoCacheMarkers() throws Exception {
        serveStream(chunk("{\"content\":\"ok\"}", "stop") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "awdai_synthetic", baseUrl(), "anthropic/claude-opus-5.5", Duration.ofSeconds(5), 5, null, null);
        Collector collector = new Collector();
        model.generate(List.of(dev.langchain4j.data.message.SystemMessage.from("rules"), UserMessage.from("first"),
                AiMessage.from("answer"), UserMessage.from("second")), collector);
        collector.await();
        assertNull(collector.error.get());
        for (String field : List.of("cache_control", "session_id", "provider")) {
            assertFalse(lastRequestBody.contains("\"" + field + "\":"), lastRequestBody);
        }
    }

    @Test
    @DisplayName("思考增量走 onReasoning、正文走 onNext、保活注释走 onKeepAlive，三条通道互不串")
    void reasoningContentAndKeepAliveAreSeparated() throws Exception {
        serveStream(""
                + ": OPENROUTER PROCESSING\n\n"
                + ": OPENROUTER PROCESSING\n\n"
                + chunk("{\"role\":\"assistant\",\"content\":\"\",\"reasoning\":\"先看\","
                        + "\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"先看\"}]}", null)
                + chunk("{\"role\":\"assistant\",\"content\":\"\",\"reasoning\":\"条款\","
                        + "\"reasoning_details\":[{\"type\":\"reasoning.text\",\"text\":\"条款\"}]}", null)
                + chunk("{\"role\":\"assistant\",\"content\":\"修订\",\"reasoning\":null}", null)
                + chunk("{\"role\":\"assistant\",\"content\":\"完成\"}", null)
                + chunk("{\"role\":\"assistant\",\"content\":\"\"}", "stop")
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}\n\n"
                + "data: [DONE]\n\n");

        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "moonshotai/kimi-k3", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("修订这份合同")), c);
        c.await();

        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        assertEquals("先看条款", c.reasoning.toString(), "reasoning 字段必须逐段转发，旧实现在这里是空串");
        assertEquals("修订完成", c.content.toString(), "正文只含 content，思考文本一个字都不许混进去");
        assertTrue(c.keepAlives.get() >= 2, "SSE 注释行是「上游还在跑」的信号，必须转发给看门狗");
        Response<AiMessage> r = c.done.get();
        assertNotNull(r);
        assertEquals("修订完成", r.content().text());
        assertEquals(FinishReason.STOP, r.finishReason());
        assertNotNull(r.tokenUsage());
        assertEquals(10, r.tokenUsage().inputTokenCount());
        assertEquals(5, r.tokenUsage().outputTokenCount());

        assertEquals("Bearer sk-test", lastAuthHeader);
        assertTrue(lastRequestBody.contains("\"stream\":true"), lastRequestBody);
        assertTrue(lastRequestBody.contains("\"stream_options\""), "与 langchain4j 一致：要 usage 就得带 stream_options");
        assertTrue(lastRequestBody.contains("\"include_usage\":true"), lastRequestBody);
        assertTrue(lastRequestBody.contains("\"model\":\"moonshotai/kimi-k3\""), lastRequestBody);
        assertFalse(lastRequestBody.contains("\"tools\""), "没传工具就不该出现 tools 字段");
    }

    @Test
    @DisplayName("工具调用增量按 index 拼装成 ToolExecutionRequest，工具定义随请求下发")
    void toolCallsAreAssembled() throws Exception {
        serveStream(""
                + chunk("{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"pa\"}}]}", null)
                + chunk("{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"th\\\":\\\"a.docx\\\"}\"}}]}", null)
                + chunk("{}", "tool_calls")
                + "data: [DONE]\n\n");

        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        ToolSpecification spec = ToolSpecification.builder().name("read_file").description("read a file").build();
        model.generate(List.of(UserMessage.from("读 a.docx")), List.of(spec), c);
        c.await();

        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        Response<AiMessage> r = c.done.get();
        assertTrue(r.content().hasToolExecutionRequests());
        assertEquals("read_file", r.content().toolExecutionRequests().get(0).name());
        assertEquals("{\"path\":\"a.docx\"}", r.content().toolExecutionRequests().get(0).arguments());
        assertEquals(FinishReason.TOOL_EXECUTION, r.finishReason());
        assertTrue(lastRequestBody.contains("\"tools\":[{\"type\":\"function\""), lastRequestBody);
        assertTrue(lastRequestBody.contains("\"name\":\"read_file\""), lastRequestBody);
    }

    @Test
    @DisplayName("不实现 ReasoningStreamingHandler 的旧 handler 照常拿正文，思考增量静默跳过")
    void plainHandlerStillGetsContent() throws Exception {
        serveStream(""
                + chunk("{\"content\":\"\",\"reasoning\":\"想一下\"}", null)
                + chunk("{\"content\":\"答案\"}", "stop")
                + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        StringBuilder content = new StringBuilder();
        CountDownLatch settled = new CountDownLatch(1);
        AtomicReference<Throwable> err = new AtomicReference<>();
        model.generate(List.of(UserMessage.from("hi")), new StreamingResponseHandler<AiMessage>() {
            @Override public void onNext(String token) { content.append(token); }
            @Override public void onComplete(Response<AiMessage> response) { settled.countDown(); }
            @Override public void onError(Throwable error) { err.set(error); settled.countDown(); }
        });
        assertTrue(settled.await(10, TimeUnit.SECONDS));
        assertNull(err.get());
        assertEquals("答案", content.toString());
    }

    @Test
    @DisplayName("非 2xx 映射成 OpenAiHttpException 并带状态码——LlmErrorClassifier 靠它把 429 归入限流")
    void httpErrorKeepsStatusCode() throws Exception {
        serve(429, "application/json", "{\"error\":{\"message\":\"Rate limit exceeded\",\"code\":429}}");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("hi")), c);
        c.await();

        assertNull(c.done.get(), "HTTP 错误绝不能按成功收尾");
        assertTrue(c.error.get() instanceof OpenAiHttpException, String.valueOf(c.error.get()));
        assertEquals(429, ((OpenAiHttpException) c.error.get()).code());
        assertEquals(LlmErrorClassifier.Kind.RATE_LIMITED, LlmErrorClassifier.classify(c.error.get()));
    }

    @Test
    @DisplayName("HTTP 200 里用 data 事件送来的上游错误也要当错误，不许按空回复静默收尾")
    void inStreamErrorObjectIsSurfaced() throws Exception {
        serveStream("data: {\"error\":{\"message\":\"Provider returned error\",\"code\":502}}\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("hi")), c);
        c.await();

        assertNull(c.done.get());
        assertTrue(c.error.get() instanceof OpenAiHttpException, String.valueOf(c.error.get()));
        assertEquals(502, ((OpenAiHttpException) c.error.get()).code());
        assertEquals(LlmErrorClassifier.Kind.TRANSIENT, LlmErrorClassifier.classify(c.error.get()));
    }

    @Test
    @DisplayName("dev-board#3172：官网网关流中 data 错误事件（字符串 error.code 为 usage_pending）映射到 requestOutcomeUncertain 且不算没扣费")
    void websiteGatewayInStreamUsagePendingMapsToRequestOutcomeUncertain() throws Exception {
        String ssePayload = "{\"error\":{\"code\":\"usage_pending\",\"type\":\"usage_pending\",\"message\":\"本次用量待核对，可到账户页查看\"}}";
        serveStream("data: " + ssePayload + "\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "awdai_test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("hi")), c);
        c.await();

        assertNull(c.done.get(), ssePayload);
        assertTrue(c.error.get() instanceof OpenAiHttpException, String.valueOf(c.error.get()));
        assertFalse(LlmErrorClassifier.isSurelyUncharged(c.error.get()), ssePayload);
        assertEquals("requestOutcomeUncertain",
                AiFailureNotices.keyFor(LlmErrorClassifier.classify(c.error.get()), c.error.get(), true),
                ssePayload);
    }

    @Test
    @DisplayName("dev-board#3172：官网网关流中 data 错误事件（字符串 error.code 为 upstream_failed）映射到 requestOutcomeUncertain 且不算没扣费")
    void websiteGatewayInStreamUpstreamFailedMapsToRequestOutcomeUncertain() throws Exception {
        String ssePayload = "{\"error\":{\"code\":\"upstream_failed\",\"type\":\"upstream_failed\",\"message\":\"模型服务暂时不可用\"}}";
        serveStream("data: " + ssePayload + "\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "awdai_test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("hi")), c);
        c.await();

        assertNull(c.done.get(), ssePayload);
        assertTrue(c.error.get() instanceof OpenAiHttpException, String.valueOf(c.error.get()));
        assertFalse(LlmErrorClassifier.isSurelyUncharged(c.error.get()), ssePayload);
        assertEquals("requestOutcomeUncertain",
                AiFailureNotices.keyFor(LlmErrorClassifier.classify(c.error.get()), c.error.get(), true),
                ssePayload);
    }

    @Test
    @DisplayName("多个模型实例共享同一 OkHttp ConnectionPool 与 Dispatcher，避免高并发下每个实例自建连接池")
    void multipleModelInstancesShareConnectionPoolAndDispatcher() {
        OpenRouterStreamingChatModel m1 = new OpenRouterStreamingChatModel(
                "sk-1", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        OpenRouterStreamingChatModel m2 = new OpenRouterStreamingChatModel(
                "sk-2", baseUrl(), "moonshotai/kimi-k3", Duration.ofSeconds(10));

        org.junit.jupiter.api.Assertions.assertSame(
                m1.httpClient().connectionPool(),
                m2.httpClient().connectionPool(),
                "不同模型实例应复用同一个 OkHttp ConnectionPool");
        org.junit.jupiter.api.Assertions.assertSame(
                m1.httpClient().dispatcher(),
                m2.httpClient().dispatcher(),
                "不同模型实例应复用同一个 OkHttp Dispatcher");
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("W6：核验员一轮——并行工具调用总是打开；具名强制 / none / auto，其余字段不动")
    void consultRoundSetsParallelCallsAndToolChoice() throws Exception {
        String body = "{\"model\":\"q\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"search_project_content\"}}]}";
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode forced = om.readTree(OpenRouterStreamingChatModel.withConsultRound(body, "search_project_content", true));
        org.junit.jupiter.api.Assertions.assertEquals("function", forced.path("tool_choice").path("type").asText());
        org.junit.jupiter.api.Assertions.assertEquals("search_project_content", forced.path("tool_choice").path("function").path("name").asText());
        org.junit.jupiter.api.Assertions.assertTrue(forced.path("parallel_tool_calls").asBoolean());
        org.junit.jupiter.api.Assertions.assertEquals("q", forced.path("model").asText());
        org.junit.jupiter.api.Assertions.assertEquals(1, forced.path("tools").size());
        com.fasterxml.jackson.databind.JsonNode none = om.readTree(OpenRouterStreamingChatModel.withConsultRound(body, "none", false));
        org.junit.jupiter.api.Assertions.assertEquals("none", none.path("tool_choice").asText());
        org.junit.jupiter.api.Assertions.assertEquals(1, none.path("tools").size(), "tools stay declared so earlier tool calls remain valid");
        com.fasterxml.jackson.databind.JsonNode auto = om.readTree(OpenRouterStreamingChatModel.withConsultRound(body, "auto", false));
        org.junit.jupiter.api.Assertions.assertTrue(auto.path("tool_choice").isMissingNode());
        org.junit.jupiter.api.Assertions.assertTrue(auto.path("parallel_tool_calls").asBoolean());
        com.fasterxml.jackson.databind.JsonNode undeclared = om.readTree(OpenRouterStreamingChatModel.withConsultRound(body, "read_document", false));
        org.junit.jupiter.api.Assertions.assertTrue(undeclared.path("tool_choice").isMissingNode());
    }

    /** 把一段正文按给定长度切成 SSE 分片（JSON 转义交给 Jackson）。 */
    private static String contentChunks(String text, int size) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i += size) {
            sb.append(chunk("{\"content\":" + om.writeValueAsString(text.substring(i, Math.min(text.length(), i + size))) + "}", null));
        }
        return sb.toString();
    }

    @Test
    @DisplayName("DSML 调用写进正文、工具已下发：还原成原生调用，用户流里一个协议字符都没有（dev-board#2224 实录形态）")
    void dsmlInContentWithOfferedToolBecomesNativeCall() throws Exception {
        String text = "我先通读一遍。\n" + DsmlToolCallsTest.RECORDED;
        serveStream(contentChunks(text, 7) + chunk("{}", "stop") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("起草起诉状")),
                List.of(ToolSpecification.builder().name("doc_get_document_text").description("read").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        assertEquals("我先通读一遍。\n", c.content.toString());
        AiMessage m = c.done.get().content();
        assertTrue(m.hasToolExecutionRequests(), m::toString);
        assertEquals("doc_get_document_text", m.toolExecutionRequests().get(0).name());
        assertEquals("{\"maxParagraphs\":60,\"startParagraph\":0}", m.toolExecutionRequests().get(0).arguments());
        assertFalse(m.text() != null && m.text().contains("DSML"), m::toString);
        assertTrue(c.toolCallDeltas.get() > 0, "扣下的 DSML 字节要报给看门狗");
    }

    @Test
    @DisplayName("DSML 调用写进正文、本轮没下发工具（收尾轮实录）：改写成文本调用交给编排器，不给用户看原文")
    void dsmlInContentWithoutToolsBecomesXmlCall() throws Exception {
        String text = "我先通读一遍。\n" + DsmlToolCallsTest.RECORDED;
        serveStream(contentChunks(text, 5) + chunk("{}", "stop") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("总结一下")), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        String xml = "<tool_code>doc_get_document_text({\"maxParagraphs\":60,\"startParagraph\":0})</tool_code>";
        assertEquals("我先通读一遍。\n" + xml, c.content.toString());
        AiMessage m = c.done.get().content();
        assertFalse(m.hasToolExecutionRequests(), m::toString);
        assertEquals("我先通读一遍。\n" + xml, m.text());
    }

    private static String nativeDocStartStream() {
        return chunk("{\"tool_calls\":[{\"index\":0,\"id\":\"call_597e\",\"type\":\"function\","
                + "\"function\":{\"name\":\"doc_start_stream\",\"arguments\":\"{\\\"fileId\\\":1,\\\"fileName\\\":\\\"QA2213.docx\\\"}\"}}]}", null);
    }

    @Test
    @DisplayName("Q 实录（2026-12-10 master）：正文两段截断的 DSML + 同一条消息里的原生调用——只留原生那一个，正文只剩开场白")
    void recordedTruncatedDsmlBesideNativeCallKeepsOnlyTheNativeCall() throws Exception {
        String text = new String(getClass().getResourceAsStream("/dsml/q-2213-native-plus-dsml.txt").readAllBytes(),
                StandardCharsets.UTF_8);
        serveStream(contentChunks(text, 9) + nativeDocStartStream() + chunk("{}", "tool_calls") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("起草起诉状")),
                List.of(ToolSpecification.builder().name("doc_start_stream").description("stream").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        assertEquals("文档当前为空白，我直接用流式写入起草起诉状。\n\n", c.content.toString());
        AiMessage m = c.done.get().content();
        assertEquals(1, m.toolExecutionRequests().size(), m::toString);
        assertEquals("call_597e", m.toolExecutionRequests().get(0).id());
        assertFalse(m.text() != null && m.text().contains("DSML"), m::toString);
    }

    @Test
    @DisplayName("完整的 DSML 调用 + 同一调用的原生版本：只执行一次（回声不还原），正文不留协议原文")
    void completeDsmlEchoOfANativeCallIsNotRestoredTwice() throws Exception {
        String echo = "开始写入。\n<｜DSML｜tool_calls>\n<｜DSML｜invoke name=\"doc_start_stream\">\n"
                + "<｜DSML｜parameter name=\"fileId\" string=\"false\">1</｜DSML｜parameter>\n"
                + "<｜DSML｜parameter name=\"fileName\" string=\"true\">QA2213.docx</｜DSML｜parameter>\n"
                + "</｜DSML｜invoke>\n</｜DSML｜tool_calls>";
        serveStream(contentChunks(echo, 6) + nativeDocStartStream() + chunk("{}", "tool_calls") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("起草起诉状")),
                List.of(ToolSpecification.builder().name("doc_start_stream").description("stream").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        AiMessage m = c.done.get().content();
        assertEquals(1, m.toolExecutionRequests().size(), () -> "同一调用不许执行两遍：" + m);
        assertEquals("开始写入。\n", m.text());
        assertEquals("开始写入。\n", c.content.toString());
    }

    @Test
    @DisplayName("dev-board#2867: Qwen 模板写进正文的调用——流里和最终正文都不留原文，还原成文本调用")
    void qwenTemplateCallInContentBecomesXmlCall() throws Exception {
        String text = "先列清单。\n<todo_write>\n<parameter=todos>\n[]\n</parameter>\n</function>";
        serveStream(contentChunks(text, 5) + chunk("{}", "stop") + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "qwen/qwen3.7-plus", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(List.of(UserMessage.from("审一下")),
                List.of(ToolSpecification.builder().name("todo_write").description("todo").build()), c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        String clean = "先列清单。\n<tool_code>todo_write({\"todos\":\"[]\"})</tool_code>";
        assertEquals(clean, c.content.toString());
        assertEquals(clean, c.done.get().content().text());
    }

    // ==================== dev-board#2512: usage.cost on the final stream event ====================

    private static final class CostCollector implements ReasoningStreamingHandler {
        final AtomicReference<java.math.BigDecimal> cost = new AtomicReference<>();
        final AtomicInteger costCalls = new AtomicInteger();
        final CountDownLatch settled = new CountDownLatch(1);
        @Override public void onNext(String token) { }
        @Override public void onComplete(Response<AiMessage> r) { settled.countDown(); }
        @Override public void onError(Throwable t) { settled.countDown(); }
        @Override public void onProviderCost(java.math.BigDecimal c) { cost.set(c); costCalls.incrementAndGet(); }
    }

    private CostCollector streamWithUsage(String usageJson, String apiKey, boolean openRouter) throws Exception {
        serveStream(chunk("{\"content\":\"ok\"}", "stop")
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":" + usageJson + "}\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(apiKey, baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        model.providerCostChannel = openRouter;   // the test server is on 127.0.0.1, not openrouter.ai
        CostCollector c = new CostCollector();
        model.generate(List.of(UserMessage.from("hi")), c);
        assertTrue(c.settled.await(10, TimeUnit.SECONDS));
        return c;
    }

    @Test
    @DisplayName("dev-board#2512: usage.cost on the final event (number or numeric string) reaches onProviderCost once")
    void finalChunkCostIsReported() throws Exception {
        CostCollector n = streamWithUsage("{\"prompt_tokens\":12000,\"completion_tokens\":300,\"cost\":0.0041235}", "sk-or-x", true);
        assertEquals(0, new java.math.BigDecimal("0.0041235").compareTo(n.cost.get()));
        assertEquals(1, n.costCalls.get());
        stopServer(); startServer();
        CostCollector t = streamWithUsage("{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":\"0.00002\"}", "sk-or-x", true);
        assertEquals(0, new java.math.BigDecimal("0.00002").compareTo(t.cost.get()));
        stopServer(); startServer();
        CostCollector z = streamWithUsage("{\"prompt_tokens\":0,\"completion_tokens\":0,\"cost\":0}", "sk-or-x", true);
        assertEquals(0, java.math.BigDecimal.ZERO.compareTo(z.cost.get()), "zero is a real figure for a call with no tokens");
    }

    @Test
    @DisplayName("dev-board#2512: absent, null, negative, non-numeric cost → nothing; the China gateway and other hosts never report")
    void badOrForeignCostIsIgnored() throws Exception {
        for (String usage : new String[]{
                "{\"prompt_tokens\":10,\"completion_tokens\":2}",
                "{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":null}",
                "{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":-0.5}",
                "{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":\"NaN\"}",
                "{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":\"abc\"}",
                "{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":{\"x\":1}}"}) {
            CostCollector c = streamWithUsage(usage, "sk-or-x", true);
            assertEquals(0, c.costCalls.get(), usage);
            stopServer(); startServer();
        }
        CostCollector foreign = streamWithUsage("{\"prompt_tokens\":10,\"completion_tokens\":2,\"cost\":0.01}", "sk-or-x", false);
        assertEquals(0, foreign.costCalls.get(), "not openrouter.ai: never reported");
        assertTrue(OpenRouterStreamingChatModel.reportsProviderCost("sk-or-x", "https://openrouter.ai/api/v1"));
        assertFalse(OpenRouterStreamingChatModel.reportsProviderCost("awdai_x", "https://openrouter.ai/api/v1"), "China gateway credential");
        assertFalse(OpenRouterStreamingChatModel.reportsProviderCost("sk-x", "https://www.aiworkdeck.cn/api/account/ai/v1"));
        assertFalse(OpenRouterStreamingChatModel.reportsProviderCost("sk-x", "https://openrouter.ai.evil.example/api/v1"));
        assertFalse(OpenRouterStreamingChatModel.reportsProviderCost("sk-x", null));
        assertNull(OpenRouterStreamingChatModel.providerCostOf(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree("{\"cost\":1e400}")), "non-finite");
    }

    @Test
    @DisplayName("复审 12 R12-1: a cost of 0 on a call that has tokens is not a charge figure — absent, the row falls back")
    void zeroCostWithTokensIsAbsent() throws Exception {
        CostCollector c = streamWithUsage("{\"prompt_tokens\":12000,\"completion_tokens\":300,\"cost\":0}", "sk-or-x", true);
        assertEquals(0, c.costCalls.get());
        assertNull(OpenRouterStreamingChatModel.providerCostOf(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree("{\"prompt_tokens\":0,\"completion_tokens\":5,\"cost\":\"0.0\"}")));
    }

    @Test
    @DisplayName("复审 12 R12-3: hostile cost values are ignored; tiny scales round UP to the column scale; parsing never throws")
    void hostileCostValuesAreIgnoredAndScaleRoundsUp() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper big = new com.fasterxml.jackson.databind.ObjectMapper()
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        for (String usage : new String[]{
                "{\"prompt_tokens\":1,\"cost\":\"1e1000000000\"}",
                "{\"prompt_tokens\":1,\"cost\":\"999999999999\"}",
                "{\"prompt_tokens\":1,\"cost\":\"0.000000000000000000000000000001\"}",   // > 32 chars
                "{\"prompt_tokens\":1,\"cost\":\"100000.5\"}",
                "{\"prompt_tokens\":1,\"cost\":1e15}",
                "{\"prompt_tokens\":1,\"cost\":1e1000000000}",
                "{\"prompt_tokens\":1,\"cost\":\" 1,5 \"}",
                "{\"prompt_tokens\":1,\"cost\":true}"}) {
            assertNull(OpenRouterStreamingChatModel.providerCostOf(big.readTree(usage)), usage);
            assertNull(OpenRouterStreamingChatModel.providerCostOf(new com.fasterxml.jackson.databind.ObjectMapper().readTree(usage)), usage);
        }
        assertEquals(new java.math.BigDecimal("0.0000000002"), OpenRouterStreamingChatModel.providerCostOf(
                big.readTree("{\"prompt_tokens\":1,\"cost\":0.00000000010001}")), "rounded UP, never truncated");
        assertEquals(new java.math.BigDecimal("100000"), OpenRouterStreamingChatModel.providerCostOf(
                big.readTree("{\"prompt_tokens\":1,\"cost\":\"100000\"}")));
    }

    @Test
    @DisplayName("复审 12 R12-3: a hostile cost on the stream → the turn completes as on master and the row is written with provider_cost null")
    void aHostileCostNeverDisturbsTheTurn() throws Exception {
        serveStream(chunk("{\"content\":\"ok\"}", "stop")
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,"
                + "\"cost\":\"1e1000000000\"}}\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-or-x", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        model.providerCostChannel = true;
        TokenUsageService usage = org.mockito.Mockito.mock(TokenUsageService.class);
        AgentStreamHandler h = new AgentStreamHandler(org.mockito.Mockito.mock(SseEmitterService.class), "conv-h", usage,
                "1", 1L, "deepseek/deepseek-v4-pro", 0L);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Response<AiMessage>> result = new AtomicReference<>();
        h.setOnComplete(r -> { result.set(r); done.countDown(); });
        h.setOnError(e -> done.countDown());
        model.generate(List.of(UserMessage.from("hi")), h);
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertNotNull(result.get(), "the turn completed");
        assertEquals("ok", result.get().content().text());
        org.mockito.Mockito.verify(usage).recordUsage(org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq("deepseek/deepseek-v4-pro"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("conv-h"), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.<java.math.BigDecimal>isNull());
    }

    @Test
    @DisplayName("复审 12 F12-2: the cost is reported once, from the last usage block — an earlier block's cost does not survive a final block without one")
    void onlyTheLastUsageBlockCounts() throws Exception {
        serveStream(chunk("{\"content\":\"ok\"}", null)
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":1,\"cost\":0.001}}\n\n"
                + chunk("{\"content\":\"!\"}", "stop")
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-or-x", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        model.providerCostChannel = true;
        CostCollector c = new CostCollector();
        model.generate(List.of(UserMessage.from("hi")), c);
        assertTrue(c.settled.await(10, TimeUnit.SECONDS));
        assertEquals(0, c.costCalls.get());
    }

    @Test
    @DisplayName("dev-board#2894: a stream without an answer still reports its cost, before the error")
    void anEmptyAnswerReportsItsCost() throws Exception {
        serveStream(chunk("{\"content\":\"\"}", "stop")
                + "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"cost\":0.002}}\n\ndata: [DONE]\n\n");
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-or-x", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
        model.providerCostChannel = true;
        List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        model.generate(List.of(UserMessage.from("hi")), new ReasoningStreamingHandler() {
            @Override public void onNext(String token) { }
            @Override public void onComplete(Response<AiMessage> r) { order.add("complete"); settled.countDown(); }
            @Override public void onError(Throwable t) { error.set(t); order.add("error"); settled.countDown(); }
            @Override public void onProviderCost(java.math.BigDecimal c) { order.add("cost " + c); }
        });
        assertTrue(settled.await(10, TimeUnit.SECONDS));
        assertEquals(List.of("cost 0.002", "error"), order);
        var empty = org.junit.jupiter.api.Assertions.assertInstanceOf(OpenRouterStreamingChatModel.EmptyResponseException.class, error.get());
        assertEquals(120, empty.tokenUsage().totalTokenCount());
    }

    @Test
    @DisplayName("dev-board#2894: only whitespace, or only reasoning, is one empty answer: one usage record, one end state")
    void whitespaceOrReasoningOnlyEndsOnceAsAnEmptyAnswer() throws Exception {
        String usageBlock = "data: {\"id\":\"gen-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":20,\"cost\":0.002}}\n\ndata: [DONE]\n\n";
        for (String body : List.of(chunk("{\"content\":\"\\n\\n\"}", null) + chunk("{\"content\":\"  \"}", "stop"),
                chunk("{\"reasoning\":\"先核对第三条\"}", null) + chunk("{}", "stop"))) {
            stopServer();
            startServer();
            serveStream(body + usageBlock);
            OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-or-x", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5));
            model.providerCostChannel = true;
            TokenUsageService usage = org.mockito.Mockito.mock(TokenUsageService.class);
            AgentStreamHandler h = new AgentStreamHandler(org.mockito.Mockito.mock(SseEmitterService.class), "conv-e", usage,
                    "1", 1L, "deepseek/deepseek-v4-pro", 0L);
            List<String> ends = new java.util.concurrent.CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            h.setOnComplete(r -> { ends.add("complete"); done.countDown(); });
            h.setOnError(e -> { ends.add(LlmErrorClassifier.classify(e).name()); done.countDown(); });
            model.generate(List.of(UserMessage.from("hi")), h);
            assertTrue(done.await(10, TimeUnit.SECONDS));
            Thread.sleep(200);
            assertEquals(List.of("EMPTY_ANSWER"), ends, body);
            org.mockito.Mockito.verify(usage, org.mockito.Mockito.times(1)).recordUsage(org.mockito.ArgumentMatchers.eq(1L),
                    org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq("deepseek/deepseek-v4-pro"),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("conv-e"), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(new java.math.BigDecimal("0.002")));
        }
    }

    @Test
    @DisplayName("dev-board#2894: a 402 re-send with fewer max_tokens is free, so it happens even while the turn forbids paid re-sends")
    void anAffordableRefusalIsStillResentWhenPaidResendsAreForbidden() throws Exception {
        for (boolean allowed : new boolean[]{true, false}) {
            stopServer();
            startServer();
            AtomicInteger requests = new AtomicInteger();
            server.createContext("/api/v1/chat/completions", ex -> {
                ex.getRequestBody().readAllBytes();
                boolean first = requests.incrementAndGet() == 1;
                byte[] out = (first ? "{\"error\":{\"message\":\"This request requires more credits, or fewer max_tokens. You requested up to "
                        + "32768 tokens, but can only afford 16226\",\"code\":402}}"
                        : chunk("{\"content\":\"ok\"}", "stop") + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", first ? "application/json" : "text/event-stream");
                ex.sendResponseHeaders(first ? 402 : 200, out.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(out); }
            });
            AgentStreamHandler h = new AgentStreamHandler(org.mockito.Mockito.mock(SseEmitterService.class), "conv-r",
                    org.mockito.Mockito.mock(TokenUsageService.class), "1", 1L, "deepseek/deepseek-v4-pro", 0L);
            h.setResendCheck(() -> allowed);
            CountDownLatch done = new CountDownLatch(1);
            h.setOnComplete(r -> done.countDown());
            h.setOnError(e -> done.countDown());
            new OpenRouterStreamingChatModel("sk-or-x", baseUrl(), "deepseek/deepseek-v4-pro", Duration.ofSeconds(5))
                    .generate(List.of(UserMessage.from("hi")), h);
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(2, requests.get(), "allowed=" + allowed);
        }
    }
}
