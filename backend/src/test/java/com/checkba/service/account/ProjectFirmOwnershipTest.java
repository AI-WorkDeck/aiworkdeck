// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectService;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.collab.DirectoryAccount;
import com.checkba.service.collab.DirectoryReply;
import com.checkba.service.collab.DirectoryUnavailableException;
import com.checkba.service.collab.OrgMembership;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Only the case library writes the firm a project belongs to, and only from the account directory (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-firm;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value", "lawfirm.case-library=true", "version.auto-enable=false"
})
@ActiveProfiles("desktop")
public class ProjectFirmOwnershipTest {
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired ProjectService service;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void aCaseLibraryProjectRecordsTheCreatorsFirm() {
        Long user = member("firm-a");
        assertEquals("firm-a", firmOf(service.createProject(request("{}"), user)));
    }

    @Test
    void theFirmInTheRequestIsIgnored() throws Exception {
        Long user = member("firm-a");
        assertEquals("firm-a", firmOf(service.createProject(request("{\"firmId\":\"firm-b\"}"), user)));
        Long outsider = member(null);
        assertNull(firmOf(service.createProject(request("{\"firmId\":\"firm-b\"}"), outsider)));
    }

    @Test
    void anUnreachableDirectoryLeavesTheFirmEmptyAndStillCreatesTheProject() {
        Long user = member("firm-a");
        when(directory.lookupByAccountId(anyString(), anyString())).thenThrow(new DirectoryUnavailableException("synthetic"));
        Project created = service.createProject(request("{}"), user);
        assertNotNull(created.getId());
        assertNull(firmOf(created));
    }

    @Test
    void anOrdinaryCloudNeverRecordsOrAsksForTheFirm() {
        Long user = member("firm-a");
        ReflectionTestUtils.setField(service, "caseLibrary", false);
        try {
            assertNull(firmOf(service.createProject(request("{}"), user)));
            verify(directory, never()).lookupByAccountId(anyString(), anyString());
        } finally {
            ReflectionTestUtils.setField(service, "caseLibrary", true);
        }
    }

    @Test
    void aHiddenWorkspaceBelongsToThePersonEvenInTheCaseLibrary() {
        Long user = member("firm-a");
        assertNull(firmOf(service.getOrCreateScratchProject(user)));
    }

    @Test
    void onlyTheCaseProfileIsACaseLibrary() {
        assertEquals("true", property("application-case.yml"));
        for (String other : new String[]{"application.yml", "application-cloud.yml", "application-prod.yml", "application-desktop.yml"}) {
            assertNull(property(other), other);
        }
    }

    private static String property(String file) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        return yaml.getObject().getProperty("lawfirm.case-library");
    }

    private String firmOf(Project project) { return projects.findById(project.getId()).orElseThrow().getFirmId(); }

    private static ProjectCreateRequest request(String extra) {
        try {
            ProjectCreateRequest r = new ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .readValue(extra, ProjectCreateRequest.class);
            r.setProjectType("BLANK");
            r.setName("synthetic case");
            return r;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A bound account; {@code firm} null means the directory confirms it belongs to no firm. */
    private Long member(String firm) {
        int n = SEQ.incrementAndGet();
        User u = new User();
        u.setUsername("firm-owner-" + n);
        u.setPassword("x");
        u.setDisplayName("合成用户");
        u.setRole("USER");
        Long id = users.save(u).getId();
        String account = "synthetic-account-" + n;
        AccountBinding b = new AccountBinding();
        b.setUserId(id);
        b.setCreatedAt(java.time.LocalDateTime.now());
        b.setExternalAccountId(account);
        bindings.save(b);
        when(directory.configured()).thenReturn(true);
        OrgMembership scope = new OrgMembership(null, firm);
        DirectoryReply reply = new DirectoryReply(true, new DirectoryAccount(account, "synthetic", "合成账户", null), scope, scope);
        when(directory.lookupByAccountId(account, account)).thenReturn(reply);
        return id;
    }
}
