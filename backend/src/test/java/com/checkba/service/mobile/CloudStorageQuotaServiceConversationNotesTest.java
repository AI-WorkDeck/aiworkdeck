// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.Project;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryDocumentSpaceRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Notes kept for one conversation of a project take space of the person who pays for the project, like every other note. */
@DataJpaTest(properties = "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect")
class CloudStorageQuotaServiceConversationNotesTest {

    private static final long OWNER = 1L, PROJECT = 7L;

    @Autowired private MemoryEntryRepository entries;

    private CloudStorageQuotaService quota() {
        ProjectRepository projects = mock(ProjectRepository.class);
        Project project = new Project();
        project.setId(PROJECT);
        project.setUserId(OWNER);
        project.setCloudOwnership("PERSONAL");
        project.setCloudBillingOwnerId(OWNER);
        when(projects.findByUserIdOrderByCreatedAtDesc(OWNER)).thenReturn(List.of(project));
        when(projects.findById(PROJECT)).thenReturn(Optional.of(project));
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findCloudFilesByOwner(OWNER)).thenReturn(List.of());
        CloudStorageQuotaService quota = new CloudStorageQuotaService(mock(MobileBillingService.class), files, projects,
                mock(UserRepository.class), mock(StorageServiceFactory.class), true);
        MemoryDocumentSpaceRepository spaces = mock(MemoryDocumentSpaceRepository.class);
        when(spaces.findByScopeAndOwnerKey(any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(quota, "cloudMemoryDocuments", mock(MemoryDocumentRepository.class));
        ReflectionTestUtils.setField(quota, "cloudMemorySpaces", spaces);
        ReflectionTestUtils.setField(quota, "cloudMemoryEntries", entries);
        return quota;
    }

    private void note(String scope, String text) {
        entries.saveAndFlush(MemoryEntry.builder().projectId(PROJECT).userId(OWNER).conversationId("conv-1").memoryType("fact")
                .memoryKey("k-" + scope).memoryValue(text).scope(scope).importanceScore(0.5).build());
    }

    private static long bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void aNoteOfOneConversationTakesSpace() {
        CloudStorageQuotaService quota = quota();
        note("project", "项目里的一条");
        assertEquals(bytes("项目里的一条"), quota.usedBytes(OWNER, true));

        note("conversation", "只在这一次对话里的一条");
        assertEquals(bytes("项目里的一条") + bytes("只在这一次对话里的一条"), quota.usedBytes(OWNER, true));
    }
}
