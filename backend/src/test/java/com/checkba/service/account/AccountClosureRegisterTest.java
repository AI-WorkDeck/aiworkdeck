// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.*;
import com.checkba.model.entity.lawfirm.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectOwnershipGuard;
import com.checkba.service.ai.EditLedgerFiles;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmLookup;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmStanding;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.version.cloud.CollabEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/**
 * Closing an account writes one register row, stops everything running for that person, and decides project by project
 * what happens next (dev-board#2715). Nothing is deleted here beyond what closing an account deleted before.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:closure-register;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class AccountClosureRegisterTest {
    private static final AtomicLong SEQ = new AtomicLong();
    private static final FirmLookup NO_FIRM = new FirmLookup(FirmStanding.CONFIRMED_NO_FIRM, null);

    @Autowired AccountDeletionService deletion;
    @Autowired com.checkba.controller.AuthController auth;
    @Autowired com.checkba.service.DeviceTokenService tokens;
    @Autowired org.springframework.web.context.WebApplicationContext web;
    @Autowired AccountClosureRegister register;
    @Autowired SignInChangeService changes;
    @Autowired ProjectOwnershipGuard guard;
    @Autowired AccountDeletionJobRepository jobs;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.checkba.service.SystemSettingService settings;
    @Autowired PlatformTransactionManager transactionManager;
    @MockBean MobileBillingClient website;
    @MockBean LawFirmAuthority firms;
    @SpyBean EditLedgerFiles ledger;

    @TempDir static Path root;
    private final List<SignInChange> list = new CopyOnWriteArrayList<>();
    private volatile long last;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        last = SEQ.get();
        when(website.signInChanges(anyLong())).thenAnswer(i -> new SignInChanges(
                list.stream().filter(c -> c.id() > (long) i.getArgument(0)).toList(), last));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
        when(firms.firmOf(any())).thenReturn(NO_FIRM);
    }

    // ---------- the register row ----------

    @Test
    void theRequestIsWrittenDownBeforeTheWebsiteIsAskedAndCompletedAfterwards() {
        Person p = person();
        Long project = project(p.id, "CASE");
        when(website.deleteAccount(p.account)).thenAnswer(i -> {
            AccountDeletionJob asked = only(p);
            assertEquals("PREPARING", asked.getStatus());
            assertTrue(guard.hasActiveOwner(project), "nothing changes while the website may still refuse");
            return new DeleteAccountResult(true, null, null);
        });
        deletion.deleteAccount(p.id, List.of(project));
        AccountDeletionJob done = only(p);
        assertEquals("REGISTERED", done.getStatus());
        assertTrue(done.getEventId().startsWith("app:"));
        assertEquals(p.account, done.getExternalAccountId());
        assertNotNull(done.getClosedAt());
        assertFalse(users.existsById(p.id));
        assertFalse(done.getCheckpointJson().contains("synthetic matter"), "numbers only, no project names");
    }

    @Test
    void aPersonWithoutAWebsiteAccountIsRegisteredToo() {
        Person p = person(false);
        when(firms.firmOf(p.id)).thenReturn(new FirmLookup(FirmStanding.NO_BINDING, null));
        deletion.deleteAccount(p.id);
        assertEquals("REGISTERED", only(p).getStatus());
        assertNull(only(p).getExternalAccountId());
    }

    @Test
    void aRefusalLeavesEverythingAsItWasAndTheNextTryStartsOver() {
        Person p = person();
        Long project = project(p.id, "CASE");
        when(website.deleteAccount(p.account)).thenReturn(new DeleteAccountResult(false, "refundable_balance", "no"));
        assertThrows(MobileBillingFailureException.class, () -> deletion.deleteAccount(p.id));
        assertEquals("ABORTED", only(p).getStatus());
        assertTrue(guard.hasActiveOwner(project));
        assertTrue(users.existsById(p.id));

        when(website.deleteAccount(p.account)).thenReturn(new DeleteAccountResult(true, null, null));
        deletion.deleteAccount(p.id);
        assertEquals(List.of("ABORTED", "REGISTERED"), of(p).stream().map(AccountDeletionJob::getStatus).sorted().toList());
    }

    @Test
    void anUnclearAnswerKeepsTheRequestAndTheNextTryUsesTheSameRow() {
        Person p = person();
        Long project = project(p.id, "CASE");
        when(website.deleteAccount(p.account)).thenThrow(new MobileBillingException(MobileBillingKind.UNAVAILABLE, "down"));
        assertThrows(MobileBillingFailureException.class, () -> deletion.deleteAccount(p.id));
        AccountDeletionJob waiting = only(p);
        assertEquals("PREPARING", waiting.getStatus());
        assertTrue(guard.hasActiveOwner(project));

        doReturn(new DeleteAccountResult(true, null, null)).when(website).deleteAccount(p.account);
        deletion.deleteAccount(p.id);
        assertEquals(waiting.getId(), only(p).getId());
        assertEquals("REGISTERED", only(p).getStatus());
    }

    @Test
    void aWebsiteNoticeTakesOverTheRowTheAppStarted() {
        Person p = person();
        when(website.deleteAccount(p.account)).thenThrow(new MobileBillingException(MobileBillingKind.UNAVAILABLE, "timeout"));
        assertThrows(MobileBillingFailureException.class, () -> deletion.deleteAccount(p.id));
        String row = only(p).getId();
        SignInChange notice = notice(p, Instant.now().plusSeconds(5));
        changes.poll();
        AccountDeletionJob job = only(p);
        assertEquals(row, job.getId());
        assertEquals("REGISTERED", job.getStatus());
        assertEquals("signin-change:" + notice.id() + ":" + notice.at().toEpochMilli(), job.getEventId());
        assertFalse(users.existsById(p.id));
    }

    @Test
    void aNoticeArrivingAfterTheAppAlreadyDeletedTheAccountAddsNoSecondRow() {
        Person p = person();
        deletion.deleteAccount(p.id);
        String row = only(p).getId();
        SignInChange notice = notice(p, Instant.now().minusSeconds(60));
        changes.poll();
        AccountDeletionJob job = only(p);
        assertEquals(row, job.getId());
        assertEquals("signin-change:" + notice.id() + ":" + notice.at().toEpochMilli(), job.getEventId());
        assertEquals(notice.at().toEpochMilli(), job.getRequestedAt().toEpochMilli(), "the earlier of the two times counts");

        long version = job.getVersion();
        settings.set(SignInChangeService.CURSOR, "0");
        changes.poll();
        assertEquals(version, only(p).getVersion(), "reading the same notice again changes nothing");
    }

    @Test
    void aFailureWhileDeletingLeavesNothingHalfDoneAndIsFinishedLater() {
        Person p = person();
        Long project = project(p.id, "CASE");
        doThrow(new IllegalStateException("synthetic")).when(ledger).deleteUser(p.id);
        assertThrows(IllegalStateException.class, () -> deletion.deleteAccount(p.id));
        assertEquals("ACCEPTED", only(p).getStatus());
        assertTrue(users.existsById(p.id));
        assertNull(projects.readOwnerState(project));

        reset(ledger);
        deletion.finishAcceptedClosures(Instant.now());
        assertEquals("ACCEPTED", only(p).getStatus(), "a request still on its way is left alone");
        deletion.finishAcceptedClosures(Instant.now().plus(Duration.ofMinutes(10)));
        assertEquals("REGISTERED", only(p).getStatus());
        assertFalse(users.existsById(p.id));
    }

    // ---------- what happens to each project ----------

    @Test
    void eachProjectIsDecidedOnItsOwn() {
        Person p = person();
        Map<String, Long> it = new LinkedHashMap<>();
        for (String name : List.of("confirmed", "unconfirmed", "colleague", "readerOnly", "clientAccount", "firm")) it.put(name, project(p.id, "CASE"));
        for (String type : List.of(Project.SCRATCH, Project.LOOSE_FILES, Project.ASSISTANT)) it.put(type, project(p.id, type));
        it.put("hiddenShared", project(p.id, Project.SCRATCH));
        member(it.get("confirmed"), p.id, "ADMIN");
        member(it.get("colleague"), person().id, "PARTICIPANT");
        member(it.get("readerOnly"), person().id, "READ_ONLY");
        Long client = person().id;
        jdbc.update("update app_users set role = 'CLIENT' where id = ?", client);
        member(it.get("clientAccount"), client, "PARTICIPANT");
        jdbc.update("update project set firm_id = 'firm-1' where id = ?", it.get("firm"));
        member(it.get("hiddenShared"), person().id, "PARTICIPANT");
        Long stranger = project(person().id, "CASE");

        List<Long> confirmed = new ArrayList<>(it.values());
        confirmed.remove(it.get("unconfirmed"));
        confirmed.add(stranger);
        deletion.deleteAccount(p.id, confirmed);

        assertEquals(Map.of("confirmed", "DELETE", "unconfirmed", "REVIEW", "colleague", "OWNERLESS",
                "readerOnly", "REVIEW", "clientAccount", "REVIEW", "firm", "OWNERLESS",
                Project.SCRATCH, "DELETE", Project.LOOSE_FILES, "DELETE", Project.ASSISTANT, "DELETE", "hiddenShared", "REVIEW"),
                named(it, outcomes(p)));
        for (var e : it.entrySet()) {
            assertFalse(guard.hasActiveOwner(e.getValue()));
            assertEquals(Set.of("colleague", "firm").contains(e.getKey()) ? "OWNERLESS" : "UNVERIFIED",
                    projects.readOwnerState(e.getValue()), e.getKey());
            assertTrue(projects.existsById(e.getValue()), "nothing is deleted while the switch is off");
        }
        assertTrue(guard.hasActiveOwner(stranger));
        assertFalse(outcomes(p).containsKey(stranger));
    }

    @Test
    void theRequestMayCarryTheConfirmedProjectsAndAnOldAppSendsNoBody() throws Exception {
        var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(auth).build();
        Person withList = person();
        Long confirmed = project(withList.id, "CASE");
        Long other = project(withList.id, "CASE");
        http.perform(close(withList).contentType("application/json").content("{\"confirmedProjectIds\":[" + confirmed + ",null]}"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.status").value("PROCESSING"));
        assertEquals(Map.of(confirmed, "DELETE", other, "REVIEW"), outcomes(withList));

        Person oldApp = person();
        Long unconfirmed = project(oldApp.id, "CASE");
        http.perform(close(oldApp)).andExpect(jsonPath("$.code").value(0));
        assertEquals(Map.of(unconfirmed, "REVIEW"), outcomes(oldApp));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder close(Person p) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/auth/account/delete")
                .header("X-Session-Id", tokens.issue(p.id, "phone").plaintext());
    }

    /** As the server runs it: every request keeps one persistence context from beginning to end (OpenEntityManagerInViewConfig). */
    @Test
    void aRealRequestClosesTheAccountInOneGo() throws Exception {
        Person p = person();
        Long project = project(p.id, "CASE");
        server().perform(close(p).contentType("application/json").content("{\"confirmedProjectIds\":[" + project + "]}"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.status").value("PROCESSING"));
        assertEquals("REGISTERED", only(p).getStatus());
        assertFalse(users.existsById(p.id));
        assertEquals(Map.of(project, "DELETE"), outcomes(p));
    }

    @Test
    void aRealRequestStillSucceedsWhenTheWebsitesNoticeDeletedTheAccountFirst() throws Exception {
        Person p = person();
        when(website.deleteAccount(p.account)).thenAnswer(i -> {
            notice(p, Instant.now());
            java.util.concurrent.CompletableFuture.runAsync(changes::poll).get(30, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(users.existsById(p.id), "the notice finished the closure");
            return new DeleteAccountResult(true, null, null);
        });
        server().perform(close(p)).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.status").value("PROCESSING"));
        assertEquals("REGISTERED", only(p).getStatus());
    }

    private org.springframework.test.web.servlet.MockMvc server() {
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web).build();
    }

    @Test
    void anySignOfSomeoneElseKeepsAConfirmedProjectFromBeingDeleted() {
        Person p = person();
        Long other = person().id;
        Map<String, Long> it = new LinkedHashMap<>();
        for (String name : List.of("onlyMine", "invitation", "group", "agentChat", "event", "ddClient", "assistant",
                "intake", "time", "bill", "invoice")) it.put(name, project(p.id, "CASE"));
        save(blank(CollabEvent.class), Map.of("projectId", it.get("onlyMine"), "actorUserId", p.id, "kind", "SHARED"));
        save(blank(ProjectInvitation.class), Map.of("projectId", it.get("invitation"), "revokedAt", LocalDateTime.now()));
        save(blank(ImConversation.class), Map.of("projectId", it.get("group"), "ownerId", p.id));
        save(blank(ImConversation.class), Map.of("agentProjectId", it.get("agentChat"), "ownerId", other));
        save(blank(CollabEvent.class), Map.of("projectId", it.get("event"), "actorUserId", other, "kind", "PULLED"));
        save(blank(DdRequest.class), Map.of("projectId", it.get("ddClient")));
        save(blank(ClientAgent.class), Map.of("projectId", it.get("assistant"), "ownerUserId", p.id, "status", "ACTIVE"));
        save(blank(LawFirmMatterIntake.class), Map.of("projectId", it.get("intake")));
        save(blank(LawFirmTimeEntry.class), Map.of("projectId", it.get("time")));
        save(blank(LawFirmBill.class), Map.of("projectId", it.get("bill")));
        save(blank(LawFirmInvoice.class), Map.of("projectId", it.get("invoice")));

        deletion.deleteAccount(p.id, it.values());

        Map<String, String> expected = new HashMap<>();
        it.keySet().forEach(name -> expected.put(name, name.equals("onlyMine") ? "DELETE" : "REVIEW"));
        assertEquals(expected, named(it, outcomes(p)));
    }

    @ParameterizedTest
    @EnumSource(FirmStanding.class)
    void colleaguesMayTakeOverOnlyWhenNoFirmCanBeInvolved(FirmStanding standing) {
        Person p = person();
        Long shared = project(p.id, "CASE"), alone = project(p.id, "CASE");
        member(shared, person().id, "ADMIN");
        when(firms.firmOf(p.id)).thenReturn(new FirmLookup(standing, standing == FirmStanding.IN_FIRM ? "firm-1" : null));
        deletion.deleteAccount(p.id, List.of(alone));
        boolean free = standing == FirmStanding.CONFIRMED_NO_FIRM || standing == FirmStanding.NO_BINDING;
        assertEquals(Map.of(shared, free ? "OWNERLESS" : "REVIEW", alone, free ? "DELETE" : "REVIEW"), outcomes(p));
        assertNull(jdbc.queryForObject("select firm_id from project where id = ?", String.class, shared), "never filled in from the person");
    }

    @Test
    void onACaseLibraryAPersonWithoutAWebsiteAccountIsReviewed() {
        Person p = person(false);
        Long alone = project(p.id, "CASE");
        when(firms.firmOf(p.id)).thenReturn(new FirmLookup(FirmStanding.NO_BINDING, null));
        ReflectionTestUtils.setField(register, "caseLibrary", true);
        try {
            deletion.deleteAccount(p.id, List.of(alone));
        } finally {
            ReflectionTestUtils.setField(register, "caseLibrary", false);
        }
        assertEquals(Map.of(alone, "REVIEW"), outcomes(p));
    }

    @Test
    void closingOnTheWebsiteStopsWritingAtOnceAndLeavesProjectsForReview() {
        Person p = person();
        Long shared = project(p.id, "CASE"), scratch = project(p.id, Project.SCRATCH);
        member(shared, person().id, "ADMIN");
        notice(p, Instant.now());
        changes.poll();
        assertFalse(guard.hasActiveOwner(shared));
        assertFalse(guard.isOwnerless(shared));
        register.settlePending();
        assertEquals(Map.of(shared, "REVIEW", scratch, "DELETE"), outcomes(p));
    }

    @Test
    void aDecisionInterruptedHalfwayIsFinishedByTheNextRound() {
        Person p = person();
        Long first = project(p.id, "CASE"), second = project(p.id, "CASE");
        for (Long id : List.of(first, second)) member(id, person().id, "PARTICIPANT");
        deletion.deleteAccount(p.id);
        // As left behind by a process that stopped after deciding the first project.
        jdbc.update("update project set owner_state = 'UNVERIFIED' where id = ?", second);
        jdbc.update("update account_deletion_job set ownership_decided_at = null where user_id = ?", p.id);
        register.settlePending();
        assertEquals(Map.of(first, "OWNERLESS", second, "OWNERLESS"), outcomes(p));
        assertTrue(guard.isOwnerless(second));
    }

    @Test
    void aProjectTakenOverInTheMeantimeIsLeftAlone() {
        Person p = person();
        Long project = project(p.id, "CASE");
        Long colleague = person().id;
        member(project, colleague, "ADMIN");
        deletion.deleteAccount(p.id);
        jdbc.update("update project set user_id = ?, owner_state = 'ACTIVE' where id = ?", colleague, project);
        jdbc.update("update account_deletion_job set ownership_decided_at = null where user_id = ?", p.id);
        register.settlePending();
        assertEquals("ACTIVE", projects.readOwnerState(project));
        assertTrue(guard.hasActiveOwner(project));
    }

    // ---------- things running in the person's name ----------

    @Test
    void clientAssistantsAndStandingAssignmentsStopWithTheClosureAndOnlyThose() {
        Person p = person(), other = person();
        Long mine = project(p.id, "CASE"), theirs = project(other.id, "CASE"), untouched = project(other.id, "CASE");
        Object onMine = save(blank(ClientAgent.class), Map.of("projectId", mine, "ownerUserId", other.id, "status", "ACTIVE"));
        Object byMe = save(blank(ClientAgent.class), Map.of("projectId", theirs, "ownerUserId", p.id, "status", "ACTIVE"));
        Object none = save(blank(ClientAgent.class), Map.of("projectId", untouched, "ownerUserId", other.id, "status", "ACTIVE"));
        Object myAssignment = save(blank(AssistantAssignment.class), Map.of("projectId", theirs, "userId", p.id, "state", "ACTIVE"));
        Object finished = save(blank(AssistantAssignment.class), Map.of("projectId", theirs, "userId", p.id, "state", "COMPLETED"));
        Object theirAssignment = save(blank(AssistantAssignment.class), Map.of("projectId", theirs, "userId", other.id, "state", "ACTIVE"));

        deletion.deleteAccount(p.id);

        assertEquals(List.of("PAUSED", "PAUSED", "ACTIVE"), List.of(onMine, byMe, none).stream()
                .map(a -> jdbc.queryForObject("select status from client_agent where id = ?", String.class, id(a))).toList());
        assertEquals(List.of("PAUSED", "COMPLETED", "ACTIVE"), List.of(myAssignment, finished, theirAssignment).stream()
                .map(a -> jdbc.queryForObject("select state from assistant_assignment where id = ?", String.class, id(a))).toList());
        assertEquals("ACCOUNT_CLOSED", jdbc.queryForObject("select paused_reason from assistant_assignment where id = ?", String.class, id(myAssignment)));
    }

    /** Nobody is left to pay for what a colleague had running in the project (PR review). */
    @Test
    void colleaguesAssignmentsInAProjectThatLosesItsOwnerStopToo() {
        Person p = person(), other = person();
        Long mine = project(p.id, "CASE"), theirs = project(other.id, "CASE");
        Object here = save(blank(AssistantAssignment.class), Map.of("projectId", mine, "userId", other.id, "state", "ACTIVE"));
        Object done = save(blank(AssistantAssignment.class), Map.of("projectId", mine, "userId", other.id, "state", "COMPLETED"));
        Object elsewhere = save(blank(AssistantAssignment.class), Map.of("projectId", theirs, "userId", other.id, "state", "ACTIVE"));
        Object my = save(blank(AssistantAssignment.class), Map.of("projectId", mine, "userId", p.id, "state", "ACTIVE"));

        deletion.deleteAccount(p.id);

        assertEquals(Arrays.asList("PAUSED/NO_OWNER", "COMPLETED/null", "ACTIVE/null", "PAUSED/ACCOUNT_CLOSED"), List.of(here, done, elsewhere, my).stream()
                .map(a -> jdbc.queryForMap("select state, paused_reason from assistant_assignment where id = ?", id(a)))
                .map(r -> r.get("state") + "/" + r.get("paused_reason")).toList());
    }

    // ---------- fixtures ----------

    private record Person(Long id, String account) {}

    private Person person() { return person(true); }

    private Person person(boolean bound) {
        long n = SEQ.incrementAndGet();
        User u = new User();
        u.setUsername("closure-" + n);
        u.setPassword("synthetic");
        u.setDisplayName("synthetic " + n);
        Long id = users.saveAndFlush(u).getId();
        String account = "acc-" + n;
        if (bound) {
            AccountBinding b = new AccountBinding();
            b.setExternalAccountId(account);
            b.setUserId(id);
            b.setCreatedAt(LocalDateTime.now());
            bindings.saveAndFlush(b);
        }
        return new Person(id, account);
    }

    private Long project(Long owner, String type) {
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projects.saveAndFlush(p).getId();
    }

    private void member(Long project, Long user, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user);
        m.setRole(role);
        members.saveAndFlush(m);
    }

    private SignInChange notice(Person p, Instant at) {
        SignInChange change = new SignInChange(SEQ.incrementAndGet(), p.account, true, at, List.of(), true);
        list.add(change);
        last = change.id();
        return change;
    }

    private List<AccountDeletionJob> of(Person p) {
        return jobs.findAll().stream().filter(j -> p.id.equals(j.getUserId())).toList();
    }

    private AccountDeletionJob only(Person p) {
        List<AccountDeletionJob> rows = of(p);
        assertEquals(1, rows.size(), "one register row per closed account");
        return rows.get(0);
    }

    private Map<Long, String> outcomes(Person p) {
        assertNotNull(only(p).getOwnershipDecidedAt(), "decided");
        Map<Long, String> found = new HashMap<>();
        try {
            for (JsonNode n : new ObjectMapper().readTree(only(p).getCheckpointJson()).path("projects")) {
                assertEquals(projects.readCatalogUid(n.path("id").asLong()), n.path("uid").asText());
                found.put(n.path("id").asLong(), n.path("outcome").asText());
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        return found;
    }

    private static Map<String, String> named(Map<String, Long> ids, Map<Long, String> outcomes) {
        Map<String, String> named = new HashMap<>();
        ids.forEach((name, id) -> named.put(name, outcomes.get(id)));
        return named;
    }

    private static Object id(Object entity) { return ReflectionTestUtils.getField(entity, "id"); }

    private <T> T save(T entity, Map<String, Object> values) {
        values.forEach((k, v) -> ReflectionTestUtils.setField(entity, k, v));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> em.persist(entity));
        return entity;
    }

    /** An entity with every required column filled with something harmless. */
    private static <T> T blank(Class<T> type) {
        try {
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            T entity = constructor.newInstance();
            for (Field f : type.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Column c = f.getAnnotation(Column.class);
                boolean ownId = f.isAnnotationPresent(Id.class) && !f.isAnnotationPresent(GeneratedValue.class);
                if (!ownId && (c == null || c.nullable() || f.isAnnotationPresent(Id.class))) continue;
                f.setAccessible(true);
                if (f.get(entity) != null) continue;
                Class<?> t = f.getType();
                f.set(entity, t == String.class ? "s" + SEQ.incrementAndGet() : t == Long.class ? (Object) SEQ.incrementAndGet()
                        : t == Integer.class ? (Object) 0 : t == Boolean.class ? (Object) false : t == Instant.class ? Instant.now()
                        : t == LocalDateTime.class ? LocalDateTime.now() : t == LocalDate.class ? LocalDate.now()
                        : t == java.math.BigDecimal.class ? java.math.BigDecimal.ZERO : t.isEnum() ? t.getEnumConstants()[0] : null);
            }
            return entity;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
