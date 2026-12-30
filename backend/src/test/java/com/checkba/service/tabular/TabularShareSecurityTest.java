// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.controller.AuthController;
import com.checkba.controller.tabular.TabularShareAdminController;
import com.checkba.controller.tabular.TabularSharePublicController;
import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.TabularAuditEvent;
import com.checkba.model.entity.TabularTableShare;
import com.checkba.model.entity.User;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularAuditEventRepository;
import com.checkba.repository.TabularCellCommentRepository;
import com.checkba.repository.TabularRowAssignmentRepository;
import com.checkba.repository.TabularTableShareRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Mandatory Negative Security &amp; Integration Tests for External Scoped Read-Only Share (dev-board#2558):
 * <ul>
 *   <li>Non-admin (PARTICIPANT / READ_ONLY), CLIENT, cross-project user -> 403 Forbidden on create/list/revoke.</li>
 *   <li>Expired token -> 410 Gone; Revoked token -> instant 410 Gone.</li>
 *   <li>Wrong passcode -> 401 Unauthorized; 5 wrong passcodes -> 429 Too Many Requests (brute-force lockout).</li>
 *   <li>Strict column &amp; field projection: unselected columns, internal comments, audit logs, internal notes,
 *       local/project disk paths, other tables/files, user emails/phones/IDs, tokenHash &amp; passcodeHash are
 *       STRICTLY ABSENT from public JSON responses.</li>
 *   <li>SNAPSHOT stays frozen; LIVE_APPROVED_ONLY returns only confirmed/edited answers.</li>
 * </ul>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:tabular-share-sec-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TabularShareSecurityTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path pluginsDir;

    @Autowired PluginDocRepository docs;
    @Autowired PluginDocEntryRepository docEntries;
    @Autowired ExtractionCellRepository extractionCells;
    @Autowired ProjectFileRepository projectFiles;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRepo;
    @Autowired ProjectInvitationRepository invitations;
    @Autowired UserRepository users;
    @Autowired TabularRowAssignmentRepository assignments;
    @Autowired TabularCellCommentRepository comments;
    @Autowired TabularAuditEventRepository auditEvents;
    @Autowired TabularTableShareRepository shareRepo;
    @Autowired PlatformTransactionManager tx;

    PluginDocService docService;
    TabularCollabService collabService;
    TabularShareRateLimiter rateLimiter;
    TabularShareService shareService;
    TabularShareAdminController adminController;
    TabularSharePublicController publicController;
    AtomicLong clock;

    User owner;
    User adminUser;
    User participantUser;
    User readOnlyUser;
    User clientUser;
    User otherProjectOwner;

    Project project;
    Project otherProject;
    ProjectFile contractFile;
    ProjectFile unsharedSecretFile;
    String tableId;
    String otherTableId;

    @BeforeEach
    void setUp() throws IOException {
        shareRepo.deleteAll();
        auditEvents.deleteAll();
        comments.deleteAll();
        assignments.deleteAll();
        extractionCells.deleteAll();
        projectFiles.deleteAll();
        docEntries.deleteAll();
        docs.deleteAll();
        memberRepo.deleteAll();
        projects.deleteAll();
        users.deleteAll();

        owner = saveUser("owner_sec", "Partner Chen", "USER", "secret-partner@lawfirm.internal", "13900001111");
        adminUser = saveUser("admin_sec", "Admin Liu", "USER", "admin@lawfirm.internal", "13900002222");
        participantUser = saveUser("part_sec", "Associate Wu", "USER", "wu@lawfirm.internal", "13900003333");
        readOnlyUser = saveUser("ro_sec", "Intern Sun", "USER", "sun@lawfirm.internal", "13900004444");
        clientUser = saveUser("client_sec", "Client Exec", "CLIENT", "exec@client.external", "13900005555");
        otherProjectOwner = saveUser("other_sec", "Other Partner", "USER", "other@otherfirm.test", "13900006666");

        project = new Project();
        project.setName("Deal Mercury");
        project.setProjectType("MA");
        project.setListedCompanyName("Mercury Holdings");
        project.setTargetCompanyName("Target Alpha");
        project.setUserId(owner.getId());
        project = projects.save(project);

        otherProject = new Project();
        otherProject.setName("Deal Venus");
        otherProject.setProjectType("MA");
        otherProject.setListedCompanyName("Venus Holdings");
        otherProject.setTargetCompanyName("Target Beta");
        otherProject.setUserId(otherProjectOwner.getId());
        otherProject = projects.save(otherProject);

        addMember(project.getId(), adminUser.getId(), "ADMIN");
        addMember(project.getId(), participantUser.getId(), "PARTICIPANT");
        addMember(project.getId(), readOnlyUser.getId(), "READ_ONLY");
        addMember(project.getId(), clientUser.getId(), "CLIENT_NAMED");

        // Setup real PluginService with tabular-review enabled
        Path dir = pluginsDir.resolve("tabular-review");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"),
                "{\"id\":\"tabular-review\",\"name\":\"tabular-review\",\"version\":\"0.2.4\",\"permissions\":[\"file_read\",\"file_write\",\"ai\"]}");
        Map<String, String> store = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        PluginService pluginService = new PluginService(settings, pluginsDir.toString());
        pluginService.init();

        ProjectMemberService memberService = new ProjectMemberService(memberRepo, users, projects, invitations);
        PluginProjectGate gate = new PluginProjectGate(pluginService, memberService);
        PluginHostFactory hostFactory = mock(PluginHostFactory.class);

        docService = new PluginDocService(docs, docEntries, users, tx);
        collabService = new TabularCollabService(docService, docEntries, memberService, memberRepo,
                projects, users, assignments, comments, auditEvents);
        clock = new AtomicLong(1_766_000_000_000L);
        rateLimiter = new TabularShareRateLimiter(clock::get);
        shareService = new TabularShareService(shareRepo, docService, docEntries, extractionCells,
                projectFiles, collabService, rateLimiter);
        docService.setDeletionListeners(List.of(collabService, shareService));

        adminController = new TabularShareAdminController(shareService, gate, hostFactory);
        publicController = new TabularSharePublicController(shareService);

        // Seed project files (including sensitive raw path & unrelated secret file)
        contractFile = new ProjectFile();
        contractFile.setProjectId(project.getId());
        contractFile.setName("01_Contracts/Confidential_Subdir/MSA_Vendor_Alpha.docx");
        contractFile.setFilePath("/Users/zewei/private-vault/deal-mercury/MSA_Vendor_Alpha.docx");
        contractFile.setIsFolder(false);
        contractFile.setSortOrder(0);
        contractFile.setUserId(owner.getId());
        contractFile.setIsDeleted(false);
        contractFile = projectFiles.save(contractFile);

        unsharedSecretFile = new ProjectFile();
        unsharedSecretFile.setProjectId(project.getId());
        unsharedSecretFile.setName("Board_Secret_Valuation.pdf");
        unsharedSecretFile.setFilePath("/Users/zewei/private-vault/deal-mercury/Board_Secret_Valuation.pdf");
        unsharedSecretFile.setIsFolder(false);
        unsharedSecretFile.setSortOrder(1);
        unsharedSecretFile.setUserId(owner.getId());
        unsharedSecretFile.setIsDeleted(false);
        unsharedSecretFile = projectFiles.save(unsharedSecretFile);

        // Seed tabular review table with 2 columns: 1 shared ("coc"), 1 internal ("internal_strategy")
        tableId = (String) docService.create("tabular-review", project.getId(), owner.getId(),
                "Vendor Contracts Review", "tabular-review.table").get("id");
        otherTableId = (String) docService.create("tabular-review", otherProject.getId(), otherProjectOwner.getId(),
                "Venus Table", "tabular-review.table").get("id");

        docService.patch("tabular-review", project.getId(), owner.getId(), tableId, Map.of(
                "col:coc", Map.of("title", "Change of Control", "prompt", "CoC?", "type", "yesno", "order", 0),
                "col:internal_strategy", Map.of("title", "Internal Negotiation Strategy", "prompt", "Strategy", "type", "text", "order", 1),
                "row:" + contractFile.getId(), Map.of("fileId", String.valueOf(contractFile.getId()),
                        "pathAtAdd", "/Users/zewei/private-vault/deal-mercury/MSA_Vendor_Alpha.docx", "order", 0),
                "rv:" + contractFile.getId() + ":coc", Map.of("state", "edited", "short", "yes",
                        "note", "TOP_SECRET_INTERNAL_LAWYER_NOTE_DO_NOT_SHARE")
        ), null, null);

        // Seed extraction cells
        ExtractionCell c1 = new ExtractionCell();
        c1.setPluginId("tabular-review");
        c1.setProjectId(project.getId());
        c1.setTableRef(tableId);
        c1.setFileId(contractFile.getId());
        c1.setColumnId("coc");
        c1.setSeq(1);
        c1.setStatus(ExtractionCell.DONE);
        c1.setBasis("clause");
        c1.setVerified(true);
        c1.setValueJson("{\"type\":\"yesno\",\"bool\":true,\"reason\":\"Consent needed per Clause 12.\"}");
        c1.setQuotesJson("[{\"text\":\"Prior written consent is required upon change of control.\",\"locator\":{\"type\":\"pdf\",\"page\":12,\"fileId\":999,\"source_uri\":\"/Users/zewei/private-vault/leak.pdf\"}}]");
        extractionCells.save(c1);

        ExtractionCell c2 = new ExtractionCell();
        c2.setPluginId("tabular-review");
        c2.setProjectId(project.getId());
        c2.setTableRef(tableId);
        c2.setFileId(contractFile.getId());
        c2.setColumnId("internal_strategy");
        c2.setSeq(2);
        c2.setStatus(ExtractionCell.DONE);
        c2.setBasis("clause");
        c2.setVerified(true);
        c2.setValueJson("{\"type\":\"text\",\"text\":\"INTERNAL_WALK_AWAY_PRICE_5M\"}");
        extractionCells.save(c2);

        // Seed internal assignee, comment, and audit log (MUST NEVER LEAK)
        collabService.assignRows("tabular-review", project.getId(), tableId, owner.getId(),
                List.of(contractFile.getId()), participantUser.getId());
        collabService.addComment("tabular-review", project.getId(), tableId, contractFile.getId(),
                "coc", null, owner.getId(), "PRIVATE_INTERNAL_COMMENT_COUNTERPARTY_MUST_NOT_SEE");
        collabService.recordCellAudit("tabular-review", project.getId(), tableId, owner.getId(),
                contractFile.getId(), "coc", TabularAuditEvent.LAWYER_EDITED,
                "OLD_SECRET_DRAFT_VALUE", "Yes", null);
    }

    private User saveUser(String username, String displayName, String role, String email, String phone) {
        User u = new User();
        u.setUsername(username);
        u.setDisplayName(displayName);
        u.setPassword("secret");
        u.setRole(role);
        u.setEmail(email);
        u.setPhone(phone);
        return users.save(u);
    }

    private void addMember(Long projectId, Long userId, String role) {
        ProjectMember pm = new ProjectMember();
        pm.setProjectId(projectId);
        pm.setUserId(userId);
        pm.setRole(role);
        memberRepo.save(pm);
    }

    private static MockHttpServletRequest reqFrom(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(ip);
        return r;
    }

    @Test
    @DisplayName("RBAC: Non-admin (PARTICIPANT, READ_ONLY), CLIENT, and cross-project user get 403 Forbidden on create/list/revoke")
    void rbacEnforcesAdminOnly403() {
        Map<String, Object> validCreate = Map.of(
                "title", "Client Deal Matrix",
                "selectedColumns", List.of("coc"),
                "viewMode", "SNAPSHOT",
                "expiresInDays", 7
        );

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            // Unauthenticated -> 401
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            assertEquals(401, adminController.list("tabular-review", project.getId(), tableId, null).getStatusCode().value());

            // Owner creates a share -> 200 OK
            auth.when(() -> AuthController.getUserIdFromSession("s-owner")).thenReturn(owner.getId());
            ResponseEntity<Map<String, Object>> created = adminController.create(
                    "tabular-review", project.getId(), tableId, validCreate, "s-owner");
            assertEquals(200, created.getStatusCode().value());
            @SuppressWarnings("unchecked")
            String shareId = (String) ((Map<String, Object>) ((Map<String, Object>) created.getBody().get("data")).get("share")).get("id");

            // Admin can list -> 200 OK
            auth.when(() -> AuthController.getUserIdFromSession("s-admin")).thenReturn(adminUser.getId());
            assertEquals(200, adminController.list("tabular-review", project.getId(), tableId, "s-admin").getStatusCode().value());

            // PARTICIPANT (non-admin) -> 403 on create, list, revoke
            auth.when(() -> AuthController.getUserIdFromSession("s-part")).thenReturn(participantUser.getId());
            assertEquals(403, adminController.create("tabular-review", project.getId(), tableId, validCreate, "s-part").getStatusCode().value());
            assertEquals(403, adminController.list("tabular-review", project.getId(), tableId, "s-part").getStatusCode().value());
            assertEquals(403, adminController.revoke("tabular-review", project.getId(), tableId, shareId, "s-part").getStatusCode().value());

            // READ_ONLY -> 403 on create, list, revoke
            auth.when(() -> AuthController.getUserIdFromSession("s-ro")).thenReturn(readOnlyUser.getId());
            assertEquals(403, adminController.create("tabular-review", project.getId(), tableId, validCreate, "s-ro").getStatusCode().value());
            assertEquals(403, adminController.list("tabular-review", project.getId(), tableId, "s-ro").getStatusCode().value());
            assertEquals(403, adminController.revoke("tabular-review", project.getId(), tableId, shareId, "s-ro").getStatusCode().value());

            // CLIENT -> 403 on create, list, revoke
            auth.when(() -> AuthController.getUserIdFromSession("s-client")).thenReturn(clientUser.getId());
            assertEquals(403, adminController.create("tabular-review", project.getId(), tableId, validCreate, "s-client").getStatusCode().value());
            assertEquals(403, adminController.list("tabular-review", project.getId(), tableId, "s-client").getStatusCode().value());
            assertEquals(403, adminController.revoke("tabular-review", project.getId(), tableId, shareId, "s-client").getStatusCode().value());

            // Cross-project user -> 403 on target project, AND 404 on IDOR revoke via their own project/table
            auth.when(() -> AuthController.getUserIdFromSession("s-other")).thenReturn(otherProjectOwner.getId());
            assertEquals(403, adminController.create("tabular-review", project.getId(), tableId, validCreate, "s-other").getStatusCode().value());
            assertEquals(403, adminController.list("tabular-review", project.getId(), tableId, "s-other").getStatusCode().value());
            assertEquals(403, adminController.revoke("tabular-review", project.getId(), tableId, shareId, "s-other").getStatusCode().value());
            assertEquals(404, adminController.revoke("tabular-review", otherProject.getId(), otherTableId, shareId, "s-other").getStatusCode().value());
        }
    }

    @Test
    @DisplayName("Zero-leak projection: unselected columns, comments, audit logs, lawyer notes, raw paths, emails/IDs strictly absent")
    @SuppressWarnings("unchecked")
    void strictZeroLeakProjection() throws Exception {
        Map<String, Object> created = shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                "title", "External Counsel Summary",
                "selectedColumns", List.of("coc"),
                "viewMode", "SNAPSHOT",
                "includeQuotes", false,
                "allowExport", true,
                "expiresInDays", 7
        ));
        String token = (String) created.get("token");
        assertTrue(token.length() >= 43, "256-bit base64url token must be >= 43 chars");

        // Verify token is stored hashed, never plaintext
        TabularTableShare persisted = shareRepo.findAll().get(0);
        assertNotEquals(token, persisted.getTokenHash());
        assertEquals(TabularShareService.sha256Hex(token), persisted.getTokenHash());

        // Access public endpoint
        ResponseEntity<Map<String, Object>> resp = publicController.access(token, Map.of(), reqFrom("203.0.113.10"));
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("DENY", resp.getHeaders().getFirst("X-Frame-Options"));
        assertEquals("no-referrer", resp.getHeaders().getFirst("Referrer-Policy"));
        assertEquals("noindex, nofollow", resp.getHeaders().getFirst("X-Robots-Tag"));
        assertTrue(String.valueOf(resp.getHeaders().getCacheControl()).contains("no-store"));

        String rawJson = JSON.writeValueAsString(resp.getBody());
        // Assert STRICT ABSENCE of all forbidden data
        assertFalse(rawJson.contains("internal_strategy"), "Unselected column ID must not leak");
        assertFalse(rawJson.contains("Internal Negotiation Strategy"), "Unselected column title must not leak");
        assertFalse(rawJson.contains("INTERNAL_WALK_AWAY_PRICE_5M"), "Unselected column answer must not leak");
        assertFalse(rawJson.contains("PRIVATE_INTERNAL_COMMENT"), "Internal comments must not leak");
        assertFalse(rawJson.contains("TOP_SECRET_INTERNAL_LAWYER_NOTE"), "Internal lawyer notes must not leak");
        assertFalse(rawJson.contains("OLD_SECRET_DRAFT_VALUE"), "Audit log old values must not leak");
        assertFalse(rawJson.contains("/Users/zewei"), "Raw local disk path must not leak");
        assertFalse(rawJson.contains("Confidential_Subdir"), "Internal project folder hierarchy must not leak");
        assertFalse(rawJson.contains("Board_Secret_Valuation"), "Other project files must not leak");
        assertFalse(rawJson.contains("Venus Table"), "Other tables must not leak");
        assertFalse(rawJson.contains("secret-partner@lawfirm.internal"), "User emails must not leak");
        assertFalse(rawJson.contains("13900001111"), "User phones must not leak");
        assertFalse(rawJson.contains("Associate Wu"), "Assignee names must not leak");
        assertFalse(rawJson.contains("Prior written consent"), "Quotes must not leak when includeQuotes=false");
        assertFalse(rawJson.contains("tokenHash"), "Token hash must not leak");
        assertFalse(rawJson.contains("passcodeHash"), "Passcode hash must not leak");

        // Verify expected sanitized content IS present
        Map<String, Object> data = (Map<String, Object>) resp.getBody().get("data");
        List<Map<String, Object>> cols = (List<Map<String, Object>>) data.get("columns");
        assertEquals(1, cols.size());
        assertEquals("coc", cols.get(0).get("id"));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data.get("rows");
        assertEquals(1, rows.size());
        assertEquals("MSA_Vendor_Alpha.docx", rows.get(0).get("documentName"));
        Map<String, Object> cells = (Map<String, Object>) rows.get(0).get("cells");
        assertEquals(1, cells.size());
        assertTrue(cells.containsKey("coc"));
        assertFalse(cells.containsKey("internal_strategy"));

        // Verify SNAPSHOT stays frozen even if the internal cell is later modified
        docService.patch("tabular-review", project.getId(), owner.getId(), tableId,
                Map.of("rv:" + contractFile.getId() + ":coc", Map.of("state", "edited", "short", "no")),
                null, null);
        ResponseEntity<Map<String, Object>> afterEdit = publicController.access(token, Map.of(), reqFrom("203.0.113.10"));
        Map<String, Object> cellAfter = (Map<String, Object>) ((Map<String, Object>) ((List<Map<String, Object>>)
                ((Map<String, Object>) afterEdit.getBody().get("data")).get("rows")).get(0).get("cells")).get("coc");
        assertEquals("yes", cellAfter.get("short"), "SNAPSHOT must stay frozen at creation state");
    }

    @Test
    @DisplayName("Simultaneous passcode attempts keep to the limit; a correct passcode still opens the share for everyone in one office")
    void passcodeAttemptsArrivingTogether() throws Exception {
        String token = (String) shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                "title", "Shared Together", "selectedColumns", List.of("coc"), "viewMode", "SNAPSHOT",
                "passcode", "Deal2026!", "expiresInDays", 7)).get("token");

        List<Integer> office = together(40, i -> i < TabularShareRateLimiter.MAX_PASSCODE_FAILURES - 1 ? "wrong-" + i : "Deal2026!",
                token, "198.51.100.20");
        for (int i = 0; i < office.size(); i++) {
            assertEquals(i < TabularShareRateLimiter.MAX_PASSCODE_FAILURES - 1 ? 401 : 200, office.get(i), "person " + i);
        }

        List<Integer> wrong = together(TabularShareRateLimiter.MAX_IP_REQUESTS_PER_MINUTE, i -> "wrong-" + i, token, "198.51.100.21");
        assertEquals(TabularShareRateLimiter.MAX_PASSCODE_FAILURES, wrong.stream().filter(s -> s == 401).count(), wrong.toString());
    }

    private List<Integer> together(int size, java.util.function.IntFunction<String> passcode, String token, String ip) throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(size);
        try {
            var start = new java.util.concurrent.CyclicBarrier(size);
            var replies = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < size; i++) {
                String presented = passcode.apply(i);
                replies.add(pool.submit(() -> {
                    start.await();
                    return publicController.access(token, Map.of("passcode", presented), reqFrom(ip)).getStatusCode().value();
                }));
            }
            var statuses = new java.util.ArrayList<Integer>();
            for (var reply : replies) statuses.add(reply.get(60, java.util.concurrent.TimeUnit.SECONDS));
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Passcode BCrypt + brute-force lockout (401 -> 429), expiry (410), instant revocation (410), and LIVE_APPROVED_ONLY")
    @SuppressWarnings("unchecked")
    void passcodeRateLimitExpiryRevokeAndLiveApproved() throws Exception {
        Map<String, Object> created = shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                "title", "Protected Live Share",
                "selectedColumns", List.of("coc", "internal_strategy"),
                "viewMode", "LIVE_APPROVED_ONLY",
                "includeQuotes", true,
                "passcode", "Deal2026!",
                "expiresInDays", 7
        ));
        String token = (String) created.get("token");
        String shareId = (String) ((Map<String, Object>) created.get("share")).get("id");

        TabularTableShare persisted = shareRepo.findById(shareId).orElseThrow();
        assertNotNull(persisted.getPasscodeHash());
        assertTrue(persisted.getPasscodeHash().startsWith("$2"), "Passcode must be BCrypt hashed");
        assertNotEquals("Deal2026!", persisted.getPasscodeHash());

        // Missing passcode -> 401
        ResponseEntity<Map<String, Object>> noPass = publicController.access(token, Map.of(), reqFrom("198.51.100.1"));
        assertEquals(401, noPass.getStatusCode().value());
        assertEquals("PASSCODE_REQUIRED", noPass.getBody().get("reason"));

        // 5 wrong passcodes -> 401 each; 6th attempt -> 429 rate-limited (even with correct passcode!)
        for (int i = 0; i < TabularShareRateLimiter.MAX_PASSCODE_FAILURES; i++) {
            ResponseEntity<Map<String, Object>> bad = publicController.access(token, Map.of("passcode", "wrong-" + i), reqFrom("198.51.100.2"));
            assertEquals(401, bad.getStatusCode().value());
            assertEquals("INVALID_PASSCODE", bad.getBody().get("reason"));
        }
        ResponseEntity<Map<String, Object>> lockedOut = publicController.access(token, Map.of("passcode", "Deal2026!"), reqFrom("198.51.100.2"));
        assertEquals(429, lockedOut.getStatusCode().value());
        assertEquals("RATE_LIMITED", lockedOut.getBody().get("reason"));

        // Different IP with correct passcode succeeds; LIVE_APPROVED_ONLY returns ONLY approved 'coc' cell, NOT unapproved 'internal_strategy'!
        ResponseEntity<Map<String, Object>> ok = publicController.access(token, Map.of("passcode", "Deal2026!"), reqFrom("198.51.100.3"));
        assertEquals(200, ok.getStatusCode().value());
        String okJson = JSON.writeValueAsString(ok.getBody());
        assertFalse(okJson.contains("INTERNAL_WALK_AWAY_PRICE_5M"), "LIVE_APPROVED_ONLY must omit unapproved AI draft cells");
        assertTrue(okJson.contains("Prior written consent is required"), "includeQuotes=true includes verbatim quote");
        assertFalse(okJson.contains("/Users/zewei/private-vault/leak.pdf"), "Quote projection must strip internal locator source_uri");

        // Instant revoke -> 410 Gone immediately on both meta & access
        shareService.revokeShare("tabular-review", project.getId(), tableId, shareId, owner.getId());
        ResponseEntity<Map<String, Object>> revokedMeta = publicController.meta(token, reqFrom("198.51.100.3"));
        assertEquals(410, revokedMeta.getStatusCode().value());
        assertEquals("SHARE_REVOKED", revokedMeta.getBody().get("reason"));
        ResponseEntity<Map<String, Object>> revokedAccess = publicController.access(token, Map.of("passcode", "Deal2026!"), reqFrom("198.51.100.3"));
        assertEquals(410, revokedAccess.getStatusCode().value());

        // Expired token -> 410 Gone
        Map<String, Object> expCreated = shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                "title", "Expiring Share",
                "selectedColumns", List.of("coc"),
                "viewMode", "SNAPSHOT",
                "expiresInDays", 1
        ));
        String expToken = (String) expCreated.get("token");
        String expId = (String) ((Map<String, Object>) expCreated.get("share")).get("id");
        TabularTableShare expEntity = shareRepo.findById(expId).orElseThrow();
        expEntity.setExpiresAt(LocalDateTime.now().minusMinutes(5));
        shareRepo.save(expEntity);

        ResponseEntity<Map<String, Object>> expiredMeta = publicController.meta(expToken, reqFrom("198.51.100.3"));
        assertEquals(410, expiredMeta.getStatusCode().value());
        assertEquals("SHARE_EXPIRED", expiredMeta.getBody().get("reason"));
        ResponseEntity<Map<String, Object>> expiredAccess = publicController.access(expToken, Map.of(), reqFrom("198.51.100.3"));
        assertEquals(410, expiredAccess.getStatusCode().value());
        assertEquals("SHARE_EXPIRED", expiredAccess.getBody().get("reason"));
    }

    @Test
    @DisplayName("Review R1 fixes: local-mode rejects unreachable share, stale confirmation excluded from LIVE_APPROVED_ONLY, atomic access counter preserves revocation")
    @SuppressWarnings("unchecked")
    void localModeStaleConfirmationAndAtomicCounterGuards() throws Exception {
        // 1. Desktop local mode without publicBaseUrl must disable share creation & report shareUnavailableReason
        collabService.setDeploymentMode(true, "");
        shareService.setDeploymentMode(true, "");
        Map<String, Object> membersLocal = collabService.listAssignableMembers(project.getId(), owner.getId());
        assertEquals(false, membersLocal.get("canShare"), "Desktop local mode must hide share when no public URL");
        assertEquals("local_mode", membersLocal.get("shareUnavailableReason"));
        TabularShareException localErr = org.junit.jupiter.api.Assertions.assertThrows(TabularShareException.class, () ->
                shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                        "title", "Local Loopback Share",
                        "selectedColumns", List.of("coc"),
                        "viewMode", "SNAPSHOT",
                        "expiresInDays", 7
                )));
        assertEquals("LOCAL_MODE_UNSUPPORTED", localErr.reason());

        // Restore server mode with publicBaseUrl
        collabService.setDeploymentMode(false, "https://app.example.com/");
        shareService.setDeploymentMode(false, "https://app.example.com/");

        // 2. Stale confirmation (AI answer changed after lawyer confirmed) must NOT be published by LIVE_APPROVED_ONLY
        // Patch rv:contractFile:coc with an outdated aiHash that does NOT match current extractionCell
        docService.patch("tabular-review", project.getId(), owner.getId(), tableId,
                Map.of("rv:" + contractFile.getId() + ":coc", Map.of(
                        "state", "confirmed",
                        "aiHash", "0000000000000000",
                        "aiSeq", 1L)),
                List.of(), Map.of());
        Map<String, Object> liveCreated = shareService.createShare("tabular-review", project.getId(), tableId, owner.getId(), Map.of(
                "title", "Live Approved Guard",
                "selectedColumns", List.of("coc"),
                "viewMode", "LIVE_APPROVED_ONLY",
                "expiresInDays", 7
        ));
        assertTrue(((String) liveCreated.get("shareUrl")).startsWith("https://app.example.com/share/tabular/"));
        String liveToken = (String) liveCreated.get("token");
        ResponseEntity<Map<String, Object>> staleResp = publicController.access(liveToken, Map.of(), reqFrom("198.51.100.9"));
        assertEquals(200, staleResp.getStatusCode().value());
        List<Map<String, Object>> staleRows = (List<Map<String, Object>>) ((Map<String, Object>) staleResp.getBody().get("data")).get("rows");
        assertTrue(staleRows.isEmpty(), "LIVE_APPROVED_ONLY must NOT publish a cell whose confirmation aiHash is stale");

        // Now patch with matching aiHash -> cell IS published as verified
        ExtractionCell currentCoc = extractionCells.findByPluginIdAndProjectIdAndTableRef("tabular-review", project.getId(), tableId)
                .stream().filter(c -> "coc".equals(c.getColumnId())).findFirst().orElseThrow();
        String realHash = TabularShareService.answerHash(currentCoc);
        docService.patch("tabular-review", project.getId(), owner.getId(), tableId,
                Map.of("rv:" + contractFile.getId() + ":coc", Map.of(
                        "state", "confirmed",
                        "aiHash", realHash,
                        "aiSeq", currentCoc.getSeq())),
                List.of(), Map.of());
        ResponseEntity<Map<String, Object>> validResp = publicController.access(liveToken, Map.of(), reqFrom("198.51.100.9"));
        assertEquals(200, validResp.getStatusCode().value());
        List<Map<String, Object>> validRows = (List<Map<String, Object>>) ((Map<String, Object>) validResp.getBody().get("data")).get("rows");
        assertEquals(1, validRows.size(), "Matching aiHash confirmation must be published");

        // A changed playbook invalidates approval even when the extracted answer itself is unchanged.
        var reader = mock(com.checkba.service.ai.extraction.DocumentReadService.class);
        shareService.setDocumentReader(reader);
        currentCoc.setPlaybookFileId(unsharedSecretFile.getId());
        currentCoc.setPlaybookContentHash("version-one");
        extractionCells.saveAndFlush(currentCoc);
        when(reader.contentHash(org.mockito.ArgumentMatchers.any())).thenReturn("version-one");
        docService.patch("tabular-review", project.getId(), owner.getId(), tableId,
                Map.of("rv:" + contractFile.getId() + ":coc", Map.of("state", "confirmed",
                        "aiHash", TabularShareService.answerHash(currentCoc))), List.of(), Map.of());
        var versionValid = publicController.access(liveToken, Map.of(), reqFrom("198.51.100.9"));
        assertEquals(1, ((List<?>) ((Map<?, ?>) versionValid.getBody().get("data")).get("rows")).size());
        when(reader.contentHash(org.mockito.ArgumentMatchers.any())).thenReturn("version-two");
        var versionStale = publicController.access(liveToken, Map.of(), reqFrom("198.51.100.9"));
        assertTrue(((List<?>) ((Map<?, ?>) versionStale.getBody().get("data")).get("rows")).isEmpty());

        // 3. Atomic incrementAccessIfActive refuses to update a revoked row
        String shareId = (String) ((Map<String, Object>) liveCreated.get("share")).get("id");
        shareService.revokeShare("tabular-review", project.getId(), tableId, shareId, owner.getId());
        int updated = shareRepo.incrementAccessIfActive(shareId, LocalDateTime.now());
        assertEquals(0, updated, "Atomic counter update must not touch a revoked share");
        TabularTableShare afterRevoke = shareRepo.findById(shareId).orElseThrow();
        assertNotNull(afterRevoke.getRevokedAt(), "Revoked timestamp must remain intact");
    }

    @Test
    @DisplayName("P0-7 + P0-4 + P1-1: External share projects all 5 cell states consistently and preserves member quote basename without leakage")
    @SuppressWarnings("unchecked")
    void p0_7_p0_4_p1_1_shareProjectionConsistentAcrossAll5CellStatesAndPreservesZeroLeakage() throws Exception {
        // Seed 5 files covering all 5 states:
        // f1: original AI extraction; f2: lawyer edited; f3: batch reclassified (unconfirmed);
        // f4: confirmed-after-batch (P0-6 + P0-7); f5: invalidated stale confirmation (promptHash drift, P0-4)
        ProjectFile f1 = saveProjectFile("01_Folder/Original_AI.docx");
        ProjectFile f2 = saveProjectFile("01_Folder/Lawyer_Edited.docx");
        ProjectFile f3 = saveProjectFile("01_Folder/Batch_Reclassified.docx");
        ProjectFile f4 = saveProjectFile("01_Folder/Confirmed_After_Batch.docx");
        ProjectFile f5 = saveProjectFile("01_Folder/Stale_Prompt_Confirmed.docx");

        Map<String, Object> created = docService.create("tabular-review", project.getId(), owner.getId(),
                "Five States Table", "tabular-review.table");
        String t5 = (String) created.get("id");

        String currentPromptHash = com.checkba.service.ai.extraction.ExtractionColumn.hash(
                "Classification", "Classify change of control", "text", null, "");
        String quotesWithMember = JSON.writeValueAsString(List.of(Map.of(
                "text", "Amended clause requires consent.",
                "fileId", "888",
                "fileName", "02_Amendments/SecretFolder/Amendment_1.docx",
                "locator", Map.of("type", "docx", "page", 3, "fileId", "888", "fileName", "02_Amendments/SecretFolder/Amendment_1.docx")
        )));

        ExtractionCell c1 = saveExtractionCell(t5, f1.getId(), "cls", "Original AI Value", currentPromptHash, quotesWithMember);
        saveExtractionCell(t5, f2.getId(), "cls", "Old AI Before Edit", currentPromptHash, "[]");
        saveExtractionCell(t5, f3.getId(), "cls", "Raw AI Before Batch", currentPromptHash, "[]");
        ExtractionCell c4 = saveExtractionCell(t5, f4.getId(), "cls", "Raw AI Before Batch Confirm", currentPromptHash, quotesWithMember);
        ExtractionCell c5 = saveExtractionCell(t5, f5.getId(), "cls", "Old Prompt AI Answer", "outdated_prompt_hash_0000000000", "[]");

        Map<String, Object> entries = new java.util.LinkedHashMap<>();
        entries.put("col:cls", Map.of("title", "Classification", "prompt", "Classify change of control", "type", "text", "order", 0));
        entries.put("row:" + f1.getId(), Map.of("pathAtAdd", f1.getName(), "order", 0));
        entries.put("row:" + f2.getId(), Map.of("pathAtAdd", f2.getName(), "order", 1));
        entries.put("row:" + f3.getId(), Map.of("pathAtAdd", f3.getName(), "order", 2));
        entries.put("row:" + f4.getId(), Map.of("pathAtAdd", f4.getName(), "order", 3));
        entries.put("row:" + f5.getId(), Map.of("pathAtAdd", f5.getName(), "order", 4));
        entries.put("rv:" + f2.getId() + ":cls", Map.of("state", "edited", "value", "Lawyer Override Value", "note", "TOP_SECRET_LAWYER_NOTE"));
        entries.put("rv:" + f3.getId() + ":cls", Map.of("batchValue", "Normalized Batch Category", "batchNote", "INTERNAL_BATCH_NOTE"));
        entries.put("rv:" + f4.getId() + ":cls", Map.of(
                "state", "confirmed",
                "aiHash", TabularTableReaderService.answerHash(c4),
                "aiSeq", c4.getSeq(),
                "batchValue", "Confirmed Batch Category",
                "confirmedValue", "Confirmed Batch Category",
                "confirmedFrom", "batch",
                "note", "TOP_SECRET_CONFIRM_NOTE"
        ));
        entries.put("rv:" + f5.getId() + ":cls", Map.of(
                "state", "confirmed",
                "aiHash", TabularTableReaderService.answerHash(c5),
                "aiSeq", c5.getSeq()
        ));
        docService.patch("tabular-review", project.getId(), owner.getId(), t5, entries, List.of(), Map.of());

        // 1. SNAPSHOT share -> includes all 5 rows with exact EffectiveCell values
        Map<String, Object> snapShare = shareService.createShare("tabular-review", project.getId(), t5, owner.getId(), Map.of(
                "title", "Five States Snapshot",
                "selectedColumns", List.of("cls"),
                "viewMode", "SNAPSHOT",
                "includeQuotes", true,
                "expiresInDays", 7
        ));
        ResponseEntity<Map<String, Object>> snapResp = publicController.access((String) snapShare.get("token"), Map.of(), reqFrom("198.51.100.31"));
        assertEquals(200, snapResp.getStatusCode().value());
        String snapJson = JSON.writeValueAsString(snapResp.getBody());
        assertFalse(snapJson.contains("TOP_SECRET_LAWYER_NOTE"), "Internal lawyer note must NEVER leak");
        assertFalse(snapJson.contains("TOP_SECRET_CONFIRM_NOTE"), "Internal confirm note must NEVER leak");
        assertFalse(snapJson.contains("INTERNAL_BATCH_NOTE"), "Internal batch note must NEVER leak");
        assertFalse(snapJson.contains("SecretFolder"), "Directory path inside member fileName must be sanitized");
        assertFalse(snapJson.contains("\"fileId\""), "Internal member fileId must NEVER leak in external share");

        List<Map<String, Object>> snapRows = (List<Map<String, Object>>) ((Map<String, Object>) snapResp.getBody().get("data")).get("rows");
        assertEquals(5, snapRows.size());
        Map<String, Map<String, Object>> byDoc = new HashMap<>();
        for (Map<String, Object> r : snapRows) {
            byDoc.put((String) r.get("documentName"), (Map<String, Object>) ((Map<String, Object>) r.get("cells")).get("cls"));
        }
        assertEquals("Original AI Value", byDoc.get("Original_AI.docx").get("value"));
        assertEquals("ai_draft", byDoc.get("Original_AI.docx").get("status"));
        assertEquals("Lawyer Override Value", byDoc.get("Lawyer_Edited.docx").get("value"));
        assertEquals("verified", byDoc.get("Lawyer_Edited.docx").get("status"));
        assertEquals("Normalized Batch Category", byDoc.get("Batch_Reclassified.docx").get("value"),
                "External share MUST project batchValue instead of stale raw extraction (P0-7)");
        assertEquals("ai_draft", byDoc.get("Batch_Reclassified.docx").get("status"));
        assertEquals("Confirmed Batch Category", byDoc.get("Confirmed_After_Batch.docx").get("value"),
                "External share MUST project confirmed-after-batch value (P0-6 + P0-7)");
        assertEquals("verified", byDoc.get("Confirmed_After_Batch.docx").get("status"));
        assertEquals("stale", byDoc.get("Stale_Prompt_Confirmed.docx").get("status"),
                "Stale prompt confirmation MUST expose status='stale' rather than verified or generic ai_draft (P0-4 + P0-7)");
        assertEquals(Boolean.TRUE, byDoc.get("Stale_Prompt_Confirmed.docx").get("stale"));

        // P1-1: Sanitized sourceFile basename on quote
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) byDoc.get("Confirmed_After_Batch.docx").get("quotes");
        assertNotNull(quotes);
        assertEquals("Amendment_1.docx", quotes.get(0).get("sourceFile"));
        assertEquals(3, quotes.get(0).get("page"));

        // 2. LIVE_APPROVED_ONLY share -> ONLY f2 (edited) and f4 (confirmed-after-batch); excludes f1, f3 (unconfirmed batch), f5 (stale prompt!)
        Map<String, Object> liveShare = shareService.createShare("tabular-review", project.getId(), t5, owner.getId(), Map.of(
                "title", "Five States Live Approved",
                "selectedColumns", List.of("cls"),
                "viewMode", "LIVE_APPROVED_ONLY",
                "includeQuotes", false,
                "expiresInDays", 7
        ));
        ResponseEntity<Map<String, Object>> liveResp = publicController.access((String) liveShare.get("token"), Map.of(), reqFrom("198.51.100.32"));
        assertEquals(200, liveResp.getStatusCode().value());
        List<Map<String, Object>> liveRows = (List<Map<String, Object>>) ((Map<String, Object>) liveResp.getBody().get("data")).get("rows");
        assertEquals(2, liveRows.size(), "LIVE_APPROVED_ONLY must include ONLY lawyer-edited and validly-confirmed cells");
        java.util.Set<String> liveNames = new java.util.HashSet<>();
        for (Map<String, Object> r : liveRows) liveNames.add((String) r.get("documentName"));
        assertEquals(java.util.Set.of("Lawyer_Edited.docx", "Confirmed_After_Batch.docx"), liveNames);
    }

    @Test
    @DisplayName("P1-9: TabularShareService paginates beyond 20,000 entries and never drops tail human edits")
    @SuppressWarnings("unchecked")
    void p1_9_shareLoadsOver20000EntriesViaPaginationWithoutDroppingTailHumanEdit() throws Exception {
        // Synthetic 21,500 entries returned across 11 pages of 2,000 entries each -> tail edit sits at entry #21,499!
        PluginDocEntryRepository pagedRepo = mock(PluginDocEntryRepository.class);
        PluginDocService mockDocService = mock(PluginDocService.class);
        ExtractionCellRepository mockCells = mock(ExtractionCellRepository.class);
        ProjectFileRepository mockFiles = mock(ProjectFileRepository.class);

        PluginDoc doc = new PluginDoc();
        doc.setId("tbl_big");
        doc.setPluginId("tabular-review");
        doc.setProjectId(project.getId());
        doc.setKind(TabularTableSnapshot.TABLE_KIND);
        doc.setName("Huge 21k Entry Table");
        doc.setVersion(1L);
        when(mockDocService.require("tabular-review", project.getId(), "tbl_big")).thenReturn(doc);

        ProjectFile tailFile = new ProjectFile();
        tailFile.setId(99_999L);
        tailFile.setProjectId(project.getId());
        tailFile.setName("Tail_Contract_21499.docx");
        tailFile.setIsDeleted(false);
        when(mockFiles.findByProjectId(project.getId())).thenReturn(List.of(tailFile));
        when(mockCells.findByPluginIdAndProjectIdAndTableRef("tabular-review", project.getId(), "tbl_big")).thenReturn(List.of());

        List<PluginDocEntry> syntheticEntries = new java.util.ArrayList<>(21_500);
        PluginDocEntry colEntry = new PluginDocEntry();
        colEntry.setDocId("tbl_big");
        colEntry.setEntryKey("col:c1");
        colEntry.setEntryValue("{\"title\":\"Summary\",\"prompt\":\"Summarize\",\"type\":\"text\",\"order\":0}");
        syntheticEntries.add(colEntry);

        PluginDocEntry rowEntry = new PluginDocEntry();
        rowEntry.setDocId("tbl_big");
        rowEntry.setEntryKey("row:99999");
        rowEntry.setEntryValue("{\"pathAtAdd\":\"Tail_Contract_21499.docx\",\"order\":0}");
        syntheticEntries.add(rowEntry);

        for (int i = 0; i < 21_497; i++) {
            PluginDocEntry filler = new PluginDocEntry();
            filler.setDocId("tbl_big");
            filler.setEntryKey(String.format("rv:%05d:c1", i + 1));
            filler.setEntryValue("{\"flag\":\"none\"}");
            syntheticEntries.add(filler);
        }
        PluginDocEntry tailEdit = new PluginDocEntry();
        tailEdit.setDocId("tbl_big");
        tailEdit.setEntryKey("rv:99999:c1");
        tailEdit.setEntryValue("{\"state\":\"edited\",\"value\":\"Tail Lawyer Verdict Past 20k\"}");
        syntheticEntries.add(tailEdit);
        syntheticEntries.sort(java.util.Comparator.comparing(PluginDocEntry::getEntryKey));

        when(pagedRepo.page(org.mockito.ArgumentMatchers.eq("tbl_big"), anyString(), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    String after = inv.getArgument(1);
                    org.springframework.data.domain.Pageable pg = inv.getArgument(3);
                    List<PluginDocEntry> slice = new java.util.ArrayList<>();
                    for (PluginDocEntry e : syntheticEntries) {
                        if (e.getEntryKey().compareTo(after) > 0) {
                            slice.add(e);
                            if (slice.size() >= pg.getPageSize()) break;
                        }
                    }
                    return slice;
                });

        TabularShareService pagedShareService = new TabularShareService(
                shareRepo, mockDocService, pagedRepo, mockCells, mockFiles, collabService, rateLimiter);

        Map<String, Object> created = pagedShareService.createShare("tabular-review", project.getId(), "tbl_big", owner.getId(), Map.of(
                "title", "21k Paginated Share",
                "selectedColumns", List.of("c1"),
                "viewMode", "SNAPSHOT",
                "expiresInDays", 7
        ));
        Map<String, Object> accessed = pagedShareService.accessPublicShare((String) created.get("token"), null, "198.51.100.33");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) accessed.get("rows");
        assertEquals(1, rows.size());
        Map<String, Object> c1 = (Map<String, Object>) ((Map<String, Object>) rows.get(0).get("cells")).get("c1");
        assertNotNull(c1, "Tail human edit past 20,000 entries must NOT be dropped");
        assertEquals("Tail Lawyer Verdict Past 20k", c1.get("value"));
        assertEquals("verified", c1.get("status"));
    }

    @Test
    @DisplayName("P0-7 Round 2: External share aligns unverified/conflicting yesno -> check, projects value.choice, and exposes stale status")
    @SuppressWarnings("unchecked")
    void p0_7_round2_yesnoVerificationChoiceAndStaleProjectionParity() throws Exception {
        String tbl = (String) docService.create("tabular-review", project.getId(), owner.getId(), "Parity Table", "tabular-review.table").get("id");
        ProjectFile pf = saveProjectFile("Parity_Contract.docx");

        Map<String, Object> entries = new java.util.LinkedHashMap<>();
        entries.put("col:yn_unver", Map.of("title", "Unverified YesNo", "prompt", "Yes?", "type", "yesno", "order", 0));
        entries.put("col:yn_conflict", Map.of("title", "Conflicting YesNo", "prompt", "Yes?", "type", "yesno", "order", 1));
        entries.put("col:ch_col", Map.of("title", "Tier Choice", "prompt", "Pick tier", "type", "choice", "order", 2, "choices", List.of("Tier A", "Tier B")));
        entries.put("col:stale_col", Map.of("title", "Stale Topic", "prompt", "Updated prompt?", "type", "text", "order", 3));
        entries.put("row:" + pf.getId(), Map.of("pathAtAdd", "Parity_Contract.docx", "order", 0));
        docService.patch("tabular-review", project.getId(), owner.getId(), tbl, entries, null, null);

        // 1. Unverified yesno (bool=true, verified=false) -> MUST emit "check" (matching grid & reader), NOT "yes"
        ExtractionCell cUnver = new ExtractionCell();
        cUnver.setPluginId("tabular-review");
        cUnver.setProjectId(project.getId());
        cUnver.setTableRef(tbl);
        cUnver.setFileId(pf.getId());
        cUnver.setColumnId("yn_unver");
        cUnver.setStatus(ExtractionCell.DONE);
        cUnver.setBasis("clause");
        cUnver.setVerified(false);
        cUnver.setValueJson("{\"type\":\"yesno\",\"bool\":true,\"reason\":\"Unverified inference\"}");
        cUnver.setSeq(1L);
        cUnver.setUpdatedAt(LocalDateTime.now());
        extractionCells.save(cUnver);

        // 2. Conflicting yesno (bool=true, verified=true, conflict.kind=contradiction) -> MUST emit "check"
        ExtractionCell cConflict = new ExtractionCell();
        cConflict.setPluginId("tabular-review");
        cConflict.setProjectId(project.getId());
        cConflict.setTableRef(tbl);
        cConflict.setFileId(pf.getId());
        cConflict.setColumnId("yn_conflict");
        cConflict.setStatus(ExtractionCell.DONE);
        cConflict.setBasis("clause");
        cConflict.setVerified(true);
        cConflict.setValueJson("{\"type\":\"yesno\",\"bool\":true,\"reason\":\"Conflicting clauses\"}");
        cConflict.setConflictJson("{\"kind\":\"contradiction\",\"note\":\"Clause 3 vs Clause 9\"}");
        cConflict.setSeq(1L);
        cConflict.setUpdatedAt(LocalDateTime.now());
        extractionCells.save(cConflict);

        // 3. Choice column using value.choice (no value.text) -> MUST emit "Tier A"
        ExtractionCell cChoice = new ExtractionCell();
        cChoice.setPluginId("tabular-review");
        cChoice.setProjectId(project.getId());
        cChoice.setTableRef(tbl);
        cChoice.setFileId(pf.getId());
        cChoice.setColumnId("ch_col");
        cChoice.setStatus(ExtractionCell.DONE);
        cChoice.setBasis("clause");
        cChoice.setVerified(true);
        cChoice.setValueJson("{\"type\":\"choice\",\"choice\":\"Tier A\",\"reason\":\"Matched tier A\"}");
        cChoice.setSeq(1L);
        cChoice.setUpdatedAt(LocalDateTime.now());
        extractionCells.save(cChoice);

        // 4. Stale cell (old promptHash != current column promptHash) -> MUST emit status="stale" and stale=true
        ExtractionCell cStale = saveExtractionCell(tbl, pf.getId(), "stale_col", "Old Stale Answer", "stale_old_hash", "[]");
        assertNotNull(cStale);

        Map<String, Object> created = shareService.createShare("tabular-review", project.getId(), tbl, owner.getId(), Map.of(
                "title", "Parity Snapshot",
                "selectedColumns", List.of("yn_unver", "yn_conflict", "ch_col", "stale_col"),
                "viewMode", "SNAPSHOT",
                "expiresInDays", 7
        ));
        Map<String, Object> accessed = shareService.accessPublicShare((String) created.get("token"), null, "198.51.100.44");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) accessed.get("rows");
        assertEquals(1, rows.size());
        Map<String, Object> cells = (Map<String, Object>) rows.get(0).get("cells");

        Map<String, Object> ynUnver = (Map<String, Object>) cells.get("yn_unver");
        assertEquals("check", ynUnver.get("short"), "Unverified yesno must project as 'check' to match grid");
        assertEquals("check", ynUnver.get("value"));

        Map<String, Object> ynConflict = (Map<String, Object>) cells.get("yn_conflict");
        assertEquals("check", ynConflict.get("short"), "Conflicting yesno must project as 'check' to match grid");

        Map<String, Object> ch = (Map<String, Object>) cells.get("ch_col");
        assertEquals("Tier A", ch.get("value"), "Ordinary choice column must project value.choice");

        Map<String, Object> stale = (Map<String, Object>) cells.get("stale_col");
        assertEquals("stale", stale.get("status"), "Stale cell in snapshot share must expose status='stale'");
        assertEquals(Boolean.TRUE, stale.get("stale"), "Stale cell in snapshot share must expose stale=true");
    }

    private ProjectFile saveProjectFile(String name) {
        ProjectFile pf = new ProjectFile();
        pf.setProjectId(project.getId());
        pf.setName(name);
        pf.setFilePath("/tmp/test/" + name);
        pf.setIsFolder(false);
        pf.setSortOrder(0);
        pf.setUserId(owner.getId());
        pf.setIsDeleted(false);
        return projectFiles.save(pf);
    }

    private ExtractionCell saveExtractionCell(String tableRef, Long fileId, String colId, String text,
                                              String promptHash, String quotesJson) {
        ExtractionCell ec = new ExtractionCell();
        ec.setPluginId("tabular-review");
        ec.setProjectId(project.getId());
        ec.setTableRef(tableRef);
        ec.setFileId(fileId);
        ec.setColumnId(colId);
        ec.setStatus(ExtractionCell.DONE);
        ec.setBasis("clause");
        ec.setVerified(true);
        ec.setValueJson("{\"type\":\"text\",\"text\":\"" + text + "\",\"reason\":\"AI clause reason\"}");
        ec.setPromptHash(promptHash);
        ec.setQuotesJson(quotesJson);
        ec.setSeq(1L);
        ec.setUpdatedAt(LocalDateTime.now());
        return extractionCells.save(ec);
    }
}
