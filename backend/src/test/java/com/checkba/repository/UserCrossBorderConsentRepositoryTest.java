// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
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
    private CrossBorderConsentService consent;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        consent = service(repository);
    }

    private CrossBorderConsentService service(UserCrossBorderConsentRepository consents) {
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        CrossBorderConsentService service = new CrossBorderConsentService(mock(SystemSettingService.class), mock(AccountService.class), site);
        ReflectionTestUtils.setField(service, "userConsents", consents);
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

    @Test
    @DisplayName("第一次同意恰好在「不」的两条语句之间落库：「不」重来一次并撤回它，不会报成功却没记")
    void aNoIsNotLostToASimultaneousFirstYes() {
        UserCrossBorderConsentRepository racing = mock(UserCrossBorderConsentRepository.class, org.mockito.AdditionalAnswers.delegatesTo(repository));
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(i -> {
            int changed = repository.withdraw(i.getArgument(0), i.getArgument(1), i.getArgument(2));
            if (once.compareAndSet(false, true)) CompletableFuture.runAsync(() -> consent.recordForUser(13L)).get();
            return changed;
        }).when(racing).withdraw(any(), any(), any());
        CrossBorderConsentService other = service(racing);
        other.withdrawForUser(13L);
        assertTrue(repository.saidNo(13L, "cn"));
        assertFalse(consent.hasUserConsent(13L));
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
