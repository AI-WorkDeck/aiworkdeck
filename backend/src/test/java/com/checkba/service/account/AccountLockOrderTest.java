// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.collab.CollaborationPolicy;
import com.checkba.service.collab.DirectoryAccount;
import com.checkba.service.collab.DirectoryReply;
import com.checkba.service.collab.OrgMembership;
import com.checkba.service.collab.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;

/**
 * 加同事与登录之间的加锁顺序（dev-board#2701 复审第 4 轮 F1）。
 * 律师 O 往自己计费的案卷里加一个官网上才有的同事，名录查询还没回来时 O 本人用 awdk_ 登录。
 * 两边都必须按时结束：加同事不得在持有 O 的账号行锁时再去等登录的监视器。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-lock-order;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value",
        // Nothing is sent: AccountTransport is a mock that answers for this address
        "awd.test.local-only=false", "ai.account.base-url=https://www.aiworkdeck.com"
})
@ActiveProfiles("desktop")
public class AccountLockOrderTest {

    private static final String KEY = "awdk_synthetic_lock_order_value_000000000000";

    @Autowired ProjectMemberService members;
    @Autowired AwdkLoginService logins;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired JdbcTemplate jdbc;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;
    @MockBean CollaborationPolicy policy;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void addingAColleagueWhileTheOwnerSignsInDoesNotDeadlock() throws Exception {
        User owner = new User();
        owner.setUsername("lock-order-owner");
        owner.setPassword("x");
        owner.setDisplayName("Owner");
        owner.setRole("USER");
        Long ownerId = users.saveAndFlush(owner).getId();
        AccountBinding binding = new AccountBinding();
        binding.setExternalAccountId("acc-O");
        binding.setUserId(ownerId);
        binding.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(binding);
        Project project = new Project();
        project.setName("lock order");
        project.setProjectType("GENERAL");
        project.setListedCompanyName("-");
        project.setTargetCompanyName("-");
        project.setUserId(ownerId);
        project.setCloudBillingOwnerId(ownerId);
        Long projectId = projects.saveAndFlush(project).getId();

        when(transport.send(anyString(), anyString(), any(), any()))
                .thenReturn(new AccountTransport.Reply(409, "{\"error\":\"no_allocation\"}"));
        when(transport.send(eq("GET"), eq("https://www.aiworkdeck.com/api/account/me"), eq(KEY), isNull()))
                .thenReturn(new AccountTransport.Reply(200,
                        "{\"accountId\":\"acc-O\",\"username\":\"owner\",\"displayName\":\"Owner\"}"));
        when(directory.configured()).thenReturn(true);
        when(policy.check(any(), any())).thenReturn(Verdict.ALLOWED);

        AtomicReference<Throwable> loginFailure = new AtomicReference<>();
        AtomicReference<Thread> login = new AtomicReference<>();
        when(directory.lookupByIdentifier(any(), anyString())).thenAnswer(inv -> {
            Thread t = new Thread(() -> {
                try {
                    logins.login(KEY);
                } catch (Throwable e) {
                    loginFailure.set(e);
                }
            });
            login.set(t);
            t.start();
            long until = System.nanoTime() + 10_000_000_000L;
            while (t.isAlive() && blockedSessions() == 0 && System.nanoTime() < until) Thread.sleep(20);
            return new DirectoryReply(true, new DirectoryAccount("acc-new", "colleague", "Colleague", "13900000001"),
                    OrgMembership.NONE, OrgMembership.NONE);
        });

        AtomicReference<Throwable> addFailure = new AtomicReference<>();
        Thread add = new Thread(() -> {
            try {
                members.addMember(projectId, "13900000001", "PARTICIPANT", ownerId);
            } catch (Throwable e) {
                addFailure.set(e);
            }
        });
        long started = System.nanoTime();
        add.start();
        add.join(15_000);
        Thread t = login.get();
        assertNotNull(t, "the directory lookup was reached");
        t.join(Math.max(1, 15_000 - (System.nanoTime() - started) / 1_000_000));
        boolean bothDone = !add.isAlive() && !t.isAlive();
        // 不管红绿都把两边收干净，免得旧代码下的锁等待拖到下一个用例
        add.join(60_000);
        t.join(60_000);

        assertTrue(bothDone, "adding a colleague and signing in both finish within 15 seconds");
        assertNull(addFailure.get(), () -> String.valueOf(addFailure.get()));
        assertNull(loginFailure.get(), () -> String.valueOf(loginFailure.get()));
        Long colleague = bindings.findByExternalAccountId("acc-new").orElseThrow().getUserId();
        assertTrue(projectMembers.findByProjectIdAndUserId(projectId, colleague).isPresent());
    }

    private long blockedSessions() {
        return com.checkba.testsupport.H2Sessions.blocked(jdbc);
    }
}
