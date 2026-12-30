// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ImMemberRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.im.ImAgentService;
import com.checkba.service.im.ImService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2967: client access revocation takes effect immediately, also while a sign-in, a re-issue of the same
 * code or the project group is in progress; and every path finishes.
 *
 * <p>Sign-ins go through the real {@code AuthController.clientLogin} and the real transactional
 * {@code ClientInvitationService.signIn}; no test transaction surrounds them. A worker is held still only inside the
 * service's own transaction (after it issued or ended sessions), and a waiting worker is confirmed by the database:
 * its session is listed as blocked on the expected table. Projects with and without a cloud billing owner are both
 * covered. Runs on H2 (PostgreSQL mode) row locks; PostgreSQL itself is not exercised here.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-access-concurrency-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ProjectMemberService.class, ClientInvitationService.class, UserSessionService.class, ImService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientAccessConcurrencyTest {

    static final long WAIT_SECONDS = 20;

    @Autowired ClientInvitationService codes;
    @SpyBean ProjectMemberService members;
    @Autowired ImService im;
    @SpyBean UserSessionService sessions;
    @Autowired UserSessionRepository sessionRows;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRows;
    @Autowired ProjectInvitationRepository invitationRows;
    @Autowired ImMemberRepository imMembers;
    @Autowired PlatformTransactionManager transactions;
    @Autowired DataSource dataSource;
    @MockBean LocalIdentityService localIdentity;

    Long lawyer;
    long projectId;
    /** Holds one named worker still right after a chosen call returned, inside that worker's transaction. */
    Pause pause;
    final List<Thread> started = new ArrayList<>();

    @BeforeEach
    void setup() {
        lawyer = user("合成律师", "USER", "concurrency-test-" + UUID.randomUUID());
        pause = new Pause();
        doAnswer(call -> pause.after(call.callRealMethod(), "issue")).when(sessions).issue(any());
        doAnswer(call -> pause.after(call.callRealMethod(), "revokeAllForUser")).when(sessions).revokeAllForUser(any());
        doAnswer(call -> pause.after(call.callRealMethod(), "lockInvitation")).when(members).lockInvitation(any());
        ReflectionTestUtils.setField(im, "agents", mock(ImAgentService.class));
        ReflectionTestUtils.setField(im, "rateLimiter", null);
        ReflectionTestUtils.setField(im, "portalAudit", null);
    }

    @AfterEach
    void releaseEverything() throws InterruptedException {
        pause.release.countDown();
        for (Thread t : started) t.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        started.clear();
    }

    // ------------------------------------------------ many people with one general code at the same moment

    @Test
    @DisplayName("通用访问码：四十个不同称呼同时进来，开出的账号不超过上限，已开的照常再进")
    void aGeneralCodeKeepsItsNumberOfPeopleWhenManyArriveTogether() throws Exception {
        projectId = project("合成项目", false);
        String code = codes.issueClientCode(projectId, lawyer, null).code();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(40);
        List<String> in = new ArrayList<>();
        try {
            var start = new java.util.concurrent.CyclicBarrier(40);
            List<java.util.concurrent.Future<String>> replies = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String name = "合成访客" + i;
                replies.add(pool.submit(() -> {
                    start.await();
                    try {
                        codes.signIn(codes.validateCode(code), name);
                        return name;
                    } catch (IllegalArgumentException full) {
                        return null;
                    }
                }));
            }
            for (var r : replies) if (r.get(60, TimeUnit.SECONDS) != null) in.add(r.get());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(20, in.size());
        assertNotNull(codes.signIn(codes.validateCode(code), in.get(0)).sessionId());
    }

    // ------------------------------------------------ validation done, then access taken back, then sign-in goes on

    @ParameterizedTest(name = "billing owner: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("登录已过验码、随后客户被移出：这次登录被拒，不留下有效会话")
    void aSignInValidatedBeforeTheClientWasRemovedEndsWithNoSession(boolean billed) {
        projectId = project("合成项目", billed);
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        AuthController login = loginAfterValidation(() -> members.removeMember(projectId, named.clientUserId(), lawyer));

        Map<String, Object> result = login.clientLogin(request(named.code(), null), http());

        assertNotEquals(0, result.get("code"), "the sign-in is refused: " + result);
        assertEquals(0, sessionCount(named.clientUserId()), "no live session is left for the removed client");
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()));
    }

    @ParameterizedTest(name = "billing owner: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("登录已过验码、随后通用码被直接作废：带称呼的登录被拒，不建人、不加成员、不留会话")
    void aNamedSignInOnASharedCodeValidatedBeforeRevocationCreatesNothing(boolean billed) {
        projectId = project("合成项目", billed);
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        long codeId = invitationRows.findByAccessCode(shared.code()).orElseThrow().getId();
        long membersBefore = memberRows.findByProjectId(projectId).size() - 1; // the shared identity leaves too
        AuthController login = loginAfterValidation(() -> members.revokeAccessCode(projectId, codeId, lawyer));

        Map<String, Object> result = login.clientLogin(request(shared.code(), "合成丙"), http());

        assertNotEquals(0, result.get("code"), "the sign-in is refused: " + result);
        assertEquals(0, users.countByUsernameStartingWith("client_inv" + codeId + "_"),
                "no identity is created from the revoked code");
        assertEquals(membersBefore, memberRows.findByProjectId(projectId).size(), "no member is added");
        assertEquals(0, sessionCount(shared.clientUserId()));
    }

    // ------------------------------------------------ a sign-in in progress and a removal at the same time

    @ParameterizedTest(name = "billing owner: {0}, typed name: \"{1}\"")
    @CsvSource(value = {"false,", "false,合成客户甲", "true,", "true,合成客户甲"})
    @DisplayName("登录事务进行中时移出客户：移出在锁上等登录结束，再把这次登录的会话一并结束")
    void aRemovalWaitsForASignInInProgressAndEndsItsSession(boolean billed, String typedName) throws Exception {
        projectId = project("合成项目", billed);
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        AuthController login = loginAfterValidation(() -> {});
        AtomicReference<Map<String, Object>> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        pause.hold("sign-in", "issue");
        Thread signIn = thread("sign-in", failure, () -> result.set(login.clientLogin(request(named.code(), typedName), http())));
        Thread removal;
        try {
            assertTrue(pause.reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the sign-in issued its session and holds its transaction");
            removal = thread("removal", failure, () -> members.removeMember(projectId, named.clientUserId(), lawyer));
            // Owner-billed projects meet on the billing owner's row first; others on the access code's row.
            awaitBlockedOn(billed ? "app_users" : "project_invitation", removal);
        } finally {
            pause.release.countDown();
        }
        joinAll(signIn, removal);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(0, result.get().get("code"), String.valueOf(result.get()));
        String session = (String) ((Map<?, ?>) result.get().get("data")).get("sessionId");
        assertNull(sessions.resolveUserId(session), "the session from the overlapping sign-in is ended");
        assertEquals(0, sessionCount(named.clientUserId()));
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()));
    }

    // ------------------------------------------------ a re-issue and a removal at the same time

    @ParameterizedTest(name = "billing owner: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("移出通用码共用身份与重新签发同时发生：重新签发在锁上等，作废不会被冲掉，共用身份不会被加回")
    void aReissueRacingARemovalNeverClearsTheRevocation(boolean billed) throws Exception {
        projectId = project("合成项目", billed);
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        long codeId = invitationRows.findByAccessCode(shared.code()).orElseThrow().getId();
        AtomicReference<ClientInvitationService.Issued> reissued = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        pause.hold("removal", "revokeAllForUser");
        Thread removal = thread("removal", failure, () -> members.removeMember(projectId, shared.clientUserId(), lawyer));
        Thread reissue;
        try {
            assertTrue(pause.reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the removal ended sessions and holds its transaction");
            reissue = thread("reissue", failure, () -> reissued.set(codes.issueClientCode(projectId, lawyer, null)));
            awaitBlockedOn(billed ? "app_users" : "project_invitation", reissue);
        } finally {
            pause.release.countDown();
        }
        joinAll(removal, reissue);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertNotNull(invitationRows.findById(codeId).orElseThrow().getRevokedAt(), "the old code stays revoked");
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(shared.code()));
        assertFalse(members.hasReadPermission(projectId, shared.clientUserId()), "the removed shared identity is not added back");
        assertNotEquals(shared.code(), reissued.get().code(), "the re-issue gives a new code");
        assertNotEquals(shared.clientUserId(), reissued.get().clientUserId());
    }

    /**
     * A client tied to two shared codes of different kinds (the identity of a newer shared code and a name typed with
     * an older legacy one). Removal and re-issue take the codes' locks in one order, so both finish.
     */
    @Test
    @DisplayName("同一客户关联新旧两种共用码时：移出与重新签发按同一顺序取锁，两边都能完成")
    void removalAndReissueOverTwoKindsOfSharedCodeBothFinish() throws Exception {
        projectId = project("合成项目", false);
        Long template = user("合成旧码身份", "CLIENT", "concurrency-template-" + UUID.randomUUID());
        member(template, "CLIENT");
        ProjectInvitation legacy = code("CLIENT", template, null);
        Long client = user("合成客户", "CLIENT", "client_inv" + legacy.getId() + "_concurrency");
        member(client, "CLIENT");
        ProjectInvitation newer = code("CLIENT_GENERIC", client, LocalDateTime.now());
        assertTrue(legacy.getId() < newer.getId());
        AtomicReference<ClientInvitationService.Issued> reissued = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        pause.hold("reissue", "lockInvitation");
        Thread reissue = thread("reissue", failure, () -> reissued.set(codes.issueClientCode(projectId, lawyer, null)));
        Thread removal;
        try {
            assertTrue(pause.reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the re-issue holds a code lock");
            removal = thread("removal", failure, () -> members.removeMember(projectId, client, lawyer));
            awaitBlockedOn("project_invitation", removal);
        } finally {
            pause.release.countDown();
        }
        joinAll(reissue, removal);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertNotNull(reissued.get());
        assertNotNull(invitationRows.findById(legacy.getId()).orElseThrow().getRevokedAt(), "the removal revoked the legacy code");
        assertNotNull(invitationRows.findById(newer.getId()).orElseThrow().getRevokedAt());
        assertFalse(members.hasReadPermission(projectId, client));
    }

    // ------------------------------------------------ removal through project chat and opening the group at once

    @Test
    @DisplayName("计费项目：在项目群里移出客户与他人打开项目群同时发生，两边都完成，客户被移出")
    void removingAClientInProjectChatWhileSomeoneOpensTheGroupBothFinish() throws Exception {
        projectId = project("合成项目", true);
        Long colleague = user("合成同事", "USER", "concurrency-colleague-" + UUID.randomUUID());
        member(colleague, "PARTICIPANT");
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        String group = (String) ((Map<?, ?>) im.execute(lawyer, "projectGroup", Map.of("projectId", projectId))).get("id");
        im.execute(named.clientUserId(), "projectGroup", Map.of("projectId", projectId));
        String session = codes.signIn(codes.validateCode(named.code()), null).sessionId();
        AtomicReference<Object> removed = new AtomicReference<>(), opened = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        // The billing owner's row is held for a moment, so the removal starts and waits there.
        CountDownLatch ownerHeld = new CountDownLatch(1), releaseOwner = new CountDownLatch(1);
        Thread holder = thread("owner-holder", failure, () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            users.lockStorageOwner(lawyer).orElseThrow();
            ownerHeld.countDown();
            await(releaseOwner);
        }));
        Thread removal = null, opening = null;
        try {
            assertTrue(ownerHeld.await(WAIT_SECONDS, TimeUnit.SECONDS));
            removal = thread("im-removal", failure, () -> removed.set(im.execute(lawyer, "removeMember",
                    Map.of("conversationId", group, "userId", named.clientUserId(), "revokeCode", true))));
            awaitBlockedOn("app_users", removal);
            opening = thread("open-group", failure, () -> opened.set(im.execute(colleague, "projectGroup", Map.of("projectId", projectId))));
            Thread o = opening;
            awaitUntil(() -> !o.isAlive() || blockedStatements().stream().anyMatch(s -> s.contains("im_conversation")),
                    "the group opening finished or waits on the conversation");
        } finally {
            releaseOwner.countDown();
        }
        joinAll(holder, removal, opening);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(true, ((Map<?, ?>) removed.get()).get("codeRevoked"));
        assertEquals(group, ((Map<?, ?>) opened.get()).get("id"));
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()), "the client left the project");
        assertTrue(imMembers.findByConversationIdAndUserId(group, named.clientUserId()).isEmpty(), "and the group");
        assertTrue(imMembers.findByConversationIdAndUserId(group, colleague).isPresent(), "the colleague is in the group");
        assertNull(sessions.resolveUserId(session), "the client's session is ended");
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(named.code()));
    }

    /**
     * The billing owner asks the project group's assistant to reply while the lawyer removes a client there. An
     * assistant reply holds its requester's account row (the stand-in below takes it where the real reply does), and
     * removal takes the billing owner's row before the conversation; both finish.
     */
    @Test
    @DisplayName("计费项目：计费账户在项目群请助手回复，同时律师在群里移出客户，两边都完成")
    void anAssistantReplyByTheBillingOwnerAndARemovalInProjectChatBothFinish() throws Exception {
        Long billing = user("合成计费账户", "USER", "concurrency-billing-" + UUID.randomUUID());
        projectId = project("合成项目", false);
        Project p = projects.findById(projectId).orElseThrow(); p.setCloudBillingOwnerId(billing); projects.saveAndFlush(p);
        member(billing, "PARTICIPANT");
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        String group = (String) ((Map<?, ?>) im.execute(lawyer, "projectGroup", Map.of("projectId", projectId))).get("id");
        im.execute(billing, "projectGroup", Map.of("projectId", projectId));
        im.execute(named.clientUserId(), "projectGroup", Map.of("projectId", projectId));
        ImAgentService agents = mock(ImAgentService.class);
        when(agents.reply(any(), any(), any())).thenAnswer(call -> {
            pause.after(null, "reply");
            users.lockStorageOwner(call.getArgument(1)).orElseThrow();
            return Map.of("accepted", true);
        });
        ReflectionTestUtils.setField(im, "agents", agents);
        AtomicReference<Object> removed = new AtomicReference<>(), replied = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        pause.hold("reply", "reply");
        Thread reply = thread("reply", failure, () -> replied.set(im.execute(billing, "agentReply",
                Map.of("conversationId", group, "messageId", 1))));
        Thread removal;
        try {
            assertTrue(pause.reached.await(WAIT_SECONDS, TimeUnit.SECONDS), "the reply was admitted and holds its transaction");
            removal = thread("im-removal", failure, () -> removed.set(im.execute(lawyer, "removeMember",
                    Map.of("conversationId", group, "userId", named.clientUserId(), "revokeCode", true))));
            awaitUntil(() -> blockedStatements().stream().anyMatch(s -> s.contains("app_users") || s.contains("im_conversation")),
                    "the removal waits on a lock");
        } finally {
            pause.release.countDown();
        }
        joinAll(reply, removal);

        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        assertEquals(Map.of("accepted", true), replied.get());
        assertEquals(true, ((Map<?, ?>) removed.get()).get("codeRevoked"));
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()));
        assertTrue(imMembers.findByConversationIdAndUserId(group, named.clientUserId()).isEmpty());
    }

    // ---------------------------------------------------------------- helpers

    /** The real client sign-in, with {@code between} run right after the code was validated. */
    AuthController loginAfterValidation(Runnable between) {
        ClientInvitationService hooked = mock(ClientInvitationService.class, org.mockito.AdditionalAnswers.delegatesTo(codes));
        doAnswer(call -> {
            ProjectInvitation validated = codes.validateCode(call.getArgument(0));
            between.run();
            return validated;
        }).when(hooked).validateCode(anyString());
        UserService userService = mock(UserService.class);
        when(userService.getUserById(any())).thenAnswer(call -> users.findById(call.getArgument(0)).orElseThrow());
        return new AuthController(userService, hooked, null, null, new AuthAbuseGuard(false, "open"),
                null, null, null, null, sessions, false, null,
                mock(com.checkba.service.account.AccountDeletionService.class), null);
    }

    static final class Pause {
        final CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicBoolean fired = new AtomicBoolean();
        volatile String thread, method;

        void hold(String threadName, String methodName) { thread = threadName; method = methodName; }

        Object after(Object returned, String methodName) {
            if (methodName.equals(method) && Thread.currentThread().getName().equals(thread) && fired.compareAndSet(false, true)) {
                reached.countDown();
                await(release);
            }
            return returned;
        }
    }

    /** Waits until the database lists {@code waiter}'s statement as blocked on {@code table}. */
    void awaitBlockedOn(String table, Thread waiter) {
        awaitUntil(() -> {
            assertTrue(waiter.isAlive(), waiter.getName() + " finished without waiting on " + table);
            return blockedStatements().stream().anyMatch(s -> s.contains(table));
        }, waiter.getName() + " waits on a lock in " + table);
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

    long sessionCount(Long userId) {
        return sessionRows.findAll().stream().filter(s -> userId.equals(s.getUserId())).count();
    }

    static AuthController.ClientLoginRequest request(String code, String name) {
        AuthController.ClientLoginRequest r = new AuthController.ClientLoginRequest();
        r.setAccessCode(code);
        r.setDisplayName(name);
        return r;
    }

    static MockHttpServletRequest http() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("192.0.2.10");
        return r;
    }

    Thread thread(String name, AtomicReference<Throwable> failure, Runnable body) {
        Thread t = new Thread(() -> {
            try { body.run(); } catch (Throwable e) { failure.compareAndSet(null, e); }
        }, name);
        started.add(t);
        t.start();
        return t;
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("not released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    Long user(String name, String role, String username) {
        User u = new User(); u.setUsername(username); u.setPassword("not-a-credential");
        u.setDisplayName(name); u.setRole(role); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    long project(String name, boolean billed) {
        Project p = new Project(); p.setName(name); p.setProjectType("TEST"); p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的"); p.setUserId(lawyer);
        if (billed) p.setCloudBillingOwnerId(lawyer);
        return projects.saveAndFlush(p).getId();
    }

    void member(Long userId, String role) {
        ProjectMember m = new ProjectMember(); m.setProjectId(projectId); m.setUserId(userId); m.setRole(role);
        memberRows.saveAndFlush(m);
    }

    /** A synthetic code row; the value is random and only lives in this in-memory database. */
    ProjectInvitation code(String type, Long relatedUserId, LocalDateTime revokedAt) {
        ProjectInvitation i = new ProjectInvitation();
        i.setProjectId(projectId); i.setType(type); i.setRelatedUserId(relatedUserId);
        i.setAccessCode("T" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        i.setCreatedBy(lawyer); i.setExpiresAt(LocalDateTime.now().plusDays(7)); i.setRevokedAt(revokedAt);
        return invitationRows.saveAndFlush(i);
    }
}
