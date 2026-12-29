// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.DroppedAccountBinding;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.MobileProjectDir;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.DroppedAccountBindingRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.BalanceResult;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileBillingService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * 官网注销通知与并发改绑、晚到自愈之间的先后（dev-board#2701 复审第 3 轮）。
 * 先后靠数据库行锁本身排：一方持锁，等到另一方确实卡在这把锁上（H2 会话的 BLOCKER_ID）或已经跑完，再放行。不靠 sleep。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-closure-race;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class AccountClosureRaceTest {

    private static final AtomicLong SEQ = new AtomicLong();

    @Autowired SignInChangeService changes;
    @Autowired MobileBillingService billing;
    @Autowired UserActivityLogService activity;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @SpyBean DroppedAccountBindingRepository droppedBindings;
    @Autowired MobileDeviceStateRepository deviceStates;
    @Autowired MobileProjectDirRepository projectDirs;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;
    @MockBean MobileBillingClient website;

    @TempDir static Path root;

    private final List<SignInChange> list = new CopyOnWriteArrayList<>();
    private volatile long last;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void website() {
        last = SEQ.get();
        when(website.signInChanges(anyLong())).thenAnswer(i -> new SignInChanges(
                list.stream().filter(c -> c.id() > (long) i.getArgument(0)).toList(), last));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
    }

    /**
     * P1：旧账户的注销通知已在处理，等着这个人的账号行锁；锁里的那一方把他改绑到新账户并提交。
     * 通知拿到锁后必须看到新绑定，只丢留底，账号与新绑定都留着。
     */
    @Test
    void aRebindCommittedWhileTheOldNoticeWaitsForTheLockSurvives() throws Exception {
        Person p = healed(person());
        String fresh = "acc-new-" + SEQ.incrementAndGet();
        rebindsTo(p, fresh);
        close(p);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread notice = new Thread(() -> run(failure, changes::catchUp), "closure-notice");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            entityManager.find(User.class, p.id, LockModeType.PESSIMISTIC_WRITE);
            long me = jdbc.queryForObject("select session_id()", Long.class);
            notice.start();
            awaitTrue(() -> blockedBy(me) > 0, "the notice waits for the account row lock");
            assertEquals(1L, billing.balance(p.id).balanceCents());
        });
        notice.join(60_000);
        assertNull(failure.get(), () -> String.valueOf(failure.get()));

        assertTrue(users.existsById(p.id), "app_users");
        assertEquals(p.id, bindings.findByExternalAccountId(fresh).orElseThrow().getUserId());
        assertEquals(2, rows("mobile_device_state", p));
        assertEquals(1, rows("mobile_project_dir", p));
        assertEquals(List.of("OPEN_FILE"), activityOf(p));
        assertTrue(droppedBindings.findByExternalAccountId(p.account).isEmpty(), "the copy for the closed account is gone");
    }

    /** P1 反向：注销先拿到锁、删掉账号；等在锁后的改绑不能给已删的账号留下一条绑定。 */
    @Test
    void aRebindWaitingBehindTheClosureLeavesNoBindingForTheDeletedUser() throws Exception {
        Person p = healed(person());
        String fresh = "acc-new-" + SEQ.incrementAndGet();
        rebindsTo(p, fresh);
        close(p);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread rebind = new Thread(() -> run(failure, () -> billing.balance(p.id)), "rebind");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            changes.catchUp();
            assertFalse(users.existsById(p.id));
            long me = jdbc.queryForObject("select session_id()", Long.class);
            rebind.start();
            awaitTrue(() -> !rebind.isAlive() || blockedBy(me) > 0, "the rebind finished or waits for the lock");
        });
        rebind.join(60_000);
        assertFalse(rebind.isAlive());

        assertFalse(users.existsById(p.id));
        assertEquals(0, rows("account_binding", p), "no binding left for the deleted user");
        assertTrue(bindings.findByExternalAccountId(fresh).isEmpty());
    }

    /**
     * P2：余额请求正要自愈（已读到绑定，还没留底），注销通知插进来把账号删光。
     * 自愈晚到时不能再留一份指向已删账号的底。
     */
    @Test
    void aLateHealAfterTheClosureLeavesNoCopy() throws Exception {
        Person p = person();
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none")).when(website).balance(p.account);
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none"))
                .when(website).resolveAccountId(eq(p.phone), any(), anyBoolean());

        AtomicBoolean hooked = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread notice = new Thread(() -> run(failure, changes::catchUp), "closure-notice");
        Thread healer = Thread.currentThread();
        doAnswer(inv -> {
            if (Thread.currentThread() == healer && p.account.equals(inv.getArgument(0)) && hooked.compareAndSet(false, true)) {
                close(p);
                notice.start();
                awaitTrue(() -> !notice.isAlive() || blockedSessions() > 0, "the notice finished or waits for the lock");
            }
            return copyOf(inv.getArgument(0));
        }).when(droppedBindings).findByExternalAccountId(anyString());

        Throwable thrown = assertThrows(RuntimeException.class, () -> billing.balance(p.id));
        assertFalse(thrown instanceof org.mockito.exceptions.base.MockitoException, () -> String.valueOf(thrown));
        assertTrue(hooked.get(), "the heal reached the copy step");
        notice.join(60_000);
        assertNull(failure.get(), () -> String.valueOf(failure.get()));

        assertFalse(users.existsById(p.id), "app_users");
        assertEquals(0, rows("account_binding", p));
        assertEquals(0L, jdbc.queryForObject("select count(*) from dropped_account_binding where user_id = ?", Long.class, p.id),
                "no copy points at the deleted user");
    }

    /** P2：留底指向的账号已经不在了，注销通知到时把这份孤儿底也清掉。 */
    @Test
    void aNoticeClearsACopyWhoseUserIsAlreadyGone() {
        long gone = 9_000_000L + SEQ.incrementAndGet();
        String account = "acc-orphan-" + gone;
        DroppedAccountBinding copy = new DroppedAccountBinding();
        copy.setExternalAccountId(account);
        copy.setUserId(gone);
        copy.setDroppedAt(LocalDateTime.now());
        droppedBindings.saveAndFlush(copy);
        assertFalse(users.existsById(gone));

        last = SEQ.incrementAndGet();
        list.add(new SignInChange(last, account, true, Instant.now(), List.of(), true));
        changes.catchUp();

        assertTrue(droppedBindings.findByExternalAccountId(account).isEmpty());
    }

    /**
     * 复审第 4 轮 F2：同一个人两次并发首调，官网按手机号先后解析到两个不同的官网账户。
     * 账号行锁里后到的一方要看到先到的那条绑定、沿用它，库里只能有一条这个人的当前绑定，两边都不报错。
     */
    @Test
    void twoResolvedAccountsRacingForOnePersonLeaveOneBinding() throws Exception {
        Person p = unbound(person());
        String x = "acc-x-" + SEQ.incrementAndGet();
        String y = "acc-y-" + SEQ.incrementAndGet();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch bothResolving = new java.util.concurrent.CountDownLatch(2);
        doAnswer(inv -> {
            String account = calls.getAndIncrement() == 0 ? x : y;
            bothResolving.countDown();
            assertTrue(bothResolving.await(30, java.util.concurrent.TimeUnit.SECONDS), "both requests resolve at once");
            return account;
        }).when(website).resolveAccountId(eq(p.phone), any(), anyBoolean());
        doReturn(new BalanceResult(1L, "CNY", null)).when(website).balance(x);
        doReturn(new BalanceResult(1L, "CNY", null)).when(website).balance(y);

        AtomicReference<Throwable> first = new AtomicReference<>();
        AtomicReference<Throwable> second = new AtomicReference<>();
        Thread a = new Thread(() -> run(first, () -> billing.balance(p.id)), "first-resolve");
        Thread b = new Thread(() -> run(second, () -> billing.balance(p.id)), "second-resolve");
        a.start();
        b.start();
        a.join(60_000);
        b.join(60_000);

        assertNull(first.get(), () -> String.valueOf(first.get()));
        assertNull(second.get(), () -> String.valueOf(second.get()));
        assertEquals(2, calls.get(), "both requests went to the website");
        assertEquals(1, rows("account_binding", p), "one current binding per person");
    }

    /**
     * 复审第 4 轮 F2：存量数据里一个人挂着两条绑定，其中一个官网账户注销。
     * 不能删这个人（他还在用另一个），也不能让这条通知一直抛错把队列卡住：游标要走过去。
     */
    @Test
    void aClosureForOneOfTwoLegacyBindingsKeepsThePersonAndMovesTheQueue() {
        Person p = person();
        String other = "acc-other-" + SEQ.incrementAndGet();
        jdbc.update("insert into account_binding (external_account_id, user_id, created_at) values (?, ?, ?)",
                other, p.id, LocalDateTime.now());
        assertEquals(2, rows("account_binding", p));
        close(p);

        assertDoesNotThrow(changes::catchUp);

        assertEquals(String.valueOf(last), cursor(), "the queue moved past the notice");
        assertTrue(users.existsById(p.id), "the person still uses the other account");
        assertTrue(bindings.findByExternalAccountId(other).isPresent());
        assertTrue(bindings.findByExternalAccountId(p.account).isEmpty(), "the closed account's binding is gone");
    }

    /**
     * 复审第 4 轮 F3：注销通知所在的持久化上下文里早已托管着这条绑定（user_id = U），
     * 等账号行锁期间另一方把它改绑给 N 并提交。拿到锁后必须按库里当前值看出归属变了：
     * 这一轮不删 U、游标不动；下一轮按新归属处理，删 N、留 U。
     */
    @Test
    void aBindingMovedToAnotherUserInsideTheSamePersistenceContextIsNotDeletedUnderTheOldOwner() throws Exception {
        Person p = person();
        Person n = unbound(person());
        close(p);
        String before = cursor();

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread notice = new Thread(() -> run(failure, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            // 先把绑定读进这个持久化上下文，catchUp 的事务加入这里，共用同一份托管实体
            assertEquals(p.id, bindings.findByExternalAccountId(p.account).orElseThrow().getUserId());
            changes.catchUp();
        })), "closure-notice");
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            entityManager.find(User.class, p.id, LockModeType.PESSIMISTIC_WRITE);
            long me = jdbc.queryForObject("select session_id()", Long.class);
            notice.start();
            awaitTrue(() -> blockedBy(me) > 0, "the notice waits for the account row lock");
            jdbc.update("update account_binding set user_id = ? where external_account_id = ?", n.id, p.account);
        });
        notice.join(60_000);
        assertFalse(notice.isAlive());

        assertNotNull(failure.get(), "the notice must not act on the stale owner");
        assertTrue(users.existsById(p.id), "the old owner is not deleted");
        assertTrue(users.existsById(n.id));
        assertEquals(before, cursor(), "the notice is retried next round");

        changes.catchUp();
        assertTrue(users.existsById(p.id), "the old owner stays");
        assertFalse(users.existsById(n.id), "the current owner of the closed account is deleted");
        assertEquals(String.valueOf(last), cursor());
    }

    // ---------- 造数 ----------

    private record Person(Long id, String account, String phone) {}

    private Person person() {
        long n = SEQ.incrementAndGet();
        User user = new User();
        user.setUsername("racing-" + n);
        user.setPassword("x");
        user.setDisplayName("u" + n);
        user.setRole("USER");
        user.setPhone("138" + String.format("%08d", n));
        Long id = users.saveAndFlush(user).getId();
        AccountBinding binding = new AccountBinding();
        binding.setExternalAccountId("acc-r" + n);
        binding.setUserId(id);
        binding.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(binding);
        activity.logActivity(id, "OPEN_FILE", null, "a", 1L, "{}", null);
        for (String device : List.of("phone", "pad")) {
            MobileDeviceState state = new MobileDeviceState();
            state.setUserId(id);
            state.setDeviceId(device);
            state.setLastSeenAt(LocalDateTime.now());
            deviceStates.saveAndFlush(state);
        }
        MobileProjectDir dir = new MobileProjectDir();
        dir.setUserId(id);
        dir.setDeviceId("desktop");
        dir.setProjectKey("k" + id);
        dir.setName("matter");
        dir.setUpdatedAt(LocalDateTime.now());
        projectDirs.saveAndFlush(dir);
        return new Person(id, "acc-r" + n, user.getPhone());
    }

    /** 删掉 person() 建的那条绑定：一个有手机号、还没关联官网账户的人。 */
    private Person unbound(Person p) {
        jdbc.update("delete from account_binding where user_id = ?", p.id);
        return p;
    }

    private String cursor() {
        List<String> v = jdbc.queryForList("select value from system_setting where config_key = ?", String.class,
                SignInChangeService.CURSOR);
        return v.isEmpty() ? "0" : v.get(0);
    }

    /** 余额请求遇到官网 NOT_FOUND，自愈清掉绑定、留下底。 */
    private Person healed(Person p) {
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none")).when(website).balance(p.account);
        doThrow(new MobileBillingException(MobileBillingKind.NOT_FOUND, "none"))
                .when(website).resolveAccountId(eq(p.phone), any(), anyBoolean());
        assertThrows(RuntimeException.class, () -> billing.balance(p.id));
        assertTrue(bindings.findByUserId(p.id).isEmpty());
        assertTrue(droppedBindings.findByExternalAccountId(p.account).isPresent());
        return p;
    }

    /** 此后再查余额，官网按这个人的手机号解析到新账户。 */
    private void rebindsTo(Person p, String fresh) {
        doReturn(fresh).when(website).resolveAccountId(eq(p.phone), any(), anyBoolean());
        doReturn(new BalanceResult(1L, "CNY", null)).when(website).balance(fresh);
    }

    private void close(Person p) {
        last = SEQ.incrementAndGet();
        list.add(new SignInChange(last, p.account, true, Instant.now(), List.of(), true));
    }

    /** 存根里查留底：SpyBean 包的是 JDK 代理，callRealMethod 走不通，只能自己读。 */
    private java.util.Optional<DroppedAccountBinding> copyOf(String account) {
        List<Long> ids = jdbc.queryForList("select id from dropped_account_binding where external_account_id = ?", Long.class, account);
        return ids.isEmpty() ? java.util.Optional.empty()
                : java.util.Optional.ofNullable(entityManager.find(DroppedAccountBinding.class, ids.get(0)));
    }

    private long blockedBy(long session) {
        return jdbc.queryForObject("select count(*) from information_schema.sessions where blocker_id = ?", Long.class, session);
    }

    private long blockedSessions() {
        return jdbc.queryForObject("select count(*) from information_schema.sessions where blocker_id is not null", Long.class);
    }

    private static void awaitTrue(BooleanSupplier condition, String what) {
        long until = System.nanoTime() + 30_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) fail("timed out: " + what);
            Thread.onSpinWait();
        }
    }

    private static void run(AtomicReference<Throwable> failure, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            failure.set(t);
        }
    }

    private List<String> activityOf(Person p) {
        return jdbc.queryForList("select action_type from user_activity_log where user_id = ?", String.class, p.id).stream().sorted().toList();
    }

    private long rows(String table, Person p) {
        return jdbc.queryForObject("select count(*) from " + table + " where user_id = ?", Long.class, p.id);
    }
}
