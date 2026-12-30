// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.controller.tabular.TabularSharePublicController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularTableShareRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectService;
import com.checkba.service.plugin.PluginDocService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An external share link stops working when its case is deleted (H2 file database; PostgreSQL in the subclass). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:file:./target/test-share-deleted-case/db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE",
        "storage.local.root-path=target/test-storage-share-deleted-case"
})
@ActiveProfiles("desktop")
class TabularShareDeletedCaseTest {

    private static final String PLUGIN = "tabular-review";
    private static final String PASSCODE = "Synthetic-2026";

    @Autowired private TabularShareService shareService;
    @Autowired private TabularSharePublicController publicController;
    @Autowired private TabularTableShareRepository shares;
    @Autowired private PluginDocService docs;
    @Autowired private ProjectService projectService;
    @Autowired private ProjectRepository projects;
    @Autowired private ProjectFileRepository files;
    @Autowired private UserRepository users;

    /** One case with one reviewed table, shared twice in the same mode: open, and behind a passcode. */
    private record Shared(Long projectId, Long ownerId, String tableId, String open, String locked) {}

    @BeforeEach
    void serverMode() {
        shareService.setDeploymentMode(false, "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SNAPSHOT", "LIVE_APPROVED_ONLY"})
    @DisplayName("Deleting a case removes its share records and closes its links; another case's links keep working")
    void deletingTheCaseClosesItsLinks(String mode) {
        Shared gone = share(mode);
        Shared other = share(mode);
        assertOpens(gone);
        assertOpens(other);

        projectService.deleteProject(gone.projectId());

        assertClosed(gone, 404, "SHARE_NOT_FOUND");
        assertEquals(0, shareRows(gone));
        assertEquals(2, shareRows(other));
        assertOpens(other);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SNAPSHOT", "LIVE_APPROVED_ONLY"})
    @DisplayName("A share record left behind by an earlier deletion answers exactly like a revoked link")
    void aLeftoverRecordAnswersLikeARevokedLink(String mode) {
        Shared gone = share(mode);
        Shared other = share(mode);
        Shared revoked = share(mode);
        shares.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(PLUGIN, revoked.projectId(), revoked.tableId())
                .forEach(s -> shareService.revokeShare(PLUGIN, revoked.projectId(), revoked.tableId(), s.getId(), revoked.ownerId()));
        assertOpens(gone);

        projects.deleteById(gone.projectId()); // only the case row goes; table, files and shares stay behind

        assertEquals(2, shareRows(gone));
        assertClosed(gone, 410, "SHARE_REVOKED");
        assertEquals(access(revoked.open(), null).getBody(), access(gone.open(), null).getBody());
        assertEquals(meta(revoked.open()).getBody(), meta(gone.open()).getBody());
        assertOpens(other);
    }

    private void assertOpens(Shared s) {
        assertEquals(200, meta(s.open()).getStatusCode().value());
        assertEquals(200, meta(s.locked()).getStatusCode().value());
        assertTrue(shown(access(s.open(), null)));
        assertTrue(shown(access(s.locked(), PASSCODE)));
        assertEquals(401, access(s.locked(), null).getStatusCode().value());
    }

    /** Every way in is refused the same way, whether or not the passcode is right. */
    private void assertClosed(Shared s, int status, String reason) {
        Map<String, ResponseEntity<Map<String, Object>>> answers = new HashMap<>();
        answers.put("meta, open", meta(s.open()));
        answers.put("meta, passcode", meta(s.locked()));
        answers.put("access, open", access(s.open(), null));
        answers.put("access, no passcode", access(s.locked(), null));
        answers.put("access, wrong passcode", access(s.locked(), "wrong-one"));
        answers.put("access, right passcode", access(s.locked(), PASSCODE));
        Map<String, String> actual = new HashMap<>();
        Map<String, String> expected = new HashMap<>();
        answers.forEach((name, r) -> {
            expected.put(name, status + " " + reason + " table shown: false");
            actual.put(name, r.getStatusCode().value() + " " + r.getBody().get("reason") + " table shown: " + shown(r));
            if (r.getStatusCode().value() == status) assertFalse(r.getBody().containsKey("data"), name);
        });
        assertEquals(expected, actual);
    }

    private static boolean shown(ResponseEntity<Map<String, Object>> r) {
        return String.valueOf(r.getBody()).contains("Synthetic column");
    }

    private ResponseEntity<Map<String, Object>> meta(String token) {
        return publicController.meta(token, request());
    }

    private ResponseEntity<Map<String, Object>> access(String token, String passcode) {
        return publicController.access(token, passcode == null ? Map.of() : Map.of("passcode", passcode), request());
    }

    private static int visitor;

    private static MockHttpServletRequest request() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("198.51.100." + (++visitor % 250 + 1)); // the per-address rate limit is not under test
        return r;
    }

    private int shareRows(Shared s) {
        return shares.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(PLUGIN, s.projectId(), s.tableId()).size();
    }

    private Shared share(String mode) {
        User owner = new User();
        owner.setUsername("share-" + UUID.randomUUID());
        owner.setDisplayName("Synthetic lawyer");
        owner.setPassword("synthetic");
        owner.setRole("USER");
        Long ownerId = users.save(owner).getId();

        Project project = new Project();
        project.setName("Synthetic case");
        project.setProjectType("BLANK");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(ownerId);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        Long projectId = projects.save(project).getId();

        ProjectFile file = new ProjectFile();
        file.setProjectId(projectId);
        file.setName("contract.txt");
        file.setFilePath("projects/" + projectId + "/contract.txt");
        file.setIsFolder(false);
        file.setSortOrder(0);
        file.setUserId(ownerId);
        file.setIsDeleted(false);
        Long fileId = files.save(file).getId();

        String tableId = (String) docs.create(PLUGIN, projectId, ownerId, "Synthetic table", "tabular-review.table").get("id");
        docs.patch(PLUGIN, projectId, ownerId, tableId, Map.of(
                "col:c1", Map.of("title", "Synthetic column", "prompt", "?", "type", "text", "order", 0),
                "row:" + fileId, Map.of("fileId", String.valueOf(fileId), "order", 0)), null, null);
        return new Shared(projectId, ownerId, tableId,
                link(projectId, tableId, ownerId, mode, null), link(projectId, tableId, ownerId, mode, PASSCODE));
    }

    private String link(Long projectId, String tableId, Long ownerId, String mode, String passcode) {
        Map<String, Object> body = new HashMap<>(Map.of("title", "Synthetic share", "selectedColumns", List.of("c1"),
                "viewMode", mode, "expiresInDays", 7));
        if (passcode != null) body.put("passcode", passcode);
        return (String) shareService.createShare(PLUGIN, projectId, tableId, ownerId, body).get("token");
    }
}
