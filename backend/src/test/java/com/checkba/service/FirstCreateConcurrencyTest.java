// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.TagRepository;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Several requests can be the first one (dev-board#2651): none of them may fail, and only one record is made. */
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:first-create;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.datasource.hikari.maximum-pool-size=20",
        "memory.context.organization-timeout-ms=100"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({MemoryDocumentService.class, TagService.class, SystemSettingService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FirstCreateConcurrencyTest {

    private static final int THREADS = 6;
    private static final int ROUNDS = 15;

    @Autowired private MemoryDocumentService memory;
    @Autowired private MemoryDocumentRepository documents;
    @Autowired private TagService tags;
    @Autowired private TagRepository tagRows;
    @Autowired private SystemSettingService settings;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockBean private ProjectMemberService projectMembers;
    @MockBean private MemoryOrganizationGateway organizations;

    /** Runs the same step in all threads at the same moment and returns the results; any failure fails the test. */
    private static <T> List<T> together(Callable<T> step) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            CyclicBarrier start = new CyclicBarrier(THREADS);
            List<Future<T>> running = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                running.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return step.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> f : running) results.add(f.get(30, TimeUnit.SECONDS));
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("First messages of several conversations at once: every one gets the memory context")
    void firstConversationsStartTogether() throws Exception {
        for (long user = 9_000; user < 9_000 + ROUNDS; user++) {
            long id = user;
            together(() -> memory.contextIndexes(id, null, 2_000));
            List<String> spaces = together(() -> memory.listSpaces(id, null).get(0).id());
            assertEquals(1, spaces.stream().distinct().count());
        }
    }

    @Test
    @DisplayName("The index of a new memory space is opened several times at once")
    void newIndexOpenedTogether() throws Exception {
        for (long user = 9_100; user < 9_100 + ROUNDS; user++) {
            long id = user;
            String space = memory.listSpaces(id, null).get(0).id();
            assertEquals(THREADS, together(() -> memory.listFiles(id, space).size()).stream().filter(n -> n == 1).count());
            assertTrue(documents.findBySpaceIdAndPath(space, MemoryDocumentService.INDEX_PATH).isPresent());
        }
    }

    @Test
    @DisplayName("Several files get the same new tag at once")
    void sameNewTagTogether() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String name = "并发标签" + round;
            List<Long> ids = together(() -> tags.getOrCreateSystemTag(77L, name, "#3C5A73").getId());
            assertEquals(1, ids.stream().distinct().count());
            assertTrue(tagRows.findByProjectIdAndName(77L, name).isPresent());
        }
    }

    @Test
    @DisplayName("Inside a larger transaction a tag belongs to it: visible there, and gone when it is rolled back")
    void tagJoinsTheCallersTransaction() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            Long own = tags.createTag(78L, "外层", null, null, "NORMAL").getId();
            assertEquals(own, tags.getOrCreateTag(78L, "外层", "NORMAL", null).getId());
            tags.getOrCreateSystemTag(78L, "随外层", "#3C5A73");
            status.setRollbackOnly();
        });
        assertTrue(tagRows.findByProjectIdAndName(78L, "随外层").isEmpty());
    }

    @Test
    @DisplayName("A setting is saved for the first time by several requests at once")
    void sameNewSettingTogether() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String key = "test.first." + round;
            together(() -> {
                settings.setMany(Map.of(key, "a", key + ".other", "b"));
                return null;
            });
            assertEquals("a", settings.get(key, null));
            assertEquals("b", settings.get(key + ".other", null));
        }
    }

    /** The second try must not see the row of the first: that transaction was rolled back. */
    @Test
    @DisplayName("After a lost race the step runs again in a new transaction; it stops after the last attempt")
    void repeatsInANewTransactionAndEnds() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        for (RuntimeException lost : List.of(new DataIntegrityViolationException("duplicate"), new CannotAcquireLockException("deadlock"))) {
            String name = "重试-" + lost.getMessage();
            AtomicInteger tries = new AtomicInteger();
            boolean clean = FirstCreate.run(tx, () -> {
                boolean empty = tagRows.findByProjectIdAndName(79L, name).isEmpty();
                tags.createTag(79L, name, null, null, "NORMAL");
                if (tries.incrementAndGet() == 1) throw lost;
                return empty;
            });
            assertTrue(clean);
            assertEquals(2, tries.get());
            assertTrue(tagRows.findByProjectIdAndName(79L, name).isPresent());
        }
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DataIntegrityViolationException.class, () -> FirstCreate.run(tx, () -> {
            calls.incrementAndGet();
            throw new DataIntegrityViolationException("too long");
        }));
        assertEquals(FirstCreate.ATTEMPTS, calls.get());
        calls.set(0);
        assertThrows(DataIntegrityViolationException.class, () -> tx.execute(outer -> FirstCreate.run(tx, () -> {
            calls.incrementAndGet();
            throw new DataIntegrityViolationException("inside a larger transaction");
        })));
        assertEquals(1, calls.get());
    }
}
