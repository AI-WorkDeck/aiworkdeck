// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectOwnershipGuard;
import com.checkba.service.collab.AccountDirectoryClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A project whose owner closed their account (dev-board#2715): the former owner has no rights left, members keep
 * reading, nobody writes, and deleting or taking access back still works.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-ownership;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class ProjectOwnershipTest {
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired ProjectMemberService members;
    @Autowired ProjectOwnershipGuard guard;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void aProjectWithAnOwnerIsUnaffected() {
        for (String state : new String[]{null, Project.OWNER_ACTIVE}) {
            Case c = projectCase(state);
            assertTrue(guard.hasActiveOwner(c.project));
            assertDoesNotThrow(() -> guard.requireWritable(c.project));
            assertTrue(members.hasReadPermission(c.project, c.owner));
            assertTrue(members.hasWritePermission(c.project, c.owner));
            assertDoesNotThrow(() -> members.checkAdminPermission(c.project, c.owner));
            assertTrue(members.hasWritePermission(c.project, c.participant));
            assertTrue(members.hasCleanupPermission(c.project, c.owner));
            assertTrue(members.hasCleanupPermission(c.project, c.participant));
            assertFalse(members.hasCleanupPermission(c.project, c.reader));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {Project.OWNER_OWNERLESS, Project.OWNER_UNVERIFIED})
    void theFormerOwnerHasNoRightsLeft(String state) {
        // The account row is still there: the rights must end with the state, not only with the row.
        Case c = projectCase(state);
        assertFalse(members.hasReadPermission(c.project, c.owner));
        assertFalse(members.hasWritePermission(c.project, c.owner));
        assertFalse(members.hasCleanupPermission(c.project, c.owner));
        assertThrows(IllegalArgumentException.class, () -> members.checkAdminPermission(c.project, c.owner));
        // Goes through the check that re-reads the current role under the lock.
        assertThrows(IllegalArgumentException.class,
                () -> members.addMember(c.project, username(c.outsider), "PARTICIPANT", c.owner));
        assertTrue(projectMembers.findByProjectIdAndUserId(c.project, c.outsider).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {Project.OWNER_OWNERLESS, Project.OWNER_UNVERIFIED})
    void membersKeepReadingAndNobodyWrites(String state) {
        Case c = projectCase(state);
        for (Long member : new Long[]{c.admin, c.participant, c.reader}) {
            assertTrue(members.hasReadPermission(c.project, member));
            assertFalse(members.hasWritePermission(c.project, member));
        }
        assertFalse(guard.hasActiveOwner(c.project));
        assertThrows(ProjectOwnershipGuard.OwnerlessProjectException.class, () -> guard.requireWritable(c.project));
    }

    @Test
    void cleaningUpStaysPossibleAndIsNarrowerWhileUndecided() {
        Case ownerless = projectCase(Project.OWNER_OWNERLESS), undecided = projectCase(Project.OWNER_UNVERIFIED);
        assertTrue(members.hasCleanupPermission(ownerless.project, ownerless.admin));
        assertTrue(members.hasCleanupPermission(ownerless.project, ownerless.participant));
        assertFalse(members.hasCleanupPermission(ownerless.project, ownerless.reader));
        assertTrue(members.hasCleanupPermission(undecided.project, undecided.admin));
        assertFalse(members.hasCleanupPermission(undecided.project, undecided.participant));
    }

    @Test
    void anOldRowWhoseOwnerAccountIsGoneCountsAsUndecided() {
        Case c = projectCase(null);
        jdbc.update("delete from app_users where id = ?", c.owner);
        assertFalse(guard.hasActiveOwner(c.project));
        assertFalse(members.hasReadPermission(c.project, c.owner));
        assertFalse(members.hasWritePermission(c.project, c.admin));
        assertTrue(members.hasReadPermission(c.project, c.participant));
        assertFalse(members.hasCleanupPermission(c.project, c.participant));
    }

    @Test
    void membershipStillWorksAfterTheOwnerAccountIsDeleted() {
        Case c = projectCase(Project.OWNER_OWNERLESS);
        jdbc.update("update project set cloud_billing_owner_id = user_id where id = ?", c.project);
        jdbc.update("delete from app_users where id = ?", c.owner);
        assertDoesNotThrow(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(tx -> members.lockCloudMembership(c.project)));
        members.addMember(c.project, username(c.outsider), "PARTICIPANT", c.admin);
        assertEquals("PARTICIPANT", projectMembers.findByProjectIdAndUserId(c.project, c.outsider).orElseThrow().getRole());
    }

    @Test
    void theDesktopOnThisComputerIsNeverBlocked() {
        Case c = projectCase(Project.OWNER_OWNERLESS);
        MockEnvironment desktop = new MockEnvironment().withProperty("security.local-mode", "true");
        desktop.setActiveProfiles("desktop");
        ProjectOwnershipGuard local = new ProjectOwnershipGuard(projects, desktop);
        assertTrue(local.hasActiveOwner(c.project));
        assertDoesNotThrow(() -> local.requireWritable(c.project));
        // A server with local mode switched on by mistake is still a server.
        MockEnvironment server = new MockEnvironment().withProperty("security.local-mode", "true");
        server.setActiveProfiles("desktop", "case");
        assertFalse(new ProjectOwnershipGuard(projects, server).hasActiveOwner(c.project));
    }

    private record Case(Long project, Long owner, Long admin, Long participant, Long reader, Long outsider) {}

    private Case projectCase(String ownerState) {
        Long owner = user("owner");
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setOwnerState(ownerState);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        Long id = projects.saveAndFlush(p).getId();
        return new Case(id, owner, member(id, "ADMIN"), member(id, "PARTICIPANT"), member(id, "READ_ONLY"), user("outsider"));
    }

    private Long member(Long project, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user(role.toLowerCase()));
        m.setRole(role);
        return projectMembers.saveAndFlush(m).getUserId();
    }

    private Long user(String name) {
        User u = new User();
        u.setUsername("own-" + name + "-" + SEQ.incrementAndGet());
        u.setPassword("synthetic");
        u.setDisplayName(name);
        return users.saveAndFlush(u).getId();
    }

    private String username(Long id) { return users.findById(id).orElseThrow().getUsername(); }
}
