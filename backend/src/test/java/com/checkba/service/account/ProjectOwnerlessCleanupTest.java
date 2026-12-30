// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.MemoryDocument;
import com.checkba.model.entity.MemoryDocumentSpace;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryDocumentSpaceRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.mobile.CloudStorageMeterService;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** With storage quotas on, deleting for good used to need the owner's account row, which a closed account no longer has. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-ownerless-cleanup;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value",
        "storage.subscription-quota.enabled=true", "storage.postpaid.enabled=true"
})
@ActiveProfiles("desktop")
public class ProjectOwnerlessCleanupTest {
    @Autowired ProjectFileService service;
    @Autowired CloudStorageQuotaService quota;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectMemberRepository members;
    @Autowired MemoryDocumentService memory;
    @Autowired MemoryDocumentSpaceRepository spaces;
    @Autowired MemoryDocumentRepository documents;
    @Autowired JdbcTemplate jdbc;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;
    @MockBean MobileBillingClient billing;
    @MockBean CloudStorageMeterService meters;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void aFileCanBeDeletedForGoodAfterTheOwnersAccountIsGone() throws Exception {
        Long project = project("a");
        Path bytes = write(project, "one.txt");
        ProjectFile f = new ProjectFile();
        f.setProjectId(project);
        f.setUserId(1L);
        f.setName("one.txt");
        f.setIsFolder(false);
        f.setSortOrder(0);
        f.setFilePath("projects/" + project + "/one.txt");
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        // It was there before the owner left; nothing new can be added afterwards.
        Long id = files.saveAndFlush(f).getId();
        loseOwner(project);
        service.deleteByHand(id, 1L);
        service.permDeleteByHand(id, 1L, false);
        assertTrue(files.findById(id).isEmpty());
        assertFalse(Files.exists(bytes));
    }

    @Test
    void whatAnUndoneSaveWroteIsRemovedAfterTheOwnersAccountIsGone() throws Exception {
        Long project = ownerlessProject("b");
        Path bytes = write(project, "undone.txt");
        quota.removeRolledBackFile(project, "projects/" + project + "/undone.txt");
        assertFalse(Files.exists(bytes));
    }

    @Test
    void writingStillNeedsTheOwnersAccount() {
        Long project = ownerlessProject("c");
        assertThrows(IllegalArgumentException.class, () -> quota.lockProjectForWrite(project));
    }

    // ------------------------------------------------------------------ the project's memory

    /** Reading goes on for colleagues, although nobody's storage account is left to ask (PR review). */
    @Test
    void colleaguesKeepReadingTheProjectsMemory() {
        Long project = project("d"), colleague = colleague(project, "d");
        MemoryDocumentSpace space = space(project);
        document(space, "remember.md", "# synthetic index");
        document(space, "facts.md", "a synthetic fact");
        loseOwner(project);
        assertEquals(List.of("facts.md", "remember.md"), memory.listFiles(colleague, space.getId()).stream().map(MemoryFileView::path).toList());
        assertEquals("a synthetic fact", memory.read(colleague, space.getId(), "facts.md").content());
        assertEquals("# synthetic index", memory.read(colleague, space.getId(), "remember.md").content());
        assertEquals(1, memory.search(colleague, space.getId(), "synthetic fact", 5).size());
        assertEquals("a synthetic fact", memory.download(colleague, space.getId(), "facts.md"));
        assertEquals("", memory.projectFacts(colleague, space.getId()));
        MemorySpaceView shown = projectSpace(colleague, project);
        assertEquals(space.getId(), shown.id());
        assertTrue(shown.readable());
        assertFalse(shown.writable());
        assertDoesNotThrow(() -> memory.keptPages(colleague, project));
        assertThrows(RuntimeException.class, () -> memory.write(colleague, space.getId(), "new.md", "synthetic", 0));
        assertEquals(2, documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space.getId()).size());
    }

    /** Opening the page fills in a missing index file otherwise; there is nobody to do that for now. */
    @Test
    void aMissingIndexIsShownEmptyAndNotSaved() {
        Long project = project("e"), colleague = colleague(project, "e");
        MemoryDocumentSpace space = space(project);
        document(space, "facts.md", "a synthetic fact");
        loseOwner(project);
        assertEquals(List.of("facts.md"), memory.listFiles(colleague, space.getId()).stream().map(MemoryFileView::path).toList());
        assertTrue(memory.read(colleague, space.getId(), "remember.md").content().startsWith("# "));
        assertEquals(1, documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space.getId()).size());
    }

    @Test
    void aProjectThatNeverHadAMemoryGetsNone() {
        Long project = project("f"), colleague = colleague(project, "f");
        loseOwner(project);
        MemorySpaceView shown = projectSpace(colleague, project);
        assertNull(shown.id());
        assertFalse(shown.readable());
        assertTrue(spaces.findByScopeAndOwnerKey("project", project.toString()).isEmpty());
        assertTrue(memory.localSpaces(colleague, project).stream().anyMatch(s -> "user".equals(s.scope()) && s.writable()));
    }

    private MemorySpaceView projectSpace(Long user, Long project) {
        return memory.localSpaces(user, project).stream().filter(s -> "project".equals(s.scope())).findFirst().orElseThrow();
    }

    private MemoryDocumentSpace space(Long project) {
        MemoryDocumentSpace s = new MemoryDocumentSpace();
        s.setId(UUID.randomUUID().toString());
        s.setScope("project");
        s.setOwnerKey(project.toString());
        s.setLabel("synthetic matter");
        return spaces.saveAndFlush(s);
    }

    private void document(MemoryDocumentSpace space, String path, String content) {
        MemoryDocument d = new MemoryDocument();
        d.setSpaceId(space.getId());
        d.setPath(path);
        d.setTitle("synthetic");
        d.setContent(content);
        d.setRevision(1);
        d.setUpdatedAt(LocalDateTime.now());
        documents.saveAndFlush(d);
    }

    private Long colleague(Long project, String name) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user("cleanup-colleague-" + name));
        m.setRole("PARTICIPANT");
        return members.saveAndFlush(m).getUserId();
    }

    private Path write(Long project, String name) throws Exception {
        Path file = root.resolve("projects").resolve(project.toString()).resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "synthetic");
    }

    private Long ownerlessProject(String name) {
        Long project = project(name);
        loseOwner(project);
        return project;
    }

    private void loseOwner(Long project) {
        Long owner = projects.readOwnerId(project);
        jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", project);
        jdbc.update("delete from app_users where id = ?", owner);
    }

    private Long user(String name) {
        User u = new User();
        u.setUsername(name);
        u.setPassword("synthetic");
        u.setDisplayName("synthetic");
        return users.saveAndFlush(u).getId();
    }

    private Long project(String name) {
        Long owner = user("cleanup-owner-" + name);
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projects.saveAndFlush(p).getId();
    }
}
