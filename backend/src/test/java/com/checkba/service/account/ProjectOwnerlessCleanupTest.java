// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectFileService;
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
        Long project = ownerlessProject("a");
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
        jdbc.update("update project set owner_state = 'ACTIVE' where id = ?", project);
        Long id = files.saveAndFlush(f).getId();
        jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", project);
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

    private Path write(Long project, String name) throws Exception {
        Path file = root.resolve("projects").resolve(project.toString()).resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "synthetic");
    }

    private Long ownerlessProject(String name) {
        User u = new User();
        u.setUsername("cleanup-owner-" + name);
        u.setPassword("synthetic");
        u.setDisplayName("synthetic owner");
        Long owner = users.saveAndFlush(u).getId();
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        Long id = projects.saveAndFlush(p).getId();
        jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", id);
        jdbc.update("delete from app_users where id = ?", owner);
        return id;
    }
}
