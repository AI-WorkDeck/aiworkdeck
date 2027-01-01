// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.config.ReviewAccountGate;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.account.AccountDeletionService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.account.AwdkLoginService;
import com.checkba.service.account.RelayClientSigner;
import com.checkba.service.ai.PlatformAiKeyService;
import com.checkba.service.auth.SecondFactorService;
import com.checkba.service.auth.VerificationCodeStore;
import com.checkba.service.mail.MailAuthService;
import com.checkba.service.mail.MailRouter;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.sms.SmsAuthService;
import com.checkba.service.sms.SmsGateway;
import com.checkba.service.totp.TotpService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * 转发官网的入口、微信手机号、客户访问码、认证器绑定与解绑、发送验证码：同时到达的请求也守同一个上限；
 * 同一地址的其他人照常进得来。官网、短信、邮件全部是本进程里的假实现。
 */
class AttemptCountTest {

    private static final int REQUESTS = 300;
    private static final int LIMIT = 5;
    private static final int SENDS = 20;
    private static final int CLIENT_CODES = 200;
    private static final String OFFICE = "198.51.100.9";
    private static final String RIGHT = "right-password";

    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger checks = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();
    private final Map<Long, User> users = new ConcurrentHashMap<>();
    private final Map<String, Long> signedIn = new ConcurrentHashMap<>();
    /** 官网这一次怎么回；null 用默认的对错判断。 */
    private volatile AccountTransport.Reply siteReply;
    private volatile Runnable onExchange = () -> pause(100);
    private volatile boolean deliveryFails;
    private TotpService totp;
    private AuthController c;
    private Object previousSessions;
    private Object previousIdentity;

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", previousSessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", previousIdentity);
    }

    @BeforeEach
    void setUp() {
        AtomicLong ids = new AtomicLong();
        UserRepository repo = mock(UserRepository.class);
        when(repo.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(users.get(i.<Long>getArgument(0))));
        when(repo.findByUsername(any())).thenAnswer(i -> users.values().stream()
                .filter(u -> u.getUsername().equals(i.getArgument(0))).findFirst());
        when(repo.save(any())).thenAnswer(i -> {
            User u = i.getArgument(0);
            if (u.getId() == null) u.setId(1000 + ids.incrementAndGet());
            users.put(u.getId(), u);
            return u;
        });
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.issue(any())).thenReturn("session_test");
        when(sessions.resolveUserId(any())).thenAnswer(i -> i.getArgument(0) == null ? null : signedIn.get(i.<String>getArgument(0)));
        previousSessions = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        previousIdentity = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        UserService userService = new UserService(repo, sessions);
        DeviceTokenService tokens = mock(DeviceTokenService.class);
        when(tokens.issue(any(), any(), any())).thenReturn(new DeviceTokenService.IssuedToken(1L, "awdt_test"));
        Map<String, AccountBinding> bindings = new ConcurrentHashMap<>();
        AccountBindingRepository bindingRows = mock(AccountBindingRepository.class);
        when(bindingRows.findByExternalAccountId(any())).thenAnswer(i -> Optional.ofNullable(bindings.get(i.<String>getArgument(0))));
        when(bindingRows.save(any())).thenAnswer(i -> {
            AccountBinding b = i.getArgument(0);
            bindings.put(b.getExternalAccountId(), b);
            return b;
        });
        AwdkLoginService site = new AwdkLoginService(true, "https://site.invalid", this::site, bindingRows,
                userService, tokens, mock(PlatformAiKeyService.class), new RelayClientSigner("", false));

        VerificationCodeStore store = new VerificationCodeStore();
        SmsGateway gateway = new SmsGateway() {
            @Override public boolean enabled() { return true; }
            @Override public boolean supports(String phone) { return true; }
            @Override public void sendVerificationCode(String phone, String code) { deliver(); }
        };
        SmsAuthService sms = new SmsAuthService(List.of(gateway), store, repo, false, ReviewAccountGate.disabled());
        MailRouter router = mock(MailRouter.class);
        when(router.active()).thenReturn(true);
        doAnswer(i -> { deliver(); return null; }).when(router).send(any(), any(), any());
        MailAuthService mail = new MailAuthService(store, router, repo, false, true, ReviewAccountGate.disabled(), userService);
        totp = spy(new TotpService());
        doAnswer(i -> { checks.incrementAndGet(); pause(50); return i.callRealMethod(); }).when(totp).verify(any(), any());
        SecondFactorService second = new SecondFactorService(totp, mock(MailAuthService.class), mock(SmsAuthService.class), repo);

        ClientInvitationService invitations = mock(ClientInvitationService.class);
        User client = person(1L, "client");
        when(invitations.validateCode(any())).thenAnswer(i -> {
            checks.incrementAndGet();
            pause(50);
            if (!"GOOD".equals(i.getArgument(0))) throw new IllegalArgumentException("访问码无效");
            ProjectInvitation good = new ProjectInvitation();
            good.setProjectId(1L);
            good.setRelatedUserId(client.getId());
            return good;
        });
        when(invitations.signIn(any(), any())).thenReturn(new ClientInvitationService.SignedIn(client, "session_test"));
        MobileBillingClient billing = mock(MobileBillingClient.class);
        when(billing.wxPhone(any())).thenAnswer(i -> {
            checks.incrementAndGet();
            pause(100);
            String code = i.getArgument(0);
            if (code.startsWith("down")) throw new MobileBillingClient.MobileBillingException(MobileBillingKind.UNAVAILABLE, "合成故障");
            if (code.startsWith("wrong")) throw new MobileBillingClient.MobileBillingException(MobileBillingKind.REJECTED, "合成拒绝");
            return "+1555010" + String.format("%04d", Integer.parseInt(code));
        });
        c = new AuthController(userService, invitations, mock(com.checkba.service.AdminAccessService.class), tokens, new AuthAbuseGuard(false, "open"), site, sms, mail,
                second, sessions, false, null, mock(AccountDeletionService.class), billing);
    }

    /** 假官网：口令 / 验证码等于 RIGHT 才放行，Key 带着账号名，/me 按 Key 回账号。 */
    private AccountTransport.Reply site(String method, String url, String bearer, String body) {
        try {
            if (url.endsWith("/api/account/me")) {
                if (!bearer.startsWith("awdk_good_")) {
                    checks.incrementAndGet();
                    pause(3);
                    return new AccountTransport.Reply(401, "{}");
                }
                String account = bearer.substring("awdk_good_".length());
                return new AccountTransport.Reply(200, "{\"accountId\":\"" + account + "\",\"username\":\"" + account + "\"}");
            }
            checks.incrementAndGet();
            if (url.contains("send-code")) sent.incrementAndGet();
            onExchange.run();
            if (siteReply != null) return siteReply;
            if (url.contains("send-code")) return new AccountTransport.Reply(200, "{}");
            JsonNode sentBody = json.readTree(body);
            if (!RIGHT.equals(sentBody.path("password").asText(sentBody.path("code").asText())))
                return new AccountTransport.Reply(401, "{\"error\":\"invalid_credentials\"}");
            String who = sentBody.path("account").asText("someone").replaceAll("\\W", "");
            return new AccountTransport.Reply(200, "{\"key\":\"awdk_good_" + who + "\"}");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void deliver() {
        sent.incrementAndGet();
        pause(50);
        if (deliveryFails) throw new IllegalArgumentException("合成发送失败");
    }

    private User person(long id, String name) {
        User u = new User();
        u.setId(id);
        u.setUsername(name);
        u.setDisplayName(name);
        u.setRole("USER");
        u.setSubscriptionType("FREE");
        users.put(id, u);
        return u;
    }

    // ==================== 各入口的一次尝试 ====================

    private Map<String, Object> attempt(String entry, int i, boolean right, String ip) {
        String secret = right ? RIGHT : "wrong" + i;
        return switch (entry) {
            case "account" -> c.accountLogin(Map.of("account", "person" + i, "password", secret), http(ip));
            case "phone" -> c.accountLogin(Map.of("phone", "+1555010" + String.format("%04d", i), "code", secret), http(ip));
            case "email" -> c.accountLogin(Map.of("email", "p" + i + "@example.test", "code", secret), http(ip));
            case "setup" -> c.accountPassword_setup(Map.of("setupToken", "t" + i, "password", secret), http(ip));
            case "reset" -> c.accountPassword_reset(Map.of("account", "person" + i, "password", secret), http(ip));
            case "key" -> c.awdkLogin(Map.of("key", right ? "awdk_good_person" + i : "awdk_wrong_" + i), http(ip));
            case "wx" -> {
                var r = new AuthController.WxPhoneLoginRequest();
                r.setCode(right ? String.valueOf(i) : secret);
                yield c.wxPhoneLogin(r, http(ip));
            }
            case "client" -> {
                var r = new AuthController.ClientLoginRequest();
                r.setAccessCode(right ? "GOOD" : secret);
                yield c.clientLogin(r, http(ip));
            }
            default -> throw new IllegalArgumentException(entry);
        };
    }

    // ==================== 同时到达 ====================

    @ParameterizedTest
    @ValueSource(strings = {"account", "phone", "email", "setup", "reset", "key", "wx", "client"})
    void simultaneousAttemptsStayWithinTheLimit(String entry) throws Exception {
        burst(REQUESTS, i -> attempt(entry, i, false, OFFICE));
        assertEquals(LIMIT, checks.get(), entry);
        assertEquals(1, attempt(entry, 1, true, OFFICE).get("code"), "锁定期内正确的也不放行");
        assertEquals(LIMIT, checks.get(), entry);
        assertEquals(0, attempt(entry, 1, true, "203.0.113.7").get("code"), "别的地址不受影响");
    }

    @Test
    void simultaneousClientCodesFromManyAddressesStayWithinTheSharedLimit() throws Exception {
        burst(REQUESTS, i -> attempt("client", i, false, "198.51." + i / 200 + "." + i % 200));
        assertEquals(CLIENT_CODES, checks.get());
    }

    @Test
    void linkingAndUnlinkingAnAuthenticatorShareOneLimit() throws Exception {
        long id = 50;
        for (String how : List.of("link", "unlink", "both")) {
            User u = person(id++, how);
            u.setTotpSecret(new TotpService().newSecret());
            u.setTotpEnabled(!"link".equals(how));
            signedIn.put(how, u.getId());
            checks.set(0);
            burst(REQUESTS, i -> authenticator(how, i, String.format("%06d", i)));
            assertEquals(LIMIT, checks.get(), how);
            assertEquals(1, authenticator(how, 0, now(u)).get("code"), "锁定期内正确的也不放行");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"site-phone", "site-email", "reset", "sms-login", "mail-login", "sms-bind", "mail-bind"})
    void simultaneousCodeRequestsStayWithinTheAddressLimit(String entry) throws Exception {
        burst(REQUESTS, i -> sendCode(entry, i, OFFICE));
        assertEquals(SENDS, sent.get(), entry);
        assertEquals(1, sendCode(entry, 900, OFFICE).get("code"));
        assertEquals(0, sendCode(entry, 901, "203.0.113.7").get("code"), "别的地址不受影响");
    }

    // ==================== 正常使用 ====================

    @ParameterizedTest
    @ValueSource(strings = {"account", "phone", "email", "setup", "reset", "key", "wx", "client"})
    void ordinaryUseAndACorrectionAfterMistakesWork(String entry) {
        assertEquals(0, attempt(entry, 1, true, OFFICE).get("code"));
        for (int i = 0; i < LIMIT - 1; i++) assertEquals(1, attempt(entry, 1, false, OFFICE).get("code"));
        for (int i = 0; i < 10; i++) assertEquals(0, attempt(entry, 1, true, OFFICE).get("code"), "第 " + i + " 次");
    }

    /** 一间办公室共用一个地址：四个人填错的同时，三十多个人填对，填对的都要进得来。 */
    @ParameterizedTest
    @ValueSource(strings = {"account", "phone", "email", "key", "wx", "client"})
    void everyoneInOneOfficeGetsInAtTheSameTime(String entry) throws Exception {
        List<Map<String, Object>> replies = burst(40, i -> attempt(entry, i, i >= LIMIT - 1, OFFICE));
        for (int i = 0; i < replies.size(); i++)
            assertEquals(i < LIMIT - 1 ? 1 : 0, replies.get(i).get("code"), entry + " " + i + " " + replies.get(i));
    }

    /** 别人成功，不改变这个地址上其他账号已有的失败数；本人成功，清掉本人的。 */
    @Test
    void aSuccessClearsOnlyTheSameAccountsFailures() {
        for (int i = 0; i < 2; i++) attempt("account", 1, false, OFFICE);
        for (int i = 0; i < 2; i++) attempt("account", 2, false, OFFICE);
        assertEquals(0, attempt("account", 2, true, OFFICE).get("code"));
        for (int i = 0; i < 2; i++) attempt("account", 3, false, OFFICE);
        assertEquals(0, attempt("account", 4, true, OFFICE).get("code"), "1 号两次、3 号两次，还差一次");
        attempt("account", 1, false, OFFICE);
        checks.set(0);
        assertEquals(1, attempt("account", 4, true, OFFICE).get("code"));
        assertEquals(0, checks.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"key", "wx", "client"})
    void aSuccessElsewhereInTheOfficeLeavesTheFailuresAsTheyWere(String entry) {
        for (int i = 0; i < LIMIT - 1; i++) attempt(entry, i, false, OFFICE);
        assertEquals(0, attempt(entry, 2, true, OFFICE).get("code"));
        attempt(entry, LIMIT, false, OFFICE);
        assertEquals(1, attempt(entry, 2, true, OFFICE).get("code"));
    }

    @Test
    void anOutageOrABusinessRefusalUsesUpNoAttempts() throws Exception {
        for (var reply : List.of(new AccountTransport.Reply(-1, null), new AccountTransport.Reply(503, ""),
                new AccountTransport.Reply(403, "{\"error\":\"phone_binding_required\"}"))) {
            siteReply = reply;
            for (String entry : List.of("account", "phone", "email", "setup", "reset"))
                burst(12, i -> attempt(entry, i, true, OFFICE));
        }
        siteReply = null;
        for (int i = 0; i < 12; i++) {
            var r = new AuthController.WxPhoneLoginRequest();
            r.setCode("down" + i);
            assertEquals(1, c.wxPhoneLogin(r, http(OFFICE)).get("code"));
        }
        for (String entry : List.of("account", "phone", "email", "setup", "reset", "wx"))
            assertEquals(0, attempt(entry, 1, true, OFFICE).get("code"), entry);
    }

    /** 官网还没回第一个人，同一地址的下一个人不用等。 */
    @Test
    void aSlowAnswerFromTheSiteDoesNotHoldUpTheNextPerson() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger order = new AtomicInteger();
        onExchange = () -> {
            if (order.getAndIncrement() == 0) {
                asked.countDown();
                await(release);
            }
        };
        var first = CompletableFuture.supplyAsync(() -> attempt("account", 1, true, OFFICE));
        try {
            assertTrue(asked.await(10, TimeUnit.SECONDS));
            for (int i = 2; i < 12; i++) {
                int k = i;
                assertEquals(0, CompletableFuture.supplyAsync(() -> attempt("account", k, true, OFFICE)).get(5, TimeUnit.SECONDS).get("code"));
            }
            assertFalse(first.isDone());
        } finally {
            release.countDown();
        }
        assertEquals(0, first.get(10, TimeUnit.SECONDS).get("code"));
    }

    @Test
    void theAuthenticatorIsLinkedAndUnlinkedAfterAFewMistakes() {
        User u = person(60L, "linker");
        u.setTotpSecret(new TotpService().newSecret());
        signedIn.put("linker", u.getId());
        for (String how : List.of("link", "unlink")) {
            signedIn.put(how, u.getId());
            for (int i = 0; i < LIMIT - 1; i++) assertEquals(1, authenticator(how, 0, "000000").get("code"));
            assertEquals(0, authenticator(how, 0, now(u)).get("code"), how);
            assertEquals("link".equals(how), u.isTotpEnabled());
        }
    }

    /** 没有核对过验证码的请求，既不算失败，也不清掉已有的失败数。 */
    @Test
    void onlyACheckedCodeChangesTheAuthenticatorCount() {
        User u = person(70L, "setup");
        signedIn.put("link", u.getId());
        signedIn.put("unlink", u.getId());
        for (int i = 0; i < LIMIT + 1; i++) assertEquals(1, authenticator("link", 0, "000000").get("code"));
        assertEquals(0, checks.get());

        u.setTotpSecret(new TotpService().newSecret());
        for (int i = 0; i < LIMIT; i++) {
            assertEquals(1, authenticator("link", 0, "000000").get("code"));
            authenticator("unlink", 0, "000000");
        }
        assertEquals(LIMIT, checks.get());
        assertEquals(1, authenticator("link", 0, now(u)).get("code"));
        assertEquals(LIMIT, checks.get());
    }

    @Test
    void anEmptyCodeRequestUsesUpNothing() {
        for (int i = 0; i < SENDS; i++) assertEquals(1, c.accountLoginSendCode(Map.of(), http(OFFICE)).get("code"));
        assertEquals(0, sendCode("site-phone", 1, OFFICE).get("code"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"site-phone", "site-email", "reset", "sms-login", "mail-login"})
    void aCodeThatWasNotSentGivesItsPlaceBack(String entry) {
        deliveryFails = true;
        for (String error : List.of("sms_send_failed", "mail_send_failed", "code_send_failed")) {
            siteReply = new AccountTransport.Reply(400, "{\"error\":\"" + error + "\"}");
            for (int i = 0; i < 10; i++) assertEquals(1, sendCode(entry, i, OFFICE).get("code"));
        }
        siteReply = new AccountTransport.Reply(-1, null);
        for (int i = 0; i < 10; i++) assertEquals(1, sendCode(entry, i, OFFICE).get("code"));
        deliveryFails = false;
        siteReply = null;
        for (int i = 0; i < SENDS; i++) assertEquals(0, sendCode(entry, 100 + i, OFFICE).get("code"), entry + " " + i);
        assertEquals(1, sendCode(entry, 200, OFFICE).get("code"));
    }

    // ==================== 工具 ====================

    private Map<String, Object> authenticator(String session, int i, String code) {
        boolean unlink = "unlink".equals(session) || "both".equals(session) && i % 2 == 1;
        return unlink ? c.totpDisable(Map.of("code", code), session) : c.totpActivate(Map.of("code", code), session);
    }

    private static String now(User u) {
        return ReflectionTestUtils.invokeMethod(TotpService.class, "code",
                ReflectionTestUtils.<byte[]>invokeMethod(TotpService.class, "base32Decode", u.getTotpSecret()),
                System.currentTimeMillis() / 30_000, 6);
    }

    private Map<String, Object> sendCode(String entry, int i, String ip) {
        String phone = "+1555010" + String.format("%04d", i);
        String email = "p" + i + "@example.test";
        switch (entry) {
            case "site-phone" -> { return c.accountLoginSendCode(Map.of("phone", phone), http(ip)); }
            case "site-email" -> { return c.accountLoginSendCode(Map.of("email", email), http(ip)); }
            case "reset" -> { return c.accountPassword_reset_send_code(Map.of("email", email), http(ip)); }
            case "sms-login" -> {
                var r = new AuthController.SmsLoginRequest();
                r.setPhone(phone);
                return c.smsLoginSendCode(r, http(ip));
            }
            case "mail-login" -> {
                var r = new AuthController.MailLoginRequest();
                r.setEmail(email);
                return c.mailLoginSendCode(r, http(ip));
            }
            case "sms-bind" -> {
                signedIn.put("s" + i, person(5000L + i, "binder" + i).getId());
                var r = new AuthController.SmsSendCodeRequest();
                r.setScene("bind");
                r.setPhone(phone);
                return c.sendSmsCode(r, "s" + i, http(ip));
            }
            case "mail-bind" -> {
                signedIn.put("s" + i, person(5000L + i, "binder" + i).getId());
                var r = new AuthController.MailSendCodeRequest();
                r.setScene("bind");
                r.setEmail(email);
                return c.sendMailCode(r, "s" + i, http(ip));
            }
            default -> throw new IllegalArgumentException(entry);
        }
    }

    private static MockHttpServletRequest http(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 这么多个线程同时出发，按序号收回包。 */
    private static List<Map<String, Object>> burst(int size, IntFunction<Map<String, Object>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(size);
        try {
            CyclicBarrier start = new CyclicBarrier(size);
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                int k = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return AppLanguageScope.call("zh-CN", () -> call.apply(k));
                }));
            }
            List<Map<String, Object>> replies = new ArrayList<>();
            for (var f : futures) replies.add(f.get(60, TimeUnit.SECONDS));
            return replies;
        } finally {
            pool.shutdownNow();
        }
    }
}
