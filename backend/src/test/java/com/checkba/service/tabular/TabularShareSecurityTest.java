// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.controller.AuthController;
import com.checkba.controller.tabular.TabularShareAdminController;
import com.checkba.controller.tabular.TabularSharePublicController;
import com.checkba.model.entity.ExtractionCell;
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
}
