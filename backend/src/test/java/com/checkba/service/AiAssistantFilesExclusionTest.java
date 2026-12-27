// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.dto.SearchRequest;
import com.checkba.model.dto.SearchResult;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.FileTagRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TagRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.FileTools;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#2084：AI 计划文件（「AI Assistant Files/&lt;会话&gt;/」）不许出现在任何面向客户或对外的出口里，
 * 但律师的资源管理器与计划审阅（按路径解析）照常可用。计划用真实的 saveArtifactFile 落盘，
 * 并故意把它和一份普通材料都标成「客户可见」（模拟守卫上线前已被勾选的存量行）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-assistant-files-exclusion;MODE=PostgreSQL;"
                + "DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.license.dir=target/test-license-ai-assistant-files",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
class AiAssistantFilesExclusionTest {

    /**
     * search_project_files skips any path containing /target/, so this storage root must live elsewhere. A new folder
     * each run: the database starts empty, so files left by an earlier run would hold the names used here.
     */
    @DynamicPropertySource
    static void storageRoot(DynamicPropertyRegistry registry) throws IOException {
        Path root = Files.createTempDirectory("awd-test-storage-ai-assistant-files");
        registry.add("storage.local.root-path", root::toString);
    }

    private static final String MARK = "zebrastrategy";
    private static final Long CLIENT = 4_202L;

    @Autowired ProjectFileService projectFiles;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired StorageServiceFactory storage;
    @Autowired UserRepository userRepository;
    @Autowired ContentSearchService search;
    @Autowired FileTools fileTools;

    Long lawyerId;
    Long projectId;
    ProjectFile aiRoot;
    ProjectFile plan;
    ProjectFile evidenceFolder;
    ProjectFile contract;

    @BeforeEach
    void seed() throws Exception {
        User lawyer = new User();
        lawyer.setUsername("lawyer-" + System.nanoTime());
        lawyer.setDisplayName("Synthetic Lawyer");
        lawyer.setPassword("synthetic");
        lawyerId = userRepository.save(lawyer).getId();

        Project p = new Project();
        p.setName("plan-exclusion-" + System.nanoTime());
        p.setListedCompanyName("Synthetic Co");
        p.setTargetCompanyName("Synthetic Target");
        p.setProjectType("litigation");
        p.setUserId(lawyerId);
        projectId = projects.save(p).getId();

        plan = projectFiles.saveArtifactFile(projectId, "conv-2084", "plan", "# Plan\n" + MARK + " settle early\n", lawyerId);
        aiRoot = files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(projectId, null, AiAssistantFiles.FOLDER_NAME).orElseThrow();

        evidenceFolder = projectFiles.createFolder(projectId, null, "Evidence", lawyerId);
        contract = projectFiles.createFile(projectId, evidenceFolder.getId(), "contract.md", "md", 0L, null,
                "wps-" + System.nanoTime(), lawyerId);
        byte[] body = ("# Contract\n" + MARK + " clause 4\n").getBytes(StandardCharsets.UTF_8);
        storage.getStorageService().save(contract.getFilePath(), new ByteArrayInputStream(body));
        contract.setFileSize((long) body.length);

        for (ProjectFile f : List.of(plan, contract)) {
            f.setClientVisible(true);
            files.save(f);
        }
        plan = files.findById(plan.getId()).orElseThrow();
        contract = files.findById(contract.getId()).orElseThrow();
    }

    @AfterEach
    void clearContext() {
        ProjectContextHolder.clear();
    }

    /** 客户视角：同一套 membership 判定，只把这个人标成本项目的客户。 */
    private ProjectFileAccessService clientAccess() {
        ProjectMemberService members = mock(ProjectMemberService.class);
        UserRepository users = mock(UserRepository.class);
        when(members.hasReadPermission(projectId, CLIENT)).thenReturn(true);
        when(members.isClient(projectId, CLIENT)).thenReturn(true);
        when(members.hasReadPermission(projectId, lawyerId)).thenReturn(true);
        when(members.hasWritePermission(projectId, lawyerId)).thenReturn(true);
        when(members.isClient(projectId, lawyerId)).thenReturn(false);
        User lawyer = new User();
        lawyer.setId(lawyerId);
        lawyer.setRole("USER");
        when(users.findById(lawyerId)).thenReturn(Optional.of(lawyer));
        return new ProjectFileAccessService(members, users, files);
    }

    @Test
    void clientNeverReadsAPlanEvenWhenItWasMarkedClientVisible() {
        ProjectFileAccessService access = clientAccess();
        assertFalse(access.canRead(plan, CLIENT), "client must not read the plan by id (download, text, preview)");
        assertTrue(access.canRead(contract, CLIENT), "ordinary client-visible material stays readable");

        var filter = access.readFilterForProject(projectId, CLIENT);
        List<Long> listed = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(filter).map(ProjectFile::getId).toList();
        assertFalse(listed.contains(plan.getId()), "client listings and searches must not include the plan");
        assertTrue(listed.contains(contract.getId()));
    }

    @Test
    void lawyerKeepsThePlanButCannotShareIt() {
        ProjectFileAccessService access = clientAccess();
        assertTrue(access.canRead(plan, lawyerId), "the plan stays in the lawyer's Explorer");
        assertFalse(access.canManageAccess(plan, lawyerId), "no client-access toggle on a plan");
        assertTrue(access.canManageAccess(contract, lawyerId));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> access.setClientVisible(plan, lawyerId, true));
        assertEquals(AiAssistantFiles.refusal(), refused.getMessage());
        // turning visibility off is always allowed (cleans up legacy flags)
        assertFalse(Boolean.TRUE.equals(access.setClientVisible(plan, lawyerId, false).getClientVisible()));
    }

    @Test
    void planReviewStillResolvesThePlanByPath() {
        ProjectFile convFolder = files.findById(plan.getParentId()).orElseThrow();
        String path = "AI 助手文件/" + convFolder.getName() + "/" + plan.getName();
        assertEquals(plan.getId(), projectFiles.resolveByRelativePath(projectId, path).orElseThrow().getId());
    }

    @Test
    void zipExportsNeverContainAPlan() throws Exception {
        // "select all" at the project root: the plan folder is skipped, the rest is packed
        ProjectFile zip = projectFiles.compressToZip(projectId, List.of(aiRoot.getId(), evidenceFolder.getId()), lawyerId);
        List<String> entries = new ArrayList<>();
        try (ZipInputStream in = new ZipInputStream(storage.getStorageService().load(zip.getFilePath()).getInputStream(),
                StandardCharsets.UTF_8)) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) entries.add(e.getName());
        }
        assertTrue(entries.contains("Evidence/contract.md"), entries.toString());
        assertTrue(entries.stream().noneMatch(n -> n.contains(AiAssistantFiles.FOLDER_NAME) || n.endsWith(plan.getName())),
                entries.toString());

        // selecting only plans is refused outright
        assertEquals(AiAssistantFiles.refusal(), assertThrows(IllegalArgumentException.class,
                () -> projectFiles.compressToZip(projectId, List.of(plan.getId()), lawyerId)).getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> projectFiles.compressToZip(projectId, List.of(aiRoot.getId()), lawyerId));
    }

    @Test
    void aiRetrievalSkipsPlansButTheLawyersSearchPanelFindsThem() {
        SearchRequest request = new SearchRequest();
        request.setQuery(MARK);
        List<Long> aiHits = ids(search.searchContent(projectId, request, lawyerId));
        assertTrue(aiHits.contains(contract.getId()), aiHits.toString());
        assertFalse(aiHits.contains(plan.getId()), "AI tools, MCP and plugins must not retrieve the plan");

        List<Long> panelHits = ids(search.searchContent(projectId, request, lawyerId, true));
        assertTrue(panelHits.contains(plan.getId()), "the lawyer's own search panel matches the Explorer");

        ContentSearchService clientSearch = new ContentSearchService(files, mock(FileTagRepository.class),
                mock(TagRepository.class), mock(DocumentTextService.class), null, clientAccess());
        try {
            assertFalse(ids(clientSearch.searchContent(projectId, request, CLIENT, true)).contains(plan.getId()),
                    "a client never gets a plan, whichever entry point asks");
        } finally {
            clientSearch.shutdown();
        }
    }

    @Test
    void fileNameSearchToolSkipsThePlanFolderUnlessAskedForIt() {
        ProjectContextHolder.setProjectId(String.valueOf(projectId));
        ProjectContextHolder.setUserId(lawyerId);
        String all = fileTools.search_project_files("*.md", null, null);
        assertTrue(all.contains("contract.md"), all);
        assertFalse(all.contains(plan.getName()), all);

        String inside = fileTools.search_project_files("*.md", AiAssistantFiles.FOLDER_NAME, null);
        assertTrue(inside.contains(plan.getName()), "an explicit dirPath into the folder still works: " + inside);
    }

    @Test
    void planMembershipIsRecognised() {
        assertTrue(AiAssistantFiles.contains(plan, files));
        assertTrue(AiAssistantFiles.contains(aiRoot, files));
        assertFalse(AiAssistantFiles.contains(contract, files));
        assertEquals(projectId, files.findById(plan.getParentId()).orElseThrow().getProjectId(),
                "every test seeds a new project with the same conversation id: its plan must land in its own project");
        assertTrue(AiAssistantFiles.subtreeIds(projectId, files).containsAll(List.of(aiRoot.getId(), plan.getId(), plan.getParentId())));
    }

    private static List<Long> ids(SearchResult result) {
        return result.getResults() == null ? List.of()
                : result.getResults().stream().map(SearchResult.FileSearchResult::getFileId).toList();
    }
}
