// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AI 计划的会话文件夹按 wpsFileId = conversationId 查找。查找不限项目时，同一个会话 id 出现在第二个项目
 * （conv-&lt;毫秒&gt; 撞车，或有人跨项目复用会话 id）就会把 B 项目的计划写进 A 项目的文件夹、
 * 或把 A 项目的文件夹改名——案卷之间的信息隔离被打穿。两处查找都必须只认本项目。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:conversation-folder-project-scope;MODE=PostgreSQL;"
                + "DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "storage.local.root-path=target/test-storage-conversation-folder-scope",
        "security.license.dir=target/test-license-conversation-folder-scope",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
class ConversationFolderProjectScopeTest {

    private static final String SHARED_CONVERSATION = "conv-1765180800000";

    @Autowired ProjectFileService projectFiles;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;

    @Test
    void aSharedConversationIdNeverCrossesProjects() {
        Long lawyerA = user("lawyer-a");
        Long lawyerB = user("lawyer-b");
        Long matterA = project("Matter A", lawyerA);
        Long matterB = project("Matter B", lawyerB);

        ProjectFile planA = projectFiles.saveArtifactFile(matterA, SHARED_CONVERSATION, "plan", "# A's plan\n", lawyerA);
        ProjectFile planB = projectFiles.saveArtifactFile(matterB, SHARED_CONVERSATION, "plan", "# B's plan\n", lawyerB);

        ProjectFile folderA = files.findById(planA.getParentId()).orElseThrow();
        ProjectFile folderB = files.findById(planB.getParentId()).orElseThrow();
        assertEquals(matterA, folderA.getProjectId());
        assertEquals(matterB, folderB.getProjectId(), "B's plan must land in B's own conversation folder");
        assertNotEquals(planA.getId(), planB.getId(), "B must not overwrite A's plan");
        assertEquals(matterB, planB.getProjectId());

        // the title rename for B's conversation touches only B's folder
        projectFiles.renameConversationFolder(matterB, SHARED_CONVERSATION, "B title", lawyerB);
        assertEquals("B title", files.findById(folderB.getId()).orElseThrow().getName());
        assertEquals(SHARED_CONVERSATION, files.findById(folderA.getId()).orElseThrow().getName(),
                "A's folder keeps its name");
    }

    private Long user(String name) {
        User u = new User();
        u.setUsername(name + "-" + System.nanoTime());
        u.setDisplayName(name);
        u.setPassword("synthetic");
        return users.save(u).getId();
    }

    private Long project(String name, Long owner) {
        Project p = new Project();
        p.setName(name + "-" + System.nanoTime());
        p.setListedCompanyName("Synthetic Co");
        p.setTargetCompanyName("Synthetic Target");
        p.setProjectType("litigation");
        p.setUserId(owner);
        return projects.save(p).getId();
    }
}
