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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 门铃流被代理攒住或定时切断时，电脑改为隔几秒主动取件，恢复后停下（dev-board#1918）。
 * 时间按比例缩短：ping 50 毫秒、安静 300 毫秒算不通、每 100 毫秒取一次。
 */
class MobileRelayClientPollingTest {

    private static final long QUIET = MobileRelayClientService.DOORBELL_QUIET_MS;
    private static final long POLL = MobileRelayClientService.POLL_MS;
    private static final long POLL_MAX = MobileRelayClientService.POLL_MAX_MS;
    private static final long SILENT = MobileRelayClientService.DOORBELL_SILENT_MS;
    private static final long MIN_BACKOFF = MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS;
    private static final long STABLE = MobileRelayClientService.DOORBELL_STABLE_MS;

    @TempDir Path dir;

    private HttpServer server;
    private ExecutorService threads;
    private FaultyTcpProxy proxy;
    private MobileRelayClientService service;
    private final List<String> streams = new CopyOnWriteArrayList<>();
    private final List<String> relayTakes = new CopyOnWriteArrayList<>();
    private final List<String> refTakes = new CopyOnWriteArrayList<>();
    private final Queue<String> waiting = new ConcurrentLinkedQueue<>();
    private final List<String> answered = new CopyOnWriteArrayList<>();
    private volatile boolean stopping;
    private volatile boolean superseded;
    private volatile int relayStatus = 200;

    @BeforeEach
    void start() throws Exception {
        MobileRelayClientService.DOORBELL_QUIET_MS = 300;
        MobileRelayClientService.POLL_MS = 100;
        MobileRelayClientService.POLL_MAX_MS = 60_000;
        MobileRelayClientService.DOORBELL_SILENT_MS = 600_000;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = 50;
        MobileRelayClientService.DOORBELL_STABLE_MS = 100;

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        threads = Executors.newCachedThreadPool();
        server.setExecutor(threads);
        server.createContext("/", this::cloud);
        server.start();
        proxy = new FaultyTcpProxy(server.getAddress().getPort());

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
        DesktopAssignmentRelayHandler handler = mock(DesktopAssignmentRelayHandler.class);
        when(handler.handle(any(), any())).thenReturn(Map.of("ok", true, "data", Map.of()));
        service.setDesktopAssignmentRelayHandlerForTest(handler);
    }

    @AfterEach
    void tearDown() throws Exception {
        stopping = true;
        service.shutdown();
        proxy.close();
        server.stop(0);
        threads.shutdownNow();
        MobileRelayClientService.DOORBELL_QUIET_MS = QUIET;
        MobileRelayClientService.POLL_MS = POLL;
        MobileRelayClientService.POLL_MAX_MS = POLL_MAX;
        MobileRelayClientService.DOORBELL_SILENT_MS = SILENT;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = MIN_BACKOFF;
        MobileRelayClientService.DOORBELL_STABLE_MS = STABLE;
    }

    @Test
    @DisplayName("赶得上手机那 30 秒，每台电脑每分钟 15 次")
    void theDefaultsFitTheWaitAndTheBudget() {
        assertTrue(QUIET > 15_000, "正常的 ping 间隔里不许误判");
        assertTrue(QUIET + POLL < MobileAssignmentRelayStore.TTL_MS);
        assertEquals(15, 60_000 / POLL + 60_000 / (POLL * MobileRelayClientService.POLL_REF_EVERY));
        assertTrue(POLL * 2 < DesktopStreamService.POLLED_ONLINE_MS, "漏一次也还算在线");
    }

    @Test
    @DisplayName("代理攒住通知：请求照样很快取到；代理放行后不再主动取")
    void collectsByItselfWhileAProxyHoldsTheStream() throws Exception {
        proxy.holdDoorbell = true;
        service.startDoorbell();
        awaitTrue(() -> streams.size() == 1, "门铃请求到了云端，回来的数据被攒着");
        for (int i = 0; i < 3; i++) {
            String id = "held-" + i;
            waiting.add(id);
            awaitTrue(() -> answered.contains(id), "没有门铃也要取到 " + id);
        }
        assertTrue(relayTakes.stream().allMatch(q -> q.contains("polling=1")), "云端靠这个标记把它算在线");
        awaitTrue(() -> relayTakes.size() >= 12, "一直在取");
        assertTrue(refTakes.size() * 3 <= relayTakes.size(), "参考请求取得少：" + refTakes.size() + "/" + relayTakes.size());

        proxy.holdDoorbell = false;
        Thread.sleep(500);
        int before = relayTakes.size() + refTakes.size();
        Thread.sleep(1_000);
        assertEquals(before, relayTakes.size() + refTakes.size(), "恢复后回到门铃");
    }

    @Test
    @DisplayName("连得好好的不主动取，只在刚连上时补取一次")
    void doesNotCollectByItselfWhileTheStreamIsFine() throws Exception {
        MobileRelayClientService.POLL_MS = 1_000; // 建连期间不算
        waiting.add("asked-while-connecting");
        service.startDoorbell();
        awaitTrue(() -> answered.contains("asked-while-connecting"), "没连上那会儿来的请求，连上就取");
        Thread.sleep(2_500);
        assertEquals(1, relayTakes.size());
        assertEquals(1, refTakes.size());
        assertTrue(!relayTakes.get(0).contains("polling"), "门铃通着，不用标记");
    }

    @Test
    @DisplayName("代理定时切断：每次断开立刻去取一次，请求不漏")
    void collectsAtOnceWheneverTheStreamIsCut() throws Exception {
        MobileRelayClientService.POLL_MS = 60_000; // 只看断开那一下
        proxy.cutDoorbellAfterMs = 400;
        service.startDoorbell();
        for (int i = 0; i < 4; i++) {
            String id = "cut-" + i;
            int cuts = streams.size();
            awaitTrue(() -> streams.size() > cuts, "切断后重连");
            waiting.add(id);
            awaitTrue(() -> answered.contains(id), "切断前后的请求不能漏 " + id);
        }
        assertTrue(relayTakes.stream().anyMatch(q -> q.contains("polling=1")), "断开的空档里也要算在线");
    }

    @Test
    @DisplayName("代理定时切断：活够稳定期的连接被硬切断不算故障，每次都马上重连，间隔不越拉越长")
    void reconnectsPromptlyHoweverOftenTheStreamIsCut() throws Exception {
        MobileRelayClientService.POLL_MS = 60_000;
        proxy.cutDoorbellAfterMs = 300;
        service.startDoorbell();
        awaitTrue(() -> streams.size() >= 1, "先连上");
        long from = System.currentTimeMillis();
        awaitTrue(() -> streams.size() >= 8, "8 秒内至少重连 7 次"); // 翻倍的话光等就要 6 秒多
        assertTrue(System.currentTimeMillis() - from < 5_000, "用了 " + (System.currentTimeMillis() - from) + " 毫秒");
    }

    @Test
    @DisplayName("取件也不通时间隔翻倍，不一直敲")
    void backsOffWhenCollectingFailsToo() throws Exception {
        proxy.holdDoorbell = true;
        relayStatus = 503;
        service.startDoorbell();
        awaitTrue(() -> !relayTakes.isEmpty(), "先试一次");
        Thread.sleep(3_000); // 不退避的话约 30 次；翻倍是 0.1、0.3、0.7、1.5、3.1 秒
        assertTrue(relayTakes.size() <= 7, "取了 " + relayTakes.size() + " 次");
        relayStatus = 200;
        waiting.add("after-503");
        awaitTrue(() -> answered.contains("after-503"), "恢复后照常取");
    }

    @Test
    @DisplayName("被同一身份的另一个程序顶替：不去抢它的请求")
    void leavesTheRequestsToTheInstanceThatTookOver() throws Exception {
        superseded = true;
        service.startDoorbell();
        awaitTrue(service::takenOver, "读到了顶替通知");
        // 连上之前的主动取件、刚连上时的补取都不算抢，但可能还在路上：等满一秒没有新的，再开始数
        AtomicInteger seen = new AtomicInteger(-1);
        AtomicLong since = new AtomicLong();
        awaitTrue(() -> {
            int now = relayTakes.size() + refTakes.size();
            if (seen.getAndSet(now) != now) since.set(System.nanoTime());
            return System.nanoTime() - since.get() > 1_000_000_000L;
        }, "顶替之后还一直在取");
        waiting.add("theirs");
        Thread.sleep(1_000); // 照常取的话有 10 次
        assertEquals(seen.get(), relayTakes.size() + refTakes.size());
        assertTrue(!answered.contains("theirs"), "留给顶替它的那一个");
    }

    @Test
    @DisplayName("连门铃时就带上电脑名")
    void sendsTheComputersNameWithTheStream() throws Exception {
        service.startDoorbell();
        awaitTrue(() -> streams.size() == 1, "连上");
        assertEquals(service.deviceName(), URLDecoder.decode(streams.get(0), StandardCharsets.UTF_8));
    }

    // ==================== 云端桩 ====================

    private void cloud(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        ex.getRequestBody().readAllBytes();
        if (path.equals("/api/mobile/desktop/stream")) {
            streams.add(Objects.requireNonNullElse(ex.getRequestHeaders().getFirst("X-Device-Name"), ""));
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                write(out, "event:ready\ndata:{}\n\n");
                if (superseded) {
                    write(out, "event:superseded\ndata:{}\n\n");
                    return;
                }
                while (!stopping) {
                    write(out, "event:ping\ndata:{\"ts\":1}\n\n");
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        int status = 200;
        String body = "{\"code\":0}";
        if (path.equals("/api/auth/awdk-login")) {
            body = "{\"code\":0,\"data\":{\"token\":\"awdt_test\",\"userId\":3}}";
        } else if (path.equals("/api/mobile/ref/requests")) {
            refTakes.add(ex.getRequestURI().getQuery());
            body = "{\"code\":0,\"requests\":[]}";
        } else if (path.equals("/api/mobile/assignments/relay/requests")) {
            relayTakes.add(ex.getRequestURI().getQuery());
            status = relayStatus;
            String id = status == 200 ? waiting.poll() : null;
            body = "{\"code\":0,\"requests\":[" + (id == null ? "" : "{\"id\":\"" + id + "\",\"action\":\"LIST\",\"params\":{}}") + "]}";
        } else if (path.startsWith("/api/mobile/assignments/relay/")) {
            answered.add(path.split("/")[5]);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8_000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), message);
    }
}
