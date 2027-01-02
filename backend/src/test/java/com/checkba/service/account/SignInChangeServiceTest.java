// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.DeviceToken;
import com.checkba.model.entity.MobileCalendarPushDevice;
import com.checkba.model.entity.PlatformAiKey;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserSession;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.DeviceTokenRepository;
import com.checkba.repository.MobileCalendarDeliveryRepository;
import com.checkba.repository.MobileCalendarPushDeviceRepository;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.repository.SystemSettingRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserService;
import com.checkba.service.ai.PlatformAiKeyService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.AccountKeyRef;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.service.mobile.MobileBillingKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 官网登录变更 → 本服务器登录状态（dev-board#2322），在真库（内存 H2）上跑完整的读取 / 删除 / 进度。 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:sign-in-change-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class SignInChangeServiceTest {

    private static final long OWNER = 7L;
    private static final long OTHER = 8L;

    @Autowired private DeviceTokenRepository tokenRepository;
    @Autowired private UserSessionRepository sessions;
    @Autowired private PlatformAiKeyRepository aiKeys;
    @Autowired private MobileCalendarPushDeviceRepository pushDevices;
    @Autowired private MobileCalendarDeliveryRepository deliveries;
    @Autowired private AccountBindingRepository bindings;
    @Autowired private SystemSettingRepository settingRepository;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private com.checkba.repository.UserCrossBorderConsentRepository consents;
    @Autowired private com.checkba.repository.UserCrossBorderConsentRecordRepository consentRecords;
    @Autowired private jakarta.persistence.EntityManager entityManager;
    @Autowired private javax.sql.DataSource dataSource;
    @Autowired private com.checkba.repository.AddinGitRepoLinkRepository gitRepoLinks;

    /** 官网那份清单；offline = 官网连不上。 */
    private final List<SignInChange> list = new ArrayList<>();
    private boolean offline;

    private final AccountDeletionService accounts = mock(AccountDeletionService.class);
    private DeviceTokenService tokens;
    private AwdkLoginService login;
    private SignInChangeService service;
    private SystemSettingService settings;
    private Runnable duringSignIn = () -> { };

    @BeforeEach
    void setUp() {
        for (var repository : List.of(tokenRepository, sessions, aiKeys, pushDevices, deliveries, bindings, settingRepository)) {
            repository.deleteAll();
        }
        bind("acc-owner", OWNER);
        bind("acc-other", OTHER);
        tokens = new DeviceTokenService(tokenRepository);
        settings = new SystemSettingService(settingRepository);
        UserService users = mock(UserService.class);
        when(users.getUserById(anyLong())).thenAnswer(i -> {
            User u = new User();
            u.setId(i.getArgument(0));
            return u;
        });
        when(users.refreshDisplayNameFromWebsite(any(), any())).thenAnswer(i -> i.getArgument(0));
        PlatformAiKeyService ai = mock(PlatformAiKeyService.class);
        doAnswer(i -> { duringSignIn.run(); return null; }).when(ai).tryProvision(any(), anyString());
        login = new AwdkLoginService(true, "https://www.aiworkdeck.com",
                (method, url, key, body) -> new AccountTransport.Reply(200, "{\"accountId\":\"acc-owner\"}"),
                bindings, users, tokens, ai, new RelayClientSigner("", false));
        MobileBillingClient website = mock(MobileBillingClient.class);
        when(website.signInChanges(anyLong())).thenAnswer(i -> {
            if (offline) throw new MobileBillingException(MobileBillingKind.UNAVAILABLE, "down");
            long after = i.getArgument(0);
            return new SignInChanges(list.stream().filter(c -> c.id() > after).toList(),
                    list.stream().mapToLong(SignInChange::id).max().orElse(0));
        });
        service = new SignInChangeService(website, settings, login, bindings, tokens, sessions, aiKeys,
                pushDevices, deliveries, accounts, transactions);
        consents.deleteAll();
        consentRecords.deleteAll();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "consentRecords", new com.checkba.service.ai.CrossBorderConsentRecordService(
                consentRecords, consents, bindings, settings, entityManager, transactions));
        gitRepoLinks.deleteAll();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "gitRepoLinks", gitRepoLinks);
    }

    @Test
    void passwordChangeEndsEverySignInOfThatAccountOnly() {
        String phone = login.login("awdk_phone", "iPhone").token();
        String word = login.login("awdk_word", "Word").token();
        String older = tokens.issue(OWNER, "signed in before key hashes existed").plaintext();
        String stranger = tokens.issue(OTHER, "someone else").plaintext();
        session(OWNER, "own");
        session(OTHER, "theirs");
        aiKey(OWNER);
        push(OWNER);
        push(OTHER);

        list.add(everything(1, "awdk_phone", "awdk_word"));
        service.poll();

        assertNull(tokens.resolve(phone));
        assertNull(tokens.resolve(word));
        assertNull(tokens.resolve(older));
        assertTrue(sessions.findByTokenHash("own").isEmpty());
        assertTrue(aiKeys.findByUserId(OWNER).isEmpty());
        assertNotNull(tokens.resolve(stranger));
        assertTrue(sessions.findByTokenHash("theirs").isPresent());
        assertEquals(List.of(OTHER), pushDevices.findAll().stream().map(MobileCalendarPushDevice::getUserId).toList());
    }

    @Test
    void signInAfterThePasswordChangeStaysEvenWhenTheListIsReadLateOrTwice() throws Exception {
        String before = login.login("awdk_old", null).token();
        list.add(everything(1, "awdk_old"));
        Thread.sleep(5);
        String after = login.login("awdk_new", null).token();
        session(OWNER, "new");
        aiKey(OWNER);

        service.poll();
        settings.set(SignInChangeService.CURSOR, "0");
        service.poll();

        assertNull(tokens.resolve(before));
        assertNotNull(tokens.resolve(after));
        assertTrue(sessions.findByTokenHash("new").isPresent());
        assertTrue(aiKeys.findByUserId(OWNER).isPresent());
    }

    @Test
    void removingOneDeviceEndsOnlyThatSignIn() {
        String phone = login.login("awdk_phone", "iPhone").token();
        String word = login.login("awdk_word", "Word").token();
        list.add(new SignInChange(1, "acc-owner", false, Instant.now(), List.of(key("awdk_phone", Instant.now()))));
        service.poll();
        assertNull(tokens.resolve(phone));
        assertNotNull(tokens.resolve(word));
    }

    @Test
    void resolveRejectsSignOutAndLegacyRevokedTokensWithoutWaitingForPollAndPreservesRows() {
        service.setResolveSyncIntervalMs(0);
        String active = login.login("awdk_laptop", "MacBook").token();
        String untouched = login.login("awdk_phone", "iPhone").token();
        Instant legacyKeyTime = Instant.now().minusSeconds(86_400);
        String legacy = oldToken(legacyKeyTime.plusSeconds(3));

        assertNotNull(tokens.resolve(active));
        assertNotNull(tokens.resolve(legacy));
        LocalDateTime activeLastUsed = tokenRepository.findAll().stream()
                .filter(t -> "MacBook".equals(t.getName())).findFirst().orElseThrow().getLastUsedAt();
        LocalDateTime legacyLastUsed = tokenRepository.findAll().stream()
                .filter(t -> "old".equals(t.getName())).findFirst().orElseThrow().getLastUsedAt();

        // 不调用 service.poll()：仅往官网变更清单写入退出与无指纹老令牌撤销，验证 resolve() 直接同步拒认
        list.add(new SignInChange(1, "acc-owner", false, Instant.now(), List.of(key("awdk_laptop", Instant.now()))));
        list.add(new SignInChange(2, "acc-owner", false, Instant.now(), List.of(key("awdk_legacy", legacyKeyTime))));

        assertNull(tokens.resolve(active));
        assertNull(tokens.resolve(legacy));
        assertNotNull(tokens.resolve(untouched));

        DeviceToken activeRow = tokenRepository.findAll().stream()
                .filter(t -> "MacBook".equals(t.getName())).findFirst().orElseThrow();
        DeviceToken legacyRow = tokenRepository.findAll().stream()
                .filter(t -> "old".equals(t.getName())).findFirst().orElseThrow();
        assertNotNull(activeRow.getRevokedAt(), "软撤销应保留行以备取证");
        assertNotNull(legacyRow.getRevokedAt(), "无指纹老令牌软撤销同样保留行以备取证");
        assertEquals(activeLastUsed, activeRow.getLastUsedAt(), "已撤销令牌不更新 lastUsedAt");
        assertEquals(legacyLastUsed, legacyRow.getLastUsedAt(), "已撤销无指纹老令牌不更新 lastUsedAt");
    }

    @Test
    void resolveInRealJpaContextDoesNotOverwriteRevokedAtOrTouchLastUsedWhenConcurrentlyRevoked() {
        // P0 #1 真实 JPA 回归：并发撤销写库后，resolve 走 detach + 条件 UPDATE，绝不把 revoked_at 抹回 NULL 或改写 last_used_at。
        org.springframework.test.util.ReflectionTestUtils.setField(tokens, "entityManager", entityManager);
        String plaintext = login.login("awdk_osiv", "OsivMac").token();
        assertNotNull(tokens.resolve(plaintext));

        DeviceToken row = tokenRepository.findAll().stream()
                .filter(t -> "OsivMac".equals(t.getName())).findFirst().orElseThrow();
        LocalDateTime oldLastUsed = row.getLastUsedAt().minusMinutes(5);
        LocalDateTime revokedAt = LocalDateTime.now().withNano(0);
        // 用独立 SQL 模拟另一线程提交了软撤销，且把 last_used_at 拨出 1 分钟节流窗
        new org.springframework.jdbc.core.JdbcTemplate(dataSource).update(
                "update device_token set last_used_at = ?, revoked_at = ? where id = ?",
                java.sql.Timestamp.valueOf(oldLastUsed), java.sql.Timestamp.valueOf(revokedAt), row.getId());

        assertNull(tokens.resolve(plaintext), "真实库中已被并发软撤销的令牌必须被拒认");

        DeviceToken after = tokenRepository.findById(row.getId()).orElseThrow();
        assertNotNull(after.getRevokedAt(), "revoked_at 绝不能被 resolve 覆盖回 NULL");
        assertEquals(oldLastUsed.withNano(0), after.getLastUsedAt().withNano(0), "被拒认后绝不能更新 last_used_at");
    }

    @Test
    void removingADeviceSignedInBeforeHashesExistedMatchesByTime() {
        Instant issued = Instant.now().minusSeconds(86_400);
        String phone = oldToken(issued.plusSeconds(3));
        String word = oldToken(issued.plusSeconds(600));
        list.add(new SignInChange(1, "acc-owner", false, Instant.now(), List.of(key("awdk_phone", issued))));
        service.poll();
        assertNull(tokens.resolve(phone));
        assertNotNull(tokens.resolve(word));
    }

    @Test
    void keepsTryingUntilTheWebsiteAnswersAndThenDoesNotSkipAnything() {
        String phone = login.login("awdk_phone", null).token();
        list.add(everything(1, "awdk_phone"));
        offline = true;
        service.poll();
        service.poll();
        assertNotNull(tokens.resolve(phone));
        offline = false;
        service.poll();
        assertNull(tokens.resolve(phone));
        assertEquals("1", settings.get(SignInChangeService.CURSOR, "0"));
    }

    @Test
    void aFailureHalfWayChangesNothingAndIsRepeated() {
        String phone = login.login("awdk_phone", null).token();
        list.add(everything(1, "awdk_phone"));
        UserSessionRepository broken = mock(UserSessionRepository.class);
        when(broken.deleteByUserIdAndCreatedAtLessThanEqual(any(), any())).thenThrow(new IllegalStateException("db"));
        MobileBillingClient website = mock(MobileBillingClient.class);
        when(website.signInChanges(anyLong())).thenReturn(new SignInChanges(list, 1));
        new SignInChangeService(website, settings, login, bindings, tokens, broken, aiKeys, pushDevices, deliveries, accounts, transactions).poll();
        assertNotNull(tokens.resolve(phone), "rolled back as one unit");
        assertEquals("0", settings.get(SignInChangeService.CURSOR, "0"));
        service.poll();
        assertNull(tokens.resolve(phone));
    }

    @Test
    void aSignInAlreadyUnderWayDoesNotSurvive() throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        duringSignIn = () -> {
            checked.countDown();
            try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        };
        CompletableFuture<String> signIn = CompletableFuture.supplyAsync(() -> login.login("awdk_phone", null).token());
        assertTrue(checked.await(10, TimeUnit.SECONDS)); // the website already accepted the key
        list.add(new SignInChange(1, "acc-owner", true, Instant.now(), List.of(key("awdk_phone", Instant.now()))));
        CompletableFuture<Void> poll = CompletableFuture.runAsync(service::poll);
        Thread.sleep(200);
        go.countDown();
        poll.get(10, TimeUnit.SECONDS);
        assertNull(tokens.resolve(signIn.get(10, TimeUnit.SECONDS)));
    }

    @Test
    void startsOverWhenTheWebsiteListWentBackwards() {
        settings.set(SignInChangeService.CURSOR, "50");
        String phone = login.login("awdk_phone", null).token();
        list.add(everything(1, "awdk_phone"));
        service.poll();
        assertNull(tokens.resolve(phone));
        assertEquals("1", settings.get(SignInChangeService.CURSOR, "0"));
    }

    @Test
    void anAccountUnknownHereIsPassedOver() {
        list.add(new SignInChange(1, "acc-elsewhere", true, Instant.now(), List.of()));
        list.add(everything(2));
        service.poll();
        assertEquals("2", settings.get(SignInChangeService.CURSOR, "0"));
    }

    /** 全账户变更，带上到那一刻为止已失效的 Key（官网会列出全部）。 */
    @Test
    void aNewSignInSurvivesEvenWhenTheWebsiteClockIsAhead() {
        String old = login.login("awdk_old", null).token();
        String fresh = login.login("awdk_new", null).token();
        list.add(new SignInChange(1, "acc-owner", true, Instant.now().plusSeconds(3600), List.of(key("awdk_old", Instant.now()))));
        service.poll();
        assertNull(tokens.resolve(old));
        assertNotNull(tokens.resolve(fresh), "decided by the website's key list, not by comparing two clocks");
    }

    @Test
    void anAccountLinkedLaterStillGetsTheChangesItMissed() {
        service.poll(); // first run notes the time
        String older = tokens.issue(9L, "phone user from before the link").plaintext();
        list.add(new SignInChange(1, "acc-later", true, Instant.now(), List.of()));
        service.poll();
        assertNotNull(tokens.resolve(older), "nobody is linked to that account yet");
        bind("acc-later", 9L);
        service.poll();
        assertNull(tokens.resolve(older));
        assertEquals("1", settings.get(SignInChangeService.CURSOR, "0"));
    }

    @Test
    void aDeletedAccountLosesEverySignInWhateverItsAge() {
        String phone = login.login("awdk_phone", "iPhone").token();
        String older = tokens.issue(OWNER, "signed in before key hashes existed").plaintext();
        String stranger = tokens.issue(OTHER, "someone else").plaintext();
        session(OWNER, "own");
        aiKey(OWNER);
        push(OWNER);
        Instant before = Instant.now().minusSeconds(3600); // even with the website clock far behind
        list.add(new SignInChange(1, "acc-owner", true, before, List.of(), true));
        service.poll();
        assertNull(tokens.resolve(phone));
        assertNull(tokens.resolve(older));
        assertTrue(sessions.findByTokenHash("own").isEmpty());
        verify(accounts).deleteClosedOnWebsite(OWNER); // what it deletes: AccountClosureTest
        verifyNoMoreInteractions(accounts);
        assertTrue(pushDevices.findAll().stream().noneMatch(d -> d.getUserId() == OWNER));
        assertNotNull(tokens.resolve(stranger));
    }

    /** dev-board#2650: closed on the website, so the three years start here too; otherwise the records would never be deleted. */
    @Test
    void aDeletedAccountStartsTheRetentionOfItsConsentRecords() {
        for (long user : new long[]{OWNER, OTHER})
            consentRecords.save(new com.checkba.model.entity.UserCrossBorderConsentRecord(user, null, "yes", Instant.now(), Instant.now(), "2026-10-29", "live"));
        list.add(everything(1));
        service.poll();
        assertTrue(consentRecords.findAll().stream().allMatch(r -> r.getClosedAt() == null), "signing out everywhere closes nothing");
        list.add(new SignInChange(2, "acc-owner", true, Instant.now(), List.of(), true));
        service.poll();
        var closed = consentRecords.findByUserIdOrderByAnsweredAt(OWNER).get(0);
        assertNotNull(closed.getClosedAt());
        assertEquals("acc-owner", closed.getAccountId());
        assertNull(consentRecords.findByUserIdOrderByAnsweredAt(OTHER).get(0).getClosedAt());
    }

    /** #2574 runs some days without the history: an answer from then, and an account closed before the history existed. */
    @Test
    void anAccountClosedBeforeTheHistoryExistedIsCaughtUpOnceWithItsRealClosingTime() {
        Instant answered = Instant.parse("2026-12-26T08:00:00Z"), closed = Instant.parse("2026-12-27T08:00:00Z");
        for (long user : new long[]{OWNER, OTHER})
            new org.springframework.jdbc.core.JdbcTemplate(dataSource).update("insert into user_cross_border_consent (user_id, site, notice_version, consent_at) values (?, 'cn', '2026-10-29', ?)", user, java.sql.Timestamp.from(answered));
        list.add(new SignInChange(1, "acc-owner", true, closed, List.of(), true));
        settings.set(SignInChangeService.CURSOR, "1");   // the notice was handled by the version without the history
        offline = true;
        service.poll();
        assertNull(settings.get(SignInChangeService.CONSENTS_CLOSED, null), "tried again when the website answers");
        offline = false;
        service.poll();
        var record = consentRecords.findByUserIdOrderByAnsweredAt(OWNER);
        assertEquals(1, record.size());
        assertEquals("yes backfill", record.get(0).getAnswer() + " " + record.get(0).getKind());
        assertEquals(answered, record.get(0).getAnsweredAt());
        assertEquals(closed, record.get(0).getClosedAt());
        assertTrue(consentRecords.findByUserIdOrderByAnsweredAt(OTHER).isEmpty());
        assertEquals("1", settings.get(SignInChangeService.CONSENTS_CLOSED, null));
        service.poll();
        assertEquals(1, consentRecords.count());
    }

    /** Closing the account on the website does not delete the data here; the access tokens must not stay. */
    @Test
    void aDeletedAccountLosesItsGitLinksAndNobodyElseDoes() {
        gitLink(OWNER, 1L);
        gitLink(OWNER, 2L);
        gitLink(OTHER, 1L);
        list.add(everything(1));
        service.poll();
        assertEquals(3, gitRepoLinks.count(), "signing out everywhere keeps them");
        list.add(new SignInChange(2, "acc-owner", true, Instant.now(), List.of(), true));
        service.poll();
        assertEquals(List.of(OTHER), gitRepoLinks.findAll().stream().map(l -> l.getUserId()).toList());
        assertTrue(bindings.closedOnWebsite(OWNER), "a request still on its way must not store anything any more");
        assertFalse(bindings.closedOnWebsite(OTHER));
    }

    // ---------- dev-board#2970: the list of closed accounts, for notices missed while this server was away ----------

    private static final Instant NOON = Instant.parse("2026-12-20T12:00:00Z");
    private final List<String> asked = new ArrayList<>();

    /** The website's list, two per page. */
    private SignInChangeService reading(MobileBillingClient.ClosedAccount... closed) {
        MobileBillingClient website = mock(MobileBillingClient.class);
        when(website.closedAccounts(any(), any())).thenAnswer(i -> {
            Instant since = i.getArgument(0);
            String after = i.getArgument(1);
            asked.add(since + " " + after);
            if (offline) throw new MobileBillingException(MobileBillingKind.UNAVAILABLE, "down");
            var rows = java.util.Arrays.stream(closed).filter(a -> since == null || a.closedAt().isAfter(since)
                    || a.closedAt().equals(since) && (after == null || a.accountId().compareTo(after) > 0)).toList();
            return new MobileBillingClient.ClosedAccounts(rows.stream().limit(2).toList(), rows.size() > 2);
        });
        var service = listReader(website);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "closedListOn", true);
        return service;
    }

    @Test
    void theClosedListIsNotReadUnlessSwitchedOn() {
        var service = reading(new MobileBillingClient.ClosedAccount("acc-owner", NOON));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "closedListOn", false);
        service.pollClosedAccounts();
        assertEquals(List.of(), asked);
        verifyNoInteractions(accounts);
    }

    @Test
    void theClosedListIsReadToTheEndAndThenOnlyFromADayBeforeTheLastOne() {
        var closed = new MobileBillingClient.ClosedAccount[]{new MobileBillingClient.ClosedAccount("a", NOON), new MobileBillingClient.ClosedAccount("b", NOON),
                new MobileBillingClient.ClosedAccount("c", NOON), new MobileBillingClient.ClosedAccount("acc-owner", NOON.plusSeconds(7200))};
        reading(closed).pollClosedAccounts();
        assertEquals(List.of("null null", NOON + " b"), asked);
        verify(accounts).deleteClosedOnWebsite(OWNER);
        verifyNoMoreInteractions(accounts);
        asked.clear();
        reading(closed).pollClosedAccounts();
        assertEquals(NOON.plusSeconds(7200).minus(java.time.Duration.ofDays(1)) + " null", asked.get(0));
    }

    @Test
    void aClosedAccountThatCouldNotBeDeletedIsTriedAgain() {
        doThrow(new IllegalStateException("db")).doNothing().when(accounts).deleteClosedOnWebsite(OWNER);
        var service = reading(new MobileBillingClient.ClosedAccount("acc-owner", NOON));
        String phone = tokens.issue(OWNER, "phone").plaintext();
        service.pollClosedAccounts();
        assertNotNull(tokens.resolve(phone), "rolled back as one unit");
        service.pollClosedAccounts();
        assertNull(tokens.resolve(phone));
        assertEquals(List.of("null null", "null null"), asked, "from the same place, not past it");
    }

    @Test
    void theClosedListWaitsForAWebsiteThatDoesNotAnswerWithoutHoldingUpTheChanges() {
        offline = true;
        reading().pollClosedAccounts();
        offline = false;
        list.add(everything(1));
        service.poll();
        assertEquals("1", settings.get(SignInChangeService.CURSOR, "0"));
        reading(new MobileBillingClient.ClosedAccount("acc-owner", NOON)).pollClosedAccounts();
        verify(accounts).deleteClosedOnWebsite(OWNER);
    }

    @Test
    void aClosedListThatDoesNotMoveForwardIsGivenUp() {
        var a = new MobileBillingClient.ClosedAccount("a", NOON);
        var b = new MobileBillingClient.ClosedAccount("b", NOON);
        for (var second : List.of(b, a, new MobileBillingClient.ClosedAccount("z", NOON.minusSeconds(3600)))) {
            MobileBillingClient website = mock(MobileBillingClient.class);
            when(website.closedAccounts(any(), any()))
                    .thenReturn(new MobileBillingClient.ClosedAccounts(List.of(a, b), true), new MobileBillingClient.ClosedAccounts(List.of(second), true))
                    .thenThrow(new AssertionError("asked for a third page"));
            var service = listReader(website);
            assertThrows(MobileBillingException.class, service::countClosedAccounts);
        }
    }

    @Test
    void anEmptySwitchLeavesTheClosedListOffAndDoesNotStopTheServer() {
        for (String off : new String[]{null, "", "  ", "false"}) assertFalse(startedWith(off), "[" + off + "]");
        assertTrue(startedWith("true"));
        assertThrows(org.springframework.beans.factory.BeanCreationException.class, () -> startedWith("tru"));
    }

    /** Whether a server started with this value of the switch reads the list. */
    private boolean startedWith(String value) {
        MobileBillingClient website = mock(MobileBillingClient.class);
        when(website.closedAccounts(any(), any())).thenReturn(new MobileBillingClient.ClosedAccounts(List.of(), false));
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withPropertyValues("security.awdk-login-enabled=true")
                .withInitializer(context -> { if (value != null) context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("env", java.util.Map.of("account.closed-list-enabled", value))); })
                .withBean(jakarta.persistence.EntityManagerFactory.class, () -> entityManager.getEntityManagerFactory(), d -> d.setDestroyMethodName(""))
                .withBean(SignInChangeService.class, () -> listReader(website))
                .run(context -> {
                    if (context.getStartupFailure() != null) throw context.getStartupFailure();
                    context.getBean(SignInChangeService.class).pollClosedAccounts();
                });
        return !mockingDetails(website).getInvocations().isEmpty();
    }

    private SignInChangeService listReader(MobileBillingClient website) {
        return new SignInChangeService(website, settings, login, bindings, tokens, sessions, aiKeys, pushDevices, deliveries, accounts, transactions);
    }

    @Test
    void deletingByProjectLeavesTheOtherProjects() {
        gitLink(OWNER, 1L);
        gitLink(OTHER, 1L);
        gitLink(OWNER, 2L);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> assertEquals(2, gitRepoLinks.deleteByCloudProjectId(1L)));
        assertEquals(List.of(2L), gitRepoLinks.findAll().stream().map(l -> l.getCloudProjectId()).toList());
    }

    private void gitLink(long user, long project) {
        var link = new com.checkba.model.entity.AddinGitRepoLink();
        link.setUserId(user);
        link.setCloudProjectId(project);
        link.setProvider("github");
        link.setOwner("synthetic");
        link.setRepo("repo");
        link.setBranch("main");
        link.setTokenEnc("synthetic-ciphertext");
        gitRepoLinks.saveAndFlush(link);
    }

    private static SignInChange everything(long id, String... keys) {
        return new SignInChange(id, "acc-owner", true, Instant.now(),
                java.util.Arrays.stream(keys).map(k -> key(k, Instant.now())).toList());
    }

    private static AccountKeyRef key(String plaintext, Instant createdAt) {
        try {
            return new AccountKeyRef(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(plaintext.getBytes(StandardCharsets.UTF_8))), createdAt);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void bind(String accountId, Long userId) {
        AccountBinding b = new AccountBinding();
        b.setExternalAccountId(accountId);
        b.setUserId(userId);
        b.setCreatedAt(LocalDateTime.now());
        b.setLastLoginAt(LocalDateTime.now());
        bindings.save(b);
    }

    private String oldToken(Instant issuedAt) {
        DeviceTokenService.IssuedToken issued = tokens.issue(OWNER, "old");
        DeviceToken t = tokenRepository.findById(issued.id()).orElseThrow();
        t.setCreatedAt(LocalDateTime.ofInstant(issuedAt, ZoneId.systemDefault()));
        tokenRepository.save(t);
        return issued.plaintext();
    }

    private void session(Long userId, String hash) {
        UserSession s = new UserSession();
        s.setUserId(userId);
        s.setTokenHash(hash);
        s.setCreatedAt(LocalDateTime.now());
        s.setLastUsedAt(LocalDateTime.now());
        sessions.save(s);
    }

    private void aiKey(Long userId) {
        PlatformAiKey k = new PlatformAiKey();
        k.setUserId(userId);
        k.setKeyEnc("enc");
        k.setKeyFingerprint("fp");
        k.setFetchedAt(LocalDateTime.now());
        k.setLastVerifiedAt(LocalDateTime.now());
        aiKeys.save(k);
    }

    private void push(Long userId) {
        MobileCalendarPushDevice d = new MobileCalendarPushDevice();
        d.setInstallationId(UUID.randomUUID().toString());
        d.setUserId(userId);
        d.setToken(UUID.randomUUID().toString());
        d.setEnvironment("production");
        d.setRegisteredAt(Instant.now());
        pushDevices.save(d);
    }
}
