// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * dev-board#2207: the JPA listener really runs on insert (through Spring's bean container) for every way a project is
 * saved; this is the database-reset case from the card: the old project's folder is already there for the same id.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProjectStoreQuarantine.class, ProjectStoreQuarantineJpaTest.Storage.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:store-quarantine-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "awd.storage.quarantine.enabled=true"
})
class ProjectStoreQuarantineJpaTest {
    static final Path ROOT;
    static {
        try { ROOT = Files.createTempDirectory("awd-2207-"); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @TestConfiguration
    static class Storage {
        @Bean ProjectStorageResolver projectStorageResolver() {
            ProjectStorageResolver r = mock(ProjectStorageResolver.class);
            when(r.globalRoot()).thenReturn(ROOT);
            return r;
        }
    }

    @Autowired ProjectRepository projects;

    @Test
    void aNewProjectOnAResetDatabaseStartsCleanAndTheOldFilesAreKept() throws Exception {
        // the previous database's projects 1..3 left their folders and memory behind
        for (int id = 1; id <= 3; id++) {
            Path f = ROOT.resolve("projects/" + id + "/old.docx");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "old " + id);
            Files.createDirectories(ROOT.resolve("repos/project-" + id + "-memory.git/objects"));
        }
        Project p = new Project();
        p.setName("New matter");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(1L);
        p.setCreatedAt(java.time.LocalDateTime.now());
        p.setUpdatedAt(java.time.LocalDateTime.now());
        long id = projects.saveAndFlush(p).getId();

        assertFalse(Files.exists(ROOT.resolve("projects/" + id + "/old.docx")), "the new project does not see the old files");
        assertFalse(Files.exists(ROOT.resolve("repos/project-" + id + "-memory.git")), "nor the old memory");
        try (var s = Files.list(ROOT.resolve("orphaned"))) {
            assertTrue(s.anyMatch(d -> d.getFileName().toString().endsWith("projects-" + id)
                    && Files.exists(d.resolve("old.docx"))), "old files kept in orphaned/");
        }
    }
}
