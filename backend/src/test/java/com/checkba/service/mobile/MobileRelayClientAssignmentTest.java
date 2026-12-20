// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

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
 * 桌面端手机交办实时中转客户端护栏（dev-board#2509 Slice 3）：
 * 1. 默认关闭（mobile.relay.assignments-enabled=false）时零出站请求，守住隐私声明边界；
 * 2. 显式开启后可拉取中转请求、交给 DesktopAssignmentRelayHandler 执行并回传结果。
 */
class MobileRelayClientAssignmentTest {

    private HttpServer server;
    private MobileRelayClientService service;
    private DesktopAssignmentRelayHandler handler;
    private final AtomicInteger relayGetCount = new AtomicInteger();
    private final List<String> postedResults = new CopyOnWriteArrayList<>();

    @TempDir Path stateDir;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/api/auth/awdk-login", ex ->
                respond(ex, 200, "{\"code\":0,\"data\":{\"token\":\"awdt_test_1\",\"userId\":3}}"));
        server.createContext("/api/mobile/assignments/relay/requests", ex -> {
            relayGetCount.incrementAndGet();
            respond(ex, 200, "{\"code\":0,\"requests\":[{\"id\":\"req-1111\",\"action\":\"LIST\",\"params\":{\"status\":\"pending\"}}]}");
        });
        server.createContext("/api/mobile/assignments/relay/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            postedResults.add(ex.getRequestURI().getPath() + "|" + body);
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
        when(handler.handle(any())).thenReturn(Map.of(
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
        // Item 419: mobile.relay.assignments-enabled defaults to true on desktop
        service.configureAssignmentRelayForTest(true, handler);
        service.pollAssignmentRelayRequests();
        assertEquals(1, relayGetCount.get());
        verify(handler, times(1)).handle(argThat(m -> "LIST".equals(m.get("action")) && "req-1111".equals(m.get("id"))));
        assertEquals(1, postedResults.size());
        assertTrue(postedResults.get(0).startsWith("/api/mobile/assignments/relay/req-1111/result|"));
        assertTrue(postedResults.get(0).contains("\"ok\":true"));
    }

    @Test
    void explicitOptOutMakesZeroOutboundRelayRequests() {
        service.configureAssignmentRelayForTest(false, handler);
        service.pollAssignmentRelayRequests();
        assertEquals(0, relayGetCount.get(), "explicit opt-out (false) must issue zero outbound assignment relay requests");
        assertTrue(postedResults.isEmpty());
        verify(handler, never()).handle(any());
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
        assertTrue(p.future().isDone());
        Map<String, Object> reply = p.future().get();
        assertEquals(Boolean.FALSE, reply.get("ok"));
        assertEquals(Boolean.TRUE, reply.get("timeout"));
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
