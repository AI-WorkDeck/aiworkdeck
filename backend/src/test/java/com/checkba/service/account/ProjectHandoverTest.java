// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.controller.AuthController;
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
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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

    @Autowired com.checkba.service.lawfirm.LawFirmCloudService firmCloud;
    @Autowired com.checkba.controller.ProjectHandoverController handoverController;
    @Autowired com.checkba.controller.ProjectController projectController;
    @Autowired com.checkba.controller.ProjectMemberController memberController;
    @Autowired AccountClosureRegister closures;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired com.checkba.config.GlobalExceptionHandler advice;
    @Autowired com.checkba.version.cloud.GitHttpController git;
    @Autowired com.checkba.service.DeviceTokenService devices;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper mapper;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        when(firms.current(any())).thenThrow(new IllegalArgumentException("no firm"));
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.CONFIRMED_NO_FIRM, null));
    }

    // ---------- who may take over ----------

    @Test
    void onlyAdminsMayTakeOverWhileThereIsOne() {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN"), writer = member(c, "PARTICIPANT");
        assertEquals(new Standing("OWNERLESS", 1, true, false, false), handover.standing(c.project, admin));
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
        assertEquals(new Standing("UNVERIFIED", 1, false, false, false), handover.standing(c.project, admin));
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
        assertEquals(new Standing("ACTIVE", 2, false, false, false), after);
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
    void whoeverCouldNotHaveTakenOverIsNotToldWhoDid() {
        Case c = ownerless(null);
        Long first = member(c, "ADMIN"), client = member(c, "CLIENT"), reader = member(c, "READ_ONLY");
        handover.claim(c.project, first, 1);
        for (Long who : List.of(client, reader, user(null))) {
            HandoverException e = refused("not_eligible", 403, () -> handover.claim(c.project, who, 1));
            assertFalse(e.getMessage().contains("synthetic " + first), e.getMessage());
        }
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
        assertEquals(new Standing("OWNERLESS", 1, false, true, true), handover.standing(c.project, boss));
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

    // ---------- over HTTP ----------

    @Test
    void aProjectsDetailsSayWhoMayTakeItOver() throws Exception {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN"), reader = member(c, "READ_ONLY");
        JsonNode project = as(admin, get("/api/projects/" + c.project), 200);
        assertEquals("synthetic matter", project.path("name").asText(), "the project's own fields stay where they were");
        assertEquals("OWNERLESS", project.path("ownerState").asText());
        assertEquals(1, project.path("ownerRevision").asLong());
        assertTrue(project.path("canClaim").asBoolean());
        assertFalse(project.path("canAssign").asBoolean(true));
        assertFalse(project.path("firmMatter").asBoolean(true));
        assertFalse(as(reader, get("/api/projects/" + c.project), 200).path("canClaim").asBoolean(true));
        assertTrue(project.path("firmId").isMissingNode());
    }

    @Test
    void colleaguesInAFirmsMatterLearnThatTheFirmNamesItsOwner() throws Exception {
        Case c = ownerless("firm-a"), owned = project(null, "firm-a");
        JsonNode matter = as(member(c, "ADMIN"), get("/api/projects/" + c.project), 200);
        assertTrue(matter.path("firmMatter").asBoolean());
        assertFalse(matter.path("canClaim").asBoolean(true));
        assertFalse(as(owned.owner, get("/api/projects/" + owned.project), 200).path("firmMatter").asBoolean(true),
                "which firm a matter belongs to only matters while it has no owner");
    }

    // ---------- the firm's administrator, through the entry point the website and the desktop app share ----------

    @Test
    void theFirmsAdministratorSeesEachWaitingMatterWithWhoCouldOwnIt() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        ownerless("firm-other");
        Long boss = firmAdmin(firm), writer = member(c, "PARTICIPANT");
        member(c, "READ_ONLY");
        member(c, "CLIENT_VIEW");
        JsonNode list = firmCloud(boss, "list", Map.of()).path("projects");
        assertEquals(1, list.size(), list.toString());
        assertEquals(c.project, list.get(0).path("id").asLong());
        assertEquals(1, list.get(0).path("ownerRevision").asLong());
        assertEquals(1, list.get(0).path("candidates").size(), list.toString());
        assertEquals(writer, list.get(0).path("candidates").get(0).path("userId").asLong());
        assertEquals("synthetic " + writer, list.get(0).path("candidates").get(0).path("name").asText());
    }

    @Test
    void theFirmsAdministratorAddsSomeoneAndNamesThemTheOwner() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm), newcomer = user(null);
        inFirm(newcomer, firm);
        firmCloud(boss, "addMember", Map.of("projectId", c.project, "identifier", users.findById(newcomer).orElseThrow().getUsername()));
        assertEquals("PARTICIPANT", members.readRole(c.project, newcomer).orElseThrow());

        Map<String, Object> choice = Map.of("projectId", c.project, "targetUserId", newcomer, "expectedOwnerRevision", 1);
        assertThrows(IllegalStateException.class, () -> firmCloud(boss, "assign", choice), "not confirmed");
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
        Map<String, Object> confirmed = new java.util.HashMap<>(choice);
        confirmed.put("confirmed", true);
        firmCloud(boss, "assign", confirmed);
        assertEquals(newcomer, projects.readOwnerId(c.project));
        assertEquals(0, firmCloud(boss, "list", Map.of()).path("projects").size());
    }

    @Test
    void aRefusalReachesTheAdministratorInWords() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm), writer = member(c, "ADMIN");
        // The desktop app relays only what comes back as an ordinary answer, so this must not be an HTTP error of its own.
        String said = assertThrows(IllegalStateException.class, () -> firmCloud(boss, "assign",
                Map.of("projectId", c.project, "targetUserId", writer, "expectedOwnerRevision", 7, "confirmed", true))).getMessage();
        assertEquals(AccountClosureText.get("handover.changed", Map.of()), said);
    }

    @Test
    void nobodyElseInTheFirmReachesThese() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long writer = member(c, "ADMIN"), foreign = firmAdmin(firm + "-other");
        doReturn(new LawFirmAuthority.Member(writer, "acc", firm, "synthetic", false)).when(firms).current(writer);
        for (Long who : List.of(writer, foreign)) {
            assertEquals(0, firmCloud(who, "list", Map.of()).path("projects").size());
            assertThrows(RuntimeException.class, () -> firmCloud(who, "assign",
                    Map.of("projectId", c.project, "targetUserId", writer, "expectedOwnerRevision", 1, "confirmed", true)));
            assertThrows(RuntimeException.class, () -> firmCloud(who, "addMember",
                    Map.of("projectId", c.project, "identifier", users.findById(user(null)).orElseThrow().getUsername())));
        }
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
        assertEquals("cloud", firmCloud.featureOf("cloud.ownerless.assign"));
        assertFalse(firmCloud.pluginMayCall("lawfirm-management", "cloud.ownerless.assign"), "a plugin can't name owners");
    }

    private JsonNode firmCloud(Long user, String action, Map<String, Object> params) {
        return mapper.valueToTree(firmCloud.execute(user, "cloud.ownerless." + action, params));
    }

    @Test
    void nothingChangesHandsWithoutAnExplicitConfirmation() throws Exception {
        Case c = ownerless(null);
        Long admin = member(c, "ADMIN");
        for (String body : List.of("{}", "{\"expectedOwnerRevision\":1}", "{\"expectedOwnerRevision\":1,\"confirmed\":false}", "{\"confirmed\":true}")) {
            JsonNode answer = as(admin, json(post("/api/projects/" + c.project + "/claim-ownership"), body), 400);
            assertEquals("not_confirmed", answer.path("errorKind").asText());
        }
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
        JsonNode done = as(admin, json(post("/api/projects/" + c.project + "/claim-ownership"), "{\"expectedOwnerRevision\":1,\"confirmed\":true}"), 200);
        assertEquals("ACTIVE", done.path("data").path("ownerState").asText());
        assertEquals(admin, projects.readOwnerId(c.project));
    }

    @Test
    void aRefusalCarriesItsReason() throws Exception {
        Case c = ownerless("firm-a");
        Long admin = member(c, "ADMIN");
        JsonNode answer = as(admin, json(post("/api/projects/" + c.project + "/claim-ownership"), "{\"expectedOwnerRevision\":1,\"confirmed\":true}"), 403);
        assertEquals("firm_assignment_required", answer.path("errorKind").asText());
        assertEquals(1, answer.path("code").asInt());
    }

    @Test
    void aFirmsAdministratorFindsAndAssignsItsMattersWithoutAnOwner() throws Exception {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case mine = ownerless(firm), undecided = project("UNVERIFIED", firm), owned = project(null, firm), other = ownerless("firm-other");
        Long boss = firmAdmin(firm), writer = member(mine, "PARTICIPANT");
        JsonNode list = as(boss, get("/api/lawfirm/projects/ownerless"), 200).path("data");
        assertEquals(1, list.size(), list.toString());
        assertEquals(mine.project, list.get(0).path("id").asLong());
        assertEquals("synthetic matter", list.get(0).path("name").asText());
        assertEquals(1, list.get(0).path("ownerRevision").asLong());
        assertEquals(0, as(writer, get("/api/lawfirm/projects/ownerless"), 200).path("data").size());

        String to = "{\"targetUserId\":" + writer + ",\"expectedOwnerRevision\":1,\"confirmed\":";
        as(boss, json(post("/api/lawfirm/projects/" + mine.project + "/assign-owner"), to + "false}"), 400);
        as(boss, json(post("/api/lawfirm/projects/" + mine.project + "/assign-owner"), to + "true}"), 200);
        assertEquals(writer, projects.readOwnerId(mine.project));
    }

    @Test
    void theDesktopAppLearnsWhetherThisPersonMayTakeTheProjectOver() throws Exception {
        Case c = ownerless(null), owned = project(null, null);
        Long admin = member(c, "ADMIN"), reader = member(c, "READ_ONLY");
        JsonNode state = gitState(c.project, admin);
        assertEquals("project_ownerless", state.path("reason").asText());
        assertFalse(state.path("canWrite").asBoolean(true));
        assertTrue(state.path("canClaim").asBoolean());
        assertFalse(state.path("firmMatter").asBoolean(true));
        assertFalse(gitState(c.project, reader).path("canClaim").asBoolean(true));
        assertTrue(gitState(owned.project, owned.owner).path("canClaim").isMissingNode());
    }

    // ---------- before closing an account ----------

    @Test
    void theClosurePreviewSaysWhatWouldBecomeOfEachProject() throws Exception {
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.CONFIRMED_NO_FIRM, null));
        Long me = user(null);
        Long alone = owned(me, "CASE", null), shared = owned(me, "CASE", null), firm = owned(me, "CASE", "firm-a"),
                readOnlyColleague = owned(me, "CASE", null);
        owned(me, Project.SCRATCH, null);
        join(new Case(shared, me), user(null), "PARTICIPANT");
        join(new Case(readOnlyColleague, me), user(null), "READ_ONLY");
        jdbc.update("insert into project_file (project_id, user_id, name, file_size, is_folder, is_deleted, sort_order) values (?, ?, 'a.txt', 1234, false, false, 0)", shared, me);

        JsonNode data = as(me, get("/api/account/closure-preview"), 200).path("data");
        assertEquals(4, data.path("total").asLong(), "a hidden workspace is not a project to decide on");
        assertEquals("DELETE_WITH_ACCOUNT", preview(data, alone).path("group").asText());
        assertEquals("SHARED", preview(data, shared).path("group").asText());
        assertEquals(1234, preview(data, shared).path("bytes").asLong());
        assertEquals("FIRM", preview(data, firm).path("group").asText());
        assertEquals("REVIEW", preview(data, readOnlyColleague).path("group").asText());
        assertEquals(1, preview(data, alone).path("ownerRevision").asLong());
        assertEquals(0, jobs.findAll().stream().filter(j -> me.equals(j.getUserId())).count(), "looking changes nothing");
    }

    @Test
    void whenTheDirectoryCannotTellThePreviewPromisesNothing() throws Exception {
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.UNAVAILABLE_OR_UNKNOWN, null));
        Long me = user(null), alone = owned(me, "CASE", null);
        assertEquals("REVIEW", preview(as(me, get("/api/account/closure-preview"), 200).path("data"), alone).path("group").asText());
    }

    @Test
    void theClosurePreviewComesInPages() throws Exception {
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.CONFIRMED_NO_FIRM, null));
        Long me = user(null);
        for (int i = 0; i < 23; i++) owned(me, "CASE", null);
        JsonNode first = as(me, get("/api/account/closure-preview"), 200).path("data"), second = as(me, get("/api/account/closure-preview?page=1"), 200).path("data");
        assertEquals(20, first.path("items").size());
        assertEquals(3, second.path("items").size());
        assertEquals(23, second.path("total").asLong());
        assertTrue(first.path("items").get(19).path("projectId").asLong() < second.path("items").get(0).path("projectId").asLong());
    }

    /** dev-board#3098: the page for closing an account is on the website, which closes the account itself afterwards. */
    @Test
    void whatThePersonConfirmedOnTheWebsiteIsKeptForTheClosing() throws Exception {
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.CONFIRMED_NO_FIRM, null));
        Long me = user(null), mine = owned(me, "CASE", null), other = owned(me, "CASE", null), notMine = owned(user(null), "CASE", null);
        jdbc.update("insert into account_binding (user_id, external_account_id, created_at) values (?, ?, current_timestamp)", me, "acc-" + me);
        confirm(me, mine, other);
        confirm(me, mine, notMine, null);
        var job = jobs.findAll().stream().filter(j -> me.equals(j.getUserId())).toList();
        assertEquals(1, job.size(), "the last answer counts");
        assertEquals("PREPARING acc-" + me, job.get(0).getStatus() + " " + job.get(0).getExternalAccountId());
        assertEquals(List.of(mine), confirmed(me));
        assertNotEquals("UNVERIFIED", projects.findById(mine).orElseThrow().getOwnerState(), "nothing is closed yet");
        assertFalse(closures.isClosing(me));
        register(me);
        assertEquals(List.of(mine), confirmed(me));

        Long changedTheirMind = user(null), kept = owned(changedTheirMind, "CASE", null);
        confirm(changedTheirMind, kept);
        confirm(changedTheirMind);
        assertEquals(List.of(), confirmed(changedTheirMind));
        assertEquals(4010, as(null, post("/api/account/closure-confirmations").contentType(MediaType.APPLICATION_JSON).content("{}"), 200)
                .path("code").asInt(), "sign in first");
    }

    private void confirm(Long user, Long... ids) throws Exception {
        as(user, post("/api/account/closure-confirmations").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(java.util.Collections.singletonMap("projectIds", ids))), 200);
    }

    private List<Long> confirmed(Long user) throws Exception {
        List<Long> ids = new java.util.ArrayList<>();
        mapper.readTree(jobs.findAll().stream().filter(j -> user.equals(j.getUserId())).findFirst().orElseThrow().getCheckpointJson())
                .path("confirmed").forEach(id -> ids.add(id.asLong()));
        return ids;
    }

    // ---------- the owner asks a colleague to take over ----------

    @Test
    void anInvitationChangesNothingUntilTheColleagueAgrees() throws Exception {
        Case c = project(null, null);
        Long writer = member(c, "PARTICIPANT"), admin = member(c, "ADMIN");
        member(c, "CLIENT");
        jdbc.update("insert into project_file (project_id, user_id, name, file_size, is_folder, is_deleted, sort_order) values (?, ?, 'a.txt', 1234, false, false, 0)", c.project, c.owner);
        long id = invite(c, writer);
        assertEquals(c.owner, projects.readOwnerId(c.project));
        assertEquals(c.owner, projects.readCloudBillingOwnerId(c.project));

        JsonNode asked = as(writer, get("/api/projects/" + c.project), 200).path("handoverInvitation");
        assertEquals(id, asked.path("id").asLong());
        assertEquals("synthetic " + c.owner, asked.path("from").asText());
        assertEquals(1, asked.path("ownerRevision").asLong());
        assertEquals(1234, asked.path("bytes").asLong());
        assertEquals(id, as(writer, get("/api/projects/" + c.project + "/members"), 200).path("handoverInvitation").path("id").asLong(), "the desktop app reads the member list");
        for (Long other : List.of(admin, c.owner)) {
            assertTrue(as(other, get("/api/projects/" + c.project), 200).path("handoverInvitation").isMissingNode(), "only the person asked can answer");
            assertTrue(as(other, get("/api/projects/" + c.project + "/members"), 200).path("handoverInvitation").isMissingNode());
        }
        MessageCenterNotice sent = notice(c, writer);
        assertEquals("pending", sent.getActionState());
        assertTrue(sent.getTitle().contains("synthetic " + c.owner) && sent.getTitle().contains("synthetic matter"), sent.getTitle());

        JsonNode done = answer(c, id, writer, "accept", 200).path("data");
        assertEquals("ACTIVE", done.path("ownerState").asText());
        assertEquals(2, done.path("ownerRevision").asLong());
        assertEquals(writer, projects.readOwnerId(c.project));
        assertEquals(writer, projects.readCloudBillingOwnerId(c.project));
        verify(quota).storageChanging(c.owner);
        verify(quota).storageChanging(writer);
        assertTrue(permissions.hasWritePermission(c.project, c.owner), "the former owner stays a member");
        assertEquals("done", notice(c, writer).getActionState());
        for (Long told : List.of(c.owner, admin)) assertTrue(notice(c, told).getTitle().contains("synthetic " + writer), "colleagues and the former owner hear of it");
        assertEquals(3, noticesOf(c).size(), "clients hear nothing");
        answer(c, id, writer, "accept", 200);
        assertEquals(3, noticesOf(c).size(), "asking again changes nothing");
        assertEquals("ACCEPTED", invitationState(id));
    }

    @Test
    void anOwnerWithoutAMemberRowKeepsAccessAfterHandingOver() throws Exception {
        Case c = project(null, null);
        jdbc.update("delete from project_member where project_id = ?", c.project);
        Long writer = member(c, "PARTICIPANT");
        answer(c, invite(c, writer), writer, "accept", 200);
        assertTrue(permissions.hasWritePermission(c.project, c.owner));
    }

    @Test
    void onlyTheOwnerInvitesAndOnlyColleaguesWhoCanEdit() throws Exception {
        Case c = project(null, null);
        Long admin = member(c, "ADMIN"), reader = member(c, "READ_ONLY"), client = member(c, "CLIENT"), leaving = member(c, "PARTICIPANT");
        closing(leaving, "ACCEPTED");
        assertEquals("not_eligible", ask(c, admin, admin, 1, 403).path("errorKind").asText());
        for (Long who : List.of(reader, client, leaving, user(null), c.owner))
            assertEquals("not_eligible", ask(c, c.owner, who, 1, 403).path("errorKind").asText());
        assertEquals("owner_changed", ask(c, c.owner, admin, 7, 409).path("errorKind").asText());
        Case matter = project(null, "firm-a");
        assertEquals("firm_assignment_required", ask(matter, matter.owner, member(matter, "ADMIN"), 1, 403).path("errorKind").asText());
        assertEquals(0, noticesOf(c).size());
    }

    @Test
    void oneInvitationAtATime() throws Exception {
        Case c = project(null, null);
        Long first = member(c, "PARTICIPANT"), second = member(c, "ADMIN");
        long id = invite(c, first);
        assertEquals(id, invite(c, first), "asking the same person again is the same invitation");
        assertEquals(1, noticesOf(c).size());
        JsonNode refused = ask(c, c.owner, second, 1, 409);
        assertEquals("invitation_pending", refused.path("errorKind").asText());
        assertTrue(refused.path("message").asText().contains("synthetic " + first), refused.toString());
        answer(c, id, c.owner, "cancel", 200);
        answer(c, id, c.owner, "cancel", 200);
        assertEquals("cancelled", notice(c, first).getActionState());
        assertEquals("invitation_ended", answer(c, id, first, "accept", 409).path("errorKind").asText());
        assertTrue(as(first, get("/api/projects/" + c.project), 200).path("handoverInvitation").isMissingNode());
        answer(c, invite(c, second), second, "accept", 200);
        assertEquals(second, projects.readOwnerId(c.project));
    }

    @Test
    void theColleagueMayDeclineAndTheOwnerIsTold() throws Exception {
        Case c = project(null, null);
        Long writer = member(c, "PARTICIPANT");
        long id = invite(c, writer);
        answer(c, id, writer, "decline", 200);
        answer(c, id, writer, "decline", 200);
        assertEquals("DECLINED", invitationState(id));
        assertEquals(c.owner, projects.readOwnerId(c.project));
        assertEquals("done", notice(c, writer).getActionState());
        assertTrue(notice(c, c.owner).getTitle().contains("synthetic " + writer));
        assertEquals(2, noticesOf(c).size());
        assertEquals("invitation_ended", answer(c, id, writer, "accept", 409).path("errorKind").asText());
    }

    @Test
    void nobodyElseAnswersAnInvitation() throws Exception {
        Case c = project(null, null), elsewhere = project(null, null);
        Long writer = member(c, "PARTICIPANT"), admin = member(c, "ADMIN");
        long id = invite(c, writer);
        for (Long who : List.of(admin, c.owner, user(null))) for (String what : List.of("accept", "decline")) answer(c, id, who, what, 403);
        for (Long who : List.of(admin, writer)) answer(c, id, who, "cancel", 403);
        join(elsewhere, writer, "ADMIN");
        answer(elsewhere, id, writer, "accept", 403);
        as(writer, json(post("/api/projects/" + c.project + "/handover-invitations/" + id + "/accept"), "{\"expectedOwnerRevision\":1}"), 400);
        assertEquals("PENDING", invitationState(id));
    }

    @Test
    void agreeingChecksThePersonAgain() throws Exception {
        Case c = project(null, null);
        Long writer = member(c, "PARTICIPANT");
        long id = invite(c, writer);
        jdbc.update("update project_member set role = 'READ_ONLY' where project_id = ? and user_id = ?", c.project, writer);
        assertTrue(as(writer, get("/api/projects/" + c.project), 200).path("handoverInvitation").isMissingNode());
        assertEquals("not_eligible", answer(c, id, writer, "accept", 403).path("errorKind").asText());
        assertEquals(c.owner, projects.readOwnerId(c.project));
    }

    @Test
    void anInvitationRunsOutAfterFourteenDays() throws Exception {
        Case c = project(null, null);
        Long writer = member(c, "PARTICIPANT");
        long id = invite(c, writer);
        Instant ends = jdbc.queryForObject("select expires_at from project_handover_request where id = ?", java.sql.Timestamp.class, id).toInstant();
        assertEquals(14, java.time.Duration.between(Instant.now(), ends.plusSeconds(60)).toDays());
        expire(id, 1);
        assertTrue(as(writer, get("/api/projects/" + c.project), 200).path("handoverInvitation").isMissingNode());
        assertEquals("invitation_ended", answer(c, id, writer, "accept", 409).path("errorKind").asText());
        assertNotEquals(id, invite(c, writer), "the owner can ask again");
    }

    @Test
    void endedInvitationsAreForgottenAfterHalfAYear() throws Exception {
        Case old = project(null, null), recent = project(null, null), open = project(null, null);
        long forgotten = invite(old, member(old, "PARTICIPANT")), kept = invite(recent, member(recent, "PARTICIPANT")), pending = invite(open, member(open, "PARTICIPANT"));
        expire(forgotten, 181);
        expire(kept, 179);
        ReflectionTestUtils.invokeMethod(handover, "tidyInvitations");
        assertEquals(0, jdbc.queryForObject("select count(*) from project_handover_request where id = ?", Integer.class, forgotten));
        assertEquals("EXPIRED", invitationState(kept));
        assertEquals("cancelled", noticesOf(recent).get(0).getActionState());
        assertEquals("PENDING", invitationState(pending));
        assertEquals("pending", noticesOf(open).get(0).getActionState());
    }

    @Test
    void closingEitherAccountEndsTheInvitation() throws Exception {
        Case leaves = project(null, null), refused = project(null, null);
        Long writer = member(leaves, "ADMIN"), going = member(refused, "ADMIN");
        long first = invite(leaves, writer), second = invite(refused, going);
        register(leaves.owner);
        register(going);
        assertEquals("CANCELLED", invitationState(first));
        assertEquals("CANCELLED", invitationState(second));
        assertEquals("cancelled", notice(leaves, writer).getActionState());
        jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", leaves.project);
        jdbc.update("delete from app_users where id = ?", leaves.owner);
        assertEquals("invitation_ended", answer(leaves, first, writer, "accept", 409).path("errorKind").asText());
        assertEquals("OWNERLESS", projects.readOwnerState(leaves.project), "from here on the ordinary takeover applies");
    }

    @Test
    void theClosurePreviewOffersColleaguesAndShowsHowTheInvitationStands() throws Exception {
        when(firms.firmOf(any())).thenReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.CONFIRMED_NO_FIRM, null));
        Case c = project(null, null), matter = project(null, "firm-a");
        jdbc.update("update project set user_id = ? where id = ?", c.owner, matter.project);
        Long writer = member(c, "PARTICIPANT");
        member(c, "READ_ONLY");
        member(matter, "ADMIN");
        JsonNode before = preview(as(c.owner, get("/api/account/closure-preview"), 200).path("data"), c.project);
        assertEquals(1, before.path("candidates").size(), before.toString());
        assertEquals(writer, before.path("candidates").get(0).path("userId").asLong());
        assertEquals("synthetic " + writer, before.path("candidates").get(0).path("name").asText());
        assertTrue(before.path("invitation").isNull(), before.toString());
        assertEquals(0, preview(as(c.owner, get("/api/account/closure-preview"), 200).path("data"), matter.project).path("candidates").size(), "the firm decides");

        long id = invite(c, writer);
        assertEquals("PENDING", shownInvitation(c).path("state").asText());
        assertEquals(id, shownInvitation(c).path("id").asLong());
        assertEquals("synthetic " + writer, shownInvitation(c).path("name").asText());
        expire(id, 1);
        assertEquals("EXPIRED", shownInvitation(c).path("state").asText());
        answer(c, invite(c, writer), writer, "decline", 200);
        assertEquals("DECLINED", shownInvitation(c).path("state").asText());
    }

    private JsonNode shownInvitation(Case c) throws Exception {
        return preview(as(c.owner, get("/api/account/closure-preview"), 200).path("data"), c.project).path("invitation");
    }

    private long invite(Case c, Long to) throws Exception {
        JsonNode sent = ask(c, c.owner, to, 1, 200).path("data");
        assertEquals("PENDING", sent.path("state").asText());
        assertEquals(to, sent.path("toUserId").asLong());
        return sent.path("id").asLong();
    }

    private JsonNode ask(Case c, Long who, Long to, long revision, int status) throws Exception {
        return as(who, json(post("/api/projects/" + c.project + "/handover-invitations"), "{\"targetUserId\":" + to + ",\"expectedOwnerRevision\":" + revision + "}"), status);
    }

    private JsonNode answer(Case c, long id, Long who, String what, int status) throws Exception {
        return as(who, json(post("/api/projects/" + c.project + "/handover-invitations/" + id + "/" + what), "{\"expectedOwnerRevision\":1,\"confirmed\":true}"), status);
    }

    private String invitationState(long id) { return jdbc.queryForObject("select state from project_handover_request where id = ?", String.class, id); }

    private void expire(long id, int daysAgo) {
        jdbc.update("update project_handover_request set expires_at = ? where id = ?", java.sql.Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(daysAgo))), id);
    }

    private List<MessageCenterNotice> noticesOf(Case c) { return notices.findAll().stream().filter(n -> c.project.equals(n.getProjectId())).toList(); }

    private MessageCenterNotice notice(Case c, Long to) {
        List<MessageCenterNotice> found = noticesOf(c).stream().filter(n -> to.equals(n.getRecipientId())).toList();
        assertEquals(1, found.size());
        return found.get(0);
    }

    private void register(Long user) {
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
            users.lockStorageOwner(user);
            closures.register(user, null, null);
        });
        // Decided already, so the background pass leaves it alone.
        jdbc.update("update account_deletion_job set ownership_decided_at = ? where user_id = ?", java.sql.Timestamp.from(Instant.now()), user);
    }

    @Test
    void theFirmsAdministratorNeverAddsThemselvesOrSomeoneWhoCouldNotWorkThere() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm), client = user("client"), leaving = user(null), colleague = user(null);
        closing(leaving, "ACCEPTED");
        for (Long who : List.of(boss, client, leaving)) {
            String name = username(who);
            assertThrows(IllegalArgumentException.class, () -> firmCloud(boss, "addMember", Map.of("projectId", c.project, "identifier", name)));
            assertThrows(IllegalArgumentException.class, () -> permissions.addMember(c.project, name, "PARTICIPANT", boss));
            assertTrue(members.readRole(c.project, who).isEmpty());
        }
        assertFalse(permissions.hasReadPermission(c.project, boss));
        refused("not_eligible", 403, () -> handover.assign(c.project, boss, boss, 1));
        for (String role : List.of("ADMIN", "READ_ONLY"))
            assertThrows(IllegalArgumentException.class, () -> permissions.addMember(c.project, username(colleague), role, boss));
        assertTrue(members.readRole(c.project, colleague).isEmpty());
        permissions.addMember(c.project, username(colleague), "PARTICIPANT", boss);
        assertEquals("PARTICIPANT", members.readRole(c.project, colleague).orElseThrow());
    }

    @Test
    void addingNobodyIsRefusedBeforeAnyoneIsLookedUp() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm);
        User unlucky = users.findById(user(null)).orElseThrow();
        if (users.findByUsername("null").isEmpty()) {
            unlucky.setUsername("null");
            users.saveAndFlush(unlucky);
        }
        Map<String, Object> blank = Map.of("projectId", c.project, "identifier", " ");
        for (Map<String, Object> params : List.of(Map.<String, Object>of("projectId", c.project), blank))
            assertThrows(RuntimeException.class, () -> firmCloud(boss, "addMember", params));
        assertEquals(List.of(c.owner), members.findAll().stream().filter(m -> c.project.equals(m.getProjectId())).map(ProjectMember::getUserId).toList());
    }

    @Test
    void onlySomeoneOfTheFirmBecomesTheOwnerOfItsMatter() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm), outside = member(c, "ADMIN"), unknown = member(c, "PARTICIPANT"), inside = member(c, "PARTICIPANT");
        inFirm(outside, firm + "-other");
        doReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.NO_BINDING, null)).when(firms).firmOf(unknown);
        assertEquals(List.of(inside), handover.ownerlessOfFirm(boss).get(0).candidates().stream().map(ProjectHandoverService.Candidate::userId).toList());
        for (Long who : List.of(outside, unknown)) refused("not_eligible", 403, () -> handover.assign(c.project, boss, who, 1));
        doReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.UNAVAILABLE_OR_UNKNOWN, null)).when(firms).firmOf(inside);
        refused("directory_unavailable", 503, () -> handover.assign(c.project, boss, inside, 1));
        refused("directory_unavailable", 503, () -> handover.ownerlessOfFirm(boss));
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
        inFirm(inside, firm);
        handover.assign(c.project, boss, inside, 1);
        assertEquals(inside, projects.readOwnerId(c.project));
    }

    @Test
    void assigningAgainAfterItWorkedGivesTheSameAnswer() {
        String firm = "firm-" + SEQ.incrementAndGet();
        Case c = ownerless(firm);
        Long boss = firmAdmin(firm), other = firmAdmin(firm + "-other"), writer = member(c, "PARTICIPANT"), second = member(c, "PARTICIPANT");
        Map<String, Object> choice = Map.of("projectId", c.project, "targetUserId", writer, "expectedOwnerRevision", 1, "confirmed", true);
        firmCloud(boss, "assign", choice);
        firmCloud(boss, "assign", choice);
        assertEquals(new Standing("ACTIVE", 2, false, false, false), handover.assign(c.project, boss, writer, 1));
        assertEquals(2L, projects.findById(c.project).orElseThrow().getOwnerRevision());
        refused("not_eligible", 403, () -> handover.assign(c.project, other, writer, 1));
        refused("not_eligible", 403, () -> handover.assign(c.project, boss, second, 1));
        refused("not_eligible", 403, () -> handover.assign(c.project, boss, writer, 2));
    }

    @Test
    void whoeverCouldNotTakeOverIsNotToldHowTheProjectStands() {
        for (Case c : List.of(project("UNVERIFIED", null), ownerless("firm-a"), project("UNVERIFIED", "firm-a"))) {
            Long writer = member(c, "PARTICIPANT");
            for (Long who : List.of(member(c, "CLIENT"), member(c, "READ_ONLY"), user(null))) refused("not_eligible", 403, () -> handover.claim(c.project, who, 1));
            String kind = projects.readFirmId(c.project) == null ? "ownership_unverified" : "firm_assignment_required";
            assertEquals(kind, assertThrows(HandoverException.class, () -> handover.claim(c.project, writer, 1)).kind());
        }
    }

    @Test
    void theStorageOfWhoeverOwnedItWhenTheLocksWereTakenIsWhatChanges() {
        Case c = ownerless(null);
        Long writer = member(c, "ADMIN"), between = user(null);
        var beforeTheLocks = org.mockito.Mockito.mock(ProjectRepository.class, org.mockito.AdditionalAnswers.delegatesTo(projects));
        doReturn(between).when(beforeTheLocks).readOwnerId(c.project);
        org.springframework.test.util.ReflectionTestUtils.setField(handover, "projects", beforeTheLocks);
        try {
            refused("owner_changed", 409, () -> handover.claim(c.project, writer, 1));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(handover, "projects", projects);
        }
        verify(quota, never()).storageChanging(between);
        assertEquals("OWNERLESS", projects.readOwnerState(c.project));
    }

    // ---------- the desktop app, fed with this library's own answers ----------

    @Test
    void theDesktopAppSeesThatThereIsNoOwnerWhileTheirAccountIsStillThere() throws Exception {
        for (boolean accountGone : List.of(false, true)) {
            Case c = ownerless(null);
            if (!accountGone) stillThere(c);
            Long writer = member(c, "PARTICIPANT");
            var desktop = desktop(c, writer);
            Map<String, Object> seen = desktop.cloud().checkCloud(LOCAL);
            assertEquals("OWNERLESS", seen.get("ownerState"));
            assertEquals(true, seen.get("canClaim"));
            var refused = assertThrows(com.checkba.version.VersionException.class, () -> desktop.cloud().uploadToCloud(LOCAL, false));
            assertEquals(com.checkba.version.VersionException.PROJECT_OWNERLESS, refused.getKind());
            assertEquals(true, desktop.remote().getPendingUpload());
        }
    }

    @Test
    void theDesktopAppKeepsChangesWhileTheOwnershipIsBeingChecked() throws Exception {
        for (boolean accountGone : List.of(false, true)) {
            Case c = project("UNVERIFIED", null);
            if (!accountGone) stillThere(c);
            Long writer = member(c, "PARTICIPANT");
            var desktop = desktop(c, writer);
            Map<String, Object> seen = desktop.cloud().checkCloud(LOCAL);
            assertEquals("UNVERIFIED", seen.get("ownerState"));
            assertEquals(false, seen.get("canClaim"));
            var refused = assertThrows(com.checkba.version.VersionException.class, () -> desktop.cloud().uploadToCloud(LOCAL, false));
            assertTrue(refused.getMessage().contains("归属正在核对，改动已保存在本机"), refused.getMessage());
            assertFalse(refused.getMessage().contains("接手"), refused.getMessage());
            assertEquals(true, desktop.remote().getPendingUpload());
        }
    }

    /** The page is tested with this file, so it has to be what the desktop app really says. */
    @Test
    void theDesktopAppPassesTheInvitationOnTheWayThePageReadsIt() throws Exception {
        Case c = project(null, null);
        Long colleague = member(c, "PARTICIPANT");
        handover.invite(c.project, c.owner, colleague, 1);
        com.fasterxml.jackson.databind.node.ObjectNode said = mapper.valueToTree(desktop(c, colleague).cloud().checkCloud(LOCAL));
        com.fasterxml.jackson.databind.node.ObjectNode page = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                Path.of("../frontend/tests/project-home/fixtures/desktop-handover-invitation.json").toFile());
        said.retain("linked", "ownerState", "ownerRevision", "canClaim", "firmMatter", "myRole", "ownerName", "handoverInvitation");
        assertEquals(shape(page), shape(said), said.toString());
        for (String same : List.of("linked", "ownerState", "myRole")) assertEquals(page.path(same), said.path(same));
    }

    private static Map<String, Object> shape(JsonNode node) {
        Map<String, Object> shape = new java.util.TreeMap<>();
        node.fields().forEachRemaining(f -> shape.put(f.getKey(), f.getValue().isObject() ? shape(f.getValue()) : f.getValue().getNodeType()));
        return shape;
    }

    private static final long LOCAL = com.checkba.version.DesktopLibraryClient.LOCAL;

    private com.checkba.version.DesktopLibraryClient desktop(Case c, Long user) throws Exception {
        Map<String, String> answers = new java.util.HashMap<>();
        for (String path : List.of("/api/projects/" + c.project + "/members", "/api/projects/" + c.project)) answers.put(path, as(user, get(path), 200).toString());
        return com.checkba.version.DesktopLibraryClient.of(c.project, user, username(user), path -> java.util.Objects.requireNonNull(answers.get(path), path));
    }

    /** Their account is still in the database: nothing is deleted yet. */
    private void stillThere(Case c) {
        Long owner = user(null);
        jdbc.update("update project set user_id = ?, cloud_billing_owner_id = ? where id = ?", owner, owner, c.project);
        jdbc.update("update project_member set user_id = ? where project_id = ? and user_id = ?", owner, c.project, c.owner);
    }

    private String username(Long user) { return users.findById(user).orElseThrow().getUsername(); }

    // ---------- fixtures ----------

    private JsonNode as(Long user, MockHttpServletRequestBuilder request, int status) throws Exception {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("synthetic")).thenReturn(user);
            var response = MockMvcBuilders.standaloneSetup(handoverController, projectController, memberController).setControllerAdvice(advice)
                    .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper)).build()
                    .perform(request.header("X-Session-Id", "synthetic")).andReturn().getResponse();
            String body = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(status, response.getStatus(), body);
            return mapper.readTree(body);
        }
    }

    private JsonNode gitState(Long project, Long user) throws Exception {
        String login = java.util.Base64.getEncoder().encodeToString(("device:" + devices.issue(user, "synthetic").plaintext()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var response = MockMvcBuilders.standaloneSetup(git).build()
                .perform(get("/git/" + project + ".git/awd-cloud-state").header("Authorization", "Basic " + login)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return mapper.readTree(response.getContentAsString()).path("cloudAccess");
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType("application/json").content(body);
    }

    private static JsonNode preview(JsonNode data, Long project) {
        for (JsonNode item : data.path("items")) if (item.path("projectId").asLong() == project) return item;
        return fail("not listed: " + project + " in " + data);
    }

    private Long owned(Long owner, String type, String firm) {
        Long id = project(null, firm).project;
        jdbc.update("delete from project_member where project_id = ?", id);
        jdbc.update("update project set user_id = ?, project_type = ? where id = ?", owner, type, id);
        return id;
    }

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

    private void inFirm(Long user, String firm) {
        doReturn(new LawFirmAuthority.FirmLookup(LawFirmAuthority.FirmStanding.IN_FIRM, firm)).when(firms).firmOf(user);
    }

    /** Whoever is in a firm's matter works there, unless the test says otherwise. */
    private void join(Case c, Long user, String role) {
        String firm = projects.readFirmId(c.project);
        if (firm != null) inFirm(user, firm);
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
