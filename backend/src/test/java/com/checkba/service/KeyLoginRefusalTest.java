// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.account.AccountDeletionService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.account.AwdkLoginService;
import com.checkba.service.account.RelayClientSigner;
import com.checkba.service.ai.PlatformAiKeyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 账户 Key 桥接：拿着失效的 Key 反复来的客户端不会把同一办公室的人锁在外面，猜不同 Key 的照旧锁。
 * 官网是本进程里的假实现，时钟可拨。
 */
class KeyLoginRefusalTest {

    private static final int LIMIT = AuthAbuseGuard.MAX_LOGIN_FAILURES;
    private static final long MINUTE = 60_000;
    private static final String OFFICE = "198.51.100.9";
    private static final String ENTRY = "::awdk-bridge";
    private static final String ELSEWHERE = "203.0.113.7";

    private final AtomicLong now = new AtomicLong(1_000_000);
    /** 官网收到过的 Key，按先后。 */
    private final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());
    private final Set<String> valid = ConcurrentHashMap.newKeySet();
    private volatile AccountTransport.Reply siteReply;
    /** 换 Key 那一步的回话；默认拒绝。 */
    private volatile AccountTransport.Reply exchangeReply = new AccountTransport.Reply(401, "{\"error\":\"invalid_credentials\"}");
    /** 官网回话之前先等的事，用来让几次请求确实重叠。 */
    private volatile Runnable beforeAnswer = () -> { };
    private final AuthAbuseGuard guard = new AuthAbuseGuard(false, "open", now::get);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    private AuthController c;

    @BeforeEach
    void setUp() {
        Map<Long, User> users = new ConcurrentHashMap<>();
        AtomicLong ids = new AtomicLong();
        UserRepository repo = mock(UserRepository.class);
        when(repo.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(users.get(i.<Long>getArgument(0))));
        when(repo.findByUsername(any())).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(i -> {
            User u = i.getArgument(0);
            if (u.getId() == null) u.setId(ids.incrementAndGet());
            users.put(u.getId(), u);
            return u;
        });
        AccountBindingRepository bindings = mock(AccountBindingRepository.class);
        Map<String, AccountBinding> rows = new ConcurrentHashMap<>();
        when(bindings.findByExternalAccountId(any())).thenAnswer(i -> Optional.ofNullable(rows.get(i.<String>getArgument(0))));
        when(bindings.save(any())).thenAnswer(i -> {
            AccountBinding b = i.getArgument(0);
            rows.put(b.getExternalAccountId(), b);
            return b;
        });
        DeviceTokenService tokens = mock(DeviceTokenService.class);
        when(tokens.issue(any(), any(), any())).thenReturn(new DeviceTokenService.IssuedToken(1L, "awdt_test"));
        UserSessionService sessions = mock(UserSessionService.class);
        UserService userService = new UserService(repo, sessions);
        AwdkLoginService site = new AwdkLoginService(true, "https://site.invalid", this::site, bindings,
                userService, tokens, mock(PlatformAiKeyService.class), new RelayClientSigner("", false));
        c = new AuthController(userService, null, mock(AdminAccessService.class), tokens, guard, site, null, null,
                null, sessions, false, null, mock(AccountDeletionService.class), null);
        logged.start();
        root().addAppender(logged);
    }

    @AfterEach
    void restore() {
        root().detachAppender(logged);
    }

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger("com.checkba");
    }

    private AccountTransport.Reply site(String method, String url, String bearer, String body) {
        if (!url.endsWith("/api/account/me")) return exchangeReply;
        asked.add(bearer);
        beforeAnswer.run();
        if (siteReply != null) return siteReply;
        if (!valid.contains(bearer)) return new AccountTransport.Reply(401, "{\"error\":\"unauthorized\"}");
        return new AccountTransport.Reply(200, "{\"accountId\":\"" + bearer + "\",\"username\":\"u\"}");
    }

    private Map<String, Object> login(String key, String ip) {
        return c.awdkLogin(Map.of("key", key), http(ip));
    }

    private static MockHttpServletRequest http(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    private static void assertInvalid(Map<String, Object> reply) {
        assertEquals(1, reply.get("code"));
        assertEquals("invalid", reply.get("kind"), reply.toString());
        assertFalse(reply.containsKey("retryAfterSeconds"));
    }

    private static void assertLocked(Map<String, Object> reply) {
        assertEquals(1, reply.get("code"));
        assertEquals("locked", reply.get("kind"), reply.toString());
    }

    // ==================== 失效的 Key 反复来 ====================

    @Test
    void aRefusedKeyThatKeepsComingIsAskedOnceAndLocksNobodyOut() {
        valid.add("awdk_new");
        valid.add("awdk_colleague");
        for (int i = 0; i < 200; i++) assertInvalid(login("awdk_old", OFFICE));
        assertEquals(List.of("awdk_old"), asked);
        assertEquals(0, login("awdk_new", OFFICE).get("code"), "换了新登录，马上能用");
        assertEquals(0, login("awdk_colleague", OFFICE).get("code"), "同一办公室的别人不受影响");
    }

    /** 一台一直拿旧登录试，每隔一会儿有一位同事换账户登录，都马上进得来。 */
    @Test
    void oneStaleComputerDoesNotKeepColleaguesOutOverTime() {
        for (int minute = 0; minute < 120; minute++) {
            for (int i = 0; i < 12; i++) assertInvalid(login("awdk_old", OFFICE));
            valid.add("awdk_colleague" + minute);
            assertEquals(0, login("awdk_colleague" + minute, OFFICE).get("code"), "第 " + minute + " 分钟");
            now.addAndGet(MINUTE);
        }
    }

    /** 记录到期后要重新问官网，仍然无效也不再加一次，否则两台旧电脑轮流到期就能把大家锁住。 */
    @Test
    void severalStaleComputersStayCountedOncePerKey() {
        valid.add("awdk_colleague");
        for (int second = 0; second < 3 * 3600; second += 15) {
            assertInvalid(login("awdk_old" + second / 15 % (LIMIT - 1), OFFICE));
            now.addAndGet(15_000);
        }
        assertEquals(0, login("awdk_colleague", OFFICE).get("code"));
    }

    @Test
    void theRecordExpiresAndRepeatsDoNotExtendIt() {
        long start = now.get();
        login("awdk_old", OFFICE);
        while (now.get() - start < AuthAbuseGuard.REFUSED_KEY_MEMORY.toMillis() - 1_000) {
            login("awdk_old", OFFICE);
            now.addAndGet(1_000);
        }
        assertEquals(1, asked.size());
        now.set(start + AuthAbuseGuard.REFUSED_KEY_MEMORY.toMillis());
        valid.add("awdk_old");
        assertEquals(0, login("awdk_old", OFFICE).get("code"), "到期后重新核对");
        assertEquals(2, asked.size());
    }

    @Test
    void anotherAddressWithTheSameKeyIsCheckedAndCountedOnItsOwn() {
        login("awdk_old", OFFICE);
        assertInvalid(login("awdk_old", ELSEWHERE));
        assertEquals(2, asked.size());
        for (int i = 1; i < LIMIT; i++) assertInvalid(login("awdk_wrong" + i, ELSEWHERE));
        assertLocked(login("awdk_wrong9", ELSEWHERE));
        assertInvalid(login("awdk_wrong9", OFFICE));
    }

    // ==================== 猜不同的 Key ====================

    @Test
    void differentInvalidKeysStillLock() {
        valid.add("awdk_right");
        for (int i = 0; i < LIMIT; i++) assertInvalid(login("awdk_wrong" + i, OFFICE));
        int before = asked.size();
        Map<String, Object> locked = login("awdk_right", OFFICE);
        assertLocked(locked);
        assertEquals(AuthAbuseGuard.LOCKOUT.toSeconds(), locked.get("retryAfterSeconds"));
        now.addAndGet(MINUTE + 500);
        assertEquals(AuthAbuseGuard.LOCKOUT.toSeconds() - 60, login("awdk_right", OFFICE).get("retryAfterSeconds"));
        assertEquals(before, asked.size(), "锁定期内不问官网");
        assertEquals(0, login("awdk_right", ELSEWHERE).get("code"));
        now.addAndGet(AuthAbuseGuard.LOCKOUT.toMillis());
        assertEquals(0, login("awdk_right", OFFICE).get("code"), "到时间就放行");
    }

    @Test
    void differentInvalidKeysMixedWithRepeatsStillLock() {
        for (int i = 0; i < LIMIT; i++)
            for (int again = 0; again < 20; again++) assertInvalid(login("awdk_wrong" + i, OFFICE));
        assertLocked(login("awdk_wrong_next", OFFICE));
    }

    @Test
    void differentInvalidKeysAtTheSameTimeLock() throws Exception {
        int people = 40;
        // 名额被占满、其余的都在等名额之后，官网才答第一份
        beforeAnswer = () -> {
            if (asked.size() > 1) return;
            for (int i = 0; i < 1_000 && guard.waitingForSlot(OFFICE, ENTRY) < people - LIMIT; i++) pause();
            assertEquals(people - LIMIT, guard.waitingForSlot(OFFICE, ENTRY));
        };
        List<Map<String, Object>> replies = burst(people, i -> login("awdk_wrong" + i, OFFICE));
        assertEquals(LIMIT, asked.size(), "同时来也只放过这么多份");
        assertEquals(LIMIT, replies.stream().filter(r -> "invalid".equals(r.get("kind"))).count());
        assertEquals(people - LIMIT, replies.stream().filter(r -> "locked".equals(r.get("kind"))).count());
        valid.add("awdk_right");
        assertLocked(login("awdk_right", OFFICE));
    }

    @Test
    void oneInvalidKeyManyTimesAtOnceCountsOnce() throws Exception {
        int people = 40;
        beforeAnswer = () -> {
            for (int i = 0; i < 1_000 && guard.refusedKeys.waiting(OFFICE) < people - 1; i++) pause();
            assertEquals(people - 1, guard.refusedKeys.waiting(OFFICE), "其余的都在等第一个的结果");
        };
        burst(people, i -> login("awdk_old", OFFICE)).forEach(KeyLoginRefusalTest::assertInvalid);
        beforeAnswer = () -> { };
        assertEquals(1, asked.size());
        for (int i = 2; i < LIMIT; i++) login("awdk_wrong" + i, OFFICE);
        valid.add("awdk_right");
        assertEquals(0, login("awdk_right", OFFICE).get("code"), "还差一份才锁");
        login("awdk_wrong1", OFFICE);
        assertLocked(login("awdk_right", OFFICE));
    }

    // ==================== 只记官网明确答的无效 ====================

    @ParameterizedTest
    @ValueSource(ints = {-1, 429, 500, 503})
    void anOutageIsNeitherRememberedNorCalledInvalid(int status) {
        valid.add("awdk_right");
        siteReply = new AccountTransport.Reply(status, "{}");
        for (int i = 0; i < 3 * LIMIT; i++) {
            Map<String, Object> reply = login("awdk_right", OFFICE);
            assertEquals(1, reply.get("code"));
            assertNull(reply.get("kind"));
        }
        assertEquals(3 * LIMIT, asked.size(), "每次都重新问");
        siteReply = null;
        assertEquals(0, login("awdk_right", OFFICE).get("code"));
    }

    /** 403 可能来自官网前面的防护层：不记，照原来的办法计数。 */
    @Test
    void aForbiddenReplyIsCountedButNotRemembered() {
        siteReply = new AccountTransport.Reply(403, "");
        for (int i = 0; i < LIMIT; i++) assertNull(login("awdk_right", OFFICE).get("kind"), "说不准是不是 Key 无效，不能叫人别再试");
        assertEquals(LIMIT, asked.size());
        assertLocked(login("awdk_right", OFFICE));
    }

    // ==================== 满了就照原来的办法计数 ====================

    @Test
    void whenTheRecordIsFullEveryFailureCounts() {
        for (int i = 0; i < RefusedKeys.MAX_TOTAL; i++)
            guard.reserveKeyLogin("10." + i / 65536 + "." + i / 256 % 256 + "." + i % 256, ENTRY, "awdk_x").keepOnce();
        for (int i = 0; i < LIMIT; i++) assertInvalid(login("awdk_old", OFFICE));
        assertEquals(LIMIT, asked.size());
        assertLocked(login("awdk_old", OFFICE));
        now.addAndGet(AuthAbuseGuard.REFUSED_KEY_MEMORY.toMillis());
        for (int i = 0; i < 3 * LIMIT; i++) assertInvalid(login("awdk_old", OFFICE));
        assertEquals(LIMIT + 1, asked.size(), "旧记录到期后又腾出位置");
    }

    /** 摘要算不出来（这里拿掉算它的组件）：不记，照原来的办法每次都问、每次都计数。 */
    @Test
    void whenTheDigestCannotBeMadeEveryFailureCounts() {
        java.security.Provider mac = java.security.Security.getProvider("SunJCE");
        int position = List.of(java.security.Security.getProviders()).indexOf(mac) + 1;
        java.security.Security.removeProvider(mac.getName());
        try {
            assertNull(guard.refusedKeys.digest(OFFICE, "awdk_old"));
            for (int i = 0; i < LIMIT; i++) assertInvalid(login("awdk_old", OFFICE));
            assertEquals(LIMIT, asked.size());
            assertLocked(login("awdk_old", OFFICE));
        } finally {
            java.security.Security.insertProviderAt(mac, position);
        }
    }

    // ==================== 回话与日志 ====================

    /** 锁的是来源地址：别说成是哪个账号被锁，也别带会让桌面软件当成登录失效的字眼。 */
    @Test
    void theLockedReplyDoesNotBlameAnAccount() {
        for (int i = 0; i < LIMIT; i++) login("awdk_wrong" + i, OFFICE);
        Map<String, Object> locked = login("awdk_right", OFFICE);
        assertEquals("尝试次数过多，请 10 分钟后再试", locked.get("message"));
        assertEquals(Set.of("code", "message", "kind", "retryAfterSeconds"), locked.keySet());
    }

    /** 不存在、停用、过期，第一次和重复来试，回话都一样。 */
    @Test
    void theReplyDoesNotTellWhyAKeyIsInvalid() {
        Map<String, Object> first = login("awdk_missing", OFFICE);
        for (String why : List.of("disabled", "expired", "unauthorized")) {
            siteReply = new AccountTransport.Reply(401, "{\"error\":\"" + why + "\"}");
            assertEquals(first, login("awdk_" + why, OFFICE));
            assertEquals(first, login("awdk_" + why, OFFICE), "重复来试");
        }
        assertEquals(Set.of("code", "message", "kind"), first.keySet());
        String message = String.valueOf(first.get("message"));
        for (String looksLikeSessionExpiry : List.of("登录", "未授权", "请先")) assertFalse(message.contains(looksLikeSessionExpiry));
    }

    /** 每次没成都有一行，重复来试的也有；Key 和它的摘要都不写。 */
    @Test
    void everyRefusalLeavesOneLineWithoutTheKey() {
        for (int i = 0; i < 3; i++) login("awdk_secret_old", OFFICE);
        for (int i = 1; i < LIMIT; i++) login("awdk_secret_" + i, OFFICE);
        login("awdk_secret_9", OFFICE);
        List<String> lines = logged.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        List<String> refusals = lines.stream().filter(l -> l.startsWith("awdk-login refused")).toList();
        assertEquals(3 + LIMIT, refusals.size());
        assertEquals(2, refusals.stream().filter(l -> l.equals("awdk-login refused reason=repeat source=" + OFFICE)).count());
        assertEquals(1, refusals.stream().filter(l -> l.equals("awdk-login refused reason=locked source=" + OFFICE)).count());
        for (String line : lines) {
            assertFalse(line.contains("awdk_secret"), line);
            assertFalse(line.matches(".*[0-9a-f]{32}.*"), line);
        }
    }

    /** 账号密码登录照旧每次都计数，回话里也没有新加的键。 */
    @Test
    void passwordSignInIsUnchanged() {
        for (int i = 0; i < LIMIT; i++) {
            Map<String, Object> reply = passwordSignIn();
            assertEquals(Set.of("code", "message", "reason"), reply.keySet());
            assertEquals("invalid_credentials", reply.get("reason"), "官网给的原因照旧原样带回");
        }
        assertPasswordSignInLocked();
    }

    /** 口令或验证码对、换到了 Key，紧接着这份 Key 却被官网答无效：回话照旧只有两项，照旧每次计数。 */
    @Test
    void accountSignInWhoseNewKeyIsRefusedIsUnchanged() {
        exchangeReply = new AccountTransport.Reply(200, "{\"key\":\"awdk_just_issued\"}");
        var ways = List.of(Map.of("account", "a", "password", "x"), Map.of("phone", "13800000000", "code", "123456"),
                Map.of("email", "a@example.com", "code", "123456"));
        for (int i = 0; i < LIMIT; i++)
            assertEquals(Map.of("code", 1, "message", AwdkLoginService.invalidKeyMessage()),
                    c.accountLogin(ways.get(i % ways.size()), http(OFFICE)));
        assertEquals(LIMIT, asked.size(), "每次都去问官网");
        assertPasswordSignInLocked();
    }

    private Map<String, Object> passwordSignIn() {
        return c.accountLogin(Map.of("account", "a", "password", "x"), http(OFFICE));
    }

    private void assertPasswordSignInLocked() {
        Map<String, Object> locked = passwordSignIn();
        assertTrue(String.valueOf(locked.get("message")).contains("临时锁定"), locked.toString());
        assertEquals(Set.of("code", "message"), locked.keySet());
    }

    // ==================== 来源地址 ====================

    /** 客户端自己填的地址头换不来新的计数：不经转发服务器直接连来的，一律按连接本身的地址算。 */
    @Test
    void addressHeadersFromTheClientAreIgnored() {
        for (int i = 0; i < LIMIT; i++) {
            MockHttpServletRequest r = http(OFFICE);
            r.addHeader("X-Real-IP", "192.0.2." + i);
            r.addHeader("X-Forwarded-For", "192.0.2." + i);
            assertInvalid(c.awdkLogin(Map.of("key", "awdk_wrong" + i), r));
        }
        assertLocked(login("awdk_wrong_next", OFFICE));
    }

    private static void pause() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<Map<String, Object>> burst(int n, IntFunction<Map<String, Object>> one) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CyclicBarrier together = new CyclicBarrier(n);
            List<Future<Map<String, Object>>> running = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int k = i;
                running.add(pool.submit(() -> {
                    together.await(10, TimeUnit.SECONDS);
                    return one.apply(k);
                }));
            }
            List<Map<String, Object>> replies = new ArrayList<>();
            for (var f : running) replies.add(f.get(30, TimeUnit.SECONDS));
            return replies;
        } finally {
            pool.shutdownNow();
        }
    }
}
