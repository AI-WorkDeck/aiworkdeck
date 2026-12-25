// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.model.entity.AccountBinding;
import com.checkba.service.ai.CrossBorderConsentRecordService;
import com.checkba.service.ai.CrossBorderConsentService;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 云端同意要经得起真实数据库：同一个请求里看得见别处的撤回，两个窗格同时点也都成功（dev-board#2650 复核 F1/F7）。 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:user-consent-repo-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UserCrossBorderConsentRepositoryTest {

    @Autowired UserCrossBorderConsentRepository repository;
    @Autowired PlatformTransactionManager transactions;
    @Autowired UserCrossBorderConsentRecordRepository records;
    @Autowired AccountBindingRepository bindings;
    @Autowired UserRepository users;
    @Autowired jakarta.persistence.EntityManager entityManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    private CrossBorderConsentService consent;
    private CrossBorderConsentRecordService log;
    private String hold = "";

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        records.deleteAll();
        bindings.deleteAll();
        jdbc.update("delete from app_users");
        for (long id = 1; id < 120; id++)
            jdbc.update("insert into app_users (id, username, display_name, password, role, subscription_type) values (?, ?, 'u', 'x', 'USER', 'FREE')", id, "u" + id);
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(eq(CrossBorderConsentRecordService.KEY_HOLD), any())).thenAnswer(i -> hold);
        log = new CrossBorderConsentRecordService(records, repository, bindings, settings, entityManager, transactions);
        consent = service(repository);
    }

    private CrossBorderConsentService service(UserCrossBorderConsentRepository consents) {
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        CrossBorderConsentService service = new CrossBorderConsentService(mock(SystemSettingService.class), mock(AccountService.class), site);
        ReflectionTestUtils.setField(service, "userConsents", consents);
        ReflectionTestUtils.setField(service, "consentRecords", log);
        ReflectionTestUtils.setField(service, "transactions", new TransactionTemplate(transactions));
        return service;
    }

    @Test
    @DisplayName("请求进行中，别的窗格撤回了：同一个持久化上下文里的下一次检查就看得见")
    void withdrawalIsSeenInsideAnOpenSession() throws Exception {
        consent.recordForUser(7L);
        new TransactionTemplate(transactions).executeWithoutResult(open -> {
            assertTrue(repository.findById(7L).isPresent());   // the entity is now cached in this session
            assertTrue(consent.hasUserConsent(7L));
            try {
                CompletableFuture.runAsync(() -> consent.withdrawForUser(7L)).get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            assertFalse(consent.hasUserConsent(7L));
        });
        assertNotNull(repository.findById(7L).orElseThrow().getWithdrawnAt());
        consent.recordForUser(7L);
        assertTrue(consent.hasUserConsent(7L));
    }

    @Test
    @DisplayName("没有同意过就说「不」：记下回答，不编造同意时间；之后同意照常")
    void aNoWithoutAnEarlierYes() {
        consent.withdrawForUser(9L);
        assertTrue(repository.saidNo(9L, "cn"));
        assertFalse(repository.saidNo(9L, "other"));
        assertNull(repository.findById(9L).orElseThrow().getConsentAt());
        consent.withdrawForUser(9L);
        log.daily();
        assertEquals(List.of(), history(9), "nothing to prove");
        consent.recordForUser(9L);
        assertTrue(consent.hasUserConsent(9L));
        assertFalse(repository.saidNo(9L, "cn"));
    }

    @Test
    @DisplayName("那一行记的是别的站点（同意或不同意）：这里说「不」照样记下，不借用那边的同意时间")
    void aNoReplacesTheRowOfAnotherSite() {
        repository.insert(11L, "other", CrossBorderConsentService.NOTICE_VERSION, java.time.Instant.now());
        repository.insertNo(12L, "other", CrossBorderConsentService.NOTICE_VERSION, java.time.Instant.now());
        for (long user : new long[]{11L, 12L}) {
            consent.withdrawForUser(user);
            assertTrue(repository.saidNo(user, "cn"));
            assertNull(repository.findById(user).orElseThrow().getConsentAt());
        }
    }

    /** 有留痕之前写下的一行。 */
    private void earlier(long user, String version, Instant consentAt, Instant withdrawnAt) {
        jdbc.update("insert into user_cross_border_consent (user_id, site, notice_version, consent_at, withdrawn_at) values (?, 'cn', ?, ?, ?)",
                user, version, java.sql.Timestamp.from(consentAt), withdrawnAt == null ? null : java.sql.Timestamp.from(withdrawnAt));
    }

    private List<String> history(long user) {
        return records.findByUserIdOrderByAnsweredAt(user).stream()
                .map(r -> (r.getAccountId() == null ? "user:" + user : r.getAccountId()) + " " + r.getAnswer() + " " + r.getKind()).toList();
    }

    @Test
    @DisplayName("每次同意、每次撤回各留一行；重复点不多留；时间与现状一致，撤回记的是那次同意的告知版本")
    void everyAnswerIsKept() {
        consent.recordForUser(7L);
        consent.recordForUser(7L);
        consent.withdrawForUser(7L);
        consent.withdrawForUser(7L);
        consent.recordForUser(7L);
        assertEquals(List.of("user:7 yes live", "user:7 no live", "user:7 yes live"), history(7));
        var last = records.findByUserIdOrderByAnsweredAt(7L).get(2);
        assertEquals(consent.userConsentAtForDisplay(7L), last.getAnsweredAt().toString());
        assertEquals("cloud", last.getSource());
        assertNull(last.getClosedAt());

        earlier(8, "2026-01-01", Instant.parse("2026-02-01T00:00:00Z"), null);
        consent.withdrawForUser(8L);
        assertEquals(List.of("2026-01-01", "2026-01-01"), records.findByUserIdOrderByAnsweredAt(8L).stream().map(r -> r.getNoticeVersion()).toList());
    }

    @Test
    @DisplayName("留痕之前的回答：第一次改动前先补记，注明是补记；没动过的由每日任务补；只补一次")
    void earlierAnswersAreAdded() {
        Instant then = Instant.parse("2026-12-20T08:00:00Z");
        earlier(9, CrossBorderConsentService.NOTICE_VERSION, then, null);
        earlier(10, CrossBorderConsentService.NOTICE_VERSION, then, then.plusSeconds(60));
        consent.withdrawForUser(9L);
        assertEquals(List.of("user:9 yes backfill", "user:9 no live"), history(9));
        var first = records.findByUserIdOrderByAnsweredAt(9L).get(0);
        assertEquals(then, first.getAnsweredAt());
        assertTrue(first.getReceivedAt().isAfter(then));
        log.daily();
        log.daily();
        assertEquals(List.of("user:10 yes backfill", "user:10 no backfill"), history(10));
        assertEquals(2, history(9).size());
        assertTrue(repository.saidNo(10L, "cn"));
    }

    @Test
    @DisplayName("注销：留痕留下并从注销起算三年；登记了先不删的留着；注销后迟到的点击什么都不写")
    void closingKeepsTheRecordsForThreeYears() {
        consent.recordForUser(11L);
        bind("account-11", 11L);
        consent.withdrawForUser(11L);
        consent.recordForUser(12L);
        assertEquals(List.of("user:11 yes live", "account-11 no live"), history(11));

        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            log.close(11L, Instant.now()); repository.deleteById(11L); bindings.deleteByUserId(11L); users.deleteById(11L);
        });
        assertEquals(List.of("account-11 yes live", "account-11 no live"), history(11), "the number that says who it was is filled in");
        consent.recordForUser(11L);
        assertTrue(repository.findById(11L).isEmpty(), "no row for a user who is gone");
        assertEquals(2, history(11).size());
        Instant closed = records.findByUserIdOrderByAnsweredAt(11L).get(0).getClosedAt();
        Instant due = closed.atOffset(java.time.ZoneOffset.UTC).plusYears(3).toInstant();
        assertEquals(0, log.purge(due.minusSeconds(1)));
        for (String listed : List.of("account-11", "x, user:11", "x\naccount-11")) {
            hold = listed;
            assertEquals(0, log.purge(due.plusSeconds(1)), "one number keeps everything of this person");
        }
        hold = "*";
        assertEquals(0, log.purge(due.plusSeconds(1)));
        hold = "";
        assertEquals(2, log.purge(due.plusSeconds(1)));
        assertEquals(List.of("user:12 yes live"), history(12), "an open account keeps its records");
    }

    @Test
    @DisplayName("注销先读了库、别处接着撤回并补记：注销拿到锁后看得见，不再补一遍")
    void closingDoesNotAddTheEarlierConsentTwice() {
        earlier(21, CrossBorderConsentService.NOTICE_VERSION, Instant.parse("2026-12-20T08:00:00Z"), null);
        TransactionTemplate closing = new TransactionTemplate(transactions);
        closing.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        closing.executeWithoutResult(s -> {
            assertNull(repository.findById(21L).orElseThrow().getRecorded());   // read before the lock, and kept in this session
            try {
                CompletableFuture.runAsync(() -> consent.withdrawForUser(21L)).get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            log.close(21L, Instant.now());
        });
        assertEquals(List.of("user:21 yes backfill", "user:21 no live"), history(21));
        assertTrue(records.findByUserIdOrderByAnsweredAt(21L).stream().allMatch(r -> r.getClosedAt() != null));
    }

    @Test
    @DisplayName("在官网注销之后才到的点击：同意与撤回都不再写，现状与留痕都不变")
    void aClickAfterTheClosingOnTheWebsiteWritesNothing() {
        bind("account-22", 22L);
        consent.recordForUser(22L);
        new TransactionTemplate(transactions).executeWithoutResult(s -> {
            AccountBinding binding = bindings.findByUserId(22L).orElseThrow();
            binding.setClosedAt(Instant.now());
            log.close(22L, binding.getClosedAt());
        });
        consent.withdrawForUser(22L);
        consent.recordForUser(22L);
        log.daily();
        assertEquals(List.of("account-22 yes live"), history(22));
        assertNotNull(records.findByUserIdOrderByAnsweredAt(22L).get(0).getClosedAt());
    }

    @Test
    @DisplayName("中途解绑又绑了另一个官网账户：注销时两个编号下的记录一起收尾，也一起留、一起删")
    void aReplacedBindingLeavesNothingBehind() {
        bind("account-A", 11L);
        consent.recordForUser(11L);
        new TransactionTemplate(transactions).executeWithoutResult(s -> bindings.deleteByUserId(11L));
        consent.withdrawForUser(11L);
        bind("account-B", 11L);
        consent.recordForUser(11L);
        new TransactionTemplate(transactions).executeWithoutResult(s -> log.close(11L, Instant.now()));
        assertEquals(List.of("account-A yes live", "account-B no live", "account-B yes live"), history(11));
        assertTrue(records.findByUserIdOrderByAnsweredAt(11L).stream().allMatch(r -> r.getClosedAt() != null));
        Instant later = Instant.now().plusSeconds(4L * 366 * 86400);
        hold = "account-A";
        assertEquals(0, log.purge(later));
        hold = "";
        assertEquals(3, log.purge(later));
    }

    private void bind(String accountId, long user) {
        AccountBinding binding = new AccountBinding();
        binding.setExternalAccountId(accountId); binding.setUserId(user); binding.setCreatedAt(java.time.LocalDateTime.now());
        bindings.save(binding);
    }

    @Test
    @DisplayName("同意与撤回同时点：排队执行，留痕与现状对得上")
    void simultaneousYesAndNoStayInOrder() throws Exception {
        for (long user = 13; user < 20; user++) {
            long id = user;
            CyclicBarrier start = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                for (Future<Object> f : pool.invokeAll(List.<Callable<Object>>of(
                        () -> { start.await(); consent.recordForUser(id); return null; },
                        () -> { start.await(); consent.withdrawForUser(id); return null; }))) f.get();
            } finally {
                pool.shutdown();
            }
            // The no came first: only the consent is kept. The yes came first: both are.
            assertEquals(consent.hasUserConsent(id) ? List.of("user:" + id + " yes live") : List.of("user:" + id + " yes live", "user:" + id + " no live"), history(id));
        }
    }

    @Test
    @DisplayName("第一次就在几个窗格里同时点：都成功，只有一行，时间不再变")
    void simultaneousFirstClicksAllSucceed() throws Exception {
        for (long user = 100; user < 110; user++) {
            long id = user;
            CyclicBarrier start = new CyclicBarrier(4);
            Callable<String> click = () -> { start.await(); consent.recordForUser(id); return consent.userConsentAtForDisplay(id); };
            java.util.Set<String> seen = new java.util.HashSet<>();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                for (Future<String> f : pool.invokeAll(List.of(click, click, click, click))) seen.add(f.get());
            } finally {
                pool.shutdown();
            }
            String at = consent.userConsentAtForDisplay(id);
            assertNotEquals("", at);
            assertEquals(java.util.Set.of(at), seen, "the first click's time is the one that stays");
            consent.recordForUser(id);
            assertEquals(at, consent.userConsentAtForDisplay(id));
        }
        assertEquals(10, repository.count());
    }
}
