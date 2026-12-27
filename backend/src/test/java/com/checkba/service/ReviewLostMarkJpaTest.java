// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:lost-mark;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ReviewLostMarkJpaTest {
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired PlatformTransactionManager tm;

    Long make() {
        Project p = new Project();
        p.setName("Synthetic"); p.setProjectType("OTHER"); p.setListedCompanyName(""); p.setTargetCompanyName(""); p.setUserId(9L);
        ProjectFile f = new ProjectFile();
        f.setProjectId(projects.saveAndFlush(p).getId()); f.setUserId(9L); f.setIsFolder(false); f.setSortOrder(0);
        f.setName("a.pdf"); f.setFileType("pdf"); f.setFilePath("projects/1/a.pdf");
        return files.saveAndFlush(f).getId();
    }
    void mark(Long id) {
        var t = new TransactionTemplate(tm); t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        t.executeWithoutResult(s -> { ProjectFile f = files.findById(id).orElseThrow(); f.setAiBlocked(true); files.save(f); });
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(id).orElseThrow()), "control: mark is stored");
    }
    /** the way PdfTools works: row read, long work, whole row saved, no transaction around it */
    @Test void detachedSave() {
        Long id = make();
        ProjectFile stale = files.findById(id).orElseThrow();
        mark(id);
        stale.setFileSize(5L); files.save(stale);
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(id).orElseThrow()), "mark lost by a detached save");
    }
    /** the way rename / overwriteBinaryContent work: one transaction around the disk work */
    @Test void managedSave() {
        Long id = make();
        new TransactionTemplate(tm).executeWithoutResult(s -> {
            ProjectFile f = files.findById(id).orElseThrow();
            mark2(id);
            f.setName("b.pdf"); files.save(f);
        });
        assertFalse(ProjectFileAccessService.canAiRead(files.findById(id).orElseThrow()), "mark lost by a managed save");
    }
    void mark2(Long id) {
        var t = new TransactionTemplate(tm); t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        t.executeWithoutResult(s -> { ProjectFile f = files.findById(id).orElseThrow(); f.setAiBlocked(true); files.save(f); });
    }
}
