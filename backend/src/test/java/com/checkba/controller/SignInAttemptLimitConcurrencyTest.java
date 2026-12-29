// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.config.ReviewAccountGate;
import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.account.AccountDeletionService;
import com.checkba.service.auth.SecondFactorService;
import com.checkba.service.auth.VerificationCodeStore;
import com.checkba.service.mail.MailAuthService;
import com.checkba.service.mail.MailRouter;
import com.checkba.service.sms.SmsAuthService;
import com.checkba.service.sms.SmsGateway;
import com.checkba.service.totp.TotpService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * 同一地址、同一账号的凭据比对次数在并发下不超过 AuthAbuseGuard 的上限：密码登录、换设备令牌、
 * 短信/邮件发码前的密码校验共用一个计数；审核账号固定码另有每日上限；发送验证码不占登录锁。
 */
class SignInAttemptLimitConcurrencyTest {

    private static final int REQUESTS = 300;
    private static final int LIMIT = 5;
    private static final String REVIEW_PHONE = "13800000001";
    private static final String REVIEW_MAIL = "review.er@example.test";
    private static final String REVIEW_CODE = "246813";

    private final AtomicInteger passwordChecks = new AtomicInteger();
    private final AtomicInteger totpChecks = new AtomicInteger();
    private final Map<String, String> sentCodes = new ConcurrentHashMap<>();
    private final Map<String, User> byName = new ConcurrentHashMap<>();
    private volatile Runnable onSend = () -> { };
    private volatile Runnable onPasswordCheck = () -> { };
    private AuthController c;

    @BeforeEach
    void setUp() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.findByUsername(any())).thenAnswer(i -> {
            passwordChecks.incrementAndGet();
            if ("slow".equals(i.getArgument(0))) onPasswordCheck.run();
            return Optional.ofNullable(byName.get(i.<String>getArgument(0)));
        });
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        UserService users = spy(new UserService(repo, mock(UserSessionService.class)));
        User signedIn = user("someone", null, null);
        doReturn(new UserService.PhoneAccount(signedIn, false)).when(users).findOrCreateByPhone(any());
        doReturn(new UserService.EmailAccount(signedIn, false)).when(users).findOrCreateByEmail(any());
        doReturn(signedIn).when(users).findOrCreateReviewAccount(any());

        ReviewAccountGate gate = new ReviewAccountGate(REVIEW_PHONE + "," + REVIEW_MAIL, REVIEW_CODE);
        VerificationCodeStore store = new VerificationCodeStore();
        SmsGateway gateway = new SmsGateway() {
            @Override public boolean enabled() { return true; }
            @Override public boolean supports(String phone) { return true; }
            @Override public void sendVerificationCode(String phone, String code) { sentCodes.put(phone, code); onSend.run(); }
        };
        SmsAuthService sms = new SmsAuthService(List.of(gateway), store, repo, false, gate);
        MailRouter router = mock(MailRouter.class);
        when(router.active()).thenReturn(true);
        doAnswer(i -> {
            var m = java.util.regex.Pattern.compile("\\d{6}").matcher(i.<String>getArgument(2));
            if (m.find()) sentCodes.put(i.getArgument(0), m.group());
            onSend.run();
            return null;
        }).when(router).send(any(), any(), any());
        MailAuthService mail = new MailAuthService(store, router, repo, false, true, gate, users);
        TotpService totp = spy(new TotpService());
        doAnswer(i -> { totpChecks.incrementAndGet(); return i.callRealMethod(); }).when(totp).verify(any(), any());
        SecondFactorService second = new SecondFactorService(totp, mock(MailAuthService.class), mock(SmsAuthService.class), repo);
        DeviceTokenService tokens = mock(DeviceTokenService.class);
        when(tokens.issue(any(), any())).thenReturn(new DeviceTokenService.IssuedToken(1L, "awdt_test"));
        c = new AuthController(users, null, null, tokens, new AuthAbuseGuard(false, "open"), null, sms, mail, second,
                new UserSessionService(mock(UserSessionRepository.class), 7), false, null, mock(AccountDeletionService.class), null);
        ReflectionTestUtils.setField(c, "reviewAccountGate", gate);
        user("alice", "+15550100001", "alice@example.test");
        user("admin", "+15550100002", "admin@example.test");
    }

    private User user(String name, String phone, String email) {
        User u = new User();
        u.setId((long) name.hashCode());
        u.setUsername(name);
        u.setDisplayName(name);
        u.setRole("USER");
        u.setSubscriptionType("FREE");
        u.setPhone(phone);
        u.setVerifiedEmail(email);
        u.setPassword(UserService.encodePassword("right-password"));
        byName.put(name, u);
        return u;
    }

    // ==================== 密码入口 ====================

    private Map<String, Object> attempt(String entry, String name, String password, String code) {
        return attempt(entry, name, password, code, "198.51.100.9");
    }

    private Map<String, Object> attempt(String entry, String name, String password, String code, String ip) {
        switch (entry) {
            case "login" -> {
                var r = new AuthController.LoginRequest();
                r.setUsername(name);
                r.setPassword(password);
                r.setSmsCode(code);
                return c.login(r, http(ip));
            }
            case "device-token" -> {
                var body = new java.util.HashMap<String, String>();
                body.put("username", name);
                body.put("password", password);
                body.put("smsCode", code);
                return c.issueDeviceToken(body, http(ip));
            }
            case "sms" -> {
                var r = new AuthController.SmsSendCodeRequest();
                r.setScene("login");
                r.setUsername(name);
                r.setPassword(password);
                return c.sendSmsCode(r, null, http(ip));
            }
            case "mail" -> {
                var r = new AuthController.MailSendCodeRequest();
                r.setScene("login");
                r.setUsername(name);
                r.setPassword(password);
                return c.sendMailCode(r, null, http(ip));
            }
            default -> throw new IllegalArgumentException(entry);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"login", "device-token", "sms", "mail"})
    void concurrentPasswordAttemptsStayWithinTheLimit(String entry) throws Exception {
        for (String name : List.of("alice", "admin")) {
            passwordChecks.set(0);
            burst(i -> attempt(entry, name, "wrong" + i, null));
            within(entry + " " + name, passwordChecks.get());
        }
    }

    @Test
    void passwordEntriesShareOneLimit() throws Exception {
        String[] entries = {"login", "device-token", "sms", "mail"};
        burst(i -> attempt(entries[i % 4], "alice", "wrong" + i, null));
        within("password entries", passwordChecks.get());
        assertEquals(1, attempt("device-token", "alice", "right-password", null).get("code"), "锁定期内正确的密码也不放行");
    }

    @ParameterizedTest
    @ValueSource(strings = {"login", "device-token"})
    void concurrentSecondFactorAttemptsStayWithinTheLimit(String entry) throws Exception {
        User alice = byName.get("alice");
        alice.setTotpSecret(new TotpService().newSecret());
        alice.setTotpEnabled(true);
        burst(i -> attempt(entry, "alice", "right-password", String.format("%06d", i)));
        within("second factor via " + entry, totpChecks.get());
    }

    @Test
    void ordinarySignInStillWorks() {
        assertEquals(0, attempt("login", "alice", "right-password", null).get("code"));
        assertEquals("awdt_test", data(attempt("device-token", "alice", "right-password", null)).get("token"));
        assertEquals(0, attempt("sms", "alice", "right-password", null).get("code"));
        assertEquals(0, attempt("mail", "alice", "right-password", null).get("code"));
        User alice = byName.get("alice");
        alice.setTotpSecret(new TotpService().newSecret());
        alice.setTotpEnabled(true);
        assertEquals(AuthController.CODE_SMS_REQUIRED, attempt("device-token", "alice", "right-password", null).get("code"));
        String now = ReflectionTestUtils.invokeMethod(TotpService.class, "code",
                ReflectionTestUtils.<byte[]>invokeMethod(TotpService.class, "base32Decode", alice.getTotpSecret()),
                System.currentTimeMillis() / 30_000, 6);
        assertEquals("awdt_test", data(attempt("device-token", "alice", "right-password", now)).get("token"));
    }

    // ==================== 发送不占锁 ====================

    @ParameterizedTest
    @ValueSource(strings = {"sms", "mail"})
    void aSlowDeliveryDoesNotHoldTheAccountLock(String entry) throws Exception {
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onSend = () -> { sending.countDown(); await(release); };
        var first = CompletableFuture.supplyAsync(() -> attempt(entry, "alice", "right-password", null));
        try {
            assertTrue(sending.await(10, TimeUnit.SECONDS));
            // 第一封还没发完：同一账号从各入口各校验一次密码都能立即得到结果
            for (String next : List.of("login", "device-token", "sms", "mail")) {
                int before = passwordChecks.get();
                var second = CompletableFuture.supplyAsync(() -> attempt(next, "alice", "wrong", null));
                assertEquals(1, second.get(2, TimeUnit.SECONDS).get("code"));
                assertEquals(before + 1, passwordChecks.get());
            }
            assertFalse(first.isDone());
        } finally {
            release.countDown();
        }
        assertEquals(0, first.get(10, TimeUnit.SECONDS).get("code"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"login", "device-token", "sms", "mail"})
    void differentAccountsDoNotWaitForEachOther(String entry) throws Exception {
        user("slow", "+15550100003", "slow@example.test");
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onPasswordCheck = () -> { checking.countDown(); await(release); };
        var slow = CompletableFuture.supplyAsync(() -> attempt(entry, "slow", "right-password", null));
        try {
            assertTrue(checking.await(10, TimeUnit.SECONDS));
            var other = CompletableFuture.supplyAsync(() -> attempt(entry, "alice", "right-password", null));
            assertEquals(0, other.get(5, TimeUnit.SECONDS).get("code"));
            assertFalse(slow.isDone());
        } finally {
            release.countDown();
        }
        assertEquals(0, slow.get(10, TimeUnit.SECONDS).get("code"));
    }

    // ==================== 审核账号固定码 ====================

    private Map<String, Object> phoneCode(String phone, String code, String ip) {
        var r = new AuthController.SmsLoginRequest();
        r.setPhone(phone);
        r.setCode(code);
        return c.smsLoginVerify(r, http(ip));
    }

    private Map<String, Object> mailCode(String email, String code, String ip) {
        var r = new AuthController.MailLoginRequest();
        r.setEmail(email);
        r.setCode(code);
        return c.mailLoginVerify(r, http(ip));
    }

    /** 同一号码的不同书写格式。 */
    private static String spelling(int i) {
        StringBuilder s = new StringBuilder(i % 3 == 1 ? "+86 " : i % 3 == 2 ? "(+86)" : "");
        for (int d = 0; d < REVIEW_PHONE.length(); d++) {
            s.append(REVIEW_PHONE.charAt(d));
            if (d < 9 && ((i >> d) & 1) == 1) s.append('-');
        }
        return s.toString();
    }

    private static int compared(List<Map<String, Object>> replies) {
        return (int) replies.stream().map(r -> String.valueOf(r.get("message")))
                .filter(m -> !m.contains("锁定")).count();
    }

    @Test
    void oneNumberHasOneCountInAnyFormat() {
        List<Map<String, Object>> replies = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            int k = i;
            replies.add(zh(() -> phoneCode(spelling(k), String.format("%06d", k), "198.51.100.9")));
        }
        within("same number, different formats", compared(replies));
    }

    @Test
    void concurrentFixedCodeAttemptsStayWithinTheLimit() throws Exception {
        within("fixed code by phone", compared(burst(i -> phoneCode(spelling(i), String.format("%06d", i), "198.51.100.9"))));
        within("fixed code by mail", compared(burst(i -> mailCode(i % 2 == 0 ? REVIEW_MAIL : " Review.ER@Example.test ", String.format("%06d", i), "198.51.100.9"))));
    }

    @Test
    void theDailyLimitOfTheFixedCodeDoesNotDependOnTheAddress() throws Exception {
        burst(i -> phoneCode(REVIEW_PHONE, "000000", "198.51." + i / 200 + "." + i % 200));
        for (int i = 0; i < 20; i++) mailCode(REVIEW_MAIL, "000000", "203.0.113." + i);
        assertEquals(1, phoneCode(REVIEW_PHONE, REVIEW_CODE, "192.0.2.1").get("code"), "已到上限");
        assertEquals(1, mailCode(REVIEW_MAIL, REVIEW_CODE, "192.0.2.1").get("code"), "已到上限");

        // 其他人的一次性验证码不受影响
        for (int i = 0; i < 25; i++) phoneCode("+15550100077", "000000", "198.18.0." + i);
        var sms = new AuthController.SmsLoginRequest();
        sms.setPhone("+15550100077");
        assertEquals(0, c.smsLoginSendCode(sms, http("192.0.2.2")).get("code"));
        assertEquals(0, phoneCode("+15550100077", sentCodes.get("+15550100077"), "192.0.2.2").get("code"));
        for (int i = 0; i < 25; i++) mailCode("other@example.test", "000000", "198.18.1." + i);
        var mail = new AuthController.MailLoginRequest();
        mail.setEmail("other@example.test");
        assertEquals(0, c.mailLoginSendCode(mail, http("192.0.2.2")).get("code"));
        assertEquals(0, mailCode("other@example.test", sentCodes.get("other@example.test"), "192.0.2.2").get("code"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFixedCodeWorksForEverySpellingOfTheReviewIdentity(boolean officialPasswordOnly) {
        ReflectionTestUtils.setField(c, "officialPasswordLoginRequired", officialPasswordOnly);
        for (String phone : List.of(REVIEW_PHONE, "+86" + REVIEW_PHONE, "+86 138 0000 0001", "138-0000-0001",
                "(138) 0000-0001", " (+86) 138-0000 0001 ")) {
            assertEquals(0, phoneCode(phone, REVIEW_CODE, "192.0.2.3").get("code"), phone);
        }
        for (String email : List.of(REVIEW_MAIL, "Review.Er@Example.TEST", " " + REVIEW_MAIL + " ")) {
            assertEquals(0, mailCode(email, REVIEW_CODE, "192.0.2.3").get("code"), email);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFixedCodeWorksForNoOtherIdentity(boolean officialPasswordOnly) {
        ReflectionTestUtils.setField(c, "officialPasswordLoginRequired", officialPasswordOnly);
        int n = 0;
        for (String phone : List.of(
                "+" + REVIEW_PHONE, "+1" + REVIEW_PHONE, "+852" + REVIEW_PHONE, "+86+1" + REVIEW_PHONE,   // 国家码不同
                "86" + REVIEW_PHONE, "0086" + REVIEW_PHONE, "0" + REVIEW_PHONE,                         // 前缀不同
                "13800000002", "13800000011", "23800000001", "1380000001", "138000000011",               // 差一位、少一位、多一位
                "138.0000.0001", "138_0000_0001", "138/0000/0001", "138,0000,0001", "+86-138 0000 0002", // 其他分隔符
                REVIEW_PHONE + "," + REVIEW_MAIL, REVIEW_PHONE + "@example.test", "１３８００００００００１", "")) {
            assertEquals(1, phoneCode(phone, REVIEW_CODE, "192.0.3." + n++).get("code"), phone);
        }
        for (String email : List.of("reviewer@example.test", "review.er+1@example.test", "review+er@example.test",
                "r.eview.er@example.test", "review.er@example.test.cn", "review.er@sub.example.test",
                "xreview.er@example.test", "review.er@example.tes", REVIEW_PHONE + "," + REVIEW_MAIL, "")) {
            assertEquals(1, mailCode(email, REVIEW_CODE, "192.0.3." + n++).get("code"), email);
        }
    }

    // ==================== 工具 ====================

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> reply) {
        assertEquals(0, reply.get("code"), String.valueOf(reply));
        return (Map<String, Object>) reply.get("data");
    }

    private static MockHttpServletRequest http(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T zh(java.util.function.Supplier<T> body) {
        return AppLanguageScope.call("zh-CN", body);
    }

    /** {@value #REQUESTS} 个线程同时出发。 */
    private static List<Map<String, Object>> burst(IntFunction<Map<String, Object>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        try {
            CyclicBarrier start = new CyclicBarrier(REQUESTS);
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < REQUESTS; i++) {
                int k = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return zh(() -> call.apply(k));
                }));
            }
            List<Map<String, Object>> replies = new ArrayList<>();
            for (var f : futures) replies.add(f.get(60, TimeUnit.SECONDS));
            return replies;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void within(String what, int compared) {
        assertEquals(LIMIT, compared, what);
    }
}
