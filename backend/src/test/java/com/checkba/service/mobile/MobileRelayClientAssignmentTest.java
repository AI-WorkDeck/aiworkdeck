// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageServiceFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 桌面端手机交办实时中转客户端与内存登记簿护栏（dev-board#2509 Slice 3 / Item 419）：
 * 1. 默认开启（mobile.relay.assignments-enabled=true），不经测试开关覆盖即可拉取并回传结果；
 * 2. 显式设 false（opt-out）时零出站请求；
 * 3. 内存登记簿严格执行单用户上限（4）、全局上限（2048）、30 秒 TTL 清扫及超时/取消立即摘除（0 秒残留）。
 */
class MobileRelayClientAssignmentTest {

    private HttpServer server;
    private MobileRelayClientService service;
    private DesktopAssignmentRelayHandler handler;
    private final AtomicInteger relayGetCount = new AtomicInteger();
    private final List<String> postedResults = new CopyOnWriteArrayList<>();
    private final List<String> relayQueries = new CopyOnWriteArrayList<>();
    private final List<String> resultQueries = new CopyOnWriteArrayList<>();

    private volatile String relayAnswer = "{\"code\":0,\"requests\":[{\"id\":\"req-1111\",\"action\":\"LIST\",\"params\":{\"status\":\"pending\"}}]}";

    @TempDir Path stateDir;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/api/auth/awdk-login", ex ->
                respond(ex, 200, "{\"code\":0,\"data\":{\"token\":\"awdt_test_1\",\"userId\":3}}"));
        server.createContext("/api/mobile/assignments/relay/requests", ex -> {
            relayGetCount.incrementAndGet();
            relayQueries.add(ex.getRequestURI().getQuery());
            respond(ex, 200, relayAnswer);
        });
        server.createContext("/api/mobile/assignments/relay/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            postedResults.add(ex.getRequestURI().getPath() + "|" + body);
            resultQueries.add(String.valueOf(ex.getRequestURI().getQuery()));
            respond(ex, 200, "{\"code\":0}");
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        AccountService accountService = mock(AccountService.class);
        when(accountService.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", accountService.currentKeyOrNull(),
                accountService.accountFingerprintOrNull(), accountService.connectionVersion()));
        when(accountService.isCurrentConnection(any())).thenAnswer(i -> {
            AccountService.ConnectionSnapshot snapshot = i.getArgument(0);
            return java.util.Objects.equals(snapshot.key(), accountService.currentKeyOrNull())
                    && java.util.Objects.equals(snapshot.fingerprint(), accountService.accountFingerprintOrNull());
        });
        when(accountService.currentKeyOrNull()).thenReturn("awdk_test");
        when(accountService.accountFingerprintOrNull()).thenReturn("fp_test");

        handler = mock(DesktopAssignmentRelayHandler.class);
        when(handler.handle(any(), any())).thenReturn(Map.of(
                "ok", true,
                "data", Map.of("pendingCount", 1, "entries", List.of())));

        service = new MobileRelayClientService(
                true, true, baseUrl, "https://www.aiworkdeck.com", stateDir.toString(),
                accountService,
                mock(LocalIdentityService.class),
                mock(ProjectRepository.class),
                mock(ProjectFileService.class),
                mock(StorageServiceFactory.class),
                mock(com.checkba.service.ProjectAiMessageService.class),
                mock(DesktopRefHandler.class));
    }

    @AfterEach
    void tearDown() {
        if (service != null) service.shutdown();
        if (server != null) server.stop(0);
    }

    @Test
    void enabledByDefaultPollsHandlesAndPostsResultBack() {
        // SF-5：仅注入 handler，绝不覆盖 assignmentRelayEnabled，真正验证未配置默认值为 true
        service.setDesktopAssignmentRelayHandlerForTest(handler);
        service.pollAssignmentRelayRequests();
        assertEquals(1, relayGetCount.get());
        verify(handler, times(1)).handle(argThat(m -> "LIST".equals(m.get("action")) && "req-1111".equals(m.get("id"))), any());
        assertEquals(1, postedResults.size());
        assertTrue(postedResults.get(0).startsWith("/api/mobile/assignments/relay/req-1111/result|"));
        assertTrue(postedResults.get(0).contains("\"ok\":true"));
        assertTrue(relayQueries.get(0).startsWith(resultQueries.get(0) + "&"), "answers as the device it polled as: " + resultQueries);
        assertTrue(resultQueries.get(0).matches("deviceId=.+"));
    }

    /** dev-board#2588：取件时报本机处不处理助理动作，云端据此决定发不发过来。 */
    @Test
    void pollSaysWhetherAssistantActionsAreHandledHere() {
        service.setDesktopAssignmentRelayHandlerForTest(handler);
        when(handler.assistantsEnabled()).thenReturn(true, false);
        service.pollAssignmentRelayRequests();
        service.pollAssignmentRelayRequests();
        assertTrue(relayQueries.get(0).endsWith("&assistants=on"), relayQueries.toString());
        assertTrue(relayQueries.get(1).endsWith("&assistants=off"), relayQueries.toString());
    }

    /** dev-board#1918：远程访问也报 on / off；这个版本没开放时不带，云端回「请更新」。 */
    @Test
    void pollSaysWhetherRemoteAccessIsOnHere() {
        service.setDesktopAssignmentRelayHandlerForTest(handler);
        when(handler.workbenchCapability()).thenReturn("on", "off", null);
        for (int i = 0; i < 3; i++) service.pollAssignmentRelayRequests();
        assertTrue(relayQueries.get(0).contains("&workbench=on&"), relayQueries.toString());
        assertTrue(relayQueries.get(1).contains("&workbench=off&"), relayQueries.toString());
        assertFalse(relayQueries.get(2).contains("workbench"), relayQueries.toString());
    }

    /** dev-board#1918：正文里可能是对话内容。解析失败、处理失败时日志只写类型，不写异常本身（异常文字里带着正文片段）。 */
    @Test
    void failuresAreLoggedWithoutTheRequestsContent() {
        service.setDesktopAssignmentRelayHandlerForTest(handler);
        Logger log = (Logger) LoggerFactory.getLogger(MobileRelayClientService.class);
        ListAppender<ILoggingEvent> seen = new ListAppender<>();
        seen.start();
        log.addAppender(seen);
        try {
            when(handler.handle(any())).thenThrow(new IllegalStateException("canary-content"));
            service.pollAssignmentRelayRequests();
            int afterHandler = seen.list.size();
            assertTrue(afterHandler > 0, "the failure is logged");
            relayAnswer = "{\"code\":0,\"requests\":[{\"id\":\"req-2\",\"params\":{\"body\":canary-content}}]}";
            service.pollAssignmentRelayRequests();
            assertTrue(seen.list.size() > afterHandler, "the unreadable answer is logged");
        } finally {
            log.detachAppender(seen);
        }
        for (ILoggingEvent e : seen.list) {
            assertFalse(e.getFormattedMessage().contains("canary"), e.getFormattedMessage());
            assertNull(e.getThrowableProxy(), e.getFormattedMessage());
        }
    }

    @Test
    void explicitOptOutMakesZeroOutboundRelayRequests() {
        service.configureAssignmentRelayForTest(false, handler);
        service.pollAssignmentRelayRequests();
        assertEquals(0, relayGetCount.get(), "explicit opt-out (false) must issue zero outbound assignment relay requests");
        assertTrue(postedResults.isEmpty());
        verify(handler, never()).handle(any(), any());
    }

    @Test
    void relayStoreEnforcesThirtySecondEphemeralTtlAndRemovesOnSweep() throws Exception {
        assertEquals(30_000L, MobileAssignmentRelayStore.TTL_MS);
        long[] now = { 1_000_000L };
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore(() -> now[0]);
        MobileAssignmentRelayStore.Pending p = store.submit(3L, "dev-1", "LIST", Map.of("status", "pending"));
        assertEquals(1, store.activeCount());

        // Still live at 29.9 s
        now[0] += 29_900L;
        store.sweep();
        assertEquals(1, store.activeCount());
        assertFalse(p.future().isDone());

        // Expired past 30 s -> swept out of memory and completed with timeout
        now[0] += 200L;
        store.sweep();
        assertEquals(0, store.activeCount());
        assertEquals(0, store.activeCountForUser(3L));
        assertTrue(p.future().isDone());
        Map<String, Object> reply = p.future().get();
        assertEquals(Boolean.FALSE, reply.get("ok"));
        assertEquals(Boolean.TRUE, reply.get("timeout"));
    }

    @Test
    void relayStoreEnforcesPerUserAndGlobalCapsWithEagerSweep() {
        assertEquals(4, MobileAssignmentRelayStore.MAX_PENDING_PER_USER);
        assertEquals(2048, MobileAssignmentRelayStore.MAX_PENDING_GLOBAL);

        long[] now = { 1_000_000L };
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore(() -> now[0]);
        for (int i = 0; i < MobileAssignmentRelayStore.MAX_PENDING_PER_USER; i++) {
            store.submit(3L, "dev-1", "LIST", Map.of("status", "pending"));
        }
        assertEquals(4, store.activeCountForUser(3L));
        // 第 5 条被单用户硬上限拒绝，手机按可重试处理
        assertEquals("RELAY_BUSY", assertThrows(MobileAssistantRelayException.class,
                () -> store.submit(3L, "dev-1", "LIST", Map.of("status", "pending"))).getKind());
        // 另一用户不受影响，可正常登记并只拿到自己的设备请求
        store.submit(4L, "dev-2", "LIST", Map.of("status", "pending"));
        assertEquals(1, store.take(4L, "dev-2").size());

        // 超过 30 秒 TTL 后再次 submit 触发积极清扫，立即释放空间并登记成功
        now[0] += MobileAssignmentRelayStore.TTL_MS + 1;
        store.submit(3L, "dev-1", "LIST", Map.of("status", "pending"));
        assertEquals(1, store.activeCountForUser(3L));
        assertEquals(1, store.activeCount());

        // 全局上限（用小上限构造验证跨用户溢出拒绝）
        MobileAssignmentRelayStore capped = new MobileAssignmentRelayStore(() -> now[0], 4, 5);
        for (int i = 0; i < 4; i++) capped.submit(10L, "d1", "LIST", Map.of());
        capped.submit(11L, "d2", "LIST", Map.of());
        assertEquals(5, capped.activeCount());
        assertEquals("RELAY_BUSY", assertThrows(MobileAssistantRelayException.class,
                () -> capped.submit(12L, "d3", "LIST", Map.of())).getKind());
    }

    /** 四个断线的请求还占着名额时，也停得下正在花钱的回答；「停止」自己另有同样大小的名额。 */
    @Test
    void stoppingDoesNotWaitForAFreePlace() {
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore();
        for (int i = 0; i < 4; i++) store.submit(3L, "dev-1", "CHAT_HISTORY", Map.of());
        for (int i = 0; i < 4; i++) store.submit(3L, "dev-1", "CHAT_STOP", Map.of("conversationId", "c1"));
        for (String action : List.of("CHAT_STOP", "CHAT_HISTORY")) {
            assertEquals("RELAY_BUSY", assertThrows(MobileAssistantRelayException.class,
                    () -> store.submit(3L, "dev-1", action, Map.of())).getKind(), action);
        }
        MobileAssignmentRelayStore stopsFirst = new MobileAssignmentRelayStore();
        for (int i = 0; i < 4; i++) stopsFirst.submit(3L, "dev-1", "CHAT_STOP", Map.of());
        assertDoesNotThrow(() -> stopsFirst.submit(3L, "dev-1", "CHAT_HISTORY", Map.of()));
    }

    @Test
    void relayStoreCancelRemovesImmediatelyAndPreventsLateTakeOrComplete() {
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore();
        MobileAssignmentRelayStore.Pending p = store.submit(3L, "dev-1", "DECIDE", Map.of("runId", 101L, "decision", "ACCEPTED"));
        assertEquals(1, store.activeCount());
        assertTrue(store.cancel(p.id()));
        assertFalse(store.cancel(p.id())); // 幂等
        assertEquals(0, store.activeCount());
        assertEquals(0, store.activeCountForUser(3L));
        assertTrue(p.future().isDone());
        // 桌面端不能再取到已被取消的 DECIDE 请求，迟到回传亦视为 STALE
        assertTrue(store.take(3L, "dev-1").isEmpty());
        assertEquals(MobileAssignmentRelayStore.Outcome.STALE, store.complete(3L, p.id(), Map.of("ok", true)));
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** dev-board#2588：派给哪台就只收哪台的结果；不带设备的旧桌面只处理得了收件箱动作。 */
    @Test
    void onlyTheDeviceTheRequestWentToMayAnswerIt() {
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore();
        MobileAssignmentRelayStore.Pending chat = store.submit(3L, "dev-1", "CHAT_SEND", Map.of());
        for (String device : new String[]{"dev-2", null, ""}) {
            assertEquals(MobileAssignmentRelayStore.Outcome.FORBIDDEN, store.complete(3L, device, chat.id(), Map.of("ok", true)));
        }
        assertFalse(chat.future().isDone());
        assertEquals(MobileAssignmentRelayStore.Outcome.OK, store.complete(3L, "dev-1", chat.id(), Map.of("ok", true)));
        MobileAssignmentRelayStore.Pending list = store.submit(3L, "dev-1", "LIST", Map.of());
        assertEquals(MobileAssignmentRelayStore.Outcome.FORBIDDEN, store.complete(3L, "dev-2", list.id(), Map.of("ok", true)));
        assertEquals(MobileAssignmentRelayStore.Outcome.OK, store.complete(3L, list.id(), Map.of("ok", true)));
    }
}
