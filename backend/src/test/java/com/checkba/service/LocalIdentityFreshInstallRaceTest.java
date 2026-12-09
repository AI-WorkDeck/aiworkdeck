// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.config.DataInitializer;
import com.checkba.controller.WizardController;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.SystemSettingRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#2102：Web 端口先于 CommandLineRunner 收请求。全新库上，身份请求赶在
 * DataInitializer 之前时，以前会先建 username=local，DataInitializer 再建 admin——一个库两个用户
 * （律所看板多出一名律师）。两条路径现在共用 {@link DataInitializer#ensureDefaultUser}。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:local-identity-race;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class LocalIdentityFreshInstallRaceTest {

    @Autowired private UserRepository userRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectFileRepository projectFileRepository;
    @Autowired private SystemSettingRepository systemSettingRepository;

    private void wipe() {
        systemSettingRepository.deleteAll();
        userRepository.deleteAll();
    }

    private DataInitializer initializer(SystemSettingService settings) {
        DataInitializer init = new DataInitializer(userRepository, settings);
        ReflectionTestUtils.setField(init, "localMode", true);
        ReflectionTestUtils.setField(init, "initialPassword", "123");
        return init;
    }

    private LocalIdentityService identity(DataInitializer init) {
        LocalIdentityService identity = new LocalIdentityService(userRepository, projectRepository,
                projectFileRepository, systemSettingRepository, false);
        identity.setDefaultUserSeeder(init);
        return identity;
    }

    @Test
    void identityRequestBeforeRunnerLeavesOneUser() {
        wipe();
        SystemSettingService settings = new SystemSettingService(systemSettingRepository);
        DataInitializer init = initializer(settings);
        LocalIdentityService identity = identity(init);

        Long early = identity.localUserId();   // 请求赶在 CommandLineRunner 之前
        init.run();                            // 随后 DataInitializer 才跑

        List<User> users = userRepository.findAll();
        assertEquals(1, users.size(), "fresh install must end with exactly one user, got "
                + users.stream().map(User::getUsername).toList());
        assertEquals("admin", users.get(0).getUsername());
        assertEquals(early, users.get(0).getId());
        // 首启语义不变：单机首启照常收口成官方通道 + 向导完成
        assertEquals("AWD_CLOUD", settings.get("ai.activeProvider", null));
        assertEquals("true", settings.get(WizardController.KEY_WIZARD_COMPLETED, null));
    }

    @Test
    void concurrentIdentityRequestAndRunnerLeaveOneUser() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                wipe();
                SystemSettingService settings = new SystemSettingService(systemSettingRepository);
                DataInitializer init = initializer(settings);
                LocalIdentityService identity = identity(init);
                CountDownLatch go = new CountDownLatch(1);
                Future<Long> request = pool.submit(() -> { go.await(); return identity.localUserId(); });
                Future<?> runner = pool.submit(() -> { go.await(); init.run(); return null; });
                go.countDown();
                Long id = request.get(10, TimeUnit.SECONDS);
                runner.get(10, TimeUnit.SECONDS);

                List<User> users = userRepository.findAll();
                assertEquals(1, users.size(), "round " + round + ": "
                        + users.stream().map(User::getUsername).toList());
                assertEquals(users.get(0).getId(), id);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
