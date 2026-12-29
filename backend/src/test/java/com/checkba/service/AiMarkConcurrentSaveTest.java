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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** dev-board#2801: work that read the row before the lawyer switched must not undo the switch when it saves. */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:lost-mark;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AiMarkConcurrentSaveTest {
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
    /** What the lawyer's switch does, in a request of its own while the other work is still going on. */
    void set(Long id, boolean blocked) {
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.hasWritePermission(anyLong(), anyLong())).thenReturn(true);
        UserRepository users = mock(UserRepository.class);
        User lawyer = new User(); lawyer.setRole("LAWYER");
        when(users.findById(9L)).thenReturn(Optional.of(lawyer));
        ProjectFileAccessService access = new ProjectFileAccessService(members, users, files);
        var t = new TransactionTemplate(tm); t.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        t.executeWithoutResult(s -> access.setAiBlocked(files.findById(id).orElseThrow(), 9L, blocked, null));
    }
    boolean readable(Long id) { return ProjectFileAccessService.canAiRead(files.findById(id).orElseThrow()); }

    /** Row read, long work, whole row saved, no transaction around it: how the PDF tools work. */
    @Test void aLateSaveChangesTheMarkInNeitherDirection() {
        Long id = make();
        ProjectFile before = files.findById(id).orElseThrow();
        set(id, true);
        ProjectFile marked = files.findById(id).orElseThrow();
        assertFalse(readable(id), "control: the mark is stored");
        before.setFileSize(5L); files.save(before);
        assertFalse(readable(id), "mark lost by a late save");
        assertEquals(5L, files.findById(id).orElseThrow().getFileSize(), "the save itself went through");
        assertNotNull(files.findById(id).orElseThrow().getAiBlockedAt());

        set(id, false);
        marked.setFileSize(6L); files.save(marked);
        assertTrue(readable(id), "a late save brought a removed mark back");
        assertEquals(6L, files.findById(id).orElseThrow().getFileSize());
    }

    /** One transaction around the disk work: how renaming and overwriting work. */
    @Test void aSaveInsideALongerTransactionChangesTheMarkInNeitherDirection() {
        Long id = make();
        for (boolean blocked : new boolean[]{true, false}) {
            new TransactionTemplate(tm).executeWithoutResult(s -> {
                ProjectFile f = files.findById(id).orElseThrow();
                set(id, blocked);
                f.setName("b-" + blocked + ".pdf"); files.save(f);
            });
            assertEquals(!blocked, readable(id));
            assertEquals("b-" + blocked + ".pdf", files.findById(id).orElseThrow().getName());
        }
    }

    @Test void anOlderTreeDecidesOnlyWhereNobodyHas() {
        Long id = make();
        assertEquals(1, files.updateAiBlock(id, true, null, null, null, true));
        set(id, false);
        assertEquals(0, files.updateAiBlock(id, true, null, null, null, true));
        assertTrue(readable(id));
    }
}
