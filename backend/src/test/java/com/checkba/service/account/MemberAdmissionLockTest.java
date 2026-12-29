// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.collab.CollaborationPolicy;
import com.checkba.service.collab.CollaboratorAdmission;
import com.checkba.service.collab.DirectoryAccount;
import com.checkba.service.collab.DirectoryReply;
import com.checkba.service.collab.OrgMembership;
import com.checkba.service.collab.Verdict;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 加同事的锁内复查与加锁顺序（dev-board#2701 复审第 5 轮 R1/R2）。
 * R1：查名录期间请求人被降级并已提交，锁里必须按库里当前值判权限，不得拿同一请求早先读进来的成员实体判。
 * R2：两个管理员互把对方加进自己计费的案卷，两边都必须按时结束、都加上。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:member-admission-lock;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class MemberAdmissionLockTest {

    @Autowired ProjectMemberService members;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired EntityManagerFactory emf;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;
    @MockBean CollaborationPolicy policy;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void demotionCommittedDuringDirectoryLookupBlocksTheAdmission() {
        Long ownerId = user("r1-owner", "acc-r1-owner");
        Long adminId = user("r1-admin", null);
        Long projectId = project("r1", ownerId);
        ProjectMember admin = new ProjectMember();
        admin.setProjectId(projectId);
        admin.setUserId(adminId);
        admin.setRole("ADMIN");
        projectMembers.saveAndFlush(admin);

        when(directory.configured()).thenReturn(true);
        when(policy.check(any(), any())).thenReturn(Verdict.ALLOWED);
        when(directory.lookupByIdentifier(any(), eq("13900000031"))).thenAnswer(inv -> {
            // 另一位管理员在这期间把请求人降为只读：在另一个线程的独立事务里做完并提交，再让名录返回
            AtomicReference<Integer> changed = new AtomicReference<>();
            AtomicReference<Throwable> demoteFailed = new AtomicReference<>();
            Thread demote = new Thread(() -> {
                try {
                    changed.set(new TransactionTemplate(transactionManager).execute(status -> jdbc.update(
                            "update project_member set role = 'READ_ONLY' where project_id = ? and user_id = ?",
                            projectId, adminId)));
                } catch (Throwable e) {
                    demoteFailed.set(e);
                }
            }, "demote-requester");
            demote.start();
            demote.join(10_000);
            assertFalse(demote.isAlive(), "the demotion transaction finished");
            assertNull(demoteFailed.get(), () -> String.valueOf(demoteFailed.get()));
            assertEquals(1, changed.get(), "exactly the requester's membership row was demoted");
            assertEquals("READ_ONLY", committedRole(projectId, adminId), "the demotion is committed");
            return new DirectoryReply(true, new DirectoryAccount("acc-r1-new", "r1-colleague", "R1 Colleague", null),
                    OrgMembership.NONE, OrgMembership.NONE);
        });

        // 与线上一样开着 OSIV：整个请求共用一个持久化上下文
        EntityManager em = emf.createEntityManager();
        TransactionSynchronizationManager.bindResource(emf, new EntityManagerHolder(em));
        IllegalArgumentException denied;
        try {
            denied = assertThrows(IllegalArgumentException.class,
                    () -> members.addMember(projectId, "13900000031", "PARTICIPANT", adminId));
        } finally {
            TransactionSynchronizationManager.unbindResource(emf);
            em.close();
        }
        assertTrue(denied.getMessage().contains("权限不足") || denied.getMessage().contains("Insufficient"),
                denied::getMessage);
        Long colleague = bindings.findByExternalAccountId("acc-r1-new").map(AccountBinding::getUserId).orElse(null);
        if (colleague != null) {
            assertTrue(projectMembers.findByProjectIdAndUserId(projectId, colleague).isEmpty(),
                    "no membership is inserted for a requester demoted before the lock");
        }
        assertEquals(1, projectMembers.findByProjectId(projectId).size());
    }

    @Test
    void reciprocalAdmissionsBothFinish() throws Exception {
        Long u = user("r2-u", "acc-r2-u");
        Long v = user("r2-v", "acc-r2-v");
        Long projectU = project("r2-u", u);
        Long projectV = project("r2-v", v);

        when(directory.configured()).thenReturn(true);
        when(policy.check(any(), any())).thenReturn(Verdict.ALLOWED);
        when(directory.lookupByIdentifier(any(), eq("13900000041"))).thenReturn(new DirectoryReply(true,
                new DirectoryAccount("acc-r2-v", "r2-v", "r2-v", null), OrgMembership.NONE, OrgMembership.NONE));
        when(directory.lookupByIdentifier(any(), eq("13900000042"))).thenReturn(new DirectoryReply(true,
                new DirectoryAccount("acc-r2-u", "r2-u", "r2-u", null), OrgMembership.NONE, OrgMembership.NONE));

        AtomicReference<Throwable> failA = new AtomicReference<>();
        AtomicReference<Throwable> failB = new AtomicReference<>();
        Thread a = new Thread(() -> {
            try {
                members.addMember(projectU, "13900000041", "PARTICIPANT", u);
            } catch (Throwable e) {
                failA.set(e);
            }
        }, "admit-v-into-u");
        Thread b = new Thread(() -> {
            try {
                members.addMember(projectV, "13900000042", "PARTICIPANT", v);
            } catch (Throwable e) {
                failB.set(e);
            }
        }, "admit-u-into-v");

        // 先桥接完的一方在离开名录解析后停一下，等另一方也桥接完、走到它的第一把锁（被挡住或已做完）再放行。
        // 旧代码下先到的一方此时仍持有对方账号行的锁，两边随后以相反顺序等对方。
        AtomicBoolean pausedOnce = new AtomicBoolean();
        AtomicBoolean otherReachedLock = new AtomicBoolean();
        Logger admissionLog = (Logger) LoggerFactory.getLogger(CollaboratorAdmission.class);
        Level oldLevel = admissionLog.getLevel();
        // 必须是 Unsynchronized：AppenderBase.doAppend 带 synchronized，停住的一方会把另一方的日志调用也挡在这里
        UnsynchronizedAppenderBase<ILoggingEvent> pause = new UnsynchronizedAppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (!event.getFormattedMessage().contains("acc-r2-") || !pausedOnce.compareAndSet(false, true)) return;
                Thread other = Thread.currentThread() == a ? b : a;
                long until = System.nanoTime() + 10_000_000_000L;
                try {
                    while (System.nanoTime() < until) {
                        if (blockedSessions() > 0 || waitingOnDbLock(other)) {
                            otherReachedLock.set(true);
                            return;
                        }
                        if (!other.isAlive()) {
                            otherReachedLock.set(true);
                            return;
                        }
                        Thread.sleep(20);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        pause.start();
        admissionLog.setLevel(Level.INFO);
        admissionLog.addAppender(pause);
        boolean bothDone;
        try {
            long started = System.nanoTime();
            a.start();
            b.start();
            a.join(15_000);
            b.join(Math.max(1, 15_000 - (System.nanoTime() - started) / 1_000_000));
            bothDone = !a.isAlive() && !b.isAlive();
            // 不管红绿都把两边收干净，免得锁等待拖到下一个用例
            a.join(60_000);
            b.join(60_000);
        } finally {
            admissionLog.detachAppender(pause);
            admissionLog.setLevel(oldLevel);
        }

        assertTrue(pausedOnce.get(), "the first admission paused after resolving the colleague");
        assertTrue(otherReachedLock.get(), "the second admission reached its first lock while the first one paused");
        assertTrue(bothDone, "both reciprocal admissions finish within 15 seconds");
        assertNull(failA.get(), () -> String.valueOf(failA.get()));
        assertNull(failB.get(), () -> String.valueOf(failB.get()));
        assertTrue(projectMembers.findByProjectIdAndUserId(projectU, v).isPresent());
        assertTrue(projectMembers.findByProjectIdAndUserId(projectV, u).isPresent());
    }

    private Long user(String name, String accountId) {
        User user = new User();
        user.setUsername(name);
        user.setPassword("x");
        user.setDisplayName(name);
        user.setRole("USER");
        Long id = users.saveAndFlush(user).getId();
        if (accountId != null) {
            AccountBinding binding = new AccountBinding();
            binding.setExternalAccountId(accountId);
            binding.setUserId(id);
            binding.setCreatedAt(LocalDateTime.now());
            bindings.saveAndFlush(binding);
        }
        return id;
    }

    private Long project(String name, Long ownerId) {
        Project project = new Project();
        project.setName(name);
        project.setProjectType("GENERAL");
        project.setListedCompanyName("-");
        project.setTargetCompanyName("-");
        project.setUserId(ownerId);
        project.setCloudBillingOwnerId(ownerId);
        return projects.saveAndFlush(project).getId();
    }

    /** H2 的行锁等待不一定反映在 sessions.blocker_id 上，再看线程是否停在 H2 的锁等待里。 */
    private static boolean waitingOnDbLock(Thread t) {
        Thread.State state = t.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) return false;
        for (StackTraceElement frame : t.getStackTrace()) {
            if (frame.getClassName().startsWith("org.h2.mvstore.tx.")) return true;
        }
        return false;
    }

    /** 另开一个线程读：那里没有绑定的事务或连接，读到的只能是已提交的值。 */
    private String committedRole(Long projectId, Long userId) throws InterruptedException {
        AtomicReference<String> role = new AtomicReference<>();
        Thread read = new Thread(() -> role.set(jdbc.queryForObject(
                "select role from project_member where project_id = ? and user_id = ?", String.class, projectId, userId)),
                "read-committed-role");
        read.start();
        read.join(10_000);
        return role.get();
    }

    private long blockedSessions() {
        return jdbc.queryForObject("select count(*) from information_schema.sessions where blocker_id is not null", Long.class);
    }
}
