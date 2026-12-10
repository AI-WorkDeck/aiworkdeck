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
        server.createContext("/api/v1/chat/completions", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            if (bodies.size() == 1) {
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                try {
                    String provider = firstProvider == null ? "" : "\"provider\":\"" + firstProvider + "\",";
                    os.write(("data: {\"id\":\"g1\"," + provider + "\"object\":\"chat.completion.chunk\","
                            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":"
                            + MAPPER.writeValueAsString(firstContent) + "}}]}\n\n").getBytes(StandardCharsets.UTF_8));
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
                    + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });
    }

    private record Setup(AgentStreamHandler handler, SseEmitterService sse,
                         AtomicReference<Response<AiMessage>> done, CountDownLatch settled) { }

    private Setup startRound(String apiKey, boolean firstRound) throws Exception {
        SseEmitterService sse = mock(SseEmitterService.class);
        AgentStreamHandler h = new AgentStreamHandler(sse, "conv-stall", mock(TokenUsageService.class),
                "1", 1L, "deepseek/deepseek-v4-flash", 0L);
        AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
        CountDownLatch settled = new CountDownLatch(1);
        h.setOnComplete(r -> { done.set(r); settled.countDown(); });
        h.setOnError(e -> settled.countDown());
        h.armInactivityWatchdog(3600, 3600);   // 真实轮询不插手，判定由测试直接调
        h.setStallRequeueAllowed(firstRound);
        // 不配供应商路由：v4-flash 不在思考型名单里，停滞换家也必须生效
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(apiKey,
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1", "deepseek/deepseek-v4-flash",
                Duration.ofSeconds(30), 32, null, null);
        AgentOrchestrator.startGeneration(model, List.of(UserMessage.from("建一个开庭事项")), null, h);
        assertTrue(firstChunkSent.await(10, TimeUnit.SECONDS));
        long deadline = System.currentTimeMillis() + 5000;
        while (!h.hasStreamedTokens() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(h.hasStreamedTokens(), "首个分片应已读到");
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
}
