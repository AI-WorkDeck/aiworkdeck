// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 取走之后耽搁了的手机指令不执行（dev-board#1918）：真的 HTTP 取件与回传、真的处理器，只有收件箱是替身。
 */
class MobileRelayClientExpiryTest {

    @TempDir Path dir;

    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, JsonNode> results = new ConcurrentHashMap<>();
    private final AtomicLong wall = new AtomicLong(1_800_000_000_000L);
    private final AtomicLong mono = new AtomicLong();
    private HttpServer server;
    private ExecutorService threads;
    private MobileRelayClientService service;
    private MobileAssignmentInboxService inbox;
    private volatile String requests = "";
    /** 云端已经收到取件请求、还没回；回结果时。 */
    private volatile Runnable whileTaking = () -> { };
    private volatile Runnable whileAnswering = () -> { };

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        threads = Executors.newCachedThreadPool();
        server.setExecutor(threads);
        server.createContext("/", this::cloud);
        server.start();
        inbox = mock(MobileAssignmentInboxService.class);
        when(inbox.decideLocal(anyLong(), anyLong(), anyString())).thenReturn(Map.of());
        service = client(server.getAddress().getPort(), dir.resolve("state"), inbox);
        service.wallClock = wall::get;
        service.monoClock = mono::get;
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
        server.stop(0);
        threads.shutdownNow();
    }

    static MobileRelayClientService client(int port, Path state, MobileAssignmentInboxService inbox) {
        AccountService accounts = mock(AccountService.class);
        when(accounts.currentKeyOrNull()).thenReturn("awdk_test_only");
        when(accounts.accountFingerprintOrNull()).thenReturn("fp-1");
        when(accounts.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_test_only", "fp-1", 0));
        when(accounts.isCurrentConnection(any())).thenReturn(true);
        LocalIdentityService identity = mock(LocalIdentityService.class);
        when(identity.localUserId()).thenReturn(1L);
        MobileRelayClientService client = new MobileRelayClientService(true, true, "http://127.0.0.1:" + port,
                "https://www.aiworkdeck.com", state.toString(), accounts, identity, mock(ProjectRepository.class),
                mock(ProjectFileService.class), mock(StorageServiceFactory.class),
                mock(com.checkba.service.ProjectAiMessageService.class), mock(DesktopRefHandler.class));
        client.setDesktopAssignmentRelayHandlerForTest(new DesktopAssignmentRelayHandler(inbox, identity));
        return client;
    }

    private void cloud(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        byte[] sent = ex.getRequestBody().readAllBytes();
        String body = "{\"code\":0}";
        if (path.equals("/api/auth/awdk-login")) {
            body = "{\"code\":0,\"data\":{\"token\":\"awdt_test\",\"userId\":3}}";
        } else if (path.equals("/api/mobile/assignments/relay/requests")) {
            whileTaking.run();
            body = "{\"code\":0,\"requests\":[" + requests + "]}";
        } else if (path.startsWith("/api/mobile/assignments/relay/")) {
            results.put(path.split("/")[5], json.readTree(sent));
            whileAnswering.run();
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String decide(int run, String remaining) {
        return "{\"id\":\"r" + run + "\",\"action\":\"DECIDE\",\"params\":{\"runId\":" + run + ",\"decision\":\"IGNORED\"}"
                + (remaining == null ? "" : ",\"remainingMs\":" + remaining) + "}";
    }

    private void pass(long wallMs, long monoMs) {
        wall.addAndGet(wallMs);
        mono.addAndGet(monoMs * 1_000_000);
    }

    private void executed(int run) {
        assertTrue(results.get("r" + run).path("ok").asBoolean(), results.toString());
        verify(inbox).decideLocal(1L, (long) run, "IGNORED");
    }

    private void notExecuted(int run) {
        assertEquals("{\"ok\":false,\"code\":\"COMMAND_EXPIRED\",\"timeout\":true}", sorted(results.get("r" + run)));
        verify(inbox, never()).decideLocal(anyLong(), eq((long) run), anyString());
    }

    private static String sorted(JsonNode n) {
        return "{\"ok\":" + n.path("ok") + ",\"code\":" + n.path("code") + ",\"timeout\":" + n.path("timeout") + "}"
                + (n.size() == 3 ? "" : n);
    }

    @Test
    void aCommandInTimeRunsOnce() {
        requests = decide(1, "30000");
        whileTaking = () -> pass(900, 900);
        service.pollAssignmentRelayRequests();
        executed(1);
    }

    @Test
    void timeSpentOnTheWayCounts() {
        requests = decide(1, "4000") + "," + decide(2, "20000");
        whileTaking = () -> pass(4_000, 4_000);
        service.pollAssignmentRelayRequests();
        notExecuted(1);
        executed(2);
    }

    @Test
    void aBatchWaitsForTheOnesBeforeIt() {
        requests = decide(1, "10000") + "," + decide(2, "10000");
        whileAnswering = () -> pass(10_000, 10_000);
        service.pollAssignmentRelayRequests();
        executed(1);
        notExecuted(2);
    }

    /** 单调时钟在睡眠时没走；只收到唤醒通知；取走之后钟被拨快、拨慢。 */
    @Test
    void sleepingOrMovingTheClockAfterItWasTakenStopsIt() {
        List<Runnable> what = List.of(() -> pass(4 * 3_600_000L, 5), () -> service.reconnectAfterWake(),
                () -> pass(600_000, 0), () -> pass(-600_000, 0));
        for (int i = 0; i < what.size(); i++) {
            requests = decide(i + 1, "30000");
            whileTaking = what.get(i);
            service.pollAssignmentRelayRequests();
            notExecuted(i + 1);
        }
        whileTaking = () -> { };
        requests = decide(9, "30000");
        service.pollAssignmentRelayRequests();
        executed(9);
    }

    /** 旧云端不带 remainingMs：从取件起按 30 秒算，照常执行，不报错。 */
    @Test
    void anOlderCloudThatSendsNoTimeStillWorks() {
        requests = decide(1, null);
        whileTaking = () -> pass(29_000, 29_000);
        service.pollAssignmentRelayRequests();
        executed(1);
        requests = decide(2, null);
        whileTaking = () -> pass(30_000, 30_000);
        service.pollAssignmentRelayRequests();
        notExecuted(2);
    }

    @Test
    void aTimeThatIsNotAWholeNumberIsNotTrusted() {
        String[] odd = {"null", "\"30000\"", "1.5", "-5", "0", "{}"};
        for (int i = 0; i < odd.length; i++) {
            requests = decide(i + 1, odd[i]);
            service.pollAssignmentRelayRequests();
            notExecuted(i + 1);
        }
        requests = decide(20, "999999999");
        whileTaking = () -> pass(30_000, 30_000);
        service.pollAssignmentRelayRequests();
        notExecuted(20);
    }

    /** 云端说的是还剩多久：按登记时刻扣掉在云端等的时间，永远在 0 到 30 秒之间。 */
    @Test
    void theCloudSendsWhatIsLeftNotATime() {
        long[] now = {1_000_000};
        MobileAssignmentRelayStore store = new MobileAssignmentRelayStore(() -> now[0]);
        long[][] cases = {{0, 30_000}, {12_000, 18_000}, {30_000, 0}, {-5_000, 30_000}}; // 最后一个：云端自己的钟被往回拨
        for (long[] c : cases) {
            MobileAssignmentRelayStore.Pending p = store.submit(3L, "d", "DECIDE", Map.of());
            now[0] += c[0];
            Map<String, Object> wire = store.take(3L, "d").get(0);
            assertEquals(Set.of("id", "action", "params", "remainingMs"), wire.keySet());
            assertEquals(c[1], wire.get("remainingMs"));
            store.cancel(p.id());
        }
    }

    // ---------------------------------------------------------------- 真的暂停进程

    /** 用真时钟的电脑端，由测试起成子进程。 */
    static final class Desktop {
        public static void main(String[] args) throws Exception {
            MobileAssignmentInboxService inbox = mock(MobileAssignmentInboxService.class);
            when(inbox.decideLocal(anyLong(), anyLong(), anyString())).thenAnswer(i -> {
                Files.writeString(Path.of(args[1], "ran-" + i.getArgument(1)), "");
                return Map.of();
            });
            client(Integer.parseInt(args[0]), Path.of(args[1], "state"), inbox).pollAssignmentRelayRequests();
            System.exit(0);
        }
    }

    /**
     * 复核用的场景：电脑取走两条，做完第一条后整个进程停住，过了有效期再恢复，第二条不许执行。
     * 默认停 6 秒、有效期 4 秒；{@code -Dawd.test.relayPauseMs=35000} 时就是真实的 30 秒有效期。
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aProcessPausedAfterTakingACommandDoesNotRunItWhenItResumes() throws Exception {
        long pause = Long.getLong("awd.test.relayPauseMs", 6_000);
        String left = String.valueOf(Math.min(30_000, pause * 2 / 3));
        requests = decide(1, left) + "," + decide(2, left);

        assertEquals(List.of(true, true), runDesktop(0), "not paused: both run");
        results.clear();
        assertEquals(List.of(true, false), runDesktop(pause));
        assertEquals("COMMAND_EXPIRED", results.get("r2").path("code").asText());
    }

    private List<Boolean> runDesktop(long pauseMs) throws Exception {
        Path home = Files.createDirectory(dir.resolve("desktop-" + pauseMs));
        CompletableFuture<Process> started = new CompletableFuture<>();
        CountDownLatch once = new CountDownLatch(1);
        whileAnswering = () -> {
            if (pauseMs == 0 || once.getCount() == 0) return;
            once.countDown();
            try {
                long pid = started.get(10, TimeUnit.SECONDS).pid();
                signal("-STOP", pid);
                try {
                    Thread.sleep(pauseMs);
                } finally {
                    signal("-CONT", pid);
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Djava.io.tmpdir=" + home, "-cp", System.getProperty("java.class.path"),
                Desktop.class.getName(), String.valueOf(server.getAddress().getPort()), home.toString())
                .redirectErrorStream(true).redirectOutput(home.resolve("log.txt").toFile()).start();
        started.complete(p);
        try {
            assertTrue(p.waitFor(60 + pauseMs / 1000, TimeUnit.SECONDS), "still running");
            assertEquals(0, p.exitValue(), Files.readString(home.resolve("log.txt")));
        } finally {
            p.destroyForcibly();
        }
        return List.of(Files.exists(home.resolve("ran-1")), Files.exists(home.resolve("ran-2")));
    }

    private static void signal(String signal, long pid) throws Exception {
        assertEquals(0, new ProcessBuilder("kill", signal, String.valueOf(pid)).start().waitFor());
    }
}
