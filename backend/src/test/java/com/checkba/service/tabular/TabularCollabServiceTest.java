// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.TabularAuditEvent;
import com.checkba.model.entity.User;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularAuditEventRepository;
import com.checkba.repository.TabularCellCommentRepository;
import com.checkba.repository.TabularRowAssignmentRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for Tabular Review Track C collaboration (dev-board#2558):
 * row assignees (single & batch, strict member validation), cell comments (threaded, resolve/reopen, IDOR check),
 * immutable append-only audit log (lawyer + AI extraction hook), server-side lock check, and table deletion cleanup.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:tabular-collab-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TabularCollabServiceTest {

    @Autowired PluginDocRepository docs;
    @Autowired PluginDocEntryRepository docEntries;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRepo;
    @Autowired ProjectInvitationRepository invitations;
    @Autowired UserRepository users;
    @Autowired TabularRowAssignmentRepository assignments;
    @Autowired TabularCellCommentRepository comments;
    @Autowired TabularAuditEventRepository auditEvents;
    @Autowired com.checkba.repository.MessageCenterNoticeRepository notices;
    @Autowired PlatformTransactionManager tx;

    PluginDocService docService;
    ProjectMemberService memberService;
    TabularCollabService collabService;

    User owner;
    User lawyerA;
    User readOnlyMember;
    User clientUser;
    User outsider;
    Project project;
    String tableId;

    @BeforeEach
    void setUp() {
        auditEvents.deleteAll();
        notices.deleteAll();
        comments.deleteAll();
        assignments.deleteAll();
        docEntries.deleteAll();
        docs.deleteAll();
        memberRepo.deleteAll();
        projects.deleteAll();
        users.deleteAll();

        owner = saveUser("owner1", "Partner Zhang", "USER", "partner@firm.test");
        lawyerA = saveUser("lawyerA", "Lawyer Li", "USER", "li@firm.test");
        readOnlyMember = saveUser("ro1", "Paralegal Wang", "USER", "wang@firm.test");
        clientUser = saveUser("client1", "Client Zhao", "CLIENT", "client@corp.test");
        outsider = saveUser("outsider1", "Stranger", "USER", "outsider@other.test");

        project = new Project();
        project.setName("Project Alpha");
        project.setProjectType("MA");
        project.setListedCompanyName("Alpha Corp");
        project.setTargetCompanyName("Target Co");
        project.setUserId(owner.getId());
        project = projects.save(project);

        addMember(project.getId(), lawyerA.getId(), "PARTICIPANT");
        addMember(project.getId(), readOnlyMember.getId(), "READ_ONLY");
        addMember(project.getId(), clientUser.getId(), "CLIENT_NAMED");

        docService = new PluginDocService(docs, docEntries, users, tx);
        memberService = new ProjectMemberService(memberRepo, users, projects, invitations);
        collabService = new TabularCollabService(docService, docEntries, memberService, memberRepo,
                projects, users, assignments, comments, auditEvents);
        docService.setDeletionListeners(List.of(collabService));

        tableId = (String) docService.create("tabular-review", project.getId(), owner.getId(),
                "Material Contracts", "tabular-review.table").get("id");
    }

    private User saveUser(String username, String displayName, String role, String email) {
        User u = new User();
        u.setUsername(username);
        u.setDisplayName(displayName);
        u.setPassword("secret");
        u.setRole(role);
        u.setEmail(email);
        return users.save(u);
    }

    private void addMember(Long projectId, Long userId, String role) {
        ProjectMember pm = new ProjectMember();
        pm.setProjectId(projectId);
        pm.setUserId(userId);
        pm.setRole(role);
        memberRepo.save(pm);
    }

    @Test
    @DisplayName("Assignable members list excludes CLIENT and outsiders, returns caller capabilities, leaks no email/phone")
    @SuppressWarnings("unchecked")
    void assignableMembersList() {
        Map<String, Object> res = collabService.listAssignableMembers(project.getId(), owner.getId());
        assertEquals(owner.getId(), res.get("currentUserId"));
        assertEquals(true, res.get("canWrite"));
        assertEquals(true, res.get("canShare"));

        List<Map<String, Object>> members = (List<Map<String, Object>>) res.get("members");
        assertEquals(3, members.size(), "Owner + Lawyer A + Read-only member; CLIENT excluded");
        for (Map<String, Object> m : members) {
            assertFalse(m.containsKey("email"));
            assertFalse(m.containsKey("phone"));
            assertFalse(m.containsKey("password"));
            assertFalse(clientUser.getId().equals(m.get("userId")));
        }

        // Non-admin PARTICIPANT can write but cannot share
        Map<String, Object> lawyerRes = collabService.listAssignableMembers(project.getId(), lawyerA.getId());
        assertEquals(true, lawyerRes.get("canWrite"));
        assertEquals(false, lawyerRes.get("canShare"));
    }

    @Test
    @DisplayName("Single & batch row assignment persists, logs audit, and strictly rejects non-members and CLIENT")
    @SuppressWarnings("unchecked")
    void rowAssignmentsValidationAndAudit() {
        // Reject outsider
        PluginBridgeException ex1 = assertThrows(PluginBridgeException.class,
                () -> collabService.assignRows("tabular-review", project.getId(), tableId,
                        owner.getId(), List.of(101L), outsider.getId()));
        assertEquals("invalid_params", ex1.code());

        // Reject CLIENT user
        PluginBridgeException ex2 = assertThrows(PluginBridgeException.class,
                () -> collabService.assignRows("tabular-review", project.getId(), tableId,
                        owner.getId(), List.of(101L), clientUser.getId()));
        assertEquals("invalid_params", ex2.code());

        // Batch assign 3 rows to Lawyer A
        Map<String, Object> batch = collabService.assignRows("tabular-review", project.getId(), tableId,
                owner.getId(), List.of(101L, 102L, 103L), lawyerA.getId());
        Map<String, Object> assigned = (Map<String, Object>) batch.get("assignments");
        assertEquals(3, assigned.size());
        Map<String, Object> a101 = (Map<String, Object>) assigned.get("101");
        assertEquals(lawyerA.getId(), a101.get("assigneeUserId"));
        assertEquals("Lawyer Li", a101.get("assigneeName"));
        assertEquals(owner.getId(), a101.get("assignedBy"));
        assertNotNull(a101.get("assignedAt"));

        // Verify persisted in listAssignments
        Map<String, Object> listed = (Map<String, Object>) collabService.listAssignments(
                "tabular-review", project.getId(), tableId).get("assignments");
        assertEquals(3, listed.size());

        // Unassign row 102
        collabService.assignRows("tabular-review", project.getId(), tableId,
                owner.getId(), List.of(102L), null);
        Map<String, Object> listedAfter = (Map<String, Object>) collabService.listAssignments(
                "tabular-review", project.getId(), tableId).get("assignments");
        assertEquals(2, listedAfter.size());
        assertNull(listedAfter.get("102"));

        // Verify ASSIGNEE_CHANGED audit events recorded on row 102 (assign -> unassign)
        List<Map<String, Object>> timeline = (List<Map<String, Object>>) collabService.listAudit(
                "tabular-review", project.getId(), tableId, 102L, "coc", 20).get("events");
        assertEquals(2, timeline.size());
        assertEquals(TabularAuditEvent.ASSIGNEE_CHANGED, timeline.get(0).get("eventType"));
        assertEquals("Lawyer Li", timeline.get(0).get("oldValue"));
        assertNull(timeline.get(0).get("newValue"));
    }

    @Test
    @DisplayName("Cell comments support post, threaded reply, resolve/reopen, counts, and block cross-table IDOR")
    @SuppressWarnings("unchecked")
    void cellCommentsAndIdorProtection() {
        Map<String, Object> rootRes = collabService.addComment("tabular-review", project.getId(), tableId,
                201L, "coc", null, lawyerA.getId(), "Please double check section 8.2");
        Map<String, Object> root = (Map<String, Object>) rootRes.get("comment");
        String rootId = (String) root.get("id");
        assertNotNull(rootId);
        assertEquals(false, root.get("resolved"));

        // Reply on same cell
        Map<String, Object> replyRes = collabService.addComment("tabular-review", project.getId(), tableId,
                201L, "coc", rootId, owner.getId(), "Verified against amendment #1.");
        assertEquals(rootId, ((Map<String, Object>) replyRes.get("comment")).get("parentId"));

        // Counts: 1 open thread, 2 total messages
        Map<String, Object> counts = (Map<String, Object>) collabService.commentCounts(
                "tabular-review", project.getId(), tableId).get("counts");
        Map<String, Object> c201 = (Map<String, Object>) counts.get("201:coc");
        assertEquals(1, c201.get("open"));
        assertEquals(2, c201.get("total"));

        // Cross-cell reply rejected
        assertThrows(PluginBridgeException.class, () -> collabService.addComment(
                "tabular-review", project.getId(), tableId, 202L, "coc", rootId, owner.getId(), "Hijack reply"));

        // Cross-table resolve rejected (IDOR guard)
        String table2 = (String) docService.create("tabular-review", project.getId(), owner.getId(),
                "Other Table", "tabular-review.table").get("id");
        assertThrows(PluginBridgeException.class, () -> collabService.resolveComment(
                "tabular-review", project.getId(), table2, rootId, owner.getId(), true));

        // Resolve & reopen on rightful table
        Map<String, Object> resolved = (Map<String, Object>) collabService.resolveComment(
                "tabular-review", project.getId(), tableId, rootId, owner.getId(), true).get("comment");
        assertEquals(true, resolved.get("resolved"));
        assertEquals("Partner Zhang", resolved.get("resolvedByName"));

        Map<String, Object> countsResolved = (Map<String, Object>) collabService.commentCounts(
                "tabular-review", project.getId(), tableId).get("counts");
        assertEquals(0, ((Map<String, Object>) countsResolved.get("201:coc")).get("open"));
        assertEquals(2, ((Map<String, Object>) countsResolved.get("201:coc")).get("total"));
    }

    @Test
    @DisplayName("Immutable audit log records AI extraction, rerun, lawyer edits, lock/unlock, risk flag; server detects locked cells")
    @SuppressWarnings("unchecked")
    void auditLogAndServerSideLockDetection() {
        ExtractionRun run = new ExtractionRun();
        run.setId("RUN01");
        run.setPluginId("tabular-review");
        run.setProjectId(project.getId());
        run.setTableRef(tableId);
        run.setModelId("gemini-2.5-flash");

        collabService.onCellsExtracted(run, 301L, List.of(
                new TabularAuditHook.ExtractedCellEvent("coc", false, null, "Yes - requires consent", "clause")));
        collabService.onCellsExtracted(run, 301L, List.of(
                new TabularAuditHook.ExtractedCellEvent("coc", true, "Yes - requires consent", "Yes - written consent", "clause")));

        collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(),
                301L, "coc", TabularAuditEvent.LAWYER_EDITED, "Yes - written consent", "No - carve-out applies", null);
        collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(),
                301L, "coc", TabularAuditEvent.CELL_LOCKED, "unlocked", "locked", null);
        collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(),
                301L, "coc", TabularAuditEvent.RISK_FLAG_CHANGED, "none", "high", null);

        List<Map<String, Object>> events = (List<Map<String, Object>>) collabService.listAudit(
                "tabular-review", project.getId(), tableId, 301L, "coc", 50).get("events");
        assertEquals(5, events.size());
        assertEquals(TabularAuditEvent.RISK_FLAG_CHANGED, events.get(0).get("eventType"));
        assertEquals(TabularAuditEvent.CELL_LOCKED, events.get(1).get("eventType"));
        assertEquals(TabularAuditEvent.LAWYER_EDITED, events.get(2).get("eventType"));
        assertEquals("Yes - written consent", events.get(2).get("oldValue"));
        assertEquals("No - carve-out applies", events.get(2).get("newValue"));
        assertEquals(TabularAuditEvent.AI_RERUN, events.get(3).get("eventType"));
        assertEquals("gemini-2.5-flash", events.get(3).get("modelName"));
        assertEquals(TabularAuditEvent.AI_EXTRACTED, events.get(4).get("eventType"));

        // Persist explicit lock in PluginDocEntry and verify server-side lock checker finds it
        docService.patch("tabular-review", project.getId(), owner.getId(), tableId,
                Map.of("rv:301:coc", Map.of("state", "edited", "value", "No", "locked", true),
                        "rv:301:term", Map.of("state", "confirmed", "locked", false)),
                null, null);
        Set<String> locked = collabService.lockedCellKeys("tabular-review", project.getId(), tableId, List.of(301L));
        assertEquals(Set.of("301:coc"), locked);

        // Table deletion cascades cleanly
        docService.delete("tabular-review", project.getId(), tableId, owner.getId());
        assertEquals(5, auditEvents.count());
        assertTrue(auditEvents.findAll().stream().allMatch(e -> e.getArchivedAt() != null && owner.getId().equals(e.getArchivedBy())));
        assertTrue(assignments.findAll().isEmpty());
        assertTrue(comments.findAll().isEmpty());
    }

    private com.checkba.service.plugin.PluginProjectGate notificationGate() {
        var plugins = org.mockito.Mockito.mock(com.checkba.service.ai.PluginService.class);
        var metadata = new com.checkba.service.ai.PluginService.PluginMetadata();
        org.mockito.Mockito.when(plugins.getPlugin("tabular-review")).thenReturn(metadata);
        org.mockito.Mockito.when(plugins.isEnabled("tabular-review")).thenReturn(true);
        return new com.checkba.service.plugin.PluginProjectGate(plugins, memberService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void notificationsPersistForRecipientAndDenyNonmembersClientsAndRemovedMembers() {
        var factory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var center = new com.checkba.service.messagecenter.MessageCenterService(notices, users, projects, memberRepo, memberService,
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterSource.class),
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterAccessPolicy.class), new com.fasterxml.jackson.databind.ObjectMapper());
        var notification = new TabularNotificationService(center, notices, memberService, memberRepo, projects, users,
                notificationGate(), new com.fasterxml.jackson.databind.ObjectMapper());
        collabService.setNotifications(notification);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(tx);
        transaction.executeWithoutResult(status -> {
            collabService.assignRows("tabular-review", project.getId(), tableId, owner.getId(), List.of(301L), lawyerA.getId());
            collabService.addComment("tabular-review", project.getId(), tableId, 301L, "coc", null, owner.getId(),
                    "Please review @Lawyer Li and @[Client Zhao](" + clientUser.getId() + ") @Stranger");
            var root = (Map<String, Object>) collabService.addComment("tabular-review", project.getId(), tableId, 301L, "coc",
                    null, lawyerA.getId(), "Question").get("comment");
            collabService.addComment("tabular-review", project.getId(), tableId, 301L, "coc", (String) root.get("id"), owner.getId(), "Reply");
        });
        var result = notification.list("tabular-review", project.getId(), lawyerA.getId(), 0);
        assertEquals(3L, result.get("unread"));
        var items = (List<Map<String, Object>>) result.get("notifications");
        assertEquals(Set.of("ROW_ASSIGNED", "COMMENT_MENTION", "COMMENT_REPLY"), items.stream().map(i -> i.get("kind")).collect(java.util.stream.Collectors.toSet()));
        assertTrue(items.stream().allMatch(i -> tableId.equals(((Map<?, ?>) i.get("target")).get("tableId"))));
        assertEquals(3, notices.count());
        String noticeId = (String) items.get(0).get("id");
        notification.read("tabular-review", project.getId(), lawyerA.getId(), noticeId);
        assertEquals(2L, notification.list("tabular-review", project.getId(), lawyerA.getId(), 0).get("unread"));
        var controller = new com.checkba.controller.tabular.TabularNotificationController(notification);
        try (var auth = org.mockito.Mockito.mockStatic(com.checkba.controller.AuthController.class)) {
            for (User denied : List.of(outsider, clientUser)) {
                auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("test")).thenReturn(denied.getId());
                assertEquals(403, controller.list("tabular-review", project.getId(), 0, "test").getStatusCode().value());
                assertEquals(403, controller.read("tabular-review", project.getId(), noticeId, "test").getStatusCode().value());
            }
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("test")).thenReturn(owner.getId());
            assertEquals(403, controller.read("tabular-review", project.getId(), noticeId, "test").getStatusCode().value());
        }
        var localSource = new TabularMessageCenterSource(notices, center, memberService, new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals(2L, localSource.list(lawyerA.getId(), 50).unread());
        assertEquals(tableId, localSource.target(lawyerA.getId(), noticeId).get("tableId"));
        ExtractionRun largeRun = new ExtractionRun();
        largeRun.setId("completed-run"); largeRun.setPluginId("tabular-review"); largeRun.setProjectId(project.getId());
        largeRun.setTableRef(tableId); largeRun.setUserId(owner.getId()); largeRun.setFilesTotal(10);
        transaction.executeWithoutResult(status -> { notification.completed(largeRun); notification.completed(largeRun); });
        assertEquals(1L, notification.list("tabular-review", project.getId(), owner.getId(), 0).get("unread"));
        memberRepo.delete(memberRepo.findByProjectIdAndUserId(project.getId(), lawyerA.getId()).orElseThrow());
        assertEquals("permission_denied", assertThrows(PluginBridgeException.class,
                () -> notification.list("tabular-review", project.getId(), lawyerA.getId(), 0)).code());
        assertEquals(0L, localSource.list(lawyerA.getId(), 50).unread());
        assertThrows(IllegalArgumentException.class, () -> center.target(lawyerA.getId(), "notice:" + noticeId, false));
    }

    @Test
    @SuppressWarnings("unchecked")
    void auditExportBeyond500RetainsFullValuesAndArchiveActor() throws Exception {
        String text = "完整合同值,\"\n".repeat(7000);
        String longValueEventId = null;
        for (int i = 0; i < 1001; i++) {
            var result = collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(),
                    301L, "coc", TabularAuditEvent.LAWYER_EDITED, i == 0 ? text : "old", "=SUM(1,2)",
                    Map.of("sourceVersion", "source-sha256", "batchId", "batch-1"));
            if (i == 0) longValueEventId = (String) ((Map<String, Object>) result.get("event")).get("id");
        }
        var exports = new TabularAuditExportService(auditEvents, notificationGate(), new com.fasterxml.jackson.databind.ObjectMapper());
        Set<String> ids = new java.util.HashSet<>(); String after = null;
        do {
            var page = exports.page("tabular-review", project.getId(), owner.getId(), tableId, null, null, 500, after);
            for (var row : (List<Map<String, Object>>) page.get("events")) assertTrue(ids.add((String) row.get("id")));
            after = (String) page.get("next");
        } while (after != null);
        assertEquals(1001, ids.size());
        var output = new java.io.ByteArrayOutputStream();
        exports.write("tabular-review", project.getId(), owner.getId(), tableId, "json", output);
        var parsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(output.toByteArray());
        assertEquals(1001, parsed.size());
        com.fasterxml.jackson.databind.JsonNode longValueEvent = null;
        for (var event : parsed) if (event.get("id").asText().equals(longValueEventId)) longValueEvent = event;
        assertNotNull(longValueEvent);
        assertEquals(text, longValueEvent.get("oldValue").asText());
        assertEquals("source-sha256", longValueEvent.get("sourceVersion").asText());
        assertEquals("batch-1", longValueEvent.get("batchId").asText());
        output.reset(); exports.write("tabular-review", project.getId(), owner.getId(), tableId, "csv", output);
        assertTrue(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains("\"'=SUM(1,2)\""));
        docService.delete("tabular-review", project.getId(), tableId, owner.getId());
        var archived = (List<Map<String, Object>>) exports.page("tabular-review", project.getId(), owner.getId(), tableId,
                null, null, 500, null).get("events");
        assertEquals(500, archived.size());
        assertTrue(archived.stream().allMatch(e -> e.get("archivedAt") != null && owner.getId().equals(e.get("archivedBy"))));
        assertThrows(PluginBridgeException.class, () -> exports.page("tabular-review", project.getId() + 100, owner.getId(), tableId, null, null, 500, null));
    }
    @Test
    @SuppressWarnings("unchecked")
    void batchAssignmentCreatesOneCountedNotificationAndNoOpCreatesNone() {
        var factory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var center = new com.checkba.service.messagecenter.MessageCenterService(notices, users, projects, memberRepo, memberService,
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterSource.class),
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterAccessPolicy.class), new com.fasterxml.jackson.databind.ObjectMapper());
        var notification = new TabularNotificationService(center, notices, memberService, memberRepo, projects, users,
                notificationGate(), new com.fasterxml.jackson.databind.ObjectMapper());
        collabService.setNotifications(notification);
        var files = java.util.stream.LongStream.rangeClosed(1001, 1500).boxed().toList();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(tx);
        transaction.executeWithoutResult(status -> collabService.assignRows("tabular-review", project.getId(), tableId,
                owner.getId(), files, lawyerA.getId()));
        assertEquals(500, assignments.count());
        assertEquals(500, auditEvents.count());
        assertEquals(1, notices.count());
        var items = (List<Map<String, Object>>) notification.list("tabular-review", project.getId(), lawyerA.getId(), 0).get("notifications");
        var target = (Map<String, Object>) items.get(0).get("target");
        assertEquals(500, target.get("rowCount"));
        assertEquals(1001, target.get("fileId"));
        assertTrue(notices.findAll().get(0).getTitle().contains("500"));
        transaction.executeWithoutResult(status -> collabService.assignRows("tabular-review", project.getId(), tableId,
                owner.getId(), files, lawyerA.getId()));
        assertEquals(1, notices.count());
        transaction.executeWithoutResult(status -> collabService.assignRows("tabular-review", project.getId(), tableId,
                owner.getId(), List.of(1001L, 1501L), lawyerA.getId()));
        assertEquals(2, notices.count());
        var last = (List<Map<String, Object>>) notification.list("tabular-review", project.getId(), lawyerA.getId(), 0).get("notifications");
        assertEquals(1, ((Map<?, ?>) last.get(0).get("target")).get("rowCount"));
        assertEquals(1501, ((Map<?, ?>) last.get(0).get("target")).get("fileId"));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "case deleted meanwhile: {0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("抽取完成的通知：核对权限之后案卷才被删，不留下通知（dev-board#3032）")
    void aFinishedRunOfACaseDeletedMeanwhileLeavesNoNotice(boolean deleted) {
        var factory = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        var center = new com.checkba.service.messagecenter.MessageCenterService(notices, users, projects, memberRepo, memberService,
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterSource.class),
                factory.getBeanProvider(com.checkba.service.messagecenter.MessageCenterAccessPolicy.class), new com.fasterxml.jackson.databind.ObjectMapper());
        var permissions = org.mockito.Mockito.mock(ProjectMemberService.class, org.mockito.AdditionalAnswers.delegatesTo(memberService));
        org.mockito.Mockito.doAnswer(inv -> {
            if (deleted) java.util.concurrent.CompletableFuture.runAsync(() -> projects.deleteById(project.getId())).join();
            return false;
        }).when(permissions).isClient(project.getId(), owner.getId());
        var notification = new TabularNotificationService(center, notices, permissions, memberRepo, projects, users,
                notificationGate(), new com.fasterxml.jackson.databind.ObjectMapper());
        var run = new com.checkba.model.entity.ExtractionRun();
        run.setId("01SYNTHETICRUN000000000000");
        run.setPluginId("tabular-review");
        run.setProjectId(project.getId());
        run.setTableRef(tableId);
        run.setUserId(owner.getId());
        run.setFilesTotal(10);
        try {
            new org.springframework.transaction.support.TransactionTemplate(tx).executeWithoutResult(status -> notification.completed(run));
        } catch (RuntimeException e) {
            assertTrue(deleted, "案卷还在，不该报错：" + e);
        }
        assertEquals(deleted ? 0 : 1, notices.count());
    }

    @Test
    void clientAuditMetadataIsBoundedBeforePersistenceWithoutTruncatingValues() {
        String source = "s".repeat(1024), batch = "b".repeat(1024);
        collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(), 301L, "coc",
                TabularAuditEvent.LAWYER_EDITED, "old", "full value", Map.of("sourceVersion", source, "batchId", batch));
        var event = auditEvents.findAll().get(0);
        assertEquals(source.substring(0, 128), event.getSourceVersion());
        assertEquals(batch.substring(0, 64), event.getBatchId());
        assertEquals("full value", event.getNewValue());
    }

}
