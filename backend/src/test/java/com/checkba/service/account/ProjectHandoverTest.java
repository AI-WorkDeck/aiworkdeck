// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.MessageCenterNotice;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountDeletionJobRepository;
import com.checkba.repository.MessageCenterNoticeRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.ProjectHandoverService.HandoverException;
import com.checkba.service.account.ProjectHandoverService.Standing;
import com.checkba.service.collab.DirectoryUnavailableException;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** Who may become the owner of a project whose owner closed their account, and what changes when they do (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-handover;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class ProjectHandoverTest {
    private static final AtomicLong SEQ = new AtomicLong();

    @Autowired ProjectHandoverService handover;
    @Autowired ProjectMemberService permissions;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired MessageCenterNoticeRepository notices;
    @Autowired AccountDeletionJobRepository jobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.checkba.service.site.SiteProfileService site;
    @Value("${account.sign-in-changes.reader:cloud}") String instance;
    @MockBean MobileBillingClient website;
    @MockBean LawFirmAuthority firms;
    @SpyBean CloudStorageQuotaService quota;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        when(firms.current(any())).thenThrow(new IllegalArgumentException("no firm"));
    }

    // ---------- who may take over ----------

    @Test
    void onlyAdminsMayTakeOverWhileThereIsOne() {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN"), writer = member(c, "PARTICIPANT");
        assertEquals(new Standing("OWNERLESS", 1, true, false), handover.standing(c.project, admin));
        assertFalse(handover.standing(c.project, writer).canClaim());
        refused("not_eligible", 403, () -> handover.claim(c.project, writer, 1));
        assertEquals(c.owner, projects.readOwnerId(c.project));
    }

    @Test
    void aParticipantMayTakeOverWhenNoAdminIsLeft() {
        Case c = ownerless(null);
        Long gone = member(c, "ADMIN"), closing = member(c, "ADMIN"), writer = member(c, "PARTICIPANT");
        jdbc.update("delete from app_users where id = ?", gone);
        closing(closing, "ACCEPTED");
        assertTrue(handover.standing(c.project, writer).canClaim());
        handover.claim(c.project, writer, 1);
        assertEquals(writer, projects.readOwnerId(c.project));
    }

    @Test
    void readersClientsStrangersTheFormerOwnerAndPeopleLeavingAreRefused() {
        Case c = ownerless(null);
        Long reader = member(c, "READ_ONLY"), client = member(c, "CLIENT"), stranger = user(null);
        Long accountClient = user("CLIENT");
        join(c, accountClient, "PARTICIPANT");
        Long closing = member(c, "PARTICIPANT");
        closing(closing, "REGISTERED");
        for (Long who : List.of(reader, client, stranger, accountClient, closing, c.owner)) {
            assertFalse(handover.standing(c.project, who).canClaim());
            refused("not_eligible", 403, () -> handover.claim(c.project, who, 1));
        }
    }

    @Test
    void anOpenOrRefusedClosureRequestDoesNotStandInTheWay() {
        Case c = ownerless(null);
        Long writer = member(c, "PARTICIPANT");
        closing(writer, "PREPARING");
        closing(writer, "ABORTED");
        assertTrue(handover.standing(c.project, writer).canClaim());
    }

    @Test
    void anUndecidedProjectCannotBeTakenOver() {
        Case c = project("UNVERIFIED", null);
        Long admin = member(c, "ADMIN");
        assertEquals(new Standing("UNVERIFIED", 1, false, false), handover.standing(c.project, admin));
        refused("ownership_unverified", 409, () -> handover.claim(c.project, admin, 1));
    }

    @Test
    void aMissingOwnerWithoutADecisionCountsAsUndecided() {
        Case c = project(null, null);
        Long admin = member(c, "ADMIN");
        jdbc.update("delete from app_users where id = ?", c.owner);
        assertEquals("UNVERIFIED", handover.standing(c.project, admin).ownerState());
        refused("ownership_unverified", 409, () -> handover.claim(c.project, admin, 1));
    }

    @Test
    void aFirmsMatterIsAssignedNotTakenOver() {
        Case c = ownerless("firm-a");
        Long admin = member(c, "ADMIN");
        assertFalse(handover.standing(c.project, admin).canClaim());
        refused("firm_assignment_required", 403, () -> handover.claim(c.project, admin, 1));
    }

    // ---------- what taking over changes ----------

    @Test
    void takingOverMakesThePersonOwnerAndMovesTheStorage() {
        Case c = ownerless(null);
        Long writer = member(c, "PARTICIPANT");
        Standing after = handover.claim(c.project, writer, 1);
        assertEquals(new Standing("ACTIVE", 2, false, false), after);
        Project p = projects.findById(c.project).orElseThrow();
        assertEquals(writer, p.getUserId());
        assertEquals(writer, p.getCloudBillingOwnerId());
        assertEquals("PERSONAL", p.getCloudOwnership());
        assertEquals("ACTIVE", p.getOwnerState());
        assertEquals(2, p.getOwnerRevision());
        assertEquals("ADMIN", members.readRole(c.project, writer).orElseThrow(), "listed like any other owner");
        assertTrue(permissions.hasWritePermission(c.project, writer));
        verify(quota).storageChanging(writer);
        verify(quota, never()).storageChanging(c.owner);
        assertEquals(1, jdbc.queryForObject("select count(*) from collab_event where project_id = ? and kind = 'OWNER_CHANGED' "
                + "and actor_user_id = ? and target_user_id = ?", Integer.class, c.project, writer, writer));
    }

    @Test
    void aProjectNobodyIsBilledForStaysThatWay() {
        Case c = ownerless(null);
        jdbc.update("update project set cloud_billing_owner_id = null, cloud_ownership = null where id = ?", c.project);
        Long writer = member(c, "PARTICIPANT");
        handover.claim(c.project, writer, 1);
        assertNull(projects.readCloudBillingOwnerId(c.project));
    }

    @Test
    void theOtherColleaguesAreToldOnceAndClientsAreNot() {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN"), reader = member(c, "READ_ONLY");
        member(c, "CLIENT");
        handover.claim(c.project, admin, 1);
        handover.claim(c.project, admin, 1);
        List<MessageCenterNotice> sent = notices.findAll().stream().filter(n -> c.project.equals(n.getProjectId())).toList();
        assertEquals(Set.of(reader), sent.stream().map(MessageCenterNotice::getRecipientId).collect(Collectors.toSet()));
        assertEquals(1, sent.size());
        assertTrue(sent.get(0).getTitle().contains("synthetic matter"), sent.get(0).getTitle());
    }

    @Test
    void askingAgainAfterItWorkedGivesTheSameAnswer() {
        Case c = ownerless(null);
        Long writer = member(c, "PARTICIPANT");
        Standing first = handover.claim(c.project, writer, 1);
        assertEquals(first, handover.claim(c.project, writer, 1));
        assertEquals(2, projects.findById(c.project).orElseThrow().getOwnerRevision());
        verify(quota, times(1)).storageChanging(writer);
    }

    @Test
    void whoeverComesSecondIsToldWhoTookOver() {
        Case c = ownerless(null);
        Long first = member(c, "ADMIN"), second = member(c, "ADMIN");
        handover.claim(c.project, first, 1);
        HandoverException e = refused("owner_changed", 409, () -> handover.claim(c.project, second, 1));
        assertTrue(e.getMessage().contains("synthetic " + first), e.getMessage());
    }

    @Test
    void anOutdatedPageIsRefused() {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN");
        refused("owner_changed", 409, () -> handover.claim(c.project, admin, 0));
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
    }

    @Test
    void ofTwoAtTheSameMomentOneSucceeds() throws Exception {
        for (int round = 0; round < 5; round++) {
            Case c = ownerless(null);
            List<Long> both = List.of(member(c, "ADMIN"), member(c, "ADMIN"));
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<String>> answers = both.stream().map(who -> pool.submit(() -> {
                    go.await();
                    try {
                        handover.claim(c.project, who, 1);
                        return "ok";
                    } catch (HandoverException e) {
                        return e.kind();
                    }
                })).toList();
                go.countDown();
                assertEquals(Set.of("ok", "owner_changed"), Set.of(answers.get(0).get(), answers.get(1).get()));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    // ---------- a firm's matter ----------

    @Test
    void anAdministratorOfTheSameFirmAssignsAnOwnerWithoutBecomingOneOrAMember() {
        Case c = ownerless("firm-a");
        Long boss = firmAdmin("firm-a"), writer = member(c, "PARTICIPANT");
        assertEquals(new Standing("OWNERLESS", 1, false, true), handover.standing(c.project, boss));
        assertEquals("ACTIVE", handover.assign(c.project, boss, writer, 1).ownerState());
        assertEquals(writer, projects.readOwnerId(c.project));
        assertEquals("firm-a", projects.findById(c.project).orElseThrow().getFirmId());
        assertFalse(permissions.hasReadPermission(c.project, boss));
        // The administrator did it, so the new owner is among those told.
        assertEquals(Set.of(writer), notices.findAll().stream().filter(n -> c.project.equals(n.getProjectId()))
                .map(MessageCenterNotice::getRecipientId).collect(Collectors.toSet()));
    }

    @Test
    void assigningNeedsAnAdministratorOfThatFirm() {
        Case c = ownerless("firm-a");
        Long writer = member(c, "ADMIN"), other = firmAdmin("firm-b"), colleague = user(null);
        doReturn(new LawFirmAuthority.Member(colleague, "acc", "firm-a", "synthetic", false)).when(firms).current(colleague);
        for (Long who : List.of(writer, other, colleague)) {
            assertFalse(handover.standing(c.project, who).canAssign());
            refused("not_eligible", 403, () -> handover.assign(c.project, who, writer, 1));
        }
        Case personal = ownerless(null);
        Long boss = firmAdmin("firm-a"), member = member(personal, "ADMIN");
        refused("not_eligible", 403, () -> handover.assign(personal.project, boss, member, 1));
    }

    @Test
    void onlySomeoneWhoCanAlreadyEditIsAssigned() {
        Case c = ownerless("firm-a");
        Long boss = firmAdmin("firm-a"), reader = member(c, "READ_ONLY"), leaving = member(c, "ADMIN");
        closing(leaving, "ACCEPTED");
        for (Long who : List.of(boss, reader, leaving, user(null)))
            refused("not_eligible", 403, () -> handover.assign(c.project, boss, who, 1));
    }

    @Test
    void anUnreachableDirectoryIsNotARefusal() {
        Case c = ownerless("firm-a");
        Long boss = user(null), writer = member(c, "PARTICIPANT");
        doThrow(new DirectoryUnavailableException("down")).when(firms).current(boss);
        assertFalse(handover.standing(c.project, boss).canAssign());
        refused("directory_unavailable", 503, () -> handover.assign(c.project, boss, writer, 1));
    }

    @Test
    void aFirmsAdministratorManagesTheMembersOfAMatterWithoutAnOwnerAndNothingElse() {
        Case c = ownerless("firm-a");
        Long boss = firmAdmin("firm-a"), other = firmAdmin("firm-b");
        String newcomer = users.findById(user(null)).orElseThrow().getUsername();
        assertTrue(permissions.managesMembers(c.project, boss));
        assertFalse(permissions.managesMembers(c.project, other));
        permissions.addMember(c.project, newcomer, "PARTICIPANT", boss);
        assertEquals("PARTICIPANT", members.readRole(c.project, users.findByUsername(newcomer).orElseThrow().getId()).orElseThrow());
        assertFalse(permissions.hasReadPermission(c.project, boss));
        assertFalse(permissions.hasCleanupPermission(c.project, boss));
        assertThrows(IllegalArgumentException.class, () -> permissions.addMember(c.project, newcomer, "PARTICIPANT", other));

        jdbc.update("update project set owner_state = 'UNVERIFIED' where id = ?", c.project);
        assertFalse(permissions.managesMembers(c.project, boss));
        jdbc.update("update project set owner_state = 'ACTIVE' where id = ?", c.project);
        assertFalse(permissions.managesMembers(c.project, boss));
    }

    // ---------- fixtures ----------

    private record Case(Long project, Long owner) {}

    private static HandoverException refused(String kind, int status, org.junit.jupiter.api.function.Executable call) {
        HandoverException e = assertThrows(HandoverException.class, call);
        assertEquals(kind, e.kind());
        assertEquals(status, e.status().value());
        return e;
    }

    private Case ownerless(String firm) { return project("OWNERLESS", firm); }

    private Case project(String state, String firm) {
        Long owner = user(null);
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        p.setFirmId(firm);
        p.setCloudBillingOwnerId(owner);
        p.setCloudOwnership("PERSONAL");
        p.setOwnerRevision(1L);
        Long id = projects.saveAndFlush(p).getId();
        Case c = new Case(id, owner);
        join(c, owner, "ADMIN");
        jdbc.update("update project set owner_state = ? where id = ?", state, id);
        if (state != null) jdbc.update("delete from app_users where id = ?", owner);
        return c;
    }

    private Long member(Case c, String role) {
        Long id = user(null);
        join(c, id, role);
        return id;
    }

    private void join(Case c, Long user, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(c.project);
        m.setUserId(user);
        m.setRole(role);
        members.saveAndFlush(m);
    }

    private Long user(String role) {
        User u = new User();
        u.setUsername("handover-" + SEQ.incrementAndGet());
        u.setPassword("synthetic");
        u.setDisplayName("synthetic");
        if (role != null) u.setRole(role);
        u = users.saveAndFlush(u);
        u.setDisplayName("synthetic " + u.getId());
        return users.saveAndFlush(u).getId();
    }

    private Long firmAdmin(String firm) {
        Long id = user(null);
        doReturn(new LawFirmAuthority.Member(id, "acc-" + id, firm, "synthetic", true)).when(firms).current(id);
        return id;
    }

    private void closing(Long user, String status) {
        AccountDeletionJob job = new AccountDeletionJob();
        job.setId(java.util.UUID.randomUUID().toString());
        job.setSiteId(site.statisticsSite());
        job.setInstanceId(instance);
        job.setEventId("app:" + job.getId());
        job.setUserId(user);
        job.setRequestedAt(Instant.now());
        job.setPolicyVersion("test");
        job.setStatus(status);
        // Decided already, so the background pass leaves it alone.
        job.setOwnershipDecidedAt(Instant.now());
        jobs.saveAndFlush(job);
    }
}
