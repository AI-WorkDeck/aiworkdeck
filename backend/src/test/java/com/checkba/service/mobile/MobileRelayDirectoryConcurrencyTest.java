// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.User;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileMediaInboxRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#1898: the desktop pushes the directory from two schedulers (pushDirectory and the
 * assistant sync), so the cloud received overlapping PUT /api/mobile/relay/projects for the same
 * (user, device). Each replace deletes then re-inserts the rows; two of them interleaved hit the
 * (user_id, device_id, project_key) unique key or deleted a row the other already deleted
 * (ObjectOptimisticLockingFailureException). Real threads, real transactions, no mocks.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-relay-dir-race;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MobileRelayDirectoryConcurrencyTest {

    @Autowired MobileProjectDirRepository dirRepository;
    @Autowired MobileMediaInboxRepository inboxRepository;
    @Autowired MobileDeviceStateRepository deviceStateRepository;
    @Autowired MobileTransferRequestRepository transferRequestRepository;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;

    @TempDir Path blobRoot;

    @Test
    void concurrentReplacesForTheSameDeviceAllSucceedAndLeaveOneConsistentDirectory() throws Exception {
        MobileRelayStoreService service = new MobileRelayStoreService(dirRepository, inboxRepository,
                deviceStateRepository, new MobileRelayLocalBlobStore(blobRoot.toString()), transferRequestRepository);
        service.self = service;
        ReflectionTestUtils.setField(service, "cloudUsers", users);
        Long userId = newUser();
        String device = UUID.randomUUID().toString();
        List<MobileRelayStoreService.DirEntry> projects = new ArrayList<>();
        for (int i = 1; i <= 30; i++) projects.add(new MobileRelayStoreService.DirEntry(String.valueOf(i), "合成项目" + i));
        TransactionTemplate tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(s -> service.replaceDirectory(userId, device, "Mac", projects));

        int threads = 6, rounds = 15;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        try {
            for (int round = 0; round < rounds; round++) {
                CyclicBarrier start = new CyclicBarrier(threads);
                List<Future<?>> calls = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    calls.add(pool.submit(() -> {
                        try {
                            start.await(10, TimeUnit.SECONDS);
                            tx.executeWithoutResult(s -> service.replaceDirectory(userId, device, "Mac", projects));
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                        return null;
                    }));
                }
                for (Future<?> call : calls) call.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(failures.isEmpty(), () -> failures.size() + " concurrent replaces failed, first: " + failures.get(0));
        assertEquals(30, dirRepository.findByUserIdAndDeviceId(userId, device).size());
    }

    /**
     * dev-board#1898 follow-up (0.92.1, Beijing): the desktop's first contact sends GET /inbox and PUT /projects
     * (plus the doorbell stream) at once; each touches the heartbeat row. Two find-then-insert transactions both saw
     * "no row" and both inserted → duplicate key on (user_id, device_id), logged at ERROR before touchDevice's retry
     * absorbed it. Fresh device every round, real threads and transactions; no insert may collide.
     */
    @Test
    void concurrentFirstHeartbeatsForANewDeviceNeverCollide() throws Exception {
        MobileRelayStoreService service = new MobileRelayStoreService(dirRepository, inboxRepository,
                deviceStateRepository, new MobileRelayLocalBlobStore(blobRoot.toString()), transferRequestRepository);
        service.self = service;
        ReflectionTestUtils.setField(service, "cloudUsers", users);
        Long userId = newUser();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        int threads = 6, rounds = 15;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        List<String> devices = new ArrayList<>();
        try {
            for (int round = 0; round < rounds; round++) {
                String device = UUID.randomUUID().toString();
                devices.add(device);
                CyclicBarrier start = new CyclicBarrier(threads);
                List<Future<?>> calls = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    calls.add(pool.submit(() -> {
                        try {
                            start.await(10, TimeUnit.SECONDS);
                            tx.executeWithoutResult(s -> service.touchDeviceTx(userId, device, "Mac"));
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                        return null;
                    }));
                }
                for (Future<?> call : calls) call.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertTrue(failures.isEmpty(), () -> failures.size() + " concurrent first heartbeats collided, first: " + failures.get(0));
        for (String device : devices) {
            assertTrue(deviceStateRepository.findByUserIdAndDeviceId(userId, device).isPresent());
        }
        assertEquals(rounds, deviceStateRepository.findByUserId(userId).size(), "one row per device");
    }

    private Long newUser() {
        User row = new User();
        row.setUsername("mobile-dir-race-" + UUID.randomUUID());
        row.setPassword("synthetic");
        row.setDisplayName("合成测试用户");
        row.setRole("USER");
        row.setSubscriptionType("FREE");
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(row).getId();
    }
}
