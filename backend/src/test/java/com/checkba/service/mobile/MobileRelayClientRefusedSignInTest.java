// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.account.SignInHold;
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 本机保存的登录失效以后：旧登录不再反复去试，重新登录后马上用新的。
 * 账户用真的 {@link AccountService}；官网、中转都是本机的假服务。
 */
class MobileRelayClientRefusedSignInTest {

    private static final String OLD = "awdk_synthetic_old";
    private static final String NEW = "awdk_synthetic_new";
    private static final long POLL = MobileRelayClientService.POLL_MS;
    private static final long MIN_BACKOFF = MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS;
    private static final long STABLE = MobileRelayClientService.DOORBELL_STABLE_MS;

    @TempDir Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong now = new AtomicLong();
    /** 官网、中转眼里还有效的登录。 */
    private final Set<String> valid = ConcurrentHashMap.newKeySet();
    private final List<String> signIns = new CopyOnWriteArrayList<>();
    private final List<String> used = new CopyOnWriteArrayList<>();
    /** 中转对失效登录的回话；null 时换成 503。 */
    private volatile String refusal = "{\"code\":1,\"message\":\"x\",\"kind\":\"invalid\"}";
    /** 收件请求在服务器上停住，直到放行。 */
    private volatile CountDownLatch heldInbox = new CountDownLatch(0);
    private volatile boolean unreachable;
    private volatile boolean stopping;
    private HttpServer server;
    private ExecutorService threads;
    private AccountService accounts;
    private MobileRelayClientService service;

    @BeforeEach
    void start() throws Exception {
        MobileRelayClientService.POLL_MS = 100;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = 50;
        MobileRelayClientService.DOORBELL_STABLE_MS = 100;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        threads = Executors.newCachedThreadPool();
        server.setExecutor(threads);
        server.createContext("/", this::relay);
        server.start();
        valid.add(OLD);
        valid.add(NEW);
        accounts = new AccountService(SiteProfileService.pinnedTo("https://www.aiworkdeck.com"),
                dir.resolve("account").toString(), new Site(), null);
        accounts.connect(OLD);
        service = new MobileRelayClientService(true, true, "http://127.0.0.1:" + server.getAddress().getPort(),
                "https://www.aiworkdeck.com", dir.resolve("state").toString(), accounts,
                mock(LocalIdentityService.class), mock(ProjectRepository.class), mock(ProjectFileService.class),
                mock(StorageServiceFactory.class), mock(com.checkba.service.ProjectAiMessageService.class),
                mock(DesktopRefHandler.class));
        service.signInHold = new SignInHold(now::get);
        service.pollInbox();
        assertEquals(List.of(OLD), signIns, "先正常连上一次");
    }

    @AfterEach
    void stop() {
        stopping = true;
        service.shutdown();
        server.stop(0);
        threads.shutdownNow();
        MobileRelayClientService.POLL_MS = POLL;
        MobileRelayClientService.DOORBELL_MIN_BACKOFF_MS = MIN_BACKOFF;
        MobileRelayClientService.DOORBELL_STABLE_MS = STABLE;
    }

    @Test
    @DisplayName("登录失效后，收件、常连一起重试，旧登录也只试一次，本机账户标成已失效")
    void aRefusedSignInIsTriedOnce() throws Exception {
        valid.remove(OLD);
        signIns.clear();
        service.startDoorbell();
        for (int i = 0; i < 20; i++) {
            service.pollInbox();
            Thread.sleep(25);
        }
        assertEquals(List.of(OLD), signIns);
        assertEquals(true, accounts.status().get("authExpired"), "界面靠它提示重新登录");
    }

    @Test
    @DisplayName("重新登录后马上连上，再没有用旧登录的请求")
    void theNewSignInIsUsedAtOnce() throws Exception {
        valid.remove(OLD);
        service.startDoorbell();
        service.pollInbox();
        awaitTrue(() -> Boolean.TRUE.equals(accounts.status().get("authExpired")), "旧登录标成已失效");
        Thread.sleep(150);
        signIns.clear();
        used.clear();
        accounts.connect(NEW);
        service.accountConnected();
        awaitTrue(() -> used.contains(NEW + " inbox") && used.contains(NEW + " stream"), "收件和常连都换成新登录");
        Thread.sleep(300);
        assertEquals(List.of(NEW), signIns);
        assertTrue(used.stream().noneMatch(u -> u.startsWith(OLD)), () -> "还在用旧登录：" + used);
    }

    @Test
    @DisplayName("服务器说要等多久就等多久：常连、收件、立即检查都不提前；换登录不用等")
    void waitsAsLongAsTheServerAsks() {
        valid.remove(OLD);
        refusal = "{\"code\":1,\"message\":\"x\",\"kind\":\"locked\",\"retryAfterSeconds\":300}";
        signIns.clear();
        for (long at : new long[]{0, 60_000, 299_000}) {
            now.set(at);
            service.signInHold.hurry();
            service.pollInbox();
        }
        assertEquals(List.of(OLD), signIns);
        now.set(301_000);
        service.pollInbox();
        assertEquals(List.of(OLD, OLD), signIns, "到时间再试一次");
        accounts.connect(NEW);
        service.pollInbox();
        assertEquals(List.of(OLD, OLD, NEW), signIns, "换了登录不受旧登录的等待影响");
    }

    @Test
    @DisplayName("网络或服务器出错：间隔越来越长、有上限，账户不算失效")
    void retriesLessOftenWhileTheServerIsDown() {
        valid.remove(OLD);
        refusal = null;
        signIns.clear();
        List<Long> tries = new ArrayList<>();
        for (long at = 0; at <= 600_000; at += 1000) {
            now.set(at);
            int before = signIns.size();
            service.pollInbox();
            if (signIns.size() > before) tries.add(at / 1000);
        }
        assertEquals(List.of(0L, 10L, 30L, 70L, 150L, 270L, 390L, 510L), tries);
        assertEquals(true, accounts.status().get("connected"));
    }

    @Test
    @DisplayName("用户点「立即检查」：自己定的间隔不等，马上再试一次")
    void checkingNowDoesNotWaitOutOurOwnInterval() throws Exception {
        valid.remove(OLD);
        refusal = null;
        signIns.clear();
        service.pollInbox();
        service.pollInbox();
        assertEquals(List.of(OLD), signIns);
        service.receiveNow();
        awaitTrue(() -> signIns.size() == 2, "点了就试");
    }

    @Test
    @DisplayName("中转不认、官网也连不上：不标失效，照间隔再试")
    void onlyTheSiteDecidesThatASignInIsGone() {
        valid.remove(OLD);
        unreachable = true;
        signIns.clear();
        service.pollInbox();
        service.pollInbox();
        assertEquals(List.of(OLD), signIns);
        assertEquals(true, accounts.status().get("connected"));
        now.set(10_000);
        service.pollInbox();
        assertEquals(List.of(OLD, OLD), signIns);
    }

    @Test
    @DisplayName("晚到的拒绝只作废被拒的那枚令牌，不清掉刚换来的新令牌")
    void aLateRefusalKeepsTheNewToken() throws Exception {
        used.clear();
        heldInbox = new CountDownLatch(1);
        var late = threads.submit(service::pollInbox);
        awaitTrue(() -> used.contains(OLD + " inbox"), "收件请求带着旧令牌，停在服务器上");
        accounts.connect(NEW);
        service.startDoorbell();
        awaitTrue(() -> used.contains(NEW + " stream"), "常连已换成新令牌");
        valid.remove(OLD);
        heldInbox.countDown();
        late.get(10, TimeUnit.SECONDS);
        assertTrue(used.contains(NEW + " inbox"), "被拒的收件改用新令牌再取");
        assertEquals(List.of(OLD, NEW), signIns, "新令牌还在，不用再换");
    }

    private void relay(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        byte[] body = ex.getRequestBody().readAllBytes();
        if (path.equals("/api/auth/awdk-login")) {
            String key = mapper.readTree(body).path("key").asText();
            signIns.add(key);
            if (valid.contains(key)) {
                answer(ex, 200, "{\"code\":0,\"data\":{\"token\":\"token-" + key + "\"}}");
            } else if (refusal == null) {
                answer(ex, 503, "<html>busy</html>");
            } else {
                answer(ex, 200, refusal);
            }
            return;
        }
        String key = ex.getRequestHeaders().getFirst("X-Session-Id").substring("token-".length());
        boolean stream = path.equals("/api/mobile/desktop/stream");
        boolean inbox = path.equals("/api/mobile/inbox");
        used.add(key + (stream ? " stream" : inbox ? " inbox" : " " + path));
        if (stream) {
            if (!valid.contains(key)) { answer(ex, 401, ""); return; }
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (var out = ex.getResponseBody()) {
                while (!stopping && valid.contains(key)) {
                    out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            if (inbox) heldInbox.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        answer(ex, 200, !valid.contains(key) ? "{\"code\":4010,\"message\":\"x\"}" : inbox ? "[]" : "{\"code\":0}");
    }

    private static void answer(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void awaitTrue(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + 10_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, what);
            Thread.sleep(20);
        }
    }

    private class Site implements AccountTransport {
        @Override public Reply send(String method, String url, String key, String body) {
            if (unreachable) return new Reply(Reply.NETWORK_FAILURE, null);
            if (!valid.contains(key)) return new Reply(401, "{\"error\":\"unauthorized\"}");
            return new Reply(200, "{\"accountId\":\"acc-" + key.length() + "\",\"displayName\":\"Test\",\"balanceCents\":100}");
        }
        @Override public Reply sendMultipart(String method, String url, String key, Multipart body) {
            return send(method, url, key, null);
        }
    }
}
