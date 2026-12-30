// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.im;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ImMemberRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.UserSessionService;
import com.checkba.service.account.AccountService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.OfficialCloudService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2967: a project-file action from a plugin (import, binding, export, sendFile) on the case server runs its
 * IM calls in its own transaction, through the real server-mode {@link ImGatewayService}, so the conversation row
 * stays locked until the file action ends. Racing it against a removal in that project group and against an assistant
 * reply by the project's owner, both finish, and the removal still takes effect.
 *
 * <p>The file action is the real transactional {@link ImProjectFiles#execute}. Project files are a stand-in whose
 * {@code createFile} calls the real {@link CloudStorageQuotaService#requireProjectCapacity} (subscription quota on),
 * which is where the real {@code ProjectFileService} takes the quota owner's row. The assistant reply is a stand-in
 * that takes its requester's row where the real reply does. Runs on H2 (PostgreSQL mode) row locks only.
 *
 * <p>The file action also takes the project's owner rows before the project, the same order as project identity
 * setup and as the storage quota's own write transaction (owner, then project). Two more races check that: identity
 * setup when the billing owner and the owner are the same user, and a file action that writes nothing while a quota
 * write transaction runs for a project whose billing owner is someone else.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:im-project-files-lock-order-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "security.local-mode=false", "storage.subscription-quota.enabled=true"
})
@Import({ProjectMemberService.class, ClientInvitationService.class, UserSessionService.class, ImService.class,
        ImGatewayService.class, ImProjectFiles.class, CloudStorageQuotaService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ImProjectFilesLockOrderTest {

    static final long WAIT_SECONDS = 20;

    @TestConfiguration
    static class Json {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }

    @Autowired ImProjectFiles projectFiles;
    @SpyBean ImGatewayService gateway;
    @SpyBean ProjectMemberService members;
    @Autowired ImService im;
    @Autowired CloudStorageQuotaService quota;
    @Autowired ClientInvitationService codes;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRows;
    @Autowired ImMemberRepository imMembers;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactions;
    @Autowired UserSessionService sessions;
    @MockBean ProjectFileService files;
    @MockBean ProjectFileAccessService fileAccess;
    @MockBean ProjectCatalogService catalog;
    @MockBean StorageServiceFactory storageFactory;
    @MockBean MobileBillingService billing;
    @MockBean OfficialCloudService cloud;
    @MockBean AccountService account;
    @MockBean LocalIdentityService localIdentity;

    Long owner, colleague;
    long projectId;
    final AtomicLong nextFileId = new AtomicLong(1000);
    final List<Long> filesCreated = java.util.Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
    final AtomicBoolean fired = new AtomicBoolean();
    final List<Thread> started = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        owner = user("合成律师", "synthetic-owner-" + UUID.randomUUID());
        colleague = user("合成同事", "synthetic-colleague-" + UUID.randomUUID());
        // The file action holds still right after its conversation membership check, inside its own transaction.
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if ("members".equals(call.getArgument(2)) && "file-action".equals(Thread.currentThread().getName())
                    && fired.compareAndSet(false, true)) {
                reached.countDown();
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("not released");
            }
            return result;
        }).when(gateway).executeWithinScope(any(), any(), anyString(), any());

        when(files.findByRelativePath(any(), anyString())).thenReturn(java.util.Optional.empty());
        when(files.ensureFolderPath(any(), any(), any())).thenAnswer(call -> {
            ProjectFile folder = new ProjectFile(); folder.setId(nextFileId.incrementAndGet()); return folder;
        });
        when(files.createFile(any(), any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            Long target = call.getArgument(0);
            quota.requireProjectCapacity(target, 0);
            ProjectFile file = new ProjectFile(); file.setId(nextFileId.incrementAndGet()); file.setProjectId(target);
            file.setName(call.getArgument(2)); file.setUid(UUID.randomUUID().toString()); file.setIsFolder(false);
            file.setFilePath("projects/" + target + "/" + file.getId());
            filesCreated.add(file.getId());
            return file;
        });
        when(catalog.ensureProjectUid(any())).thenReturn(UUID.randomUUID().toString());
        when(catalog.ensureFileUid(any())).thenAnswer(call -> ((ProjectFile) call.getArgument(0)).getUid());
        StorageService storage = mock(StorageService.class);
        when(storageFactory.getStorageService()).thenReturn(storage);
        when(storage.exists(anyString())).thenReturn(false);

        ReflectionTestUtils.setField(im, "agents", mock(ImAgentService.class));
        ReflectionTestUtils.setField(im, "rateLimiter", null);
        ReflectionTestUtils.setField(im, "portalAudit", null);
    }

    @AfterEach
    void releaseEverything() throws InterruptedException {
        release.countDown();
        otherRelease.countDown();
        for (Thread t : started) t.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        started.clear();
        ReflectionTestUtils.setField(quota, "postpaidEnabled", false);
    }

    final CountDownLatch otherReached = new CountDownLatch(1), otherRelease = new CountDownLatch(1);

    @Test
    @DisplayName("计费人即所有者：一人正在建立项目标识，同事同时经插件关联项目群，两边都完成")
    void aFileActionAndIdentitySetupBothFinishWhenTheBillingOwnerIsTheOwner() throws Exception {
        projectId = project(owner);
        member(colleague, "PARTICIPANT");
        String group = openGroup(owner, colleague);
        // Identity setup holds still after it has looked for the identity file, before writing it.
        AtomicBoolean identityPaused = new AtomicBoolean();
        when(files.findByRelativePath(any(), anyString())).thenAnswer(call -> {
            if ("identity-setup".equals(Thread.currentThread().getName()) && identityPaused.compareAndSet(false, true)) {
                otherReached.countDown();
                if (!otherRelease.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("not released");
            }
            return java.util.Optional.empty();
        });
        AtomicReference<Object> identity = new AtomicReference<>(), linked = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread setup = thread("identity-setup", failure,
                () -> identity.set(projectFiles.ensureIdentity(colleague, projectId, gateway.captureAccountScope())));
        Thread fileAction;
        try {
            assertTrue(otherReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "identity setup is under way");
            fileAction = thread("file-binding", failure,
                    () -> linked.set(projectFiles.execute(colleague, projectId, "binding", Map.of("conversationId", group))));
            awaitUntil(() -> !blockedStatements().isEmpty(), "the file action waits on a lock held by identity setup");
        } finally {
            otherRelease.countDown();
        }
        joinAll(setup, fileAction);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertNotNull(identity.get());
        assertEquals(group, ((Map<?, ?>) linked.get()).get("conversationId"));
    }

    @Test
    @DisplayName("计费人不是所有者、全局后付费开着：已关联的项目群再次关联（不写文件），同时所有者的配额写入事务进行，两边都完成")
    void aFileActionThatWritesNothingAndAQuotaWriteBothFinishWhenTheBillingOwnerIsSomeoneElse() throws Exception {
        Long payer = user("合成计费人", "synthetic-payer-" + UUID.randomUUID());
        projectId = project(payer);
        member(colleague, "PARTICIPANT");
        member(payer, "PARTICIPANT");
        String group = openGroup(owner, colleague);
        // The owner has not accepted postpaid; with the global switch on the quota still locks owner, then project.
        ReflectionTestUtils.setField(quota, "postpaidEnabled", true);
        when(billing.cloudState(any())).thenReturn(Map.of());
        // The binding already exists, so the file action reads it and writes nothing.
        String projectUid = UUID.randomUUID().toString();
        ProjectFile manifest = new ProjectFile(); manifest.setId(nextFileId.incrementAndGet()); manifest.setProjectId(projectId);
        manifest.setName("会话关联.json"); manifest.setIsFolder(false); manifest.setFilePath("synthetic/manifest.json");
        when(files.findByRelativePath(projectId, "项目沟通/" + group + "/会话关联.json")).thenReturn(java.util.Optional.of(manifest));
        StorageService storage = storageFactory.getStorageService();
        when(storage.load("synthetic/manifest.json")).thenAnswer(call -> new org.springframework.core.io.ByteArrayResource(
                new ObjectMapper().writeValueAsBytes(Map.of("schemaVersion", 1, "projectUid", projectUid, "conversationId", group))));
        AtomicReference<Object> linked = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // A quota write transaction: the owner row, then (inside the real quota check) the project row.
        Thread quotaWrite = thread("quota-write", failure, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            users.lockStorageOwner(owner).orElseThrow();
            otherReached.countDown();
            try {
                if (!otherRelease.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("not released");
            } catch (InterruptedException e) { throw new IllegalStateException(e); }
            quota.requireProjectCapacity(projectId, 0);
        }));
        Thread fileAction;
        try {
            assertTrue(otherReached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the quota write holds the owner row");
            fileAction = thread("file-binding", failure,
                    () -> linked.set(projectFiles.execute(colleague, projectId, "binding", Map.of("conversationId", group))));
            awaitUntil(() -> !blockedStatements().isEmpty(), "the file action waits on a lock held by the quota write");
        } finally {
            otherRelease.countDown();
        }
        joinAll(quotaWrite, fileAction);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(projectUid, ((Map<?, ?>) linked.get()).get("projectUid"));
        assertTrue(filesCreated.isEmpty(), "nothing was written");
    }

    @Test
    @DisplayName("计费项目：同事经插件把项目群关联进项目文件，同时律师在群里移出客户，两边都完成，客户访问已收回")
    void aFileActionAndARemovalInTheSameProjectGroupBothFinish() throws Exception {
        projectId = project(owner);
        member(colleague, "PARTICIPANT");
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, owner, "合成客户甲");
        String group = openGroup(owner, colleague, named.clientUserId());
        AtomicReference<Object> linked = new AtomicReference<>(), removed = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread fileAction = thread("file-action", failure,
                () -> linked.set(projectFiles.execute(colleague, projectId, "binding", Map.of("conversationId", group))));
        Thread removal;
        try {
            assertTrue(reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the file action passed its membership check");
            removal = thread("im-removal", failure, () -> removed.set(im.execute(owner, "removeMember",
                    Map.of("conversationId", group, "userId", named.clientUserId(), "revokeCode", true))));
            awaitUntil(() -> !blockedStatements().isEmpty(), "the removal waits on a lock held by the file action");
        } finally {
            release.countDown();
        }
        joinAll(fileAction, removal);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(group, ((Map<?, ?>) linked.get()).get("conversationId"));
        assertFalse(filesCreated.isEmpty(), "the binding was written");
        assertEquals(true, ((Map<?, ?>) removed.get()).get("codeRevoked"));
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()));
        assertTrue(imMembers.findByConversationIdAndUserId(group, named.clientUserId()).isEmpty());
    }

    @Test
    @DisplayName("存储配额开启：同事经插件写入项目文件，同时项目所有者在项目群请助手回复，两边都完成")
    void aFileWriteAndAnAssistantReplyByTheProjectOwnerBothFinish() throws Exception {
        projectId = project(null);
        member(colleague, "PARTICIPANT");
        String group = openGroup(owner, colleague);
        ImAgentService agents = mock(ImAgentService.class);
        when(agents.reply(any(), any(), any())).thenAnswer(call -> {
            users.lockStorageOwner(call.getArgument(1)).orElseThrow();
            return Map.of("accepted", true);
        });
        ReflectionTestUtils.setField(im, "agents", agents);
        AtomicReference<Object> linked = new AtomicReference<>(), replied = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread fileAction = thread("file-action", failure,
                () -> linked.set(projectFiles.execute(colleague, projectId, "binding", Map.of("conversationId", group))));
        Thread reply;
        try {
            assertTrue(reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the file action passed its membership check");
            reply = thread("reply", failure, () -> replied.set(im.execute(owner, "agentReply",
                    Map.of("conversationId", group, "messageId", 1))));
            awaitUntil(() -> !blockedStatements().isEmpty(), "the reply waits on a lock held by the file action");
        } finally {
            release.countDown();
        }
        joinAll(fileAction, reply);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(group, ((Map<?, ?>) linked.get()).get("conversationId"));
        assertFalse(filesCreated.isEmpty(), "the binding was written");
        assertEquals(Map.of("accepted", true), replied.get());
    }

    @Test
    @DisplayName("后付费开着、操作人 id 小于所有者：同事经插件写入项目文件，同时同一操作人按统一顺序写入同一项目，两边都完成；问官网时不持任何行锁")
    void aPostpaidFileWriteByALowerIdActorAndThatActorsOrderedWriteBothFinish() throws Exception {
        // The acting colleague has the lower id: the project's owner is created after them.
        owner = user("合成所有者", "synthetic-later-owner-" + UUID.randomUUID());
        assertTrue(colleague < owner, "the actor has the lower id");
        projectId = project(null);
        member(colleague, "PARTICIPANT");
        String group = openGroup(owner, colleague);
        ReflectionTestUtils.setField(quota, "postpaidEnabled", true);
        when(billing.cloudState(any())).thenReturn(Map.of());
        String session = sessions.issue(colleague);
        // Asking the website about an unbound account is a network call: the file action must make it before any row lock.
        AtomicBoolean resolvedUnderLock = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger fileActionResolves = new java.util.concurrent.atomic.AtomicInteger();
        when(billing.resolveUnboundAccountId(any())).thenAnswer(call -> {
            if ("file-action".equals(Thread.currentThread().getName())) {
                fileActionResolves.incrementAndGet();
                if (rowLockedElsewhere("app_users", owner) || rowLockedElsewhere("project", projectId)) resolvedUnderLock.set(true);
            }
            return null;
        });
        AtomicReference<Object> linked = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread fileAction = thread("file-action", failure, () -> asActor(session,
                () -> linked.set(projectFiles.execute(colleague, projectId, "binding", Map.of("conversationId", group)))));
        Thread actorWrite;
        try {
            assertTrue(reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the file action passed its membership check");
            // The same actor writes into the same project in the shared order: {actor, owner} by id, then the project.
            actorWrite = thread("actor-write", failure, () -> asActor(session,
                    () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                        quota.lockWriteSet(List.of(owner));
                        quota.requireProjectCapacity(projectId, 0);
                    })));
            awaitUntil(() -> !blockedStatements().isEmpty(), "the actor's write waits on a lock held by the file action");
        } finally {
            release.countDown();
        }
        joinAll(fileAction, actorWrite);

        assertAll(() -> assertNull(failure.get(), () -> String.valueOf(failure.get())),
                () -> assertFalse(resolvedUnderLock.get(), "the file action asked the website while holding a row lock"));
        assertTrue(fileActionResolves.get() > 0, "the file action asked about unbound accounts");
        assertEquals(group, ((Map<?, ?>) linked.get()).get("conversationId"));
        assertFalse(filesCreated.isEmpty(), "the binding was written");
    }

    static void asActor(String session, Runnable body) {
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("X-Session-Id", session);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try { body.run(); } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
    }

    /** True when another transaction holds this row: a fresh connection cannot lock it within a short timeout. */
    boolean rowLockedElsewhere(String table, Long id) throws java.sql.SQLException {
        try (java.sql.Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (java.sql.Statement st = c.createStatement()) { st.execute("SET LOCK_TIMEOUT 300"); }
            try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT id FROM " + table + " WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, id);
                ps.executeQuery().close();
                return false;
            } catch (java.sql.SQLException locked) {
                return true;
            } finally {
                c.rollback();
                try (java.sql.Statement st = c.createStatement()) { st.execute("SET LOCK_TIMEOUT 10000"); }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    String openGroup(Long... people) {
        String group = null;
        for (Long person : people) {
            group = (String) ((Map<?, ?>) im.execute(person, "projectGroup", Map.of("projectId", projectId))).get("id");
        }
        return group;
    }

    List<String> blockedStatements() {
        return new JdbcTemplate(dataSource).queryForList(
                        "select executing_statement from information_schema.sessions where blocker_id is not null", String.class)
                .stream().map(s -> String.valueOf(s).toLowerCase()).toList();
    }

    static void awaitUntil(java.util.function.BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("timed out: " + what);
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); fail(e); }
        }
    }

    static void joinAll(Thread... threads) throws InterruptedException {
        for (Thread t : threads) t.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        for (Thread t : threads) assertFalse(t.isAlive(), t.getName() + " has ended");
    }

    Thread thread(String name, AtomicReference<Throwable> failure, Runnable body) {
        Thread t = new Thread(() -> {
            try { body.run(); } catch (Throwable e) { failure.compareAndSet(null, e); }
        }, name);
        started.add(t);
        t.start();
        return t;
    }

    Long user(String name, String username) {
        User u = new User(); u.setUsername(username); u.setPassword("not-a-credential");
        u.setDisplayName(name); u.setRole("USER"); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    long project(Long billingOwner) {
        Project p = new Project(); p.setName("合成项目"); p.setProjectType("TEST"); p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的"); p.setUserId(owner); p.setCloudBillingOwnerId(billingOwner);
        return projects.saveAndFlush(p).getId();
    }

    void member(Long userId, String role) {
        ProjectMember m = new ProjectMember(); m.setProjectId(projectId); m.setUserId(userId); m.setRole(role);
        memberRows.saveAndFlush(m);
    }
}
