// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageServiceFactory;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http2.Http2Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 无声断线（dev-board#1918）：睡眠、换网络、拔网线之后，门铃流两头都收不到「断了」，读流会一直等下去。
 *
 * <p>HTTP/2 必须一起测：线上 nginx 开着 HTTP/2，门铃与取件共用一条连接。只关掉门铃这一条流再重连，
 * 会又落回那条已经死掉的连接上。
 */
class MobileRelayClientSilentLineTest {

    private static final long SILENT = MobileRelayClientService.DOORBELL_SILENT_MS;
    private static final long MIN_BACKOFF = MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS;

    @TempDir Path dir;

    private Tomcat tomcat;
    private FaultyTcpProxy proxy;
    private MobileRelayClientService service;
    private final List<String> streamProtocols = new CopyOnWriteArrayList<>();
    private final AtomicInteger inboxCalls = new AtomicInteger();
    private volatile boolean stopping;
    private volatile boolean refuseStream;

    @BeforeEach
    void shortTimes() {
        MobileRelayClientService.DOORBELL_SILENT_MS = 1_500;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = 100;
    }

    @AfterEach
    void tearDown() throws Exception {
        stopping = true;
        if (service != null) service.shutdown();
        if (proxy != null) proxy.close();
        if (tomcat != null) {
            tomcat.stop();
            tomcat.destroy();
        }
        MobileRelayClientService.DOORBELL_SILENT_MS = SILENT;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = MIN_BACKOFF;
    }

    @Test
    @DisplayName("期限留得住 90 秒内重新在线，又不会误伤 15 秒一次的 ping")
    void theDefaultLimitFitsThePingAndThePromise() {
        assertEquals(75_000, SILENT);
        assertTrue(SILENT + SILENT / MobileRelayClientService.DOORBELL_SILENT_CHECKS + MIN_BACKOFF * 2 < 90_000);
    }

    @ParameterizedTest(name = "HTTP/2={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("线无声断了：到期自己重连，取件也不再走那条死连接")
    void reconnectsAfterTheLineDiesSilently(boolean http2) throws Exception {
        start(http2);
        service.startDoorbell();
        awaitTrue(() -> streamProtocols.size() == 1, 8_000, "应当先建起门铃流");
        // 防空断言：好好的连接（有 ping）活过期限也不许被断开
        Thread.sleep(2_500);
        assertEquals(1, streamProtocols.size(), "有 ping 的连接不许被当成断线");

        proxy.freezeOpenConnections();

        awaitTrue(() -> streamProtocols.size() >= 2, 8_000, "没有动静的连接应当被断开重连");
        if (http2) assertEquals("HTTP/2.0", streamProtocols.get(1), "这一轮应当真的跑在 HTTP/2 上");
        int before = inboxCalls.get();
        Thread poll = new Thread(service::pollInbox);
        poll.setDaemon(true);
        poll.start();
        awaitTrue(() -> inboxCalls.get() > before, 5_000, "取件也必须走新连接");
    }

    @Test
    @DisplayName("连响应头都等不到，同样到期重连")
    void reconnectsWhenTheResponseNeverStarts() throws Exception {
        start(false);
        service.pollInbox(); // 先换好令牌，让冻住的只有门铃那一条
        proxy.freezeOpenConnections();
        proxy.freezeNewConnections = true;
        service.startDoorbell();
        Thread.sleep(1_000); // 门铃的请求发进了冻住的线
        assertEquals(0, streamProtocols.size());
        proxy.freezeNewConnections = false;
        awaitTrue(() -> streamProtocols.size() >= 1, 8_000, "等不到响应头也要重连");
    }

    @ParameterizedTest(name = "HTTP/2={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("系统唤醒：不等期限，立即在新连接上重连")
    void reconnectsAtOnceAfterWake(boolean http2) throws Exception {
        MobileRelayClientService.DOORBELL_SILENT_MS = 600_000;
        start(http2);
        service.startDoorbell();
        awaitTrue(() -> streamProtocols.size() == 1, 8_000, "应当先建起门铃流");
        proxy.freezeOpenConnections();

        service.reconnectAfterWake();

        awaitTrue(() -> streamProtocols.size() == 2, 3_000, "唤醒后应当立即重连");
    }

    @Test
    @DisplayName("系统唤醒：正在退避等待的，也立即重连，不等满退避")
    void wakeCutsTheBackoffShort() throws Exception {
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = 60_000;
        start(false);
        refuseStream = true;
        service.startDoorbell();
        awaitTrue(() -> streamProtocols.size() == 1, 8_000, "第一次应当已经被拒");
        Thread.sleep(500);
        assertEquals(1, streamProtocols.size(), "此刻应当在 60 秒退避里");
        refuseStream = false;

        service.reconnectAfterWake();

        awaitTrue(() -> streamProtocols.size() == 2, 3_000, "唤醒应当打断退避");
    }

    // ==================== 云端桩 ====================

    private void start(boolean http2) throws Exception {
        tomcat = new Tomcat();
        tomcat.setBaseDir(dir.resolve("tomcat").toString());
        Connector connector = new Connector();
        connector.setPort(0);
        connector.setProperty("address", "127.0.0.1");
        if (http2) connector.addUpgradeProtocol(new Http2Protocol());
        tomcat.setConnector(connector);
        var context = tomcat.addContext("", null);
        Tomcat.addServlet(context, "cloud", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                cloud(req, resp);
            }
        });
        context.addServletMappingDecoded("/*", "cloud");
        tomcat.start();
        proxy = new FaultyTcpProxy(connector.getLocalPort());

        AccountService accounts = mock(AccountService.class);
        when(accounts.currentKeyOrNull()).thenReturn("awdk_test_only");
        when(accounts.accountFingerprintOrNull()).thenReturn("fp-1");
        when(accounts.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_test_only", "fp-1", accounts.connectionVersion()));
        when(accounts.isCurrentConnection(any())).thenAnswer(i ->
                Objects.equals(((AccountService.ConnectionSnapshot) i.getArgument(0)).fingerprint(), "fp-1"));
        service = new MobileRelayClientService(true, true, "http://127.0.0.1:" + proxy.port(),
                "https://www.aiworkdeck.com", dir.resolve("state").toString(), accounts,
                mock(LocalIdentityService.class), mock(ProjectRepository.class), mock(ProjectFileService.class),
                mock(StorageServiceFactory.class), mock(com.checkba.service.ProjectAiMessageService.class),
                mock(DesktopRefHandler.class));
    }

    private void cloud(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String path = req.getRequestURI();
        if (path.equals("/api/mobile/desktop/stream")) {
            streamProtocols.add(req.getProtocol());
            if (refuseStream) {
                resp.setStatus(503);
                return;
            }
            resp.setContentType("text/event-stream");
            write(resp, "event:ready\ndata:{}\n\n");
            while (!stopping) {
                write(resp, "event:ping\ndata:{\"ts\":1}\n\n");
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
            return;
        }
        if (path.equals("/api/mobile/inbox")) inboxCalls.incrementAndGet();
        resp.setContentType("application/json");
        write(resp, path.equals("/api/auth/awdk-login") ? "{\"code\":0,\"data\":{\"token\":\"awdt_test\",\"userId\":3}}"
                : path.equals("/api/mobile/inbox") ? "[]" : "{\"code\":0}");
    }

    private static void write(HttpServletResponse resp, String text) throws IOException {
        resp.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        resp.flushBuffer();
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, long ms, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + ms;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(condition.getAsBoolean(), message);
    }
}
