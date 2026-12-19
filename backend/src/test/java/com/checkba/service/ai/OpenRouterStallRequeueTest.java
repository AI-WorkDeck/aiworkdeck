// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 出字后停滞换家（dev-board#2233）：真通道 + 真 AgentStreamHandler。
 *
 * <p>2026-12-10 实况：deepseek-v4-flash 在 DeepInfra 上出了首字就整轮静默数分钟，看门狗 180 秒掐断报错。
 * 这里第一次请求回一个分片（供应商 DeepInfra）后挂住；测试直接调看门狗的判定，不真等 180 秒。
 */
class OpenRouterStallRequeueTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch firstChunkSent = new CountDownLatch(1);
    /** Appended to every later response before [DONE] (a final usage block, dev-board#2512). */
    private volatile String laterUsage = "";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    /** 第一次请求：一个分片后挂住；provider 为 null 时分片不带供应商字段。之后的请求正常出字。 */
    private void serve(String firstProvider, String firstContent) {
        try {
            serveDelta(firstProvider, "{\"role\":\"assistant\",\"content\":" + MAPPER.writeValueAsString(firstContent) + "}");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 同上，第一片的 delta 原样给出（思考增量、工具参数增量用）。 */
    private void serveDelta(String firstProvider, String firstDelta) {
        server.createContext("/api/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            if (bodies.size() == 1) {
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                try {
                    String provider = firstProvider == null ? "" : "\"provider\":\"" + firstProvider + "\",";
                    os.write(("data: {\"id\":\"g1\"," + provider + "\"object\":\"chat.completion.chunk\","
                            + "\"choices\":[{\"index\":0,\"delta\":" + firstDelta + "}]}\n\n").getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    firstChunkSent.countDown();
                    release.await(20, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // 客户端掐断后写失败是预期
                } finally {
                    try { os.close(); } catch (IOException ignored) { }
                }
                return;
            }
            byte[] ok = ("data: {\"id\":\"g2\",\"provider\":\"Cohere\",\"object\":\"chat.completion.chunk\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"已建好开庭事项。\"},"
                    + "\"finish_reason\":\"stop\"}]}\n\n" + laterUsage + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });
    }

    private record Setup(AgentStreamHandler handler, SseEmitterService sse,
                         AtomicReference<Response<AiMessage>> done, CountDownLatch settled) { }

    private Setup startRound(String apiKey, boolean firstRound) throws Exception {
        return startRound(apiKey, firstRound, 0);
    }

    /** 可注入时钟：真实看门狗每 5 秒跑一次，时钟往前拨就不必真等 45 秒。 */
    private final java.util.concurrent.atomic.AtomicLong clockOffsetNanos = new java.util.concurrent.atomic.AtomicLong();

    private Setup startRound(String apiKey, boolean firstRound, int preTextStallSeconds) throws Exception {
        SseEmitterService sse = mock(SseEmitterService.class);
        AgentStreamHandler h = new AgentStreamHandler(sse, "conv-stall", mock(TokenUsageService.class),
                "1", 1L, "deepseek/deepseek-v4-flash", 0L);
        AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        h.setOnComplete(r -> { done.set(r); settled.countDown(); });
        h.setOnError(e -> settled.countDown());
        h.setClockForTest(() -> System.nanoTime() + clockOffsetNanos.get());
        h.armInactivityWatchdog(3600, 3600);   // 停滞时限不插手；提前换家由 preTextStallSeconds 决定
        h.setStallRequeueAllowed(firstRound);
        h.setPreTextStallSeconds(preTextStallSeconds);
        // 不配供应商路由：v4-flash 不在思考型名单里，停滞换家也必须生效
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(apiKey,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1", "deepseek/deepseek-v4-flash",
                Duration.ofSeconds(30), 32, null, null);
        AgentOrchestrator.startGeneration(model, List.of(UserMessage.from("建一个开庭事项")), null, h);
        assertTrue(firstChunkSent.await(10, TimeUnit.SECONDS));
        long deadline = System.currentTimeMillis() + 5000;
        java.util.function.BooleanSupplier seen = () -> h.hasStreamedTokens() || h.hasStreamedReasoning();
        while (!seen.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(seen.getAsBoolean(), "首个分片应已读到");
        Thread.sleep(200);   // 同一分片里的工具参数增量也处理完
        return new Setup(h, sse, done, settled);
    }

    @Test
    @DisplayName("首字只是空白后停滞：带 ignore=[停滞那家] 重发一次，第二家正常收尾；同一轮不再换第二次")
    void blankFirstTokenThenStallRequeuesOnceIgnoringTheStalledProvider() throws Exception {
        serve("DeepInfra", "\n\n");
        Setup s = startRound("sk-test", true);

        assertTrue(s.handler().checkStallRequeue(181));
        assertTrue(s.settled().await(10, TimeUnit.SECONDS));
        assertEquals("已建好开庭事项。", s.done().get().content().text().strip());
        assertEquals(2, bodies.size());
        JsonNode retry = MAPPER.readTree(bodies.get(1));
        assertEquals("DeepInfra", retry.path("provider").path("ignore").path(0).asText());
        assertFalse(MAPPER.readTree(bodies.get(0)).has("provider"), "首发请求体与改动前一致");
        verify(s.sse()).send(eq("conv-stall"), eq("provider_retry"), any());
        assertFalse(s.handler().checkStallRequeue(400), "一轮只换一次");
        assertEquals(2, bodies.size());
    }

    @Test
    @DisplayName("停滞前已出过正文：不重发（重发会让用户看到两遍），照旧交给看门狗报错")
    void visibleTextBeforeStallIsNeverRequeued() throws Exception {
        serve("DeepInfra", "好的，");
        Setup s = startRound("sk-test", true);
        assertFalse(s.handler().checkStallRequeue(181));
        assertEquals(1, bodies.size());
        verify(s.sse(), never()).send(eq("conv-stall"), eq("provider_retry"), any());
    }

    @Test
    @DisplayName("不是回合的第一轮：不重发")
    void laterRoundsAreNeverRequeued() throws Exception {
        serve("DeepInfra", "\n");
        Setup s = startRound("sk-test", false);
        assertFalse(s.handler().checkStallRequeue(181));
        assertEquals(1, bodies.size());
    }

    @Test
    @DisplayName("平台账户 Key（awdai_）的网关不认 provider：不重发")
    void platformAccountKeyIsNeverRequeued() throws Exception {
        serve("DeepInfra", "\n");
        Setup s = startRound("awdai_test.sig", true);
        assertFalse(s.handler().checkStallRequeue(181));
        assertEquals(1, bodies.size());
    }

    @Test
    @DisplayName("上游没报供应商（非 OpenRouter 上游）：不知道该排除谁，不重发")
    void unknownProviderIsNeverRequeued() throws Exception {
        serve(null, "\n");
        Setup s = startRound("sk-test", true);
        assertFalse(s.handler().checkStallRequeue(181));
        assertEquals(1, bodies.size());
    }

    // ===== 窗口内提前换家（ai.stream.pre-text-stall-seconds） =====

    /** 把时钟拨到首片之后 {@code seconds} 秒，立即跑一次看门狗判定（不等真实的 5 秒轮询）。 */
    private void advanceAndTick(Setup s, int seconds) {
        clockOffsetNanos.set(TimeUnit.SECONDS.toNanos(seconds));
        s.handler().runWatchdogTickForTest();
    }

    @Test
    @DisplayName("窗口内（第一轮、只出过空白、无思考无工具增量）：不等 180 秒，到提前时限就换家，第二家正常收尾")
    void whitespaceOnlyStallRequeuesAtThePreTextLimit() throws Exception {
        serve("DeepInfra", "\n\n");
        Setup s = startRound("sk-test", true, 45);
        advanceAndTick(s, 46);
        assertTrue(s.settled().await(10, TimeUnit.SECONDS), "提前时限一过就应换家并收尾");
        assertEquals("已建好开庭事项。", s.done().get().content().text().strip());
        assertEquals(2, bodies.size());
        assertEquals("DeepInfra", MAPPER.readTree(bodies.get(1)).path("provider").path("ignore").path(0).asText());
        verify(s.sse()).send(eq("conv-stall"), eq("provider_retry"), any());
    }

    @Test
    @DisplayName("没到提前时限：不换家、不报错")
    void belowThePreTextLimitNothingHappens() throws Exception {
        serve("DeepInfra", "\n\n");
        Setup s = startRound("sk-test", true, 45);
        advanceAndTick(s, 40);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("配置为 0：关，窗口内静默再久也只按停滞时限")
    void zeroTurnsItOff() throws Exception {
        serve("DeepInfra", "\n\n");
        Setup s = startRound("sk-test", true, 0);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("思考型模型长时间静默思考：不在窗口内，不提前换家也不报错（照旧按 180 秒停滞时限）")
    void longSilentReasoningIsNotCut() throws Exception {
        serveDelta("DeepInfra", "{\"role\":\"assistant\",\"content\":\"\",\"reasoning\":\"先看一下开庭时间…\"}");
        Setup s = startRound("sk-test", true, 45);
        assertTrue(s.handler().hasStreamedReasoning(), "思考分片应已读到");
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size(), "静默思考不是停滞信号");
        assertEquals(1, s.settled().getCount(), "这一轮还在等");
    }

    @Test
    @DisplayName("空白正文之后又出了思考：同样不在窗口内")
    void whitespaceThenReasoningIsNotCut() throws Exception {
        serveDelta("DeepInfra", "{\"role\":\"assistant\",\"content\":\"\\n\\n\",\"reasoning\":\"想一想…\"}");
        Setup s = startRound("sk-test", true, 45);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("生成长工具参数中途静默：不在窗口内，不提前换家")
    void silentToolArgumentsAreNotCut() throws Exception {
        serveDelta("DeepInfra", "{\"role\":\"assistant\",\"content\":\"\\n\",\"tool_calls\":[{\"index\":0,\"id\":\"c1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"task_create\",\"arguments\":\"{\\\"title\\\":\"}}]}");
        Setup s = startRound("sk-test", true, 45);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size(), "工具参数在生成中");
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("已出过可见正文：不在窗口内")
    void visibleTextStaysOutsideTheWindow() throws Exception {
        serve("DeepInfra", "好的，");
        Setup s = startRound("sk-test", true, 45);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("不是回合第一轮：不在窗口内")
    void laterRoundStaysOutsideTheWindow() throws Exception {
        serve("DeepInfra", "\n");
        Setup s = startRound("sk-test", false, 45);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("窗口内但通道给不出换家动作（awdai_）：提前时限从不报错，照旧等停滞时限")
    void noRequeueActionMeansNoEarlyError() throws Exception {
        serve("DeepInfra", "\n");
        Setup s = startRound("awdai_test.sig", true, 45);
        advanceAndTick(s, 170);
        assertEquals(1, bodies.size());
        assertEquals(1, s.settled().getCount());
    }

    @Test
    @DisplayName("复审 12 R12-2: after a stall requeue the second provider's usage.cost is not recorded (it leaves out the first, also billed, attempt)")
    void aStallRequeueRecordsNoProviderCost() throws Exception {
        laterUsage = "data: {\"id\":\"g2\",\"choices\":[],\"usage\":{\"prompt_tokens\":900,\"completion_tokens\":40,\"cost\":0.0021}}\n\n";
        serve("DeepInfra", "\n\n");
        TokenUsageService usage = mock(TokenUsageService.class);
        SseEmitterService sse = mock(SseEmitterService.class);
        AgentStreamHandler h = new AgentStreamHandler(sse, "conv-stall", usage, "1", 1L, "deepseek/deepseek-v4-flash", 0L);
        CountDownLatch settled = new CountDownLatch(1);
        h.setOnComplete(r -> settled.countDown());
        h.setOnError(e -> settled.countDown());
        h.armInactivityWatchdog(3600, 3600);
        h.setStallRequeueAllowed(true);
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1", "deepseek/deepseek-v4-flash",
                Duration.ofSeconds(30), 32, null, null);
        model.providerCostChannel = true;   // the test server is on 127.0.0.1
        AgentOrchestrator.startGeneration(model, List.of(UserMessage.from("建一个开庭事项")), null, h);
        assertTrue(firstChunkSent.await(10, TimeUnit.SECONDS));
        long deadline = System.currentTimeMillis() + 5000;
        while (!h.hasStreamedTokens() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        Thread.sleep(200);

        assertTrue(h.checkStallRequeue(181));
        assertTrue(settled.await(10, TimeUnit.SECONDS));
        assertEquals(2, bodies.size());
        verify(usage).recordUsage(eq(1L), eq(1L), eq("deepseek/deepseek-v4-flash"), any(), eq("conv-stall"),
                any(), any(), org.mockito.ArgumentMatchers.<java.math.BigDecimal>isNull());
    }

    @Test
    @DisplayName("复审 17 F17-1: a requeue asks the spend guard again; refused, no second request is sent")
    void aRequeueRefusedByTheSpendGuardSendsNothing() throws Exception {
        serve("DeepInfra", "\n\n");
        SseEmitterService sse = mock(SseEmitterService.class);
        AgentStreamHandler h = new AgentStreamHandler(sse, "conv-stall", mock(TokenUsageService.class), "1", 1L, "deepseek/deepseek-v4-flash", 0L);
        h.setOnComplete(r -> { });
        h.setOnError(e -> { });
        h.armInactivityWatchdog(3600, 3600);
        h.setStallRequeueAllowed(true);
        h.setResendCheck(() -> false);
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel("sk-test",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1", "deepseek/deepseek-v4-flash",
                Duration.ofSeconds(30), 32, null, null);
        AgentOrchestrator.startGeneration(model, List.of(UserMessage.from("建一个开庭事项")), null, h);
        assertTrue(firstChunkSent.await(10, TimeUnit.SECONDS));
        long deadline = System.currentTimeMillis() + 5000;
        while (!h.hasStreamedTokens() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        Thread.sleep(200);
        assertFalse(h.checkStallRequeue(181));
        assertEquals(1, bodies.size());
    }
}
